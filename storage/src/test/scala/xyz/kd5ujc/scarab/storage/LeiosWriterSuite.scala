// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import cats.effect.{FiberIO, IO, Outcome, Ref}
import cats.effect.testkit.TestControl
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import scala.util.control.NoStackTrace
import xyz.kd5ujc.scarab.network.FailsOnUncaught

/** The queue of the Leios store's writer, as `submitJob` and `startWriter` have it
  * (`Storage/LeiosDB/Impl/SQLite/WriteQueue.hs:105-155`, `Impl/SQLite.hs:237-351` at
  * ouroboros-consensus ee9649b0). The reference has no test of its own of either; its cases of what
  * a write's receipt waits for are in [[LeiosStoreSuite]] and [[LeiosDbCasesSuite]].
  *
  * Most run under `TestControl`: once nothing more can run, whoever has not gone on waits.
  */
class LeiosWriterSuite extends FailsOnUncaught:
  import LeiosStoreSuite.{attempt, ok}
  import LeiosWriterSuite.*

  /** A writer of a queue of `depth`, and the jobs it has served, in order. */
  private final case class Rig(writer: LeiosWriter[IO], served: Ref[IO, Vector[Int]]):
    /** Submit job `i`, which first runs `first`: its promise once it is accepted. */
    def submit(i: Int, first: IO[Unit] = IO.unit): IO[LeiosPromise[IO, Int]] =
      IO.uncancelable(poll => ok(writer.submit(poll)(job(i, first))))

    def trySubmit(i: Int): IO[LeiosSubmission[IO, Int]] = ok(writer.trySubmit(job(i, IO.unit)))

    def job(i: Int, first: IO[Unit]): IO[Int] = (first *> served.update(_ :+ i)).as(i)

    /** Job `i`, which the writer has taken and serves until it is let go. */
    def held(i: Int): IO[Held] =
      (IO.deferred[Unit], IO.deferred[Unit]).flatMapN((taken, open) =>
        submit(i, taken.complete(()) *> open.get).map(Held(taken.get, open.complete(()).void, _))
      )

  private def rig(depth: Int): IO[Rig] =
    (LeiosWriter.start[IO](depth), IO.ref(Vector.empty[Int])).mapN(Rig.apply)

  /** `depth` jobs queued behind one that the writer serves until it is let go. */
  private def full(depth: Int): IO[(Rig, Held)] =
    for
      r <- rig(depth)
      held <- r.held(0)
      _ <- held.taken
      _ <- (1 to depth).toVector.traverse_(r.submit(_))
    yield (r, held)

  /** Whether `started` has ended once nothing more can run: the clock moves only then. */
  private def ends[A](started: FiberIO[A]): IO[Option[Outcome[IO, Throwable, A]]] =
    started.join.map(_.some).timeoutTo(quiet, IO.none)

  /** `body` started, once it has come to where it waits. */
  private def waits[A](body: IO[A]): IO[FiberIO[A]] =
    body.start.flatTap(ends(_).map(ended => assertEquals(ended, None)))

  private def controlled[A](body: IO[A]): IO[A] = TestControl.executeEmbed(body)

  test("the queue holds the reference's 29 jobs besides the one served, and the next one waits") {
    assertEquals(LeiosWriter.Depth, 29)
    controlled(
      for
        (r, held) <- full(LeiosWriter.Depth)
        offered <- r.trySubmit(30)
        next <- r.submit(30).start
        waiting <- ends(next)
        _ <- held.open
        promise <- next.joinWithNever
        given_ <- ok(promise.await)
        served <- r.served.get
        _ <- ok(r.writer.shutdown)
      yield
        assert(isFull(offered))
        assertEquals(waiting, None)
        assertEquals(given_, 30)
        assertEquals(served, (0 to 30).toVector, "the job offered was not queued")
    )
  }

  test("a slot is free as the writer takes its job, not as the job is done") {
    controlled(
      for
        r <- rig(1)
        first <- r.held(0)
        _ <- first.taken
        second <- r.held(1)
        third <- r.submit(2).start
        waiting <- ends(third)
        _ <- first.open *> second.taken
        // the second is being served, and does not end
        accepted <- ends(third)
        served <- r.served.get
        _ <- second.open *> ok(r.writer.shutdown)
        after <- r.served.get
      yield
        assertEquals(waiting, None)
        assert(accepted.exists(_.isSuccess))
        assertEquals(served, Vector(0))
        assertEquals(after, Vector(0, 1, 2))
    )
  }

  test("jobs are served in the order they were submitted in, those that had to wait too") {
    controlled(
      for
        (r, held) <- full(2)
        waiting <- (3 to 8).toVector.traverse(i => waits(r.submit(i)))
        offered <- r.trySubmit(9)
        _ <- held.open
        promises <- waiting.traverse(_.joinWithNever)
        given_ <- promises.traverse(p => ok(p.await))
        // there is room again
        last <- r.trySubmit(10)
        _ <- ok(r.writer.shutdown)
        served <- r.served.get
      yield
        assert(isFull(offered))
        assert(!isFull(last))
        assertEquals(given_, (3 to 8).toVector)
        assertEquals(served, (0 to 8).toVector :+ 10)
    )
  }

  test("a submission stopped while it waits is never served, and those behind it move up") {
    controlled(
      for
        (r, held) <- full(1)
        waiting <- (2 to 4).toVector.traverse(i => waits(r.submit(i)))
        _ <- waiting.get(1).traverse_(_.cancel)
        _ <- held.open
        ended <- waiting.traverse(_.join.map(_.isSuccess))
        _ <- ok(r.writer.shutdown)
        served <- r.served.get
      yield
        assertEquals(ended, Vector(true, false, true))
        assertEquals(served, Vector(0, 1, 2, 4))
    )
  }

  test("a submission stopped while it waits takes no slot from those behind it") {
    controlled(
      for
        r <- rig(1)
        first <- r.held(0)
        _ <- first.taken
        second <- r.held(1)
        stopped <- waits(r.submit(2))
        behind <- waits(r.submit(3))
        _ <- stopped.cancel
        // the second is being served, and its slot is the only one free
        _ <- first.open *> second.taken
        accepted <- ends(behind)
        _ <- second.open *> ok(r.writer.shutdown)
        served <- r.served.get
      yield
        assert(accepted.exists(_.isSuccess))
        assertEquals(served, Vector(0, 1, 3))
    )
  }

  test("a submission stopped as it is let in is served if and only if it gave its promise") {
    // on the real scheduler: the stop and the room come at once, in either order
    (0 until 500).toVector
      .traverse(_ =>
        for
          (r, held) <- full(1)
          accepted <- IO.ref(false)
          waiting <- IO
            .uncancelable(poll =>
              ok(r.writer.submit(poll)(r.job(2, IO.unit))) *> accepted.set(true)
            )
            .start
          behind <- r.submit(3).start
          _ <- IO.both(held.open, waiting.cancel)
          _ <- behind.joinWithNever
          _ <- ok(r.writer.shutdown)
          outcome <- (accepted.get, r.served.get).tupled
        yield
          assertEquals(outcome._2.contains(2), outcome._1)
          assert(outcome._2.contains(3))
          outcome._1
      )
      .void
  }

  test("an accepted job is served though its submitter stops waiting for it, and gives it to all") {
    controlled(
      for
        r <- rig(2)
        held <- r.held(0)
        waiting <- ok(held.promise.await).start
        _ <- waiting.cancel
        _ <- held.open
        // twice, and from another fiber than the submitter's
        given_ <- ok(held.promise.await).both(ok(held.promise.await))
        _ <- ok(r.writer.shutdown)
      yield assertEquals(given_, (0, 0))
    )
  }

  /** What a submission gives, by [[LeiosWriter.submit]] and by [[LeiosWriter.trySubmit]], before
    * anything that is held is let go: none where it still waits.
    */
  private def refusals(r: Rig): IO[Vector[Option[Either[LeiosStoreError, Unit]]]] =
    Vector(
      IO.uncancelable(poll => attempt(r.writer.submit(poll)(r.job(90, IO.unit)))).map(_.void),
      attempt(r.writer.trySubmit(r.job(91, IO.unit))).map(_.void)
    ).traverse(_.start.flatMap(ends(_)).flatMap(_.traverse(_.embedNever)))

  private val closed = Vector.fill(2)(Some(Left(LeiosStoreError.Closed)))

  test("a shutdown serves what was accepted before it, and a submission after it is refused") {
    controlled(
      for
        r <- rig(3)
        held <- r.held(0)
        _ <- held.taken
        accepted <- r.submit(1)
        stopping <- waits(ok(r.writer.shutdown))
        during <- refusals(r)
        _ <- held.open *> stopping.joinWithNever
        first <- attempt(accepted.await)
        later <- refusals(r)
        served <- r.served.get
        _ <- ok(r.writer.shutdown)
        failure <- r.writer.failure.map(_.some).timeoutTo(quiet, IO.none)
      yield
        assertEquals((during, later), (closed, closed))
        assertEquals(first, Right(1))
        assertEquals(served, Vector(0, 1))
        assertEquals(failure, None, "a shutdown is no failure")
    )
  }

  test("a shutdown of a full queue serves what waited before it too, and nothing after") {
    controlled(
      for
        (r, held) <- full(1)
        before <- waits(r.submit(2))
        canceled <- waits(r.submit(3))
        stopping <- waits(ok(r.writer.shutdown))
        again <- waits(ok(r.writer.shutdown))
        during <- refusals(r)
        _ <- canceled.cancel *> held.open
        _ <- stopping.joinWithNever *> again.joinWithNever
        waited <- before.joinWithNever.flatMap(p => attempt(p.await))
        served <- r.served.get
      yield
        assertEquals(during, closed)
        assertEquals(waited, Right(2))
        assertEquals(served, Vector(0, 1, 2))
    )
  }

  test("a shutdown raises the failure of a job accepted before it, which nobody was told of") {
    val cause = LeiosStoreError.HashLength(3)
    def failing(r: Rig, gate: IO[Unit]) =
      IO.uncancelable(poll => ok(r.writer.submit(poll)(gate *> cause.raise[IO, Int])))
    controlled(
      for
        gate <- IO.deferred[Unit]
        r <- rig(2)
        _ <- failing(r, gate.get)
        queued <- r.submit(1)
        stopping <- waits(attempt(r.writer.shutdown))
        _ <- gate.complete(())
        during <- stopping.joinWithNever
        other <- attempt(queued.await)
        // failed before the shutdown: raised unless someone reported it, whoever waited for it
        untold <- rig(2)
        _ <- failing(untold, IO.unit).flatMap(p => attempt(p.await))
        _ <- untold.writer.failure
        before <- attempt(untold.writer.shutdown)
        told <- rig(2)
        _ <- failing(told, IO.unit) *> told.writer.failure *> told.writer.failureReported
        quietly <- attempt(told.writer.shutdown)
      yield
        assertEquals(during, Left(cause))
        assertEquals(other, Left(LeiosStoreError.WriterStopped(cause)))
        assertEquals(before, Left(cause))
        assertEquals(quietly, Right(()))
    )
  }

  test("a failed job stops the writer: the jobs queued, waiting and later are told why") {
    val cause = LeiosStoreError.HashLength(3)
    val stopped = Left(LeiosStoreError.WriterStopped(cause))
    controlled(
      for
        r <- rig(2)
        gate <- IO.deferred[Unit]
        failing <- IO.uncancelable(poll =>
          ok(
            r.writer.submit(poll)(gate.get *> cause.raise[IO, Int])
          )
        )
        queued <- (1 to 2).toVector.traverse(r.submit(_))
        waiting <- waits(attempt(r.writer.awaited(r.job(3, IO.unit))))
        stopping <- waits(attempt(r.writer.shutdown))
        _ <- gate.complete(())
        // the node's supervision learns of it with nobody waiting for the job, and reports it
        failure <- r.writer.failure <* r.writer.failureReported
        own <- attempt(failing.await)
        others <- queued.traverse(p => attempt(p.await))
        waited <- waiting.joinWithNever
        later <- attempt(r.writer.awaited(r.job(4, IO.unit)))
        offered <- attempt(r.writer.trySubmit(r.job(5, IO.unit)))
        _ <- stopping.joinWithNever *> ok(r.writer.shutdown)
        served <- r.served.get
      yield
        assertEquals(failure, cause)
        assertEquals(own, Left(cause))
        assertEquals(others, Vector.fill(2)(stopped))
        assertEquals(Vector(waited, later), Vector.fill(2)(stopped))
        assertEquals(offered.left.toOption, stopped.left.toOption)
        assertEquals(served, Vector.empty)
    )
  }

  test("an exception of a job is the store's failure, and stops the writer") {
    object Broken extends RuntimeException with NoStackTrace
    controlled(
      for
        r <- rig(2)
        own <- attempt(r.writer.awaited(IO.raiseError[Int](Broken)))
        thrown <- rig(2).flatMap(o => attempt(o.writer.awaited[Int](throw Broken)))
        failure <- r.writer.failure
      yield
        assertEquals(own, Left(LeiosStoreError.Io(Broken)))
        assertEquals(thrown, Left(LeiosStoreError.Io(Broken)))
        assertEquals(failure, LeiosStoreError.Io(Broken))
    )
  }

object LeiosWriterSuite:
  import scala.concurrent.duration.*

  /** A time that passes under `TestControl` only once nothing else can run. */
  private val quiet = 1.second

  /** A job the writer serves until it is let go: when it has taken it, and its promise. */
  private final case class Held(taken: IO[Unit], open: IO[Unit], promise: LeiosPromise[IO, Int])

  private def isFull[A](offered: LeiosSubmission[IO, A]): Boolean = offered match
    case LeiosSubmission.Full()      => true
    case LeiosSubmission.Accepted(_) => false
