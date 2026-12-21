// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

import cats.effect.{Deferred, IO, Outcome, Ref}
import cats.effect.std.CountDownLatch
import cats.effect.testkit.TestControl
import cats.effect.unsafe.IORuntimeConfig
import cats.mtl.{Handle, Raise}
import cats.Id
import cats.syntax.all.*
import java.nio.charset.StandardCharsets
import java.util.Base64
import monocle.Lens
import xyz.kd5ujc.scarab.consensus.leios.fetch.{OwnedWork, WorkAdmission, WorkCapacity, WorkClosed}
import xyz.kd5ujc.scarab.network.FailsOnUncaught

import ReceiptTasks.ReceiptState
import ReceiptTasksSuite.submitting

/** The cases of ouroboros-consensus ee9649b0
  * `ouroboros-consensus-diffusion/test/consensus-test/Test/Consensus/Leios/LeiosFetch/Ownership.hs`
  * that need no kernel, run whole on [[OwnedWorkers]] and [[ReceiptTasks]] over a [[Shared]] state
  * of their own. Where the reference waits a simulated millisecond for every actor to reach its
  * wait, an actor runs here under `TestControl` and its wait is seen with `tick`; where it explores
  * the scheduler's races, the case runs here under many seeds, a fiber yielding at every step.
  */
