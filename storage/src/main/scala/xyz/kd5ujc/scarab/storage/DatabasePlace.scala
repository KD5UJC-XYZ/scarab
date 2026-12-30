// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import cats.effect.Sync
import cats.mtl.Raise
import cats.syntax.all.*
import fs2.io.file.Path
import java.io.IOException
import java.nio.file.{Files, LinkOption, NoSuchFileException, Path as JPath}
import java.nio.file.attribute.BasicFileAttributes
import scala.util.Using
import xyz.kd5ujc.scarab.ledger.StorageError

/** Where a database directory keeps each of its stores: the one list of them, which
  * [[AdmittedDatabase.check]] asks for what a build has written. Beside them are the identity
  * ([[NetworkIdentityFile]]), the endorser-block store's lock file, and whatever an operator puts
  * there, such as a log.
  */
enum DatabasePlace(val name: String):
  case Immutable extends DatabasePlace("immutable")
  case Volatile extends DatabasePlace("volatile")
  case Received extends DatabasePlace("received")
  case Snapshots extends DatabasePlace("snapshots")
  case Utxo extends DatabasePlace("utxo")
  case Leios extends DatabasePlace("leios")

  def in(db: Path): Path = db / name

object DatabasePlace:
  /** Every path of `db` that a store writes: the places, and where the endorser-block store is
    * built before it is moved to its own. That of a linked one is beside the directory it links to
    * ([[RocksLeiosStore]]), and holds the only copy of a store just while that directory is gone,
    * which [[anyHolds]] raises as an error.
    */
  private[scarab] def paths(db: Path): Vector[Path] =
    val leios = Leios.in(db).toNioPath
    values.toVector.map(_.in(db)) ++
      Vector(RocksLeiosStore.stagingRoot(leios), RocksLeiosStore.importRoot(leios))
        .map(Path.fromNioPath)

  /** Whether any of them holds anything. Each is looked into, also once one is known to hold
    * something, so that a place that cannot be read is an error and never an empty one.
    */
  private[storage] def anyHolds[F[_]: Sync](db: Path)(using Raise[F, StorageError]): F[Boolean] =
    paths(db).traverse(holds[F]).map(_.contains(true))

  /** The live UTxO store of `db`, which a node's start clears, if there is one. No link is
    * followed: a linked `utxo` or `utxo/live` is refused, and so is one that is no directory.
    */
  private[scarab] def liveUtxo(db: Path): Either[StorageError, Option[JPath]] =
    val utxo = Utxo.in(db).toNioPath
    val live = utxo.resolve("live")
    def refused(path: JPath, problem: String) =
      Left(StorageError.Io(path.toString, new IOException(s"$problem: $path")))
    def directory(path: JPath, linked: String): Either[StorageError, Boolean] =
      Either
        .catchOnly[IOException](
          Files.readAttributes(path, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
        )
        .fold(
          {
            case _: NoSuchFileException => Right(false)
            case error                  => Left(StorageError.Io(path.toString, error))
          },
          attributes =>
            if attributes.isSymbolicLink then refused(path, linked)
            else if !attributes.isDirectory then refused(path, "not a directory")
            else Right(true)
        )
    directory(utxo, "refusing to traverse symbolic link")
      .flatMap(if _ then directory(live, "refusing to clear symbolic link") else Right(false))
      .map(Option.when(_)(live))

  /** Whether `place`, or what it links to, is a directory with an entry, or something other than a
    * directory. A link to nothing is an error: the disk it names may not be mounted.
    */
  private def holds[F[_]: Sync](place: Path)(using Raise[F, StorageError]): F[Boolean] =
    AtomicFile.guard[F, Boolean](place.toString) {
      val path = place.toNioPath
      Either
        .catchOnly[NoSuchFileException](
          Files.readAttributes(path, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
        )
        .exists { _ =>
          val target = path.toRealPath()
          !Files.isDirectory(target) ||
          Using.resource(Files.list(target))(_.findAny().isPresent)
        }
    }
