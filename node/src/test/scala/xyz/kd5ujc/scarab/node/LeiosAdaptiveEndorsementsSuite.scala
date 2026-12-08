// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{IO, Ref}
import fs2.Stream
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.consensus.{Anchor, BlockRef, VolatileChain}
import xyz.kd5ujc.scarab.crypto.bls.RbHash
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.node.LeiosAdaptiveEndorsements.{Config, Env, Sample, Tip}
import xyz.kd5ujc.scarab.node.mempool.EbCapacityScale
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** `runAdaptiveEndorsements` (`Ouroboros/Consensus/Leios/AdaptiveEndorsements.hs:110-188`,
  * ouroboros-consensus d6856cd1): when it samples, and what it moves the share to.
  */
class LeiosAdaptiveEndorsementsSuite extends FailsOnUncaught:
  private def hash(n: Int): Bytes = Bytes(Vector.fill(32)(n.toByte))
  private def point(slot: Long, n: Int): EbPoint =
    EbPoint(Word64.fromUnsigned(slot), EbHash.fromBytes(hash(n)))

  /** A state is what its tip announced; a block in `slot` could certify it from slot `gap` on. */
  private final case class Fake(caught: Boolean, reachedBy: Set[Bytes], certifiableFrom: BigInt)
      extends Env[IO, Option[EbPoint]]:
    def caughtUp: IO[Boolean] = IO.pure(caught)
    def announced(state: Option[EbPoint]): Option[EbPoint] = state
    def certifiable(state: Option[EbPoint], slot: BigInt): Boolean = slot >= certifiableFrom
    def reached(announcer: RbHash): IO[Boolean] = IO.pure(reachedBy.contains(announcer.bytes))

  private def tip(n: Int, slot: Long, previous: Option[Int], announced: Option[EbPoint]) =
    Tip(hash(n), BigInt(slot), previous.map(hash), announced)

  private def run(env: Fake, tips: List[Option[Tip[Option[EbPoint]]]]) =
    for
      scale <- Ref.of[IO, EbCapacityScale](EbCapacityScale.full)
      samples <- Ref.of[IO, Vector[Sample]](Vector.empty)
      _ <- LeiosAdaptiveEndorsements.run[IO, Option[EbPoint]](
        Config.default,
        env,
        Stream.emits(tips),
        scale,
        s => samples.update(_ :+ s)
      )
      s <- scale.get
      traced <- samples.get
    yield (s, traced)

  private val announcing = tip(1, 100, None, Some(point(100, 9)))

  test("only a retained header supplies a tip, with its own state and direct predecessor") {
    val origin = VolatileChain.genesis[Option[EbPoint]](2, None)
    val first = BlockRef(100, hash(1), 1)
    val second = BlockRef(120, hash(2), 2)
    val one = origin.copy(blocks = Vector(first -> announcing.state))
    val two = one.copy(blocks = one.blocks :+ (second -> None))
    val anchored =
      two.copy(anchor = Anchor(Some(first), announcing.state), blocks = two.blocks.tail)
    assertEquals(Tip.of(origin), None)
    assertEquals(Tip.of(one), Some(announcing))
    assertEquals(Tip.of(two), Some(tip(2, 120, Some(1), None)))
    assertEquals(Tip.of(anchored), Tip.of(two))
  }

  test("rolling back to an anchor leaves the last observed header for the next selection") {
    val anchor = BlockRef(100, hash(1), 1)
    val first = BlockRef(120, hash(2), 2)
    val next = BlockRef(140, hash(3), 3)
    val sibling = BlockRef(150, hash(4), 2)
    val firstPoint = point(120, 8)
    val selected = VolatileChain[Option[EbPoint]](
      2,
      Anchor(Some(anchor), announcing.state),
      Vector(first -> Some(firstPoint))
    )
    val rolled = selected.rollback(anchor.point).fold(e => fail(e.toString), identity)
    assertEquals(Tip.of(rolled), None)
    val extended = selected.copy(blocks = selected.blocks :+ (next -> None))
    val switched = rolled.copy(blocks = Vector(sibling -> Option.empty[EbPoint]))
    val env = Fake(true, Set.empty, 110)
    // Across an anchor-only observation, the next header may extend the last observed one, or
    // appear on another branch. Only the former samples that header's announcement.
    for
      resumed <- run(env, List(selected, rolled, extended).map(Tip.of))
      forked <- run(env, List(selected, rolled, switched).map(Tip.of))
    yield
      assertEquals(resumed._2, Vector(Sample(firstPoint, true, false, 0.8)))
      assertEquals(forked, (EbCapacityScale.full, Vector.empty[Sample]))
  }

  test("a missed quorum the next block could have certified cuts the share") {
    run(Fake(true, Set.empty, 110), List(Some(announcing), Some(tip(2, 120, Some(1), None)))).map {
      (scale, traced) =>
        assertEquals(traced, Vector(Sample(point(100, 9), true, false, 0.8)))
        assertEquals(scale, EbCapacityScale.clamped(LeiosAdaptiveEndorsements.exact(0.8)))
    }
  }

  test("a quorum reached steps back, held at the whole capacity") {
    run(Fake(true, Set(hash(1)), 110), List(Some(announcing), Some(tip(2, 105, Some(1), None))))
      .map((scale, traced) =>
        assertEquals(traced, Vector(Sample(point(100, 9), false, true, 1.0)))
        assertEquals(scale, EbCapacityScale.full)
      )
  }

  test("a miss the next block came too early to certify leaves the share, and is traced") {
    run(Fake(true, Set.empty, 110), List(Some(announcing), Some(tip(2, 105, Some(1), None))))
      .map((scale, traced) =>
        assertEquals(traced, Vector(Sample(point(100, 9), false, false, 1.0)))
        assertEquals(scale, EbCapacityScale.full)
      )
  }

  test("nothing is sampled while syncing, on a switch, on the same tip, or with no announcement") {
    val next = Some(tip(2, 120, Some(1), None))
    for
      syncing <- run(Fake(false, Set.empty, 110), List(Some(announcing), next))
      switched <- run(
        Fake(true, Set.empty, 110),
        List(Some(announcing), Some(tip(3, 120, Some(7), None)))
      )
      same <- run(Fake(true, Set.empty, 110), List(Some(announcing), Some(announcing), None))
      silent <- run(
        Fake(true, Set.empty, 110),
        List(Some(tip(1, 100, None, None)), next)
      )
    yield List(syncing, switched, same, silent).foreach((scale, traced) =>
      assertEquals(traced, Vector.empty)
      assertEquals(scale, EbCapacityScale.full)
    )
  }

  test("the share moves on from what each sample left") {
    val second = tip(2, 120, Some(1), Some(point(120, 8)))
    run(
      Fake(true, Set.empty, 110),
      List(Some(announcing), Some(second), Some(tip(3, 140, Some(2), None)))
    ).map((_, traced) => assertEquals(traced.map(_.capacityScale), Vector(0.8, 0.8 * 0.8)))
  }

  test("a Double is read as its exact binary value, as toRational reads it") {
    assertEquals(LeiosAdaptiveEndorsements.exact(0.5), Rational(1, 2))
    assertEquals(LeiosAdaptiveEndorsements.exact(1.0), Rational.one)
    // 0.1 is not one tenth in binary
    assert(LeiosAdaptiveEndorsements.exact(0.1) != Rational(1, 10))
    assertEquals(
      LeiosAdaptiveEndorsements.exact(0.1),
      Rational(BigInt("3602879701896397"), BigInt(2).pow(55))
    )
  }
