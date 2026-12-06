// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import cats.{Functor, Id, Monad}
import cats.data.{Chain, NonEmptyChain}
import cats.mtl.{Raise, Stateful, Tell}
import cats.syntax.all.*
import monocle.Lens
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Value as CborValue}
import xyz.kd5ujc.scarab.ledger.{
  Horizon,
  LedgerDefect,
  LedgerFailure,
  PlutusStats,
  PredicateFailure,
  TestLedger,
  TxEnv,
  TxOut as FlatTxOut,
  Utxo,
  UtxoFailure
}
import xyz.kd5ujc.scarab.ledger.era.rules.{
  AllegraUtxoPredFailure,
  AlonzoUtxoEvent,
  AlonzoUtxoPredFailure,
  AlonzoUtxosEvent,
  AlonzoUtxosPredFailure,
  BabbageUtxo,
  BabbageUtxoPredFailure,
  EmbedPpupInUtxos,
  EmbedUtxosInUtxo,
  InjectUtxoFailure,
  InjectUtxosFailure,
  ShelleyPpupPredFailure,
  ShelleyUtxoPredFailure,
  UtxoContext,
  UtxoEnv,
  UtxoPredFailure,
  UtxoStateDefect
}
import xyz.kd5ujc.scarab.ledger.rules.{
  Counted,
  Judge,
  Judgment,
  RuleT,
  ShelleyUtxo as FlatUtxo,
  StAnnTx as FlatStAnnTx,
  UtxoEnv as FlatUtxoEnv,
  contramap,
  focus
}
import xyz.kd5ujc.scarab.ledger.state.{Babbage, UTxOState, UtxoTables}
import xyz.kd5ujc.scarab.node.mempool.{LocalSubmission, Rejection}
import xyz.kd5ujc.scarab.node.ntc.PreConwayFailureCbor
import xyz.kd5ujc.scarab.node.ntc.ReferenceRefusalSuite.Family
import xyz.kd5ujc.scarab.plutus.ScriptEvaluator
import xyz.kd5ujc.scarab.protocol.{Era as ProtocolEra, ReferenceBuild}

/** Babbage's UTXO on the era types whole (`BabbageUtxo.utxoTransition`, cardano-ledger f649f975
  * `Babbage/Rules/Utxo.hs:415-447`): Babbage's predicates (`babbageUtxoValidation`), Babbage's
  * UTXOS as its sub-rule and the change of the UTxO state, with Babbage's failure family and its
  * injections, held to the flat UTXO (`ShelleyUtxo.sts` at Babbage, with UTXOS and PPUP under it)
  * and to the reference's recorded verdicts. Both rules run two levels below the root, where a
  * submitted transaction's UTXO runs (LEDGER, UTXOW, UTXO), so the failures are in the order the
  * reference reports them ([[underLedger]]):
  *
  *   - the 22 Babbage V1-context submissions, the 32 Babbage cases of the refusal corpora with
  *     their states, under each reference build: the same verdict, the same failures whole and in
  *     order, the same state after (the UTxO set and its totals, deposits, fees, instant stake,
  *     governance state, donation) and the same scripts' counters; the reference's verdict where
  *     UTXO decides it, and its refusal byte for byte where UTXO alone refused;
  *   - the three Babbage cases of the forecast-horizon corpora with the era history of their
  *     cluster at the recorded tip, both for the forecast and the scripts' clock: the same, and the
  *     reference's refusal byte for byte;
  *   - the 17 Babbage bodies of `fixtures/reference/pre-conway-utxo` under each build: the same,
  *     and the reference's recorded verdict of each predicate it measured;
  *   - crafted cases for each predicate the corpora do not reach, every predicate of the parameters
  *     at once, and a phase-1 failure beside a script that contradicts its flag.
  *
  * The flat UTXO has no `validateOutsideForecast` (`Alonzo/Rules/Utxo.hs:362-385`): the V1-context
  * and refusal cases are judged with one era that never ends ([[BabbageRecorded.covering]]), the
  * forecast-horizon cases with their cluster's, and the predicate is held to the reference's
  * semantics on a crafted era history that ends before the slot.
  */
