// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{Concurrent, Ref}
import cats.syntax.all.*
import fs2.Stream
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.consensus.VolatileChain
import xyz.kd5ujc.scarab.crypto.bls.RbHash
import xyz.kd5ujc.scarab.node.mempool.EbCapacityScale
import xyz.kd5ujc.scarab.protocol.EbPoint

/** Adaptive endorsements (`Ouroboros/Consensus/Leios/AdaptiveEndorsements.hs`, ouroboros-consensus
  * d6856cd1): endorse less after announcements miss their quorum, and creep back to the full
  * capacity while they make it. Each announcement that reached its quorum adds a step back to the
  * endorser-block capacity, which the forger applies ([[EbCapacityScale]], `readEbCapacityScale`);
  * each whose next block came late enough to certify it and that missed its quorum cuts it by a
  * factor.
  */
object LeiosAdaptiveEndorsements:

  /** `LeiosAdaptiveEbConfig` (`AdaptiveEndorsements.hs:66-74`, ouroboros-consensus d6856cd1): the
    * factor a missed quorum scales the capacity by, the share of the protocol's capacity a quorum
    * made adds back, and the share the capacity never shrinks below.
    */
  final case class Config(decrease: Double, increase: Double, minScale: Double)

  object Config:
    /** `defaultLeiosAdaptiveEbConfig` (`AdaptiveEndorsements.hs:76-82`, ouroboros-consensus
      * d6856cd1).
      */
    val default: Config = Config(decrease = 0.8, increase = 0.02, minScale = 0.1)

  /** `stepAdaptiveEb` (`AdaptiveEndorsements.hs:87-90`, ouroboros-consensus d6856cd1): the share
    * after an announcement whose certification was possible, by whether it missed its quorum.
    */
  def step(config: Config, missed: Boolean, scale: Double): Double =
    if missed then math.max(config.minScale, scale * config.decrease)
    else math.min(1.0, scale + config.increase)

  /** The share after a sample (`sample`, `AdaptiveEndorsements.hs:160-163`, ouroboros-consensus
    * d6856cd1): a step back on a quorum reached, a cut on a certifiable announcement that missed
    * it, else unchanged.
    */
  def next(config: Config, certifiable: Boolean, reached: Boolean, scale: Double): Double =
    if reached then step(config, missed = false, scale)
    else if certifiable then step(config, missed = true, scale)
    else scale

  /** `TraceLeiosAdaptiveEb` (`AdaptiveEndorsements.hs:93-102`, ouroboros-consensus d6856cd1): one
    * sample of the controller, at the block after one that announced: the announced endorser block,
    * whether the next block came late enough to certify it, whether its quorum was reached, and the
    * share to forge with now.
    */
  final case class Sample(
      point: EbPoint,
      certifiable: Boolean,
      quorumReached: Boolean,
      capacityScale: Double
  )

  /** A selection's tip as the controller reads it: its hash and slot, its predecessor's hash (none
    * when the selection holds no block before it), and its state.
    */
  final case class Tip[S](hash: Bytes, slot: BigInt, previous: Option[Bytes], state: S)

  object Tip:
    /** `newHead` and `headerPrevHash` (ouroboros-consensus d6856cd1
      * `Ouroboros/Consensus/Leios/AdaptiveEndorsements.hs:131-151`): an empty fragment supplies no
      * header, even at a block anchor. The first retained header extends the anchor.
      */
    def of[S](chain: VolatileChain[S]): Option[Tip[S]] =
      chain.blocks.lastOption.map { (tip, state) =>
        val previous = chain.blocks.lift(chain.length - 2).map(_._1).orElse(chain.anchor.block)
        Tip(tip.hash, tip.slot, previous.map(_.hash), state)
      }

  /** What the controller reads, of the node and of a state: whether the node is caught up; what a
    * state's tip announced (`getCertifiableLeiosAnnouncement` of its chain-dependent state, at its
    * slot); whether a block in `slot` on a state could certify that announcement, as header
    * validation decides it on the state ticked to the slot (`leiosAnnouncementToCertify`,
    * `AdaptiveEndorsements.hs:181-188`, ouroboros-consensus d6856cd1); and whether the vote state
    * holds the certificate of the announcing block (`getCertificate`).
    */
  trait Env[F[_], S]:
    def caughtUp: F[Boolean]
    def announced(state: S): Option[EbPoint]
    def certifiable(state: S, slot: BigInt): Boolean
    def reached(announcer: RbHash): F[Boolean]

  /** `runAdaptiveEndorsements` (`AdaptiveEndorsements.hs:110-151`, ouroboros-consensus d6856cd1):
    * follow the selection's tips `tips`, and on each tip that extends the last one seen, while the
    * node is caught up, sample the announcement of the block it extends and set `scale` to the
    * share it moves to; a tip that does not extend the last (a switch, a rollback, the first) only
    * becomes the last. The share starts at the whole capacity.
    */
  def run[F[_]: Concurrent, S](
      config: Config,
      env: Env[F, S],
      tips: Stream[F, Option[Tip[S]]],
      scale: Ref[F, EbCapacityScale],
      trace: Sample => F[Unit]
  ): F[Unit] =
    def sample(announcer: Tip[S], slot: BigInt, share: Double): F[Double] =
      (env.announced(announcer.state), RbHash.fromBytes(announcer.hash)).tupled match
        case None => share.pure[F]
        case Some((point, rb)) =>
          env.reached(rb).flatMap { reached =>
            val certifiable = env.certifiable(announcer.state, slot)
            val moved = next(config, certifiable, reached, share)
            scale.set(EbCapacityScale.clamped(exact(moved))) *>
              trace(Sample(point, certifiable, reached, moved)).as(moved)
          }
    tips.unNone
      .evalMapAccumulate((Option.empty[Tip[S]], 1.0)) { case ((last, share), tip) =>
        if last.exists(_.hash == tip.hash) then ((last, share), ()).pure[F]
        else
          val moved = last match
            case Some(prev) if tip.previous.contains(prev.hash) =>
              env.caughtUp.ifM(sample(prev, tip.slot, share), share.pure[F])
            case _ => share.pure[F]
          moved.map(s => ((Some(tip), s), ()))
      }
      .compile
      .drain

  /** `toRational` of a `Double`: its exact binary value. */
  private[node] def exact(d: Double): Rational =
    val decimal = new java.math.BigDecimal(d)
    val unscaled = BigInt(decimal.unscaledValue)
    if decimal.scale >= 0 then Rational(unscaled, BigInt(10).pow(decimal.scale))
    else Rational(unscaled * BigInt(10).pow(-decimal.scale))
