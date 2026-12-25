// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

import cats.effect.IO
import cats.effect.kernel.{Fiber, Ref}
import cats.syntax.all.*
import scala.concurrent.duration.FiniteDuration

/** `IO` 's `Temporal` whose timers are counted: those set, for how long, and those still set, that
  * nobody cancelled. The first timer ends when `firstEnds` does, and no later one ends; the first
  * reading of the clock waits for `firstRead` after it is taken, and the first fiber started waits
  * for `firstStart` before it runs. For a wait that must set none or one, for the time left, and
  * must leave none behind.
  */
final class TimerCounter private (
    timers: Ref[IO, List[FiniteDuration]],
    live: Ref[IO, Int],
    reads: Ref[IO, Int],
    starts: Ref[IO, Int],
    firstEnds: IO[Unit],
    firstRead: IO[Unit],
    firstStart: IO[Unit]
) extends DelegatingTemporal:
  def created: IO[Int] = timers.get.map(_.size)

  /** How long each timer was set for, the first first. */
  def armed: IO[List[FiniteDuration]] = timers.get.map(_.reverse)

  def outstanding: IO[Int] = live.get

  override def sleep(time: FiniteDuration): IO[Unit] =
    IO.uncancelable(poll =>
      timers
        .getAndUpdate(time :: _)
        .flatMap(before =>
          live.update(_ + 1) >> poll(if before.isEmpty then firstEnds else IO.never)
            .guarantee(live.update(_ - 1))
        )
    )

  override def monotonic: IO[FiniteDuration] =
    reads.getAndUpdate(_ + 1).flatMap(n => super.monotonic <* firstRead.whenA(n == 0))

  override def start[A](fa: IO[A]): IO[Fiber[IO, Throwable, A]] =
    starts.getAndUpdate(_ + 1).flatMap(n => super.start(firstStart.whenA(n == 0) >> fa))

object TimerCounter:
  /** Timers that never end, and a clock that does not wait. */
  def create: IO[TimerCounter] = make(IO.never, IO.unit, IO.unit)

  /** The first timer ends when `ends` does, whatever it was set for. */
  def endingFirst(ends: IO[Unit]): IO[TimerCounter] = make(ends, IO.unit, IO.unit)

  /** The first reading of the clock is held until `held` ends. */
  def holdingFirstRead(held: IO[Unit]): IO[TimerCounter] = make(IO.never, held, IO.unit)

  /** The first fiber started runs once `held` ends. */
  def holdingFirstStart(held: IO[Unit]): IO[TimerCounter] = make(IO.never, IO.unit, held)

  private def make(
      firstEnds: IO[Unit],
      firstRead: IO[Unit],
      firstStart: IO[Unit]
  ): IO[TimerCounter] =
    (IO.ref(List.empty[FiniteDuration]), IO.ref(0), IO.ref(0), IO.ref(0)).mapN(
      new TimerCounter(_, _, _, _, firstEnds, firstRead, firstStart)
    )