class OwnershipSuite extends FailsOnUncaught:
  import OwnershipSuite.*

  // `abortProducer`, `Ownership.hs:609-628` at ee9649b0.
  test("exceptional shutdown joins an interruptible blocked producer") {
    for
      queue <- single
      entered <- Deferred[IO, Unit]
      joined <- Ref[IO].of(false)
      admission <- open(queue.workers.submitWork(0, ()))
      result <- caught[Fault, Unit](
        queue.workers.withOwnedWork(faults)((_, _) =>
          (entered.complete(()) >> IO.never[IO[Boolean]]).guarantee(joined.set(true))
        )(entered.get >> IO.raiseError(Startup))
      ).attempt
      rejected <- caught[WorkClosed.type, Unit](queue.workers.awaitWorkAdmission(admission))
      finished <- joined.get
    yield
      assertEquals(result, Left(Startup))
      assertEquals(rejected, Left(WorkClosed))
      assert(finished, "the blocked producer was not joined")
  }

  // `unmaskedWorker`, `Ownership.hs:883-897` at ee9649b0. A fiber has no masking state to read; a
  // worker shows it starts unmasked by being cancelled, its caller masked, when the caller fails.
  test("worker starts unmasked even with a masked caller") {
    for
      queue <- single
      entered <- Deferred[IO, Unit]
      joined <- Ref[IO].of(false)
      _ <- open(queue.workers.submitWork(0, ()))
      result <- IO
        .uncancelable(_ =>
          caught[Fault, Unit](
            queue.workers.withOwnedWork(faults)((_, _) =>
              (entered.complete(()) >> IO.never[IO[Boolean]]).guarantee(joined.set(true))
            )(entered.get >> IO.raiseError(Startup))
          )
        )
        .attempt
      finished <- joined.get
    yield
      assertEquals(result, Left(Startup))
      assert(finished, "the worker was not cancelled")
  }

  // `lateCompletion`, `Ownership.hs:630-658` at ee9649b0.
  test("queue retirement fences late positive completion") {
    for
      queue <- single
      release <- Deferred[IO, Unit]
      _ <- open(queue.workers.submitWork(0, ()))
      checked <- caught[Fault, Boolean](
        queue.workers.withOwnedWork(faults)((key, _) =>
          IO.pure((if key == 0 then release.get else IO.unit).as(true))
        )(
          for
            joined <- open(queue.workers.submitWork(0, ()))
            _ <- open(queue.workers.awaitWorkAdmission(joined))
            _ <- queue.workers.pruneCompleted(_ >= 1) >> release.complete(())
            _ <- open(queue.workers.awaitWorkCapacity(1))
            old <- open(queue.workers.submitWork(0, ()))
            _ = assert(old.newlyOwned, "late completion recreated retired evidence")
            _ <- open(queue.workers.awaitWorkCapacity(1))
            _ <- open(queue.workers.submitWork(1, ()))
            _ <- open(queue.workers.awaitWorkCapacity(2))
            _ <- open(queue.workers.submitWork(2, ()))
            _ <- open(queue.workers.awaitWorkCapacity(3))
            // Two positive completion keys coexist with a one-payload hard bound.
            recent <- queue.both(1, 2)
            _ = assert(!(recent._1.newlyOwned || recent._2.newlyOwned), "recent completion lost")
            _ <- queue.workers.pruneCompleted(_ >= 2)
            frontier <- queue.both(1, 2)
          yield frontier._1.newlyOwned && !frontier._2.newlyOwned
        )
      )
    yield assertEquals(checked, Right(true))
  }

  // `cancelledJoin`, `Ownership.hs:660-678` at ee9649b0, whose scope's failure would propagate: the
  // scope ends well.
  test("cancelled joiner does not cancel a shared producer") {
    for
      queue <- single
      count <- Ref[IO].of(0)
      entered <- Deferred[IO, Unit]
      gate <- Deferred[IO, Unit]
      _ <- open(queue.workers.submitWork(0, ()))
      scope <- caught[Fault, Unit](
        queue.workers.withOwnedWork(faults)((_, _) =>
          count.update(_ + 1) >> entered.complete(()) >> gate.get.as(IO.pure(true))
        )(
          open(
            queue.workers.submitWork(0, ()).flatMap(a => queue.workers.awaitWorkAdmission(a))
          ).start
            .flatMap(joiner => entered.get >> joiner.cancel) >> gate.complete(()).void
        )
      )
      runs <- count.get
    yield
      assertEquals(scope, Right(()), "the shared producer's scope failed")
      assertEquals(runs, 1)
  }

  // `failedDrain`, `Ownership.hs:680-686` at ee9649b0.
  test("worker failure interrupts drain instead of stranding it") {
    for
      queue <- single
      _ <- open(queue.workers.submitWork(0, ()))
      result <- caught[Fault, Unit](
        queue.workers.withOwnedWork(faults)((_, _) => Raise[IO, Fault].raise(Fault.Worker))(
          IO.unit
        )
      )
    yield assertEquals(result, Left(Fault.Worker))
  }

  // `failureSignals`, `Ownership.hs:693-752` at ee9649b0. The reference's owner is held in its
  // handler of the linked failure, before its abort; here the failure cancels the owner's action,
  // and the action's finalizer holds it there. The supervised cause is the scope's result.
  test("failed workers close dependent operations but preserve the supervised cause") {
    for
      queue <- single
      entered <- Deferred[IO, Unit]
      failNow <- Deferred[IO, Unit]
      observed <- Deferred[IO, Unit]
      releaseOwner <- Deferred[IO, Unit]
      joined <- Ref[IO].of(false)
      admission <- open(queue.workers.submitWork(0, ()))
      owner <- TestControl.execute(
        caught[Fault, Unit](
          queue.workers.withOwnedWork(faults)((_, _) =>
            (entered.complete(()) >> failNow.get >> Raise[IO, Fault].raise[Fault, IO[Boolean]](
              Fault.Worker
            )).guarantee(joined.set(true))
          )(IO.never[Unit].onCancel(observed.complete(()) >> releaseOwner.get))
        )
      )
      _ <- owner.tick
      _ <- entered.get
      submit = caught[WorkClosed.type, Unit](queue.workers.submitWork(1, ()).void)
      capacity = caught[WorkClosed.type, Unit](queue.workers.awaitWorkCapacity(1))
      join = caught[WorkClosed.type, Unit](queue.workers.awaitWorkAdmission(admission))
      check = caught[WorkClosed.type, Boolean](queue.workers.canSubmit(1)).map(_.void)
      dependents <- List(submit, capacity, join).traverse(TestControl.execute(_))
      _ <- dependents.traverse_(_.tick)
      waiting <- dependents.traverse(_.results)
      _ = assertEquals(waiting, List(None, None, None), "a dependent did not wait before failure")
      _ <- failNow.complete(())
      _ <- owner.tick
      held <- observed.tryGet
      _ <- dependents.traverse_(_.tick)
      refused <- dependents.traverse(_.results)
      inHandler <- List(submit, check, join).sequence
      _ <- releaseOwner.complete(())
      _ <- owner.tick
      outcome <- owner.results
      after <- List(submit, check, join).sequence
      finished <- joined.get
    yield
      assertEquals(held, Some(()), "the owner was not held after the failure")
      assertEquals(refused, List.fill(3)(done(WorkClosed.asLeft[Unit])))
      assertEquals(
        inHandler,
        List.fill(3)(Left(WorkClosed)),
        "a dependent was admitted before the abort"
      )
      assertEquals(outcome, done(Fault.Worker.asLeft[Unit]), "the cause was replaced")
      assertEquals(after, List.fill(3)(Left(WorkClosed)))
      assert(finished, "the failed worker was not joined")
  }

  // `withOwnedWorkN` (`OwnedWork.hs:156-170` at ee9649b0): a waiter of the action's, masked as
  // under `mask_`, gives its `poll`, so the owner's cancellation lands at its blocking wait and the
  // abort follows the action's handlers. A worker's failure refuses it first, in the step that
  // fails the queue (`OwnedWork.hs:187-192`); the scope's cancellation reaches it at its wait. Not
  // a case of the reference's suites.
  for
    wait <- List(Waits.Submit, Waits.Capacity, Waits.Admission)
    cancelled <- List(false, true)
  do
    val end = if cancelled then "the scope is cancelled" else "a worker fails"
    test(s"a masked waiter in $wait inside the action that gives its poll ends when $end") {
      val program =
        for
          queue <- single
          entered <- Deferred[IO, Unit]
          waiting <- Deferred[IO, Unit]
          refused <- Deferred[IO, Either[WorkClosed.type, Unit]]
          admission <- open(queue.workers.submitWork(0, ()))
          scope <- caught[Fault, Unit](
            queue.workers.withOwnedWork(faults)((_, _) =>
              entered.complete(()) >> waiting.get >>
                (if cancelled then IO.never[IO[Boolean]]
                 else Raise[IO, Fault].raise[Fault, IO[Boolean]](Fault.Worker))
            )(
              entered.get >> IO
                .uncancelable(poll =>
                  waiting.complete(()) >> caught[WorkClosed.type, Unit](wait match
                    case Waits.Submit    => queue.workers.submit(poll)(1, ()).void
                    case Waits.Capacity  => queue.workers.awaitCapacity(poll)(1)
                    case Waits.Admission => queue.workers.awaitAdmission(poll)(admission))
                    .flatMap(refused.complete)
                )
                .void >> IO.never[Unit]
            )
          ).start
          _ <- waiting.get
          _ <- IO.whenA(cancelled)(scope.cancel)
          ended <- scope.join
          result <- ended.fold(IO.pure(none[Either[Fault, Unit]]), IO.raiseError, _.map(_.some))
          seen <- refused.tryGet
        yield (result, seen)
      (1L to 30L).toList.traverse_(seed =>
        TestControl
          .executeEmbed(program, EveryStep, Some(seedOf(seed)))
          .map(outcome =>
            assertEquals(
              outcome,
              (
                Option.unless(cancelled)(Fault.Worker.asLeft[Unit]),
                Option.unless(cancelled)(WorkClosed.asLeft[Unit])
              ),
              s"seed $seed"
            )
          )
      )
    }

  // `normalDrainJoin`, `Ownership.hs:754-779` at ee9649b0.
  test("normal drain closes new admission but completes admitted joins") {
    for
      queue <- single
      entered <- Deferred[IO, Unit]
      release <- Deferred[IO, Unit]
      admission <- open(queue.workers.submitWork(0, ()))
      owner <- TestControl.execute(
        caught[Fault, Unit](
          queue.workers.withOwnedWork(faults)((_, _) =>
            entered.complete(()) >> release.get.as(IO.pure(false))
          )(entered.get)
        )
      )
      _ <- owner.tick
      // Admission closes while the accepted operation still runs.
      closed <- caught[WorkClosed.type, Boolean](queue.workers.canSubmit(1))
      _ <- queue.close
      joiner <- TestControl.execute(open(queue.workers.awaitWorkAdmission(admission)))
      _ <- joiner.tick
      pending <- joiner.results
      _ <- release.complete(())
      _ <- owner.tick >> joiner.tick
      joined <- joiner.results
      ended <- owner.results
      again <- caught[WorkClosed.type, Unit](queue.workers.awaitWorkAdmission(admission))
    yield
      assertEquals(closed, Left(WorkClosed))
      assertEquals(pending, None, "normal drain rejected or completed a pending join")
      assertEquals(joined, done(()))
      assertEquals(ended, done(().asRight[Fault]))
      assertEquals(again, Right(()))
  }

  // `propNormalDrainJoin`, `Ownership.hs:781-786` at ee9649b0: the same across interleavings, the
  // owner's end included, which `wait owner` propagates there (`Ownership.hs:775`).
  test("normal drain closes new admission but completes admitted joins, across interleavings") {
    def drain: IO[(Either[Fault, Unit], Either[WorkClosed.type, Unit])] =
      for
        queue <- single
        entered <- Deferred[IO, Unit]
        release <- Deferred[IO, Unit]
        admission <- open(queue.workers.submitWork(0, ()))
        owner <- caught[Fault, Unit](
          queue.workers.withOwnedWork(faults)((_, _) =>
            entered.complete(()) >> release.get.as(IO.pure(false))
          )(entered.get)
        ).start
        _ <- queue.shared.await[Unit, Unit](state =>
          state.queue
            .canSubmit(1, state.closing)
            .swap
            .toOption
            .as((state, (), Readiness.Notice.Quiet))
        )(IO.pure)
        _ <- queue.close
        joiner <- open(queue.workers.awaitWorkAdmission(admission)).start
        _ <- release.complete(())
        _ <- joiner.joinWithNever
        owned <- owner.joinWithNever
        last <- caught[WorkClosed.type, Unit](queue.workers.awaitWorkAdmission(admission))
      yield (owned, last)
    (1L to 100L).toList.traverse_(seed =>
      TestControl
        .executeEmbed(drain, EveryStep, Some(seedOf(seed)))
        .map(result => assertEquals(result, (Right(()), Right(())), s"seed $seed"))
    )
  }

  // `withOwnedWorkN` (`OwnedWork.hs:140-145` at ee9649b0): a fixed group of workers shares the
  // queue, and the first failure cancels and joins the siblings before it propagates. Not a case of
  // the reference's suites, whose groups have one worker.
  test(
    "a group of workers runs its entries at once, and one's failure cancels and joins the other"
  ) {
    val program =
      for
        readiness <- Readiness.create[IO]
        shared <- Shared.create(Single(OwnedWork.empty(capacity(2)), closing = false), readiness)
        workers = OwnedWorkers(shared, Single.queue, _.closing)
        entered <- CountDownLatch[IO](2)
        sibling <- Deferred[IO, Unit]
        _ <- open(workers.submitWork(0, ()))
        _ <- open(workers.submitWork(1, ()))
        result <- caught[Fault, Unit](
          workers.withOwnedWorkN(
            OwnedWorkers.Workers.Bodies,
            faults,
            (_, _) => state => (state, Readiness.Notice.Quiet)
          )((key, _) =>
            // The sibling's marker is in place before it reaches the latch, which the failing
            // worker may pass, and fail, before the sibling returns from it.
            if key == 0 then
              entered.release >> entered.await >> Raise[IO, Fault].raise[Fault, IO[Boolean]](
                Fault.Worker
              )
            else
              (entered.release >> entered.await >> IO.never[IO[Boolean]])
                .onCancel(sibling.complete(()).void)
          )(IO.never)
        )
        cancelled <- sibling.tryGet
      yield (result, cancelled)
    (1L to 60L).toList.traverse_(seed =>
      TestControl
        .executeEmbed(program, EveryStep, Some(seedOf(seed)))
        .map(outcome => assertEquals(outcome, (Fault.Worker.asLeft[Unit], Some(())), s"seed $seed"))
    )
  }

  // A worker's cancellation while its scope is live is a fault of the queue, as the reference's
  // worker catches the asynchronous exception that interrupts it (`OwnedWork.hs:182-198` at
  // ee9649b0): the queue fails, its waiters are refused, and the scope ends with it. Not a case of
  // the reference's suites.
  test("a worker cancelled while its scope is live fails the queue and the scope") {
    val program =
      for
        queue <- single
        admission <- open(queue.workers.submitWork(0, ()))
        result <- caught[Fault, Unit](
          queue.workers.withOwnedWork(faults)((_, _) => IO.canceled >> IO.never)(IO.never)
        )
        refused <- caught[WorkClosed.type, Unit](queue.workers.awaitWorkAdmission(admission))
      yield (result, refused)
    TestControl
      .executeEmbed(program)
      .map(outcome =>
        assertEquals(outcome, (Fault.Cancelled.asLeft[Unit], WorkClosed.asLeft[Unit]))
      )
  }

  // `failedDependency`, `Ownership.hs:788-834` at ee9649b0. The parent's failure cancels the inner
  // scope's action here, where the reference's action catches it; either way the action waits, before
  // the teardown goes on, until the dependent's entry is settled and its hold released
  // (`Ownership.hs:819-831`), which only its refusal by the failed parent can bring about: a
  // dependent left waiting is not released by the teardown, and the program never ends.
  test("failed owned work releases its dependent without another fatal cause") {
    val program =
      for
        shared <- Readiness.create[IO].flatMap(Shared.create(Pair(empty, empty), _))
        parent = OwnedWorkers(shared, Pair.left, _ => false)
        dependent = OwnedWorkers(shared, Pair.right, _ => false)
        parentReady <- Deferred[IO, Unit]
        childReady <- Deferred[IO, Unit]
        gate <- Deferred[IO, Unit]
        held <- Ref[IO].of(true)
        heldAtTeardown <- Deferred[IO, Boolean]
        writes <- Ref[IO].of(0)
        admission <- open(parent.submitWork(0, ()))
        _ <- open(dependent.submitWork(0, ()))
        result <- caught[Fault, Unit](
          parent.withOwnedWork(faults)((_, _) =>
            parentReady.complete(()) >> gate.get >> Raise[IO, Fault].raise[Fault, IO[Boolean]](
              Fault.Worker
            )
          )(
            dependent.withOwnedWork(faults)((_, _) =>
              caught[WorkClosed.type, IO[Boolean]](
                childReady.complete(()) >> parent.awaitWorkAdmission(admission) >> writes
                  .update(_ + 1)
                  .as(IO.pure(false))
              ).map(_.getOrElse(IO.pure(false))).guarantee(held.set(false))
            )(
              (parentReady.get >> childReady.get >> gate.complete(()) >> IO.never[Unit]).onCancel(
                open(dependent.awaitWorkCapacity(0)) >> held.get
                  .flatMap(heldAtTeardown.complete)
                  .void
              )
            )
          )
        )
        stillHeld <- heldAtTeardown.tryGet
        count <- writes.get
      yield (result, stillHeld, count)
    TestControl
      .executeEmbed(program)
      .map((result, stillHeld, count) =>
        assertEquals(result, Left(Fault.Worker))
        assertEquals(stillHeld, Some(false), "the dependent kept its hold at the teardown")
        assertEquals(count, 0)
      )
  }

  // `simultaneousFailures` and `propSimultaneousFailures`, `propFailuresWith`
  // (`Ownership.hs:1268-1311` at ee9649b0): several producers, and a receipt, fail at once; one
  // teardown joins them all.
  List(false, true).foreach(receiptAlso =>
    val named =
      if receiptAlso then "producer and receipt failures" else "simultaneous producer failures"
    test(s"$named have one supervised teardown, across interleavings") {
      (1L to 60L).toList.traverse_(seed =>
        TestControl
          .executeEmbed(simultaneous(receiptAlso), EveryStep, Some(seedOf(seed)))
          .map((result, stopped, count) =>
            assert(result.isLeft, s"seed $seed: no failure was raised")
            assertEquals(stopped, count, s"seed $seed: a failed producer was not joined")
          )
      )
    }
  )

  def simultaneous(receiptAlso: Boolean): IO[(Either[Fault, Unit], Int, Int)] =
    val count = if receiptAlso then 3 else 2
    for
      shared <- Readiness
        .create[IO]
        .flatMap(Shared.create(Trio(empty, empty, ReceiptState.empty), _))
      left = OwnedWorkers(shared, Trio.left, _ => false)
      right = OwnedWorkers(shared, Trio.right, _ => false)
      tasks = ReceiptTasks(shared, Trio.receipts, faults)
      gate <- Deferred[IO, Unit]
      entered <- CountDownLatch[IO](count)
      joined <- Ref[IO].of(0)
      _ <- open(left.submitWork(0, ()))
      _ <- open(right.submitWork(0, ()))
      failAfterGate = (r: Raise[IO, Fault]) =>
        (entered.release >> gate.get >> r.raise[Fault, Unit](Fault.Worker)).guarantee(
          joined.update(_ + 1)
        )
      producer = (_: Int, _: Unit) => (r: Handle[IO, Fault]) ?=> failAfterGate(r).as(IO.pure(false))
      result <- caught[Fault, Unit](
        tasks.withReceiptTasks(
          ReceiptTasksSuite
            .stoppable(
              tasks.submitting(
                tasks.forkReceipt(failAfterGate(summon[Handle[IO, Fault]]))
              )
            )
            .void
            .whenA(receiptAlso) >>
            left.withOwnedWork(faults)(producer)(
              right.withOwnedWork(faults)(producer)(
                entered.await >> gate.complete(()) >> IO.never
              )
            )
        )
      )
      stopped <- joined.get
    yield (result, stopped, count)

