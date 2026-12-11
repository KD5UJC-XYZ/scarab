// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import cats.syntax.all.*
import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.forAll
import xyz.kd5ujc.scarab.codec.Rational
import xyz.kd5ujc.scarab.ledger.{
  Committee,
  Credential as FlatCredential,
  GovAction,
  GovActionId,
  GovActionState as FlatGovActionState,
  Proposal,
  Proposals as FlatProposals,
  RewardAccount,
  TestLedger,
  Vote
}
import xyz.kd5ujc.scarab.ledger.era.{GovStateReadError, ProposalsReadError, StoredGovError}
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** Conway's EPOCH enacts on the era's proposals ([[ConwayEpoch.enact]]: `proposalsApplyEnactment`,
  * `returnProposalDeposits`, `updateNumDormantEpochs` and the proposals' `gasDeposit` counted in
  * `totalObligation`; cardano-ledger f649f975 `Conway/Rules/Epoch.hs:269-361`), and the epoch state
  * after is the one the rule on the node's flat record gave ([[flatEnact]], the rule as it stood
  * before it read the era's proposals). The scenarios are random forests of parameter changes, hard
  * forks and information actions with votes; a line of each tree enacted from its root, the
  * pulser's copies without the votes cast since; others expired with their descendants; deposits
  * returned to registered and unregistered accounts; enacted withdrawals; a committee and its
  * members' states; and boundaries with and without an action still to vote on. A record that does
  * not read into Conway's is the tick's typed failure.
  */
