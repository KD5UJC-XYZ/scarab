// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{Async, Ref, Sync}
import cats.effect.syntax.all.*
import cats.syntax.all.*

/** The first terminal failure is logged before shutdown is signalled. Concurrent observers of the
  * same failed connection cannot report a second fatal event. The log offers the line and never
  * waits for it to be written (ADR 0028), so a stalled log cannot hold back the stop.
  */
trait FatalReporter[F[_]]:
  def report(fault: Fatal): F[Unit]

object FatalReporter:
  def create[F[_]: Async](log: Fatal => F[Unit], halt: Fatal => F[Unit]): F[FatalReporter[F]] =
    Ref.of[F, Boolean](false).map { claimed =>
      new FatalReporter[F]:
        def report(fault: Fatal): F[Unit] =
          Async[F].uncancelable { _ =>
            claimed.getAndSet(true).flatMap {
              case true => Async[F].unit
              // Claiming, offering the line and signalling the halt are one step with respect to
              // cancellation: offering never waits, so it runs outside `poll`, and the line is in
              // every sink whose queue had room before the halt can cancel anything. A logger
              // that fails must still wake the owner that shuts the node down, one that throws
              // while it builds its effect too, which is why the effect is built inside the guarantee.
              case false => Sync[F].defer(log(fault)).guarantee(halt(fault))
            }
          }
    }
