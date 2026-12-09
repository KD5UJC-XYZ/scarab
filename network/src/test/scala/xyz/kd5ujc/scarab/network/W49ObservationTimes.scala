// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import cats.effect.{Deferred, IO, Outcome}
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import scala.concurrent.duration.*

/** Release the native workload's inputs at their recorded offsets on TestControl's clock. */
object W49ObservationTimes:
  def replay[A](times: Vector[FiniteDuration])(
      run: (FiniteDuration => IO[Unit]) => IO[A]
  ): IO[A] =
    val offsets = times.distinct.sorted
    for
      signals <- offsets.traverse(t => Deferred[IO, Unit].tupleLeft(t))
      gates = signals.toMap
      control <- TestControl.execute(run(t => gates(t).get))
      _ <- control.tick
      _ <- signals.foldLeftM(Duration.Zero: FiniteDuration) { case (previous, (time, gate)) =>
        val advance = control.advanceAndTick(time - previous).whenA(time > previous)
        (advance *> gate.complete(()) *> control.tick).as(time)
      }
      _ <- control.tickAll
      outcome <- control.results
      result <- outcome match
        case Some(Outcome.Succeeded(value)) => IO.pure(value)
        case Some(Outcome.Errored(error))   => IO.raiseError(error)
        case other => IO.raiseError(new AssertionError(s"native workload did not finish: $other"))
    yield result
