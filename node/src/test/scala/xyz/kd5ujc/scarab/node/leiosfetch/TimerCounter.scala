// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

import cats.Applicative
import cats.effect.IO
import cats.effect.kernel.{Deferred, Fiber, Poll, Ref, Temporal, Unique}
import scala.concurrent.duration.FiniteDuration

/** `IO` 's `Temporal` whose timers are counted and never end: for a wait that must set none, or
  * must set one, whether or not it is still there when the wait ends.
  */
final class TimerCounter private (timers: Ref[IO, Int]) extends Temporal[IO]:
  private val io = IO.asyncForIO

  def created: IO[Int] = timers.get

  override def sleep(time: FiniteDuration): IO[Unit] = timers.update(_ + 1) >> IO.never

  override def applicative: Applicative[IO] = this
  override def pure[A](x: A): IO[A] = io.pure(x)
  override def flatMap[A, B](fa: IO[A])(f: A => IO[B]): IO[B] = io.flatMap(fa)(f)
  override def tailRecM[A, B](a: A)(f: A => IO[Either[A, B]]): IO[B] = io.tailRecM(a)(f)
  override def raiseError[A](e: Throwable): IO[A] = io.raiseError(e)
  override def handleErrorWith[A](fa: IO[A])(f: Throwable => IO[A]): IO[A] =
    io.handleErrorWith(fa)(f)
  override def forceR[A, B](fa: IO[A])(fb: IO[B]): IO[B] = io.forceR(fa)(fb)
  override def uncancelable[A](body: Poll[IO] => IO[A]): IO[A] = io.uncancelable(body)
  override def canceled: IO[Unit] = io.canceled
  override def onCancel[A](fa: IO[A], fin: IO[Unit]): IO[A] = io.onCancel(fa, fin)
  override def unique: IO[Unique.Token] = io.unique
  override def start[A](fa: IO[A]): IO[Fiber[IO, Throwable, A]] = io.start(fa)
  override def never[A]: IO[A] = io.never
  // Nothing under test gives up its turn itself.
  override def cede: IO[Unit] = io.unit
  override def ref[A](a: A): IO[Ref[IO, A]] = io.ref(a)
  override def deferred[A]: IO[Deferred[IO, A]] = io.deferred
  override def monotonic: IO[FiniteDuration] = io.monotonic
  override def realTime: IO[FiniteDuration] = io.realTime

object TimerCounter:
  def create: IO[TimerCounter] = IO.ref(0).map(new TimerCounter(_))
