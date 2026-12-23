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

import OwnershipSuite.{EveryStep, Fault, Startup, caught, done, faults, seedOf}
import Masked.Stopped
import ReceiptTasks.{Producer, ReceiptState}

/** The cases of ouroboros-consensus ee9649b0
  * `ouroboros-consensus-diffusion/test/consensus-test/Test/Consensus/Leios/LeiosFetch/LocalReuse.hs`
  * that use the receipt tasks alone (`testReceiptDrain`, `testReceiptAbort`,
  * `testFailureDuringDrain`, `testProducerAbort`, lines 76-176), run whole on [[ReceiptTasks]] over
  * a [[Shared]] state of its own, and the receipt tasks' part of `failedReceiptTransfer`
  * (`Wire.hs:379-450`). A wait the reference checks with `poll` is seen here with `TestControl` 's
  * `tick`; a blocking wait of a producer, an STM `retry` or `readTMVar` there, is one its
  * [[Producer]] runs.
  */
class ReceiptTasksSuite extends FailsOnUncaught:
  import ReceiptTasksSuite.*

  test("normal drain joins late accepted callbacks") {
    for
      office <- office
      tasks = office.tasks
      entered <- Deferred[IO, Unit]
      accepted <- Deferred[IO, Unit]
      durable <- Deferred[IO, Unit]
      callback <- Ref[IO].of(false)
      transferred <- Deferred[IO, Option[Unit]]
      producer <- TestControl.execute(
        stoppable(
          tasks.submitting(
            entered.complete(()) >> blocking(accepted.get) >>
              tasks
                .withReceiptTransfer(keep)(tasks.forkReceipt(durable.get >> callback.set(true)))
                .flatMap(transferred.complete)
                .void
          )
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
      late <- stoppable(tasks.submittingResult(IO.unit))
    yield
      assert(closing, "the drain did not close admission")
      assertEquals(producing, None, "drain ignored an admitted producer")
      assertEquals(produced, done(().asRight[Stopped]))
      assertEquals(receipting, None, "drain ignored an accepted receipt")
      assertEquals(ended, done(().asRight[Fault]))
      assert(called, "the receipt did not run")
      assertEquals(handed, Some(()))
      assertEquals(late, Right(None), "submission admitted after shutdown")
  }

  test("abort cancels and joins accepted callbacks") {
    for
      office <- office
      tasks = office.tasks
      entered <- Deferred[IO, Unit]
      finished <- Ref[IO].of(false)
      result <- caught[Fault, Unit](
        stoppable(
          tasks.withReceiptTasks(
            tasks.submitting(
              tasks.forkReceipt(
                (entered.complete(()) >> IO.never[Unit]).guarantee(finished.set(true))
              )
            ) >> entered.get >> IO.raiseError(Startup)
          )
        ).void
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
      office <- office
      tasks = office.tasks
      release <- Deferred[IO, Unit]
      entered <- Deferred[IO, Unit]
      finished <- Ref[IO].of(false)
      scope <- caught[Fault, Either[Stopped, Unit]](
        stoppable(
          tasks.withReceiptTasks(
            tasks.submitting(
              tasks.forkReceipt(
                (entered.complete(()) >> release.get >> Raise[IO, Fault].raise[Fault, Unit](
                  Fault.Worker
                )).guarantee(finished.set(true))
              )
            )
          )
        )
      ).start
      _ <- entered.get
      _ <- office.shared.await[Unit, Unit](state =>
        Option.when(tasks.closingIn(state))((state, (), Readiness.Notice.Quiet))
      )(IO.pure)
      _ <- release.complete(())
      outcome <- scope.joinWithNever
      ran <- finished.get
    yield
      assertEquals(outcome, Left(Fault.Worker), "normal drain ignored an accepted write failure")
      assert(ran)
  }

  // `forkReceipt` (`ReceiptTasks.hs:109-116` at ee9649b0): the child catches every exception of its
  // action, an asynchronous one included, and records it, so a receipt cancelled while the scope
  // is live fails it, whether the scope's action still runs or the scope drains. Not a case of the
  // reference's suites.
  List(false, true).foreach(draining =>
    val when = if draining then "drains" else "runs its action"
    test(s"a receipt cancelled while the scope $when fails the scope") {
      val program =
        for
          office <- office
          tasks = office.tasks
          release <- Deferred[IO, Unit]
          result <- caught[Fault, Either[Stopped, Unit]](
            tasks.withReceiptTasks(
              stoppable(
                tasks.submitting(tasks.forkReceipt(release.get >> IO.canceled))
              ) <* (if draining then release.complete(()) else release.complete(()) >> IO.never)
            )
          )
        yield result
      (1L to 20L).toList.traverse_(seed =>
        TestControl
          .executeEmbed(program, EveryStep, Some(seedOf(seed)))
          .map(result =>
            assertEquals(result, Left(Fault.Cancelled), s"seed $seed: a cancelled receipt drained")
          )
      )
    }
  )

  // `testProducerAbort`, and the same with a caller that nothing can cancel, its submission inside
  // a further mask: the abort's stop reaches the producer at its blocking wait, a transaction over
  // the shared state or a call outside it, whatever its caller's mask, and the producer ends,
  // unregistered.
  List(false, true).foreach(masked =>
    List(Blocked.Transaction, Blocked.Call).foreach(wait =>
      val caller = if masked then "an uncancellable caller" else "a cancellable caller"
      test(s"abort quiesces pre-acceptance producers blocked in $wait, with $caller") {
        val program =
          for
            office <- office
            tasks = office.tasks
            entered <- Deferred[IO, Unit]
            finished <- Ref[IO].of(false)
            produced <- Deferred[IO, Either[Stopped, Unit]]
            submit = stoppable(
              tasks.submitting(
                (entered.complete(()) >> office.blocked(wait)).guarantee(finished.set(true))
              )
            ).flatMap(produced.complete).void
            _ <- (if masked then IO.uncancelable(_ => submit) else submit).start
            result <- caught[Fault, Unit](
              tasks.withReceiptTasks(entered.get >> IO.raiseError(Startup))
            ).attempt
            ran <- finished.get
            stopped <- produced.get
            producers <- office.shared.get.map(_.receipts.producers)
          yield (result, ran, stopped, producers)
        (1L to 30L).toList.traverse_(seed =>
          TestControl
            .executeEmbed(program, EveryStep, Some(seedOf(seed)))
            .map((result, ran, stopped, producers) =>
              assertEquals(result, Left(Startup), s"seed $seed: node failure disappeared")
              assert(ran, s"seed $seed: the producer was not stopped")
              assertEquals(
                stopped,
                Left(Stopped.Aborted),
                s"seed $seed: blocked submission ended otherwise"
              )
              assertEquals(producers, Set.empty[BigInt], s"seed $seed: the producer stayed")
            )
        )
      }
    )
  )

  // `withReceiptTasks` (`ReceiptTasks.hs:133-158` at ee9649b0) cancels its action, then aborts: a
  // producer that the action itself runs and blocks in hears the action's cancellation at its wait,
  // as under `mask_`, so the action ends before the abort, when a receipt fails or the scope is
  // cancelled. Not a case of the reference's suites.
  List(Blocked.Transaction, Blocked.Call).foreach(wait =>
    test(s"a receipt's failure stops a producer blocked in $wait inside the scope's action") {
      val program =
        for
          office <- office
          tasks = office.tasks
          entered <- Deferred[IO, Unit]
          stopped <- Deferred[IO, Either[Stopped, Unit]]
          result <- caught[Fault, Unit](
            tasks.withReceiptTasks(
              stoppable(
                tasks.submitting(
                  tasks.forkReceipt(
                    entered.get >> Raise[IO, Fault].raise[Fault, Unit](Fault.Worker)
                  )
                )
              ) >> stoppable(
                tasks.submitting(
                  entered
                    .complete(()) >> stoppable(office.blocked(wait)).flatMap(stopped.complete).void
                )
              ).void
            )
          )
          producer <- stopped.tryGet
          producers <- office.shared.get.map(_.receipts.producers)
        yield (result, producer, producers)
      (1L to 30L).toList.traverse_(seed =>
        TestControl
          .executeEmbed(program, EveryStep, Some(seedOf(seed)))
          .map(outcome =>
            assertEquals(
              outcome,
              (Fault.Worker.asLeft[Unit], Some(Stopped.Cancelled.asLeft[Unit]), Set.empty[BigInt]),
              s"seed $seed"
            )
          )
      )
    }
    test(s"a scope cancelled while a producer of its action blocks in $wait ends") {
      val program =
        for
          office <- office
          tasks = office.tasks
          entered <- Deferred[IO, Unit]
          stopped <- Deferred[IO, Either[Stopped, Unit]]
          scope <- caught[Fault, Unit](
            tasks.withReceiptTasks(
              stoppable(
                tasks.submitting(
                  entered
                    .complete(()) >> stoppable(office.blocked(wait)).flatMap(stopped.complete).void
                )
              ).void
            )
          ).start
          _ <- entered.get
          _ <- scope.cancel
          ended <- scope.join
          producer <- stopped.tryGet
          producers <- office.shared.get.map(_.receipts.producers)
        yield (ended.isCanceled, producer, producers)
      (1L to 30L).toList.traverse_(seed =>
        TestControl
          .executeEmbed(program, EveryStep, Some(seedOf(seed)))
          .map(outcome =>
            assertEquals(
              outcome,
              (true, Some(Stopped.Cancelled.asLeft[Unit]), Set.empty[BigInt]),
              s"seed $seed"
            )
          )
      )
    }
  )

  // `restore action `onException` abort supervisor` (`ReceiptTasks.hs:144` at ee9649b0): the
  // action's own handlers run before the abort stops any producer. Not a case of the reference's
  // suites.
  test("the action's handlers run before the abort stops the producers") {
    val program =
      for
        office <- office
        tasks = office.tasks
        entered <- Deferred[IO, Unit]
        armed <- Deferred[IO, Unit]
        seen <- Deferred[IO, ReceiptState[IO, Fault]]
        producer <- stoppable(
          tasks.submitting(
            entered.complete(()) >> office.blocked(Blocked.Transaction)
          )
        ).start
        _ <- entered.get
        result <- caught[Fault, Unit](
          tasks.withReceiptTasks(
            stoppable(
              tasks.submitting(
                tasks.forkReceipt(armed.get >> Raise[IO, Fault].raise[Fault, Unit](Fault.Worker))
              )
            ) >>
              (armed.complete(()) >> IO.never[Unit]).onCancel(
                office.shared.get.flatMap(state => seen.complete(state.receipts)).void
              )
          )
        )
        inHandler <- seen.tryGet
        stopped <- producer.joinWithNever
      yield (result, inHandler.map(r => (r.phase, r.producers)), stopped)
    (1L to 30L).toList.traverse_(seed =>
      TestControl
        .executeEmbed(program, EveryStep, Some(seedOf(seed)))
        .map(outcome =>
          assertEquals(
            outcome,
            (
              Fault.Worker.asLeft[Unit],
              Some((ReceiptTasks.Phase.Closing, Set(BigInt(0)))),
              Stopped.Aborted.asLeft[Unit]
            ),
            s"seed $seed: the abort came first"
          )
        )
    )
  }

  // A masked caller submits in its region (`processLeiosBlockTxs` calls `withReceiptSubmissionResult`
  // under `mask_`, `Client/Replies.hs:979-998` at ee9649b0): its peer's cancellation reaches the
  // producer at its blocking wait, a stop the scope does not count as a failure, and the caller's
  // `abandonUnsubmitted` releases its claim. Not a case of the reference's suites.
  List(Blocked.Transaction, Blocked.Call).foreach(wait =>
    test(s"a masked caller cancelled while its producer blocks in $wait releases its claim") {
      val program =
        for
          office <- office
          tasks = office.tasks
          entered <- Deferred[IO, Unit]
          stopped <- Deferred[IO, Either[Stopped, Unit]]
          result <- caught[Fault, Unit](
            tasks.withReceiptTasks(
              Masked
                .run(
                  stoppable(
                    tasks.withReceiptSubmission(entered.complete(()) >> office.blocked(wait))
                  )
                    .flatTap(stopped.complete)
                    .guarantee(
                      office.shared.commit(state =>
                        (office.release(0)(state) match
                          case (after, notice) => (after, (), notice)
                        )
                      )
                    )
                )
                .start
                .flatMap(caller => entered.get >> caller.cancel >> caller.join)
                .map(ended =>
                  munit.Assertions.assert(ended.isCanceled, "the caller was not cancelled")
                )
            )
          )
          producer <- stopped.tryGet
          state <- office.shared.get
        yield (result, producer, state.released, state.receipts.failure)
      (1L to 30L).toList.traverse_(seed =>
        TestControl
          .executeEmbed(program, EveryStep, Some(seedOf(seed)))
          .map(outcome =>
            assertEquals(
              outcome,
              (().asRight[Fault], Some(Stopped.Cancelled.asLeft[Unit]), Map(0 -> false), None),
              s"seed $seed"
            )
          )
      )
    }
  )

  // The handoff runs masked (`withReceiptSubmissionResult` under `mask_`, `ReceiptTasks.hs:65-83`,
  // and `Client/Replies.hs:1069-1083` at ee9649b0): a producer cancelled once the writer accepted
  // its write hands the write to its receipt owner, the cancellation pending until the next
  // blocking wait, and the scope is not failed. The writer accepts in a transaction over the shared
  // state, or in a call outside it, which keeps its result when it has returned; the producer's
  // caller can be cancelled, or, inside a further mask, cannot, when its cancellation waits for the
  // producer to end. Not a case of the reference's suites.
  List(Blocked.Transaction, Blocked.Call).foreach(writer =>
    List(false, true).foreach(masked =>
      val caller = if masked then "an uncancellable caller" else "a cancellable caller"
      test(
        s"a producer cancelled once the writer accepted in $writer leaves the write owned, with $caller"
      ) {
        def accepted(using Producer[IO], Raise[IO, Stopped], Office): IO[Unit] =
          writer match
            case Blocked.Transaction => summon[Office].accept(0)
            case Blocked.Call        => summon[Office].acceptCall(0)
        val program =
          for
            office <- office
            tasks = office.tasks
            installed <- Ref[IO].of(false)
            submit = stoppable(
              tasks.submitting(
                accepted(using summon, summon, office) >>
                  tasks
                    .withReceiptTransfer(office.release(0))(
                      tasks.forkReceipt(installed.set(true))
                    )
                    .void
              )
            )
            result <- caught[Fault, Unit](
              tasks.withReceiptTasks(
                (if masked then IO.uncancelable(_ => submit) else submit).start.flatMap(producer =>
                  office.shared.await[Unit, Unit](state =>
                    Option.when(state.accepted(0))((state, (), Readiness.Notice.Quiet))
                  )(IO.pure) >> producer.cancel
                )
              )
            )
            ran <- installed.get
            state <- office.shared.get
          yield (result, ran, state.released)
        (1L to 60L).toList.traverse_(seed =>
          TestControl
            .executeEmbed(program, EveryStep, Some(seedOf(seed)))
            .map(outcome =>
              assertEquals(
                outcome,
                (().asRight[Fault], true, Map.empty[Int, Boolean]),
                s"seed $seed: the accepted write was not handed on"
              )
            )
        )
      }
    )
  )

  // A stop meets a producer only at a blocking wait (`Client/Replies.hs:1069-1083` at ee9649b0,
  // under `mask_`): a call that returned before the caller's cancellation keeps its result and
  // records nothing, and the producer stops at its next wait. Not a case of the reference's suites.
  test("a call that returned as its caller was cancelled records no failure") {
    val program =
      for
        office <- office
        tasks = office.tasks
        result <- caught[Fault, Unit](
          tasks.withReceiptTasks(
            stoppable(tasks.submitting(office.acceptCall(1) >> blocking(IO.never[Unit]))).start
              .flatMap(producer =>
                office.shared.await[Unit, Unit](state =>
                  Option.when(state.accepted(1))((state, (), Readiness.Notice.Quiet))
                )(IO.pure) >> producer.cancel
              )
          )
        )
        producers <- office.shared.get.map(_.receipts.producers)
      yield (result, producers)
    (1L to 60L).toList.traverse_(seed =>
      TestControl
        .executeEmbed(program, EveryStep, Some(seedOf(seed)))
        .map(outcome =>
          assertEquals(outcome, (().asRight[Fault], Set.empty[BigInt]), s"seed $seed")
        )
    )
  }

  // A stop is a `throwTo`, delivered once (`ReceiptTasks.hs:160-168` at ee9649b0, and the TX
  // handler's caller under `mask_`): a producer that catches the stop its caller's cancellation
  // brought at a blocking wait, in a transaction or a call, goes on, and its next wait answers.
  // Not a case of the reference's suites.
  List(Blocked.Transaction, Blocked.Call).foreach(wait =>
    test(s"a producer that caught its stop in $wait goes on to its next wait") {
      val program =
        for
          office <- office
          tasks = office.tasks
          entered <- Deferred[IO, Unit]
          went <- Deferred[IO, Either[Stopped, Unit]]
          result <- caught[Fault, Unit](
            tasks.withReceiptTasks(
              stoppable(
                tasks.submitting(
                  (entered.complete(()) >> stoppable(office.blocked(wait))) >>
                    stoppable(office.accept(1)).flatMap(went.complete).void
                )
              ).start
                .flatMap(caller => entered.get >> caller.cancel)
            )
          )
          after <- went.get
          accepted <- office.shared.get.map(_.accepted)
        yield (result, after, accepted)
      (1L to 30L).toList.traverse_(seed =>
        TestControl
          .executeEmbed(program, EveryStep, Some(seedOf(seed)))
          .map(outcome =>
            assertEquals(
              outcome,
              (().asRight[Fault], ().asRight[Stopped], Set(1)),
              s"seed $seed"
            )
          )
      )
    }
  )

  // `processLeiosBlockTxs` (`Client/Replies.hs:979-1008` at ee9649b0): the bracket around the
  // submission decides from its result who owns the assignment, and the reply and its trace follow,
  // all in the handler's `mask_`. A caller cancelled once the write is handed on, or while the
  // scope aborts, leaves the assignment with the receipt; one stopped before the writer's
  // acceptance has it cleaned up. Not a case of the reference's suites.
  for
    accepted <- List(false, true)
    masked <- List(false, true)
  do
    val when = if accepted then "after the transfer" else "before the writer's acceptance"
    val caller = if masked then "aborted scope" else "cancelled caller"
    test(s"the handler's bracket sees who owns the write, with a $caller $when") {
      val program = (gate: Deferred[IO, Unit]) =>
        for
          office <- office
          tasks = office.tasks
          entered <- Deferred[IO, Unit]
          steps <- Ref[IO].of(Vector.empty[Step])
          ended <- Deferred[IO, Option[Option[Unit]]]
          handler = Masked.run(
            stoppable(
              tasks.withReceiptSubmissionResult(
                if accepted then
                  office.accept(0) >> tasks
                    .withReceiptTransfer(office.release(0))(tasks.forkReceipt(IO.unit))
                    .flatTap(_ => entered.complete(()) >> gate.get)
                else entered.complete(()) >> office.blocked(Blocked.Call).as(none[Unit])
              )
            ).map(_.toOption.flatten)
              .flatTap(owned => steps.update(_ :+ Step.Unpicked).whenA(owned.flatten.isEmpty))
              .flatTap(owned => steps.update(_ :+ Step.Replied).whenA(owned.flatten.isDefined))
              .flatMap(ended.complete)
              .void
          )
          caller <- (if masked then IO.uncancelable(_ => handler) else handler).start
          result <- caught[Fault, Unit](
            tasks.withReceiptTasks(
              entered.get >>
                (if masked then IO.raiseError[Unit](Startup) else caller.cancel)
            )
          ).attempt
          outcome <- ended.get
          _ <- gate.get
          taken <- steps.get
          state <- office.shared.get
        yield (result, outcome, taken, state.released, state.receipts.producers)
      (1L to 30L).toList.traverse_(seed =>
        gated(seed)(program).map(outcome =>
          assertEquals(
            outcome,
            Some(
              (
                if masked then Left(Startup) else Right(().asRight[Fault]),
                Option.when(accepted)(Some(())),
                Vector(if accepted then Step.Replied else Step.Unpicked),
                Map.empty[Int, Boolean],
                Set.empty[BigInt]
              )
            ),
            s"seed $seed"
          )
        )
      )
    }

  // `mask_` (`ReceiptTasks.hs:68` and `:96`, `Client/Replies.hs:1069-1083` at ee9649b0): a stop
  // already pending is not looked at by a transaction, or a call, that can go on, so the write is
  // accepted and handed on, and the stop ends the first wait that blocks. Nothing is recorded as a
  // failure. Not a case of the reference's suites.
  for
    writer <- List(Blocked.Transaction, Blocked.Call)
    by <- Stopped.values.toList
  do
    test(s"a stop pending, $by, does not end a $writer that is ready, only the next that blocks") {
      val program = (gate: Deferred[IO, Unit]) =>
        for
          office <- office
          tasks = office.tasks
          entered <- Deferred[IO, Unit]
          seen <- Deferred[IO, (Option[Unit], Option[Fault], Either[Stopped, Unit])]
          caller <- stoppable(
            tasks.submitting(
              entered.complete(()) >> gate.get >> office.acceptReady(writer) >>
                tasks
                  .withReceiptTransfer(office.release(0))(
                    office.acceptReady(writer) >> tasks.forkReceipt(IO.unit)
                  )
                  .flatMap(owned =>
                    office.shared.get.flatMap(state =>
                      stoppable(office.blocked(writer)).flatMap(stopped =>
                        seen.complete((owned, state.receipts.failure, stopped)).void
                      )
                    )
                  )
            )
          ).start
          result <- caught[Fault, Unit](
            tasks.withReceiptTasks(
              entered.get >> (by match
                case Stopped.Cancelled => caller.cancel
                case Stopped.Aborted   => IO.raiseError(Startup))
            )
          ).attempt
          producer <- seen.get
          state <- office.shared.get
        yield (result, producer, state.released, state.receipts.producers)
      (1L to 30L).toList.traverse_(seed =>
        gated(seed)(program).map(outcome =>
          assertEquals(
            outcome,
            Some(
              (
                by match
                  case Stopped.Cancelled => Right(().asRight[Fault])
                  case Stopped.Aborted   => Left(Startup)
                ,
                (Some(()), None, by.asLeft[Unit]),
                Map.empty[Int, Boolean],
                Set.empty[BigInt]
              )
            ),
            s"seed $seed"
          )
        )
      )
    }

  // A thread woken from STM's `retry` runs its transaction again before an exception thrown since can
  // land, which it does only if the transaction blocks again. So a wait whose answer came before
  // the stop answers, whichever its fiber sees first, and the stop ends the next one. Not a case of
  // the reference's suites.
  for
    wait <- List(Blocked.Transaction, Blocked.Call)
    by <- Stopped.values.toList
  do
    test(s"a $wait answered just before its stop, $by, answers, and the next wait is stopped") {
      val program =
        for
          office <- office
          tasks = office.tasks
          entered <- Deferred[IO, Unit]
          answer <- Deferred[IO, Unit]
          seen <- Deferred[IO, (Either[Stopped, Unit], Either[Stopped, Unit])]
          caller <- tasks
            .submitting(
              (
                stoppable(entered.complete(()) >> (wait match
                  case Blocked.Call => summon[Producer[IO]].blocking(answer.tryGet)(answer.get)
                  case Blocked.Transaction =>
                    summon[Producer[IO]].atomically(office.shared)(state =>
                      Option.when(state.accepted(0))((state, (), Readiness.Notice.Quiet))
                    ))),
                stoppable(office.blocked(wait))
              ).tupled.flatMap(seen.complete).void
            )
            .start
          _ <- caught[Fault, Unit](
            tasks.withReceiptTasks(
              entered.get >> answer.complete(()) >> office.shared.commit(state =>
                (state.copy(accepted = Set(0)), (), Readiness.Notice.Quiet)
              ) >> (by match
                case Stopped.Cancelled => caller.cancel
                case Stopped.Aborted   => IO.raiseError(Startup))
            )
          ).attempt
          ends <- seen.get
        yield ends
      (1L to 500L).toList.traverse_(seed =>
        TestControl
          .executeEmbed(program, EveryStep, Some(seedOf(seed)))
          .map(ends => assertEquals(ends, (Right(()), Left(by)), s"seed $seed"))
      )
    }

  // `abort` (`ReceiptTasks.hs:160-173` at ee9649b0) throws to each producer whatever its owner has
  // thrown to it: the caller's cancellation claims a wait, the scope aborts while that wait is
  // still ending, and the producer, which catches the first stop and blocks again, is stopped by
  // the abort, as often as it blocks while registered. Not a case of the reference's suites.
  test("an abort that comes while a cancellation is being delivered still stops the next waits") {
    val program = (gate: Deferred[IO, Unit]) =>
      for
        office <- office
        tasks = office.tasks
        entered <- Deferred[IO, Unit]
        ending <- Deferred[IO, Unit]
        stops <- Deferred[IO, List[Either[Stopped, Unit]]]
        caller <- tasks
          .submitting(
            List(
              stoppable(
                blocking(
                  (entered.complete(()) >> IO.never[Unit])
                    .onCancel(ending.complete(()) >> gate.get)
                )
              ),
              stoppable(office.blocked(Blocked.Transaction)),
              stoppable(office.blocked(Blocked.Call))
            ).sequence.flatMap(stops.complete).void
          )
          .start
        cancelling <- (entered.get >> caller.cancel).start
        result <- caught[Fault, Unit](
          tasks.withReceiptTasks(ending.get >> IO.raiseError(Startup))
        ).attempt
        _ <- cancelling.join
        met <- stops.get
        producers <- office.shared.get.map(_.receipts.producers)
      yield (result, met, producers)
    (1L to 30L).toList.traverse_(seed =>
      gated(seed)(program).map(outcome =>
        assertEquals(
          outcome,
          Some(
            (
              Left(Startup),
              List(Stopped.Cancelled, Stopped.Aborted, Stopped.Aborted).map(_.asLeft[Unit]),
              Set.empty[BigInt]
            )
          ),
          s"seed $seed"
        )
      )
    )
  }

  // The other way round: the abort claims the wait, the cancellation comes while it is ending, and
  // is kept for the region's first wait that the abort does not stop, after the submission.
  test("a cancellation that comes while an abort is being delivered is kept for a later wait") {
    val program = (gate: Deferred[IO, Unit]) =>
      for
        office <- office
        tasks = office.tasks
        entered <- Deferred[IO, Unit]
        ending <- Deferred[IO, Unit]
        stops <- Deferred[IO, (Either[Stopped, Unit], Either[Stopped, Unit])]
        caller <- Masked
          .run(
            (
              stoppable(
                tasks.withReceiptSubmission(
                  blocking(
                    (entered.complete(()) >> IO.never[Unit])
                      .onCancel(ending.complete(()) >> gate.get)
                  )
                )
              ),
              stoppable(office.blocked(Blocked.Call))
            ).tupled.flatMap(stops.complete)
          )
          .start
        cancelling <- (ending.get >> caller.cancel).start
        result <- caught[Fault, Unit](
          tasks.withReceiptTasks(entered.get >> IO.raiseError(Startup))
        ).attempt
        _ <- cancelling.join
        met <- stops.get
      yield (result, met)
    (1L to 30L).toList.traverse_(seed =>
      gated(seed)(program).map(outcome =>
        assertEquals(
          outcome,
          Some(
            (
              Left(Startup),
              (Stopped.Aborted.asLeft[Unit], Stopped.Cancelled.asLeft[Unit])
            )
          ),
          s"seed $seed"
        )
      )
    )
  }

  // `withReceiptSubmissionResult` (`ReceiptTasks.hs:68-83` at ee9649b0): whenever its caller is
  // cancelled, before the registration, at it or after, no registration is left, so the scope
  // drains; and so when the region's capability has leaked to a fiber that can be cancelled. Not a
  // case of the reference's suites.
  List(false, true).foreach(leaked =>
    val caller = if leaked then "a fiber of the region" else "its caller"
    test(s"no registration is left behind, whenever $caller is cancelled") {
      val program =
        for
          office <- office
          tasks = office.tasks
          never = (region: Masked[IO]) =>
            tasks.withReceiptSubmission(stoppable(office.blocked(Blocked.Call)).void)(using region)
          result <- caught[Fault, Unit](
            tasks.withReceiptTasks(
              if leaked then
                Masked.run(never(summon[Masked[IO]]).start.flatMap(child => child.cancel))
              else Masked.run(never(summon[Masked[IO]])).start.flatMap(_.cancel)
            )
          )
          producers <- office.shared.get.map(_.receipts.producers)
        yield (result, producers)
      (1L to 200L).toList.traverse_(seed =>
        TestControl
          .executeEmbed(program, EveryStep, Some(seedOf(seed)))
          .map(outcome =>
            assertEquals(outcome, (().asRight[Fault], Set.empty[BigInt]), s"seed $seed")
          )
      )
    }
  )

  // `withReceiptSubmissionResult` (`ReceiptTasks.hs:76-83` at ee9649b0) unregisters its producer
  // whatever ends the action, building it included. Not a case of the reference's suites.
  test("a producer whose action fails as it is built is unregistered") {
    for
      office <- office
      tasks = office.tasks
      built <- stoppable(
        tasks.submitting(throw new IllegalStateException("built"))
      ).attempt
      producers <- office.shared.get.map(_.receipts.producers)
    yield
      assert(built.isLeft, "the failure was lost")
      assertEquals(producers, Set.empty[BigInt], "the producer stayed")
  }

  // `failedReceiptTransfer` (`Wire.hs:379-442` at ee9649b0), the receipt tasks' part: the transfer
  // fails before it installs the owner, or is interrupted at its blocking wait by its peer's
  // cancellation or by the scope's abort. Each closes admission and releases the accepted claim
  // in one step, invents no receipt, and the scope ends with the original cause. Where its peer's
  // `ThreadKilled` is caught there, the reference's producer returns `Nothing`; here the producer's
  // action returns `None`, and its caller, whose cancellation was heard, ends cancelled. The fault
  // and the abort reach a producer whose caller cannot be cancelled, inside a further mask, too.
  List(
    (Schedule.InstallFault, false),
    (Schedule.PeerCancelled, false),
    (Schedule.ScopeAborted, false),
    (Schedule.InstallFault, true),
    (Schedule.ScopeAborted, true)
  ).foreach((schedule, masked) =>
    val caller = if masked then "an uncancellable caller" else "a cancellable caller"
    test(s"a failed receipt transfer releases its claim and keeps the cause: $schedule, $caller") {
      (1L to 30L).toList.traverse_(seed =>
        TestControl
          .executeEmbed(failedTransfer(schedule, masked), EveryStep, Some(seedOf(seed)))
          .map((outcome, producer, released, installed) =>
            assertEquals(outcome, schedule.cause, s"seed $seed: the original cause was lost")
            assertEquals(producer, schedule.producer, s"seed $seed: the producer was not joined")
            assertEquals(released, Map(0 -> true), s"seed $seed: the claim was not released")
            assert(!installed, s"seed $seed: a receipt was invented")
          )
      )
    }
  )

  // `withReceiptTransfer` (`ReceiptTasks.hs:85-99` at ee9649b0): the fault and the release of the
  // accepted claim are one transaction, whose notice is published.
  test("a failure while the transfer installs its owner releases the accepted claim in its step") {
    for
      office <- office
      tasks = office.tasks
      transferred <- stoppable(
        tasks.submittingResult(
          tasks.withReceiptTransfer(office.release(0))(
            Raise[IO, Fault].raise[Fault, Unit](Fault.Worker)
          )
        )
      )
      signalled <- office.shared.readiness.waitForWakeup(Some(MonotonicTime.of(Duration.Zero)))
      state <- office.shared.get
    yield
      assertEquals(transferred, Right(Some(None)))
      assertEquals(state.receipts.failure, Some(Fault.Worker))
      assertEquals(state.receipts.phase, ReceiptTasks.Phase.Closing)
      assertEquals(state.released, Map(0 -> true), "the release was not in the failure's step")
      assertEquals(signalled, Readiness.WakeReason.Signalled, "the release's notice was lost")
  }

  // The same step as others see it: whoever waits for the failure finds the claim released.
  test("no one sees a failed transfer's fault before its accepted claim is released") {
    val program =
      for
        office <- office
        tasks = office.tasks
        observer <- office.shared
          .await[Map[Int, Boolean], Map[Int, Boolean]](state =>
            state.receipts.failure.as((state, state.released, Readiness.Notice.Quiet))
          )(IO.pure)
          .start
        _ <- tasks.submitting(
          tasks
            .withReceiptTransfer(office.release(0))(
              Raise[IO, Fault].raise[Fault, Unit](Fault.Worker)
            )
            .void
        )
        seen <- observer.joinWithNever
      yield seen
    (1L to 60L).toList.traverse_(seed =>
      TestControl
        .executeEmbed(program, EveryStep, Some(seedOf(seed)))
        .map(seen => assertEquals(seen, Map(0 -> true), s"seed $seed"))
    )
  }

  // `recordFailure` (`ReceiptTasks.hs:101-104` at ee9649b0): the first failure is kept, and one
  // recorded while aborting is dropped. Not a case of the reference's suites.
  test("the first failure is kept, and none is recorded while aborting") {
    for office <- office
    yield
      val tasks = office.tasks
      val first = Fault.Defect(new Exception("first"))
      val twice = tasks.recordFailureIn(tasks.recordFailureIn(Desk.empty, first), Fault.Worker)
      val aborting =
        Desk.empty.copy(receipts = ReceiptState.empty.copy(phase = ReceiptTasks.Phase.Aborting))
      assertEquals(twice.receipts.failure, Some(first))
      assertEquals(twice.receipts.phase, ReceiptTasks.Phase.Closing)
      assert(
        tasks.recordFailureIn(aborting, Fault.Worker) eq aborting,
        "an aborting scope recorded"
      )
  }

object ReceiptTasksSuite:
  /** The receipt tasks' state, the writes the writer accepted, and the accepted claims released,
    * each with whether admission was closed in the step that released it.
    */
  final case class Desk(
      receipts: ReceiptState[IO, Fault],
      accepted: Set[Int],
      released: Map[Int, Boolean]
  )

  object Desk:
    val empty: Desk = Desk(ReceiptState.empty, Set.empty, Map.empty)
    val receipts: Lens[Desk, ReceiptState[IO, Fault]] =
      Lens[Desk, ReceiptState[IO, Fault]](_.receipts)(r => _.copy(receipts = r))

  final case class Office(shared: Shared[IO, Desk], tasks: ReceiptTasks[IO, Desk, Fault]):
    /** The writer's acceptance of write `id`: a blocking transaction of the producer. */
    def accept(
        id: Int
    )(using producer: Producer[IO], stop: Raise[IO, Stopped]): IO[Unit] =
      producer.atomically(shared)(state =>
        Some((state.copy(accepted = state.accepted + id), (), Readiness.Notice.Quiet))
      )

    /** The writer's acceptance of write `id`: a blocking call of the producer outside the shared
      * state, which takes effect wholly or not at all.
      */
    def acceptCall(
        id: Int
    )(using producer: Producer[IO], stop: Raise[IO, Stopped]): IO[Unit] =
      blocking(
        shared.commit(state =>
          (state.copy(accepted = state.accepted + id), (), Readiness.Notice.Quiet)
        )
      )

    /** The writer's acceptance of a write, which need not wait. */
    def acceptReady(
        writer: Blocked
    )(using region: Masked[IO], stop: Raise[IO, Stopped]): IO[Unit] = writer match
      case Blocked.Transaction =>
        region.atomically(shared)(state =>
          Some((state.copy(accepted = state.accepted + 0), (), Readiness.Notice.Quiet))
        )
      case Blocked.Call => region.blocking(IO.pure(().some))(IO.never)

    /** A wait of the region that only a stop ends. */
    def blocked(
        wait: Blocked
    )(using region: Masked[IO], stop: Raise[IO, Stopped]): IO[Unit] = wait match
      case Blocked.Call        => blocking(IO.never[Unit])
      case Blocked.Transaction => region.atomically(shared)(_ => None)

    /** `abandonAccepted` of write `id`, which records whether admission was closed in its step. */
    def release(id: Int)(state: Desk): (Desk, Readiness.Notice) =
      (
        state.copy(released = state.released.updated(id, tasks.closingIn(state))),
        Readiness.Notice.Notify
      )

  def office: IO[Office] =
    for
      readiness <- Readiness.create[IO]
      shared <- Shared.create(Desk.empty, readiness)
    yield Office(shared, ReceiptTasks(shared, Desk.receipts, faults))

  /** An `abandonAccepted` that releases nothing. */
  def keep(state: Desk): (Desk, Readiness.Notice) = (state, Readiness.Notice.Quiet)

  extension [S <: AnyRef, E](tasks: ReceiptTasks[IO, S, E])
    /** A handler's submission, in a region of its own, as the TX handler calls
      * `withReceiptSubmissionResult` under `mask_` (`Client/Replies.hs:979-987` at ee9649b0).
      */
    def submittingResult[A](action: Producer[IO] ?=> IO[A]): IO[Option[A]] =
      Masked.run(tasks.withReceiptSubmissionResult(action))

    /** [[submittingResult]], for `withReceiptSubmission`. */
    def submitting(action: Producer[IO] ?=> IO[Unit]): IO[Unit] =
      Masked.run(tasks.withReceiptSubmission(action))

  /** A call of a region that cannot go on at once. */
  def blocking[A](call: IO[A])(using region: Masked[IO], stop: Raise[IO, Stopped]): IO[A] =
    region.blocking(IO.none[A])(call)

  /** A producer's program, or its stop. */
  def stoppable[A](body: Raise[IO, Stopped] ?=> IO[A]): IO[Either[Stopped, A]] =
    caught[Stopped, A](body)

  /** A program run until all its fibers wait, when its gate opens, and then to its end: `None` if
    * it does not end. What it does before its gate has then all been done, whatever the
    * interleaving.
    */
  def gated[A](seed: Long)(
      program: Deferred[IO, Unit] => IO[A]
  ): IO[Option[A]] =
    for
      gate <- Deferred[IO, Unit]
      control <- TestControl.execute(program(gate), EveryStep, Some(seedOf(seed)))
      _ <- control.tick
      early <- control.results
      _ <- IO(munit.Assertions.assertEquals(early, None, "the program ended before its gate"))
      _ <- gate.complete(())
      _ <- control.tick
      ended <- control.results
      value <- ended.traverse(
        _.fold(
          IO.raiseError(new AssertionError("the program was cancelled")),
          IO.raiseError,
          IO.pure
        )
      )
    yield value

  /** What the TX handler does once its submission has ended: clean up the assignment that no
    * receipt owns, or reply.
    */
  enum Step derives CanEqual:
    case Unpicked, Replied

  /** Where a producer is blocked: in a transaction over the shared state, or in a call outside it.
    */
  enum Blocked derives CanEqual:
    case Transaction, Call

  /** How `failedReceiptTransfer`'s transfer fails, and what each leaves. */
  enum Schedule derives CanEqual:
    case InstallFault, PeerCancelled, ScopeAborted

    /** The scope's end: the original cause. */
    def cause: Either[Throwable, Either[Fault, Unit]] = this match
      case InstallFault  => Right(Left(Fault.Worker))
      case PeerCancelled => Right(Left(Fault.Cancelled))
      case ScopeAborted  => Left(Startup)

    /** How the producer ended: it returns, but where its peer cancelled it. */
    def producer: Outcome[cats.Id, Throwable, Either[Stopped, Unit]] = this match
      case InstallFault | ScopeAborted => Outcome.succeeded(Right(()))
      case PeerCancelled               => Outcome.canceled

  /** One run of `failedReceiptTransfer`: the scope's end, the producer's, the claims released and
    * whether a receipt was installed, or the producer was not told that none was. The producer is a
    * peer's fiber outside the scope, as the reference keeps it, so that only the node's abort or
    * the peer's cancellation stops it; its caller cannot be cancelled, inside a further mask, if
    * `masked`.
    */
  def failedTransfer(schedule: Schedule, masked: Boolean): IO[
    (
        Either[Throwable, Either[Fault, Unit]],
        Outcome[cats.Id, Throwable, Either[Stopped, Unit]],
        Map[Int, Boolean],
        Boolean
    )
  ] =
    for
      office <- office
      tasks = office.tasks
      start <- Deferred[IO, Unit]
      entered <- Deferred[IO, Unit]
      installed <- Ref[IO].of(false)
      handed <- Deferred[IO, Option[Unit]]
      submit = start.get >> stoppable(
        tasks.submitting(
          office.accept(0) >>
            tasks
              .withReceiptTransfer(office.release(0))(
                entered.complete(()) >> (schedule match
                  case Schedule.InstallFault => Raise[IO, Fault].raise[Fault, Unit](Fault.Worker)
                  case _ => blocking(IO.never[Unit])) >> tasks.forkReceipt(installed.set(true))
              )
              .flatMap(handed.complete)
              .void
        )
      )
      producer <- (if masked then IO.uncancelable(_ => submit) else submit).start
      outcome <- caught[Fault, Unit](
        tasks.withReceiptTasks(
          start.complete(()) >> entered.get >> (schedule match
            case Schedule.InstallFault  => IO.never[Unit]
            case Schedule.PeerCancelled => producer.cancel >> IO.never[Unit]
            case Schedule.ScopeAborted  => IO.raiseError[Unit](Startup))
        )
      ).attempt
      ended <- producer.join
      joined <- ended match
        case Outcome.Succeeded(result) =>
          result.map(Outcome.succeeded[cats.Id, Throwable, Either[Stopped, Unit]](_))
        case Outcome.Errored(cause) =>
          IO.pure(Outcome.errored[cats.Id, Throwable, Either[Stopped, Unit]](cause))
        case Outcome.Canceled() =>
          IO.pure(Outcome.canceled[cats.Id, Throwable, Either[Stopped, Unit]])
      state <- office.shared.get
      receipt <- installed.get
      transferred <- handed.tryGet
    yield (outcome, joined, state.released, receipt || transferred != Some(None))
