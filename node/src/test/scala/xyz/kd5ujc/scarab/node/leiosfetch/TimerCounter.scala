// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

import cats.effect.IO
import cats.syntax.all.*
import cats.effect.kernel.Ref
import scala.concurrent.duration.FiniteDuration

/** `IO` 's `Temporal` whose timers never end and are counted: those set, and those still set, that
  * nobody cancelled. For a wait that must set none or one, and must leave none behind.
  */
final class TimerCounter private (set: Ref[IO, Int], live: Ref[IO, Int]) extends DelegatingTemporal:
  def created: IO[Int] = set.get
  def outstanding: IO[Int] = live.get

  override def sleep(time: FiniteDuration): IO[Unit] =
    IO.uncancelable(poll =>
      set.update(_ + 1) >> live.update(_ + 1) >> poll(IO.never[Unit]).onCancel(live.update(_ - 1))
    )

object TimerCounter:
  def create: IO[TimerCounter] = (IO.ref(0), IO.ref(0)).mapN(new TimerCounter(_, _))
