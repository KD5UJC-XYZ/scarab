// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import cats.syntax.all.*
import munit.ScalaCheckSuite
import org.scalacheck.{Gen, Prop}
import xyz.kd5ujc.scarab.codec.Rational
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.ledger.state.StateAssertions.assertSame

class RewardPulserSuite extends ScalaCheckSuite:
  import RewardPulserFixture.*
  given ShelleyBasedEra[Conway] = ShelleyBasedEra.SConway

  private def result[A](e: Either[VocabError, A]): A =
    e.fold(e => fail(s"reward vocabulary: $e"), identity)
  private def pending(n: NewEpochState[Conway]): PulsingRewUpdate =
    result(Rewards.start(n.es, n.bprev, globals, n.epoch.toBigInt))

  property("completing any pulse partition has the same attributed rewards and exact pots") {
    Prop.forAll(Gen.choose(1, 200), Gen.choose(0, 220)) { (accounts, pulses) =>
      val n = rewarding(conway(5, accounts, 4))
      val initial = pending(n)
      val progressed =
        result((0 until pulses).toVector.foldLeftM(initial)((p, _) => Rewards.pulse(p)))
      assertSame(result(Rewards.complete(progressed)), result(Rewards.complete(initial)))
    }
  }

  test("two updates that differ in one reward's amount are equal to `equals` and not the same") {
    val update = result(Rewards.complete(pending(rewarding(conway(5, 41, 4)))))
    val (credential, paid) = update.rs.head
    val more =
      RewardSet(paid.rewards.toList.map(r => r.copy(rewardAmount = Coin(r.rewardAmount.value + 1))))
    val other = update.copy(rs = update.rs.updated(credential, more))
    assertEquals(other, update)
    val differ = intercept[munit.FailException](assertSame(other, update))
    assert(differ.getMessage.contains("rs["), differ.getMessage)
    assertSame(update.copy(rs = update.rs.updated(credential, RewardSet(paid.rewards))), update)
  }

  test("start freezes inputs and normal pulses consume at most the reference prefix") {
    val n = rewarding(conway(5, 41, 4))
    pending(n) match
      case PulsingRewUpdate.Pulsing(snapshot, p) =>
        assertEquals(p.size.value, 3L)
        assertEquals(p.answer, RewardAns.empty)
        assertEquals(p.remaining, n.es.snapshots.go.activeStake.entries)
        val advanced = result(Rewards.pulse(PulsingRewUpdate.Pulsing(snapshot, p)))
        advanced match
          case PulsingRewUpdate.Pulsing(s, next) =>
            assertSame(s, snapshot)
            assertEquals(next.free, p.free)
            assertEquals(next.remaining, p.remaining.drop(3))
            assert(
              next.answer.accumulated.nonEmpty,
              "control must exercise positive member rewards"
            )
            assert(next.answer.accumulated.size <= 3)
            assert(next.answer.recent.size <= 3)
          case other => fail(s"completed before its prefix: $other")
      case other => fail(s"start did work eagerly: $other")
  }

  test("CIP-23: the Leios layout's members are paid with the effective cost and margin from 12") {
    // `clamp = if pvMajor pv >= natVersion @12 then max else const` (cardano-ledger cf400247
    // `Shelley/Rewards.hs:305-308`): a member's reward is the one its pool's cost and margin, each
    // raised to the minimum, give; before 12, and in the 11.1 layout, the pool's own
    val (snapshot, p) = pending(rewarding(conway(5, 41, 4))) match
      case PulsingRewUpdate.Pulsing(s, p) => (s, p)
      case other                          => fail(s"not pulsing: $other")
    val highest = p.free.pools.valuesIterator.map(_.snapshot.cost.value).max
    val minimums = RewardFreeVars.Minimums.Leios(Coin(highest + 1000), Rational(1, 2))
    def major(n: Int) = result(ProtVer.fromBigInt(n, 0))
    // each account's rewards in full, amounts included (a reward set's equality is the
    // reference's `Set Reward`'s, by its order)
    def rewards(free: RewardFreeVars) =
      result(Rewards.complete(PulsingRewUpdate.Pulsing(snapshot, p.copy(free = free)))).rs.toVector
        .map((c, set) =>
          c -> set.rewards.toVector.map(r => (r.rewardType, r.rewardPool, r.rewardAmount))
        )
    val own = rewards(p.free.copy(protocolVersion = major(12)))
    val raised = p.free.pools.transform { (_, info) =>
      info.copy(snapshot =
        info.snapshot.copy(
          cost = Coin(highest + 1000),
          margin = info.snapshot.margin.max(Rational(1, 2))
        )
      )
    }
    val clamped = rewards(p.free.copy(protocolVersion = major(12), minimums = minimums))
    assertEquals(clamped, rewards(p.free.copy(protocolVersion = major(12), pools = raised)))
    assertNotEquals(clamped, own)
    assertEquals(
      rewards(p.free.copy(protocolVersion = major(11), minimums = minimums)),
      rewards(p.free.copy(protocolVersion = major(11)))
    )
    // the one place, for a leader as for a member
    assertEquals(minimums.effective(12, 5, Rational(1, 4)), (highest + 1000, Rational(1, 2)))
    assertEquals(minimums.effective(11, 5, Rational(1, 4)), (BigInt(5), Rational(1, 4)))
    assertEquals(
      minimums.effective(12, highest + 2000, Rational(3, 4)),
      (highest + 2000, Rational(3, 4))
    )
    assertEquals(
      RewardFreeVars.Minimums.Node11_1.effective(12, 5, Rational(1, 4)),
      (BigInt(5), Rational(1, 4))
    )
  }

  test("the last member pulse remains Pulsing and only the next call completes") {
    val n = rewarding(conway(5, 1, 1))
    val last = result(Rewards.pulse(pending(n)))
    last match
      case PulsingRewUpdate.Pulsing(_, p) => assert(p.remaining.isEmpty)
      case other                          => fail(s"last member call completed: $other")
    assert(result(Rewards.pulse(last)).isInstanceOf[PulsingRewUpdate.Complete])
  }

  test("immutable forks resume the same captured prefix independently") {
    val start = pending(rewarding(conway(5, 53, 4)))
    val a = result(Rewards.pulse(start))
    val b = result(Rewards.pulse(start))
    assertSame(a, b)
    val ahead = result(Rewards.pulse(a))
    assertSame(result(Rewards.complete(ahead)), result(Rewards.complete(b)))
    assertSame(result(Rewards.pulse(start)), a)
  }

  test("empty stake starts, then completes with unchanged monetary accounting") {
    val n = conway(5, 0, 1)
    val start = pending(n)
    assert(result(Rewards.pulse(start)).isInstanceOf[PulsingRewUpdate.Complete])
    assert(Rewards.complete(start).isRight)
  }

  test("unbounded pool counts and full positive Haskell Int pulse sizes are checked") {
    assertEquals(
      result(RewardBlockCount.fromBigInt((BigInt(1) << 80) + 7)).value,
      (BigInt(1) << 80) + 7
    )
    assert(RewardBlockCount.fromBigInt(-1) match {
      case Left(VocabError.Negative(VocabError.Kind.RewardBlockCount, _)) => true
      case _                                                              => false
    })
    assertEquals(result(RewardPulseSize.fromBigInt(Long.MaxValue)).value, Long.MaxValue)
    assert(RewardPulseSize.fromBigInt(0) match {
      case Left(VocabError.OutOfRange(VocabError.Kind.RewardPulseSize, _)) => true
      case _                                                               => false
    })
    assert(RewardPulseSize.fromBigInt(-1) match {
      case Left(VocabError.OutOfRange(VocabError.Kind.RewardPulseSize, _)) => true
      case _                                                               => false
    })
  }

  test("protocol version capture refuses overflow instead of narrowing BigInts") {
    assert(ProtVer.fromBigInt(BigInt(1) << 64, 0) match {
      case Left(VocabError.OutOfRange(VocabError.Kind.ProtocolMajor, _)) => true
      case _                                                             => false
    })
    assert(ProtVer.fromBigInt(10, BigInt(1) << 32) match {
      case Left(VocabError.OutOfRange(VocabError.Kind.ProtocolMinor, _)) => true
      case _                                                             => false
    })
    assert(ProtVer.fromBigInt(-1, 0) match {
      case Left(VocabError.OutOfRange(VocabError.Kind.ProtocolMajor, _)) => true
      case _                                                             => false
    })
    assert(ProtVer.fromBigInt(10, -1) match {
      case Left(VocabError.OutOfRange(VocabError.Kind.ProtocolMinor, _)) => true
      case _                                                             => false
    })
    assertEquals(
      ProtVer.fromBigInt(13, (BigInt(1) << 32) - 1),
      Right(ProtVer(Word64.fromUnsigned(13), Word64.fromUnsigned(0xffffffffL)))
    )
  }

  test("forced completion of twenty thousand captured members is stack safe") {
    val captured = pending(rewarding(conway(5, 20000, 4)))
    val completed = xyz.kd5ujc.scarab.ledger.PreprodDeepTx.onSmallStack {
      result(Rewards.complete(captured))
    }
    assert(completed.rs.size >= 20000, "wide control must retain positive member rewards")
    assertSame(result(Rewards.complete(captured)), completed)
  }

  test("invalid imported relative stake refuses only a member calculation that divides by it") {
    val initial = pending(rewarding(conway(5, 1, 1)))
    def withRelativeStake(value: xyz.kd5ujc.scarab.codec.Rational, distributable: Boolean) =
      initial match
        case PulsingRewUpdate.Pulsing(snapshot, p) =>
          val pools = p.free.pools.transform((_, info) =>
            info.copy(relativeStake = value, pot = if distributable then info.pot else coin(0))
          )
          PulsingRewUpdate.Pulsing(snapshot, p.copy(free = p.free.copy(pools = pools)))
        case _ => fail("expected a captured pulser")
    val zero = xyz.kd5ujc.scarab.codec.Rational.zero
    val negative = xyz.kd5ujc.scarab.codec.Rational(-1, 2)
    Vector(zero, negative).foreach { invalid =>
      val imported = withRelativeStake(invalid, true)
      assertEquals(Rewards.pulse(imported), Left(VocabError.InvalidRewardRelativeStake(invalid)))
      assertEquals(Rewards.complete(imported), Left(VocabError.InvalidRewardRelativeStake(invalid)))
    }
    val harmless = withRelativeStake(zero, false)
    assert(Rewards.pulse(harmless).isRight)
    assert(Rewards.complete(harmless).isRight)
  }
