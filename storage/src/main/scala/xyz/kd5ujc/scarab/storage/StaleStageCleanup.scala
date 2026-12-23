// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import cats.effect.Sync
import cats.mtl.Raise
import cats.syntax.all.*
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.{
  FileVisitResult,
  Files,
  LinkOption,
  NoSuchFileException,
  Path as JPath,
  SimpleFileVisitor
}
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import scala.jdk.CollectionConverters.*
import scala.util.Using
import xyz.kd5ujc.scarab.ledger.StorageError

/** Safe cleanup of temporary staging directories left behind by a killed process, once the
  * database's ownership lock ([[DatabaseOwnership]]) guarantees no live owner remains.
  *
  * Symbolic links are never followed: a symbolic link matching a stage prefix is left untouched,
  * and any symbolic link nested inside a real staging directory is unlinked without descending into
  * its target.
  */
private[storage] object StaleStageCleanup:
  /** Closed set of staging-directory name shapes swept under a held [[DatabaseOwnership]] lock. */
  enum StageMatch:
    case Prefix(prefix: String)
    case Mithril(destinationName: String)

  /** Stable 16-hex-character identifier derived from the canonical path of the database whose
    * [[DatabaseOwnership]] lock scopes a staging directory.
    */
  def ownerTag(database: JPath): String =
    val digest = MessageDigest
      .getInstance("SHA-256")
      .digest(database.toAbsolutePath.normalize().toString.getBytes(StandardCharsets.UTF_8))
    java.util.HexFormat.of().formatHex(digest, 0, 8)

  /** Parse a directory entry name read from the OS filesystem against a closed [[StageMatch]] shape
    * at the filesystem boundary (STR-2).
    */
  @SuppressWarnings(Array("xyz.kd5ujc.scarab.warts.StringControlFlow"))
  def matches(shape: StageMatch, name: String): Boolean = shape match
    case StageMatch.Prefix(prefix) => name.startsWith(prefix)
    case StageMatch.Mithril(destinationName) =>
      val mithrilPrefix = s".$destinationName.mithril-"
      val nestedImportPrefix = s".$mithrilPrefix"
      name.startsWith(mithrilPrefix) ||
      (name.startsWith(nestedImportPrefix) &&
        name.indexOf(".import-", nestedImportPrefix.length) > nestedImportPrefix.length)

  /** Delete `root` recursively without following symbolic links. Missing paths are ignored. */
  def deleteTreeNoFollow(root: JPath): Unit =
    if Files.exists(root, LinkOption.NOFOLLOW_LINKS) then
      val _ = Files.walkFileTree(
        root,
        new SimpleFileVisitor[JPath]:
          override def visitFile(file: JPath, attrs: BasicFileAttributes): FileVisitResult =
            val _ = Files.deleteIfExists(file)
            FileVisitResult.CONTINUE

          override def postVisitDirectory(dir: JPath, error: IOException): FileVisitResult =
            super.postVisitDirectory(dir, error)
            val _ = Files.deleteIfExists(dir)
            FileVisitResult.CONTINUE
      )

  /** Delete every direct child of `parent` that is a real directory (not a symbolic link or file)
    * whose name matches `shape`. Callers must hold the [[DatabaseOwnership]] lock covering the
    * matching stage shape before calling this method.
    */
  def sweep[F[_]: Sync](
      parent: JPath,
      shape: StageMatch
  )(using Raise[F, StorageError]): F[Unit] =
    AtomicFile
      .guard[F, Vector[JPath]](parent.toString) {
        if !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS) then Vector.empty
        else
          Using.resource(Files.list(parent)) { entries =>
            entries.iterator.asScala.filter { entry =>
              Option(entry.getFileName).exists(name => matches(shape, name.toString)) &&
              Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)
            }.toVector
          }
      }
      .flatMap(
        _.traverse_(dir =>
          AtomicFile.guard[F, Unit](dir.toString) {
            if Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS) then
              val _ = Either.catchOnly[NoSuchFileException](deleteTreeNoFollow(dir))
          }
        )
      )