class ConwayEpochEnactSuite extends ScalaCheckSuite:
  import RewardPulserFixture.{bytes, credential, ok}

  private val build = ReferenceBuild.Release11_1
  private val boundary = 10
  private val epochNo = EpochNo.fromUnsigned(boundary.toLong)
  private val base: EpochState[Conway] =
    RewardPulserFixture.conway(boundary, accounts = 4, pools = 1).es

  private def actionId(ix: Int): GovActionId = GovActionId(bytes(77, 32), BigInt(ix))

  /** Return account `n`: registered for 0 to 3, the fixture's accounts, and not for 4 and 5. */
  private def account(n: Int): RewardAccount = RewardAccount(0, Convert.back(credential(n)))

  private def cold(n: Int): Credential[ColdCommittee] =
    Credential.KeyHashObj[ColdCommittee](ok(KeyHash.fromBytes[ColdCommittee](bytes(300 + n, 28))))

  private enum Kind:
    case Change, Fork, Info

  private def actionOf(kind: Kind, parent: Option[Int]): GovAction = kind match
    case Kind.Change =>
      GovAction.ParameterChange(parent.map(actionId), TestLedger.conwayUpdate(16 -> 99), None)
    case Kind.Fork => GovAction.HardFork(parent.map(actionId), 11, 0)
    case Kind.Info => GovAction.Info

  private val vote: Gen[Vote] = Gen.oneOf(Vote.Yes, Vote.No, Vote.Abstain)

  private def votes[K](key: Int => K): Gen[Map[K, Vote]] =
    Gen.listOf(Gen.zip(Gen.choose(0, 7), vote)).map(_.map((k, v) => key(k) -> v).toMap)

  private def gasOf(ix: Int, action: GovAction): Gen[FlatGovActionState] =
    for
      deposit <- Gen.choose(0L, 1000000000L)
      returnTo <- Gen.choose(0, 5)
      expiresAfter <- Gen.choose(boundary - 2, boundary + 2)
      committee <- votes(k => FlatCredential.Key(bytes(k, 28)))
      dreps <- votes(k => FlatCredential.Key(bytes(100 + k, 28)))
      pools <- votes(k => bytes(200 + k, 28))
    yield FlatGovActionState(
      actionId(ix),
      committee,
      dreps,
      pools,
      Proposal(BigInt(deposit), account(returnTo), action),
      BigInt(boundary - 3),
      BigInt(expiresAfter)
    )

  private final case class Scenario(
      actions: Vector[FlatGovActionState],
      enacted: Vector[FlatGovActionState],
      expired: Set[GovActionId],
      withdrawals: Map[FlatCredential, BigInt],
      members: Set[Int],
      dormant: Long,
      donation: Long
  )

  private val scenarios: Gen[Scenario] =
    for
      size <- Gen.choose(1, 16)
      kinds <- Gen
        .listOfN(size, Gen.frequency(5 -> Kind.Change, 3 -> Kind.Fork, 1 -> Kind.Info))
        .map(_.toVector)
      picks <- Gen.listOfN(size, Gen.option(Gen.choose(0, size))).map(_.toVector)
      // each action under no parent or an earlier action of its tree
      parentOf = Vector.tabulate(size) { ix =>
        val candidates = (0 until ix).filter(c => kinds(ix) != Kind.Info && kinds(c) == kinds(ix))
        picks(ix).filter(_ => candidates.nonEmpty).map(p => candidates(p % candidates.size))
      }
      actions <- Gen.sequence[Vector[FlatGovActionState], FlatGovActionState](
        Vector.tabulate(size)(ix => gasOf(ix, actionOf(kinds(ix), parentOf(ix))))
      )
      lineLengths <- Gen.zip(Gen.choose(0, 3), Gen.choose(0, 3))
      lineChoices <- Gen.listOfN(6, Gen.choose(0, size))
      // a line of each tree from its root down, each enacted action the child of the one before
      lineOf = (kind: Kind, length: Int) =>
        Vector.unfold((Option.empty[Int], length, lineChoices)) { (parent, n, choices) =>
          val children =
            (0 until size).filter(c => kinds(c) == kind && parentOf(c) == parent).toVector
          (n, children.isEmpty, choices) match
            case (0, _, _) | (_, true, _) => None
            case (_, false, choice :: rest) =>
              val child = children(choice % children.size)
              Some(child -> (Some(child), n - 1, rest))
            case (_, false, Nil) => None
        }
      infos <- Gen.someOf((0 until size).filter(kinds(_) == Kind.Info))
      line = lineOf(Kind.Change, lineLengths._1) ++ lineOf(Kind.Fork, lineLengths._2) ++
        infos.toVector
      expired <- Gen.someOf(0 until size)
      withdrawals <- Gen.listOf(Gen.zip(Gen.choose(0, 5), Gen.choose(0L, 1000L)))
      members <- Gen.someOf(0 until 4)
      dormant <- Gen.choose(0L, 5L)
      donation <- Gen.choose(0L, 1000L)
      // the pulser's copies of the enacted actions, taken before the votes cast since
      pulserCopies = line.map(actions(_).copy(committeeVotes = Map.empty, drepVotes = Map.empty))
    yield Scenario(
      actions,
      pulserCopies,
      expired.toSet.diff(line.toSet).map(actionId),
      withdrawals.map((n, w) => Convert.back(credential(n)) -> BigInt(w)).toMap,
      members.toSet,
      dormant,
      donation
    )

  /** The fixture's state at the boundary with the scenario's proposals, ratification, committee,
    * DReps' state and donations.
    */
  private def stateOf(s: Scenario): EpochState[Conway] =
    val gov0 = base.ls.utxo.gov
    val stored = s.actions.foldLeft(FlatProposals.empty)((ps, g) =>
      ps.add(g).getOrElse(fail(s"unattached ${g.id}"))
    )
    val ratify = gov0.drepPulsing.ratify
    val committee =
      Committee(s.members.map(n => Convert.back(cold(n)) -> BigInt(50)).toMap, Rational(1, 2))
    val gov = gov0.copy(
      proposals = stored,
      drepPulsing = gov0.drepPulsing.copy(ratify =
        ratify.copy(
          enact = ratify.enact.copy(committee = Some(committee), withdrawals = s.withdrawals),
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
    base.copy(ls =
      base.ls.copy[Conway](
        cert = cert.copy(vState =
          cert.vState.copy(
            committeeState = committeeState,
            numDormantEpochs = EpochNo.fromUnsigned(s.dormant)
          )
        ),
        utxo = base.ls.utxo.copy[Conway](gov = gov, donation = Coin(BigInt(s.donation)))
      )
    )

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
      val es = stateOf(s)
      (ConwayEpoch.enact(build, epochNo, es, es), flatEnact(epochNo, es, es)) match
        case (Right(era), Right(flat)) =>
          val (eraGov, flatGov) = (era.ls.utxo.gov, flat.ls.utxo.gov)
          assertEquals(eraGov.proposals.actions, flatGov.proposals.actions, "the actions kept")
          assertEquals(eraGov.proposals.roots, flatGov.proposals.roots, "the roots")
          assertEquals(
            era.ls.cert.dState.accounts,
            flat.ls.cert.dState.accounts,
            "the accounts, after the withdrawals and refunds"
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
          assertEquals(era, flat, "the whole epoch state")
        case (era, flat) => fail(s"the era's rule gave $era, the flat rule $flat")
    }
  }

  test("a stored action under a parent the record does not hold is the tick's typed failure") {
    val orphan = FlatGovActionState(
      actionId(1),
      Map.empty,
      Map.empty,
      Map.empty,
      Proposal(BigInt(5), account(0), actionOf(Kind.Change, Some(0))),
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
            GovStateReadError.Proposals(ProposalsReadError.Unattached(actionId(1)))
          )
        )
      )
    )
  }
