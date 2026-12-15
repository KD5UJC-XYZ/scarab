// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import xyz.kd5ujc.scarab.ledger.state.Network
import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.codec.Rational
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.codec.Bytes
import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.*
import xyz.kd5ujc.scarab.ledger.rules.{
  Convert,
  EraLedger,
  EraNes,
  InstantStakeOps,
  Invariants,
  NativeRules,
  StakeDistribution
}
import cats.data.NonEmptyList
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTestKit
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTestKit.Fails
import xyz.kd5ujc.scarab.ledger.era.rules.{
  ConwayGovPredFailure,
  ConwayLedgerPredFailure,
  LedgerPredFailure,
  ShelleyPoolPredFailure
}
import xyz.kd5ujc.scarab.ledger.state as native
import xyz.kd5ujc.scarab.ledger.state.{
  Build,
  ChainAccountState,
  ColdCommittee,
  CompactCoin,
  Conway,
  ConwayAccountState,
  ConwayAccounts,
  ConwayGovState,
  DRComplete,
  DRepRole,
  Empty,
  EpochNo,
  KeyHash,
  NewEpochState,
  PState,
  ShelleyBasedEra,
  Sorted,
  StakePool,
  Staking,
  VRFVerKeyHash,
  VState,
  VocabError
}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

import TestLedger.*
import StoredProposals.stored

/** Constructed governance scenarios: propose, vote, cross epoch boundaries, enact, with the supply
  * and the deposit pot checked after every step. The state is the native Conway state throughout:
  * the LEDGER rules run on each transaction and the tick ([[NativeRules.boundary]]) on each
  * boundary, and the state the rules leave is the next step's.
  */
