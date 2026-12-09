// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import cats.Id
import java.nio.file.Path
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.plutus.*
import xyz.kd5ujc.scarab.uplc.{DefaultFun, SemanticsVariant}
import xyz.kd5ujc.scarab.uplc.flat.ScriptDecodeError
import xyz.kd5ujc.scarab.uplc.ledger.{EvaluationError, Unavailability}

class Phase2UnavailableSuite extends FunSuite:
  private val c = PlutusCase.load(Path.of("fixtures/preprod/plutus/tx-2edd684f.json"))
  private val scripts: Map[Bytes, Script] =
    (c.spent.values ++ c.references.values)
      .flatMap(_.referenceScript)
      .map(script => script.hash -> script)
      .toMap ++ c.tx.witnesses.scriptsByHash
  private val limit = EvalFailure.Unsupported(BackendFailure.StackExhausted)
  private val unavailable: ScriptEvaluator[Id] = _ =>
    EvalResult.Failure(limit, ExUnits.zero, Vector.empty)

  /** The case's transaction as its era's decoder reads it, flagged `valid`, its Plutus witness
    * scripts replaced by `script` alone where given.
    */
  private def parts(valid: Boolean, script: Option[Script]): Block.Transaction =
    val original = Block.Transaction(
      c.tx.body.raw,
      c.tx.witnesses.raw.getOrElse(fail("no original witness bytes")),
      c.tx.auxiliary,
      valid
    )
    script.fold(original)(s =>
      era.EraTxChecks.withWitnesses(
        original,
        Vector(3, 6, 7).map(k =>
          k -> Option.when(k == era.EraTxChecks.witnessKey(s.kind))(
            era.EraTxChecks.scriptList(s.plutus.getOrElse(fail("no script bytes")))
          )
        )*
      )
    )

  /** `validateScriptsWellFormed` of the case's era on `parts` under `decoder`, which that era's
    * UTXOW runs ([[era.EraTxChecks.wellFormed]]).
    */
  private def wellFormed(parts: Block.Transaction, decoder: ScriptDecoder[Id]) =
    val major = c.params.protocolMajor.toInt
    era.EraTxChecks
      .wellFormed(
        era.EraTxChecks.eraAt(major),
        era.EraTxChecks.Read.Parts(parts),
        c.params,
        decoder,
        c.spent ++ c.references
      )
      .getOrElse(fail(s"no well-formedness check at $major"))

  /** Conway's LEDGER (the case's version is Conway's) on the case's transaction flagged `valid`,
    * from a state that holds its spent, referenced and collateral outputs, the scripts evaluated by
    * `evaluator`: a defect, its failures in the reference's order, or the state after. The case's
    * budget is within the transaction's limit, which the test parameters set lower; the clock is
    * the test ledger's, total from slot 0, as the evaluator here answers alike whatever the
    * contexts' times.
    */
  private def judged(valid: Boolean, evaluator: ScriptEvaluator[Id]) =
    val params = c.params.copy(maxTxExUnits = ExUnits(BigInt(1) << 40, BigInt(1) << 50))
    era.conway.ConwayTestKit.eraLedger(
      state.Build
        .funded(state.Build.nes[state.Conway](5, params), c.spent ++ c.collateral ++ c.references),
      era.conway.ConwayTestKit.typed(c.tx.copy(isValid = valid)),
      TestLedger.env.copy(slot = c.slot, evaluator = evaluator)
    )

  /** Conway's LEDGER failure that is UTXOS's `ValidationTagMismatch`, its flag and description. */
  private object UtxosMismatch:
    import era.rules.{
      ConwayLedgerPredFailure as L,
      ConwayUtxoPredFailure as U,
      ConwayUtxosPredFailure as S,
      ConwayUtxowPredFailure as W
    }
    def unapply(
        f: era.rules.LedgerPredFailure[state.Conway]
    ): Option[(era.IsPhase2Valid, era.rules.TagMismatchDescription)] = f match
      case L.ConwayUtxowFailure(W.UtxoFailure(U.UtxosFailure(S.ValidationTagMismatch(v, d)))) =>
        Some((v, d))
      case _ => None

  /** The reason the evaluator gave no verdict, where the LEDGER has none: a script's. */
  private def noVerdict(
      result: era.EraLedgerRun.Judged[era.rules.LedgerPredFailure[
        state.Conway
      ], era.rules.LedgerEvent[state.Conway]]
  ): Option[EvalFailure] = result match
    case Left(era.EraLedgerRun.Defect.Script(cause)) => Some(cause.reason)
    case _                                           => None

  test("implementation unavailability supplies no verdict for either transaction validity flag") {
    for valid <- Vector(true, false) do
      val tx = c.tx.copy(isValid = valid)
      val outcome = Phase2.evaluate(
        tx,
        c.params,
        scripts,
        c.spent,
        c.references,
        c.posix,
        unavailable
      )(using TestLedger.usualEra((c.params).protocolMajor.toInt))
      outcome match
        case Right(Phase2.Outcome.Unavailable(report, _, `limit`)) =>
          assertEquals(report.scripts, 0)
        case other => fail(s"unexpected phase-2 outcome: $other")
      assertEquals(noVerdict(judged(valid, unavailable)), Some(limit), s"valid $valid")
  }

  test("a proven script failure still supplies the invalid-tag collateral verdict") {
    val failing: ScriptEvaluator[Id] =
      _ => EvalResult.Failure(EvalFailure.OutOfBudget, ExUnits.zero, Vector.empty)
    // flagged invalid, the transaction is admitted, its collateral taken
    assert(judged(valid = false, failing).exists(_.isRight))
    // flagged valid, it is refused for the flag alone
    judged(valid = true, failing) match
      case Right(Left(failures)) =>
        failures.toChain.toVector match
          case Vector(UtxosMismatch(era.IsPhase2Valid.Phase2Valid, _)) => ()
          case other => fail(s"not the flag's refusal alone: $other")
      case other => fail(s"unexpected script-failure outcome: $other")
  }

  test("a validity-tag mismatch retains the evaluator cause and the script's trace") {
    val reason = EvalFailure.Script(
      ScriptFailure.Uplc(EvaluationError.InvalidReturnValue, Vector("before refusal"))
    )
    val evaluator: ScriptEvaluator[Id] = _ => EvalResult.Failure(reason, ExUnits.zero, Vector.empty)
    judged(valid = true, evaluator) match
      case Right(Left(failures)) =>
        failures.toChain.toVector match
          case Vector(
                UtxosMismatch(
                  era.IsPhase2Valid.Phase2Valid,
                  era.rules.TagMismatchDescription.FailedUnexpectedly(described)
                )
              ) =>
            val causes = described.toList.map {
              case era.rules.FailureDescription.PlutusFailure(cause, _) => cause
            }
            assert(causes.forall(_ == reason))
            causes.headOption match
              case Some(EvalFailure.Script(ScriptFailure.Uplc(cause, logs))) =>
                assertEquals(cause, EvaluationError.InvalidReturnValue)
                assertEquals(logs, Vector("before refusal"))
              case other => fail(s"lost evaluator cause: $other")
          case other => fail(s"not the flag's refusal alone: $other")
      case other => fail(s"unexpected script-failure outcome: $other")
  }

  test("phase-1 backend unavailability never becomes malformed scripts, for either validity flag") {
    val script =
      scripts.values.find(_.kind.isPlutus).getOrElse(fail("fixture has no Plutus script"))
    val decoder: ScriptDecoder[Id] =
      (_, _, _) => Left(ScriptDecodeFailure.Unavailable(BackendFailure.StackExhausted))
    for valid <- Vector(true, false); witness <- Vector(true, false) do
      // the script as a witness, or as the only output's reference script with no Plutus witness
      val tx =
        if witness then parts(valid, Some(script))
        else
          val address = c.tx.body.outputs.headOption.getOrElse(fail("fixture has no output"))
          era.EraTxChecks.withBody(
            era.EraTxChecks.withWitnesses(parts(valid, None), Vector(3, 6, 7).map(_ -> None)*),
            1 -> Some(
              xyz.kd5ujc.scarab.codec.Value.Arr(
                Vector(
                  xyz.kd5ujc.scarab.codec.Node(
                    era.EraTxChecks.outputWithScript(
                      address.address.raw,
                      script.kind.tag,
                      script.plutus.getOrElse(fail("no script bytes"))
                    ),
                    Bytes.empty
                  )
                )
              )
            )
          )
      wellFormed(tx, decoder) match
        case Left(LedgerFailure.Unavailable(id, ScriptLocation.Phase1(hash), _)) =>
          assertEquals(id, tx.id)
          assertEquals(hash, script.hash)
        case other => fail(s"unexpected phase-1 outcome: $other")
  }

  test("a proven decoder admission failure remains a malformed-script predicate failure") {
    val script =
      scripts.values.find(_.kind.isPlutus).getOrElse(fail("fixture has no Plutus script"))
    val decoder: ScriptDecoder[Id] =
      (_, _, _) =>
        Left(ScriptDecodeFailure.Malformed(ScriptProblem.Uplc(ScriptDecodeError.ExpectedBytes)))
    for valid <- Vector(true, false) do
      wellFormed(parts(valid, Some(script)), decoder) match
        case Right(Vector(era.rules.BabbageUtxowPredFailure.MalformedScriptWitnesses(hashes))) =>
          assertEquals(hashes.toSortedSet.toSet, Set(script.hash))
        case other => fail(s"not the malformed witness: $other")
  }

  test("a defect a script triggers and a missing implementation are no verdict, with the cause") {
    val defect = EvalFailure.Unsupported(BackendFailure.Defect(new NullPointerException("input")))
    val missing = EvalFailure.Unsupported(BackendFailure.Defect(new UnsatisfiedLinkError("native")))
    val script =
      scripts.values.find(_.kind.isPlutus).getOrElse(fail("fixture has no Plutus script"))
    for valid <- Vector(true, false) do
      for reason <- Vector(defect, missing, limit) do
        val evaluator: ScriptEvaluator[Id] =
          _ => EvalResult.Failure(reason, ExUnits.zero, Vector.empty)
        assertEquals(
          noVerdict(judged(valid, evaluator)),
          Some(reason),
          s"valid $valid, $reason"
        )
      for reason <- Vector(
          BackendFailure.StackExhausted,
          BackendFailure.Uplc(
            Unavailability
              .NoDenotation(SemanticsVariant.E, Set(DefaultFun.Bls12_381_G1_hashToGroup))
          )
        )
      do
        val decoder: ScriptDecoder[Id] = (_, _, _) => Left(ScriptDecodeFailure.Unavailable(reason))
        wellFormed(parts(valid, Some(script)), decoder) match
          case Left(failure: LedgerFailure.Unavailable) =>
            assertEquals(failure.reason, EvalFailure.Unsupported(reason))
          case other => fail(s"unexpected phase-1 outcome: $other")
  }
