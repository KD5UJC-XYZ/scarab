// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.plutus.scalus

import munit.FunSuite
import scalus.cardano.ledger.{Language as ScalusLanguage, MajorProtocolVersion}
import scalus.uplc.{Constant, Program, Term}
import scalus.uplc.eval.PlutusVM
import xyz.kd5ujc.scarab.plutus.PlutusLanguage
import xyz.kd5ujc.scarab.uplc.PlutusRelease

/** Smoke tests verifying `plutus-scalus` resolves and runs Scalus cleanly on Scala 3.9 and maps
  * Scarab's languages and release eligibility accurately on both the 1.5.0 release lane and the
  * 1.5.0+ snapshot lane (ADR 0027, amendment of 2026-12-14).
  */
final class ScalusModuleSuite extends FunSuite:

  test("language mapping covers every PlutusLanguage and evaluates V4 as V3") {
    assertEquals(ScalusSupport.languageOf(PlutusLanguage.V1), ScalusLanguage.PlutusV1)
    assertEquals(ScalusSupport.languageOf(PlutusLanguage.V2), ScalusLanguage.PlutusV2)
    assertEquals(ScalusSupport.languageOf(PlutusLanguage.V3), ScalusLanguage.PlutusV3)
    assertEquals(ScalusSupport.languageOf(PlutusLanguage.V4), ScalusLanguage.PlutusV3)
  }

  test("artifact eligibility matches resolved BuiltinSemanticsVariant capability") {
    assertEquals(
      ScalusSupport.eligibilityFor(PlutusRelease.Plutus1_71),
      ScalusSupport.Eligibility.EvaluationOnly
    )
    assertEquals(
      ScalusSupport.eligibilityFor(PlutusRelease.Plutus1_72),
      ScalusSupport.Eligibility.EvaluationOnly
    )
    val expected173 =
      if ScalusSupport.supportsPlutus1_73 then ScalusSupport.Eligibility.EvaluationOnly
      else ScalusSupport.Eligibility.Unsupported
    assertEquals(ScalusSupport.eligibilityFor(PlutusRelease.Plutus1_73), expected173)
  }

  test("resolved Scalus PlutusVM evaluates a trivial unit program on Scala 3.9") {
    val vm = PlutusVM.makePlutusV3VM(MajorProtocolVersion.plominPV)
    val program = Program((1, 1, 0), Term.Const(Constant.Unit)).deBruijnedProgram
    val result = vm.evaluateScriptDebug(program)
    assert(result.isSuccess, s"expected unit program to succeed, got: $result")
  }
