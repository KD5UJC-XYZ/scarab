// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import xyz.kd5ujc.scarab.plutus.ExUnits
import cats.Id
import cats.mtl.Raise
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.era.{
  AlonzoPlutusEvaluate,
  EraTxBody,
  PParams,
  PlutusEvaluation,
  PlutusWithContext,
  ScriptIntegrity as EraScriptIntegrity,
  ScriptResult,
  ScriptVerdictUnavailable,
  TxLevel,
  UTxOs
}
import xyz.kd5ujc.scarab.ledger.era.babbage.BabbagePParams
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayPParams
import xyz.kd5ujc.scarab.ledger.state.{Babbage, Conway}
import xyz.kd5ujc.scarab.plutus.*

/** Recorded Preview transactions (`fixtures/preview/plutus`, written by `follow --plutus-cases`)
  * replayed through the node's phase 2: the script data hash must be the recomputed one, every
  * script must evaluate to the block's `is_valid` flag, and a script given no budget must fail.
  */
class PlutusCaseSuite extends FunSuite:
  private val cases = PlutusCase.all

  private def isConway(c: PlutusCase): Boolean = c.protocolMajor >= 9

  test("fixtures are present, cover both languages and both verdicts") {
    assert(cases.size >= 10, cases.size)
    val kinds =
      cases
        .flatMap(c =>
          if isConway(c) then
            c.conwayTx.wits.scripts.values
              .flatMap(s => era.EraScript.conway.toPlutusScript(s).map(_.kind))
          else
            c.babbageTx.wits.scripts.values
              .flatMap(s => era.EraScript.babbage.toPlutusScript(s).map(_.kind))
        )
        .toSet ++
        cases.flatMap(c =>
          (c.spent.values ++ c.references.values).flatMap(_.referenceScript).map(_.kind)
        )
    assert(kinds.contains(ScriptKind.PlutusV1) && kinds.contains(ScriptKind.PlutusV2), kinds)
    assert(cases.exists(_.parts.isValid))
    assert(cases.exists(!_.parts.isValid), "no is_valid = false transaction among the fixtures")
  }

  private def babbagePp(c: PlutusCase): PParams[Babbage] =
    PParams[Babbage](BabbagePParams.fromStored(c.params).fold(e => fail(e.toString), identity))

  private def conwayPp(c: PlutusCase): PParams[Conway] =
    PParams[Conway](ConwayPParams.fromStored(c.params).fold(e => fail(e.toString), identity))

  private def collect(
      c: PlutusCase
  ): Either[Vector[String], List[PlutusWithContext]] =
    if isConway(c) then
      val utxo = UTxOs.fromStored[Conway](c.spent ++ c.references).fold(e => fail(s"$e"), identity)
      AlonzoPlutusEvaluate
        .collectPlutusScriptsWithContext[Conway](c.posix, conwayPp(c), c.conwayTx, utxo)
        .left
        .map(_.toList.toVector.map(_.toString))
    else
      val utxo =
        UTxOs.fromStored[Babbage](c.spent ++ c.references).fold(e => fail(s"$e"), identity)
      AlonzoPlutusEvaluate
        .collectPlutusScriptsWithContext[Babbage](c.posix, babbagePp(c), c.babbageTx, utxo)
        .left
        .map(_.toList.toVector.map(_.toString))

  private def evalWith(
      c: PlutusCase,
      evaluator: ScriptEvaluator[Id]
  ): Either[Vector[String], Either[ScriptVerdictUnavailable, ScriptResult]] =
    collect(c).map { pwcs =>
      var failure: Option[ScriptVerdictUnavailable] = None
      given ScriptEvaluator[Id] = evaluator
      given Raise[Id, ScriptVerdictUnavailable] = new Raise[Id, ScriptVerdictUnavailable]:
        def functor: cats.Functor[Id] = cats.Functor[Id]
        def raise[E2 <: ScriptVerdictUnavailable, A](e: E2): Id[A] =
          failure = Some(e)
          throw new RuntimeException("verdict unavailable")
      try Right(PlutusEvaluation.evalPlutusScripts[Id](pwcs))
      catch case _: RuntimeException if failure.isDefined => Left(failure.get)
    }

  private def integrityHash(c: PlutusCase, languages: Set[PlutusLanguage]): Option[Bytes] =
    if isConway(c) then
      given EraTxBody.conway.Level[TxLevel.Top] = EraTxBody.conway.top
      EraScriptIntegrity
        .mkScriptIntegrity[Conway, TxLevel.Top](conwayPp(c), c.conwayTx, languages)
        .map(EraScriptIntegrity.hashScriptIntegrity(_))
    else
      given EraTxBody.babbage.Level[TxLevel.Top] = EraTxBody.babbage.top
      EraScriptIntegrity
        .mkScriptIntegrity[Babbage, TxLevel.Top](babbagePp(c), c.babbageTx, languages)
        .map(EraScriptIntegrity.hashScriptIntegrity(_))

  cases.foreach { c =>
    test(s"${c.name} (${c.kind}): script data hash is the recomputed one") {
      val collected = collect(c).fold(es => fail(es.mkString("; ")), identity)
      val languages = collected.map(PlutusWithContext.evalRequest(_).language).toSet
      val bodyHash =
        if isConway(c) then
          given EraTxBody.conway.Level[TxLevel.Top] = EraTxBody.conway.top
          EraTxBody.conway.scriptIntegrityHash[TxLevel.Top](c.conwayTx.body)
        else
          given EraTxBody.babbage.Level[TxLevel.Top] = EraTxBody.babbage.top
          EraTxBody.babbage.scriptIntegrityHash[TxLevel.Top](c.babbageTx.body)
      assertEquals(integrityHash(c, languages), bodyHash)
    }

    test(s"${c.name} (${c.kind}): phase 2 agrees with is_valid = ${c.parts.isValid}") {
      evalWith(c, ScarabEvaluator.default) match
        case Right(Right(ScriptResult.Passes(passed))) =>
          assert(
            c.parts.isValid,
            s"all ${passed.size} scripts passed but the block says is_valid = false"
          )
        case Right(Right(ScriptResult.Fails(_, failures))) =>
          assert(!c.parts.isValid, failures.toString)
        case Right(Left(why)) => fail(why.reason.toString)
        case Left(es)         => fail(es.mkString("; "))
    }
  }

  test("with no budget every valid transaction fails phase 2 with OutOfBudget") {
    val starved: ScriptEvaluator[Id] =
      r => ScarabEvaluator.default.evaluate(r.copy(budget = ExUnits(0, 0)))
    cases.filter(_.parts.isValid).foreach { c =>
      evalWith(c, starved) match
        case Right(Right(ScriptResult.Fails(_, failures))) =>
          assert(failures.toList.forall(_.scriptFailureCause == EvalFailure.OutOfBudget))
        case other => fail(s"${c.name}: $other")
    }
  }

  test("the budget the redeemers declare covers what the machine spends") {
    cases.filter(_.parts.isValid).foreach { c =>
      val spent = collection.mutable.Buffer.empty[(ExUnits, ExUnits)]
      val recording: ScriptEvaluator[Id] = r =>
        val result = ScarabEvaluator.default.evaluate(r)
        spent += (result.spent -> r.budget)
        result
      evalWith(c, recording)
      spent.foreach { case (used, budget) =>
        assert(used.fits(budget), s"${c.name}: $used > $budget")
      }
    }
  }
