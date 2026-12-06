// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import cats.{Functor, Id, Monad}
import cats.data.{Chain, NonEmptyChain}
import cats.mtl.{Raise, Stateful, Tell}
import cats.syntax.all.*
import monocle.Lens
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Value as CborValue}
import xyz.kd5ujc.scarab.ledger.{
  Address,
  Horizon,
  LedgerDefect,
  LedgerDecodeError,
  LedgerFailure,
  PlutusStats,
  PredicateFailure,
  ProtocolParams,
  TestLedger,
  TranslationError,
  Tx as FlatTx,
  TxChecks,
  TxEnv,
  TxOut as FlatTxOut,
  Utxo,
  UtxoFailure
}
import xyz.kd5ujc.scarab.ledger.era.alonzo.AlonzoTx
import xyz.kd5ujc.scarab.ledger.era.rules.{
  AllegraUtxoPredFailure,
  AlonzoUtxo,
  AlonzoUtxoEvent,
  AlonzoUtxoPredFailure,
  AlonzoUtxosEvent,
  AlonzoUtxosPredFailure,
  EmbedPpupInUtxos,
  EmbedUtxosInUtxo,
  InjectUtxoFailure,
  InjectUtxosFailure,
  ShelleyPpupPredFailure,
  ShelleyUtxoPredFailure,
  UtxoContext,
  UtxoEnv,
  UtxoStateDefect
}
import xyz.kd5ujc.scarab.ledger.rules.{
  Counted,
  Judge,
  Judgment,
  RuleT,
  ShelleyUtxo as FlatUtxo,
  StAnnTx as FlatStAnnTx,
  Test,
  UtxoEnv as FlatUtxoEnv,
  contramap,
  focus
}
import xyz.kd5ujc.scarab.ledger.state.{Alonzo, Babbage, ShelleyBasedEra, UTxOState, UtxoTables}
import xyz.kd5ujc.scarab.node.mempool.{LocalSubmission, Rejection}
import xyz.kd5ujc.scarab.node.ntc.ReferenceRefusalSuite.Family
import xyz.kd5ujc.scarab.plutus.ScriptEvaluator
import xyz.kd5ujc.scarab.protocol.{Era as ProtocolEra, ReferenceBuild, StateLayout}

/** Alonzo's UTXO on the era types whole (`AlonzoUtxo.utxoTransition`, cardano-ledger f649f975
  * `Alonzo/Rules/Utxo.hs:486-576`): Alonzo's predicates in the reference's order, Alonzo's UTXOS as
  * its sub-rule and the change of the UTxO state, with Alonzo's failure family and its injections,
  * held to the flat UTXO (`ShelleyUtxo.sts` at Alonzo, with UTXOS and PPUP under it) and to the
  * reference's recorded verdicts. Both rules run two levels below the root, where a submitted
  * transaction's UTXO runs (LEDGER, UTXOW, UTXO), so the failures are in the order the reference
  * reports them ([[underLedger]]):
  *
  *   - the 10 Alonzo V1-context submissions and the 13 Alonzo cases of the refusal corpora with
  *     their states, under each reference build and both validation policies: the same verdict, the
  *     same failures whole and in order, the same state after (the UTxO set and its totals,
  *     deposits, fees, instant stake, governance state, donation) and the same scripts' counters;
  *     the reference's verdict, and, under 11.1 with every check, its refusal byte for byte where
  *     UTXO, UTXOS or PPUP alone refused;
  *   - the two Alonzo cases of the forecast-horizon corpus with the era history of their cluster at
  *     the recorded tip, extended from the slot as Alonzo's ledger extends it: both accepted, as
  *     the reference accepted them, their scripts run;
  *   - the 15 Alonzo bodies of `fixtures/reference/pre-conway-utxo` under each build: the same, the
  *     reference's recorded verdicts of the bootstrap attributes and the networks, and no count of
  *     the collateral inputs, which Alonzo's UTXO does not check although the corpus measured the
  *     predicate refusing;
  *   - crafted cases for each predicate the corpora do not reach, every predicate at once, the
  *     order of the collateral's checks, and the checks Babbage adds that Alonzo must not run.
  *
  * The flat UTXO has no `validateOutsideForecast` (`Alonzo/Rules/Utxo.hs:362-385`); the predicate
  * is held to the reference's semantics on a crafted era history that ends before the slot. The
  * flat UTXOS records a failure to translate a transaction to its scripts' context, which Alonzo's
  * does not ([[AlonzoUtxosSuite]], #85): no case here but the one that shows it misses an input the
  * scripts spend.
  */
