// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.plutus.scalus

import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicReference
import munit.FunSuite
import xyz.kd5ujc.scarab.plutus.{
  BackendFailure,
  EvalFailure,
  EvalRequest,
  EvalResult,
  ExUnits,
  FlatProgram,
  PlutusBoundaryCorpus,
  PlutusData,
  PlutusLanguage
}
import xyz.kd5ujc.scarab.plutus.FlatProgram.*
import xyz.kd5ujc.scarab.uplc.PlutusRelease

/** Cooperative interruptibility and uninterrupted parity tests for
  * [[ScalusEvaluator.interruptible]]. Uses deterministic `CountDownLatch` handshakes rather than
  * sleeps (TST-2, TST-5).
  */
final class ScalusInterruptibleSuite extends FunSuite:
  private given PlutusRelease = PlutusRelease.Plutus1_71

  // Omega combinator: (\x -> x x) (\x -> x x), applied inside a 1-arg V3 script wrapper
  private val omegaScript =
    val selfApp = Lam(Ap(Var(1), Var(1)))
    FlatProgram.script((1, 1, 0), Lam(Ap(selfApp, selfApp)))

  private def v3Request(script: xyz.kd5ujc.scarab.codec.Bytes, budget: ExUnits): EvalRequest =
    EvalRequest(
      PlutusLanguage.V3,
      11,
      script,
      Vector(PlutusData.unit),
      PlutusBoundaryCorpus.costModel(PlutusLanguage.V3, 11),
      budget
    )

  test("pre-interrupted worker thread stops immediately with BackendFailure.Interrupted") {
    val req = v3Request(omegaScript, PlutusBoundaryCorpus.budget)
    val outcome = new AtomicReference[EvalResult]()
    val worker = new Thread(() => {
      Thread.currentThread().interrupt()
      outcome.set(ScalusEvaluator.interruptible.evaluate(req))
    })
    worker.start()
    worker.join(10_000L)
    assert(!worker.isAlive, "worker thread did not terminate")
    assertEquals(
      outcome.get(),
      EvalResult.Failure(
        EvalFailure.Unsupported(BackendFailure.Interrupted),
        ExUnits.zero,
        Vector.empty
      )
    )
  }

  test("looping script interrupted mid-evaluation terminates with BackendFailure.Interrupted") {
    // Huge budget so the script loops long enough for the coordinator thread to interrupt it
    // once `rawEval` signals entry via the latch.
    val entered = new CountDownLatch(1)
    val hugeBudget = ExUnits(Long.MaxValue / 4, Long.MaxValue / 4)
    val req = v3Request(omegaScript, hugeBudget)
    val interpreter = ScalusEvaluator.injected(eval = (vm, prog, spender, logger) => {
      entered.countDown()
      val _ = vm.evaluateScript(prog, spender, logger)
    })
    val outcome = new AtomicReference[EvalResult]()
    val worker =
      new Thread(() => outcome.set(ScalusEvaluator.interruptible(interpreter).evaluate(req)))
    worker.start()
    assert(entered.await(10L, TimeUnit.SECONDS), "worker never entered CEK evaluation")
    worker.interrupt()
    worker.join(10_000L)
    assert(!worker.isAlive, "interrupted CEK worker failed to stop cooperatively")
    assertEquals(
      outcome.get(),
      EvalResult.Failure(
        EvalFailure.Unsupported(BackendFailure.Interrupted),
        ExUnits.zero,
        Vector.empty
      )
    )
  }

  test("uninterrupted evaluation matches ScalusEvaluator.default in verdict, budget, and logs") {
    val okReq = v3Request(FlatProgram.script((1, 1, 0), Lam(unit)), PlutusBoundaryCorpus.budget)
    val errReq = v3Request(FlatProgram.script((1, 1, 0), Lam(Error)), PlutusBoundaryCorpus.budget)
    val oobReq = v3Request(omegaScript, ExUnits(50_000, 50_000_000))
    for req <- List(okReq, errReq, oobReq) do
      assertEquals(
        ScalusEvaluator.interruptible.evaluate(req),
        ScalusEvaluator.default.evaluate(req)
      )
  }
