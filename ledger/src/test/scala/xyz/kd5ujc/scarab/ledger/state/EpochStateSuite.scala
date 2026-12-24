// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.state

import cats.kernel.laws.discipline.EqTests
import cats.syntax.all.*
import monocle.law.discipline.{IsoTests, LensTests, PrismTests}
import munit.DisciplineSuite
import org.scalacheck.{Arbitrary, Cogen, Gen}
import scala.collection.immutable.SortedMap
import scala.compiletime.testing.typeCheckErrors
import xyz.kd5ujc.scarab.codec.Rational
import xyz.kd5ujc.scarab.ledger.Utxo
import xyz.kd5ujc.scarab.ledger.state.EpochStateGen.{*, given}
import xyz.kd5ujc.scarab.ledger.state.LedgerStateGen.{*, given}
import xyz.kd5ujc.scarab.ledger.state.VocabularyGen.{*, given}

/** The top of the mirror: instances, the lenses and isomorphisms (Monocle laws), and the derived
  * parts of the snapshots.
  */
class EpochStateSuite extends DisciplineSuite:
  import EpochStateSuite.Canonical

  given Cogen[SnapShot] = cogenHash
  given Cogen[SnapShots] = cogenHash
  given Cogen[PoolDistr] = cogenHash
  // A value that holds a likelihood is hashed with its likelihoods normalised, as `Eq` compares
  // them: a cogen of the raw weights would let the functions `EqTests` generates tell apart two
  // values whose likelihoods differ by a constant, which `Eq` counts as equal, and `antiSymmetryEq`
  // would then fail on them.
  given Cogen[NonMyopic] = cogenHash[NonMyopic].contramap(Canonical.nonMyopic)
  given Cogen[RewardUpdate] = cogenHash[RewardUpdate].contramap(Canonical.rewardUpdate)
  given Cogen[PulsingRewUpdate] = cogenHash[PulsingRewUpdate].contramap(Canonical.pulsing)
  given Cogen[Option[PulsingRewUpdate]] =
    cogenHash[Option[PulsingRewUpdate]].contramap(_.map(Canonical.pulsing))
  given Cogen[BlocksMade] = cogenHash
  given Cogen[ChainAccountState] = cogenHash
  given Cogen[EpochNo] = cogenHash
  given Cogen[(Coin, Coin)] = cogenHash
  given blocksCogen: Cogen[SortedMap[KeyHash[StakePool], Word64]] = cogenHash
  given conwayEsCogen: Cogen[EpochState[Conway]] =
    cogenHash[EpochState[Conway]].contramap(Canonical.epochState)
  given conwayNesCogen: Cogen[NewEpochState[Conway]] =
    cogenHash[NewEpochState[Conway]].contramap(Canonical.newEpochState)
  given babbageNesCogen: Cogen[NewEpochState[Babbage]] =
    cogenHash[NewEpochState[Babbage]].contramap(Canonical.newEpochState)
  given conwayLsCogen: Cogen[LedgerState[Conway]] = cogenHash
  given babbageLsCogen: Cogen[LedgerState[Babbage]] = cogenHash
  given babbageEsCogen: Cogen[EpochState[Babbage]] =
    cogenHash[EpochState[Babbage]].contramap(Canonical.epochState)
  given Cogen[ConwayGovState] = cogenHash
  given Cogen[ConwayAccounts] = cogenHash
  given poolsCogen: Cogen[SortedMap[KeyHash[StakePool], StakePoolState]] = cogenHash
  given drepsCogen: Cogen[SortedMap[Credential[DRepRole], DRepState]] = cogenHash
  given Cogen[Coin] = cogenHash
  given nonZeroCoinCogen: Cogen[NonZero[Coin]] = cogenHash
  given Arbitrary[xyz.kd5ujc.scarab.ledger.Proposals] = Arbitrary(
    org.scalacheck.Gen.const(xyz.kd5ujc.scarab.ledger.Proposals.empty)
  )

  // instances, by record and by the witness
  checkAll("Eq[SnapShots]", EqTests[SnapShots].eqv)
  checkAll("Eq[PoolDistr]", EqTests[PoolDistr].eqv)
  checkAll("Eq[NonMyopic]", EqTests[NonMyopic].eqv)
  checkAll("Eq[RewardUpdate]", EqTests[RewardUpdate].eqv)
  checkAll("Eq[PulsingRewUpdate]", EqTests[PulsingRewUpdate].eqv)
  checkAll("Eq[BlocksMade]", EqTests[BlocksMade].eqv)
  checkAll("Eq[EpochState[Conway]]", EqTests[EpochState[Conway]].eqv)
  checkAll("Eq[NewEpochState[Conway]]", EqTests[NewEpochState[Conway]].eqv)
  checkAll("Eq[NewEpochState[Babbage]]", EqTests[NewEpochState[Babbage]].eqv)
  // Reward sets of one or two rewards of one pool, either type and two amounts: two of them often
  // hold the same type and pool with different amounts, and three are often equal. The cogen shows
  // the members whole in ascending order, which is what `Eq[RewardSet]` compares, so two sets it
  // counts as equal perturb a seed alike.
  checkAll(
    "Eq[RewardSet]", {
      val pool = key[StakePool](1)
      val reward = Gen
        .zip(Gen.oneOf(RewardType.values.toSeq), Gen.oneOf(coin(1), coin(2)))
        .map(Reward(_, pool, _))
      given Arbitrary[RewardSet] =
        Arbitrary(Gen.choose(1, 2).flatMap(Gen.listOfN(_, reward)).map(RewardSet(_)))
      given Cogen[RewardSet] = cogenShow
      EqTests[RewardSet].eqv
    }
  )

  // isomorphisms: the two records that are exactly a pair or a map
  checkAll("BlocksMade.iso", IsoTests(BlocksMade.iso))
  checkAll("ChainAccountState.pair", IsoTests(ChainAccountState.pair))

  // a prism: the completed form of a reward update
  checkAll("PulsingRewUpdate.complete", PrismTests(PulsingRewUpdate.complete))

  // lenses: a field of each record, composed Conway paths through the three levels
  checkAll("SnapShots.mark", LensTests(SnapShots.mark))
  checkAll("SnapShots.fee", LensTests(SnapShots.fee))
  checkAll("PoolDistr.totalActiveStake", LensTests(PoolDistr.totalActiveStake))
  checkAll("NonMyopic.rewardPot", LensTests(NonMyopic.rewardPot))
  checkAll("RewardUpdate.nonMyopic", LensTests(RewardUpdate.nonMyopic))
  checkAll("EpochState.nonMyopic", LensTests(EpochState.nonMyopic[Conway]))
  checkAll("NewEpochState.es", LensTests(NewEpochState.es[Conway]))
  checkAll("NewEpochState.ru", LensTests(NewEpochState.ru[Conway]))
  checkAll("NewEpochState.ledger[Conway]", LensTests(NewEpochState.ledger[Conway]))
  checkAll("NewEpochState.ledger[Babbage]", LensTests(NewEpochState.ledger[Babbage]))
  checkAll("ConwayNewEpochState.gov", LensTests(ConwayNewEpochState.gov))
  checkAll("ConwayNewEpochState.pools", LensTests(ConwayNewEpochState.pools))
  checkAll("ConwayNewEpochState.dreps", LensTests(ConwayNewEpochState.dreps))
  checkAll("ConwayNewEpochState.accounts", LensTests(ConwayNewEpochState.accounts))
  checkAll("ConwayNewEpochState.treasury", LensTests(ConwayNewEpochState.treasury))
  checkAll("ConwayNewEpochState.snapshots", LensTests(ConwayNewEpochState.snapshots))
  checkAll("ConwayEpochState.mark", LensTests(ConwayEpochState.mark))

  private def key[R <: KeyRole](b: Int): KeyHash[R] =
    KeyHash
      .fromBytes[R](xyz.kd5ujc.scarab.codec.Bytes.fromArray(Array.fill(28)(b.toByte)))
      .toOption
      .get

  private def coin(n: Long): Coin = Coin(BigInt(n))
  private def compact(n: Long): CompactCoin = CompactCoin.fromUnsigned(n)
  private val vrf: VRFVerKeyHash =
    VRFVerKeyHash
      .fromBytes(xyz.kd5ujc.scarab.codec.Bytes.fromArray(Array.fill(32)(7.toByte)))
      .toOption
      .get

  private def poolSnap(stake: Long, delegators: Long): StakePoolSnapShot =
    StakePoolSnapShot(
      compact(stake),
      Rational(1, 2),
      Sorted.emptySet,
      Coin.zero,
      vrf,
      PoolBlsKey.Node11_1,
      Coin.zero,
      Coin.zero,
      Rational.zero,
      Word64.fromUnsigned(delegators),
      Credential.KeyHashObj[Staking](key[Staking](1))
    )

  test("the cogen of a non-myopic state sees only what its Eq compares") {
    val pool = key[StakePool](1)
    val one = NonMyopic(Sorted.map(List(pool -> Likelihood(Vector(LogWeight(1f))))), coin(5))
    val shifted = NonMyopic(Sorted.map(List(pool -> Likelihood(Vector(LogWeight(2.5f))))), coin(5))
    val seed = org.scalacheck.rng.Seed(956L)
    assert(one === shifted, "the two states differ by a constant likelihood shift")
    assertNotEquals(one, shifted, "the two states are not the same value")
    assertEquals(
      Cogen[NonMyopic].perturb(seed, one),
      Cogen[NonMyopic].perturb(seed, shifted),
      "the seed each state perturbs"
    )
  }

  test("a likelihood equals its normalisation, as Haskell's Eq does") {
    val a = Likelihood(Vector(LogWeight(1f), LogWeight(2f), LogWeight(3f)))
    val shifted = Likelihood(Vector(LogWeight(11f), LogWeight(12f), LogWeight(13f)))
    val other = Likelihood(Vector(LogWeight(1f), LogWeight(2f), LogWeight(4f)))
    assert(a === shifted)
    assert(a =!= other)
    assertEquals(a.normalised, Likelihood(Vector(LogWeight(0f), LogWeight(1f), LogWeight(2f))))
    assert(Likelihood(Vector.empty) === Likelihood(Vector.empty))
  }

  test("a reward set orders members above leaders, then by pool, and ignores the amount") {
    val p1 = key[StakePool](1)
    val p2 = key[StakePool](2)
    val member1 = Reward(RewardType.MemberReward, p1, coin(5))
    val leader2 = Reward(RewardType.LeaderReward, p2, coin(6))
    val leader1 = Reward(RewardType.LeaderReward, p1, coin(7))
    val member2 = Reward(RewardType.MemberReward, p2, coin(8))
    val set = RewardSet(List(member2, member1, leader2, leader1))
    assertEquals(set.rewards.toList, List(leader1, leader2, member1, member2))
    // the same type and pool is the same element, whatever the amount (the first one stays)
    val twice = RewardSet(List(member1, member1.copy(rewardAmount = coin(99))))
    assertEquals(twice.rewards.size, 1)
    assert(Reward.ordering.compare(member1, member1.copy(rewardAmount = coin(99))) == 0)
    assert(member1 =!= member1.copy(rewardAmount = coin(99)))
  }

  test("reward sets are equal when their members are, amounts included, as the reference's") {
    val p1 = key[StakePool](1)
    val p2 = key[StakePool](2)
    def member(pool: KeyHash[StakePool], n: Long) = Reward(RewardType.MemberReward, pool, coin(n))
    def leader(pool: KeyHash[StakePool], n: Long) = Reward(RewardType.LeaderReward, pool, coin(n))
    val one = RewardSet(List(member(p1, 1)))
    val two = RewardSet(List(member(p1, 2)))
    assert(one =!= two, "member rewards of one pool with the amounts 1 and 2")
    assert(
      RewardSet(List(leader(p1, 1))) =!= RewardSet(List(leader(p1, 2))),
      "leader rewards of one pool with the amounts 1 and 2"
    )
    val pair = RewardSet(List(leader(p2, 3), member(p1, 4)))
    assert(
      pair =!= RewardSet(List(leader(p2, 3), member(p1, 5))),
      "two rewards, of which the member reward differs in its amount"
    )
    assert(pair === RewardSet(List(member(p1, 4), leader(p2, 3))), "the same two, in either order")
    assert(one =!= RewardSet(List(member(p1, 1), leader(p1, 1))), "one member and two")
    assert(RewardSet.empty === RewardSet(Nil), "two empty sets")
    assertEquals(
      one.firstDifference(two).map(d => (d.path.render, d.left, d.right)),
      Some(("", one.show, two.show)),
      "the difference of the two sets, shown with their amounts"
    )
  }

  test("a reward update, pulsing or complete, differs where only a reward amount does") {
    val pool = key[StakePool](1)
    val account = Credential.KeyHashObj[Staking](key[Staking](3))
    def rewards(n: Long) =
      Sorted.map(List(account -> RewardSet(List(Reward(RewardType.LeaderReward, pool, coin(n))))))
    val update = RewardUpdate.empty.copy(rs = rewards(1))
    val changed = RewardUpdate.empty.copy(rs = rewards(2))
    val at = s"[${account.show}]"
    assert(update =!= changed, "the reward updates")
    assertEquals(update.firstDifference(changed).map(_.path.render), Some(s"rs$at"))
    val complete: PulsingRewUpdate = PulsingRewUpdate.Complete(update)
    val completeChanged: PulsingRewUpdate = PulsingRewUpdate.Complete(changed)
    assert(complete =!= completeChanged, "the completed updates")
    assertEquals(
      complete.firstDifference(completeChanged).map(_.path.render),
      Some(s"update.rs$at")
    )
    val seed = org.scalacheck.rng.Seed(1057L)
    val params = Gen.Parameters.default
    val snapshot = Arbitrary.arbitrary[RewardSnapShot].pureApply(params, seed)
    val pulser = Arbitrary.arbitrary[RewardPulser].pureApply(params, seed)
    def pulsing(leaders: Long, recent: Long): PulsingRewUpdate =
      PulsingRewUpdate.Pulsing(
        snapshot.copy(leaders = rewards(leaders)),
        pulser.copy(answer = pulser.answer.copy(recent = rewards(recent)))
      )
    assert(pulsing(1, 1) =!= pulsing(2, 1), "the pulsing updates, by their leader rewards")
    assertEquals(
      pulsing(1, 1).firstDifference(pulsing(2, 1)).map(_.path.render),
      Some(s"snapshot.leaders$at")
    )
    assert(pulsing(1, 1) =!= pulsing(1, 2), "the pulsing updates, by their recent rewards")
    assertEquals(
      pulsing(1, 1).firstDifference(pulsing(1, 2)).map(_.path.render),
      Some(s"pulser.answer.recent$at")
    )
  }

  test("the total active stake is the sum, and one lovelace when there is none") {
    val d = StakeWithDelegation(NonZero.from(compact(3)).toOption.get, key[StakePool](1))
    val e = StakeWithDelegation(NonZero.from(compact(4)).toOption.get, key[StakePool](2))
    val active = ActiveStake(
      Sorted.map(
        List(
          Credential.KeyHashObj[Staking](key[Staking](1)) -> d,
          Credential.KeyHashObj[Staking](key[Staking](2)) -> e
        )
      )
    )
    assertEquals(active.total.value.value, coin(7).value)
    assertEquals(SnapShot.empty.totalActiveStake.value.value, BigInt(1))
    assertEquals(PoolDistr.empty.totalActiveStake.value.value, BigInt(1))
  }

  test("the pool distribution of a snapshot leaves out the pools without delegators") {
    val kept = key[StakePool](1)
    val dropped = key[StakePool](2)
    val snap = SnapShot(
      ActiveStake.empty,
      Sorted.map(List(kept -> poolSnap(10, 3), dropped -> poolSnap(20, 0)))
    )
    val distr = PoolDistr.of(snap)
    assertEquals(distr.distribution.keys.toList, List(kept))
    assertEquals(
      distr.distribution(kept),
      IndividualPoolStake(Rational(1, 2), compact(10), vrf)
    )
    assertEquals(
      SnapShots(
        snap,
        SnapShot.empty,
        SnapShot.empty,
        Coin.zero,
        SnapShots.Layout.Node11_1
      ).markPoolDistr,
      distr
    )
    assertEquals(SnapShots.empty.markPoolDistr, PoolDistr.empty)
  }

  test(
    "the epoch state of each era is the era's, with the stashed AVVM addresses only in Shelley"
  ) {
    val shelleyLedger = LedgerState[Shelley](
      shelleyCert,
      UTxOState[Shelley](
        UtxoTables(Utxo.empty),
        Coin.zero,
        Coin.zero,
        shelleyGov,
        shelleyInstant,
        Coin.zero
      ),
      None
    )
    val allegraLedger = LedgerState[Allegra](
      shelleyCert,
      UTxOState[Allegra](
        UtxoTables(Utxo.empty),
        Coin.zero,
        Coin.zero,
        shelleyGov,
        shelleyInstant,
        Coin.zero
      ),
      None
    )
    val es = EpochState[Shelley](
      ChainAccountState(Coin.zero, Coin.zero),
      shelleyLedger,
      SnapShots.empty,
      NonMyopic.empty
    )
    val stashed = NewEpochState[Shelley](
      EpochNo.fromUnsigned(0L),
      BlocksMade.empty,
      BlocksMade.empty,
      es,
      None,
      NewEpochState.Layout.Node11_1(PoolDistr.empty),
      UtxoTables(Utxo.empty)
    )
    assert(stashed === stashed)
    val after = NewEpochState[Allegra](
      EpochNo.fromUnsigned(0L),
      BlocksMade.empty,
      BlocksMade.empty,
      EpochState[Allegra](es.chainAccount, allegraLedger, es.snapshots, es.nonMyopic),
      None,
      NewEpochState.Layout.Node11_1(PoolDistr.empty),
      ()
    )
    assert(after === after)
    assert(typeCheckErrors("summon[StashedAVVM[Shelley] =:= Unit]").nonEmpty)
    assertEquals(typeCheckErrors("summon[StashedAVVM[Allegra] =:= Unit]"), Nil)
    assert(
      typeCheckErrors(
        "NewEpochState[Allegra](EpochNo.fromUnsigned(0L), BlocksMade.empty, BlocksMade.empty, EpochState[Allegra](es.chainAccount, allegraLedger, es.snapshots, es.nonMyopic), None, NewEpochState.Layout.Node11_1(PoolDistr.empty), UtxoTables(Utxo.empty))"
      ).nonEmpty
    )
    assert(
      typeCheckErrors(
        "NewEpochState[Shelley](EpochNo.fromUnsigned(0L), BlocksMade.empty, BlocksMade.empty, es, None, NewEpochState.Layout.Node11_1(PoolDistr.empty), ())"
      ).nonEmpty
    )
  }

  test("a block count map keeps the Haskell order of the pools") {
    val made = BlocksMade(
      Sorted.map(List(key[StakePool](9) -> Word64.zero, key[StakePool](2) -> Word64.max))
    )
    assertEquals(made.blocks.keys.toList, List(key[StakePool](2), key[StakePool](9)))
    assertEquals(BlocksMade.iso.get(BlocksMade.iso.reverseGet(made.blocks)), made.blocks)
  }

  test("the chain account is the pair treasury, reserves") {
    val c = ChainAccountState(coin(3), coin(4))
    assertEquals(ChainAccountState.pair.get(c), (coin(3), coin(4)))
    assertEquals(
      ChainAccountState.pair.reverseGet((coin(1), coin(2))),
      ChainAccountState(coin(1), coin(2))
    )
  }

