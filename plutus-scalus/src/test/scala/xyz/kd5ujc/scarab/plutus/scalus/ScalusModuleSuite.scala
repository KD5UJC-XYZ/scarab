// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.plutus.scalus

import scalus.cardano.ledger.{Language as ScalusLanguage, MajorProtocolVersion}
import scalus.uplc.{Constant, Program, Term}
import scalus.uplc.eval.{CountingBudgetSpender, MachineParams, NoLogger, PlutusVM}
import xyz.kd5ujc.scarab.plutus.PlutusLanguage
import xyz.kd5ujc.scarab.uplc.PlutusRelease

/** Smoke checks for the `plutus-scalus` module skeleton (ADR 0027, amendment of 2026-12-14):
  * verifies Scala 3.9 TASTy interop with the resolved `org.scalus:scalus_3` artifact and the
  * release-aware eligibility table.
  */
final class ScalusModuleSuite extends munit.FunSuite:

  test("language mapping covers every PlutusLanguage and evaluates V4 as V3"):
    assertEquals(ScalusSupport.language(PlutusLanguage.V1), ScalusLanguage.PlutusV1)
    assertEquals(ScalusSupport.language(PlutusLanguage.V2), ScalusLanguage.PlutusV2)
    assertEquals(ScalusSupport.language(PlutusLanguage.V3), ScalusLanguage.PlutusV3)
    assertEquals(ScalusSupport.language(PlutusLanguage.V4), ScalusLanguage.PlutusV3)

  test("Scalus 1.5.0 eligibility keeps 1.71/1.72 evaluation-only and 1.73 unsupported"):
    assertEquals(
      ScalusSupport.release1_5_0Eligibility(PlutusRelease.Plutus1_71),
      ScalusSupport.Eligibility.EvaluationOnly
    )
    assertEquals(
      ScalusSupport.release1_5_0Eligibility(PlutusRelease.Plutus1_72),
      ScalusSupport.Eligibility.EvaluationOnly
    )
    assertEquals(
      ScalusSupport.release1_5_0Eligibility(PlutusRelease.Plutus1_73),
      ScalusSupport.Eligibility.Unsupported
    )

  test("resolved Scalus PlutusVM evaluates a trivial unit program on Scala 3.9"):
    val vm = PlutusVM.makePlutusV3VM(MachineParams.defaultPlutusV3Params, MajorProtocolVersion(11))
    val program = Program((1, 1, 0), Term.Const(Constant.Unit)).deBruijnedProgram
    val spender = CountingBudgetSpender()
    val result = vm.evaluateScript(program, spender, NoLogger)
    assertEquals(result, Term.Const(Constant.Unit))
    assert(spender.getSpentBudget.steps > 0L)
    assert(spender.getSpentBudget.memory > 0L)
