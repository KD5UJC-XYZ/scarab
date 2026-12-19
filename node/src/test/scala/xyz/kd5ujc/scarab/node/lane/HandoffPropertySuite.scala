// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.lane

import cats.effect.IO
import cats.effect.std.QueueSource
import cats.syntax.all.*
import munit.CatsEffectSuite
import org.scalacheck.Gen
import org.scalacheck.rng.Seed
import scala.collection.immutable.Queue as Fifo

/** The bounded hand-off against a model, a FIFO of at most its capacity (TST-6): for any sequence
  * of offers and takes, each offer is taken exactly when the model has room, each take gives the
  * model's oldest value, and nothing is lost or reordered after a `Full`. The cases are drawn from
  * fixed seeds, and each runs in the effect the suite returns, so a regression that waits fails the
  * test by its timeout instead of blocking a thread.
  */
class HandoffPropertySuite extends CatsEffectSuite:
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
