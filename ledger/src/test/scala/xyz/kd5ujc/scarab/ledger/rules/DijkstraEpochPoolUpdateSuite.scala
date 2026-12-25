// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.ledger.{
  Credential as FlatCredential,
  GovActionId,
  PoolParams,
  RewardAccount,
  TestLedger,
  Vote
}
import xyz.kd5ujc.scarab.ledger.era.{
  DRepPulsingState,
  EraCertState,
  GovActionState,
  Proposals,
  Voter
}
import xyz.kd5ujc.scarab.ledger.era.dijkstra.{DijkstraCorpus, DijkstraProposals, DijkstraState}
import xyz.kd5ujc.scarab.ledger.era.rules.{DijkstraEpoch, EpochGovState, NewEpochGovState}
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.protocol.{ReferenceBuild, StateLayout}

/** Dijkstra's EPOCH for a pool that re-registers, ported from the reference's "Stake pools that
  * re-register" cases (cardano-ledger df9c5805
  * `eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/EpochSpec.hs:38-81`, ledger #6310):
  * POOLREAP leaves the future parameters pending, SNAP takes the mark snapshot with the pool's old
  * parameters, the fresh DRep pulser takes its copy of the pools, and POOLUPDATE adopts the new
  * parameters last (`Dijkstra/Rules/Epoch.hs:234-258`).
  *
  * The state is the empty one of the testnet's parameters with three pools, each with a delegator
  * whose account balance is its stake, and their reward accounts registered. One boundary takes the
  * mark snapshot; then pool 1 re-registers much as `changeParams` makes it (`EpochSpec.hs:154-170`,
  * cardano-ledger df9c5805: another VRF key hash and voting key, pledge and cost one more, margin
  * one half, one more owner), but for its reward account, which is kept here where the reference
  * registers a new one, its VRF and BLS key hash references recomputed as the reference's POOL
  * keeps them, and Dijkstra's EPOCH runs at three boundaries in a row.
  *
  * The running pulser's `dpStakePools` is not held: the node's pulser completes at the boundary
  * ([[xyz.kd5ujc.scarab.ledger.era.DRepPulsingState]]). It is observed through what ratification
  * uses the pools for (`EpochSpec.hs:63-81`): a pool that did not vote votes as its reward
  * account's DRep makes it (`defaultStakePoolVote`, from `reStakePools`). A motion of no confidence
  * that only pool 1's default vote can carry is ratified by the pulser started at the boundary that
  * adopts the new parameters exactly when the old reward account delegates to the
  * always-no-confidence DRep, and by the one started at the boundary after exactly when the new one
  * does. Not ported: the cases on owners and on rewards with the old margin.
  *
  * The votes of the pools that retire, which 12.0's POOLREAP removes, are the reference's "Stake
  * pools that retire" cases (`EpochSpec.hs:154-219`, cardano-ledger 89d02d31), on the votes the
  * proposals hold; the last, that a pool registered again has none, follows from the first.
  */