object OwnershipSuite:
  extension [S <: AnyRef, K, V](workers: OwnedWorkers[IO, S, K, V])
    /** `atomically (submitWork …)` by a caller that is not masked. */
    def submitWork(key: K, payload: V)(using Raise[IO, WorkClosed.type]): IO[WorkAdmission[K]] =
      IO.uncancelable(poll => workers.submit(poll)(key, payload))

    /** `awaitCapacity` by a caller that is not masked. */
    def awaitWorkCapacity(key: K)(using Raise[IO, WorkClosed.type]): IO[Unit] =
      IO.uncancelable(poll => workers.awaitCapacity(poll)(key))

    /** `awaitAdmission` by a caller that is not masked. */
    def awaitWorkAdmission(admission: WorkAdmission[K])(using
        Raise[IO, WorkClosed.type]
    ): IO[Unit] =
      IO.uncancelable(poll => workers.awaitAdmission(poll)(admission))

  /** A wait of [[OwnedWorkers]] a caller can block in. */
  enum Waits derives CanEqual:
    case Submit, Capacity, Admission

  /** A fault of a test's worker or receipt, or an exception it did not expect. */
  enum Fault derives CanEqual:
    case Worker
    case Cancelled
    case Ownerless
    case Defect(cause: Throwable)

  /** How the queues and receipts of these cases tell the faults they did not raise. */
  val faults: Faults[Fault] = Faults(Fault.Defect(_), Fault.Cancelled, Fault.Ownerless)

  /** The failure of a test's own action, as the reference's `userError`. */
  case object Startup extends Exception("startup or action failure")

  type Queue = OwnedWork[Int, Unit]

  def capacity(entries: Int): WorkCapacity =
    WorkCapacity.from(entries).getOrElse(munit.Assertions.fail("capacity"))

  def empty: Queue = OwnedWork.empty(capacity(1))

  /** One queue of capacity one, and whether the node closes. */
  final case class Single(queue: Queue, closing: Boolean)

  object Single:
    val queue: Lens[Single, Queue] = Lens[Single, Queue](_.queue)(q => _.copy(queue = q))

  final case class Alone(shared: Shared[IO, Single], workers: OwnedWorkers[IO, Single, Int, Unit]):
    /** The node closes: the queue's `externallyClosing`. */
    def close: IO[Unit] =
      shared.commit(state => (state.copy(closing = true), (), Readiness.Notice.Quiet))

    /** Two submissions in one transaction, as the reference's
      * `(,) <$> submitWork … <*> submitWork …`.
      */
    def both(a: Int, b: Int): IO[(WorkAdmission[Int], WorkAdmission[Int])] =
      shared.commit(state =>
        val (first, one) = admitted(workers.submitIn(state, a, ()))
        val (second, two) = admitted(workers.submitIn(first, b, ()))
        (second, (one, two), Readiness.Notice.Quiet)
      )

  def single: IO[Alone] =
    for
      readiness <- Readiness.create[IO]
      shared <- Shared.create(Single(empty, closing = false), readiness)
    yield Alone(
      shared,
      OwnedWorkers(shared, Single.queue, _.closing)
    )

  final case class Pair(left: Queue, right: Queue)

  object Pair:
    val left: Lens[Pair, Queue] = Lens[Pair, Queue](_.left)(q => _.copy(left = q))
    val right: Lens[Pair, Queue] = Lens[Pair, Queue](_.right)(q => _.copy(right = q))

  final case class Trio(left: Queue, right: Queue, receipts: ReceiptState[IO, Fault])

  object Trio:
    val left: Lens[Trio, Queue] = Lens[Trio, Queue](_.left)(q => _.copy(left = q))
    val right: Lens[Trio, Queue] = Lens[Trio, Queue](_.right)(q => _.copy(right = q))
    val receipts: Lens[Trio, ReceiptState[IO, Fault]] =
      Lens[Trio, ReceiptState[IO, Fault]](_.receipts)(r => _.copy(receipts = r))

  def admitted[S](
      result: Either[WorkClosed.type, Option[(S, WorkAdmission[Int])]]
  ): (S, WorkAdmission[Int]) =
    result match
      case Right(Some(done)) => done
      case other             => munit.Assertions.fail(s"not admitted at once: $other")

  /** The result of a program that may raise `E`, or what it raised. */
  def caught[E, A](body: Handle[IO, E] ?=> IO[A]): IO[Either[E, A]] =
    Handle.allow[E](body.map(_.asRight[E])).rescue(e => IO.pure(e.asLeft[A]))

  /** A program on open work: its closing fails the test. */
  def open[A](body: Raise[IO, WorkClosed.type] ?=> IO[A]): IO[A] =
    caught[WorkClosed.type, A](body).flatMap(
      _.fold(_ => IO.raiseError(new AssertionError("the work closed")), IO.pure)
    )

  /** A runtime whose fibers yield every other step, the most often there is. */
  val EveryStep: IORuntimeConfig = IORuntimeConfig(1, 2)

  def seedOf(n: Long): String =
    Base64.getEncoder.encodeToString(n.toString.getBytes(StandardCharsets.UTF_8))

  /** A program that ended with `value`. */
  def done[A](value: A): Option[Outcome[Id, Throwable, A]] =
    Some(Outcome.succeeded[Id, Throwable, A](value))
