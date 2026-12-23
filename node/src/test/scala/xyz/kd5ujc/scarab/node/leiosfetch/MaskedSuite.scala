// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

import cats.effect.{Deferred, IO, Ref}
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import scala.compiletime.testing.typeChecks
import xyz.kd5ujc.scarab.network.FailsOnUncaught

import Masked.Stopped
import OwnershipSuite.{EveryStep, seedOf}
import ReceiptTasksSuite.{Blocked, blocking, gated, office, stoppable}

/** [[Masked]]: when a stop reaches a region, how often, and what is left of it otherwise. The rules
  * are those of a thread under `mask_`, which the reference takes from its runtime, so none of
  * these is a case of its suites; the cases of the receipt tasks are in [[ReceiptTasksSuite]].
  */
class MaskedSuite extends FailsOnUncaught:

  // A thread's exceptions are delivered one by one, each once: two waits side by side see one
  // cancellation once between them, and the other goes on.
  List(Blocked.Transaction, Blocked.Call).foreach(wait =>
    test(s"one cancellation ends one of two parallel waits in $wait") {
      val program =
        for
          office <- office
          release <- Deferred[IO, Unit]
          entered <- Deferred[IO, Unit]
          met <- Deferred[IO, ((Either[Stopped, Unit], Either[Stopped, Unit]), Boolean)]
          caller <- Masked.run {
            val waiting = stoppable(wait match
              case Blocked.Call => blocking(release.get)
              case Blocked.Transaction =>
                summon[Masked[IO]].atomically(office.shared)(state =>
                  Option.when(state.accepted(0))((state, (), Readiness.Notice.Quiet))
                ))
              // The one that is stopped lets the other go on.
              .flatTap(result =>
                (release.complete(()) >> office.shared.commit(state =>
                  (state.copy(accepted = Set(0)), (), Readiness.Notice.Quiet)
                )).whenA(result.isLeft)
              )
            entered.complete(()) >> IO
              .both(waiting, waiting)
              .product(summon[Masked[IO]].pending)
              .flatMap(met.complete)
              .void
          }.start
          _ <- entered.get >> caller.cancel
          (stops, left) <- met.get
        yield (List(stops._1, stops._2).count(_ == Left(Stopped.Cancelled)), left)
      (1L to 60L).toList.traverse_(seed =>
        TestControl
          .executeEmbed(program, EveryStep, Some(seedOf(seed)))
          .map(outcome => assertEquals(outcome, (1, false), s"seed $seed"))
      )
    }
  )

  // A call that ended although it was told to stop keeps its result, a value or an error, and the
  // cancellation is met at the next wait, and there only.
  List(7.asRight[OwnershipSuite.Startup.type], OwnershipSuite.Startup.asLeft[Int]).foreach(result =>
    test(s"a call that ends as it is stopped keeps its result, and the stop is pending: $result") {
      val program = (gate: Deferred[IO, Unit]) =>
        for
          entered <- Deferred[IO, Unit]
          met <- Deferred[
            IO,
            (Either[Throwable, Either[Stopped, Int]], Boolean, Either[Stopped, Unit], Boolean)
          ]
          caller <- Masked.run {
            val region = summon[Masked[IO]]
            (
              stoppable(
                blocking(
                  IO.uncancelable(_ => entered.complete(()) >> gate.get >> IO.fromEither(result))
                )
              ).attempt,
              region.pending,
              stoppable(blocking(IO.never[Unit])),
              region.pending
            ).tupled.flatMap(met.complete).void
          }.start
          _ <- entered.get >> caller.cancel
          stops <- met.get
        yield stops
      (1L to 30L).toList.traverse_(seed =>
        gated(seed)(program).map(outcome =>
          assertEquals(
            outcome,
            Some((result.map(_.asRight[Stopped]), true, Left(Stopped.Cancelled), false)),
            s"seed $seed"
          )
        )
      )
    }
  )

  // A stop has the attempt run again before it is raised: if that fails, its error is the wait's end
  // and the stop is pending.
  test("a call whose attempt fails as it is stopped keeps the error, and the stop is pending") {
    val program =
      for
        entered <- Deferred[IO, Unit]
        attempts <- Ref[IO].of(0)
        met <- Deferred[IO, (Either[Throwable, Either[Stopped, Unit]], Boolean)]
        caller <- Masked.run {
          val region = summon[Masked[IO]]
          val attempt = attempts
            .getAndUpdate(_ + 1)
            .flatMap(tried =>
              if tried == 0 then IO.none[Unit] else IO.raiseError(OwnershipSuite.Startup)
            )
          stoppable(region.blocking(attempt)(entered.complete(()) >> IO.never[Unit])).attempt
            .product(region.pending)
            .flatMap(met.complete)
            .void
        }.start
        _ <- entered.get >> caller.cancel
        ended <- met.get
      yield ended
    (1L to 30L).toList.traverse_(seed =>
      TestControl
        .executeEmbed(program, EveryStep, Some(seedOf(seed)))
        .map(ended => assertEquals(ended, (Left(OwnershipSuite.Startup), true), s"seed $seed"))
    )
  }

  // A wait ended by its own fiber's cancellation gives back the stop that had claimed it.
  test("a wait that a race of the region gives up leaves the stop pending") {
    val program = (gate: Deferred[IO, Unit]) =>
      for
        entered <- Deferred[IO, Unit]
        ending <- Deferred[IO, Unit]
        met <- Deferred[IO, Either[Stopped, Unit]]
        caller <- Masked
          .run(
            stoppable(
              blocking(
                (entered.complete(()) >> IO.never[Unit]).onCancel(ending.complete(()) >> gate.get)
              )
            ).start.flatMap(child => entered.get >> child.cancel) >>
              stoppable(blocking(IO.never[Unit])).flatMap(met.complete).void
          )
          .start
        _ <- ending.get >> caller.cancel
        stopped <- met.get
      yield stopped
    (1L to 30L).toList.traverse_(seed =>
      gated(seed)(program).map(outcome =>
        assertEquals(outcome, Some(Stopped.Cancelled.asLeft[Unit]), s"seed $seed")
      )
    )
  }

  // A region that catches its stop goes on to its end, which its caller waits for; the caller ends
  // cancelled, where the reference's thread returns.
  test("a cancelled caller waits for its region, and ends cancelled") {
    val program =
      for
        entered <- Deferred[IO, Unit]
        ended <- Ref[IO].of(false)
        caller <- Masked
          .run(
            stoppable(entered.complete(()) >> blocking(IO.never[Unit])) >> ended.set(true)
          )
          .start
        _ <- entered.get >> caller.cancel
        whole <- ended.get
        outcome <- caller.join
      yield (whole, outcome.isCanceled)
    (1L to 30L).toList.traverse_(seed =>
      TestControl
        .executeEmbed(program, EveryStep, Some(seedOf(seed)))
        .map(outcome => assertEquals(outcome, (true, true), s"seed $seed"))
    )
  }

  test("a region gives its value or its error to its caller") {
    val failure = new Exception("region")
    for
      value <- Masked.run(IO.pure(1))
      error <- Masked.run(IO.raiseError[Int](failure)).attempt
      built <- Masked.run[IO, Int](throw failure).attempt
      stopped <- stoppable(Masked.run(blocking(IO.canceled)))
      own <- Masked.run(IO.canceled.as(2))
    yield
      assertEquals(value, 1)
      assertEquals(error, Left(failure))
      assertEquals(built, Left(failure))
      assertEquals(stopped, Left(Stopped.Cancelled), "a call that cancelled itself")
      assertEquals(own, 2, "a region cancelled itself")
  }

  // What the types refuse: a submission outside a region, and, in a region, a region or a wait that
  // no stop of it would reach.
  test("a submission needs a region, and a region refuses the waits its stops do not reach") {
    assert(typeChecks("Masked.run[IO, Unit](IO.unit)"))
    assert(!typeChecks("Masked.run[IO, Unit](Masked.run[IO, Unit](IO.unit))"))
    assert(
      typeChecks(
        "(o: ReceiptTasksSuite.Office) => Masked.run[IO, Unit](o.tasks.withReceiptSubmission(IO.unit))"
      )
    )
    assert(
      !typeChecks("(o: ReceiptTasksSuite.Office) => o.tasks.withReceiptSubmission(IO.unit)")
    )
    assert(
      typeChecks("(o: ReceiptTasksSuite.Office) => o.shared.await[Unit, Unit](_ => None)(IO.pure)")
    )
    assert(
      !typeChecks(
        "(o: ReceiptTasksSuite.Office) => Masked.run[IO, Unit](o.shared.await[Unit, Unit](_ => None)(IO.pure))"
      )
    )
  }
