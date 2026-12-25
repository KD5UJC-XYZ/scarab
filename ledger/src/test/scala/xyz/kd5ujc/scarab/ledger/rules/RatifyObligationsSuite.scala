// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.ledger as node
import xyz.kd5ujc.scarab.ledger.{
  Committee,
  DRepVotingThresholds,
  GovAction,
  GovActionId,
  GovActionState,
  PoolVotingThresholds,
  Proposal,
  Proposals,
  RewardAccount,
  TestLedger,
  Vote
}
import xyz.kd5ujc.scarab.ledger.TestLedger.{key, Key}
import xyz.kd5ujc.scarab.ledger.rules.ObligationFixture.*
import xyz.kd5ujc.scarab.ledger.state.*

/** The edges of Conway's RATIFY (#938) through the native state: each case is one proposal, the
  * stake that votes on it and the boundary into epoch 6, whose ratification is read from the state
  * it leaves (`setFreshDRepPulsingState`, `Conway/Governance.hs:458-516`, cardano-ledger f649f975).
  * The stakes and thresholds are chosen so that each misreading of the rule lands on the other side
  * of the threshold.
  */
class RatifyObligationsSuite extends FunSuite:
  private val alice = key()

  /** A pool of `stake` ada, its vote, and the DRep its reward account delegates to. */
  private final case class Pool(
      stake: Int,
      vote: Option[Vote] = None,
      default: Option[DRep] = None
  )

  /** A DRep of `stake` ada, its vote and the last epoch it is active in. */
  private final case class Voting(stake: Int, vote: Option[Vote], expiry: Int = 100)

  /** A committee member's vote and the last epoch of its term, with its hot key authorised. */
  private final case class Member(vote: Option[Vote], term: Int)

  private enum Verdict:
    case Enacted, Expired, Waiting

  private val action = GovActionId(Bytes(Vector.fill(32)(1)), 0)

  /** What the boundary into epoch 6 makes of `proposal`, active until `expires`. */
  private def verdict(
      proposal: GovAction,
      pp: node.ProtocolParams,
      pools: Vector[Pool] = Vector.empty,
      dreps: Vector[Voting] = Vector.empty,
      committee: Option[(Vector[Member], Rational)] = Some((Vector.empty, Rational.zero)),
      expires: Int = 100
  ): Verdict =
    // a pool's reward account is not its operator's credential
    val operators = pools.map((_, key(), key()))
    // a DRep and the account that delegates to it
    val voters = dreps.map((_, key(), key()))
    val members = committee.fold(Vector.empty)(_._1).map((_, key(), key()))
    def drep(k: Key) = cred[DRepRole](k) match
      case Credential.KeyHashObj(h)    => DRep.DRepKeyHash(h)
      case Credential.ScriptHashObj(h) => DRep.DRepScriptHash(h)
    val poolStake = operators.flatMap((p, op, rewards) =>
      Vector(
        cred[Staking](rewards) -> account(drep = p.default),
        cred[Staking](key()) -> account(balance = p.stake * Ada).copy(pool = Some(poolId(op)))
      )
    )
    val drepStake = voters.map((v, k, staker) =>
      cred[Staking](staker) -> account(balance = v.stake * Ada, drep = Some(drep(k)))
    )
    def votes[A](cast: Vector[(Option[Vote], A)]): Map[A, Vote] =
      cast.collect { case (Some(v), who) => who -> v }.toMap
    val held = GovActionState(
      action,
      votes(members.map((m, _, hot) => m.vote -> hot.credential)),
      votes(voters.map((v, k, _) => v.vote -> k.credential)),
      votes(operators.map((p, op, _) => p.vote -> op.hash)),
      Proposal(1000 * Ada, RewardAccount(0, alice.credential), proposal),
      1,
      expires
    )
    val start = state(
      funds(alice, 1),
      accounts = poolStake ++ drepStake,
      pools = operators.map((_, op, rewards) => poolParams(op, rewards) -> 500 * Ada),
      dreps = voters.map((v, k, staker) =>
        cred[DRepRole](k) ->
          drepState(v.expiry).copy(delegators = Sorted.set(Vector(cred[Staking](staker))))
      ),
      proposals = Proposals(Vector(held), node.PrevIds()),
      committee = committee.map((_, quorum) =>
        Committee(members.map((m, cold, _) => cold.credential -> BigInt(m.term)).toMap, quorum)
      ),
      committeeState = members.map((_, cold, hot) =>
        cred[ColdCommittee](cold) ->
          CommitteeAuthorization.CommitteeHotCredential(cred[HotCommittee](hot))
      ),
      pp = pp
    )
    val indexed = ConwayNewEpochState.pools.modify(
      _.transform((id, p) =>
        p.copy(delegators = Sorted.set(poolStake.collect {
          case (c, a) if a.pool.contains(id) => c
        }))
      )
    )(start)
    val ratify = boundary(indexed).es.ls.utxo.gov.drepPulsing.ratify
    (ratify.enacted.map(_.id), ratify.expired) match
      case (Vector(`action`), none) if none.isEmpty      => Verdict.Enacted
      case (Vector(), expired) if expired == Set(action) => Verdict.Expired
      case (Vector(), none) if none.isEmpty              => Verdict.Waiting
      case other                                         => fail(s"unexpected ratification: $other")

  private val pools = PoolVotingThresholds.zero
  private val dreps = DRepVotingThresholds.zero
  private def poolsAsk(t: PoolVotingThresholds, major: Int = 10) =
    pparams(major).copy(poolVotingThresholds = t)
  private val yes = Some(Vote.Yes)
  private val no = Some(Vote.No)

  private val noConfidence = GovAction.NoConfidence(None)
  private val updateCommittee =
    GovAction.UpdateCommittee(None, Set.empty, Map.empty, Rational(1, 2))
  private val hardFork = GovAction.HardFork(None, 11, 0)
  // the maximum transaction size, of the security group: the pools vote on it
  private val security =
    GovAction.ParameterChange(None, TestLedger.conwayUpdate(3 -> 20000), None)

  // `spoAcceptedRatio` and `defaultStakePoolVote` (`Conway/Rules/Ratify.hs:195-226`,
  // `Conway/Governance.hs:560-577`, cardano-ledger f649f975)

  test(
    "a silent pool whose account delegates to AlwaysNoConfidence votes yes on that motion only"
  ) {
    val voting = Vector(Pool(40, default = Some(DRep.DRepAlwaysNoConfidence)), Pool(60))
    def motion(threshold: Rational) =
      verdict(noConfidence, poolsAsk(pools.copy(motionNoConfidence = threshold)), voting)
    // 40 of 100: as a no it is 0 of 100, as an abstention 0 of 60
    assertEquals(motion(Rational(2, 5)), Verdict.Enacted)
    assertEquals(motion(Rational(41, 100)), Verdict.Waiting)
    // on another action it is a no, 60 of 100: as an abstention or a yes it is all of them
    def update(threshold: Rational) =
      verdict(
        updateCommittee,
        poolsAsk(pools.copy(committeeNormal = threshold)),
        voting.updated(1, Pool(60, yes))
      )
    assertEquals(update(Rational(3, 5)), Verdict.Enacted)
    assertEquals(update(Rational(61, 100)), Verdict.Waiting)
  }

  test("a silent pool whose account delegates to AlwaysAbstain abstains, but not on a hard fork") {
    val voting =
      Vector(Pool(40, default = Some(DRep.DRepAlwaysAbstain)), Pool(35, yes), Pool(25, no))
    // 35 of 60: as a no it is 35 of 100
    def update(threshold: Rational) =
      verdict(updateCommittee, poolsAsk(pools.copy(committeeNormal = threshold)), voting)
    assertEquals(update(Rational(7, 12)), Verdict.Enacted)
    assertEquals(update(Rational(3, 5)), Verdict.Waiting)
    def fork(threshold: Rational) =
      verdict(hardFork, poolsAsk(pools.copy(hardForkInitiation = threshold)), voting)
    assertEquals(fork(Rational(7, 20)), Verdict.Enacted)
    assertEquals(fork(Rational(7, 12)), Verdict.Waiting)
  }

  test(
    "a silent pool abstains in the bootstrap phase, except on a hard fork, and is a no after it"
  ) {
    val voting = Vector(Pool(40), Pool(35, yes), Pool(25, no))
    def change(major: Int, threshold: Rational) =
      verdict(security, poolsAsk(pools.copy(securityGroup = threshold), major), voting)
    // 35 of 60 before protocol version 10, 35 of 100 from it
    assertEquals(change(9, Rational(7, 12)), Verdict.Enacted)
    assertEquals(change(9, Rational(3, 5)), Verdict.Waiting)
    assertEquals(change(10, Rational(7, 12)), Verdict.Waiting)
    assertEquals(change(10, Rational(7, 20)), Verdict.Enacted)
    def fork(threshold: Rational) =
      verdict(
        GovAction.HardFork(None, 10, 0),
        poolsAsk(pools.copy(hardForkInitiation = threshold), 9),
        voting
      )
    assertEquals(fork(Rational(7, 12)), Verdict.Waiting)
    assertEquals(fork(Rational(7, 20)), Verdict.Enacted)
  }

  // `votingStakePoolThresholdInternal` and `votingDRepThresholdInternal`: the threshold of an
  // UpdateCommittee is the normal one if there is a committee, else the one of no confidence
  // (`Conway/Governance/Internal.hs:397-401, 501-527`, cardano-ledger f649f975)
  test("the thresholds of a committee update are chosen by whether there is a committee") {
    val low = Rational(1, 4)
    val high = Rational(3, 4)
    val present = Some((Vector.empty[Member], Rational.zero))
    val halfPools = Vector(Pool(50, yes), Pool(50, no))
    val halfDReps = Vector(Voting(50, yes), Voting(50, no))
    def byPools(committee: Option[(Vector[Member], Rational)], normal: Rational, none: Rational) =
      verdict(
        updateCommittee,
        poolsAsk(pools.copy(committeeNormal = normal, committeeNoConfidence = none)),
        pools = halfPools,
        committee = committee
      )
    def byDReps(committee: Option[(Vector[Member], Rational)], normal: Rational, none: Rational) =
      verdict(
        updateCommittee,
        pparams().copy(drepVotingThresholds =
          dreps.copy(committeeNormal = normal, committeeNoConfidence = none)
        ),
        dreps = halfDReps,
        committee = committee
      )
    for by <- Vector(byPools, byDReps) do
      assertEquals(by(present, low, high), Verdict.Enacted)
      assertEquals(by(present, high, low), Verdict.Waiting)
      assertEquals(by(None, high, low), Verdict.Enacted)
      assertEquals(by(None, low, high), Verdict.Waiting)
  }

  // `ratifyTransition` looks at the expiry only of an action it does not enact, and an action is
  // expired from the epoch after `gasExpiresAfter` (`Conway/Rules/Ratify.hs:335-359`,
  // cardano-ledger f649f975)
  test("an accepted action past its expiry is enacted; one that is not accepted expires after it") {
    def constitution(vote: Option[Vote], expires: Int) =
      verdict(
        GovAction.NewConstitution(None, None),
        pparams().copy(drepVotingThresholds = dreps.copy(updateToConstitution = Rational(1, 2))),
        dreps = Vector(Voting(100, vote)),
        expires = expires
      )
    assertEquals(constitution(yes, 5), Verdict.Enacted)
    assertEquals(constitution(no, 5), Verdict.Expired)
    assertEquals(constitution(no, 6), Verdict.Waiting)
  }

  // `reCurrentEpoch > drepExpiry` (`Conway/Rules/Ratify.hs:266-268`, cardano-ledger f649f975)
  test("a DRep whose expiry is the current epoch still counts, and not one epoch later") {
    def constitution(expiry: Int) =
      verdict(
        GovAction.NewConstitution(None, None),
        pparams().copy(drepVotingThresholds = dreps.copy(updateToConstitution = Rational(1, 2))),
        dreps = Vector(Voting(60, yes, expiry), Voting(40, None))
      )
    assertEquals(constitution(6), Verdict.Enacted)
    assertEquals(constitution(5), Verdict.Waiting)
  }

  // `currentEpoch > expiry` of the members' ratio (`Conway/Rules/Ratify.hs:151-152`) and
  // `currentEpoch <= validUntil` of the size (`Conway/Governance/Internal.hs:472-479`,
  // cardano-ledger f649f975)
  test("a committee member whose term ends in the current epoch still votes and still counts") {
    def withMembers(minSize: Int, quorum: Rational, members: Member*) =
      verdict(
        GovAction.NewConstitution(None, None),
        pparams().copy(committeeMinSize = minSize),
        committee = Some((members.toVector, quorum))
      )
    // its no holds the others to 1 of 2, and once its term is over they are 1 of 1
    val lasting = Member(yes, 100)
    val most = Rational(2, 3)
    assertEquals(withMembers(0, most, lasting, Member(no, 6)), Verdict.Waiting)
    assertEquals(withMembers(0, most, lasting, Member(no, 5)), Verdict.Enacted)
    // it makes the committee large enough, and once its term is over there is too small a one
    assertEquals(withMembers(2, most, lasting, Member(yes, 6)), Verdict.Enacted)
    assertEquals(withMembers(2, most, lasting, Member(yes, 5)), Verdict.Waiting)
  }
