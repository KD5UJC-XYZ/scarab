// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, LinkOption, NoSuchFileException, Path}
import java.nio.file.attribute.BasicFileAttributes
import cats.effect.Sync
import cats.mtl.Raise
import cats.syntax.all.*
import fs2.io.file.Path as FsPath
import xyz.kd5ujc.scarab.ledger.{ConfigError, ConfigProblem, NodeError, StorageError}
import xyz.kd5ujc.scarab.plutus.PlutusVm

/** Operational isolation for databases opened under evaluation-only `--plutus-vm scalus` (ADR 0027,
  * amendment of 2026-12-14).
  *
  * Because Scalus and Scarab's own `uplc` evaluator have documented verdict differences, a database
  * opened under `--plutus-vm scalus` is durably marked with `.plutus-vm-scalus` via
  * [[AtomicFile.replace]] before storage opens, and any subsequent `--plutus-vm scarab` run
  * (follower or forger) or snapshot interchange/export (`import-scls`, `export-scls`,
  * `export-ledger-snapshot`) refuses that database under the exclusive ownership lock. Existing
  * Scarab databases carry no new file and persisted storage formats (FMT-1) remain unchanged.
  */
object PlutusVmDatabase:
  val ScalusMarkerName: String = ".plutus-vm-scalus"
  val DefaultScalusDatabase: String = "db-scalus"

  def markerPath(db: Path): Path = db.resolve(ScalusMarkerName)

  /** Whether `db` carries the `.plutus-vm-scalus` marker. Admits absence only on
    * `NoSuchFileException`; any other metadata I/O error raises [[StorageError.Io]].
    */
  def isScalusMarked[F[_]: Sync](db: Path)(using Raise[F, StorageError]): F[Boolean] =
    val marker = markerPath(db)
    Sync[F]
      .blocking {
        Either
          .catchOnly[IOException](
            Files.readAttributes(marker, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
          )
          .fold(
            {
              case _: NoSuchFileException => Right(false)
              case err                    => Left(StorageError.Io(marker.toString, err))
            },
            _ => Right(true)
          )
      }
      .flatMap {
        case Right(marked) => Sync[F].pure(marked)
        case Left(err)     => Raise[F, StorageError].raise(err)
      }

  /** Refuse opening a Scalus-marked database under `--plutus-vm scarab` (runs under the exclusive
    * database ownership lock before `ChainStorage.preflight` or storage recovery).
    */
  def admit[F[_]: Sync](db: Path, vm: PlutusVm)(using errors: Raise[F, NodeError]): F[Unit] =
    given Raise[F, StorageError] = new Raise[F, StorageError]:
      def functor = errors.functor
      def raise[E <: StorageError, A](error: E): F[A] = errors.raise(error)
    isScalusMarked[F](db).flatMap { marked =>
      if marked && vm == PlutusVm.Scarab then
        errors.raise(
          ConfigError(ConfigProblem.PlutusVmDatabaseMismatch(db, PlutusVm.Scalus, vm))
        )
      else Sync[F].unit
    }

  /** Durably record that `db` has been opened under evaluation-only `--plutus-vm scalus` via
    * [[AtomicFile.replace]] (temp file + data fsync + atomic rename + parent directory fsync) on
    * every Scalus open, so a retry after an earlier directory-sync failure never skips durability.
    * No-op for `--plutus-vm scarab`.
    */
  def mark[F[_]: Sync](db: Path, vm: PlutusVm)(using errors: Raise[F, NodeError]): F[Unit] =
    vm match
      case PlutusVm.Scarab => Sync[F].unit
      case PlutusVm.Scalus =>
        given Raise[F, StorageError] = new Raise[F, StorageError]:
          def functor = errors.functor
          def raise[E <: StorageError, A](error: E): F[A] = errors.raise(error)
        val marker = FsPath.fromNioPath(markerPath(db))
        val payload = "scalus\n".getBytes(StandardCharsets.UTF_8)
        AtomicFile.guard[F, Unit](db.toString) {
          val _ = Files.createDirectories(db)
        } *> AtomicFile.replace[F](marker, payload)
