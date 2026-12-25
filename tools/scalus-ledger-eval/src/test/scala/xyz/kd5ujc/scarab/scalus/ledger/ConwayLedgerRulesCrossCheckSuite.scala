// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.scalus.ledger

import io.circe.Json
import io.circe.syntax.*
import munit.FunSuite
import xyz.kd5ujc.scarab.ledger.LedgerRulesSuite
import xyz.kd5ujc.scarab.plutus.scalus.ScalusNativeCrypto

/** Three-way Conway `ledger-rules` cross-check on Amaru / NDC fixture cases: compares Scarab's
  * Conway rules (`LedgerRulesRun`), Scalus's `CardanoMutator.transitAll`, and the expected Haskell
  * ledger outcome.
  */
final class ConwayLedgerRulesCrossCheckSuite extends FunSuite:
  import ConwayLedgerRulesCrossCheckMain.{Outcome, compareOne}

  override def beforeAll(): Unit =
    super.beforeAll()
    ScalusNativeCrypto.ensureVerified().fold(e => fail(e.message), _ => ())

  private def withState(state: Json): Json =
    LedgerRulesSuite.SimpleTransfer.mapObject(_.add("initial_state", state))

  private def withParams(overrides: (String, Json)*): Json =
    LedgerRulesSuite.SimpleTransfer.mapObject(
      _.add(
        "protocol_parameters",
        Json.obj(
          "$ref" -> LedgerRulesSuite.ParamsRef.asJson,
          "$override" -> Json.obj(overrides*)
        )
      )
    )

  private def withExpected(fixture: Json, predicate: String): Json =
    fixture.mapObject(_.add("expected", Json.obj("predicate" -> predicate.asJson)))

  test("three-way agreement on Conway simple transfer (Pass)") {
    val res = compareOne(
      "00036",
      "00036-simple-transfer.json",
      LedgerRulesSuite.SimpleTransfer.noSpaces,
      LedgerRulesSuite.Documents.get
    )
    assertEquals(res.scarabResult, Some("pass"))
    assertEquals(res.scalusOutcome, Outcome.Accepted)
    assert(res.scarabMatchesExpected)
    assert(res.scalusMatchesExpected)
  }

  test("three-way agreement on BadInputsUTxO when UTxO set is empty") {
    val fixture = withExpected(withState(Json.obj("utxo" -> Json.arr())), "BadInputsUTxO")
    val res = compareOne(
      "00037",
      "00037-bad-inputs.json",
      fixture.noSpaces,
      LedgerRulesSuite.Documents.get
    )
    assertEquals(res.scarabResult, Some("BadInputsUTxO"))
    res.scalusOutcome match
      case Outcome.Refused(names) =>
        assert(names.contains("BadInputsUTxO"), s"Scalus predicates: $names")
      case other => fail(s"expected Scalus refusal with BadInputsUTxO, got $other")
  }

  test("three-way agreement on MaxTxSizeUTxO when max_transaction_size is exceeded") {
    val fixture = withExpected(withParams("max_transaction_size" -> 100.asJson), "MaxTxSizeUTxO")
    val res = compareOne(
      "00038",
      "00038-max-tx-size.json",
      fixture.noSpaces,
      LedgerRulesSuite.Documents.get
    )
    assertEquals(res.scarabResult, Some("MaxTxSizeUTxO"))
    res.scalusOutcome match
      case Outcome.Refused(names) =>
        assert(names.contains("MaxTxSizeUTxO"), s"Scalus predicates: $names")
      case other => fail(s"expected Scalus refusal with MaxTxSizeUTxO, got $other")
  }

  test("three-way agreement on FeeTooSmallUTxO when min_fee_constant exceeds paid fee") {
    val fixture =
      withExpected(withParams("min_fee_constant" -> 5_000_000.asJson), "FeeTooSmallUTxO")
    val res = compareOne(
      "00039",
      "00039-fee-too-small.json",
      fixture.noSpaces,
      LedgerRulesSuite.Documents.get
    )
    assertEquals(res.scarabResult, Some("FeeTooSmallUTxO"))
    res.scalusOutcome match
      case Outcome.Refused(names) =>
        assert(names.contains("FeeTooSmallUTxO"), s"Scalus predicates: $names")
      case other => fail(s"expected Scalus refusal with FeeTooSmallUTxO, got $other")
  }

  test(
    "Borer.Error.General distinguishes structural IllegalArgumentException from runtime defects"
  ) {
    val pos =
      io.bullet.borer.Input.Position(io.bullet.borer.Input.fromByteArray(Array.emptyByteArray), 0L)
    val structural = new io.bullet.borer.Borer.Error.General(
      pos,
      new IllegalArgumentException("requirement failed: Empty list found, expected non-empty")
    )
    ScalusLedgerBridge.classifyTxDecodeError(structural) match
      case EvalProblem.DecodeFailure("ScalusTransaction", msg) =>
        assert(msg.contains("Empty list found"), msg)
      case other => fail(s"expected DecodeFailure for structural IAE, got $other")

    val npe = new NullPointerException("decoder bug")
    val wrappedDefect = new io.bullet.borer.Borer.Error.General(pos, npe)
    ScalusLedgerBridge.classifyTxDecodeError(wrappedDefect) match
      case EvalProblem.ExecutionError("ScalusTransaction.fromCbor", cause) =>
        assertEquals(cause, npe)
      case other => fail(s"expected ExecutionError for wrapped NPE, got $other")
  }
