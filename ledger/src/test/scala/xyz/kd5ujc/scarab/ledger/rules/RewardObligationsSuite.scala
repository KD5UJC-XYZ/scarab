// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Rational
import xyz.kd5ujc.scarab.ledger.rules.NativeRewardFixture.*
import xyz.kd5ujc.scarab.ledger.state.*

/** Obligations of the rewards of an epoch (#937): which pools earn when the overlay schedule makes
  * the blocks, and what the boundary does with an update that does not balance.
  */
class RewardObligationsSuite extends FunSuite:
  private val one = pool(1)
  private val ten = pool(10)
  private val none = pool(20)
  private val Reserves = BigInt(10000000000000L)

  /** Three pools of the same stake, each of one delegator that is its own reward account, that made
    * 1, 10 and no blocks, under a decentralisation parameter `d`.
    */
  private def rewardsAt(d: Rational): Map[Credential[Staking], BigInt] =
    val ids = Vector(one -> cred(1), ten -> cred(10), none -> cred(20))
    val go = snapshot(
      ids.map((_, c) => c -> Supply / 10),
      ids.toMap.map((id, c) => c -> id),
      Sorted.map(ids.map((id, c) => id -> stakePool(c)))
    )
    val nes = state[Alonzo](6, go, Vector(one -> 1, ten -> 10), ids.map(_._2), Reserves)
    val gov = nes.es.ls.utxo.gov
    val ls = nes.es.ls
    val under = nes.copy(es =
      nes.es.copy(ls =
        ls.copy[Alonzo](utxo =
          ls.utxo.copy[Alonzo](gov = gov.copy(prevPParams = gov.prevPParams.copy(d = d)))
        )
      )
    )
    rewards(under, globals(1000, Rational(1, 2)))

  // `mkPoolRewardInfo` looks the pool up in the blocks made first, and one that is not there gets
  // no `PoolRewardInfo`, whatever `d` (`Shelley/Rewards.hs:351-358`, cardano-ledger f649f975);
  // from `d >= 0.8` `mkApparentPerformance` is 1 for the others, however many blocks they made
  // (`Shelley/Rewards.hs:86-97`), and the epoch's own performance is 1 as well
  // (`Shelley/LedgerState/PulsingReward.hs:133-138`).
  test(
    "at d >= 0.8 a pool with no block earns nothing, one with a block the same as one with ten"
  ) {
    // the pot is 4/5 of 3/1000 of the reserves; each pool's stake is relative to what is not in
    // them, under the saturation of 1/3, and the pledge is nothing: R / (1 + a0) * sigma
    val pot = Reserves * 3 / 1000 * 4 / 5
    val sigma = Rational(Supply / 10, Supply - Reserves)
    val full = (Rational(pot) / Rational(13, 10) * sigma).floor
    assertEquals(rewardsAt(Rational(4, 5)), Map(cred(1) -> full, cred(10) -> full))
    assertEquals(rewardsAt(Rational(9, 10)), Map(cred(1) -> full, cred(10) -> full))
  }

  test("under d = 0.8 the blocks count, and a pool with none earns nothing either") {
    // 105 blocks are expected, (1 - d) f of 1000 slots, and 11 are made: 11/105 of 3/1000 of the
    // reserves (`Shelley/LedgerState/PulsingReward.hs:120-141`, cardano-ledger f649f975)
    val drawn = Reserves * 3 * 11 / (1000 * 105)
    val pot = drawn - drawn / 5
    val sigma = Rational(Supply / 10, Supply - Reserves)
    val full = (Rational(pot) / Rational(13, 10) * sigma).floor
    // 1/11 and 10/11 of the blocks for a third of the active stake (`mkApparentPerformance`)
    def earned(blocks: Int) = (Rational(blocks * 3, 11) * Rational(full)).floor
    assertEquals((earned(1), earned(10)), (BigInt(52758976), BigInt(527589769)))
    assertEquals(
      rewardsAt(Rational(79, 100)),
      Map(cred(1) -> earned(1), cred(10) -> earned(10))
    )
  }

  /** The boundary of a state whose complete reward update adds 5 to the treasury, takes 7 from the
    * fees and pays 11 to a registered account and 13 to one that is not, with nothing to pay for
    * it: 22 more than there was.
    */
  private def unbalanced[E <: EraTag](name: String, major: Int)(using ShelleyBasedEra[E]): Unit =
    // `updateRewards` only asserts that the update balances (`Shelley/Rules/NewEpoch.hs:233-241`,
    // `Conway/Rules/NewEpoch.hs:204-212`, cardano-ledger f649f975); the libraries' `asserts` flag
    // is off by default (`cardano-ledger-conway.cabal:27-29`), so the update is applied as it is
    test(s"a reward update that does not balance is applied as it stands ($name)") {
      val nes = state[E](major, SnapShot.empty, Vector.empty, Vector(cred(1)), Reserves, fee = 100)
      def reward(n: BigInt) = RewardSet(Vector(Reward(RewardType.MemberReward, one, coin(n))))
      val update = RewardUpdate(
        DeltaCoin(5),
        DeltaCoin(0),
        Sorted.map(Vector(cred(1) -> reward(11), cred(2) -> reward(13))),
        DeltaCoin(-7),
        NonMyopic.empty
      )
      val pending = nes.copy(ru = Some(PulsingRewUpdate.Complete(update)))
      val after = boundary(pending, globals(1000, Rational(1, 2)))
      assertEquals(after.epoch.toBigInt, nes.epoch.toBigInt + 1)
      assertEquals(after.es.chainAccount, ChainAccountState(coin(5 + 13), coin(Reserves)))
      assertEquals(after.es.ls.utxo.fees, coin(93))
      assertEquals(balance(after, cred(1)), BigInt(11))
      assertEquals(total(after) - total(nes), BigInt(22))
    }

  unbalanced[Alonzo]("Alonzo", 6)
  unbalanced[Conway]("Conway", 10)
