// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import cats.syntax.all.*
import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.forAll
import org.scalacheck.rng.Seed
import xyz.kd5ujc.scarab.codec.Rational
import xyz.kd5ujc.scarab.ledger.{
  Committee,
  Credential as FlatCredential,
  DecodeField,
  GovAction,
  GovActionId,
  GovActionState as FlatGovActionState,
  PrevIds,
  Proposal,
  Proposals as FlatProposals,
  Purposeful,
  RewardAccount,
  TestLedger,
  Vote
}
import xyz.kd5ujc.scarab.ledger.era.{
  EraTxError,
  GovStateReadError,
  PParamsError,
  ProposalsReadError,
  StoredGovError
}
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** Conway's EPOCH enacts on the era's proposals ([[ConwayEpoch.enact]]: `proposalsApplyEnactment`,
  * `returnProposalDeposits`, `updateNumDormantEpochs` and the proposals' `gasDeposit` counted in
  * `totalObligation`; cardano-ledger f649f975 `Conway/Rules/Epoch.hs:269-371`), and the epoch state
  * after is the one the rule on the node's flat record gave ([[flatEnact]], the rule as it stood
  * before it read the era's proposals). The scenarios are random forests of actions of every kind
  * with votes, under roots drawn for each tree, their ids in another order than the one they were
  * proposed in; a line of each tree enacted from its root, the pulser's copies without the votes
  * cast since, and treasury withdrawals and information actions enacted; others expired with their
  * descendants; deposits returned to registered and unregistered accounts; enacted withdrawals; a
  * committee, or none, and its members' states; boundaries with and without an action still to vote
  * on; the protocol version unchanged, or changed to 10 or 11, where HARDFORK runs; and the state
  * after SNAP and POOLREAP, run as [[ConwayEpoch.sts]] runs them, with a pool retiring whose
  * deposit goes back to its account or to the treasury. A coverage check counts what the scenarios
  * reach. A record, or an action the pulser enacted, that does not read into Conway's is the tick's
  * typed failure.
  */
