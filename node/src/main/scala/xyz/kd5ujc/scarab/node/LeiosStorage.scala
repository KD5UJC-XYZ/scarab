// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{Async, Resource}
import cats.mtl.Raise
import fs2.io.file.Path
import xyz.kd5ujc.scarab.ledger.{ConfigError, ConfigProblem, StorageError}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import xyz.kd5ujc.scarab.storage.{
  LeiosBackground,
  LeiosStore,
  LeiosStoreError,
  LeiosStoreLocks,
  RocksLeiosStore
}

/** The endorser-block store for the lifetime of the node, as W49 runs with its LeiosDB handle
  * inside `llrnWithLeiosDB` (ouroboros-consensus d6856cd1 `Ouroboros/Consensus/Node.hs:530`).
  */
private[node] object LeiosStorage:
  /** Where the store lives in the node's database directory: one RocksDB database in place of the
    * reference's `leios.vol.db` and `leios.imm.db` ([[RocksLeiosStore]]).
    */
  def directory(db: Path): Path = db / "leios"

  /** The endorser-block store a run opens ([[follows]]): none, a release build's; or the one on
    * disk at [[directory]] of the database directory `db`.
    */
  enum Plan:
    case NoStore
    case OnDisk(db: Path)

  /** The W49 node opens an on-disk LeiosDB beside its chain database (ouroboros-consensus d6856cd1
    * `Ouroboros/Consensus/Node.hs:1315-1321`). A release build opens none. Scarab needs a database
    * directory for the closure a certifying block applies.
    */
  def follows(build: ReferenceBuild, db: Option[Path]): Either[ConfigError, Plan] =
    build match
      case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 => Right(Plan.NoStore)
      case ReferenceBuild.Leios =>
        db.map(Plan.OnDisk(_)).toRight(ConfigError(ConfigProblem.LeiosStoreRequired(build)))

  /** The store `plan` names ([[follows]]), opened for the resource's life, or none. `locks` is the
    * process's instance ([[LeiosStoreLocks]]); a failed open raises [[StorageError.LeiosStore]]
    * with the store's typed cause. A failed write that nobody reported is given to `canceled` where
    * the store is released because its run was canceled ([[RocksLeiosStore.resource]]).
    */
  def resource[F[_]: Async](
      plan: Plan,
      locks: LeiosStoreLocks[F],
      canceled: Option[StorageError => F[Unit]] = None
  )(using
      Raise[F, StorageError]
  ): Resource[F, Option[LeiosStore[F]]] =
    plan match
      case Plan.NoStore => Resource.pure(None)
      case Plan.OnDisk(db) =>
        RocksLeiosStore
          .resource[F](
            directory(db),
            locks,
            canceled.map(_.compose(StorageError.LeiosStore(_)))
          )(using Async[F], lifted[F])
          .map(Some(_))

  /** The store's errors as the node's ([[StorageError.LeiosStore]], [[LeiosBackground.lifted]]). */
  def lifted[F[_]](using Raise[F, StorageError]): Raise[F, LeiosStoreError] =
    LeiosBackground.lifted[F]
