// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

import cats.data.EitherT
import cats.effect.{Deferred, IO, Ref}
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import scala.compiletime.testing.typeChecks
import xyz.kd5ujc.scarab.network.FailsOnUncaught

import Masked.Stopped
import MaskedSuite.*
import OwnershipSuite.{EveryStep, Startup, seedOf}
import ReceiptTasksSuite.{blocking, gated}

/** [[Masked]]: when a stop reaches a region, and how the region ends. The rules are those of a
  * thread under `mask_`, which the reference takes from its runtime, so none of these is a case of
  * its suites; the cases of the receipt tasks are in [[ReceiptTasksSuite]].
  */
class MaskedSuite extends FailsOnUncaught:

  // A call that ended although it was told to stop keeps its result, a value or an error, and the
  // stop ends the next wait.
  List(7.asRight[Startup.type], Startup.asLeft[Int]).foreach(result =>
    test(s"a call that ends as it is stopped keeps its result, and the next is stopped: $result") {
      val program = (gate: Deferred[IO, Unit]) =>
        for
          entered <- Deferred[IO, Unit]
          met <- Deferred[IO, Either[Startup.type, Int]]
          went <- Ref[IO].of(false)
          caller <- Masked
            .run(
              blocking(
                IO.uncancelable(_ => entered.complete(()) >> gate.get >> IO.fromEither(result))
              ).map(_.asRight[Startup.type])
                .recover { case Startup => Startup.asLeft[Int] }
                .flatMap(met.complete) >> blocking(IO.never[Unit]) >> went.set(true)
            )
            .start
          _ <- entered.get >> caller.cancel
          kept <- met.get
          on <- went.get
        yield (kept, on)
      (1L to 30L).toList.traverse_(seed =>
        gated(seed)(program).map(outcome =>
          assertEquals(outcome, Some((result, false)), s"seed $seed")
        )
      )
    }
  )

  // A stop has the attempt run again: a typed refusal it meets there is the wait's end, as
  // `waitForBodyCapacity` throws `WorkClosed` (`Client/Replies.hs:603-615` at ee9649b0). The stop
  // ends the next wait, and a refusal that leaves the region reaches its caller.
  test("a refusal in the effect's own error is kept, and no caller waits for ever") {
    val program =
      for
        entered <- Deferred[IO, Unit]
        attempts <- Ref[IO].of(0)
        met <- Deferred[IO, Either[Refused.type, Unit]]
        attempt = EitherT(
          attempts.getAndUpdate(_ + 1).map(n => Either.cond(n == 0, none[Unit], Refused))
        )
        caller <- Masked
          .run[Refusing, Unit](
            EitherT.liftF(
              summon[Masked[Refusing]]
                .blocking(attempt)(EitherT.liftF(entered.complete(()) >> IO.never[Unit]))
                .value
                .flatMap(met.complete)
            ) >> summon[Masked[Refusing]]
              .blocking(EitherT.pure[IO, Refused.type](none[Unit]))(EitherT.liftF(IO.never))
          )
          .value
          .start
        _ <- entered.get >> caller.cancel
        refused <- met.get
        left <- Masked.run[Refusing, Unit](EitherT.leftT(Refused)).value
      yield (refused, left)
    (1L to 30L).toList.traverse_(seed =>
      TestControl
        .executeEmbed(program, EveryStep, Some(seedOf(seed)))
        .map(outcome => assertEquals(outcome, (Left(Refused), Left(Refused)), s"seed $seed"))
    )
  }

  test("a cancelled caller waits for its region, and ends cancelled") {
    val program =
      for
        entered <- Deferred[IO, Unit]
        ended <- Ref[IO].of(false)
        caller <- Masked
          .run((entered.complete(()) >> blocking(IO.never[Unit])).guarantee(ended.set(true)))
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
    for
      value <- Masked.run(IO.pure(1))
      error <- Masked.run(IO.raiseError[Int](Startup)).attempt
      built <- Masked.run[IO, Int](throw Startup).attempt
      stopped <- Masked.run(blocking(IO.canceled))
      own <- Masked.run(IO.canceled.as(2))
    yield
      assertEquals(value, Right(1))
      assertEquals(error, Left(Startup))
      assertEquals(built, Left(Startup))
      assertEquals(stopped, Left(Stopped.Cancelled), "a call that cancelled itself")
      assertEquals(own, Right(2), "a region cancelled itself")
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

object MaskedSuite:
  /** A refusal that the effect itself carries, not an exception. */
  case object Refused derives CanEqual

  type Refusing[A] = EitherT[IO, Refused.type, A]
