// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.Monad
import cats.effect.{ExitCode, Ref}
import cats.syntax.all.*
import xyz.kd5ujc.scarab.ledger.StorageError
import xyz.kd5ujc.scarab.storage.LeiosStoreError

/** The faults a run said it stops for, from before its stores are opened until they are closed:
  * each is said once, whoever finds it, and the first decides how the process exits.
  *
  * A store may fail as it is closed, once the run's end is settled and its reporter
  * ([[FatalReporter]]) has gone, or after another fault was reported: that is told here
  * ([[closing]]), at whatever the run ended with, a cancellation included.
  */
private[node] final class RunFaults[F[_]: Monad] private (
    said: Ref[F, Vector[Fatal]],
    say: Fatal => F[Unit]
):
  /** `fault` said, and kept as said once it is. */
  def log(fault: Fatal): F[Unit] = say(fault) *> said.update(_ :+ fault)

  /** `fault`, of a store being closed: said, and `stopped` run, unless it was said before, also by
    * one of the writes that the failed one stopped.
    */
  def closing(stopped: Fatal => F[Unit])(fault: Fatal): F[Unit] =
    said.get
      .map(_.map(RunFaults.origin).contains(RunFaults.origin(fault)))
      .ifM(Monad[F].unit, log(fault) *> stopped(fault))

  /** How the process exits after a run that ended with `code`: as the first fault asks. */
  def exit(code: ExitCode): F[ExitCode] =
    said.get.map(_.headOption.fold(code)(Main.FaultExitCode(_)))

private[node] object RunFaults:
  /** The failure behind `fault`: that of the write which stopped the Leios store's writer, where
    * `fault` is of a write refused for it.
    */
  @annotation.tailrec
  private def origin(fault: Fatal): Fatal = fault match
    case Fatal.Storage(StorageError.LeiosStore(LeiosStoreError.WriterStopped(cause))) =>
      origin(Fatal.Storage(StorageError.LeiosStore(cause)))
    case other => other

  /** None yet; `say` offers a fault's line to the log. */
  def create[F[_]: Monad: Ref.Make](say: Fatal => F[Unit]): F[RunFaults[F]] =
    Ref.of[F, Vector[Fatal]](Vector.empty).map(new RunFaults(_, say))
