// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.lane

import cats.effect.{IO, Outcome}
import cats.effect.std.QueueSource
import cats.effect.testkit.TestControl
import cats.effect.unsafe.IORuntimeConfig
import cats.syntax.all.*
import java.nio.charset.StandardCharsets.UTF_8
import java.util.Base64
import org.scalacheck.Gen
import org.scalacheck.rng.Seed
import scala.collection.immutable.Queue as Fifo
import scala.concurrent.duration.DurationInt
import xyz.kd5ujc.scarab.network.{FailsOnUncaught, Settled}

/** The bounded hand-off against a model, a FIFO of at most its capacity (TST-6): for any sequence
  * of offers and takes, each offer is taken exactly when the model has room, each take gives the
  * model's oldest value, and nothing is lost or reordered after a `Full`. The cases are drawn from
  * fixed seeds, and each runs in the effect the suite returns, so a regression that waits fails the
  * test by its timeout instead of blocking a thread.
  */
class HandoffPropertySuite extends FailsOnUncaught:
  private enum Step:
    case Offer(value: Int)
    case Take

  private val steps: Gen[List[Step]] =
    Gen.listOf(
      Gen.frequency(3 -> Gen.choose(0, 1000).map(Step.Offer(_)), 2 -> Gen.const(Step.Take))
    )

  /** The steps run against the hand-off and its lower end: each offer's result, and each take's
    * value (a take from an empty queue is not made: it would wait).
    */
  private def run(
      handoff: Handoff[IO, Int],
      lower: QueueSource[IO, Int],
      script: List[Step]
  ): IO[List[Either[Handoff.Offered, Option[Int]]]] =
    script.traverse {
      case Step.Offer(v) => handoff.tryOffer(v).map(_.asLeft[Option[Int]])
      case Step.Take     => lower.tryTake.map(_.asRight[Handoff.Offered])
    }

  /** The model's answers to the same steps. */
  private def model(capacity: Int, script: List[Step]): List[Either[Handoff.Offered, Option[Int]]] =
    script
      .foldLeft((Fifo.empty[Int], Vector.empty[Either[Handoff.Offered, Option[Int]]])) {
        case ((held, out), Step.Offer(v)) if held.size < capacity =>
          (held.enqueue(v), out :+ Handoff.Offered.Taken.asLeft)
        case ((held, out), Step.Offer(_)) => (held, out :+ Handoff.Offered.Full.asLeft)
        case ((held, out), Step.Take) =>
          held.dequeueOption.fold((held, out :+ none[Int].asRight[Handoff.Offered])) {
            case (v, rest) => (rest, out :+ Some(v).asRight[Handoff.Offered])
          }
      }
      ._2
      .toList

  /** The cases: a capacity of 1 to 5 and a script, from each of 200 seeds. */
  private val cases: List[(Int, List[Step])] =
    (0L until 200L).toList.map(seed =>
      Gen.zip(Gen.choose(1, 5), steps).pureApply(Gen.Parameters.default, Seed(seed))
    )

  test("a hand-off answers every offer and take as a bounded FIFO of its capacity") {
    cases.traverse_ { (n, script) =>
      Handoff.Capacity(n) match
        case None => IO(fail(s"a capacity of $n is refused"))
        case Some(capacity) =>
          Handoff
            .bounded[IO, Int](capacity)
            .flatMap((handoff, lower) => run(handoff, lower, script))
            .map(got => assertEquals(got, model(n, script), s"capacity $n, steps $script"))
    }
  }

  /** A law at every capacity of 1 to 5, each with a hand-off of its own. */
  private def atEachCapacity(
      law: (Int, Handoff[IO, Int], QueueSource[IO, Int], IO[Unit]) => IO[Unit]
  ): IO[Unit] =
    (1 to 5).toList.traverse_ { n =>
      Handoff.Capacity(n) match
        case None => IO(fail(s"a capacity of $n is refused"))
        case Some(capacity) =>
          Settled(settle =>
            Handoff
              .bounded[IO, Int](capacity)
              .flatMap((handoff, lower) => law(n, handoff, lower, settle))
          )
    }

  test("a hand-off never holds more than its capacity, however many fibers wait to take") {
    atEachCapacity { (n, handoff, lower, settle) =>
      for
        takers <- lower.take.start.replicateA(n + 2)
        _ <- settle // every taker waits
        // one fiber makes these offers, and no taker runs between them
        burst <- (1 to n + 2).toList.traverse(handoff.tryOffer)
        held <- lower.size
        _ <- settle
        more <- (1 to 2).toList.traverse(v => handoff.tryOffer(n + v) <* settle)
        got <- takers.traverse(_.joinWithNever)
      yield
        assertEquals(
          burst,
          List.fill(n)(Handoff.Offered.Taken) ++ List.fill(2)(Handoff.Offered.Full),
          s"capacity $n"
        )
        assertEquals(held, n, s"capacity $n")
        assertEquals(more, List.fill(2)(Handoff.Offered.Taken), s"capacity $n")
        assertEquals(got.sorted, (1 to n + 2).toList, s"capacity $n: each value once")
    }
  }

  test("a canceled take costs a hand-off no value and no room") {
    atEachCapacity { (n, handoff, lower, settle) =>
      for
        canceled <- lower.take.start.replicateA(n + 1)
        left <- lower.take.start
        _ <- settle *> canceled.traverse_(_.cancel)
        first <- handoff.tryOffer(0)
        got <- left.joinWithNever
        offers <- (1 to n + 1).toList.traverse(handoff.tryOffer)
      yield
        assertEquals(first, Handoff.Offered.Taken, s"capacity $n")
        assertEquals(got, 0, s"capacity $n: the taker left takes it")
        assertEquals(
          offers,
          List.fill(n)(Handoff.Offered.Taken) :+ Handoff.Offered.Full,
          s"capacity $n: its whole room is free"
        )
    }
  }

  /** `race` with a hand-off of one value, under `TestControl`, for each of 200 seeds. A fiber gives
    * way after every two steps, and the seed draws which runs next, so a cancelation falls at any
    * step. The race says which way it went, and the seeds reach both.
    */
  private def bothWays(race: (Handoff[IO, Int], QueueSource[IO, Int], Long) => IO[Boolean]) =
    Handoff.Capacity(1) match
      case None => IO(fail("a capacity of 1 is refused"))
      case Some(capacity) =>
        (1L to 200L).toList
          .traverse(seed =>
            TestControl.executeEmbed(
              Handoff
                .bounded[IO, Int](capacity)
                .flatMap((handoff, lower) => race(handoff, lower, seed)),
              IORuntimeConfig(1, 2),
              Some(Base64.getEncoder.encodeToString(seed.toString.getBytes(UTF_8)))
            )
          )
          .map(went => assertEquals(went.toSet, Set(true, false)))

  test(
    "a take canceled as a value is offered has the value, or leaves it: never both, nor neither"
  ) {
    bothWays { (handoff, lower, seed) =>
      for
        had <- IO.ref(List.empty[Int])
        taker <- IO
          .uncancelable(poll => poll(lower.take).flatMap(v => had.update(v :: _)))
          .start
        (offered, _) <- handoff.tryOffer(1).both(taker.cancel)
        outcome <- taker.join
        taken <- had.get
        left <- lower.tryTakeN(None)
      yield
        assertEquals(offered, Handoff.Offered.Taken, s"seed $seed")
        assert(
          outcome match
            case Outcome.Errored(_)                        => false
            case Outcome.Succeeded(_) | Outcome.Canceled() => true
          ,
          s"seed $seed: the taker, $outcome"
        )
        assertEquals(taken ++ left, List(1), s"seed $seed: taken $taken, left $left")
        taken.nonEmpty
    }
  }

  test(
    "an offer canceled at any step is whole: the fiber that waits has the value, or none is held"
  ) {
    bothWays { (handoff, lower, seed) =>
      for
        taker <- lower.take.start
        offerer <- handoff.tryOffer(1).start
        _ <- offerer.cancel
        offered <- offerer.join.flatMap {
          case Outcome.Succeeded(answer) => answer.map(Some(_))
          case Outcome.Canceled()        => IO.none
          case Outcome.Errored(e)        => IO.raiseError(e)
        }
        // the clock moves only when no fiber can run, so the taker has ended here, or waits; an end
        // that is not a value fails the test, and is not taken for the wait
        got <- taker.join
          .map(Some(_))
          .timeoutTo(1.second, IO.none)
          .flatMap(
            _.traverse(_.embed(IO.raiseError(new IllegalStateException("the taker is canceled"))))
          )
        held <- lower.tryTake
        // a taker that still waits takes the next value
        _ <- IO.whenA(got.isEmpty)(
          (handoff.tryOffer(2), taker.joinWithNever).flatMapN((answer, value) =>
            IO(assertEquals((answer, value), (Handoff.Offered.Taken, 2), s"seed $seed: the next"))
          )
        )
      yield
        assertEquals(held, None, s"seed $seed: held, with a fiber waiting; the offer, $offered")
        assert(got.forall(_ == 1), s"seed $seed: $got")
        assert(offered.forall(_ == Handoff.Offered.Taken), s"seed $seed: the offer, $offered")
        assert(offered.isEmpty || got.nonEmpty, s"seed $seed: taken, and not delivered")
        got.nonEmpty
    }
  }