class DijkstraEpochPoolUpdateSuite extends FunSuite:
  private given ShelleyBasedEra[Dijkstra] = ShelleyBasedEra.SDijkstra
  private val certs = EraCertState.dijkstra
  private val accounts = DijkstraState.accounts

  private def right[E, A](e: Either[E, A]): A = e.fold(x => fail(x.toString), identity)

  private def bytes(n: Int, b: Int): Bytes = Bytes(Vector.fill(n)(b.toByte))
  private def credential(b: Int): Credential[Staking] =
    right(Convert.credential[Staking](FlatCredential.Key(bytes(28, b))))

  /** The testnet's parameters, a motion of no confidence carried by any pool stake voting yes and
    * no DRep stake.
    */
  private val params =
    val p = DijkstraCorpus.testnetStored
    p.copy(
      poolVotingThresholds =
        p.poolVotingThresholds.copy(motionNoConfidence = Rational(1, BigInt(10).pow(18))),
      drepVotingThresholds = p.drepVotingThresholds.copy(motionNoConfidence = Rational.zero)
    )

  private def poolParams(n: Int): PoolParams = PoolParams(
    bytes(28, n),
    bytes(32, n),
    100,
    340000000,
    Rational.zero,
    RewardAccount(0, FlatCredential.Key(bytes(28, 0x40 + n))),
    Set(bytes(28, 0x30 + n)),
    Bytes.empty,
    None
  )
  private def poolId(n: Int): KeyHash[StakePool] = right(Convert.keyHash[StakePool](bytes(28, n)))
  private def delegator(n: Int): Credential[Staking] = credential(0x20 + n)
  private def rewardAccount(n: Int): Credential[Staking] = credential(0x40 + n)

  private def registered(
      c: Credential[Staking],
      balance: Long,
      pool: Option[KeyHash[StakePool]]
  )(a: Accounts[Dijkstra]): Accounts[Dijkstra] =
    val fresh = accounts.mkConwayAccountState(CompactCoin.fromUnsigned(2000000L))
    val state = accounts.stakePoolDelegationAccountStateL.replace(pool)(
      accounts.balanceAccountStateL.replace(CompactCoin.fromUnsigned(balance))(fresh)
    )
    accounts.accountsMapL.modify(_.updated(c, state))(a)

  private def withAccounts(s: EpochGovState[Dijkstra])(
      f: Accounts[Dijkstra] => Accounts[Dijkstra]
  ): EpochGovState[Dijkstra] =
    val ls = s.es.ls
    val cert = certs.certDStateL.modify(ds => ds.copy(accounts = f(ds.accounts)))(ls.cert)
    s.copy(es = s.es.copy(ls = ls.copy[Dijkstra](cert = cert)))

  private def withPState(s: EpochGovState[Dijkstra])(f: PState => PState): EpochGovState[Dijkstra] =
    val ps = f(EraLedger.pState(s.es.ls))
    val keyed = PState.populateBlsKeyHashes(Translate.populateVRFKeyHashes(ps))
    s.copy(es = s.es.copy(ls = EraLedger.withPState(s.es.ls, keyed)))

  private def pState(s: EpochGovState[Dijkstra]): PState = EraLedger.pState(s.es.ls)

  private val e0 = EpochNo.fromUnsigned(10L)
  private def next(e: EpochNo): EpochNo = right(EpochNo.fromBigInt(e.toBigInt + 1))
  private val e1 = next(e0)
  private val e2 = next(e1)
  private val e3 = next(e2)
  private val e4 = next(e3)

  private def epoch(
      s: EpochGovState[Dijkstra],
      e: EpochNo,
      build: ReferenceBuild = ReferenceBuild.Leios
  ): EpochGovState[Dijkstra] =
    val globals =
      TestLedger.globals.copy(ledger = TestLedger.globals.ledger.copy(referenceBuild = build))
    right(Sts(DijkstraEpoch.sts)(globals, (), s, e))

  /** Three pools, each delegated to by its delegator with `n` thousand ada, after one boundary, in
    * the state layout of `build`.
    */
  private def startOf(build: ReferenceBuild): EpochGovState[Dijkstra] =
    val layout = StateLayout.of(build)
    val nes = Build.dijkstra(e0, params)
    val es = nes.es.copy(snapshots = SnapShots.emptyOf(layout))
    val s0 = EpochGovState(es, NewEpochGovState.record.get(nes))
    val pools = (1 to 3).map { n =>
      poolId(n) -> right(
        Convert.poolState(
          poolParams(n),
          PoolBlsKey.certified(layout),
          CompactCoin.fromUnsigned(500000000L),
          Sorted.set(List(delegator(n)))
        )
      )
    }
    val withPools = withPState(s0)(_.copy(stakePools = Sorted.map(pools)))
    val funded = withAccounts(withPools)(a =>
      (1 to 3).foldLeft(a)((a, n) =>
        registered(rewardAccount(n), 0L, None)(
          registered(delegator(n), n * 1000000000L, Some(poolId(n)))(a)
        )
      )
    )
    epoch(funded, e1, build)

  private val start: EpochGovState[Dijkstra] = startOf(ReferenceBuild.Leios)

  private val old = pState(start).stakePools(poolId(1))
  private val newVrfBytes = bytes(32, 0x5a)
  private val newVrf = right(VRFVerKeyHash.fromBytes(newVrfBytes))
  private val newBlsKey = BlsKey(bytes(96, 0x5b), bytes(48, 0x5c))
  private val newOwner = bytes(28, 0x5d)
  private val newMargin = Rational(1, 2)

  /** Pool 1's future parameters: `changeParams` (`EpochSpec.hs:337-352`, cardano-ledger 7e72138b)
    * with its reward account `account`.
    */
  private def reregister(
      s: EpochGovState[Dijkstra],
      account: FlatCredential = FlatCredential.Key(bytes(28, 0x41))
  ): EpochGovState[Dijkstra] =
    val p = poolParams(1)
    val changed = p.copy(
      vrfKeyHash = newVrfBytes,
      pledge = p.pledge + 1,
      cost = p.cost + 1,
      margin = newMargin,
      rewardAccount = RewardAccount(0, account),
      owners = p.owners + newOwner
    )
    val future = right(
      Convert.stakePoolParams(changed, PoolParamsBlsKey.Leios(Some(newBlsKey)), None)
    )
    withPState(s)(ps => ps.copy(future = ps.future.updated(poolId(1), future)))

  private val b1 = epoch(reregister(start), e2)
  private val b2 = epoch(b1, e3)
  private val b3 = epoch(b2, e4)

  test("adopt their new parameters at the next epoch boundary") {
    val ps = pState(b1)
    val adopted = ps.stakePools(poolId(1))
    assertEquals(adopted.vrf, newVrf)
    assertEquals(adopted.margin, newMargin)
    assertEquals(adopted.pledge, Coin(101))
    assertEquals(adopted.cost, Coin(340000001))
    assertEquals(adopted.owners.map(_.bytes).toSet, Set(bytes(28, 0x31), newOwner))
    assertEquals(adopted.deposit, old.deposit)
    assertEquals(adopted.delegators, old.delegators)
    assertEquals(ps.future.size, 0)
    // the old keys released and the new in use, as the reference recomputes them
    assert(!ps.vrfKeyHashes.contains(old.vrf))
    assertEquals(ps.vrfKeyHashes, Translate.populateVRFKeyHashes(ps).vrfKeyHashes)
    assertEquals(ps.blsKeyHashes, PState.populateBlsKeyHashes(ps).blsKeyHashes)
  }

  test("a new voting key is registered at the epoch after the boundary that adopts it") {
    // `mkStakePoolState (succ e)`, `Dijkstra/Rules/PoolUpdate.hs:76-88`, cardano-ledger df9c5805
    assertEquals(
      pState(b1).stakePools(poolId(1)).blsKey,
      PoolBlsKey.Leios(Some(BlsKeyState(newBlsKey.key, e3)))
    )
  }

  test(
    "are in the mark snapshot with their new parameters from the epoch boundary after the next one"
  ) {
    // `expectMarkParams` (`EpochSpec.hs:97-108, 428-440`, cardano-ledger 7e72138b)
    val mark1 = b1.es.snapshots.mark.pools(poolId(1))
    assertEquals(mark1.vrf, old.vrf)
    assertEquals(mark1.blsKey, old.blsKey)
    assertEquals(mark1.pledge, old.pledge)
    assertEquals(mark1.cost, old.cost)
    assertEquals(mark1.margin, old.margin)
    assertEquals(PoolDistr.of(b1.es.snapshots.mark).distribution(poolId(1)).vrf, old.vrf)
    val mark2 = b2.es.snapshots.mark.pools(poolId(1))
    assertEquals(mark2.vrf, newVrf)
    assertEquals(mark2.blsKey, pState(b1).stakePools(poolId(1)).blsKey)
    assertEquals(mark2.pledge, Coin(101))
    assertEquals(mark2.cost, Coin(340000001))
    assertEquals(mark2.margin, newMargin)
    assertEquals(PoolDistr.of(b2.es.snapshots.mark).distribution(poolId(1)).vrf, newVrf)
  }

  test("use their new VRF key for leader election from the third epoch boundary on") {
    // `expectLeaderVrf`, the set snapshot's (`EpochSpec.hs:110-123, 452-457`, cardano-ledger
    // 7e72138b)
    def leader(s: EpochGovState[Dijkstra]) =
      PoolDistr.of(s.es.snapshots.set).distribution(poolId(1)).vrf
    assertEquals(leader(b1), old.vrf)
    assertEquals(leader(b2), old.vrf)
    assertEquals(leader(b3), newVrf)
  }

  // the pulser's pools: a motion of no confidence that pool 1's default vote alone can carry

  private val motionId = GovActionId(bytes(32, 0x77), 0)

  /** `s` with a motion of no confidence that no one voted on, returning its deposit to pool 1's
    * reward account.
    */
  private def withMotion(s: EpochGovState[Dijkstra]): EpochGovState[Dijkstra] =
    assertEquals(s.gov.cgsProposals.pRoots.grCommittee.prRoot, None)
    // `proposal_procedure`: [deposit, reward account, [3, null], anchor]
    val raw = right(
      Bytes.fromHex(
        "84" + "00" + "581d" + "e0" + bytes(28, 0x41).hex + "8203f6" + "8260" + "5820" +
          "00" * 32
      )
    )
    val node = DijkstraCorpus.cbor(raw).getOrElse(fail("the proposal's CBOR"))
    val gas = GovActionState[Dijkstra](
      motionId,
      Sorted.empty,
      Sorted.empty,
      Sorted.empty,
      right(DijkstraProposals.proposal(node)),
      e1,
      e4
    )
    val proposals = Proposals
      .proposalsAddAction(gas, s.gov.cgsProposals)
      .getOrElse(fail("the motion is not added"))
    s.copy(gov = s.gov.copy(cgsProposals = proposals))

  private def votesNoConfidence(c: Credential[Staking])(a: Accounts[Dijkstra]): Accounts[Dijkstra] =
    accounts.accountsMapL.modify(
      _.updatedWith(c)(
        _.map(accounts.dRepDelegationAccountStateL.replace(Some(DRep.DRepAlwaysNoConfidence)))
      )
    )(a)

  /** Whether the pulser started at the next boundary ratifies the motion. */
  private def ratified(s: EpochGovState[Dijkstra]): Boolean =
    DRepPulsingState
      .extractDRepPulsingState(epoch(s, e2).gov.cgsDRepPulsingState)
      .rsEnacted
      .exists(_.gasId == motionId)

  /** Whether the pulser started at the boundary after the next ratifies the motion. */
  private def ratifiedAfter(s: EpochGovState[Dijkstra]): Boolean =
    DRepPulsingState
      .extractDRepPulsingState(epoch(epoch(s, e2), e3).gov.cgsDRepPulsingState)
      .rsEnacted
      .exists(_.gasId == motionId)

  test(
    "vote by default according to their new reward account from the epoch boundary after the next one"
  ) {
    // the fresh pulser takes its copy of the stake pools before POOLUPDATE (`rotateSnapshots`,
    // `Dijkstra/Rules/Epoch.hs:234-245`, cardano-ledger df9c5805; `EpochSpec.hs:63-81`); at
    // 7e72138b it took it after
    val motion = withMotion(start)
    val oldVotesNoConfidence = withAccounts(motion)(votesNoConfidence(rewardAccount(1)))
    // the old reward account carries the motion while the pool keeps it, and only it
    assert(!ratified(motion))
    assert(ratified(oldVotesNoConfidence))
    // re-registered with an unregistered reward account, which votes no by default: the pulser of
    // the boundary that adopts it still sees the old account, which carries the motion
    val unregistered = FlatCredential.Key(bytes(28, 0x6e))
    assert(ratified(reregister(oldVotesNoConfidence, unregistered)))
    // re-registered with a reward account delegated to the always-no-confidence DRep: not carried
    // at the boundary that adopts it, carried at the one after
    val other = FlatCredential.Key(bytes(28, 0x6f))
    val otherVotesNoConfidence = withAccounts(motion)(a =>
      votesNoConfidence(credential(0x6f))(registered(credential(0x6f), 0L, None)(a))
    )
    assert(!ratified(otherVotesNoConfidence))
    assert(!ratified(reregister(otherVotesNoConfidence, other)))
    assert(ratifiedAfter(reregister(otherVotesNoConfidence, other)))
  }

  // the votes of the pools that retire: "Stake pools that retire" (`EpochSpec.hs:154-219`,
  // cardano-ledger 89d02d31)

  private val drep = right(Convert.credential[DRepRole](FlatCredential.Key(bytes(28, 0x71))))

  /** `s` with the votes on the motion of the three pools and a DRep. */
  private def withVotes(s: EpochGovState[Dijkstra]): EpochGovState[Dijkstra] =
    val voted = withMotion(s)
    val votes = List(
      Voter.StakePoolVoter(poolId(1)) -> Vote.Yes,
      Voter.StakePoolVoter(poolId(2)) -> Vote.No,
      Voter.StakePoolVoter(poolId(3)) -> Vote.Abstain,
      Voter.DRepVoter(drep) -> Vote.Yes
    )
    voted.copy(gov =
      voted.gov.copy(cgsProposals = votes.foldLeft(voted.gov.cgsProposals) {
        case (ps, (voter, vote)) => Proposals.proposalsAddVote(voter, vote, motionId, ps)
      })
    )

  private def retiring(s: EpochGovState[Dijkstra], at: (Int, EpochNo)*): EpochGovState[Dijkstra] =
    withPState(s)(_.copy(retiring = Sorted.map(at.map((n, e) => poolId(n) -> e))))

  private def poolVotes(s: EpochGovState[Dijkstra]): Map[KeyHash[StakePool], Vote] =
    Proposals
      .proposalsLookupId(motionId, s.gov.cgsProposals)
      .getOrElse(fail("the motion is gone"))
      .gasStakePoolVotes
      .toMap

  private def drepVotes(s: EpochGovState[Dijkstra]): Map[Credential[DRepRole], Vote] =
    Proposals
      .proposalsLookupId(motionId, s.gov.cgsProposals)
      .getOrElse(fail("the motion is gone"))
      .gasDRepVotes
      .toMap

  test("12.0: pools that retire lose their votes at the epoch boundary they retire at") {
    val build = ReferenceBuild.Release12_0
    val voted = retiring(withVotes(startOf(build)), 1 -> e2, 2 -> e3)
    val after1 = epoch(voted, e2, build)
    assertEquals(pState(after1).stakePools.keySet, Set(2, 3).map(poolId))
    assertEquals(poolVotes(after1), Map(poolId(2) -> Vote.No, poolId(3) -> Vote.Abstain))
    assertEquals(drepVotes(after1), Map(drep -> Vote.Yes))
    val after2 = epoch(after1, e3, build)
    assertEquals(poolVotes(after2), Map(poolId(3) -> Vote.Abstain))
    assertEquals(drepVotes(after2), Map(drep -> Vote.Yes))
  }

  test("the Leios build: pools that retire keep their votes") {
    val build = ReferenceBuild.Leios
    val voted = retiring(withVotes(startOf(build)), 1 -> e2)
    val after = epoch(voted, e2, build)
    assertEquals(pState(after).stakePools.keySet, Set(2, 3).map(poolId))
    assertEquals(poolVotes(after), poolVotes(voted))
  }

  test("12.0: a pool that no longer retires keeps its vote") {
    val build = ReferenceBuild.Release12_0
    // a re-registration removes the retirement (POOL), so POOLREAP finds none at the boundary
    val voted = withVotes(startOf(build))
    assertEquals(poolVotes(epoch(voted, e2, build)), poolVotes(voted))
  }
