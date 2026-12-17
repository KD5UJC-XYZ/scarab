// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{Concurrent, Ref}
import cats.effect.syntax.all.*
import cats.syntax.all.*

/** The first terminal failure is logged before shutdown is signalled. Concurrent observers of the
  * same failed connection cannot report a second fatal event. The log offers the line and never
  * waits for it to be written (ADR 0028), so a stalled log cannot hold back the stop.
  */
trait FatalReporter[F[_]]:
  def report(fault: Fatal): F[Unit]

object FatalReporter:
  def create[F[_]: Concurrent](log: Fatal => F[Unit], halt: Fatal => F[Unit]): F[FatalReporter[F]] =
    Ref.of[F, Boolean](false).map { claimed =>
      new FatalReporter[F]:
        def report(fault: Fatal): F[Unit] =
          Concurrent[F].uncancelable { _ =>
            claimed.getAndSet(true).flatMap {
              case true => Concurrent[F].unit
              // Claiming, offering the line and signalling the halt are one step with respect to
              // cancellation: offering never waits, so it runs outside `poll`, and the line is in
              // every sink whose queue had room before the halt can cancel anything. A logger
              // that fails must still wake the owner that shuts the node down.
              case false => log(fault).guarantee(halt(fault))
            }
          }
    }