object EpochStateSuite:
  /** A value with every likelihood normalised, as `Eq[Likelihood]` compares it (`Likelihood` in
    * `Rewards.scala`): two values that differ only in likelihoods shifted by a constant have the
    * same canonical form. Nothing else in the value is changed.
    */
  object Canonical:
    def likelihoods(
        held: SortedMap[KeyHash[StakePool], Likelihood]
    ): SortedMap[KeyHash[StakePool], Likelihood] =
      held.transform((_, likelihood) => likelihood.normalised)

    def nonMyopic(state: NonMyopic): NonMyopic = NonMyopic.likelihoods.modify(likelihoods)(state)

    def rewardUpdate(update: RewardUpdate): RewardUpdate =
      RewardUpdate.nonMyopic.modify(nonMyopic)(update)

    def pulsing(update: PulsingRewUpdate): PulsingRewUpdate = update match
      case PulsingRewUpdate.Pulsing(snapshot, pulser) =>
        PulsingRewUpdate.Pulsing(
          snapshot.copy(
            nonMyopic = nonMyopic(snapshot.nonMyopic),
            likelihoods = likelihoods(snapshot.likelihoods)
          ),
          pulser
        )
      case PulsingRewUpdate.Complete(complete) => PulsingRewUpdate.Complete(rewardUpdate(complete))

    def epochState[E <: EraTag](state: EpochState[E]): EpochState[E] =
      EpochState.nonMyopic[E].modify(nonMyopic)(state)

    def newEpochState[E <: EraTag](state: NewEpochState[E]): NewEpochState[E] =
      NewEpochState.es[E].modify(epochState)(NewEpochState.ru[E].modify(_.map(pulsing))(state))