class BabbageUtxoSuite extends FunSuite with xyz.kd5ujc.scarab.ledger.FlatRulesRecorded:
  protected def recordingName: String = "babbage-utxo.jsonl"
  import BabbageRecorded.*

  private val t = EraTx.babbage
  private val builds = ReferenceBuild.values.toVector

  // the counts the corpora give, asserted so that a loader that loses a case fails
  private val AloneCases = 15
  private val MeasuredCases = 17

  // ---- the era rule, one level down, in one judgment

  private type Rec = UtxoPredFailure[Babbage]
  private type Events = Chain[AlonzoUtxoEvent[Babbage]]
  private type Defect = Either[Either[ScriptVerdictUnavailable, UtxoStateDefect], LedgerDefect]
  private type S = (UTxOState[Babbage], ShelleyGovState[Babbage], Events)
  private type F[A] = RuleT[Rec, Defect, S, A]

  private object EraRun:
    import RuleT.given
    given Stateful[F, UTxOState[Babbage]] =
      summon[Stateful[F, S]].focus(Lens[S, UTxOState[Babbage]](_._1)(u => s => (u, s._2, s._3)))
    given Stateful[F, ShelleyGovState[Babbage]] =
      summon[Stateful[F, S]]
        .focus(Lens[S, ShelleyGovState[Babbage]](_._2)(g => s => (s._1, g, s._3)))
    given Tell[F, Events] = new Tell[F, Events]:
      val functor: Functor[F] = summon[Monad[F]]
      def tell(l: Events): F[Unit] = summon[Stateful[F, S]].modify((u, g, e) => (u, g, e ++ l))
    given Raise[F, ScriptVerdictUnavailable] =
      summon[Raise[F, Defect]].contramap(e => Left(Left(e)))
    given Raise[F, UtxoStateDefect] = summon[Raise[F, Defect]].contramap(e => Left(Right(e)))
    given Raise[F, LedgerDefect] = summon[Raise[F, Defect]].contramap(Right(_))

    def run(
        j: Judged,
        context: UtxoContext[Babbage],
        evaluator: ScriptEvaluator[Id],
        policy: RuleT.Policy = RuleT.Policy.Accumulate
    ): Either[Defect, Either[NonEmptyChain[Rec], S]] =
      judged(j, context, evaluator, policy)

    /** UTXO judged with `ValidateNone` (`Judge.validateNone`): no predicate checked and no labelled
      * clause run.
      */
    def runUnchecked(
        j: Judged,
        context: UtxoContext[Babbage],
        evaluator: ScriptEvaluator[Id]
    ): Either[Defect, Either[NonEmptyChain[Rec], S]] =
      judged(j, context, evaluator, RuleT.Policy.Accumulate)(using Judge.validateNone[F, Rec])

    private def judged(
        j: Judged,
        context: UtxoContext[Babbage],
        evaluator: ScriptEvaluator[Id],
        policy: RuleT.Policy
    )(using Judge[F, Rec]): Either[Defect, Either[NonEmptyChain[Rec], S]] =
      given ScriptEvaluator[F] = request => Monad[F].unit.map(_ => evaluator.evaluate(request))
      given Phase2Deferral[F, Babbage] = Phase2Deferral.now
      val pp = paramsOf(j)
      val stAnnTx =
        AlonzoStAnnTx.mkAlonzoStAnnTx[Babbage](j.clock.posix, pp, eraUtxo(j), Map.empty, j.typed)
      val gov = right(s"${j.name} governance state")(
        ShelleyGovStateRecord.fromStored[Babbage](j.state.gov)
      )
      Judgment
        .judge(
          underLedger[F, Rec](
            BabbageUtxo.utxoTransition[F, Babbage](UtxoEnv(j.slot, pp, j.cert), stAnnTx, context)
          ),
          policy
        )(j.globals, (j.state, gov, Chain.empty))
        .map(_.map(_._1))

  /** `fa` two levels below the root, where a submitted transaction's UTXO runs: Babbage's mempool
    * applies LEDGER (`defaultApplyTxWithValidation @"LEDGER"`, `eras/babbage/impl/src/Cardano/
    * Ledger/Babbage.hs:67`, which runs `ruleApplyTxValidation`, `Shelley/API/Mempool.hs:283-293`,
    * cardano-ledger f649f975), whose UTXOW runs UTXO. At that even depth the reference reports
    * UTXO's failures in the reverse of their order and UTXOS's in theirs (`Judgment.flatten`).
    */
  private def underLedger[M[_], R](fa: M[Unit])(using judge: Judge[M, R]): M[Unit] =
    judge.nest(judge.nest(fa))

  // ---- the flat rule, one level down

  private type G = RuleT.Judged[PredicateFailure, LedgerFailure, Counted[UTxOState[Babbage]]]

  private def flatRun(
      j: Judged,
      validation: TxEnv.Validation,
      build: ReferenceBuild,
      evaluator: ScriptEvaluator[Id]
  ): RuleT.Outcome[PredicateFailure, LedgerFailure, Counted[UTxOState[Babbage]], Unit] =
    import RuleT.given
    val ctx = j.ctx.copy(validation = validation, referenceBuild = build, evaluator = evaluator)
    underLedger[G, PredicateFailure](
      FlatUtxo
        .sts[Babbage]
        .transition[G](FlatUtxoEnv(ctx, j.pp, j.cert), FlatStAnnTx(j.flat, Utxo(j.known)))
    )
      .judge(RuleT.Policy.Accumulate, j.globals, Counted(j.state, PlutusStats.zero))

  // ---- one judgment of UTXO both ways

  /** What a judgment came to: its failures in order, or the state after with the scripts' counters.
    */
  private enum Outcome:
    case Refused(failures: List[Seen])
    case Accepted(state: UTxOState[Babbage], counters: (Long, Long, Long))

  private def flatOutcome(
      j: Judged,
      validation: TxEnv.Validation,
      build: ReferenceBuild,
      evaluator: ScriptEvaluator[Id]
  ): Outcome =
    flatRun(j, validation, build, evaluator) match
      case RuleT.Outcome.Refused(failures) => Outcome.Refused(failures.toList.map(flatSeenOf))
      case RuleT.Outcome.Passed(after, _) =>
        Outcome.Accepted(
          after.state,
          (after.plutus.succeeded, after.plutus.failed, after.plutus.scripts)
        )
      case other => fail(s"${j.name}: flat defect $other")

  /** The counters the flat UTXOS keeps (`PlutusStats`), as UTXOS's events, in UTXO's, give them. */
  private def counters(valid: Boolean, events: Events): (Long, Long, Long) =
    val utxos = events.toList.collect { case AlonzoUtxoEvent.UtxosEvent(e) => e }
    val passed = utxos.collect { case AlonzoUtxosEvent.SuccessfulPlutusScriptsEvent(ps) => ps.size }
    val failed = utxos.collect { case AlonzoUtxosEvent.FailedPlutusScriptsEvent(fs) => fs.size }
    assert(passed.size <= 1 && failed.size <= 1, s"events $events")
    (
      if valid && passed.nonEmpty then 1L else 0L,
      if failed.nonEmpty then 1L else 0L,
      (passed ++ failed).sum.toLong
    )

  private def eraJudgment(
      j: Judged,
      validation: TxEnv.Validation,
      build: ReferenceBuild,
      evaluator: ScriptEvaluator[Id]
  ): Either[NonEmptyChain[Rec], S] =
    EraRun.run(j, contextOf(j, validation, build), evaluator) match
      case Left(defect)  => fail(s"${j.name}: era defect $defect")
      case Right(judged) => judged

  private def eraOutcome(
      j: Judged,
      validation: TxEnv.Validation,
      build: ReferenceBuild,
      evaluator: ScriptEvaluator[Id]
  ): Outcome =
    eraJudgment(j, validation, build, evaluator) match
      case Left(failures) =>
        Outcome.Refused(failures.toList.map(seenOf(needed(j, eraUtxo(j)))))
      case Right((after, gov, events)) =>
        // UTXO leaves the stored governance state as it was; UTXOS's record is written back over it
        assertEquals(after.gov, j.state.gov, s"${j.name}: the stored governance state")
        Outcome.Accepted(
          after.copy[Babbage](gov =
            ShelleyGovStateRecord.toStored[Babbage](
              gov,
              j.state.gov,
              xyz.kd5ujc.scarab.ledger.state.Word64.fromUnsigned(5L)
            )
          ),
          counters(t.isValid(j.typed) == IsPhase2Valid.Phase2Valid, events)
        )

  /** The two outcomes, compared whole: the state field by field, so that a difference names its
    * field.
    */
  private def same(
      j: Judged,
      validation: TxEnv.Validation = TxEnv.Validation.All,
      build: ReferenceBuild = ReferenceBuild.Release11_1,
      evaluator: Option[ScriptEvaluator[Id]] = None
  ): Outcome =
    val ev = evaluator.getOrElse(j.ctx.evaluator)
    val flat = flatOutcome(j, validation, build, ev)
    val era = eraOutcome(j, validation, build, ev)
    (flat, era) match
      case (Outcome.Accepted(f, fc), Outcome.Accepted(e, ec)) =>
        val (eu, fu) = (e.utxo.utxo, f.utxo.utxo)
        assertEquals(eu.toMap, fu.toMap, s"${j.name}: UTxO")
        assertEquals(
          (eu.coin, eu.count, eu.stake, eu.ptrStake),
          (fu.coin, fu.count, fu.stake, fu.ptrStake),
          s"${j.name}: UTxO totals"
        )
        assertEquals(eu, fu, s"${j.name}: UTxO record")
        assertEquals(e.deposited, f.deposited, s"${j.name}: deposits")
        assertEquals(e.fees, f.fees, s"${j.name}: fees")
        assertEquals(e.instantStake, f.instantStake, s"${j.name}: instant stake")
        assertEquals(e.gov, f.gov, s"${j.name}: governance state")
        assertEquals(e.donation, f.donation, s"${j.name}: donation")
        assertEquals(ec, fc, s"${j.name}: counters")
      case _ => assertEquals(era, flat, s"${j.name} ($validation, $build)")
    recordedAs(
      s"${j.name} ${build.name} $validation",
      Vector(eraJudgment(j, validation, build, ev) match
        case Left(failures) => FlatRuleCells.refused(failures.toList)
        case Right((_, _, events)) =>
          era match
            case Outcome.Accepted(state, counted) =>
              FlatRuleCells.admittedValue(state, events.toList, counted)
            case refused => fail(s"${j.name}: $refused"))
    )
    era

  /** [[same]] under every build and both policies; the outcome under 11.1 and `All`. */
  private def everyWay(j: Judged, evaluator: Option[ScriptEvaluator[Id]] = None): Outcome =
    val all = for
      build <- builds
      validation <- Vector(TxEnv.Validation.All, TxEnv.Validation.NonStatic)
    yield same(j, validation, build, evaluator)
    all.head

  /** The era rule's failures on `j`, refused under 11.1 and `All`, as it records them. */
  private def eraFailures(j: Judged): NonEmptyChain[Rec] =
    eraJudgment(j, TxEnv.Validation.All, ReferenceBuild.Release11_1, j.ctx.evaluator) match
      case Left(failures) => failures
      case Right(_)       => fail(s"${j.name}: not refused")

  private def refusalItem(j: Judged): Either[LocalSubmission.NoReply, Bytes] =
    xyz.kd5ujc.scarab.node.ntc.FlatRefusal.reasonItem(
      Rejection.Ledger(LedgerFailure.Rejected(j.flat.body.id, eraFailures(j).map(flatOf))),
      Some(ProtocolEra.Babbage)
    )

  // ---- the recorded V1-context submissions

  recordedTest(
    "v1-context-submissions",
    "the V1-context submissions: the flat UTXO's judgment and state, and the reference's verdict"
  ) {
    val outcomes = v1.map((c, v) => (c, v, everyWay(v1Judged(c))))
    assertEquals(outcomes.size, 22)
    // UTXO refuses what the reference refused for the scripts or their context alone, and accepts
    // the other four: two flagged valid, two flagged invalid, whose collateral is taken
    outcomes.foreach { (c, v, o) =>
      o match
        case Outcome.Accepted(_, _) =>
          assert(v.accepted, s"${c.name}: accepted what the reference refused")
        case Outcome.Refused(fs) =>
          assert(!v.accepted, s"${c.name}: refused what the reference accepted")
          fs.foreach {
            case Seen.Utxo(f) => fail(s"${c.name}: a predicate of UTXO refused it: $f")
            case _            => ()
          }
    }
    assertEquals(
      outcomes
        .collect { case (c, _, Outcome.Accepted(_, _)) => c.tx.isValid }
        .groupMapReduce(identity)(_ => 1)(_ + _),
      Map(true -> 2, false -> 2)
    )
  }

  // ---- the refusal corpora's Babbage cases, with their recorded states

  recordedTest(
    "refusal-corpora-babbage",
    "the refusal corpora's Babbage cases: the flat UTXO's judgment and state, and the reference's bytes"
  ) {
    val outcomes = refusals.map(r => r -> everyWay(r.judged))
    assertEquals(outcomes.size, 32)
    // UTXO refuses 17, each as the flat UTXO does, and accepts the others, three of them paying or
    // refunding deposits as it does
    val refused = outcomes.collect { case (r, Outcome.Refused(_)) => r.judged.name.split('/').last }
    assertEquals(
      refused,
      Vector(
        "utxo-bootstrap-attributes-too-big",
        "utxo-collateral-script-locked",
        "utxo-collateral-non-ada",
        "utxo-body-network-id-wrong",
        "fee-too-small",
        "value-not-conserved",
        "expired",
        "output-too-small",
        "utxo-fee-interval-balance",
        "utxo-small-and-wrong-network-outputs",
        "utxo-bad-input-missing-witness",
        "utxos-script-fails-flag-true",
        "utxos-script-passes-flag-false",
        "utxo-mint-no-collateral",
        "utxo-total-collateral-wrong",
        "utxow-spend-without-datum-or-redeemer",
        "ppup-non-genesis-proposer"
      )
    )
    // those refused by UTXO, UTXOS or PPUP alone: the era rule's failures are the reference's,
    // byte for byte
    val alone = refusals.filter(r =>
      r.families.forall(f => f == Family.UTXO || f == Family.UTXOS || f == Family.PPUP)
    )
    assert(alone.map(_.judged.name.split('/').last).toSet.subsetOf(refused.toSet))
    alone.foreach(r => assertEquals(refusalItem(r.judged), Right(r.reason), r.judged.name))
    assertEquals(alone.size, AloneCases)
  }

  // ---- the forecast-horizon corpora's Babbage cases

  recordedTest(
    "forecast-horizon-corpora",
    "the forecast-horizon corpora's Babbage cases: the flat UTXO's judgment, and the reference's bytes"
  ) {
    val outcomes = horizon.map((j, reason) => (j, reason, everyWay(j)))
    assertEquals(
      outcomes.map((j, reason, o) => (j.name, reason.isDefined, o.isInstanceOf[Outcome.Refused])),
      Vector(
        ("babbage-horizon/plutus-upper-bound-inside-horizon-babbage", false, false),
        ("babbage-horizon/plutus-upper-bound-past-horizon-babbage", true, true),
        ("babbage-known-horizon/plutus-upper-bound-past-horizon-babbage", true, true)
      )
    )
    outcomes.foreach { (j, reason, _) =>
      reason.foreach { bytes =>
        // the end past the horizon is the scripts' context's refusal, never OutsideForecast: the slot
        // judged at is inside the history the end is extended from
        assertEquals(
          PreConwayFailureCbor
            .applyTxError(ProtocolEra.Babbage, eraFailures(j).toList.toVector.map(flatOf)),
          Right(Some(bytes)),
          j.name
        )
        assert(j.epochInfo.timePs(j.slot).isDefined, s"${j.name}: the slot is in the history")
      }
    }
  }

  // ---- the pre-Conway UTXO predicate corpus's Babbage bodies

  recordedTest(
    "pre-conway-utxo",
    "the pre-Conway UTXO corpus's Babbage bodies: the flat UTXO's failures, and the reference's verdicts"
  ) {
    assertEquals(measured.size, MeasuredCases)
    val refused = for
      m <- measured
      build <- builds
      validation <- Vector(TxEnv.Validation.All, TxEnv.Validation.NonStatic)
    yield
      val j = measuredJudged(m)
      val failures = same(j, validation, build) match
        case Outcome.Refused(fs)    => fs.collect { case Seen.Utxo(f) => f }
        case Outcome.Accepted(_, _) => Nil
      // each predicate the reference measured, as the era's UTXO reports it under the build
      val attributes = failures.exists {
        case UtxoFailure.OutputTooBig(outs) =>
          build == ReferenceBuild.Release11_1 && outs.forall((a, b, _) => a == 0 && b == 0)
        case UtxoFailure.OutputBootAddrAttrsTooBig(_) => build != ReferenceBuild.Release11_1
        case _                                        => false
      }
      val addresses = failures.exists {
        case UtxoFailure.WrongNetwork(_, _) => true; case _ => false
      }
      val collateral = failures.exists {
        case UtxoFailure.TooManyCollateralInputs(_) => true; case _ => false
      }
      // the bootstrap attributes and the networks are checked on the signal alone
      // (`runTestOnSignal`, `Babbage/Rules/Utxo.hs:392, 397`, cardano-ledger f649f975), the number of
      // collateral inputs always (`runTest`, `:412`)
      val static = validation == TxEnv.Validation.All
      assertEquals(
        (attributes, addresses, collateral),
        (static && !m.attributes, static && !m.addresses, !m.collateral),
        s"${m.name} $build $validation"
      )
      (validation, (attributes, addresses, collateral))
    // the corpus refuses each predicate at least once, and the collateral count applied again
    val all = refused.collect { case (TxEnv.Validation.All, r) => r }
    assert(all.exists(_._1) && all.exists(_._2) && all.exists(_._3))
    assert(refused.exists { case (TxEnv.Validation.NonStatic, (_, _, c)) => c; case _ => false })
    // `7-attributes-before-networks-before-collateral` refuses all three, and applied again only the
    // collateral count
    val every = measured.indexWhere(_.name == "7-attributes-before-networks-before-collateral")
    assert(every >= 0)
    assertEquals(
      refused.slice(every * builds.size * 2, every * builds.size * 2 + 2).map(_._2),
      Vector((true, true, true), (false, false, true))
    )
  }

  // ---- crafted cases

  private val plain = "babbage-pv8-v1-plain"

  /** What an evaluator that must not be asked raises when it is. */
  private final class Asked extends RuntimeException("a script was evaluated")

  /** The names of the failures, in their order. */
  private def names(o: Outcome): List[String] = o match
    case Outcome.Refused(fs) =>
      fs.map {
        case Seen.Utxo(f)                  => f.productPrefix
        case Seen.Collected(_)             => "CollectErrors"
        case Seen.PassedUnexpectedly(_)    => "PassedUnexpectedly"
        case Seen.FailedUnexpectedly(_, _) => "FailedUnexpectedly"
      }
    case Outcome.Accepted(_, _) => Nil

  recordedTest(
    "predicate-parameters-utxo",
    "every predicate of the parameters and the UTxO set at once, in the reference's order"
  ) {
    val base = v1Judged(caseNamed(plain))
    val spent = base.flat.body.inputs.head
    val j = withParams(withKnown(base, base.known - spent))(
      _.copy(
        minFeeA = BigInt(10).pow(9),
        collateralPercentage = 10000,
        coinsPerUTxOByte = BigInt(10).pow(9),
        maxValueSize = 1,
        maxTxSize = 1,
        maxTxExUnits = xyz.kd5ujc.scarab.plutus.ExUnits.zero,
        maxCollateralInputs = 0
      )
    )
    val o = everyWay(j)
    // `babbageUtxoValidation`'s order (`Babbage/Rules/Utxo.hs:325-412`, cardano-ledger f649f975):
    // the fee and the collateral (`feesOK`), the inputs the set does not hold, the value, the
    // outputs too small and too big, the size, the units and the number of collateral inputs; then
    // UTXOS, which still collects the scripts (the spent input is gone) and evaluates none
    // (`whenFailureFree`). At LEDGER's depth the reference reports UTXOS's failure first and
    // UTXO's own last first ([[underLedger]])
    assertEquals(
      names(o),
      List(
        "FeeTooSmall",
        "InsufficientCollateral",
        "BadInputs",
        "ValueNotConserved",
        "BabbageOutputTooSmall",
        "OutputTooBig",
        "MaxTxSize",
        "ExUnitsTooBig",
        "TooManyCollateralInputs"
      ).reverse.prepended("CollectErrors")
    )
  }

  recordedTest(
    "phase-1-failure",
    "a phase-1 failure beside a script that contradicts its flag: UTXOS evaluates no script"
  ) {
    val never: ScriptEvaluator[Id] = _ => throw new Asked
    Vector("babbage-pv8-v1-plain-fail-valid-tag", "babbage-pv8-v1-plain-pass-invalid-tag").foreach {
      name =>
        // under every build and both policies: the fee's failure alone, no script asked for
        val j = withParams(v1Judged(caseNamed(name)))(_.copy(minFeeA = BigInt(10).pow(9)))
        assertEquals(names(everyWay(j, Some(never))), List("FeeTooSmall"), name)
        // without it, UTXOS's tag mismatch alone, as the flag says the scripts went: flagged valid,
        // they failed; flagged invalid, they passed
        val c = caseNamed(name)
        same(v1Judged(c)) match
          case Outcome.Refused(List(Seen.FailedUnexpectedly(true, failures))) if c.tx.isValid =>
            assert(failures.nonEmpty, name)
          case Outcome.Refused(List(Seen.PassedUnexpectedly(false))) if !c.tx.isValid => ()
          case other => fail(s"$name: not the tag mismatch its flag gives: $other")
    }
  }

  recordedTest(
    "collateral-locked-script",
    "the collateral: locked by a script, holding an asset, a declared total that differs, none"
  ) {
    val base = v1Judged(caseNamed(plain))
    val collateral = base.flat.body.collateral.distinct
    assert(collateral.nonEmpty)
    val in = collateral.head
    val coin = base.known(in).value.coin
    def withCollateral(out: FlatTxOut) = withKnown(base, base.known.updated(in, out))
    assertEquals(
      names(everyWay(withCollateral(output(scriptAddress(9), coin)))),
      List("ScriptsNotPaid")
    )
    assertEquals(
      names(everyWay(withCollateral(output(keyAddress(1), coin, asset = true)))),
      List("CollateralContainsNonAda")
    )
    val declared = withBody(plain)(put(17, uint(coin + 1)))
    assertEquals(names(everyWay(declared)), List("IncorrectTotalCollateralField"))
    val none = withBody(plain)(_.filterNot(f => isKey(13)(f._1)))
    assertEquals(
      names(everyWay(none)),
      List("InsufficientCollateral", "NoCollateralInputs").reverse
    )
  }

  recordedTest(
    "validity-interval-empty",
    "the validity interval, an empty input set and the reference inputs that are inputs too"
  ) {
    val slot = TestLedger.env.slot
    assertEquals(
      names(everyWay(withBody(plain)(put(8, uint(slot + 1))))),
      List("OutsideValidityInterval")
    )
    assertEquals(
      names(everyWay(withBody(plain)(put(3, uint(slot))))),
      List("OutsideValidityInterval")
    )
    assert(
      names(everyWay(withBody(plain)(put(0, leaf(CborValue.Arr(Vector.empty))))))
        .contains("InputSetEmpty")
    )
    // an input also a reference input: refused at protocol 9 and 10 only (`disjointRefInputs`,
    // `Babbage/Rules/Utxo.hs:200-214`, cardano-ledger f649f975)
    val shared =
      withBody("babbage-pv8-v1-refinput-plain")(fields => put(18, field(fields, 0))(fields))
    Vector(BigInt(8) -> false, BigInt(9) -> true, BigInt(10) -> true).foreach { (major, refused) =>
      val o = everyWay(withParams(shared)(_.copy(protocolMajor = major)))
      assertEquals(names(o).contains("BabbageNonDisjointRefInputs"), refused, s"$major")
    }
  }

  recordedTest(
    "network-outputs-body",
    "the network of the outputs, the body and the withdrawals, each predicate on its own"
  ) {
    val base = withBody(plain)(put(15, uint(0)))
    val mainnet = base.copy(globals =
      base.globals.copy(ledger =
        base.globals.ledger.copy(network = xyz.kd5ujc.scarab.ledger.state.Network.Mainnet)
      )
    )
    // UTXO's own failures, last first at LEDGER's depth
    assertEquals(names(everyWay(mainnet)), List("WrongNetwork", "WrongNetworkInTxBody").reverse)
    // a withdrawal of nothing from a testnet account, judged on mainnet
    val account = leaf(CborValue.ByteString(Bytes((0xe0.toByte) +: Vector.fill(28)(4.toByte))))
    val withdrawn = withBody(plain)(put(5, leaf(CborValue.Map(Vector(account -> uint(0))))))
    val onMainnet = withdrawn.copy(globals = mainnet.globals)
    assertEquals(names(everyWay(onMainnet)), List("WrongNetwork", "WrongNetworkWithdrawal").reverse)
  }

  /** `validateOutsideForecast` (`Alonzo/Rules/Utxo.hs:362-385`, cardano-ledger f649f975): a
    * transaction with redeemers and an end, judged at a slot past the era history, is refused with
    * its end, as the reference's linear extension from the slot fails there. The flat UTXO has no
    * such predicate (its scripts' context refuses the end instead), so the era rule alone is held
    * to it here.
    */
  test("the forecast: an end judged from a slot past the era history is OutsideForecast") {
    val slot = TestLedger.env.slot
    val end = slot + 10
    val j = withBody(plain)(put(3, uint(end)))
    val g = j.globals.geometry
    val window = g.stabilityWindow.toBigInt
    val params = Horizon.Params(g.epochSize, g.slotLengthMillis, window, window)
    def bounded(last: BigInt) =
      Horizon(
        cats.data.NonEmptyVector.one(
          Horizon.Era(Horizon.Edge(0, 0, 0), Some(Horizon.Edge(0, last, 0)), params)
        )
      )
    val failures =
      eraJudgment(
        j.copy(epochInfo = bounded(slot)),
        TxEnv.Validation.All,
        ReferenceBuild.Release11_1,
        j.ctx.evaluator
      )
    failures match
      case Left(fs) =>
        assertEquals(
          fs.toList.map(flatUtxoOf).collect { case Right(UtxoFailure.OutsideForecast(s)) => s },
          List(end)
        )
      case Right(_) => fail("not refused")
    // with the slot inside the history, the end past it alone passes
    assertEquals(
      eraJudgment(
        j.copy(epochInfo = bounded(slot + 1)),
        TxEnv.Validation.All,
        ReferenceBuild.Release11_1,
        j.ctx.evaluator
      ).isRight,
      true
    )
  }

  /** UTXOS's environment holds the slot as a `SlotNo` (`Alonzo/Rules/Utxos.hs:118-122`,
    * cardano-ledger f649f975); a slot outside one is the state's defect, raised before any
    * predicate, so under either way of recording failures, and not a refusal.
    */
  test("a slot outside a SlotNo is raised before any predicate, under each policy of failures") {
    val beyond = BigInt(1) << 64
    val j = withBody(plain)(put(3, uint(100))).copy(slot = beyond)
    Vector(RuleT.Policy.Accumulate, RuleT.Policy.FirstFailure).foreach { policy =>
      EraRun.run(
        j,
        contextOf(j, TxEnv.Validation.All, ReferenceBuild.Release11_1),
        j.ctx.evaluator,
        policy
      ) match
        case Left(Left(Right(UtxoStateDefect.Vocab(_)))) => ()
        case other => fail(s"$policy: not the slot's defect: $other")
    }
  }

  /** Under `ValidateNone` the outputs of the body's inputs are read only for the predicates, which
    * do not run (Dijkstra's UTXO reads its as well): a reference input's stored output the era
    * cannot read is not reached, and the transaction's outputs are spent and created; with its
    * predicates checked, the same output is the state's defect.
    */
  test(
    "ValidateNone reads no output for the predicates: an unreadable reference input is not reached"
  ) {
    val base = v1Judged(caseNamed("babbage-pv8-v1-refinput-plain"))
    val ref = base.flat.body.referenceInputs.headOption.getOrElse(fail("no reference input"))
    assert(!base.flat.body.inputs.contains(ref) && !base.flat.body.collateral.contains(ref))
    // the stored form with a reference script its bytes do not hold, which the era reads from them
    val script = v1.iterator
      .flatMap((c, _) => (c.spent ++ c.references ++ c.collateral).valuesIterator)
      .flatMap(_.scriptRef)
      .nextOption()
      .getOrElse(fail("no recorded output with a reference script"))
    val bad = base.known(ref).copy(scriptRef = Some(script))
    assert(StoredTxOut.babbage.fromStored(bad).isLeft)
    val j = base.copy(state =
      base.state.copy[Babbage](utxo = UtxoTables(Utxo.fromMap(base.known.updated(ref, bad))))
    )
    val context = contextOf(j, TxEnv.Validation.All, ReferenceBuild.Release11_1)
    EraRun.runUnchecked(j, context, _ => throw new Asked) match
      case Right(Right((after, _, _))) =>
        assert(after.utxo.utxo.get(ref).contains(bad), "the reference input is left as it was")
        assert(base.flat.body.inputs.forall(in => after.utxo.utxo.get(in).isEmpty))
      case other => fail(s"not applied: $other")
    EraRun.run(j, context, j.ctx.evaluator) match
      case Left(Left(Right(UtxoStateDefect.StoredOutput(in, _)))) => assertEquals(in, ref)
      case other => fail(s"not the stored output's defect: $other")
  }

  /** Babbage's injections into its UTXO failure, each on its own (`Babbage/Rules/Utxo.hs:102-120`,
    * cardano-ledger f649f975), on failures the refusal corpora's cases give and on crafted ones:
    * the constructor each wraps with, and the same failure the transition records through its
    * embeddings (PPUP's into UTXOS's, `Babbage/Rules/Utxos.hs:54-55, 93-102`, and UTXOS's into
    * UTXO's, `Babbage/Rules/Utxo.hs:528-537`).
    */
  test("each injection into Babbage's UTXO failure, against the transition's embeddings") {
    def recorded(name: String): List[Rec] =
      eraFailures(
        refusals.find(_.judged.name.endsWith(s"/$name")).getOrElse(fail(s"no case $name")).judged
      ).toList
    // PPUP's failure, as UTXOS's `UpdateFailure` in UTXO's `UtxosFailure`
    def utxosOf(f: AlonzoUtxoPredFailure[Babbage]): Option[AlonzoUtxosPredFailure[Babbage]] =
      f match
        case AlonzoUtxoPredFailure.UtxosFailure(u) => Some(u)
        case _                                     => None
    def ppupOf(u: AlonzoUtxosPredFailure[Babbage]): Option[ShelleyPpupPredFailure[Babbage]] =
      u match
        case AlonzoUtxosPredFailure.UpdateFailure(p) => Some(p)
        case _                                       => None
    val (fromPpup, ppup) = recorded("ppup-non-genesis-proposer")
      .collectFirst { case f @ BabbageUtxoPredFailure.AlonzoInBabbageUtxoPredFailure(a) =>
        utxosOf(a).flatMap(ppupOf).map((f, _))
      }
      .flatten
      .getOrElse(fail("no failure of PPUP"))
    assertEquals(InjectUtxoFailure.babbagePpup.injectFailure(ppup), fromPpup)
    assertEquals(
      InjectUtxosFailure.babbagePpup.injectFailure(ppup),
      AlonzoUtxosPredFailure.UpdateFailure[Babbage](ppup)
    )
    assertEquals(
      EmbedPpupInUtxos.babbage.wrapFailed(ppup),
      InjectUtxosFailure.babbagePpup.injectFailure(ppup)
    )
    // UTXOS's own failure, as UTXO's `UtxosFailure`
    val (fromUtxos, utxos) = recorded("utxos-script-fails-flag-true")
      .collectFirst {
        case f @ BabbageUtxoPredFailure.AlonzoInBabbageUtxoPredFailure(
              AlonzoUtxoPredFailure.UtxosFailure(
                u @ AlonzoUtxosPredFailure.ValidationTagMismatch(_, _)
              )
            ) =>
          (f, u)
      }
      .getOrElse(fail("no tag mismatch"))
    assertEquals(InjectUtxoFailure.babbageAlonzoUtxos.injectFailure(utxos), fromUtxos)
    assertEquals(EmbedUtxosInUtxo.babbage.wrapFailed(utxos), fromUtxos)
    // Alonzo's and Allegra's, PPUP's by Allegra's `UpdateFailure` too, and Shelley's by build
    val out = eraUtxo(v1Judged(caseNamed(plain))).unUTxO.values.head
    val outs = cats.data.NonEmptyList.one(out)
    def babbage(f: AlonzoUtxoPredFailure[Babbage]): Rec =
      BabbageUtxoPredFailure.AlonzoInBabbageUtxoPredFailure(f)
    assertEquals(
      InjectUtxoFailure.babbageAlonzo.injectFailure(AlonzoUtxoPredFailure.NoCollateralInputs()),
      babbage(AlonzoUtxoPredFailure.NoCollateralInputs())
    )
    assertEquals(
      InjectUtxoFailure.babbageAllegra.injectFailure(AllegraUtxoPredFailure.UpdateFailure(ppup)),
      fromPpup
    )
    assertEquals(
      InjectUtxoFailure.babbageAllegra.injectFailure(AllegraUtxoPredFailure.OutputTooBigUTxO(outs)),
      babbage(AlonzoUtxoPredFailure.OutputTooBigUTxO(outs.map((0, 0, _))))
    )
    val tooBig = ShelleyUtxoPredFailure.OutputBootAddrAttrsTooBig[Babbage](outs)
    assertEquals(
      builds.map(b => b -> BabbageUtxo.injectShelleyFailure(b).injectFailure(tooBig)),
      builds.map {
        case b @ ReferenceBuild.Release11_1 =>
          b -> babbage(AlonzoUtxoPredFailure.OutputTooBigUTxO(outs.map((0, 0, _))))
        case b @ (ReferenceBuild.Release11_2 | ReferenceBuild.Leios) =>
          b -> babbage(AlonzoUtxoPredFailure.OutputBootAddrAttrsTooBig(outs))
      }
    )
    assertEquals(
      BabbageUtxo.injectShelleyFailure11_1.injectFailure(
        ShelleyUtxoPredFailure.InputSetEmptyUTxO()
      ),
      babbage(AlonzoUtxoPredFailure.InputSetEmptyUTxO())
    )
  }
