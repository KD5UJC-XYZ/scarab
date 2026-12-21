// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

import cats.effect.{Deferred, IO, Outcome, Ref}
import cats.effect.testkit.TestControl
import cats.mtl.Raise
import cats.syntax.all.*
import monocle.Lens
import scala.concurrent.duration.Duration
import xyz.kd5ujc.scarab.consensus.leios.fetch.MonotonicTime
import xyz.kd5ujc.scarab.network.FailsOnUncaught

import OwnershipSuite.{Fault, Startup, caught, done}
import ReceiptTasks.ReceiptState

/** The cases of ouroboros-consensus ee9649b0
  * `ouroboros-consensus-diffusion/test/consensus-test/Test/Consensus/Leios/LeiosFetch/LocalReuse.hs`
  * that use the receipt tasks alone (`testReceiptDrain`, `testReceiptAbort`,
  * `testFailureDuringDrain`, `testProducerAbort`, lines 76-176), run whole on [[ReceiptTasks]] over
  * a [[Shared]] state of its own. A wait the reference checks with `poll` is seen here with
  * `TestControl` 's `tick`.
  */
class ReceiptTasksSuite extends FailsOnUncaught:
  import ReceiptTasksSuite.*

  test("normal drain joins late accepted callbacks") {
    for
      tasks <- receipts
      entered <- Deferred[IO, Unit]
      accepted <- Deferred[IO, Unit]
      durable <- Deferred[IO, Unit]
      callback <- Ref[IO].of(false)
      transferred <- Deferred[IO, Option[Unit]]
      producer <- TestControl.execute(
        tasks.withReceiptSubmission(
          entered.complete(()) >> accepted.get >>
            tasks
              .withReceiptTransfer(state => (state, Readiness.Notice.Quiet))(
                tasks.forkReceipt(durable.get >> callback.set(true))
              )
              .flatMap(transferred.complete)
              .void
        )
      )
      _ <- producer.tick >> entered.get
      scope <- TestControl.execute(caught[Fault, Unit](tasks.withReceiptTasks(IO.unit)))
      _ <- scope.tick
      closing <- tasks.closing
      producing <- scope.results
      _ <- accepted.complete(())
      _ <- producer.tick >> scope.tick
      produced <- producer.results
      receipting <- scope.results
      _ <- durable.complete(())
      // The receipt runs where its producer forked it; the scope joins it.
      _ <- producer.tick >> scope.tick
      ended <- scope.results
      called <- callback.get
      handed <- transferred.get
      late <- tasks.withReceiptSubmissionResult(IO.unit)
    yield
      assert(closing, "the drain did not close admission")
      assertEquals(producing, None, "drain ignored an admitted producer")
      assertEquals(produced, done(()))
      assertEquals(receipting, None, "drain ignored an accepted receipt")
      assertEquals(ended, done(().asRight[Fault]))
      assert(called, "the receipt did not run")
      assertEquals(handed, Some(()))
      assertEquals(late, None, "submission admitted after shutdown")
  }

  test("abort cancels and joins accepted callbacks") {
    for
      tasks <- receipts
      entered <- Deferred[IO, Unit]
      finished <- Ref[IO].of(false)
      result <- caught[Fault, Unit](
        tasks.withReceiptTasks(
          tasks.withReceiptSubmission(
            tasks.forkReceipt(
              (entered.complete(()) >> IO.never[Unit]).guarantee(finished.set(true))
            )
          ) >> entered.get >> IO.raiseError(Startup)
        )
      ).attempt
      ran <- finished.get
      closing <- tasks.closing
    yield
      assertEquals(result, Left(Startup), "node failure disappeared")
      assert(ran, "the receipt was not cancelled and joined")
      assert(closing)
  }

  test("failure during normal drain is supervised") {
    for
      tasks <- receipts
      release <- Deferred[IO, Unit]
      entered <- Deferred[IO, Unit]
      finished <- Ref[IO].of(false)
      scope <- caught[Fault, Unit](
        tasks.withReceiptTasks(
          tasks.withReceiptSubmission(
            tasks.forkReceipt(
              (entered.complete(()) >> release.get >> Raise[IO, Fault].raise[Fault, Unit](
                Fault.Worker
              )).guarantee(finished.set(true))
            )
          )
        )
      ).start
      _ <- entered.get
      _ <- tasks.shared.await[Unit, Unit](state =>
        Option.when(tasks.workers.closingIn(state))((state, (), Readiness.Notice.Quiet))
      )(IO.pure)
      _ <- release.complete(())
      outcome <- scope.joinWithNever
      ran <- finished.get
    yield
      assertEquals(outcome, Left(Fault.Worker), "normal drain ignored an accepted write failure")
      assert(ran)
  }

  test("abort quiesces pre-acceptance producers") {
    for
      tasks <- receipts
      entered <- Deferred[IO, Unit]
      finished <- Ref[IO].of(false)
      producer <- tasks
        .withReceiptSubmission(
          (entered.complete(()) >> IO.never[Unit]).guarantee(finished.set(true))
        )
        .start
      result <- caught[Fault, Unit](
        tasks.withReceiptTasks(entered.get >> IO.raiseError(Startup))
      ).attempt
      ran <- finished.get
      stopped <- producer.join
    yield
      assertEquals(result, Left(Startup), "node failure disappeared")
      assert(ran, "the producer was not stopped")
      assertEquals(
        stopped,
        Outcome.canceled[IO, Throwable, Unit],
        "blocked submission was not interrupted"
      )
  }

  // `withReceiptTransfer` (`ReceiptTasks.hs:85-99` at ee9649b0): the fault and the release of the
  // accepted claim are one transaction, whose notice is published.
  test("a failure while the transfer installs its owner releases the accepted claim in its step") {
    for
      tasks <- receipts
      transferred <- tasks.withReceiptTransfer(state => (state, Readiness.Notice.Notify))(
        Raise[IO, Fault].raise[Fault, Unit](Fault.Worker)
      )
      signalled <- tasks.shared.readiness.waitForWakeup(Some(MonotonicTime.of(Duration.Zero)))
      state <- tasks.shared.get
    yield
      assertEquals(transferred, None)
      assertEquals(state.failure, Some(Fault.Worker))
      assertEquals(state.phase, ReceiptTasks.Phase.Closing)
      assertEquals(signalled, Readiness.WakeReason.Signalled, "the release's notice was lost")
  }

  // `recordFailure` (`ReceiptTasks.hs:101-104` at ee9649b0): the first failure is kept, and one
  // recorded while aborting is dropped. Not a case of the reference's suites.
  test("the first failure is kept, and none is recorded while aborting") {
    for tasks <- receipts
    yield
      val first = Fault.Defect(new Exception("first"))
      val twice =
        tasks.recordFailureIn(tasks.recordFailureIn(ReceiptState.empty, first), Fault.Worker)
      val aborting = ReceiptState.empty[IO, Fault].copy(phase = ReceiptTasks.Phase.Aborting)
      assertEquals(twice.failure, Some(first))
      assertEquals(twice.phase, ReceiptTasks.Phase.Closing)
      assert(
        tasks.recordFailureIn(aborting, Fault.Worker) eq aborting,
        "an aborting scope recorded"
      )
  }

object ReceiptTasksSuite:
  final case class Alone(
      shared: Shared[IO, ReceiptState[IO, Fault]],
      workers: ReceiptTasks[IO, ReceiptState[IO, Fault], Fault]
  ):
    export workers.*

  def receipts: IO[Alone] =
    for
      readiness <- Readiness.create[IO]
      shared <- Shared.create(ReceiptState.empty[IO, Fault], readiness)
    yield Alone(
      shared,
      ReceiptTasks(
        shared,
        Lens[ReceiptState[IO, Fault], ReceiptState[IO, Fault]](identity)(r => _ => r),
        Fault.Defect(_)
      )
    )
