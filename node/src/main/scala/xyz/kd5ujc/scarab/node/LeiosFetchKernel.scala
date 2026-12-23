// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.Order
import cats.effect.{Async, Resource}
import cats.effect.syntax.all.*
import cats.mtl.Raise
import cats.syntax.all.*
import fs2.Stream
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.consensus.leios.{
  EbBounds,
  LeiosFetchLogic,
  LeiosFetchStaticEnv,
  LeiosOutstanding,
  LeiosVotingHorizon,
  OfferPrune,
  StdGen
}
import xyz.kd5ujc.scarab.node.forge.AnnouncedEb
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.storage.{LeiosStore, LeiosStoreError}

/** The threads of the node's Leios fetch logic (`MiniProtocol/LeiosFetch/Kernel.hs:450-670` of
  * ouroboros-consensus d6856cd1): the decision loop, which assigns the peers' offers to requests
  * whenever it is woken; the workers of the announcements to focus and of what the node's forge
  * produced; and the pruning at the immutable tip. The focuser of certificates is [[LeiosFocus]].
  */
object LeiosFetchKernel:
  /** The loop's pace: at most one decision per 20 ms (`loopInterval`, `Kernel.hs:610-611` at
    * d6856cd1).
    */
  val LoopInterval: FiniteDuration = 20.millis

  /** What one pass of the decision forecasts from the immutable tip, all from one reading of it
    * (`forecastEbBounds` and `mbHorizon`, `Kernel.hs:549-580` at d6856cd1): the ledger's bounds on
    * an endorser block of a slot, `E` why they cannot be forecast; and, for the current slot, how
    * far back a point is still worth voting on, none where the ledger does not reach that far.
    */
  final case class Forecasts[+E](
      ebBounds: Word64 => Either[E, EbBounds],
      votingHorizon: Word64 => Option[LeiosVotingHorizon]
  )

  /** The fetch logic's state at the start (`newLeiosFetchKernel`, `Kernel.hs:205-239` at d6856cd1):
    * every endorser block whose whole closure the store holds, announced no earlier than the
    * immutable tip (the origin's is slot 0), held with nothing to fetch, so that none is fetched or
    * reported again; everything pruned below the tip. It reads the store and writes nothing.
    */
  def initialized[F[_]: Async, P: Order](
      store: LeiosStore[F],
      prng: StdGen,
      immutableTip: Word64
  )(using Raise[F, LeiosStoreError]): F[LeiosOutstanding[LeiosPeerLifetimeId[P]]] =
    store
      .scanCompleteEbClosuresNotOlderThanSlot(immutableTip)
      .map(LeiosOutstanding.initialized[LeiosPeerLifetimeId[P]](prng, _, immutableTip))

  /** One decision, once woken (the body of `leiosFetchDecisionLoop`, `Kernel.hs:540-603` at
    * d6856cd1). The registered peers, their offers, what the node is writing, the current slot and
    * the immutable tip are read while the state is held, so that nothing is assigned to a peer
    * whose unregistering already released its requests ([[LeiosFetchShared.bracketPeer]]). Once the
    * receipts' scope is closing, as the node stops, no peer is asked for anything more: its answer
    * would be dropped (`enqueueRequest`, `Runtime.hs:320-326` at ee9649b0).
    *
    * The prunes and requests are published after the state is released, on the vars of exactly the
    * peers read. A peer that unregistered meanwhile still gets them, harmlessly: its LeiosFetch
    * client takes nothing more once it is told to stop, and a later registration has vars of its
    * own.
    */
  def step[F[_], P: Order, E](
      shared: LeiosFetchShared[F, P],
      env: LeiosFetchStaticEnv,
      currentSlot: F[Option[Word64]],
      forecasts: F[Forecasts[E]]
  )(using F: Async[F]): F[Unit] =
    for
      (decision, peers) <- shared.outstanding.evalModify { outstanding =>
        for
          peers <- shared.peers
          writes <- shared.receipts.writes
          closing <- shared.receipts.closing
          offerings <- (if closing then Vector.empty else peers.toVector)
            .traverse((id, vars) => vars.offerings.get.tupleLeft(id))
          slot <- currentSlot
          forecast <- forecasts
          decided = LeiosFetchLogic.iteration(
            env,
            forecast.ebBounds,
            slot.flatMap(forecast.votingHorizon),
            offerings.toMap,
            peers.view.mapValues(_.whetherBigLedgerPeer).toMap,
            outstanding,
            writes
          )
        yield (decided.outstanding, (decided, peers))
      }
      _ <- decision.prunes.toVector.traverse_((id, prunes) =>
        peers.get(id).traverse_(_.offerings.update(OfferPrune.prune(prunes.toSortedMap, _)))
      )
      _ <- decision.requests.toVector.traverse_((id, requests) =>
        peers.get(id).traverse_(_.requestsToSend.offer(requests))
      )
    yield ()

  /** `registerAnnouncement` (`Kernel.hs:569-591` at ee9649b0) of a queued announcement: its
    * endorser block is listed to fetch if it takes its election's focus, and then the decision is
    * woken. One pruned meanwhile, or whose election has its focus, changes nothing. A second
    * announcement of an election is an equivocation, and is never tracked: a pool could double what
    * its slots cost the node. If it turns out to be the certified one, the certificate tracks it.
    */
  def registered[F[_]: Async, P](
      shared: LeiosFetchShared[F, P],
      anc: LeiosAnnouncementToFocus
  ): F[Unit] =
    shared.outstanding.modify(_.announced(anc.fields, anc.onset)).flatMap(shared.wake.whenA(_))

  /** `pruneLeiosFetchToImmTip` (`Kernel.hs:643-670` at d6856cd1), after what the LeiosNotify side
    * holds until the immutable tip passes it (`leiosImmutableTipPruner`,
    * `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel.hs:1104-1128`).
    */
  def pruned[F[_], P](
      shared: LeiosFetchShared[F, P],
      central: LeiosChainSync.Central[F],
      immutableTip: Word64
  )(using F: Async[F]): F[Unit] =
    central.update(_.prunedToImmTip(immutableTip)) *>
      shared.announcements.update(_.pruned(immutableTip)) *>
      shared.txCache.evictOlderThan(immutableTip) *>
      shared.outstanding.update(_.prunedToImmTip(immutableTip)) *>
      shared.prunedPeers(immutableTip)

  /** The threads, for the life of the resource. The loop waits to be woken, decides, and waits out
    * the rest of [[LoopInterval]] since it was woken. The pruning follows `immutableTips`, the slot
    * of the ledger's immutable tip each time it moves, a slot past every `Word64` pruning nothing.
    *
    * The receipt tasks' scope encloses them ([[WriteReceipts.supervised]], as `withReceiptTasks`
    * encloses the workers, `withLeiosFetchWorkers`, `Kernel.hs:643-686` at ee9649b0): it ends after
    * them, and after the peers' clients, which run only while this resource is held. In it one
    * worker registers the queued announcements ([[registered]]) and one takes in the endorser
    * blocks the forge queued with `acquireForged` ([[LeiosFetchArrival.forged]]), each entry once
    * `central` is free: an entry is admitted while it is held, before its announcement is accepted
    * and relayed, which the reference makes one transaction, and nothing that comes of it may be
    * seen first. A write the store failed goes to `fatal`.
    *
    * None raises; an exception in any goes to `defect`, which stops the node, as the reference's
    * threads are linked to it (`forkLinkedThread`). So an announcement accepted or an endorser
    * block forged is acted on for as long as the node runs.
    */
  def run[F[_], P: Order, E](
      shared: LeiosFetchShared[F, P],
      central: LeiosChainSync.Central[F],
      env: LeiosFetchStaticEnv,
      currentSlot: F[Option[Word64]],
      forecasts: F[Forecasts[E]],
      immutableTips: Stream[F, BigInt],
      acquireForged: AnnouncedEb => F[F[Boolean]],
      fatal: LeiosStoreError => F[Unit],
      defect: Throwable => F[Unit]
  )(using F: Async[F]): Resource[F, Unit] =
    val deciding: F[Unit] =
      (shared.ready.take *> F.monotonic).flatMap { start =>
        step(shared, env, currentSlot, forecasts) *> F.monotonic.flatMap(end =>
          F.sleep((LoopInterval - (end - start)).max(Duration.Zero))
        )
      }
    val pruning: F[Unit] =
      immutableTips
        .evalMap(slot => Word64.from(slot).fold(_ => F.unit, pruned(shared, central, _)))
        .compile
        .drain
    val relayed: F[Unit] = central.update(identity)
    shared.receipts.supervised(
      relayed *> registered(shared, _),
      relayed *> acquireForged(_),
      shared.wake
    )(fatal, defect) *> Vector(
      deciding.foreverM[Unit],
      pruning
    ).traverse_(_.handleErrorWith(defect).background.void)
