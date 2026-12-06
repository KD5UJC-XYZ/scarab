// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.Id
import cats.effect.IO
import cats.effect.kernel.testkit.TestContext
import cats.effect.unsafe.IORuntime
import cats.syntax.all.*
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.*
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{TestLedger, Verdicts}
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayScriptedBlocks
import xyz.kd5ujc.scarab.ledger.era.rules.ConwayBlockRun
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.plutus.ScriptEvaluator

/** The node's bounded workers for the scripts of a block's body program ([[ParallelPlutus]], ADR
  * 0018), on Conway's era run of blocks of one and three script transactions. A body past the
  * block's units, never prepared at any number of workers, is `ConwayBbodySuite` 's (the flat
  * body's own such check went with it, #85).
  */
class ParallelPlutusSuite extends FailsOnUncaught:
  /** How long a test latch may wait. Generous on purpose: the suite failed once on CI with the old
    * 10 s budget, where both the waiter and a worker timed out in a row (20.1 s of lateness with no
    * scheduling defect to point at). A real stall still fails the suite, naming the side that timed
    * out; this remains a bounded scheduling guard, not a performance assertion.
    */
  private val WaitSeconds = 60

  override def munitIOTimeout: Duration = 2.minutes
  private def workers(n: Int) = ParallelPlutus.Workers.from(n).fold(e => fail(e.toString), identity)

  /** Conway blocks of one and of three script transactions ([[ConwayScriptedBlocks]]). */
  private lazy val one = ConwayScriptedBlocks.honest(1, 2)
  private lazy val three = ConwayScriptedBlocks.honest(3, 2)

  /** Conway's era run on the block of `n` (one or three) script transactions, its scripts run by
    * `evaluator` and its signatures checked by `verdicts`, under the parameters `pp`.
    */
  private def body(
      evaluator: ScriptEvaluator[Id],
      n: Int = 3,
      verdicts: Verdicts = Verdicts.Direct,
      pp: xyz.kd5ujc.scarab.ledger.era.PParams[xyz.kd5ujc.scarab.ledger.state.Conway] =
        ConwayScriptedBlocks.params
  ): ConwayBlockRun.Body =
    (if n == 1 then one else three).programWith(evaluator, verdicts = verdicts, pp = pp)

  test("independent machines overlap within one node-wide bound across block callers") {
    val active = new AtomicInteger()
    val maximum = new AtomicInteger()
    val entered = new CountDownLatch(2)
    val release = new CountDownLatch(1)
    val evaluator: ScriptEvaluator[Id] = request =>
      val count = active.incrementAndGet()
      maximum.accumulateAndGet(count, math.max)
      entered.countDown()
      try
        val releaseReady = release.await(WaitSeconds, TimeUnit.SECONDS)
        assert(
          releaseReady,
          "the release latch was not counted down: the test's own waiter timed out first"
        )
        TestLedger.scripted(true).evaluate(request)
      finally { val _ = active.decrementAndGet() }
    // prepared, below the declared work the node prepares above too (#85)
    val prepared = AlwaysPrepared(body(evaluator))
    for
      service <- ParallelPlutus.create[IO](workers(2))
      _ <- cats.effect.Resource
        .make((service(prepared), service(prepared), service(prepared)).parTupled.start)(fiber =>
          IO(release.countDown()) *> fiber.cancel
        )
        .use { result =>
          for
            _ <- IO.blocking {
              val enteredReady = entered.await(WaitSeconds, TimeUnit.SECONDS)
              assert(
                enteredReady,
                s"${entered.getCount.toInt} of 2 workers did not enter the evaluator within $WaitSeconds s"
              )
            }
            // the entered latch already implies both workers incremented `active` before counting down
            _ <- IO(assertEquals(active.get(), 2))
            _ <- IO(release.countDown())
            values <- result.joinWithNever
            _ <- IO {
              assertEquals(values._1, body(TestLedger.scripted(true)).serial)
              assertEquals(values._1, values._2)
              assertEquals(values._1, values._3)
              assertEquals(maximum.get(), 2)
              assertEquals(active.get(), 0)
            }
          yield ()
        }
    yield ()
  }

  test("serial fast paths also obey the same bound across block callers") {
    val active = new AtomicInteger()
    val maximum = new AtomicInteger()
    val entered = new CountDownLatch(2)
    val release = new CountDownLatch(1)
    val evaluator: ScriptEvaluator[Id] = request =>
      val count = active.incrementAndGet()
      maximum.accumulateAndGet(count, math.max)
      entered.countDown()
      try
        val releaseReady = release.await(WaitSeconds, TimeUnit.SECONDS)
        assert(
          releaseReady,
          "the release latch was not counted down: the test's own waiter timed out first"
        )
        TestLedger.scripted(true).evaluate(request)
      finally { val _ = active.decrementAndGet() }
    val program = body(evaluator, 1)
    for
      service <- ParallelPlutus.create[IO](workers(2))
      _ <- cats.effect.Resource
        .make((service(program), service(program), service(program)).parTupled.start)(fiber =>
          IO(release.countDown()) *> fiber.cancel
        )
        .use { result =>
          for
            _ <- IO.blocking {
              val enteredReady = entered.await(WaitSeconds, TimeUnit.SECONDS)
              assert(
                enteredReady,
                s"${entered.getCount.toInt} of 2 workers did not enter the evaluator within $WaitSeconds s"
              )
            }
            // the entered latch already implies both workers incremented `active` before counting down
            _ <- IO(assertEquals(active.get(), 2))
            _ <- IO(release.countDown())
            values <- result.joinWithNever
            _ <- IO {
              assertEquals(
                values._1,
                body(TestLedger.scripted(true), 1).serial
              )
              assertEquals(values._1, values._2)
              assertEquals(values._1, values._3)
              assertEquals(maximum.get(), 2)
              assertEquals(active.get(), 0)
            }
          yield ()
        }
    yield ()
  }

  for serial <- List(false, true)
  do
    test(s"cancellation retains permits until blocking work ends (serial=$serial)") {
      IO {
        // Compute can run to quiescence while blocking VM work is held in its own queue.
        // Thus cancellation and the contender really run before the first machines may finish.
        val compute = TestContext()
        val blocking = TestContext()
        val submitted = new AtomicInteger()
        val blockingPool = new ExecutionContext:
          def execute(task: Runnable): Unit =
            submitted.incrementAndGet()
            blocking.execute(task)
          def reportFailure(cause: Throwable): Unit = compute.reportFailure(cause)
        val runtime = IORuntime
          .builder()
          .setCompute(compute, () => ())
          .setBlocking(blockingPool, () => ())
          .setFailureReporter(compute.reportFailure)
          .build()
        def completed[A](result: Future[A]): A = result.value match
          case Some(Success(value)) => value
          case Some(Failure(cause)) => fail("controlled fiber failed", cause)
          case None                 => fail("controlled fiber did not complete")
        def finish(): Unit =
          while compute.state.tasks.nonEmpty || blocking.state.tasks.nonEmpty do
            blocking.tickAll()
            compute.tickAll()
        val fixture = body(TestLedger.scripted(true), if serial then 1 else 3)
        // prepared, below the declared work the node prepares above too (#85), but for one tx
        val program = if serial then fixture else AlwaysPrepared(fixture)
        try
          val setup = (for
            service <- ParallelPlutus.create[IO](workers(2))
            first <- Vector.fill(if serial then 2 else 1)(service(program)).parSequence.start
          yield (service, first)).unsafeToFuture()(using runtime)
          compute.tickAll()
          val (service, first) = completed(setup)
          assertEquals(submitted.get(), 2, "the original work must hold both permits")
          val cancelled = first.cancel.unsafeToFuture()(using runtime)
          compute.tickAll()
          val contender = service(program).unsafeToFuture()(using runtime)
          compute.tickAll()
          assertEquals(
            submitted.get(),
            2,
            "cancellation released a permit while its original blocking work was still pending"
          )
          assert(!cancelled.isCompleted, "cancellation must join the original blocking work")
          assert(!contender.isCompleted, "the competing caller must still be waiting")
          finish()
          completed(cancelled)
          assertEquals(completed(contender), program.serial)
          assertEquals(compute.state.lastReportedFailure, None)
          assertEquals(blocking.state.lastReportedFailure, None)
        finally
          finish()
          runtime.shutdown()
      }
    }

  test("one worker follows the exact serial path and backend defects reach the owner") {
    val defect = new IllegalArgumentException("raw machine defect")
    val evaluator: ScriptEvaluator[Id] = _ => throw defect
    for
      serial <- ParallelPlutus.create[IO](workers(1))
      parallel <- ParallelPlutus.create[IO](workers(2))
      a <- serial(body(evaluator)).attempt
      b <- parallel(AlwaysPrepared(body(evaluator))).attempt
      _ <- IO { assert(a.left.exists(_ eq defect)); assert(b.left.exists(_ eq defect)) }
    yield ()
  }

  // the era's LEDGERS goes on past a transaction's refusal to the later ones (as the reference's
  // rules do), so the serial run reaches the later defect as well: the plan lands it after the
  // refusal, never the refusal alone (the flat body stopped at the first refusal, #85)
  test("an earlier script refusal does not hide a later captured preparation defect") {
    val defect = new IllegalStateException("later phase-1 defect")
    val verdicts = new Verdicts:
      export Verdicts.Direct.{opCert, praosVrf, tpraosVrf, keyHash, takePrepared}
      def witness(
          key: Bytes,
          signature: Bytes,
          message: Bytes
      ): Either[xyz.kd5ujc.scarab.ledger.ProviderDefect, Boolean] =
        if message == three.ids(1) then throw defect
        else Verdicts.Direct.witness(key, signature, message)
    val failing: ScriptEvaluator[Id] = _ =>
      xyz.kd5ujc.scarab.plutus.EvalResult.Failure(
        xyz.kd5ujc.scarab.plutus.EvalFailure.OutOfBudget,
        xyz.kd5ujc.scarab.plutus.ExUnits.zero,
        Vector.empty
      )
    val refused = body(failing, verdicts = verdicts)
    val defective = body(TestLedger.scripted(true), verdicts = verdicts)
    for
      service <- ParallelPlutus.create[IO](workers(2))
      // prepared, below the declared work the node prepares above too (#85)
      actual <- service(AlwaysPrepared(refused)).attempt
      reached <- service(AlwaysPrepared(defective)).attempt
      _ <- IO {
        assert(intercept[IllegalStateException](refused.serial) eq defect)
        assert(actual.left.exists(_ eq defect), s"$actual")
        assert(reached.left.exists(_ eq defect), s"$reached")
      }
    yield ()
  }

  test("a transient preparation defect is retained even when a serial retry would succeed") {
    val defect = new IllegalStateException("transient phase-1 defect")
    val first = new java.util.concurrent.atomic.AtomicBoolean(true)
    val verdicts = new Verdicts:
      export Verdicts.Direct.{opCert, praosVrf, tpraosVrf, keyHash, takePrepared}
      def witness(
          key: Bytes,
          signature: Bytes,
          message: Bytes
      ): Either[xyz.kd5ujc.scarab.ledger.ProviderDefect, Boolean] =
        if message == three.ids(1) && first.compareAndSet(true, false) then throw defect
        else Verdicts.Direct.witness(key, signature, message)
    val program = body(TestLedger.scripted(true), verdicts = verdicts)
    for
      service <- ParallelPlutus.create[IO](workers(2))
      // prepared, below the declared work the node prepares above too (#85)
      result <- service(AlwaysPrepared(program)).attempt
      _ <- IO {
        assert(result.left.exists(_ eq defect))
        assert(program.serial.exists(_.isRight), s"${program.serial}")
      }
    yield ()
  }
