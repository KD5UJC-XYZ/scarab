// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{Async, Resource}
import cats.mtl.Raise
import fs2.io.file.Path
import xyz.kd5ujc.scarab.ledger.{ConfigError, ConfigProblem, StorageError}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import xyz.kd5ujc.scarab.storage.{
  AdmittedDatabase,
  DatabasePlace,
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
  def directory(db: Path): Path = DatabasePlace.Leios.in(db)

  /** Whether `build` keeps an endorser-block store: the W49 node opens an on-disk LeiosDB beside
    * its chain database (ouroboros-consensus d6856cd1 `Ouroboros/Consensus/Node.hs:1315-1321`),
    * 11.1 and 11.2 none.
    */
  private def keepsStore(build: ReferenceBuild): Boolean = build match
    case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 => false
    case ReferenceBuild.Leios | ReferenceBuild.Release12_0       => true

  /** Refuse a run whose build keeps an endorser-block store and that has no database directory for
    * the closure a certifying block applies.
    */
  def follows(build: ReferenceBuild, db: Option[Path]): Either[ConfigError, Unit] =
    Either.cond(
      !keepsStore(build) || db.isDefined,
      (),
      ConfigError(ConfigProblem.LeiosStoreRequired(build))
    )

  /** The store of the database `db` ([[directory]]), opened for the resource's life, or none if the
    * build it was admitted for keeps none ([[AdmittedDatabase]]). `locks` is the process's instance
    * ([[LeiosStoreLocks]]); a failed open raises [[StorageError.LeiosStore]] with the store's typed
    * cause. The failure of the store's writer is given to `failed` as the store is released
    * ([[RocksLeiosStore.resource]]).
    */
  def resource[F[_]: Async](
      db: AdmittedDatabase,
      locks: LeiosStoreLocks[F],
      failed: Option[StorageError => F[Unit]] = None
  )(using
      Raise[F, StorageError]
  ): Resource[F, Option[LeiosStore[F]]] =
    if keepsStore(db.request.referenceBuild) then
      RocksLeiosStore
        .resource[F](
          directory(db.dir),
          locks,
          failed.map(_.compose(StorageError.LeiosStore(_)))
        )(using Async[F], lifted[F])
        .map(Some(_))
    else Resource.pure(None)

  /** The store's errors as the node's ([[StorageError.LeiosStore]], [[LeiosBackground.lifted]]). */
  def lifted[F[_]](using Raise[F, StorageError]): Raise[F, LeiosStoreError] =
    LeiosBackground.lifted[F]