class ConwayEpochEnactSuite extends ScalaCheckSuite:
  import RewardPulserFixture.{bytes, compact, credential, globals, ok, pool}

  private val build = ReferenceBuild.Release11_1
  private val boundary = 10
  private val epochNo = EpochNo.fromUnsigned(boundary.toLong)

  private def drep(n: Int): KeyHash[DRepRole] =
    ok(KeyHash.fromBytes[DRepRole](bytes(500 + n, 28)))

  /** The fixture's state at the boundary with two pools, a registered DRep that account 2 delegates
    * to, and account 3 delegating to a DRep that is not registered, which HARDFORK to 10 drops.
    */
  private val base: EpochState[Conway] =
    val es = RewardPulserFixture.conway(boundary, accounts = 4, pools = 2).es
    val cert = es.ls.cert
    val accounts = cert.dState.accounts.states
      .updatedWith(credential(2))(_.map(_.copy(drep = Some(DRep.DRepKeyHash(drep(0))))))
      .updatedWith(credential(3))(_.map(_.copy(drep = Some(DRep.DRepKeyHash(drep(1))))))
    val dreps = Sorted.map(
      Vector(
        (Credential.KeyHashObj[DRepRole](drep(0)): Credential[DRepRole]) -> DRepState(
          EpochNo.fromUnsigned(20L),
          None,
          compact(500000000),
          Sorted.set(Vector(credential(2)))
        )
      )
    )
    es.copy(ls =
      es.ls.copy[Conway](cert =
        cert.copy(
          vState = cert.vState.copy(dreps = dreps),
          dState = cert.dState.copy(accounts = cert.dState.accounts.copy(states = accounts))
        )
      )
    )

  /** The id of the action `ix` of the transaction `tx`: the ids sort by `tx` first, so a draw of
    * `tx` for each action puts their order apart from the order they were proposed in.
    */
  private def actionId(tx: Int, ix: Int): GovActionId = GovActionId(bytes(tx, 32), BigInt(ix))

  /** The root of `purpose` 's tree, an action of a transaction no drawn action has. */
  private def rootId(purpose: Purposeful): GovActionId = actionId(256 + purpose.ordinal, 0)

  /** Return account `n`: registered for 0 to 3, the fixture's accounts, and not for 4 and 5. */
  private def account(n: Int): RewardAccount = RewardAccount(0, Convert.back(credential(n)))

  private val unregistered: Set[RewardAccount] = Set(account(4), account(5))

  private def cold(n: Int): Credential[ColdCommittee] =
    Credential.KeyHashObj[ColdCommittee](ok(KeyHash.fromBytes[ColdCommittee](bytes(300 + n, 28))))

  private enum Kind:
    case Change, Fork, NoConfidence, UpdateCommittee, Constitution, Withdrawals, Info

  /** The tree an action of `kind` belongs to (`GovActions.lineage`): none for treasury withdrawals
    * and information actions.
    */
  private def purposeOf(kind: Kind): Option[Purposeful] = kind match
    case Kind.Change                              => Some(Purposeful.ParamUpdate)
    case Kind.Fork                                => Some(Purposeful.HardFork)
    case Kind.NoConfidence | Kind.UpdateCommittee => Some(Purposeful.Committee)
    case Kind.Constitution                        => Some(Purposeful.Constitution)
    case Kind.Withdrawals | Kind.Info             => None

  private val purposes = Vector(
    Purposeful.Committee,
    Purposeful.Constitution,
    Purposeful.HardFork,
    Purposeful.ParamUpdate
  )

  private def actionOf(kind: Kind, previous: Option[GovActionId]): GovAction = kind match
    case Kind.Change =>
      GovAction.ParameterChange(previous, TestLedger.conwayUpdate(16 -> 99), None)
    case Kind.Fork         => GovAction.HardFork(previous, 11, 0)
    case Kind.NoConfidence => GovAction.NoConfidence(previous)
    case Kind.UpdateCommittee =>
      GovAction.UpdateCommittee(
        previous,
        Set(Convert.back(cold(0))),
        Map(Convert.back(cold(4)) -> BigInt(60)),
        Rational(2, 3)
      )
    case Kind.Constitution => GovAction.NewConstitution(previous, None)
    case Kind.Withdrawals  => GovAction.TreasuryWithdrawals(Vector(account(1) -> BigInt(10)), None)
    case Kind.Info         => GovAction.Info

  private val vote: Gen[Vote] = Gen.oneOf(Vote.Yes, Vote.No, Vote.Abstain)

  private def votes[K](key: Int => K): Gen[Map[K, Vote]] =
    Gen.listOf(Gen.zip(Gen.choose(0, 7), vote)).map(_.map((k, v) => key(k) -> v).toMap)

  private def gasOf(id: GovActionId, action: GovAction): Gen[FlatGovActionState] =
    for
      deposit <- Gen.choose(0L, 1000000000L)
      returnTo <- Gen.choose(0, 5)
      expiresAfter <- Gen.choose(boundary - 2, boundary + 2)
      committee <- votes(k => FlatCredential.Key(bytes(k, 28)))
      dreps <- votes(k => FlatCredential.Key(bytes(100 + k, 28)))
      pools <- votes(k => bytes(200 + k, 28))
    yield FlatGovActionState(
      id,
      committee,
      dreps,
      pools,
      Proposal(BigInt(deposit), account(returnTo), action),
      BigInt(boundary - 3),
      BigInt(expiresAfter)
    )

  /** How the protocol version changes at the boundary: not at all, to parameters of the same
    * version, or to the major version 10 or 11, where HARDFORK runs.
    */
  private enum Versions:
    case Unchanged, Adopted, Major10, Major11

  /** Pool 1 at the boundary: it stays, or POOLREAP retires it and returns its deposit to its
    * registered account, or to the treasury when its account is not registered.
    */
  private enum Reap:
    case Stays, ToAccount, ToTreasury

  private final case class Scenario(
      kinds: Vector[Kind],
      parents: Vector[Option[Int]],
      roots: PrevIds,
      actions: Vector[FlatGovActionState],
      line: Vector[Int],
      expired: Set[GovActionId],
      withdrawals: Map[FlatCredential, BigInt],
      members: Option[Set[Int]],
      dormant: Long,
      donation: Long,
      versions: Versions,
      reap: Reap,
      fees: Long
  ):
    /** The pulser's copies of the enacted actions, taken before the votes cast since. */
    def enacted: Vector[FlatGovActionState] =
      line.map(actions(_).copy(committeeVotes = Map.empty, drepVotes = Map.empty))

  private val scenarios: Gen[Scenario] =
    for
      size <- Gen.choose(1, 16)
      kinds <- Gen
        .listOfN(
          size,
          Gen.frequency(
            3 -> Kind.Change,
            2 -> Kind.Fork,
            2 -> Kind.NoConfidence,
            2 -> Kind.UpdateCommittee,
            2 -> Kind.Constitution,
            2 -> Kind.Withdrawals,
            1 -> Kind.Info
          )
        )
        .map(_.toVector)
      txs <- Gen.listOfN(size, Gen.choose(0, 255)).map(_.toVector)
      roots <- purposes.foldLeft(Gen.const(PrevIds())) { (drawn, purpose) =>
        drawn.flatMap(ids =>
          Gen.oneOf[Option[GovActionId]](None, Some(rootId(purpose))).map(ids.set(purpose, _))
        )
      }
      picks <- Gen.listOfN(size, Gen.option(Gen.choose(0, size))).map(_.toVector)
      // each action under its tree's root or an earlier action of its tree
      parents = Vector.tabulate(size) { ix =>
        val candidates = (0 until ix).filter(c =>
          purposeOf(kinds(ix)).exists(p => purposeOf(kinds(c)).contains(p))
        )
        picks(ix).filter(_ => candidates.nonEmpty).map(p => candidates(p % candidates.size))
      }
      ids = Vector.tabulate(size)(ix => actionId(txs(ix), ix))
      actions <- Gen.sequence[Vector[FlatGovActionState], FlatGovActionState](
        Vector.tabulate(size) { ix =>
          val previous = parents(ix).map(ids).orElse(purposeOf(kinds(ix)).flatMap(roots.get))
          gasOf(ids(ix), actionOf(kinds(ix), previous))
        }
      )
      lengths <- Gen.listOfN(purposes.size, Gen.choose(0, 3))
      choices <- Gen.listOfN(6, Gen.choose(0, size))
      // a line of each tree from its root down, each enacted action the child of the one before
      lineOf = (purpose: Purposeful, length: Int) =>
        Vector.unfold((Option.empty[Int], length, choices)) { (parent, n, rest) =>
          val children = (0 until size)
            .filter(c => purposeOf(kinds(c)).contains(purpose) && parents(c) == parent)
            .toVector
          (n, children.isEmpty, rest) match
            case (0, _, _) | (_, true, _) => None
            case (_, false, choice :: more) =>
              val child = children(choice % children.size)
              Some(child -> (Some(child), n - 1, more))
            case (_, false, Nil) => None
        }
      unparented <- Gen.someOf((0 until size).filter(ix => purposeOf(kinds(ix)).isEmpty))
      line = purposes.zip(lengths).flatMap(lineOf.tupled) ++ unparented.toVector
      expired <- Gen.someOf(0 until size)
      withdrawals <- Gen.listOf(Gen.zip(Gen.choose(0, 5), Gen.choose(0L, 1000L)))
      members <- Gen.frequency(
        4 -> Gen.someOf(0 until 4).map(m => Some(m.toSet)),
        1 -> Gen.const(None)
      )
      dormant <- Gen.choose(0L, 5L)
      donation <- Gen.choose(0L, 1000L)
      versions <- Gen.oneOf(Versions.values.toVector)
      reap <- Gen.oneOf(Reap.values.toVector)
      fees <- Gen.choose(0L, 10000000L)
    yield Scenario(
      kinds,
      parents,
      roots,
      actions,
      line,
      expired.toSet.diff(line.toSet).map(ids),
      withdrawals.map((n, w) => Convert.back(credential(n)) -> BigInt(w)).toMap,
      members,
      dormant,
      donation,
      versions,
      reap,
      fees
    )

  /** The fixture's state at the boundary with the scenario's proposals and roots, ratification,
    * committee, DReps' state, donations, parameters, retiring pool and fees.
    */
  private def stateOf(s: Scenario): EpochState[Conway] =
    val gov0 = base.ls.utxo.gov
    val stored = s.actions.foldLeft(FlatProposals(Vector.empty, s.roots))((ps, g) =>
      ps.add(g).getOrElse(fail(s"unattached ${g.id}"))
    )
    val ratify = gov0.drepPulsing.ratify
    val committee = s.members.map(m =>
      Committee(m.map(n => Convert.back(cold(n)) -> BigInt(50)).toMap, Rational(1, 2))
    )
    val params = gov0.curPParams
    val (current, future) = s.versions match
      case Versions.Unchanged => (params, FuturePParams.PotentialPParamsUpdate(None))
      case Versions.Adopted =>
        (params, FuturePParams.DefinitePParamsUpdate(params.copy(minFeeA = 2)))
      case Versions.Major10 =>
        (params.copy(protocolMajor = 9), FuturePParams.DefinitePParamsUpdate(params))
      case Versions.Major11 =>
        (params, FuturePParams.DefinitePParamsUpdate(params.copy(protocolMajor = 11)))
    val gov = gov0.copy(
      proposals = stored,
      curPParams = current,
      prevPParams = current,
      futurePParams = future,
      drepPulsing = gov0.drepPulsing.copy(ratify =
        ratify.copy(
          enact = ratify.enact.copy(committee = committee, withdrawals = s.withdrawals),
          enacted = s.enacted,
          expired = s.expired
        )
      )
    )
    val cert = base.ls.cert
    val committeeState = CommitteeState(
      Sorted.map(
        (0 until 4).map(n => cold(n) -> CommitteeAuthorization.CommitteeMemberResigned(None))
      )
    )
    val pools = cert.pState
    val retiring = Sorted.map(Vector(pool(1) -> epochNo))
    val pState = s.reap match
      case Reap.Stays     => pools
      case Reap.ToAccount => pools.copy(retiring = retiring)
      case Reap.ToTreasury =>
        pools.copy(
          stakePools =
            pools.stakePools.updatedWith(pool(1))(_.map(_.copy(accountId = credential(5)))),
          retiring = retiring
        )
    base.copy(ls =
      base.ls.copy[Conway](
        cert = cert.copy(
          vState = cert.vState.copy(
            committeeState = committeeState,
            numDormantEpochs = EpochNo.fromUnsigned(s.dormant)
          ),
          pState = pState
        ),
        utxo = base.ls.utxo.copy[Conway](
          fees = Coin(BigInt(s.fees)),
          gov = gov,
          donation = Coin(BigInt(s.donation))
        )
      )
    )

  /** The state after SNAP and POOLREAP, run on `es0` as [[ConwayEpoch.sts]] runs them: the
    * snapshots rotated with the fees, the retiring pool's deposit returned and its delegations
    * cleared.
    */
  private def subRules(es0: EpochState[Conway]): EpochState[Conway] =
    val after =
      for
        snapshots <- Sts(Snap.sts[Conway])(globals, es0.ls, es0.snapshots, epochNo)
        snapped = es0.copy(snapshots = snapshots)
        reaped <- Sts(PoolReap.sts[Conway])(
          globals,
          (),
          PoolreapState.lens[Conway].get(snapped),
          epochNo
        )
      yield PoolreapState.lens[Conway].replace(reaped)(snapped)
    after.fold(e => fail(s"SNAP and POOLREAP: $e"), identity)

  /** The enactment on the node's flat record, as [[ConwayEpoch.enact]] computed it before it read
    * the era's proposals: the flat `applyEnactment`, the refunds of the enacted actions the pulser
    * held and of the competing and expired ones, the dormant test on the flat actions and the flat
    * `totalObligation`.
    */
  private def flatEnact(
      epoch: EpochNo,
      es0: EpochState[Conway],
      es1: EpochState[Conway]
  ): Either[VocabError, EpochState[Conway]] =
    val gov0 = es0.ls.utxo.gov
    val ratify = gov0.drepPulsing.ratify
    val enacted = ratify.enact
    val ls1 = es1.ls
    val registered =
      enacted.withdrawals.toVector.flatMap((c, n) =>
        Convert.credential[Staking](c).toOption.map(_ -> n)
      )
    val successful = registered.filter((c, _) => EraLedger.isRegistered(ls1, c))
    val (proposals, competing, expired) =
      gov0.proposals.applyEnactment(ratify.enacted, ratify.expired)
    val removed = ratify.enacted ++ competing ++ expired
    val adopted = gov0.futurePParams.definite.getOrElse(gov0.curPParams)
    val gov1 = gov0.copy(
      proposals = proposals,
      committee = enacted.committee,
      constitution = enacted.constitution,
      curPParams = adopted,
      prevPParams = gov0.curPParams,
      futurePParams = FuturePParams.PotentialPParamsUpdate(None)
    )
    for
      withdrawn <- successful.traverse((c, n) => CompactCoin.fromCoin(Coin(n)).map(c -> _))
      withdrawnTotal = CompactCoin.sum(withdrawn.iterator.map(_._2)).toBigInt
      afterWithdrawals = EraLedger.credit(ls1, withdrawn.toMap)
      refunds <- removed.traverse { gas =>
        Convert
          .credential[Staking](gas.proposal.returnAccount.credential)
          .map(c => c -> Coin(gas.proposal.deposit))
      }
      (refundable, unclaimedRefunds) = refunds.partition((c, _) =>
        EraLedger.isRegistered(afterWithdrawals, c)
      )
      compactRefunds <- refundable.traverse((c, n) => CompactCoin.fromCoin(n).map(c -> _))
      refunded = EraLedger.credit(
        afterWithdrawals,
        compactRefunds.groupMapReduce(_._1)(_._2)((a, b) => a.add(b))
      )
      refundedCert = refunded.cert
      unclaimed = unclaimedRefunds.foldLeft(BigInt(0))(_ + _._2.value)
      dormant <- {
        val active = proposals.actions.exists(epoch.toBigInt <= _.expiresAfter)
        if active then Right(refundedCert.vState.numDormantEpochs)
        else EpochNo.fromBigInt(refundedCert.vState.numDormantEpochs.toBigInt + 1)
      }
      committeeState = refundedCert.vState.committeeState.creds.filter((c, _) =>
        enacted.committee.exists(_.members.contains(Convert.back(c)))
      )
      treasury = Coin(
        es1.chainAccount.treasury.value - withdrawnTotal + es0.ls.utxo.donation.value + unclaimed
      )
      cert2 = refundedCert.copy(vState =
        refundedCert.vState.copy(
          committeeState = CommitteeState(committeeState),
          numDormantEpochs = dormant
        )
      )
      ls2 = ls1.copy[Conway](cert = cert2, utxo = ls1.utxo.copy[Conway](gov = gov1))
      deposited = Coin(ConwayEpoch.totalObligation(ls2))
      ls3 = ls2.copy[Conway](utxo =
        ls2.utxo.copy[Conway](deposited = deposited, donation = Coin.zero)
      )
      es2 = es1.copy(chainAccount = es1.chainAccount.copy(treasury = treasury), ls = ls3)
      forked <-
        if gov1.curPParams.version != gov1.prevPParams.version then
          HardFork(build, es2, gov1.curPParams.protocolMajor.toInt)
        else Right(es2)
    yield forked

  property("the enactment on the era's proposals gives the epoch state the flat rule gave") {
    forAll(scenarios) { s =>
      val es0 = stateOf(s)
      val es1 = subRules(es0)
      // the rule takes the DReps' state from `es0`, the flat rule took it from `es1`
      assertEquals(
        es1.ls.cert.vState,
        es0.ls.cert.vState,
        "SNAP and POOLREAP keep the DReps' state"
      )
      (ConwayEpoch.enact(build, epochNo, es0, es1), flatEnact(epochNo, es0, es1)) match
        case (Right(era), Right(flat)) =>
          val (eraGov, flatGov) = (era.ls.utxo.gov, flat.ls.utxo.gov)
          assertEquals(eraGov.proposals.actions, flatGov.proposals.actions, "the actions kept")
          assertEquals(eraGov.proposals.roots, flatGov.proposals.roots, "the roots")
          assertEquals(
            era.ls.cert.dState.accounts,
            flat.ls.cert.dState.accounts,
            "the accounts, after the withdrawals, the refunds and the hard fork"
          )
          assertEquals(era.chainAccount.treasury, flat.chainAccount.treasury, "the treasury")
          assertEquals(era.ls.utxo.deposited, flat.ls.utxo.deposited, "the deposits counted")
          assertEquals(
            era.ls.cert.vState.numDormantEpochs,
            flat.ls.cert.vState.numDormantEpochs,
            "the dormant epochs"
          )
          assertEquals(
            era.ls.cert.vState.committeeState,
            flat.ls.cert.vState.committeeState,
            "the committee's states"
          )
          assertEquals(era.ls.cert.vState.dreps, flat.ls.cert.vState.dreps, "the DReps")
          assertEquals(era.ls.cert.pState, flat.ls.cert.pState, "the pools, after the hard fork")
          assertEquals(era, flat, "the whole epoch state")
        case (era, flat) => fail(s"the era's rule gave $era, the flat rule $flat")
    }
  }

  /** What the coverage check counts the scenarios reaching. */
  private enum Reached:
    case EnactedChange, EnactedFork, EnactedNoConfidence, EnactedUpdateCommittee,
      EnactedConstitution, EnactedWithdrawals, EnactedInfo, EnactedUnderRoot, Competing,
      ExpiredWithDescendants, UnregisteredReturn, NoCommittee, IdsOutOfOrder, HardFork10,
      HardFork11, Treasury, Accounts, Snapshots

  private def enactedOf(kind: Kind): Reached = kind match
    case Kind.Change          => Reached.EnactedChange
    case Kind.Fork            => Reached.EnactedFork
    case Kind.NoConfidence    => Reached.EnactedNoConfidence
    case Kind.UpdateCommittee => Reached.EnactedUpdateCommittee
    case Kind.Constitution    => Reached.EnactedConstitution
    case Kind.Withdrawals     => Reached.EnactedWithdrawals
    case Kind.Info            => Reached.EnactedInfo

  /** What scenario `s` reaches: each kind of action it enacts, an enacted action under a root it
    * drew, the competing actions and the descendants of expired ones removed, a removed action's
    * deposit returned to an account that is not registered, no committee, ids out of the order
    * proposed, a hard fork to 10 or 11, and the treasury, the accounts and the snapshots SNAP and
    * POOLREAP change.
    */
  private def reached(s: Scenario): Set[Reached] =
    val es0 = stateOf(s)
    val es1 = subRules(es0)
    val stored = es0.ls.utxo.gov.proposals
    val (_, competing, expiredGone) = stored.applyEnactment(s.enacted, s.expired)
    val removed = s.enacted ++ competing ++ expiredGone
    val ids = stored.actions.map(_.id)
    val underRoot = s.line.exists(ix =>
      s.parents(ix).isEmpty && purposeOf(s.kinds(ix)).exists(p => s.roots.get(p).nonEmpty)
    )
    s.line.map(ix => enactedOf(s.kinds(ix))).toSet ++ Vector(
      Option.when(underRoot)(Reached.EnactedUnderRoot),
      Option.when(competing.nonEmpty)(Reached.Competing),
      Option.when(expiredGone.exists(g => !s.expired.contains(g.id)))(
        Reached.ExpiredWithDescendants
      ),
      Option.when(removed.exists(g => unregistered(g.proposal.returnAccount)))(
        Reached.UnregisteredReturn
      ),
      Option.when(s.members.isEmpty)(Reached.NoCommittee),
      Option.when(ids != ids.sorted)(Reached.IdsOutOfOrder),
      Option.when(s.versions == Versions.Major10)(Reached.HardFork10),
      Option.when(s.versions == Versions.Major11)(Reached.HardFork11),
      Option.when(es1.chainAccount.treasury != es0.chainAccount.treasury)(Reached.Treasury),
      Option.when(es1.ls.cert.dState != es0.ls.cert.dState)(Reached.Accounts),
      Option.when(es1.snapshots != es0.snapshots)(Reached.Snapshots)
    ).flatten

  test("the scenarios reach each case the property is meant to, each in one draw in twenty") {
    val draws = 400
    val counts = (0 until draws)
      .flatMap(n => reached(scenarios.pureApply(Gen.Parameters.default, Seed(n.toLong))))
      .groupMapReduce(identity)(_ => 1)(_ + _)
    val rare = Reached.values.toVector.filter(r => counts.getOrElse(r, 0) < draws / 20)
    assertEquals(rare, Vector.empty[Reached], s"the counts in $draws draws: $counts")
  }

  test("a stored action under a parent the record does not hold is the tick's typed failure") {
    val orphan = FlatGovActionState(
      actionId(77, 1),
      Map.empty,
      Map.empty,
      Map.empty,
      Proposal(BigInt(5), account(0), actionOf(Kind.Change, Some(actionId(77, 0)))),
      BigInt(boundary - 3),
      BigInt(boundary)
    )
    val gov = base.ls.utxo.gov
    val es = base.copy(ls =
      base.ls.copy[Conway](utxo =
        base.ls.utxo.copy[Conway](gov =
          gov.copy(proposals = FlatProposals(Vector(orphan), gov.proposals.roots))
        )
      )
    )
    assertEquals(
      ConwayEpoch.enact(build, epochNo, es, es),
      Left(
        TickFailure.GovRecord(
          StoredGovError.Read(
            GovStateReadError.Proposals(ProposalsReadError.Unattached(actionId(77, 1)))
          )
        )
      )
    )
  }

  test("an action the pulser enacted that does not read is the tick's typed failure") {
    val id = actionId(77, 0)
    // the store holds no action and reads; the pulser's action names a major version `Version`
    // does not hold
    val unreadable = FlatGovActionState(
      id,
      Map.empty,
      Map.empty,
      Map.empty,
      Proposal(BigInt(5), account(0), GovAction.HardFork(None, 1000, 0)),
      BigInt(boundary - 3),
      BigInt(boundary)
    )
    val gov = base.ls.utxo.gov
    val pulsing = gov.drepPulsing
    val es = base.copy(ls =
      base.ls.copy[Conway](utxo =
        base.ls.utxo.copy[Conway](gov =
          gov.copy(drepPulsing =
            pulsing.copy(ratify = pulsing.ratify.copy(enacted = Vector(unreadable)))
          )
        )
      )
    )
    assertEquals(
      ConwayEpoch.enact(build, epochNo, es, es),
      Left(
        TickFailure.GovRecord(
          StoredGovError.Read(
            GovStateReadError.Action(
              ProposalsReadError.StoredProposal(
                id,
                EraTxError.PParams(PParamsError.OutOfRange(DecodeField.Major, BigInt(1000)))
              )
            )
          )
        )
      )
    )
  }