class AlonzoUtxoSuite extends FunSuite with xyz.kd5ujc.scarab.ledger.FlatRulesRecorded:
  protected def recordingName: String = "alonzo-utxo.jsonl"
  import AlonzoRecorded.*

  private val t = EraTx.alonzo
  private val builds = ReferenceBuild.values.toVector

  // the counts the corpora give, asserted so that a loader that loses a case fails
  private val V1Cases = 10
  private val RefusalCases = 13
  private val AloneCases = 8
  private val MeasuredCases = 15

  // ---- the era rule, one level down, in one judgment

  private type Rec = AlonzoUtxoPredFailure[Alonzo]
  private type Events = Chain[AlonzoUtxoEvent[Alonzo]]
  private type Defect = Either[Either[ScriptVerdictUnavailable, UtxoStateDefect], LedgerDefect]
  private type S = (UTxOState[Alonzo], ShelleyGovState[Alonzo], Events)
  private type F[A] = RuleT[Rec, Defect, S, A]

  private object EraRun:
    import RuleT.given
    given Stateful[F, UTxOState[Alonzo]] =
      summon[Stateful[F, S]].focus(Lens[S, UTxOState[Alonzo]](_._1)(u => s => (u, s._2, s._3)))
    given Stateful[F, ShelleyGovState[Alonzo]] =
      summon[Stateful[F, S]]
        .focus(Lens[S, ShelleyGovState[Alonzo]](_._2)(g => s => (s._1, g, s._3)))
    given Tell[F, Events] = new Tell[F, Events]:
      val functor: Functor[F] = summon[Monad[F]]
      def tell(l: Events): F[Unit] = summon[Stateful[F, S]].modify((u, g, e) => (u, g, e ++ l))
    given Raise[F, ScriptVerdictUnavailable] =
      summon[Raise[F, Defect]].contramap(e => Left(Left(e)))
    given Raise[F, UtxoStateDefect] = summon[Raise[F, Defect]].contramap(e => Left(Right(e)))
    given Raise[F, LedgerDefect] = summon[Raise[F, Defect]].contramap(Right(_))

    def run(
        j: Judged,
        context: UtxoContext[Alonzo],
        evaluator: ScriptEvaluator[Id],
        policy: RuleT.Policy = RuleT.Policy.Accumulate
    ): Either[Defect, Either[NonEmptyChain[Rec], S]] =
      judged(j, context, evaluator, policy)

    /** UTXO judged with `ValidateNone` (`Judge.validateNone`): no predicate checked and no labelled
      * clause run.
      */
    def runUnchecked(
        j: Judged,
        context: UtxoContext[Alonzo],
        evaluator: ScriptEvaluator[Id]
    ): Either[Defect, Either[NonEmptyChain[Rec], S]] =
      judged(j, context, evaluator, RuleT.Policy.Accumulate)(using Judge.validateNone[F, Rec])

    private def judged(
        j: Judged,
        context: UtxoContext[Alonzo],
        evaluator: ScriptEvaluator[Id],
        policy: RuleT.Policy
    )(using Judge[F, Rec]): Either[Defect, Either[NonEmptyChain[Rec], S]] =
      given ScriptEvaluator[F] = request => Monad[F].unit.map(_ => evaluator.evaluate(request))
      given Phase2Deferral[F, Alonzo] = Phase2Deferral.now
      val pp = paramsOf(j)
      val stAnnTx =
        AlonzoStAnnTx.mkAlonzoStAnnTx[Alonzo](j.clock.posix, pp, eraUtxo(j), Map.empty, j.typed)
      val gov = right(s"${j.name} governance state")(
        ShelleyGovStateRecord.fromStored[Alonzo](j.state.gov)
      )
      Judgment
        .judge(
          underLedger[F, Rec](
            AlonzoUtxo.utxoTransition[F, Alonzo](UtxoEnv(j.slot, pp, j.cert), stAnnTx, context)
          ),
          policy
        )(j.globals, (j.state, gov, Chain.empty))
        .map(_.map(_._1))

  /** `fa` two levels below the root, where a submitted transaction's UTXO runs: Alonzo's mempool
    * applies LEDGER (`ApplyTx AlonzoEra`, `eras/alonzo/impl/src/Cardano/Ledger/Alonzo.hs:77-94`,
    * cardano-ledger f649f975), whose UTXOW runs UTXO. At that even depth the reference reports
    * UTXO's failures in the reverse of their order and UTXOS's in theirs (`Judgment.flatten`).
    */
  private def underLedger[M[_], R](fa: M[Unit])(using judge: Judge[M, R]): M[Unit] =
    judge.nest(judge.nest(fa))

  // ---- the flat rule, one level down

  private type G = RuleT.Judged[PredicateFailure, LedgerFailure, Counted[UTxOState[Alonzo]]]

  private def flatRun(
      j: Judged,
      validation: TxEnv.Validation,
      build: ReferenceBuild,
      evaluator: ScriptEvaluator[Id]
  ): RuleT.Outcome[PredicateFailure, LedgerFailure, Counted[UTxOState[Alonzo]], Unit] =
    import RuleT.given
    val ctx = j.ctx.copy(validation = validation, referenceBuild = build, evaluator = evaluator)
    underLedger[G, PredicateFailure](
      FlatUtxo
        .sts[Alonzo]
        .transition[G](FlatUtxoEnv(ctx, j.pp, j.cert), FlatStAnnTx(j.flat, Utxo(j.known)))
    )
      .judge(RuleT.Policy.Accumulate, j.globals, Counted(j.state, PlutusStats.zero))

  // ---- one judgment of UTXO both ways

  /** What a judgment came to: its failures in order, or the state after with the scripts' counters.
    */
  private enum Outcome:
    case Refused(failures: List[Seen])
    case Accepted(state: UTxOState[Alonzo], counters: (Long, Long, Long))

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
      case Left(failures) => Outcome.Refused(failures.toList.map(seenOf(needed(j, eraUtxo(j)))))
      case Right((after, gov, events)) =>
        // UTXO leaves the stored governance state as it was; UTXOS's record is written back over it
        assertEquals(after.gov, j.state.gov, s"${j.name}: the stored governance state")
        Outcome.Accepted(
          after.copy[Alonzo](gov =
            ShelleyGovStateRecord.toStored[Alonzo](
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
      validation: TxEnv.Validation,
      build: ReferenceBuild,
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

  private val policies = Vector(TxEnv.Validation.All, TxEnv.Validation.NonStatic)

  /** [[same]] under every build and both policies, each outcome with its build and policy. */
  private def everyOutcome(
      j: Judged,
      evaluator: Option[ScriptEvaluator[Id]] = None
  ): Vector[((ReferenceBuild, TxEnv.Validation), Outcome)] =
    for
      build <- builds
      validation <- policies
    yield (build, validation) -> same(j, validation, build, evaluator)

  /** [[same]] under every build and both policies; the outcome under 11.1 and `All`. */
  private def everyWay(j: Judged, evaluator: Option[ScriptEvaluator[Id]] = None): Outcome =
    everyOutcome(j, evaluator).head._2

  /** The era rule's failures on `j`, refused under 11.1 and `All`, as it records them. */
  private def eraFailures(j: Judged): NonEmptyChain[Rec] =
    eraJudgment(j, TxEnv.Validation.All, ReferenceBuild.Release11_1, j.ctx.evaluator) match
      case Left(failures) => failures
      case Right(_)       => fail(s"${j.name}: not refused")

  private def refusalItem(j: Judged): Either[LocalSubmission.NoReply, Bytes] =
    xyz.kd5ujc.scarab.node.ntc.FlatRefusal.reasonItem(
      Rejection.Ledger(LedgerFailure.Rejected(j.flat.body.id, eraFailures(j).map(flatOf))),
      Some(ProtocolEra.Alonzo)
    )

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

  // ---- the recorded V1-context submissions

  recordedTest(
    "v1-context-submissions",
    "the V1-context submissions: the flat UTXO's judgment and state, and the reference's verdict"
  ) {
    val ways = v1.map((c, v) => (c, v, everyOutcome(v1Judged(c))))
    assertEquals(ways.size, V1Cases)
    // the reference's verdict is a submission's, judged with every check (`All`), under each build;
    // applied again (`NonStatic`) no script is evaluated (`when2Phase`,
    // `Alonzo/Rules/Utxos.hs:180, 420-421`, cardano-ledger f649f975) and every case is accepted
    ways.foreach { (c, _, os) =>
      os.collect { case ((build, TxEnv.Validation.NonStatic), o) => build -> o }.foreach {
        case (_, Outcome.Accepted(_, counters)) => assertEquals(counters, (0L, 0L, 0L), c.name)
        case (build, other) => fail(s"${c.name} $build NonStatic: refused: $other")
      }
    }
    val outcomes = for
      (c, v, os) <- ways
      ((_, validation), o) <- os
      if validation == TxEnv.Validation.All
    yield (c, v, o)
    assertEquals(outcomes.size, V1Cases * builds.size)
    // under each build UTXO refuses what the reference refused, every refusal a tag mismatch of
    // UTXOS, and accepts the other six: four flagged valid, two flagged invalid, whose collateral is
    // taken
    outcomes.foreach { (c, v, o) =>
      o match
        case Outcome.Accepted(_, (_, _, scripts)) =>
          assert(v.accepted, s"${c.name}: accepted what the reference refused")
          assert(scripts > 0, s"${c.name}: accepted with no script run")
        case Outcome.Refused(fs) =>
          assert(!v.accepted, s"${c.name}: refused what the reference accepted")
          fs match
            case List(Seen.PassedUnexpectedly(flag)) =>
              assert(v.text.contains("PassedUnexpectedly"), c.name)
              assertEquals(flag, c.tx.isValid, c.name)
            case List(Seen.FailedUnexpectedly(flag, _)) =>
              assert(v.text.contains("FailedUnexpectedly"), c.name)
              assertEquals(flag, c.tx.isValid, c.name)
            case other => fail(s"${c.name}: not the recorded tag mismatch: $other")
    }
    assertEquals(
      outcomes
        .collect { case (c, _, Outcome.Accepted(_, _)) => c.tx.isValid }
        .groupMapReduce(identity)(_ => 1)(_ + _),
      Map(true -> 4 * builds.size, false -> 2 * builds.size)
    )
  }

  // ---- the refusal corpora's Alonzo cases, with their recorded states

  recordedTest(
    "refusal-corpora-alonzo",
    "the refusal corpora's Alonzo cases: the flat UTXO's judgment and state, and the reference's bytes"
  ) {
    val ways = refusals.map(r => r -> everyOutcome(r.judged))
    assertEquals(ways.size, RefusalCases)
    // under 11.1 and `All`, as the corpora were recorded: UTXO refuses 9, each as the flat UTXO
    // does, and accepts the four its other rules refused
    val outcomes = ways.map((r, os) => r -> os.head._2)
    val refused = outcomes.collect { case (r, Outcome.Refused(fs)) =>
      r.judged.name.split('/').last -> names(Outcome.Refused(fs))
    }
    // under the other builds the bootstrap attributes' failure is Shelley's own, injected as Alonzo's
    // `OutputBootAddrAttrsTooBig` (`Allegra/Rules/Utxo.hs:381-394`, cardano-ledger 9df9f98c);
    // applied again (`NonStatic`) the checks on the signal alone do not run, nor are the scripts
    // evaluated, so the bootstrap attributes, the body's network and the tag mismatch are not
    // refused
    val onSignal = Set(
      "utxo-bootstrap-attributes-too-big",
      "utxo-body-network-id-wrong",
      "utxos-empty-script-set-invalid"
    )
    ways.foreach { (r, os) =>
      val name = r.judged.name.split('/').last
      val recorded = refused.toMap.getOrElse(name, Nil)
      os.foreach { case ((build, validation), o) =>
        val expected = (name, build, validation) match
          case (n, _, TxEnv.Validation.NonStatic) if onSignal(n) => Nil
          case (
                "utxo-bootstrap-attributes-too-big",
                ReferenceBuild.Release11_2 | ReferenceBuild.Leios,
                _
              ) =>
            List("OutputBootAddrAttrsTooBig")
          case _ => recorded
        assertEquals(names(o), expected, s"$name $build $validation")
      }
    }
    assertEquals(
      refused,
      Vector(
        "utxo-bootstrap-attributes-too-big" -> List("OutputTooBig"),
        "utxo-collateral-script-locked" -> List("ScriptsNotPaid"),
        "utxo-collateral-non-ada" -> List("CollateralContainsNonAda"),
        "utxo-body-network-id-wrong" -> List("WrongNetworkInTxBody"),
        "utxo-mint-units-too-big" -> List("ExUnitsTooBig"),
        "fee-too-small" -> List("FeeTooSmall"),
        "deleg-stake-key-registered" -> List("ValueNotConserved"),
        "ppup-non-genesis-proposer" -> List("Update"),
        "utxos-empty-script-set-invalid" -> List("PassedUnexpectedly")
      )
    )
    // those refused by UTXO, UTXOS or PPUP alone: the era rule's failures under 11.1 and `All` are
    // the reference's, byte for byte
    val alone = refusals.filter(r =>
      r.families.forall(f => f == Family.UTXO || f == Family.UTXOS || f == Family.PPUP)
    )
    assert(alone.map(_.judged.name.split('/').last).toSet.subsetOf(refused.map(_._1).toSet))
    alone.foreach(r => assertEquals(refusalItem(r.judged), Right(r.reason), r.judged.name))
    assertEquals(alone.size, AloneCases)
  }

  // ---- the forecast-horizon corpus's Alonzo cases

  recordedTest(
    "forecast-horizon-corpus",
    "the forecast-horizon corpus's Alonzo cases: accepted as the reference accepted them, the scripts run"
  ) {
    val outcomes = horizon.map((j, accepted) => (j, accepted, everyOutcome(j)))
    assertEquals(
      outcomes.map((j, accepted, _) => (j.name, accepted)),
      Vector(
        ("alonzo-horizon/plutus-upper-bound-inside-horizon-alonzo", true),
        ("alonzo-horizon/plutus-upper-bound-past-horizon-alonzo", true)
      )
    )
    outcomes.foreach { (j, _, os) =>
      os.foreach { case ((build, validation), o) =>
        (o, validation) match
          // the end past the horizon translates on the extended clock, and UTXO's forecast, which
          // extends the history from the slot, passes: with every check the scripts are evaluated
          // and pass, under each build
          case (Outcome.Accepted(_, (succeeded, failed, scripts)), TxEnv.Validation.All) =>
            assertEquals((succeeded, failed), (1L, 0L), s"${j.name} $build")
            assert(scripts > 0, s"${j.name} $build: no script run")
          // applied again, none is evaluated
          case (Outcome.Accepted(_, counters), TxEnv.Validation.NonStatic) =>
            assertEquals(counters, (0L, 0L, 0L), s"${j.name} $build")
          case (other, _) => fail(s"${j.name} $build $validation: refused: $other")
      }
      assert(j.epochInfo.timePs(j.slot).isDefined, s"${j.name}: the slot is in the history")
    }
    // the past-horizon case's end is past the history itself
    val (past, _) = horizon.last
    val end = t.bodyOf.vldt(t.body[TxLevel.Top](past.typed)(using t.bodyOf.top))(using t.bodyOf.top)
    assert(end.invalidHereafter.exists(e => past.epochInfo.timePs(e).isEmpty), past.name)
  }

  // ---- the pre-Conway UTXO predicate corpus's Alonzo bodies

  recordedTest(
    "pre-conway-utxo",
    "the pre-Conway UTXO corpus's Alonzo bodies: the reference's verdicts, and no count of the collateral"
  ) {
    assertEquals(measured.size, MeasuredCases)
    // the corpus measured the count's predicate refusing at Alonzo's version, which Alonzo's UTXO
    // does not run (`Alonzo/Rules/Utxo.hs:570`, cardano-ledger f649f975)
    assertEquals(
      measured.filterNot(_.collateral).map(_.name),
      Vector("5-collateral4", "5-attributes-before-networks-before-collateral")
    )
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
      // (`runTestOnSignal`, `Alonzo/Rules/Utxo.hs:551, 556`, cardano-ledger f649f975)
      val static = validation == TxEnv.Validation.All
      assertEquals(
        (attributes, addresses, collateral),
        (static && !m.attributes, static && !m.addresses, false),
        s"${m.name} $build $validation"
      )
      (attributes, addresses)
    assert(refused.exists(_._1) && refused.exists(_._2))
  }

  // ---- crafted cases

  private val plain = "alonzo-pv6-v1-plain"

  /** What an evaluator that must not be asked raises when it is. */
  private final class Asked extends RuntimeException("a script was evaluated")

  recordedTest(
    "predicate-parameters-utxo",
    "every predicate of the parameters and the UTxO set at once, in the reference's order"
  ) {
    val base = v1Judged(caseNamed(plain))
    val collateral = base.flat.body.collateral.distinct
    assert(collateral.nonEmpty && collateral.forall(in => !base.flat.body.inputs.contains(in)))
    // the collateral input missing (the spent ones are held, so the scripts' context translates)
    val j = withParams(withKnown(base, base.known -- collateral))(
      _.copy(
        minFeeA = BigInt(10).pow(9),
        collateralPercentage = 10000,
        coinsPerUTxOWord = BigInt(10).pow(9),
        maxValueSize = 1,
        maxTxSize = 1,
        maxTxExUnits = xyz.kd5ujc.scarab.plutus.ExUnits.zero,
        maxCollateralInputs = 0
      )
    )
    val o = everyWay(j)
    // `utxoTransition`'s order (`Alonzo/Rules/Utxo.hs:486-576`, cardano-ledger f649f975): the fee
    // and the collateral (`feesOK`: none held, so not enough and none), the inputs the set does not
    // hold, the outputs too small and too big, the size and the units; no count of the collateral
    // inputs, though none may be. Then UTXOS, which collects the scripts and evaluates none
    // (`whenFailureFree`). At LEDGER's depth the reference reports UTXO's failures last first
    assertEquals(
      names(o),
      List(
        "FeeTooSmall",
        "InsufficientCollateral",
        "NoCollateralInputs",
        "BadInputs",
        "OutputTooSmall",
        "OutputTooBig",
        "MaxTxSize",
        "ExUnitsTooBig"
      ).reverse
    )
  }

  recordedTest(
    "phase-1-failure",
    "a phase-1 failure beside a script that contradicts its flag: UTXOS evaluates no script"
  ) {
    val never: ScriptEvaluator[Id] = _ => throw new Asked
    Vector("alonzo-pv6-v1-plain-fail-valid-tag", "alonzo-pv6-v1-plain-pass-invalid-tag").foreach {
      name =>
        // under every build and both policies: the fee's failure alone, no script asked for
        val j = withParams(v1Judged(caseNamed(name)))(_.copy(minFeeA = BigInt(10).pow(9)))
        assertEquals(names(everyWay(j, Some(never))), List("FeeTooSmall"), name)
    }
  }

  recordedTest(
    "collateral-locked-script",
    "the collateral: locked by a script, holding an asset, not enough beside an asset, none at all"
  ) {
    val base = v1Judged(caseNamed(plain))
    val collateral = base.flat.body.collateral.distinct
    assertEquals(collateral.size, 1)
    val in = collateral.head
    val coin = base.known(in).value.coin
    def withCollateral(out: FlatTxOut) = withKnown(base, base.known.updated(in, out))
    assertEquals(
      names(everyWay(withCollateral(output(scriptAddress(9), coin)))),
      List("ScriptsNotPaid")
    )
    val withAsset = withCollateral(output(keyAddress(1), coin, asset = true))
    assertEquals(names(everyWay(withAsset)), List("CollateralContainsNonAda"))
    // the failure names the collateral's balance, its asset among it (`sumAllValue`)
    eraFailures(withAsset).toList match
      case List(AlonzoUtxoPredFailure.CollateralContainsNonADA(v)) =>
        assertEquals(stored.storedValue(v), output(keyAddress(1), coin, asset = true).value)
      case other => fail(s"not the collateral's asset: $other")
    // Alonzo checks the balance before the assets (`validateCollateral`, `Alonzo/Rules/Utxo.hs:
    // 312-324`, cardano-ledger f649f975), Babbage the assets first (`Babbage/Rules/Utxo.hs:
    // 216-241`); last first at LEDGER's depth
    val short = withCollateral(output(keyAddress(1), BigInt(1), asset = true))
    assertEquals(
      names(everyWay(short)),
      List("InsufficientCollateral", "CollateralContainsNonAda").reverse
    )
    val none = withBody(plain)(_.filterNot(f => isKey(13)(f._1)))
    assertEquals(
      names(everyWay(none)),
      List("InsufficientCollateral", "NoCollateralInputs").reverse
    )
  }

  recordedTest(
    "validity-interval-empty",
    "the validity interval, an empty input set, and a spent input the set does not hold"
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
    // a spent input missing: the same failures of UTXO, but the translation failure of the scripts'
    // context the flat UTXOS records and Alonzo's does not (`isNotBadTranslation`,
    // `Alonzo/Rules/Utxos.hs:178-187`, cardano-ledger f649f975; #85)
    val base = v1Judged(caseNamed(plain))
    val spent = base.flat.body.inputs.head
    val missing = withKnown(base, base.known - spent)
    val ev = missing.ctx.evaluator
    val era = eraOutcome(missing, TxEnv.Validation.All, ReferenceBuild.Release11_1, ev)
    val flat = flatOutcome(missing, TxEnv.Validation.All, ReferenceBuild.Release11_1, ev)
    assertEquals(names(era), List("BadInputs", "ValueNotConserved").reverse)
    flat match
      case Outcome.Refused(Seen.Collected(errors) :: rest) =>
        assertEquals(Outcome.Refused(rest), era)
        assertEquals(
          errors,
          List(BabbageRecorded.Collect.BadTranslation(TranslationError.UnresolvedInput(spent)))
        )
      case other => fail(s"not the flat UTXOS's translation failure: $other")
    eraJudgment(missing, TxEnv.Validation.All, ReferenceBuild.Release11_1, ev) match
      case Left(failures) =>
        failures.toList match
          case List(
                AlonzoUtxoPredFailure.ValueNotConservedUTxO(_),
                AlonzoUtxoPredFailure.BadInputsUTxO(ins)
              ) =>
            assertEquals(ins.toSortedSet.unsorted, Set(spent), "the missing input")
          case other => fail(s"not the value and the missing input: $other")
        recordedAs("missing input", Vector(FlatRuleCells.refused(failures.toList)))
      case Right(_) => fail("the case without its input is accepted")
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
    assertEquals(names(everyWay(mainnet)), List("WrongNetwork", "WrongNetworkInTxBody").reverse)
    // a withdrawal of nothing from a testnet account, judged on mainnet
    val account = leaf(CborValue.ByteString(Bytes((0xe0.toByte) +: Vector.fill(28)(4.toByte))))
    val withdrawn = withBody(plain)(put(5, leaf(CborValue.Map(Vector(account -> uint(0))))))
    val onMainnet = withdrawn.copy(globals = mainnet.globals)
    assertEquals(names(everyWay(onMainnet)), List("WrongNetwork", "WrongNetworkWithdrawal").reverse)
  }

  /** `validateOutsideForecast` (`Alonzo/Rules/Utxo.hs:362-385`, cardano-ledger f649f975): a
    * transaction with redeemers and an end, judged at a slot past the era history, is refused with
    * its end, as the reference's linear extension from the slot fails there; from a slot inside the
    * history an end past it passes. The flat UTXO has no such predicate, so the era rule alone is
    * held to it.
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
    // a test the reference runs with `runTest` (`Alonzo/Rules/Utxo.hs:525`, cardano-ledger
    // f649f975), so applied again too, under each build
    for
      build <- builds
      validation <- policies
    do
      eraJudgment(j.copy(epochInfo = bounded(slot)), validation, build, j.ctx.evaluator) match
        case Left(fs) =>
          assertEquals(
            fs.toList.map(flatUtxoOf).collect { case Right(UtxoFailure.OutsideForecast(s)) => s },
            List(end),
            s"$build $validation"
          )
        case Right(_) => fail(s"$build $validation: not refused")
    assert(
      eraJudgment(
        j.copy(epochInfo = bounded(slot + 1)),
        TxEnv.Validation.All,
        ReferenceBuild.Release11_1,
        j.ctx.evaluator
      ).isRight
    )
    // its place, after the validity interval and before the fee (`Alonzo/Rules/Utxo.hs:518-530`,
    // cardano-ledger f649f975): a start after the slot and a fee too small beside it, last first
    val among = withParams(withBody(plain)(f => put(8, uint(slot + 1))(put(3, uint(end))(f))))(
      _.copy(minFeeA = BigInt(10).pow(9))
    ).copy(epochInfo = bounded(slot))
    eraJudgment(among, TxEnv.Validation.All, ReferenceBuild.Release11_1, among.ctx.evaluator) match
      case Left(fs) =>
        assertEquals(
          fs.toList.map(f => flatUtxoOf(f).map(_.productPrefix)),
          List("OutsideValidityInterval", "OutsideForecast", "FeeTooSmall").reverse.map(Right(_))
        )
      case Right(_) => fail("not refused")
  }

  /** UTXOS's environment holds the slot as a `SlotNo` (`Alonzo/Rules/Utxos.hs:118-122`,
    * cardano-ledger f649f975); a slot outside one is the state's defect, raised before any
    * predicate, so under either way of recording failures, and not a refusal.
    */
  test("a slot outside a SlotNo is raised before any predicate, under each policy of failures") {
    val j = withBody(plain)(put(3, uint(100))).copy(slot = BigInt(1) << 64)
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

  /** Under `ValidateNone` the outputs of the spent and collateral inputs are read only for the
    * predicates, which do not run, and no script is evaluated: a collateral input's stored output
    * the era cannot read is not reached, and the transaction's outputs are spent and created as
    * they are when checked; with its predicates checked, the same output is the state's defect.
    */
  test("ValidateNone reads no output for the predicates: an unreadable collateral is not reached") {
    val base = v1Judged(caseNamed(plain))
    val context = contextOf(base, TxEnv.Validation.All, ReferenceBuild.Release11_1)
    val checked = EraRun.run(base, context, base.ctx.evaluator) match
      case Right(Right((after, _, _))) => after
      case other                       => fail(s"not applied: $other")
    val in = base.flat.body.collateral.headOption.getOrElse(fail("no collateral input"))
    assert(!base.flat.body.inputs.contains(in))
    // the stored form with a reference script, which no Alonzo output holds
    val script = BabbageRecorded.v1.iterator
      .flatMap((c, _) => (c.spent ++ c.references ++ c.collateral).valuesIterator)
      .flatMap(_.scriptRef)
      .nextOption()
      .getOrElse(fail("no recorded output with a reference script"))
    val bad = base.known(in).copy(scriptRef = Some(script))
    assert(StoredTxOut.alonzo.fromStored(bad).isLeft)
    val j = base.copy(state =
      base.state.copy[Alonzo](utxo = UtxoTables(Utxo.fromMap(base.known.updated(in, bad))))
    )
    EraRun.runUnchecked(j, context, _ => throw new Asked) match
      case Right(Right((after, _, _))) =>
        assert(after.utxo.utxo.get(in).contains(bad), "the collateral is left as it was")
        assertEquals(after.utxo.utxo.toMap - in, checked.utxo.utxo.toMap - in)
        assertEquals(after.fees, checked.fees)
      case other => fail(s"not applied: $other")
    EraRun.run(j, context, j.ctx.evaluator) match
      case Left(Left(Right(UtxoStateDefect.StoredOutput(at, _)))) => assertEquals(at, in)
      case other => fail(s"not the stored output's defect: $other")
  }

  // ---- the checks Babbage adds, which Alonzo must not run (P1)

  /** Alonzo's UTXO does not count the collateral inputs: `validateTooManyCollateralInputs`
    * (`Alonzo/Rules/Utxo.hs:470-481`, cardano-ledger f649f975) is run by Babbage's
    * (`Babbage/Rules/Utxo.hs:412`) and not by Alonzo's, where only its comment stands (`:570`; the
    * same at 9df9f98c, `:581`). A transaction with redeemers and more collateral inputs than the
    * parameters allow is accepted, as the flat UTXO accepts it, while the predicate Babbage runs
    * refuses the same body and parameters.
    */
  recordedTest(
    "p1-more-collateral",
    "P1: more collateral inputs than allowed are not refused at Alonzo, as Babbage refuses them"
  ) {
    val j = withParams(v1Judged(caseNamed(plain)))(_.copy(maxCollateralInputs = 0))
    assert(t.witsOf.rdmrsTxWits(t.wits[TxLevel.Top](j.typed)(using t.bodyOf.top)).entries.nonEmpty)
    everyWay(j) match
      case Outcome.Accepted(_, (_, _, scripts)) => assert(scripts > 0)
      case other                                => fail(s"refused: $other")
    val body = t.body[TxLevel.Top](j.typed)(using t.bodyOf.top)
    assertEquals(
      Test.failures(AlonzoUtxo.validateTooManyCollateralInputs(paramsOf(j), body)).map(_.toList),
      Option(
        List(
          new AlonzoUtxoPredFailure.TooManyCollateralInputs[Alonzo](
            Mismatch(
              xyz.kd5ujc.scarab.ledger.Unsigned
                .wrapping[xyz.kd5ujc.scarab.ledger.Unsigned.Width.W16](BigInt(1)),
              xyz.kd5ujc.scarab.ledger.Unsigned
                .wrapping[xyz.kd5ujc.scarab.ledger.Unsigned.Width.W16](BigInt(0))
            )
          )
        )
      )
    )
  }

  /** A case's bootstrap output, era and flat, with its lovelace and the words of its entry
    * (`utxoEntrySize`, `Alonzo/TxOut.hs:504-517`, cardano-ledger f649f975), and the cost per word
    * that puts it at its least; every other output holds its least at that cost.
    */
  private def bootstrapAtItsLeast(j: Judged): (TxOut[Alonzo], FlatTxOut, BigInt, BigInt, BigInt) =
    val o = EraTxOut.alonzo
    val outs = t.bodyOf.outputs(t.body[TxLevel.Top](j.typed)(using t.bodyOf.top))(using
      t.bodyOf.top
    )
    val (byron, index) = outs.zipWithIndex
      .find((out, _) =>
        o.address(out).kind match
          case Address.Kind.Byron(_) => true
          case _                     => false
      )
      .getOrElse(fail(s"${j.name}: no bootstrap output"))
    def coinOf(out: TxOut[Alonzo]) = o.valueOps.coin(o.value(out)).value
    val words = AlonzoTxOuts.utxoEntrySize[Alonzo](byron)(using o)
    val perWord = coinOf(byron) / words
    assert(
      outs.forall(out => AlonzoTxOuts.utxoEntrySize[Alonzo](out)(using o) * perWord <= coinOf(out)),
      j.name
    )
    (byron, j.flat.body.outputs(index), coinOf(byron), words, perWord)

  /** Babbage's least lovelace of an output by the bytes of its encoding (`babbageMinUTxOValue`,
    * `Babbage/TxOut.hs:665-688`, cardano-ledger f649f975) at the cost per byte the translation of
    * the cost per word gives (`coinsPerUTxOWordToCoinsPerUTxOByte`, `c ` div` 8`,
    * `Babbage/PParams.hs:390-391`, cardano-ledger f649f975).
    */
  private def babbageLeast(pp: ProtocolParams, out: FlatTxOut, perWord: BigInt): BigInt =
    TxChecks.minUTxO[Babbage](pp.copy(coinsPerUTxOByte = perWord / 8), out)(using
      ShelleyBasedEra.SBabbage
    )

  /** The least lovelace of an output at Alonzo is by the words of its entry (`getMinCoinTxOut`,
    * `Alonzo/TxOut.hs:370-372`, cardano-ledger f649f975), not by the bytes of its encoding as from
    * Babbage, either way:
    *   - a bootstrap output of the pre-Conway corpus, whose 64 bytes of attributes make its
    *     encoding long, is accepted at the cost that puts it at its least by words, where Babbage's
    *     least by bytes is more than it holds;
    *   - the Byron output of the V1-context case, short, at one lovelace more per word is refused
    *     as Alonzo's `OutputTooSmallUTxO`, where Babbage's least by bytes is less than it holds.
    */
  recordedTest(
    "p1-output-least",
    "P1: an output's least lovelace is by the words of its entry at Alonzo, not by its bytes"
  ) {
    val long = measuredJudged(
      measured.find(_.name == "5-unknown64").getOrElse(fail("no case 5-unknown64"))
    )
    val (_, longFlat, longCoin, _, longPerWord) = bootstrapAtItsLeast(long)
    // its fee is the corpus's, below the test parameters' least, which is not what is measured here
    val atLeast =
      withParams(long)(_.copy(coinsPerUTxOWord = longPerWord, minFeeA = 0, minFeeB = 0))
    assertEquals(names(everyWay(atLeast)), Nil)
    assert(babbageLeast(atLeast.pp, longFlat, longPerWord) > longCoin, s"$longCoin")

    val short = v1Judged(caseNamed("alonzo-pv6-v1-output-byron"))
    val (byron, shortFlat, coin, words, perWord) = bootstrapAtItsLeast(short)
    assertEquals(names(everyWay(withParams(short)(_.copy(coinsPerUTxOWord = perWord)))), Nil)
    val over = withParams(short)(_.copy(coinsPerUTxOWord = perWord + 1))
    assert(words * (perWord + 1) > coin, s"$coin")
    assertEquals(names(everyWay(over)), List("OutputTooSmall"))
    eraFailures(over).toList match
      case List(AlonzoUtxoPredFailure.OutputTooSmallUTxO(small)) =>
        assertEquals(small.toList, List(byron))
      case other => fail(s"not Alonzo's OutputTooSmallUTxO: $other")
    assert(babbageLeast(over.pp, shortFlat, perWord + 1) <= coin, s"$coin")
  }

  /** The checks Babbage adds do not reach Alonzo. Those over Babbage's body or parameters ask for
    * `BabbageEraTxBody` or `BabbageEraPParams`, which Alonzo has no instance of, so they do not
    * compile at Alonzo, each beside the same call at Babbage, which does. `disjointRefInputs` asks
    * only for the parameters, but reads the reference inputs, which an Alonzo body has none of, and
    * refuses only above Babbage's highest version (`Babbage/Rules/Utxo.hs:200-214`, cardano-ledger
    * f649f975), which Alonzo's 5 and 6 are not. An Alonzo body with a collateral return, a total
    * collateral or reference inputs (keys 16, 17 and 18) does not decode, either way, as the
    * reference's Alonzo decoder knows no such key, where the same body decodes at Babbage.
    */
  test("P1: Babbage's own checks do not compile at Alonzo, and its fields do not decode") {
    // each beside the same call at Babbage, which compiles
    assertEquals(
      Vector(
        compileErrors(
          "xyz.kd5ujc.scarab.ledger.era.rules.BabbageUtxo.babbageUtxoValidation[xyz.kd5ujc.scarab.ledger.state.Babbage](???, ???, ???, ???)"
        ),
        compileErrors(
          "xyz.kd5ujc.scarab.ledger.era.rules.BabbageUtxo.feesOK[xyz.kd5ujc.scarab.ledger.state.Babbage](???, ???, ???)"
        ),
        compileErrors(
          "xyz.kd5ujc.scarab.ledger.era.rules.BabbageUtxo.validateOutputTooSmallUTxO[xyz.kd5ujc.scarab.ledger.state.Babbage](???, ???)"
        ),
        compileErrors(
          "xyz.kd5ujc.scarab.ledger.era.rules.BabbageUtxo.collOuts[xyz.kd5ujc.scarab.ledger.state.Babbage](???)"
        )
      ),
      Vector.fill(4)("")
    )
    assert(
      Vector(
        compileErrors(
          "xyz.kd5ujc.scarab.ledger.era.rules.BabbageUtxo.babbageUtxoValidation[xyz.kd5ujc.scarab.ledger.state.Alonzo](???, ???, ???, ???)"
        ),
        compileErrors(
          "xyz.kd5ujc.scarab.ledger.era.rules.BabbageUtxo.feesOK[xyz.kd5ujc.scarab.ledger.state.Alonzo](???, ???, ???)"
        ),
        compileErrors(
          "xyz.kd5ujc.scarab.ledger.era.rules.BabbageUtxo.validateOutputTooSmallUTxO[xyz.kd5ujc.scarab.ledger.state.Alonzo](???, ???)"
        ),
        compileErrors(
          "xyz.kd5ujc.scarab.ledger.era.rules.BabbageUtxo.collOuts[xyz.kd5ujc.scarab.ledger.state.Alonzo](???)"
        )
      ).forall(_.nonEmpty)
    )
    assertEquals(
      compileErrors(
        "xyz.kd5ujc.scarab.ledger.era.rules.AlonzoUtxo.validateOutputTooSmallUTxO[xyz.kd5ujc.scarab.ledger.state.Alonzo](???, ???)"
      ),
      ""
    )
    val c = caseNamed(plain)
    val anInput = right("body")(Cbor.decode(c.tx.body.raw)).value match
      case CborValue.Map(fields) => field(fields, 0)
      case other                 => fail(s"a body that is not a map: $other")
    val returned = leaf(CborValue.Arr(Vector(bytesOf(keyAddress(1).raw), uint(2000000))))
    Vector(16 -> returned, 17 -> uint(1000000), 18 -> anInput).foreach { (k, v) =>
      val parts = editedParts(plain)(put(k, v))
      // the same body is a Babbage body, both ways
      assert(FlatTx.fromBlock(parts, ProtocolEra.Babbage).isRight, s"flat at Babbage, key $k")
      assert(
        xyz.kd5ujc.scarab.ledger.era.babbage.BabbageTx.decode(parts, StateLayout.Node11_1).isRight,
        s"era at Babbage, key $k"
      )
      val flat = FlatTx.fromBlock(parts, ProtocolEra.Alonzo)
      // the field the Alonzo body decoder does not know, refused as unknown, as the reference's
      flat match
        case Left(LedgerDecodeError.UnknownFields(_, fields)) => assertEquals(fields, Set(k))
        case other => fail(s"key $k: not refused as an unknown field: $other")
      assertEquals(
        AlonzoTx.decode(parts, StateLayout.Node11_1).left.toOption,
        flat.left.toOption.map(EraTxError.Decode(_)),
        s"era, key $k"
      )
    }
  }

  /** Alonzo's injections into its UTXO failure, each on its own (`Alonzo/Rules/Utxo.hs:178-190`,
    * cardano-ledger f649f975), on failures the refusal corpora's cases give and on crafted ones:
    * the constructor each wraps with, and the same failure the transition records through its
    * embeddings (PPUP's into UTXOS's, `Alonzo/Rules/Utxos.hs:135-145, 342-343`, and UTXOS's into
    * UTXO's, `Alonzo/Rules/Utxo.hs:613-622`).
    */
  test("each injection into Alonzo's UTXO failure, against the transition's embeddings") {
    def recorded(name: String): List[Rec] =
      eraFailures(
        refusals.find(_.judged.name.endsWith(s"/$name")).getOrElse(fail(s"no case $name")).judged
      ).toList
    def ppupOf(u: AlonzoUtxosPredFailure[Alonzo]): Option[ShelleyPpupPredFailure[Alonzo]] =
      u match
        case AlonzoUtxosPredFailure.UpdateFailure(p) => Some(p)
        case _                                       => None
    val (fromPpup, ppup) = recorded("ppup-non-genesis-proposer")
      .collectFirst { case f @ AlonzoUtxoPredFailure.UtxosFailure(u) => ppupOf(u).map((f, _)) }
      .flatten
      .getOrElse(fail("no failure of PPUP"))
    assertEquals(InjectUtxoFailure.alonzoPpup.injectFailure(ppup), fromPpup)
    assertEquals(
      InjectUtxosFailure.alonzoPpup.injectFailure(ppup),
      AlonzoUtxosPredFailure.UpdateFailure[Alonzo](ppup)
    )
    assertEquals(
      EmbedPpupInUtxos.alonzo.wrapFailed(ppup),
      InjectUtxosFailure.alonzoPpup.injectFailure(ppup)
    )
    // UTXOS's own failure, as UTXO's `UtxosFailure`
    val (fromUtxos, utxos) = recorded("utxos-empty-script-set-invalid")
      .collectFirst {
        case f @ AlonzoUtxoPredFailure.UtxosFailure(
              u @ AlonzoUtxosPredFailure.ValidationTagMismatch(_, _)
            ) =>
          (f, u)
      }
      .getOrElse(fail("no tag mismatch"))
    assertEquals(InjectUtxoFailure.alonzoUtxos.injectFailure(utxos), fromUtxos)
    assertEquals(EmbedUtxosInUtxo.alonzo.wrapFailed(utxos), fromUtxos)
    // Alonzo's own, the identity; Allegra's, PPUP's by Allegra's `UpdateFailure` too; and Shelley's
    // by build
    val out = eraUtxo(v1Judged(caseNamed(plain))).unUTxO.values.head
    val outs = cats.data.NonEmptyList.one(out)
    assertEquals(
      InjectUtxoFailure.alonzo.injectFailure(AlonzoUtxoPredFailure.NoCollateralInputs()),
      AlonzoUtxoPredFailure.NoCollateralInputs[Alonzo]()
    )
    assertEquals(
      InjectUtxoFailure.alonzoAllegra.injectFailure(AllegraUtxoPredFailure.UpdateFailure(ppup)),
      fromPpup
    )
    assertEquals(
      InjectUtxoFailure.alonzoAllegra.injectFailure(AllegraUtxoPredFailure.OutputTooBigUTxO(outs)),
      AlonzoUtxoPredFailure.OutputTooBigUTxO[Alonzo](outs.map((0, 0, _)))
    )
    val tooBig = ShelleyUtxoPredFailure.OutputBootAddrAttrsTooBig[Alonzo](outs)
    assertEquals(
      builds.map(b => b -> AlonzoUtxo.injectShelleyFailure(b).injectFailure(tooBig)),
      builds.map {
        case b @ ReferenceBuild.Release11_1 =>
          b -> AlonzoUtxoPredFailure.OutputTooBigUTxO[Alonzo](outs.map((0, 0, _)))
        case b @ (ReferenceBuild.Release11_2 | ReferenceBuild.Leios) =>
          b -> AlonzoUtxoPredFailure.OutputBootAddrAttrsTooBig[Alonzo](outs)
      }
    )
    assertEquals(
      AlonzoUtxo.injectShelleyFailure11_1.injectFailure(ShelleyUtxoPredFailure.InputSetEmptyUTxO()),
      AlonzoUtxoPredFailure.InputSetEmptyUTxO[Alonzo]()
    )
  }
