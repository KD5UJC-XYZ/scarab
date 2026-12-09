// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import cats.Id
import cats.mtl.Raise
import java.nio.file.Path
import xyz.kd5ujc.scarab.ledger.era.{
  AlonzoPlutusEvaluate,
  PParams,
  PlutusEvaluation,
  ScriptResult,
  ScriptVerdictUnavailable,
  UTxOs
}
import xyz.kd5ujc.scarab.ledger.era.babbage.{BabbagePParams, BabbageTx}
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTestKit.Cb.*
import xyz.kd5ujc.scarab.ledger.state.Babbage
import xyz.kd5ujc.scarab.plutus.*
import xyz.kd5ujc.scarab.protocol.StateLayout
import munit.FunSuite

/** Preprod transaction c70243bb (block 2,216,025, slot 59,426,521, epoch 141, Babbage): 158
  * redeemers, one per script-locked input, all of one Plutus V1 script. Phase 2 once evaluated the
  * redeemers by a recursion that was not in tail position (a dozen frames per redeemer); a follower
  * restarted from a snapshot just before this block, with the code still interpreted, ran out of
  * stack on it and exited (`docs/findings.md`).
  *
  * The tests run phase 2 on a thread whose stack (256 KiB) is far too small for such a recursion.
  */
class PreprodManyRedeemersSuite extends FunSuite:
  private val c = PlutusCase.load(Path.of("fixtures/preprod/plutus/tx-c70243bb.json"))
  private val babbage = c.babbageTx
  private val pp =
    PParams[Babbage](BabbagePParams.fromStored(c.params).fold(e => fail(e.toString), identity))

  private def evaluate(
      tx: BabbageTx,
      evaluator: ScriptEvaluator[Id],
      spent: Map[TxIn, TxOut] = c.spent
  ): ScriptResult =
    val utxo = UTxOs.fromStored[Babbage](spent ++ c.references).fold(e => fail(s"$e"), identity)
    val collected = AlonzoPlutusEvaluate
      .collectPlutusScriptsWithContext[Babbage](c.posix, pp, tx, utxo)
      .fold(e => fail(s"$e"), identity)
    given ScriptEvaluator[Id] = evaluator
    given Raise[Id, ScriptVerdictUnavailable] = new Raise[Id, ScriptVerdictUnavailable]:
      def functor: cats.Functor[Id] = cats.Functor[Id]
      def raise[E2 <: ScriptVerdictUnavailable, A](e: E2): Id[A] =
        fail(s"unavailable: $e")
    PlutusEvaluation.evalPlutusScripts[Id](collected)

  /** A reference redeemer map has unique pointers; widen the required input set with it. */
  private def manySpending(count: Int): (BabbageTx, Map[TxIn, TxOut]) =
    val input = babbage.body.spendInputs.headOption.getOrElse(fail("no original input"))
    val output = c.spent(input)
    val (_, (redeemerData, redeemerUnits)) =
      babbage.wits.redeemers.entries.headOption.getOrElse(fail("no original redeemer"))
    val inputs = Vector.tabulate(count)(i => TxIn(input.id, BigInt(i)))
    val bodyCbor = map(
      uint(0) -> arr(inputs.map(in => arr(bytes(in.id), uint(in.index)))*),
      uint(1) -> arr(output.raw),
      uint(2) -> uint(babbage.body.fee.value)
    )
    val witsMap = xyz.kd5ujc.scarab.codec.Cbor
      .decode(babbage.wits.raw)
      .toOption
      .flatMap(_.value match
        case xyz.kd5ujc.scarab.codec.Value.Map(kvs) => Some(kvs)
        case _                                      => None)
      .getOrElse(fail("witness map"))
    val redeemersBytes = arr(
      Vector.tabulate(count)(i =>
        arr(
          uint(0),
          uint(i),
          redeemerData.originalBytes,
          arr(uint(redeemerUnits.mem), uint(redeemerUnits.steps))
        )
      )*
    )
    val patchedWits = map(witsMap.map { (k, v) =>
      val key = k.value match
        case xyz.kd5ujc.scarab.codec.Value.UInt(n) => n
        case other                                 => fail(s"unexpected witness key: $other")
      uint(key) -> (if key == 5 then redeemersBytes else v.original)
    }*)
    val tx = BabbageTx
      .decode(
        Block.Transaction(bodyCbor, patchedWits, None, c.parts.isValid),
        StateLayout.Node11_1
      )
      .fold(e => fail(e.toString), identity)
    (tx, inputs.map(_ -> output).toMap)

  test("the recorded transaction has 158 redeemers and is valid on chain") {
    assert(c.parts.isValid)
    assertEquals(babbage.wits.redeemers.entries.size, 158)
  }

  test("phase 2 passes all 158 scripts of the recorded transaction on a 256 KiB stack") {
    PreprodDeepTx.onSmallStack(evaluate(babbage, ScarabEvaluator.default)) match
      case ScriptResult.Passes(passed) => assertEquals(passed.size, 158)
      case other                       => fail(s"not passed: $other")
  }

  test("the number of redeemers is not bounded by the stack: 20,000 on a 256 KiB stack") {
    val (many, spent) = manySpending(20000)
    val succeeding: ScriptEvaluator[Id] = _ => EvalResult.Success(ExUnits(0, 0), Vector.empty)
    PreprodDeepTx.onSmallStack(evaluate(many, succeeding, spent)) match
      case ScriptResult.Passes(passed) => assertEquals(passed.size, 20000)
      case other                       => fail(s"not passed: $other")
  }

  test(
    "every script is evaluated and the failed redeemer retained on a small stack"
  ) {
    val (many, spent) = manySpending(20000)
    var calls = 0
    val failingAt: ScriptEvaluator[Id] = _ =>
      calls += 1
      if calls == 15000 then
        EvalResult.Failure(EvalFailure.OutOfBudget, ExUnits(0, 0), Vector.empty)
      else EvalResult.Success(ExUnits(0, 0), Vector.empty)
    val outcome = PreprodDeepTx.onSmallStack(evaluate(many, failingAt, spent))
    outcome match
      case ScriptResult.Fails(passed, failures) =>
        assertEquals(passed.size + failures.size, 20000)
        assertEquals(failures.length, 1)
        assertEquals(failures.head.scriptFailureCause, EvalFailure.OutOfBudget)
      case other => fail(s"not a script failure: $other")
    assertEquals(calls, 20000)
  }
