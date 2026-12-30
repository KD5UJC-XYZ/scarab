// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.engine

import munit.ScalaCheckSuite
import org.scalacheck.{Gen, Test}
import org.scalacheck.Prop.forAll
import xyz.kd5ujc.scarab.consensus.{ChainSelection, SelectView}
import xyz.kd5ujc.scarab.ledger.Header
import xyz.kd5ujc.scarab.ledger.state.{Hash32, ShelleyBasedEra}
import xyz.kd5ujc.scarab.protocol.ChainSync.{Point, UInt64}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** The chains: what they keep, what they share, and which is preferred. */
class SelectionSuite extends ScalaCheckSuite:
  import HeaderKit.*

  override def scalaCheckTestParameters: Test.Parameters =
    super.scalaCheckTestParameters.withMinSuccessfulTests(60)

  private val net = Net(ShelleyBasedEra.SConway, rollbackLimit = 3)
  private val s: Selection = net.start

  private def fork(from: Selection, back: Int): Candidate =
    val points = Points.of(from.immutableTip) +: from.blocks.map(_.point)
    right(from.forkAt(points(points.size - 1 - back)))

  private def tipOf(selection: Selection): Candidate = fork(selection, 0)

  private def grown(from: Selection, pool: Pool, slots: BigInt*): Selection =
    slots.foldLeft(from)((ours, slot) =>
      right(ours.adopt(net.grow(tipOf(ours), pool, slot))).selection
    )

  private def switch(preference: Either[NotComparable, Preference]): Preference.Switch =
    right(preference) match
      case s: Preference.Switch => s
      case Preference.Keep      => fail("kept")

  private def slots(selection: Selection): Vector[BigInt] = selection.blocks.map(_.slot)

  test("no candidate block after the shared one: the selection stays") {
    val ours = grown(s, one, 1, 2)
    assertEquals(ours.compare(tipOf(ours)), Right(Preference.Keep))
    assertEquals(ours.compare(fork(ours, 1)), Right(Preference.Keep))
    assertEquals(s.compare(net.origin), Right(Preference.Keep))
  }

  test("a selection with no block after its immutable tip loses to any other chain") {
    val candidate = net.grow(net.origin, one, 1)
    assertEquals(
      switch(s.compare(candidate)),
      Preference.Switch(Point.Origin, 0, ReasonForSwitch.Longer(None, 0))
    )
    val tip = right(candidate.checkpoint(Points.of(candidate.tip)))
    val started = right(Selection.start(net.context, tip))
    assertEquals(started.blocks, Vector.empty)
    assertEquals(started.immutableTip, candidate.tip)
    assertEquals(
      switch(started.compare(net.grow(tipOf(started), one, 2))).reason,
      ReasonForSwitch.Longer(Some(0), 1)
    )
  }

  test("a chain started from a state that disagrees is not comparable, and an equal one is") {
    val other = net.startOf(right(Hash32.fromBytes(bytes(6, 32))))
    val foreign = net.grow(tipOf(other), one, 1)
    val shared = NotComparable.OtherState(Point.Origin)
    assertEquals(s.intersection(foreign), Left(shared))
    assertEquals(s.compare(foreign), Left(shared))
    assertEquals(s.adopt(foreign).map(_.immutable), Left(shared))
    // started again from its own checkpoint
    val ours = grown(s, one, 1, 2)
    val again = right(
      Selection.start(net.context, right(ours.checkpoint(ours.blocks(0).point)))
    )
    val candidate = net.grow(tipOf(again), two, 3, 4)
    assertEquals(switch(ours.compare(candidate)).depth, 1)
    assertEquals(slots(right(ours.adopt(candidate)).selection), Vector[BigInt](1, 3, 4))
  }

  test("a candidate longer than the limit, forked one block deep") {
    val ours = grown(s, one, 1, 2, 3)
    val candidate = net.grow(fork(ours, 1), two, 4, 5, 6, 7, 8, 9)
    val preferred = switch(ours.compare(candidate))
    assertEquals(preferred.depth, 1)
    assertEquals(preferred.rollbackTo, ours.blocks(1).point)
    assertEquals(preferred.reason, ReasonForSwitch.Longer(Some(2), 7))
    val adopted = right(ours.adopt(candidate))
    assertEquals(slots(adopted.selection), Vector(BigInt(7), BigInt(8), BigInt(9)))
    assertEquals(adopted.selection.immutableTip.map(_.slot), Some(BigInt(6)))
    assertEquals(adopted.immutable.map(_.slot), Vector[BigInt](1, 2, 4, 5, 6))
  }

  test("a fork at the limit is comparable, and one past it is not") {
    val three = grown(s, one, 1, 2, 3)
    val candidate = net.grow(fork(three, 3), two, 4, 5, 6, 7)
    assertEquals(switch(three.compare(candidate)).depth, 3)
    val four = grown(three, one, 8)
    assertEquals(four.immutableTip.map(_.slot), Some(BigInt(1)))
    assertEquals(four.compare(candidate), Left(NotComparable.NoSharedBlock))
    assertEquals(four.intersection(candidate), Left(NotComparable.NoSharedBlock))
    assertEquals(four.adopt(candidate).left.toOption, Some(NotComparable.NoSharedBlock))
  }

  test("a fork that has become immutable, with a later block still shared") {
    val ours = grown(s, one, 1, 2)
    // the candidate leaves the origin with the selection's own blocks, made again
    val candidate = net.grow(net.origin, one, 1, 2, 9, 10, 11)
    val later = grown(ours, one, 3, 4)
    assertEquals(later.immutableTip.map(_.slot), Some(BigInt(1)))
    val preferred = switch(later.compare(candidate))
    assertEquals(preferred.rollbackTo, ours.blocks(1).point)
    assertEquals(preferred.depth, 2)
  }

  test("a candidate of a branch the selection has left since") {
    val ours = grown(s, one, 1, 2)
    val candidate = net.grow(tipOf(ours), one, 3, 4)
    val other = right(ours.adopt(net.grow(fork(ours, 1), two, 5, 6))).selection
    assertEquals(slots(other), Vector[BigInt](1, 5, 6))
    val preferred = switch(other.compare(candidate))
    assertEquals(preferred.rollbackTo, ours.blocks(0).point)
    assertEquals(preferred.depth, 2)
    assertEquals(preferred.reason, ReasonForSwitch.Longer(Some(2), 3))
  }

  test("a branch taken after another: the same states as taken at once") {
    val ours = grown(s, one, 1)
    val left = net.grow(tipOf(ours), one, 2, 3)
    val direct = net.grow(tipOf(ours), two, 4, 5)
    val detour = right(right(ours.adopt(left)).selection.adopt(direct)).selection
    val at = Points.of(direct.tip)
    assertEquals(right(detour.checkpoint(at)), right(direct.checkpoint(at)))
    assertEquals(slots(detour), Vector[BigInt](1, 4, 5))
    // a detour that made a block of its own immutable leaves no way back
    val long = right(ours.adopt(net.grow(tipOf(ours), one, 2, 3, 6, 7))).selection
    assertEquals(long.compare(direct), Left(NotComparable.NoSharedBlock))
  }

  test("points that are not kept") {
    val ours = grown(s, one, 1, 2, 3, 4)
    val gone = Point.Origin
    val elsewhere = Point.Block(UInt64.saturating(9), ours.blocks(0).hash)
    Vector(gone, elsewhere).foreach { point =>
      assertEquals(ours.forkAt(point).left.toOption, Some(ForkError(point)))
      assertEquals(ours.checkpoint(point), Left(ForkError(point)))
      assertEquals(tipOf(ours).rollback(point).left.toOption, Some(ForkError(point)))
      assertEquals(tipOf(ours).checkpoint(point), Left(ForkError(point)))
    }
  }

  test("a candidate rolled back goes on as if it had not gone further") {
    val candidate = net.grow(net.origin, one, 1, 2, 3)
    val back = right(candidate.rollback(candidate.blocks(1).point))
    assertEquals(back.blocks, candidate.blocks.take(2))
    val again = net.grow(back, one, 3)
    assertEquals(again.blocks, candidate.blocks)
    val at = Points.of(again.tip)
    assertEquals(right(again.checkpoint(at)), right(candidate.checkpoint(at)))
  }

  test("a candidate belongs to the context of its selection") {
    val other = Net(ShelleyBasedEra.SConway, rollbackLimit = 3)
    assertEquals(s.compare(other.origin), Left(NotComparable.OtherContext))
    assertEquals(s.adopt(other.origin).left.toOption, Some(NotComparable.OtherContext))
  }

  test("a newer certificate of one issuer in one slot, and a lower VRF output") {
    def block(slot: Int, pool: Pool, sequence: Int): Candidate =
      valid(
        net.origin.extend(
          net.anchor(None),
          pool.signed(net.era, net.fields(net.origin, slot, pool, sequence = sequence))
        )
      )
    val old = right(s.adopt(block(1, one, 0))).selection
    assertEquals(
      switch(old.compare(block(1, one, 1))).reason,
      ReasonForSwitch.HigherOCert(0, 1)
    )
    val newer = right(s.adopt(block(1, one, 1))).selection
    assertEquals(newer.compare(block(1, one, 0)), Right(Preference.Keep))
    def between(a: Candidate, b: Candidate): Vector[Preference] =
      Vector(
        right(right(s.adopt(a)).selection.compare(b)),
        right(right(s.adopt(b)).selection.compare(a))
      )
    // two issuers in near slots: one of the two is preferred, by its output
    between(block(1, one, 0), block(2, two, 0)).filterNot(_ == Preference.Keep) match
      case Vector(Preference.Switch(_, 1, ReasonForSwitch.VRFTiebreak(ours, theirs))) =>
        assert(theirs.compareTo(ours) < 0)
      case other => fail(s"$other")
    // six slots apart, Conway compares no outputs
    assertEquals(
      between(block(1, one, 0), block(7, two, 0)),
      Vector(Preference.Keep, Preference.Keep)
    )
  }

  /** The headers of a chain's own making, decoded as the node has them. */
  private def headers(
      on: Net[?],
      from: Candidate,
      pool: Pool,
      at: Vector[Int]
  ): (Candidate, Vector[Header]) =
    at.foldLeft((from, Vector.empty[Header])) { case ((chain, done), slot) =>
      val sent = pool.signed(on.era, on.fields(chain, slot, pool))
      val next = valid(chain.extend(on.anchor(chain.tip), sent))
      (next, done :+ right(Header.fromRaw(on.era, sent.bytes, ReferenceBuild.Release11_1)))
    }

  // the node's own decision on the same chains: a regression check, not evidence of the reference
  property("the preference is ChainSelection.decide's on generated forks") {
    val cases = for
      conway <- Gen.oneOf(true, false)
      ours <- Gen.choose(0, 4)
      shared <- Gen.choose(0, ours)
      theirs <- Gen.choose(0, 4)
      gap <- Gen.choose(1, 7)
    yield (conway, ours, shared, theirs, gap)
    forAll(cases) { (conway, ours, shared, theirs, gap) =>
      val on: Net[?] = if conway then net5 else mary5
      val (ourChain, ourHeaders) = headers(on, on.origin, one, Vector.tabulate(ours)(_ + 1))
      val selection = right(on.start.adopt(ourChain)).selection
      val common = right(ourChain.rollback(Points.of(ourChain.blocks.take(shared).lastOption)))
      val (candidate, own) =
        headers(on, common, two, Vector.tabulate(theirs)(i => shared + gap + i))
      val decided = ChainSelection.decide(
        ChainSelection.tiebreakerFor(on.era),
        ChainSelection.Local(
          Point.Origin,
          SelectView(-1, 0, None, 0, None),
          ourHeaders.map(h => ChainSelection.LocalBlock(h.point, SelectView.of(h)))
        ),
        ChainSelection.Candidate(Point.Origin, ourHeaders.take(shared) ++ own)
      )
      right(selection.compare(candidate)) match
        case Preference.Keep => assertEquals(decided, ChainSelection.Decision.Keep)
        case Preference.Switch(rollbackTo, depth, _) =>
          assertEquals(decided, ChainSelection.Decision.Switch(rollbackTo, depth, own))
    }
  }

  private lazy val net5 = Net(ShelleyBasedEra.SConway)
  private lazy val mary5 = Net(ShelleyBasedEra.SMary)
