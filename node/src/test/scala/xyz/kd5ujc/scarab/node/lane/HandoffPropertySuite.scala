// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.lane

import cats.effect.IO
import cats.effect.std.QueueSource
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import munit.ScalaCheckSuite
import org.scalacheck.{Gen, Prop}
import scala.collection.immutable.Queue as Fifo

/** The bounded hand-off against a model, a FIFO of at most its capacity (TST-6): for any sequence
  * of offers and takes, each offer is taken exactly when the model has room, each take gives the
  * model's oldest value, and nothing is lost or reordered after a `Full`.
  */
class HandoffPropertySuite extends ScalaCheckSuite:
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

  property("a hand-off answers every offer and take as a bounded FIFO of its capacity") {
    Prop.forAll(Gen.choose(1, 5), steps) { (n, script) =>
      Handoff.Capacity(n) match
        case None => Prop.falsified
        case Some(capacity) =>
          val got = Handoff
            .bounded[IO, Int](capacity)
            .flatMap((handoff, lower) => run(handoff, lower, script))
            .unsafeRunSync()
          Prop(got == model(n, script))
    }
  }
