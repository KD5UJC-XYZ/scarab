// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import cats.data.NonEmptyList
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.ledger as node
import xyz.kd5ujc.scarab.ledger.{
  Committee,
  GovAction,
  GovActionId,
  GovActionState,
  Proposal,
  Proposals,
  RewardAccount,
  Vote,
  Voter
}
import xyz.kd5ujc.scarab.ledger.TestLedger.{key, Cert, Key}
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTestKit.Fails
import xyz.kd5ujc.scarab.ledger.era.rules.ConwayGovPredFailure
import xyz.kd5ujc.scarab.ledger.rules.ObligationFixture.*
import xyz.kd5ujc.scarab.ledger.state.*

/** Obligations of Conway's governance (#938) that GOV and the epoch boundary keep in the reference
  * (cardano-ledger f649f975): who may vote on what, whose votes stay, and what a renewed committee
  * and the end of the bootstrap phase leave of the certificate state.
  */
class GovernanceObligationsSuite extends FunSuite:
  private val alice = key()
  private val cold = key()
  private val hot = key()

  private def id(n: Int): GovActionId =
    GovActionId(Bytes(Vector.fill(32)(n.toByte)), 0)

  /** The action `action` as proposed in epoch 5 with its deposit due to alice. */
  private def proposed(
      n: Int,
      action: GovAction,
      drepVotes: Map[node.Credential, Vote] = Map.empty,
      expires: BigInt = 20
  ): GovActionState =
    GovActionState(
      id(n),
      Map.empty,
      drepVotes,
      Map.empty,
      Proposal(1000 * Ada, RewardAccount(0, alice.credential), action),
      5,
      expires
    )

  private def authorised(cold: Key, hot: Key) =
    cred[ColdCommittee](cold) ->
      CommitteeAuthorization.CommitteeHotCredential(cred[HotCommittee](hot))

  private val halves: node.DRepVotingThresholds =
    val half = Rational(1, 2)
    node.DRepVotingThresholds(half, half, half, half, half, half, half, half, half, half)

  private val renewal =
    GovAction.UpdateCommittee(None, Set.empty, Map(cold.credential -> BigInt(50)), Rational(1, 2))

  // `checkVotersAreValid` asks `isCommitteeVotingAllowed` of a committee voter
  // (`Conway/Rules/Gov.hs:371-376`), which no NoConfidence and no UpdateCommittee allows
  // (`NoVotingAllowed`, `Conway/Governance/Internal.hs:414-459`, cardano-ledger f649f975).
  test("a committee member may not vote on a motion of no confidence or a committee update") {
    val s = state(
      funds(alice, 1),
      proposals = Proposals(
        Vector(
          proposed(1, GovAction.NoConfidence(None)),
          proposed(2, renewal),
          proposed(3, GovAction.NewConstitution(None, None))
        ),
        node.PrevIds()
      ),
      committee = Some(Committee(Map(cold.credential -> BigInt(100)), Rational(1, 2))),
      committeeState = Vector(authorised(cold, hot))
    )
    val voter = Voter.CommitteeHot(hot.credential)
    def vote(ids: GovActionId*) =
      judge(
        s,
        pay(
          alice,
          1,
          votes = Vector(voter -> ids.toVector.map(_ -> Vote.Yes)),
          signers = Vector(hot)
        )
      )
    def disallowed(first: GovActionId, rest: GovActionId*) =
      Left(
        Vector(
          Fails.gov(
            ConwayGovPredFailure
              .DisallowedVoters(NonEmptyList(voter -> first, rest.toList.map(voter -> _)))
          )
        )
      )
    assertEquals(vote(id(1)), disallowed(id(1)))
    assertEquals(vote(id(2)), disallowed(id(2)))
    assertEquals(vote(id(1), id(2), id(3)), disallowed(id(1), id(2)))
    // the same key on an action the committee decides
    val allowed = vote(id(3)).fold(f => fail(s"expected the vote to be accepted: $f"), identity)
    assertEquals(
      proposalsOf(allowed).byId(id(3)).committeeVotes,
      Map(hot.credential -> Vote.Yes)
    )
  }

  // GOV takes the DReps of the transaction's unregistration certificates out of the votes of every
  // proposal, after the transaction's own votes are in (`cleanupProposalVotes`,
  // `Conway/Rules/Gov.hs:610-625`, cardano-ledger f649f975): it reads the certificates, not
  // whether the DRep is registered after them.
  test("a DRep's unregistration removes its votes from every proposal, and no other DRep's") {
    val leaving = key()
    val staying = key()
    val both = Map(leaving.credential -> Vote.Yes, staying.credential -> Vote.No)
    val s = state(
      funds(alice, 1),
      dreps = Vector(leaving, staying).map(k => cred[DRepRole](k) -> drepState(30)),
      proposals = Proposals(
        Vector(
          proposed(1, GovAction.Info, both),
          proposed(2, GovAction.NoConfidence(None), both),
          proposed(3, GovAction.Info)
        ),
        node.PrevIds()
      )
    )
    val leave = Cert.UnregisterDRep(leaving.credential, 500 * Ada)
    val rest = Map(staying.credential -> Vote.No)
    def votes(next: NewEpochState[Conway]) = proposalsOf(next).actions.map(_.drepVotes)
    val left = accepted(
      s,
      pay(alice, 1, -500 * Ada, certificates = Vector(leave), signers = Vector(leaving))
    )
    assertEquals(votes(left), Vector(rest, rest, Map.empty))
    // registered again by the same transaction, which votes too: none of its votes stays
    val back = accepted(
      s,
      pay(
        alice,
        1,
        certificates = Vector(leave, Cert.RegisterDRep(leaving.credential, 500 * Ada, None)),
        votes = Vector(Voter.DRepVoter(leaving.credential) -> Vector(id(3) -> Vote.Yes)),
        signers = Vector(leaving)
      )
    )
    assert(ConwayNewEpochState.dreps.get(back).contains(cred[DRepRole](leaving)))
    assertEquals(votes(back), Vector(rest, rest, Map.empty))
  }

  // `updateCommitteeState` keeps the authorisations of the members of the committee after
  // enactment (`Map.intersection creds members`, `Conway/Rules/Epoch.hs:419-423`, cardano-ledger
  // f649f975), whatever their terms.
  test("a hot key's authorisation survives the renewal of its member's term") {
    val removed = key()
    val removedHot = key()
    // every threshold is zero: the update is ratified at the boundary into 6, enacted into 7
    val s = state(
      funds(alice, 1),
      proposals = Proposals(
        Vector(
          proposed(
            1,
            GovAction.UpdateCommittee(
              None,
              Set(removed.credential),
              Map(cold.credential -> BigInt(50)),
              Rational(1, 2)
            )
          )
        ),
        node.PrevIds()
      ),
      committee = Some(
        Committee(
          Map(cold.credential -> BigInt(8), removed.credential -> BigInt(100)),
          Rational(1, 3)
        )
      ),
      committeeState = Vector(authorised(cold, hot), authorised(removed, removedHot)),
      pp = pparams().copy(committeeMaxTermLength = 100)
    )
    val enacted = boundary(boundary(s))
    assertEquals(
      enacted.es.ls.utxo.gov.committee,
      Some(Committee(Map(cold.credential -> BigInt(50)), Rational(1, 2)))
    )
    assertEquals(
      enacted.es.ls.cert.vState.committeeState.creds.toMap,
      Map(authorised(cold, hot))
    )
  }

  // `updateDRepDelegations`, which HARDFORK runs at the boundary that enters protocol version 10:
  // the DReps' delegators are made again from the accounts, and an account's delegation to a DRep
  // that is not registered is dropped (`Conway/Rules/HardFork.hs:68-105`, cardano-ledger f649f975).
  test("entering protocol version 10 makes the DReps' delegators again and drops the dangling") {
    val drep = key()
    val stale = key()
    val gone = key()
    val listed = key()
    val unlisted = key()
    val dangling = key()
    val abstaining = key()
    def to(k: Key): Option[DRep] = cred[DRepRole](k) match
      case Credential.KeyHashObj(h)    => Some(DRep.DRepKeyHash(h))
      case Credential.ScriptHashObj(h) => Some(DRep.DRepScriptHash(h))
    // the indices the bootstrap phase could leave: a delegator the DRep does not list, and one
    // listed by a DRep it no longer delegates to
    val start = state(
      funds(alice, 1),
      accounts = Vector(
        cred[Staking](listed) -> account(drep = to(drep)),
        cred[Staking](unlisted) -> account(drep = to(drep)),
        cred[Staking](dangling) -> account(drep = to(gone)),
        cred[Staking](abstaining) -> account(drep = Some(DRep.DRepAlwaysAbstain))
      ),
      dreps = Vector(
        cred[DRepRole](drep) ->
          drepState(30).copy(delegators = Sorted.set(Vector(cred[Staking](listed)))),
        cred[DRepRole](stale) ->
          drepState(30).copy(delegators = Sorted.set(Vector(cred[Staking](unlisted))))
      ),
      pp = pparams(9)
    )
    def entering(major: Int) = boundary(
      ConwayNewEpochState.gov.modify(
        _.copy(futurePParams = FuturePParams.DefinitePParamsUpdate(pparams(major)))
      )(start)
    )
    def accounts(s: NewEpochState[Conway]) =
      Vector(listed, unlisted, dangling, abstaining).map(accountOf(s, _))
    assertEquals(
      accounts(start).map(_.map(_.drep)),
      Vector(to(drep), to(drep), to(gone), Some(DRep.DRepAlwaysAbstain)).map(Some(_))
    )
    def delegators(s: NewEpochState[Conway]) =
      Vector(drep, stale).map(k =>
        ConwayNewEpochState.dreps.get(s).get(cred[DRepRole](k)).map(_.delegators.toSet)
      )
    val ten = entering(10)
    assertEquals(ten.es.ls.utxo.gov.curPParams.protocolMajor, BigInt(10))
    // the dangling account stays as it was but for its delegation
    assertEquals(
      accounts(ten),
      accounts(start).updated(2, accountOf(start, dangling).map(_.copy(drep = None)))
    )
    assertEquals(
      delegators(ten),
      Vector(Some(Set(cred[Staking](listed), cred[Staking](unlisted))), Some(Set.empty))
    )
    // the boundary that stays in version 9 changes none of it
    val nine = entering(9)
    assertEquals(accounts(nine), accounts(start))
    assertEquals(delegators(nine), delegators(start))
  }

  // GOV looks a proposal's parent up in the proposals held (`proposalsAddAction`,
  // `Conway/Governance/Proposals.hs:297-336`), and an expired action is held until the boundary after the
  // one that finds it expired (`Conway/Rules/Epoch.hs:314-315`), which removes it with its
  // descendants and returns every deposit (cardano-ledger f649f975).
  test("a proposal may name an expired parent that is still held, and leaves with it") {
    val parent = GovAction.NewConstitution(None, None)
    val s = state(
      funds(alice, 1),
      accounts = Vector(cred[Staking](alice) -> account()),
      proposals = Proposals(Vector(proposed(1, parent, expires = 5)), node.PrevIds()),
      pp = pparams().copy(drepVotingThresholds = halves)
    )
    val expired = boundary(s)
    assertEquals(expired.es.ls.utxo.gov.drepPulsing.ratify.expired, Set(id(1)))
    val child = pay(
      alice,
      1,
      1000 * Ada,
      proposals = Vector(
        Proposal(
          1000 * Ada,
          RewardAccount(0, alice.credential),
          GovAction.NewConstitution(Some(id(1)), None)
        )
      )
    )
    val held = accepted(expired, child)
    assertEquals(proposalsOf(held).actions.map(_.id), Vector(id(1), GovActionId(child.id, 0)))
    val removed = boundary(held)
    assertEquals(proposalsOf(removed).actions, Vector.empty)
    assertEquals(accountOf(removed, alice).map(_.balance.toBigInt), Some(2000 * Ada))
  }