class ConwayGovernanceSuite extends ScalaCheckSuite:
  private type Failure = LedgerPredFailure[Conway]
  private val ada = BigInt(1000000)
  private val half = Rational(1, 2)
  private val globals = LedgerGlobals(
    Supply,
    100,
    Rational(1, 20),
    network = Network.Testnet,
    systemStart = xyz.kd5ujc.scarab.ledger.SystemStart(java.time.Instant.EPOCH),
    alonzo = xyz.kd5ujc.scarab.ledger.TestLedger.alonzoUpgrade,
    kes = xyz.kd5ujc.scarab.ledger.KesParameters.Mainnet
  )

  /** A value the vocabulary must admit: the test's own keys and amounts. */
  private def must[A](v: Either[VocabError, A]): A = v.fold(e => fail(s"$e"), identity)

  private def staking(k: Key): native.Credential[Staking] =
    must(Convert.credential[Staking](k.credential))

  private def drepCredential(k: Key): native.Credential[DRepRole] =
    must(Convert.credential[DRepRole](k.credential))

  private def coldCredential(k: Key): native.Credential[ColdCommittee] =
    must(Convert.credential[ColdCommittee](k.credential))

  private def poolId(k: Key): KeyHash[StakePool] = must(Convert.keyHash[StakePool](k.hash))

  private def compact(n: BigInt): CompactCoin = must(CompactCoin.fromBigInt(n))

  /** A Conway ledger with three DReps, two pools, three delegating accounts and a funded payer;
    * `tweak` changes its parameters.
    */
  private final class World(val pv: Int, tweak: ProtocolParams => ProtocolParams = identity):
    val payer = key()
    val dreps = Vector.fill(3)(key())
    val stakes = Vector.fill(3)(key())
    val pools = Vector.fill(2)(key())
    val poolOwner = key()
    val committeeCold = Vector.fill(2)(key())
    val committeeHot = Vector.fill(2)(key())
    val fundIn: TxIn = txIn(77)
    val fundCoin: BigInt = 10000 * ada
    val treasury: BigInt = 100000 * ada
    val params: ProtocolParams = tweak(
      TestLedger
        .params(pv)
        // no monetary expansion or treasury cut: the treasury moves only through governance
        .copy(
          drepDeposit = 500 * ada,
          drepActivity = 20,
          govActionDeposit = 1000 * ada,
          govActionLifetime = 3,
          committeeMaxTermLength = 100,
          committeeMinSize = 0,
          rho = Rational.zero,
          tau = Rational.zero,
          poolDeposit = 500 * ada,
          poolVotingThresholds = PoolVotingThresholds(half, half, half, half, half),
          drepVotingThresholds =
            DRepVotingThresholds(half, half, half, half, half, half, half, half, half, half)
        )
    )

    def poolParams(k: Key): PoolParams =
      PoolParams(
        k.hash,
        Blake2b.hash256.hash(k.hash),
        0,
        0,
        Rational(1, 10),
        RewardAccount(0, poolOwner.credential),
        Set(poolOwner.hash),
        Bytes.empty,
        None
      )

    /** Stake account `i` delegates to pool `i % 2` and to DRep `i % 3`; the pool owner's account is
      * registered and delegates to neither. The pools list their delegators and the DReps theirs,
      * the deposit pot is the obligation, the mark snapshot is the stake distribution of the state,
      * and the reserves make the total the supply.
      */
    def initial: Step =
      val stakeUtxos = stakes.zipWithIndex.map { case (sk, i) =>
        txIn(100 + i) -> ConwayTestKit.out(payer.baseAddress(sk), 1000 * ada)
      }
      val funded =
        NativeRules.stateIn[Conway](
          pv,
          stakeUtxos :+ (fundIn -> ConwayTestKit.out(payer.address(), fundCoin))
        )
      val registered =
        pools.foldLeft(funded)((nes, p) => Build.pool(nes, poolParams(p), params.poolDeposit))
      val delegations = stakes.zipWithIndex.map { case (sk, i) =>
        (
          staking(sk),
          poolId(pools(i % 2)),
          must(Convert.drep(DRep.Registered(dreps(i % 3).credential)))
        )
      }
      val keyDeposit = compact(params.keyDeposit)
      val accounts = ConwayAccounts(
        Sorted.map(
          delegations.map((c, p, d) =>
            c -> ConwayAccountState(CompactCoin.fromUnsigned(0L), keyDeposit, Some(p), Some(d))
          ) :+ (staking(poolOwner) ->
            ConwayAccountState(CompactCoin.fromUnsigned(0L), keyDeposit, None, None))
        )
      )
      val ls = registered.es.ls
      val stakePools = ls.cert.pState.stakePools.transform((id, s) =>
        s.copy(delegators = Sorted.set(delegations.collect { case (c, p, _) if p == id => c }))
      )
      val drepStates = Sorted.map(dreps.zipWithIndex.map { case (k, i) =>
        drepCredential(k) -> native.DRepState(
          EpochNo.fromUnsigned(1000L),
          None,
          compact(params.drepDeposit),
          Sorted.set(stakes.zipWithIndex.collect { case (sk, j) if j % 3 == i => staking(sk) })
        )
      })
      val committee = Some(Committee(Map.empty, Rational.zero))
      val gov0 = ls.utxo.gov
      // the pulser of a state before its first boundary: the ratification of nothing over the
      // enact state as it stands
      val enact =
        EnactState(committee, gov0.constitution, params, params, treasury, Map.empty, PrevIds())
      val gov = gov0.copy(
        committee = committee,
        curPParams = params,
        prevPParams = params,
        drepPulsing = DRComplete(
          PulsingSnapshot.empty,
          RatifyState(enact, Vector.empty, Set.empty, delayed = false)
        )
      )
      val cert = ls.cert.copy(
        vState = ls.cert.vState.copy(dreps = drepStates),
        pState = ls.cert.pState.copy(stakePools = stakePools),
        dState = ls.cert.dState.copy(accounts = accounts)
      )
      val governed = ls.copy[Conway](cert = cert, utxo = ls.utxo.copy(gov = gov))
      val pending = registered.copy(es = registered.es.copy(ls = governed))
      val deposited = native.Coin(NativeRules.obligation(pending))
      val withDeposits = governed.copy[Conway](utxo = governed.utxo.copy(deposited = deposited))
      val mark = StakeDistribution.snapshot(
        EraLedger.activeStake(withDeposits),
        withDeposits.cert.pState.stakePools
      )
      val unreserved = Step(
        registered.copy(es =
          registered.es.copy(
            chainAccount = ChainAccountState(native.Coin(treasury), native.Coin.zero),
            ls = withDeposits,
            snapshots = registered.es.snapshots.copy(mark = mark)
          )
        ),
        fundIn,
        fundCoin,
        0
      )
      val reserves = native.Coin(Supply - unreserved.total)
      unreserved.copy(nes =
        unreserved.nes.copy(es =
          unreserved.nes.es
            .copy(chainAccount = unreserved.nes.es.chainAccount.copy(reserves = reserves))
        )
      )

  /** The native state of a step, with the output that funds the next transaction. */
  private final case class Step(
      nes: NewEpochState[Conway],
      fund: TxIn,
      fundCoin: BigInt,
      nonce: Int
  ):
    def gov: ConwayGovState = nes.es.ls.utxo.gov
    def vState: VState = nes.es.ls.cert.vState
    def pState: PState = nes.es.ls.cert.pState
    def accounts: SortedMap[native.Credential[Staking], ConwayAccountState] =
      nes.es.ls.cert.dState.accounts.states
    def epoch: BigInt = nes.epoch.toBigInt
    def params: ProtocolParams = gov.curPParams
    def treasury: BigInt = nes.es.chainAccount.treasury.value
    def donation: BigInt = nes.es.ls.utxo.donation.value
    def deposited: BigInt = nes.es.ls.utxo.deposited.value

    def account(k: Key): ConwayAccountState =
      accounts.getOrElse(staking(k), fail(s"no account of ${k.credential}"))

    def drepState(k: Key): native.DRepState =
      vState.dreps.getOrElse(drepCredential(k), fail(s"no DRep ${k.credential}"))

    /** Total value in existence; the supply when the ledger is consistent. */
    def total: BigInt =
      val u = nes.es.ls.utxo
      u.utxo.utxo.coin + u.fees.value + u.deposited.value + u.donation.value + treasury +
        nes.es.chainAccount.reserves.value + accounts.valuesIterator.map(_.balance.toBigInt).sum

  private def env(st: Step, n: Int): TxEnv =
    TxEnv(
      slot = st.epoch * 100 + 10,
      epoch = st.epoch,
      network = 0,
      firstSlotNextEpoch = st.epoch * 100 + 100,
      stabilityWindow = 20,
      txIndex = n,
      clock = Some(PosixClock.Total(slot => slot * 1000 + 1596059091000L)),
      evaluator = xyz.kd5ujc.scarab.plutus.ScarabEvaluator.default,
      decoder = xyz.kd5ujc.scarab.plutus.ScarabEvaluator.defaultDecoder
    )

  /** Submit one transaction paid by `payer`; `deposits` and `refunds` balance the certificates. */
  private def submit(
      w: World,
      st: Step,
      signers: Vector[Key],
      certs: Vector[TestLedger.Cert] = Vector.empty,
      proposals: Vector[Proposal] = Vector.empty,
      votes: Vector[(Voter, Vector[(GovActionId, Vote)])] = Vector.empty,
      donation: BigInt = 0,
      deposits: BigInt = 0,
      refunds: BigInt = 0,
      withdrawals: Map[RewardAccount, BigInt] = Map.empty
  ): Either[Vector[Failure], Step] =
    val fee = ConwayTestKit.maxFee(st.params)
    val change = st.fundCoin - fee - deposits + refunds - donation + withdrawals.map(_._2).sum
    val built = ConwayTestKit.tx(
      ConwayTestKit.Body(
        Vector(st.fund),
        Vector(ConwayTestKit.out(w.payer.address(), change)),
        fee,
        certificates = certs,
        withdrawals = withdrawals,
        votes = votes,
        proposals = proposals,
        donation = donation
      ),
      w.payer +: signers
    )
    judge(st.nes, built, env(st, st.nonce))
      .map(next => Step(next, TxIn(built.id, 0), change, st.nonce + 1))

  /** Conway's LEDGER on the era types on a transaction built with true bytes: its failures in the
    * reference's order, or the state after it ([[ConwayTestKit.ledger]]).
    */
  private def judge(
      nes: NewEpochState[Conway],
      built: ConwayTestKit.Built,
      ctx: TxEnv
  ): Either[Vector[Failure], NewEpochState[Conway]] = ConwayTestKit.ledger(nes, built, ctx)

  private def ok[A](r: Either[Vector[Failure], A]): A = r.fold(f => fail(s"refused: $f"), identity)

  /** The rule's refusal of a transaction, or `None` if it is accepted. */
  private def refusal[A](r: Either[Vector[Failure], A]): Option[Failure] = r match
    case Left(Vector(f)) => Some(f)
    case Left(other)     => fail(s"not a refusal of one failure: $other")
    case Right(_)        => None

  /** POOL's refusal of the VRF key hash `vrf` another pool holds, for the pool of `op`. */
  private def vrfTaken(op: Key, vrf: Bytes): Failure =
    Fails.pool(
      ShelleyPoolPredFailure.VRFKeyHashAlreadyRegistered(
        poolId(op),
        must(VRFVerKeyHash.fromBytes(vrf))
      )
    )

  /** The state one epoch later: the tick into the next epoch, on the state the rules left. */
  private def boundary(st: Step): Step = boundaryUnder(globals)(st)

  /** [[boundary]] with the constants `g`, a reference build among them. */
  private def boundaryUnder(g: LedgerGlobals)(st: Step): Step =
    NativeRules.boundary(EraNes.InEra(ShelleyBasedEra.SConway, st.nes), g) match
      case next: EraNes.InEra[x] =>
        val nes = NewEpochState
          .retype(next.era, ShelleyBasedEra.SConway)(next.nes)
          .getOrElse(fail(s"the boundary left Conway for ${next.era}"))
        st.copy(nes = nes)

  private def returnAccount(w: World, i: Int): RewardAccount =
    RewardAccount(0, w.stakes(i).credential)

  private def proposal(w: World, action: GovAction, i: Int = 0): Proposal =
    Proposal(w.params.govActionDeposit, returnAccount(w, i), action)

  private def drepVote(k: Key, id: GovActionId, v: Vote) =
    (Voter.DRepVoter(k.credential), Vector(id -> v))

  private def poolVote(k: Key, id: GovActionId, v: Vote) = (Voter.Pool(k.hash), Vector(id -> v))

  /** What the rules keep incrementally and what it must agree with: the supply, the deposit pot
    * against the obligation, the pools' delegators against the accounts, and the instant stake
    * against the UTxO set.
    */
  private def assertInvariants(st: Step, label: String): Unit =
    assertEquals(st.total, Supply, s"$label: supply")
    assertEquals(st.deposited, NativeRules.obligation(st.nes), s"$label: deposit pot")
    assertEquals(
      Invariants.poolDelegators(st.nes.es.ls.cert),
      Vector.empty,
      s"$label: pool delegators"
    )
    val instant = must(
      InstantStakeOps.update(
        Empty.instantStake[Conway],
        st.nes.es.ls.utxo.utxo.utxo.valuesIterator.toVector,
        Nil
      )
    )
    assertEquals(st.nes.es.ls.utxo.instantStake, instant, s"$label: instant stake")

  /** The id of governance action `index` of the last transaction submitted, which made the step's
    * funding output.
    */
  private def idOf(st: Step, index: Int): GovActionId = GovActionId(st.fund.id, index)

  // ---------------------------------------------------------------------------------------------

  // The pulser takes the DReps as they stand at the boundary (`dpDRepState = vsDReps vState`,
  // `Governance.hs:502-506`; `reDRepState = dpDRepState`, `DRepPulser.hs:401-405`; cardano-ledger
  // f649f975), and RATIFY leaves out a DRep with `reCurrentEpoch > drepExpiry` (`Ratify.hs:262-268`).
  // A transaction with a proposal bumps the live expiries by the dormant epochs (`Certs.hs:238-241`;
  // `updateDormantDRepExpiries`, 257-267), which the ratification enacted at the next boundary must
  // not see (blinklabs-io/dingo#6789). The boundary into epoch 6 is dormant because the only
  // proposal lapsed after epoch 5 (`updateNumDormantEpochs`, `Epoch.hs:195-201`), so a proposal in
  // epoch 6 bumps the DRep that voted on the motion from expired to active, after the pulser saw it
  // expired.
  //
  // The motion of no confidence lapses after epoch 5, and the vote sets the voter's expiry to
  // 5 + `drepActivity`; the other two DReps expired long before and stay expired through the bump;
  // the SPOs have no say on the motion. Both proposals' deposits go to the account of a lapsed
  // DRep, so they move no stake that is counted. With `alwaysNoConfidence` the account of the
  // second DRep delegates to AlwaysNoConfidence instead, which counts as yes on the motion
  // (`Ratify.hs:276-278`), and the motion needs two thirds of the DRep stake. `vote` is the voter's
  // vote, none for silence.
  private final case class BoundaryExpiry(
      voter: Key,
      e6: Step,
      bumped: Step,
      e7: Step,
      motion: GovActionId
  )

  private def boundaryExpiry(
      activity: Int,
      vote: Option[Vote],
      alwaysNoConfidence: Boolean
  ): BoundaryExpiry =
    val w = World(
      10,
      p =>
        p.copy(
          drepActivity = activity,
          govActionLifetime = 0,
          poolVotingThresholds = PoolVotingThresholds.zero,
          drepVotingThresholds = p.drepVotingThresholds.copy(motionNoConfidence =
            if alwaysNoConfidence then Rational(2, 3) else half
          )
        )
    )
    val voter = w.dreps(0)
    val lapsed = w.dreps.drop(1).map(drepCredential)
    val s0 = w.initial
    // the voter's expiry is the one its vote sets under `drepActivity = 0`, so that it is the same
    // when it is silent
    val expired = native.ConwayNewEpochState.dreps.modify(dreps =>
      lapsed
        .foldLeft(dreps)((m, c) => m.updated(c, m(c).copy(expiry = EpochNo.fromUnsigned(3L))))
        .updated(
          drepCredential(voter),
          dreps(drepCredential(voter)).copy(expiry = EpochNo.fromUnsigned(5L))
        )
    )(s0.nes)
    val delegated =
      if !alwaysNoConfidence then expired
      else
        val noConfidence = staking(w.stakes(1))
        val accounts = native.ConwayNewEpochState.accounts.modify(a =>
          a.copy(states =
            a.states.updated(
              noConfidence,
              a.states(noConfidence).copy(drep = Some(native.DRep.DRepAlwaysNoConfidence))
            )
          )
        )(expired)
        native.ConwayNewEpochState.dreps.modify(dreps =>
          dreps.updated(
            lapsed(0),
            dreps(lapsed(0)).copy(delegators = dreps(lapsed(0)).delegators - noConfidence)
          )
        )(accounts)
    val start = s0.copy(nes = delegated)
    val proposed = ok(
      submit(
        w,
        start,
        Vector.empty,
        proposals = Vector(proposal(w, GovAction.NoConfidence(None), 2)),
        deposits = 1000 * ada
      )
    )
    val motion = idOf(proposed, 0)
    val voted = vote.fold(proposed)(v =>
      ok(submit(w, proposed, Vector(voter), votes = Vector(drepVote(voter, motion, v))))
    )
    val e6 = boundary(voted)
    // epoch 6: an information action bumps the live expiries by the dormant epochs
    val bumped = ok(
      submit(
        w,
        e6,
        Vector.empty,
        proposals = Vector(proposal(w, GovAction.Info, 2)),
        deposits = 1000 * ada
      )
    )
    val e7 = boundary(bumped)
    Vector(start -> "start", voted -> "voted", e6 -> "epoch 6", bumped -> "bumped", e7 -> "epoch 7")
      .foreach(assertInvariants.tupled)
    BoundaryExpiry(voter, e6, bumped, e7, motion)

  /** The pulser started at the boundary into epoch 6 took the voter expired, and the proposal in
    * epoch 6 made it active again in the live state.
    */
  private def assertBumpedAfterTheSnapshot(r: BoundaryExpiry): Unit =
    assertEquals(r.e6.vState.numDormantEpochs.toBigInt, BigInt(1))
    assertEquals(
      r.e6.gov.drepPulsing.snapshot.drepState.get(r.voter.credential).map(_.expiry),
      Some(BigInt(5))
    )
    assertEquals(r.bumped.drepState(r.voter).expiry.toBigInt, BigInt(6))
    assertEquals(r.bumped.vState.numDormantEpochs.toBigInt, BigInt(0))

  test("RATIFY reads the DRep expiries of the boundary, not the ones a later proposal bumps") {
    val r = boundaryExpiry(activity = 0, Some(Vote.Yes), alwaysNoConfidence = false)
    assertBumpedAfterTheSnapshot(r)
    // the voter was left out, so the motion is not enacted: it lapsed and is removed, and the
    // committee is as it was
    assertEquals(r.e6.gov.drepPulsing.ratify.enacted.map(_.id), Vector.empty)
    assert(r.e6.gov.committee.isDefined)
    assertEquals(r.e7.gov.committee, r.e6.gov.committee)
    assert(
      !r.e7.gov.proposals.stored.actions.exists(_.id == r.motion),
      "the lapsed motion is still stored"
    )
    // the control: with the voter active at the boundary into epoch 6, the same vote carries the
    // motion, so the outcome above turns on the expiry the pulser read alone
    val control = boundaryExpiry(activity = 1, Some(Vote.Yes), alwaysNoConfidence = false)
    assertEquals(control.e6.drepState(control.voter).expiry.toBigInt, BigInt(6))
    assertEquals(control.e6.gov.drepPulsing.ratify.enacted.map(_.id), Vector(control.motion))
    assertEquals(control.e7.gov.committee, None)
  }

  test(
    "a DRep that a later proposal bumps does not hold back a motion by voting no, or by silence"
  ) {
    // a DRep that votes no, or does not vote, counts against the motion only while it is active
    // (`Ratify.hs:266-275`, cardano-ledger f649f975); left out, the AlwaysNoConfidence stake alone
    // carries the motion
    Vector(Some(Vote.No), None).foreach { vote =>
      val r = boundaryExpiry(activity = 0, vote, alwaysNoConfidence = true)
      assertBumpedAfterTheSnapshot(r)
      assertEquals(r.e6.gov.drepPulsing.ratify.enacted.map(_.id), Vector(r.motion), s"$vote")
      assertEquals(r.e7.gov.committee, None, s"$vote")
    }
    // the control: with the voter active at the boundary into epoch 6, its no holds the motion
    // to half of the stake, short of two thirds
    val control = boundaryExpiry(activity = 1, Some(Vote.No), alwaysNoConfidence = true)
    assertEquals(control.e6.drepState(control.voter).expiry.toBigInt, BigInt(6))
    assertEquals(control.e6.gov.drepPulsing.ratify.enacted.map(_.id), Vector.empty)
    assert(control.e6.gov.committee.isDefined)
    assertEquals(control.e7.gov.committee, control.e6.gov.committee)
  }

  test("a treasury withdrawal that the DReps accept is enacted two boundaries after the vote") {
    val w = World(10)
    val target = w.stakes(1)
    val action = GovAction.TreasuryWithdrawals(
      Vector(RewardAccount(0, target.credential) -> (10 * ada)),
      None
    )
    val s0 = w.initial
    assertInvariants(s0, "start")
    val s1 = ok(
      submit(w, s0, Vector.empty, proposals = Vector(proposal(w, action)), deposits = 1000 * ada)
    )
    assertInvariants(s1, "proposed")
    val id = idOf(s1, 0)
    val s2 = ok(
      submit(
        w,
        s1,
        w.dreps,
        votes = w.dreps.map(drepVote(_, id, Vote.Yes))
      )
    )
    val e6 = boundary(s2)
    assertInvariants(e6, "epoch 6")
    val ratified = e6.gov.drepPulsing.ratify
    assertEquals(ratified.enacted.map(_.id), Vector(id))
    // nothing moves until the next boundary
    assertEquals(e6.treasury, 100000 * ada)
    val e7 = boundary(e6)
    assertInvariants(e7, "epoch 7")
    assertEquals(e7.treasury, 100000 * ada - 10 * ada)
    assertEquals(
      e7.account(target).balance.toBigInt,
      10 * ada,
      "the withdrawal reaches the account"
    )
    assertEquals(
      e7.account(w.stakes(0)).balance.toBigInt,
      1000 * ada,
      "the deposit goes back to the return account"
    )
    assert(e7.gov.proposals.stored.actions.isEmpty)
  }

  test("an info action is never ratified: it expires and its deposit is returned") {
    val w = World(10)
    val s1 = ok(
      submit(
        w,
        w.initial,
        Vector.empty,
        proposals = Vector(proposal(w, GovAction.Info)),
        deposits = 1000 * ada
      )
    )
    val id = idOf(s1, 0)
    val s2 = ok(
      submit(
        w,
        s1,
        w.dreps ++ w.pools,
        votes = w.dreps.map(drepVote(_, id, Vote.Yes)) ++ w.pools.map(poolVote(_, id, Vote.Yes))
      )
    )
    // proposed in epoch 5 with lifetime 3: expires after epoch 8
    val steps = Iterator.iterate(s2)(boundary).take(6).toVector
    steps.foreach(st => assertInvariants(st, s"epoch ${st.epoch}"))
    // epoch 8 is the last of its life; the pulser of epoch 9 marks it expired; the boundary into 10
    // removes it and returns the deposit
    assert(steps(4).gov.proposals.stored.actions.nonEmpty)
    val e10 = steps(5)
    assertEquals(e10.epoch, BigInt(10))
    assert(e10.gov.proposals.stored.actions.isEmpty, "expired and removed")
    assertEquals(e10.account(w.stakes(0)).balance.toBigInt, 1000 * ada)
    assertEquals(e10.deposited, NativeRules.obligation(e10.nes))
  }

  test("a parameter change is enacted and removes its competitor, refunding both deposits") {
    val w = World(10)
    val a1 = GovAction.ParameterChange(None, conwayUpdate(16 -> (7 * ada)), None)
    val a2 = GovAction.ParameterChange(None, conwayUpdate(16 -> (9 * ada)), None)
    val s1 = ok(
      submit(
        w,
        w.initial,
        Vector.empty,
        proposals = Vector(proposal(w, a1, 0), proposal(w, a2, 1)),
        deposits = 2000 * ada
      )
    )
    val id1 = idOf(s1, 0)
    val s2 = ok(submit(w, s1, w.dreps, votes = w.dreps.take(2).map(drepVote(_, id1, Vote.Yes))))
    val e6 = boundary(s2)
    val e7 = boundary(e6)
    assertInvariants(e7, "enacted")
    assertEquals(e7.params.minPoolCost, 7 * ada)
    assertEquals(e7.params.minFeeA, w.params.minFeeA)
    assertEquals(e7.gov.proposals.stored.roots.paramUpdate, Some(id1))
    assert(e7.gov.proposals.stored.actions.isEmpty, "the competing proposal is gone")
    assertEquals(e7.account(w.stakes(0)).balance.toBigInt, 1000 * ada)
    assertEquals(e7.account(w.stakes(1)).balance.toBigInt, 1000 * ada)
    assertEquals(e7.gov.prevPParams.minPoolCost, BigInt(0))
  }

  test("a hard fork needs the pools as well as the DReps") {
    val w = World(10)
    val fork = GovAction.HardFork(None, 11, 0)
    val s1 = ok(
      submit(
        w,
        w.initial,
        Vector.empty,
        proposals = Vector(proposal(w, fork)),
        deposits = 1000 * ada
      )
    )
    val id = idOf(s1, 0)
    // DReps alone: not enough
    val dOnly = ok(submit(w, s1, w.dreps, votes = w.dreps.map(drepVote(_, id, Vote.Yes))))
    val e6 = boundary(dOnly)
    assertEquals(e6.gov.drepPulsing.ratify.enacted, Vector.empty)
    // both pools (each holds half of the stake of the three accounts' pools) and the DReps
    val both = ok(
      submit(
        w,
        s1,
        w.dreps ++ w.pools,
        votes = w.dreps.map(drepVote(_, id, Vote.Yes)) ++ w.pools.map(poolVote(_, id, Vote.Yes))
      )
    )
    val f7 = boundary(boundary(both))
    assertInvariants(f7, "forked")
    assertEquals(f7.params.version, (BigInt(11), BigInt(0)))
    assertEquals(f7.gov.proposals.stored.roots.hardFork, Some(id))
  }

  test("during the bootstrap phase DRep thresholds are zero and DRep votes are refused") {
    val w = World(9)
    val s0 = w.initial
    val info = proposal(w, GovAction.Info)
    val s1 = ok(submit(w, s0, Vector.empty, proposals = Vector(info), deposits = 1000 * ada))
    val id = idOf(s1, 0)
    // a DRep may vote on an info action, but not on anything else in the bootstrap phase
    ok(submit(w, s1, w.dreps, votes = Vector(drepVote(w.dreps(0), id, Vote.Yes))))
    val param = GovAction.ParameterChange(None, conwayUpdate(24 -> 4), None)
    val p1 =
      ok(submit(w, s1, Vector.empty, proposals = Vector(proposal(w, param)), deposits = 1000 * ada))
    val pid = idOf(p1, 0)
    val denied = submit(w, p1, w.dreps, votes = Vector(drepVote(w.dreps(0), pid, Vote.Yes)))
    assertEquals(
      refusal(denied),
      Some(
        Fails.gov(
          ConwayGovPredFailure.DisallowedVotesDuringBootstrap(
            NonEmptyList.one(Voter.DRepVoter(w.dreps(0).credential) -> pid)
          )
        )
      )
    )
    // treasury withdrawals cannot even be proposed
    val tw = GovAction.TreasuryWithdrawals(Vector(returnAccount(w, 1) -> ada), None)
    val refused =
      submit(w, s1, Vector.empty, proposals = Vector(proposal(w, tw)), deposits = 1000 * ada)
    assertEquals(
      refusal(refused),
      Some(
        Fails.gov(
          ConwayGovPredFailure.DisallowedProposalDuringBootstrap(
            ConwayTestKit.proposalProcedure(proposal(w, tw))
          )
        )
      )
    )
    // the zero DRep threshold lets a parameter change nobody voted for through (the committee and
    // pools do not stand in the way: the pools may not vote on a non-security parameter)
    val e7 = boundary(boundary(p1))
    assertEquals(e7.params.maxCollateralInputs, BigInt(4))
  }

  test(
    "a new committee is elected, its members authorise hot keys and then gate treasury withdrawals"
  ) {
    val w = World(10)
    val members = w.committeeCold.map(_.credential -> BigInt(60)).toMap
    val update = GovAction.UpdateCommittee(None, Set.empty, members, Rational(1, 2))
    val s1 = ok(
      submit(
        w,
        w.initial,
        Vector.empty,
        proposals = Vector(proposal(w, update)),
        deposits = 1000 * ada
      )
    )
    val id = idOf(s1, 0)
    val s2 = ok(
      submit(
        w,
        s1,
        w.dreps ++ w.pools,
        votes = w.dreps.map(drepVote(_, id, Vote.Yes)) ++ w.pools.map(poolVote(_, id, Vote.Yes))
      )
    )
    val e7 = boundary(boundary(s2))
    assertInvariants(e7, "elected")
    assertEquals(e7.gov.committee.map(_.members.keySet), Some(members.keySet))
    assertEquals(e7.gov.committee.map(_.threshold), Some(Rational(1, 2)))
    // hot key authorisation
    val auth = w.committeeCold.zip(w.committeeHot).map { case (c, h) =>
      TestLedger.Cert.CommitteeAuthorize(c.credential, h.credential)
    }
    val e7a = ok(submit(w, e7, w.committeeCold, certs = auth))
    assertEquals(
      e7a.vState.committeeState.creds.keySet.toSet,
      w.committeeCold.map(coldCredential).toSet
    )
    // a withdrawal now needs the committee: DReps alone are not enough
    val tw = GovAction.TreasuryWithdrawals(Vector(returnAccount(w, 2) -> (5 * ada)), None)
    val t1 =
      ok(submit(w, e7a, Vector.empty, proposals = Vector(proposal(w, tw)), deposits = 1000 * ada))
    val tid = idOf(t1, 0)
    val dOnly = ok(submit(w, t1, w.dreps, votes = w.dreps.map(drepVote(_, tid, Vote.Yes))))
    val none = boundary(boundary(dOnly))
    assertEquals(none.treasury, 100000 * ada, "no committee vote, no withdrawal")
    // with one of the two members voting yes the ratio is 1/2, which meets the threshold
    val withCommittee = ok(
      submit(
        w,
        t1,
        w.dreps ++ w.committeeHot,
        votes = w.dreps.map(drepVote(_, tid, Vote.Yes)) :+
          (Voter.CommitteeHot(w.committeeHot(0).credential), Vector(tid -> Vote.Yes))
      )
    )
    val paid = boundary(boundary(withCommittee))
    assertInvariants(paid, "paid")
    assertEquals(paid.treasury, 100000 * ada - 5 * ada)
  }

  test("no confidence removes the committee; a constitution cannot pass without one") {
    val w = World(10)
    val noConfidence = GovAction.NoConfidence(None)
    val constitution = GovAction.NewConstitution(
      None,
      Some(Bytes(Vector.fill(28)(5.toByte))),
      Anchor("https://c.invalid", Bytes(Vector.fill(32)(9.toByte)))
    )
    val s1 = ok(
      submit(
        w,
        w.initial,
        Vector.empty,
        proposals = Vector(proposal(w, noConfidence), proposal(w, constitution, 1)),
        deposits = 2000 * ada
      )
    )
    val a = idOf(s1, 0)
    val b = idOf(s1, 1)
    val s2 = ok(
      submit(
        w,
        s1,
        w.dreps ++ w.pools,
        votes = w.dreps.flatMap(d => Vector(drepVote(d, a, Vote.Yes), drepVote(d, b, Vote.Yes))) ++
          w.pools.map(poolVote(_, a, Vote.Yes))
      )
    )
    val e6 = boundary(s2)
    // the delaying no-confidence action is first in line, so the constitution waits behind it
    assertEquals(e6.gov.drepPulsing.ratify.enacted.map(_.id), Vector(a))
    assert(e6.gov.drepPulsing.ratify.delayed)
    val e7 = boundary(e6)
    assertInvariants(e7, "after")
    assertEquals(e7.gov.committee, None)
    assertEquals(e7.gov.proposals.stored.roots.committee, Some(a))
    val e8 = boundary(e7)
    assertEquals(e8.gov.constitution.script, None, "no committee, no constitution")
    assertInvariants(e8, "still pending")
  }

  test(
    "a new constitution is recorded when the DReps accept it and the committee threshold is zero"
  ) {
    val w = World(10)
    val constitution = GovAction.NewConstitution(
      None,
      Some(Bytes(Vector.fill(28)(5.toByte))),
      Anchor("https://c.invalid", Bytes(Vector.fill(32)(9.toByte)))
    )
    val s1 = ok(
      submit(
        w,
        w.initial,
        Vector.empty,
        proposals = Vector(proposal(w, constitution)),
        deposits = 1000 * ada
      )
    )
    val b = idOf(s1, 0)
    val s2 = ok(submit(w, s1, w.dreps, votes = w.dreps.map(drepVote(_, b, Vote.Yes))))
    val e7 = boundary(boundary(s2))
    assertInvariants(e7, "after")
    assertEquals(e7.gov.constitution.script, Some(Bytes(Vector.fill(28)(5.toByte))))
    assertEquals(e7.gov.constitution.anchor.url, "https://c.invalid")
    assertEquals(e7.gov.proposals.stored.roots.constitution, Some(b))
  }

  test(
    "DRep registration, delegation, update and retirement keep the reverse index and the deposits"
  ) {
    val w = World(10)
    val newDRep = key()
    val voterStake = w.stakes(2)
    val s0 = w.initial
    val reg = ok(
      submit(
        w,
        s0,
        Vector(newDRep),
        certs = Vector(TestLedger.Cert.RegisterDRep(newDRep.credential, 500 * ada, None)),
        deposits = 500 * ada
      )
    )
    assertInvariants(reg, "registered")
    val del = ok(
      submit(
        w,
        reg,
        Vector(voterStake),
        certs = Vector(
          TestLedger.Cert.Delegate(
            voterStake.credential,
            None,
            Some(DRep.Registered(newDRep.credential)),
            None
          )
        )
      )
    )
    assertEquals(del.drepState(newDRep).delegators.toSet, Set(staking(voterStake)))
    // PV10: the old DRep forgets the delegator
    assert(!del.drepState(w.dreps(2)).delegators.contains(staking(voterStake)))
    val retire = ok(
      submit(
        w,
        del,
        Vector(newDRep),
        certs = Vector(TestLedger.Cert.UnregisterDRep(newDRep.credential, 500 * ada)),
        refunds = 500 * ada
      )
    )
    assertInvariants(retire, "retired")
    assertEquals(retire.account(voterStake).drep, None)
    assert(!retire.vState.dreps.contains(drepCredential(newDRep)))
  }

  test("a treasury donation joins the treasury at the epoch boundary and conserves the supply") {
    val w = World(10)
    val d = ok(submit(w, w.initial, Vector.empty, donation = 123 * ada))
    assertEquals(d.donation, 123 * ada)
    assertInvariants(d, "donated")
    val next = boundary(d)
    assertEquals(next.donation, BigInt(0))
    assertEquals(next.treasury, d.treasury + 123 * ada)
    assertInvariants(next, "moved")
  }

  test("a transaction names the treasury only if it is right") {
    val w = World(10)
    val s0 = w.initial
    val fee = ConwayTestKit.maxFee(s0.params)
    def naming(treasury: BigInt) =
      ConwayTestKit.tx(
        ConwayTestKit.Body(
          Vector(s0.fund),
          Vector(ConwayTestKit.out(w.payer.address(), s0.fundCoin - fee)),
          fee,
          currentTreasury = Some(treasury)
        ),
        Vector(w.payer)
      )
    assertEquals(
      refusal(judge(s0.nes, naming(5), env(s0, 0))),
      Some(
        ConwayLedgerPredFailure.ConwayTreasuryValueMismatch(
          era.Mismatch(native.Coin(5), native.Coin(s0.treasury))
        )
      )
    )
    assert(judge(s0.nes, naming(s0.treasury), env(s0, 0)).isRight)
  }

  test("the reference-script fee grows by 1.2 for every 25 KiB") {
    val base = Rational(15)
    // Conway's multiplier and stride, which its parameters fix (`Conway/Tx.hs:122-142`,
    // cardano-ledger f649f975)
    val p = era.EraPParams.conway
    val pp = era.PParams[Conway](
      era.conway.ConwayPParams
        .fromStored(TestLedger.params(10))
        .fold(e => fail(e.toString), identity)
    )
    def fee(size: Long): BigInt =
      era.conway.ConwayTx
        .tierRefScriptFee(
          p.ppRefScriptCostMultiplierG.get(pp),
          p.ppRefScriptCostStrideG.get(pp),
          base,
          size
        )
        .value
    assertEquals(fee(0), BigInt(0))
    assertEquals(fee(1000), BigInt(15000))
    assertEquals(fee(25600), BigInt(15 * 25600))
    // 25600 at 15 plus 400 at 18
    assertEquals(fee(26000), BigInt(15 * 25600 + 400 * 18))
    assertEquals(fee(51200), BigInt(15 * 25600 + 18 * 25600))
  }

  property("supply and deposit pot survive any mix of votes, proposals and boundaries") {
    val voteGen = Gen.oneOf(Vote.Yes, Vote.No, Vote.Abstain)
    forAll(Gen.listOfN(3, voteGen), Gen.listOfN(2, voteGen), Gen.choose(1, 5)) { (dv, pv, steps) =>
      val w = World(10)
      val tw = GovAction.TreasuryWithdrawals(Vector(returnAccount(w, 1) -> (3 * ada)), None)
      val param = GovAction.ParameterChange(None, conwayUpdate(16 -> ada), None)
      val s1 = ok(
        submit(
          w,
          w.initial,
          Vector.empty,
          proposals =
            Vector(proposal(w, tw), proposal(w, param, 1), proposal(w, GovAction.Info, 2)),
          deposits = 3000 * ada
        )
      )
      val ids = (0 until 3).map(idOf(s1, _))
      val s2 = ok(
        submit(
          w,
          s1,
          w.dreps ++ w.pools,
          votes = w.dreps.zip(dv).map { case (d, v) =>
            (Voter.DRepVoter(d.credential), ids.map(_ -> v).toVector)
          } ++
            w.pools.zip(pv).map { case (p, v) => (Voter.Pool(p.hash), Vector(ids(2) -> v)) }
        )
      )
      val states = Iterator.iterate(s2)(boundary).take(steps + 1).toVector
      states.forall(st => st.total == Supply && st.deposited == NativeRules.obligation(st.nes))
    }
  }

  /** Every account that delegates to a registered DRep is among its delegators, and every delegator
    * of a DRep delegates to it.
    */
  private def assertDRepIndex(st: Step): Unit =
    st.accounts.foreach { (c, a) =>
      a.drep.foreach {
        case native.DRep.DRepKeyHash(h) =>
          assert(st.vState.dreps.get(native.Credential.KeyHashObj(h)).exists(_.delegators(c)))
        case native.DRep.DRepScriptHash(h) =>
          assert(st.vState.dreps.get(native.Credential.ScriptHashObj(h)).exists(_.delegators(c)))
        case native.DRep.DRepAlwaysAbstain | native.DRep.DRepAlwaysNoConfidence => ()
      }
    }
    st.vState.dreps.foreach { (d, state) =>
      val delegated = d match
        case native.Credential.KeyHashObj(h)    => native.DRep.DRepKeyHash(h)
        case native.Credential.ScriptHashObj(h) => native.DRep.DRepScriptHash(h)
      state.delegators.foreach(c =>
        assertEquals(st.accounts.get(c).flatMap(_.drep), Some(delegated))
      )
    }

  property(
    "DRep and delegation certificates keep the supply, the deposit pot and the reverse index"
  ) {
    forAll(Gen.listOfN(14, Gen.choose(0, 4)), Gen.listOfN(14, Gen.choose(0, 9))) { (ops, picks) =>
      val w = World(10)
      def pick(n: Int, size: Int) = if size == 0 then 0 else n % size
      ops.zip(picks).foldLeft((w.initial, Vector.empty[Key])) { case ((st, extra), (op, p)) =>
        val staker = w.stakes(p % 3)
        val (next, more) = op match
          case 0 =>
            val k = key()
            val registered = submit(
              w,
              st,
              Vector(k),
              certs = Vector(TestLedger.Cert.RegisterDRep(k.credential, 500 * ada, None)),
              deposits = 500 * ada
            )
            (ok(registered), extra :+ k)
          case 1 if extra.nonEmpty =>
            val k = extra(pick(p, extra.size))
            val retired = submit(
              w,
              st,
              Vector(k),
              certs = Vector(TestLedger.Cert.UnregisterDRep(k.credential, 500 * ada)),
              refunds = 500 * ada
            )
            (ok(retired), extra.filterNot(_ == k))
          case 2 =>
            val all = (w.dreps ++ extra).filter(k => st.vState.dreps.contains(drepCredential(k)))
            val target = all(pick(p, all.size))
            val delegated = submit(
              w,
              st,
              Vector(staker),
              certs = Vector(
                TestLedger.Cert.Delegate(
                  staker.credential,
                  None,
                  Some(DRep.Registered(target.credential)),
                  None
                )
              )
            )
            (ok(delegated), extra)
          case 3 =>
            val abstained = submit(
              w,
              st,
              Vector(staker),
              certs = Vector(
                TestLedger.Cert.Delegate(staker.credential, None, Some(DRep.AlwaysAbstain), None)
              )
            )
            (ok(abstained), extra)
          case _ if extra.nonEmpty =>
            val k = extra(pick(p, extra.size))
            val updated =
              submit(
                w,
                st,
                Vector(k),
                certs = Vector(TestLedger.Cert.UpdateDRep(k.credential, None))
              )
            (ok(updated), extra)
          case _ => (st, extra)
        assertEquals(next.total, Supply)
        assertEquals(next.deposited, NativeRules.obligation(next.nes))
        assertDRepIndex(next)
        (next, more)
      }
      true
    }
  }

  // -------------------------------------------------------------------------------------------
  // Protocol-version 11 rules (roadmap B5). The same transactions are refused by the reference node
  // in the devnet scenarios (scripts/devnet/govextra.py); the expected failures are the ones its
  // predicate failures carry.

  test(
    "committee hot keys: authorised but unelected keys may vote before protocol version 11 only"
  ) {
    // the refusal of the hot key's vote before its member is elected and after, and the key
    def scenario(pv: Int) =
      val w = World(pv)
      val member = w.committeeCold(0)
      val hot = w.committeeHot(0)
      val update =
        GovAction.UpdateCommittee(None, Set.empty, Map(member.credential -> BigInt(60)), half)
      val s1 = ok(
        submit(
          w,
          w.initial,
          Vector.empty,
          proposals = Vector(proposal(w, update), proposal(w, GovAction.Info)),
          deposits = 2000 * ada
        )
      )
      val updateId = idOf(s1, 0)
      val infoId = idOf(s1, 1)
      // the proposed member may authorise a hot key while the update is pending
      val s2 = ok(
        submit(
          w,
          s1,
          Vector(member),
          certs = Vector(TestLedger.Cert.CommitteeAuthorize(member.credential, hot.credential))
        )
      )
      def vote(st: Step, id: GovActionId) =
        submit(
          w,
          st,
          Vector(hot),
          votes = Vector((Voter.CommitteeHot(hot.credential), Vector(id -> Vote.Yes)))
        )
      val early = refusal(vote(s2, infoId))
      // elect the member, then the same vote is accepted at every version
      val s3 = ok(
        submit(
          w,
          s2,
          w.dreps ++ w.pools,
          votes = w.dreps.map(drepVote(_, updateId, Vote.Yes)) ++ w.pools.map(
            poolVote(_, updateId, Vote.Yes)
          )
        )
      )
      val elected = boundary(boundary(s3))
      assertEquals(elected.gov.committee.map(_.members.keySet), Some(Set(member.credential)))
      // the epoch boundary dropped the authorisation of a member who was not yet elected: authorise again
      assert(elected.vState.committeeState.creds.isEmpty)
      val again = ok(
        submit(
          w,
          elected,
          Vector(member),
          certs = Vector(TestLedger.Cert.CommitteeAuthorize(member.credential, hot.credential))
        )
      )
      val s4 = ok(
        submit(
          w,
          again,
          Vector.empty,
          proposals = Vector(proposal(w, GovAction.Info)),
          deposits = 1000 * ada
        )
      )
      (early, refusal(vote(s4, idOf(s4, 0))), hot)
    val (early10, late10, _) = scenario(10)
    assertEquals((early10, late10), (None, None))
    val (early11, late11, hot11) = scenario(11)
    assertEquals(
      (early11, late11),
      (
        Some(
          Fails.gov(
            ConwayGovPredFailure.UnelectedCommitteeVoters(NonEmptyList.one(hot11.credential))
          )
        ),
        None
      )
    )
  }

  test("committee hot keys: with no committee every hot key is unelected at protocol version 11") {
    val w = World(11)
    val member = w.committeeCold(0)
    val hot = w.committeeHot(0)
    val update =
      GovAction.UpdateCommittee(None, Set.empty, Map(member.credential -> BigInt(60)), half)
    val s1 = ok(
      submit(
        w,
        w.initial,
        Vector.empty,
        proposals = Vector(proposal(w, update), proposal(w, GovAction.Info)),
        deposits = 2000 * ada
      )
    )
    val s2 = ok(
      submit(
        w,
        s1,
        Vector(member),
        certs = Vector(TestLedger.Cert.CommitteeAuthorize(member.credential, hot.credential))
      )
    )
    val refused = submit(
      w,
      s2,
      Vector(hot),
      votes = Vector((Voter.CommitteeHot(hot.credential), Vector(idOf(s1, 1) -> Vote.Yes)))
    )
    assertEquals(
      refusal(refused),
      Some(
        Fails.gov(ConwayGovPredFailure.UnelectedCommitteeVoters(NonEmptyList.one(hot.credential)))
      )
    )
  }

  test("protocol version 11: a pool registration may not take a VRF key hash another pool holds") {
    def register(w: World, st: Step, op: Key, vrf: Bytes, fresh: Boolean) =
      val params = w.poolParams(op).copy(vrfKeyHash = vrf)
      submit(
        w,
        st,
        Vector(op, w.poolOwner),
        certs = Vector(TestLedger.Cert.RegisterPool(params)),
        deposits = if fresh then w.params.poolDeposit else 0
      )
    def taken(op: Key, vrf: Bytes) =
      Some(vrfTaken(op, vrf))
    def vrfOf(i: Int, w: World) = w.poolParams(w.pools(i)).vrfKeyHash
    def fresh(n: Int) = Blake2b.hash256.hash(Bytes(Vector(0x56, n.toByte)))
    def keys(st: Step) = st.pState.vrfKeyHashes.keysIterator.map(_.bytes).toSet
    val f1 = fresh(1)
    val f2 = fresh(2)
    val w = World(11)
    val a = key()
    val b = key()
    val s0 = w.initial
    // an active pool's key hash is taken, a free one is not
    assertEquals(refusal(register(w, s0, a, vrfOf(0, w), fresh = true)), taken(a, vrfOf(0, w)))
    val s1 = ok(register(w, s0, a, f1, fresh = true))
    assertEquals(refusal(register(w, s1, b, f1, fresh = true)), taken(b, f1))
    // a pool keeps its own key hash when it re-registers, and may not take another pool's
    val s2 = ok(register(w, s1, a, f1, fresh = false))
    assertEquals(refusal(register(w, s2, a, vrfOf(1, w), fresh = false)), taken(a, vrfOf(1, w)))
    // a key hash scheduled by a re-registration is taken too, until the pool goes back to its own
    val s3 = ok(register(w, s2, a, f2, fresh = false))
    // the reference's map: the second re-registration of the epoch forgets the key of the first,
    // which is the key the pool has in use (`Pool.hs:274-286`, cardano-ledger f649f975)
    assertEquals(keys(s3), Set(vrfOf(0, w), vrfOf(1, w), f2))
    assertEquals(refusal(register(w, s3, b, f2, fresh = true)), taken(b, f2))
    val s4 = ok(register(w, s3, a, f1, fresh = false))
    val s5 = ok(register(w, s4, b, f2, fresh = true))
    assertEquals(keys(s5), Set(vrfOf(0, w), vrfOf(1, w), f1, f2))
    assertEquals(refusal(register(w, s5, b, f1, fresh = false)), taken(b, f1))
    // the scheduled change takes effect at the boundary; the other pool keeps its key hash
    assertEquals(
      boundary(s5).pState.stakePools.get(poolId(a)).map(_.vrf),
      Some(must(VRFVerKeyHash.fromBytes(f1)))
    )
  }

  test(
    "a change of minor version at 11 counts the VRF key hashes again: a reaped pool's key stays taken"
  ) {
    // HARDFORK adds the pools to the map it has under 11.1 (`HardFork.hs:107-125`, cardano-ledger
    // f649f975) and under 11.2 at 11.2.4 (`oldPopulateVRFKeyHashes`, cardano-ledger-conway 1.24.0.2
    // 8af7a3a9 `HardFork.hs:105-118`); it is the only part of the boundary that reads the build. The state
    // is in 11.1's layout and the transactions are judged under the default build, as 11.2's layout
    // is not written yet (`ReferenceBuildNotYet.Layout`); POOL refuses a key hash the map holds with
    // the same code at both pins (`Shelley/Rules/Pool.hs:262-267`).
    val reused = Blake2b.hash256.hash(Bytes(Vector(0x57, 1)))
    def countOf(st: Step): Option[Long] =
      st.pState.vrfKeyHashes.get(must(VRFVerKeyHash.fromBytes(reused))).map(_.value.bits)
    def taken(op: Key) =
      Some(vrfTaken(op, reused))

    /** Pool B registers with `reused` at 11.0, a hard fork to 11.1 is enacted, B retires and is
      * reaped; then B registers again with its keys, and a new pool C registers with B's key, each
      * on the state the reaping left.
      */
    def scenario(build: ReferenceBuild)(
        afterFork: Option[Long],
        afterReap: Option[Long],
        verdict: Key => Option[Failure]
    ): Unit =
      val g = globals.copy(referenceBuild = build)
      val w = World(11)
      val b = key()
      val c = key()
      def register(st: Step, op: Key) =
        submit(
          w,
          st,
          Vector(op, w.poolOwner),
          certs = Vector(TestLedger.Cert.RegisterPool(w.poolParams(op).copy(vrfKeyHash = reused))),
          deposits = w.params.poolDeposit
        )
      val s1 = ok(register(w.initial, b))
      assertEquals(countOf(s1), Some(1L), s"${build.name}: registered")
      // a hard fork to 11.1 that the DReps and the pools accept, enacted two boundaries later
      val s2 = ok(
        submit(
          w,
          s1,
          Vector.empty,
          proposals = Vector(proposal(w, GovAction.HardFork(None, 11, 1))),
          deposits = 1000 * ada
        )
      )
      val id = idOf(s2, 0)
      val s3 = ok(
        submit(
          w,
          s2,
          w.dreps ++ w.pools,
          votes = w.dreps.map(drepVote(_, id, Vote.Yes)) ++ w.pools.map(poolVote(_, id, Vote.Yes))
        )
      )
      val forked = boundaryUnder(g)(boundaryUnder(g)(s3))
      assertInvariants(forked, s"${build.name}: forked")
      assertEquals(forked.params.version, (BigInt(11), BigInt(1)), build.name)
      assertEquals(countOf(forked), afterFork, s"${build.name}: after the change of version")
      // B retires at the next boundary, which reaps it
      val s4 = ok(
        submit(
          w,
          forked,
          Vector(b),
          certs = Vector(TestLedger.Cert.RetirePool(b.hash, forked.epoch + 1))
        )
      )
      val reaped = boundaryUnder(g)(s4)
      assertInvariants(reaped, s"${build.name}: reaped")
      assertEquals(reaped.pState.stakePools.get(poolId(b)), None, s"${build.name}: B reaped")
      assertEquals(countOf(reaped), afterReap, s"${build.name}: after the reaping")
      assertEquals(refusal(register(reaped, b)), verdict(b), s"${build.name}: B again")
      assertEquals(refusal(register(reaped, c)), verdict(c), s"${build.name}: C")

    // 11.1, and 11.2 at 11.2.4 (`oldPopulateVRFKeyHashes`, cardano-ledger-conway 1.24.0.2 8af7a3a9
    // `Conway/Rules/HardFork.hs:105-118`): B counted again at the change of version, so its key
    // outlives it
    scenario(ReferenceBuild.Release11_1)(Some(2L), Some(1L), taken)
    scenario(ReferenceBuild.Release11_2)(Some(2L), Some(1L), taken)
  }

  test(
    "entering 11 from 10 the 11.1 build counts a pool once from an empty map, twice from one derived at 10"
  ) {
    // Below 11 the reference's map is empty: POOL writes it only from 11 (`Shelley/Era.hs:259-262`,
    // cardano-ledger f649f975), and HARDFORK first fills it on entering 11 (`HardFork.hs:77-78`).
    // The retired flat conversion derived it from 10; from such a map the 11.1 HARDFORK, which adds
    // to the map it has (`HardFork.hs:107-125`), counts a pool twice, and its key outlives the
    // pool. The storage refuses such a state under 11.1 where it is restored or imported
    // (`StateAdmissionSuite`); 11.2 recomputes the map and reaches the reference's; the Leios build
    // adds to it as 11.1 does (cardano-ledger 2db03976, e752e5588).
    val w = World(10)
    val b = key()
    val c = key()
    val bKey = must(VRFVerKeyHash.fromBytes(w.poolParams(b).vrfKeyHash))
    def countOf(st: Step): Option[Long] = st.pState.vrfKeyHashes.get(bKey).map(_.value.bits)
    def withCounts(st: Step, counts: SortedMap[VRFVerKeyHash, native.NonZero[native.Word64]]) =
      val ls = st.nes.es.ls
      st.copy(nes =
        st.nes.copy(es =
          st.nes.es.copy(ls =
            ls.copy[Conway](cert =
              ls.cert.copy(pState = ls.cert.pState.copy(vrfKeyHashes = counts))
            )
          )
        )
      )
    val none = Sorted.empty[VRFVerKeyHash, native.NonZero[native.Word64]]
    // the test builder seeds the map whatever the version (`Build.pool`): emptied, as at 10
    val clean = withCounts(w.initial, none)
    val registered = ok(
      submit(
        w,
        clean,
        Vector(b, w.poolOwner),
        certs = Vector(TestLedger.Cert.RegisterPool(w.poolParams(b))),
        deposits = w.params.poolDeposit
      )
    )
    assertEquals(registered.pState.vrfKeyHashes, none, "POOL at 10 leaves the map as it is")
    // one count of each registered pool's key, as the retired conversion derived the map
    val derived = withCounts(
      registered,
      registered.pState.stakePools.valuesIterator
        .map(_.vrf)
        .foldLeft(none)((m, k) => m.updated(k, native.NonZero.oneWord))
    )

    /** From `start` at 10: a hard fork to 11.0 enacted, then B retired and reaped, then a new pool
      * C registered with B's key; the count of B's key after the fork and after the reaping, and
      * the verdict on C.
      */
    def scenario(
        build: ReferenceBuild,
        start: Step
    ): (Option[Long], Option[Long], Option[Failure]) =
      val g = globals.copy(referenceBuild = build)
      val s1 = ok(
        submit(
          w,
          start,
          Vector.empty,
          proposals = Vector(proposal(w, GovAction.HardFork(None, 11, 0))),
          deposits = 1000 * ada
        )
      )
      val id = idOf(s1, 0)
      val s2 = ok(
        submit(
          w,
          s1,
          w.dreps ++ w.pools,
          votes = w.dreps.map(drepVote(_, id, Vote.Yes)) ++ w.pools.map(poolVote(_, id, Vote.Yes))
        )
      )
      val forked = boundaryUnder(g)(boundaryUnder(g)(s2))
      assertInvariants(forked, s"${build.name}: forked")
      assertEquals(forked.params.version, (BigInt(11), BigInt(0)), build.name)
      val s3 = ok(
        submit(
          w,
          forked,
          Vector(b),
          certs = Vector(TestLedger.Cert.RetirePool(b.hash, forked.epoch + 1))
        )
      )
      val reaped = boundaryUnder(g)(s3)
      assertEquals(reaped.pState.stakePools.get(poolId(b)), None, s"${build.name}: B reaped")
      val takenBy = submit(
        w,
        reaped,
        Vector(c, w.poolOwner),
        certs = Vector(
          TestLedger.Cert.RegisterPool(
            w.poolParams(c).copy(vrfKeyHash = w.poolParams(b).vrfKeyHash)
          )
        ),
        deposits = w.params.poolDeposit
      )
      (countOf(forked), countOf(reaped), refusal(takenBy))

    // the reference's: counted once on entering 11, free once B is reaped, in every build
    ReferenceBuild.values.foreach(build =>
      assertEquals(scenario(build, registered), (Some(1L), None, None), s"${build.name}: empty map")
    )
    // from the derived map 11.1 counts B twice, and its key outlives it: C is refused; so do the
    // Leios build and 11.2 at 11.2.4, whose HARDFORK adds to the map again
    // (`oldPopulateVRFKeyHashes`, cardano-ledger 2db03976 `Conway/Rules/HardFork.hs:105-118`,
    // e752e5588; cardano-ledger-conway 1.24.0.2 8af7a3a9, e0bdd8d3)
    val taken = vrfTaken(c, w.poolParams(b).vrfKeyHash)
    ReferenceBuild.values.foreach(build =>
      assertEquals(
        scenario(build, derived),
        (Some(2L), Some(1L), Some(taken)),
        s"${build.name}: derived map"
      )
    )
  }

  test("before protocol version 11 two pools may share a VRF key hash") {
    val w = World(10)
    val a = key()
    val params = w.poolParams(a).copy(vrfKeyHash = w.poolParams(w.pools(0)).vrfKeyHash)
    val s = ok(
      submit(
        w,
        w.initial,
        Vector(a, w.poolOwner),
        certs = Vector(TestLedger.Cert.RegisterPool(params)),
        deposits = w.params.poolDeposit
      )
    )
    assertEquals(s.pState.stakePools.size, 3)
  }
