// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import cats.effect.IO
import java.nio.channels.SeekableByteChannel
import java.nio.file.attribute.{BasicFileAttributeView, FileAttribute, FileAttributeView}
import java.nio.file.{Files, LinkOption, OpenOption, Path as JPath, SecureDirectoryStream}
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.network.FailsOnUncaught

/** The removal of a stage through the descriptor held since it was created. A file system need not
  * list, through a descriptor, the entries created after it was opened: btrfs lists none of them
  * and tmpfs all (#1990), so the listing of the held descriptor is a stub here.
  */
class StaleStageCleanupSuite extends FailsOnUncaught:

  /** `under`, whose own listing shows none of its entries, and whose directory, opened again, is
    * what `reopened` gives.
    */
  private final class HeldSinceEmpty(
      under: SecureDirectoryStream[JPath],
      reopened: (JPath, Seq[LinkOption]) => SecureDirectoryStream[JPath]
  ) extends SecureDirectoryStream[JPath]:
    def iterator(): java.util.Iterator[JPath] = java.util.Collections.emptyIterator[JPath]()
    def close(): Unit = under.close()
    def newDirectoryStream(path: JPath, options: LinkOption*): SecureDirectoryStream[JPath] =
      reopened(path, options)
    def newByteChannel(
        path: JPath,
        options: java.util.Set[? <: OpenOption],
        attrs: FileAttribute[?]*
    ): SeekableByteChannel = under.newByteChannel(path, options, attrs*)
    def deleteFile(path: JPath): Unit = under.deleteFile(path)
    def deleteDirectory(path: JPath): Unit = under.deleteDirectory(path)
    def move(from: JPath, target: SecureDirectoryStream[JPath], to: JPath): Unit =
      under.move(from, target, to)
    def getFileAttributeView[V <: FileAttributeView](view: Class[V]): V =
      under.getFileAttributeView(view)
    def getFileAttributeView[V <: FileAttributeView](
        path: JPath,
        view: Class[V],
        options: LinkOption*
    ): V = under.getFileAttributeView(path, view, options*)

  private def secure(dir: JPath): SecureDirectoryStream[JPath] =
    Files.newDirectoryStream(dir) match
      case stream: SecureDirectoryStream[JPath] => stream
      case other =>
        other.close()
        fail(s"no SecureDirectoryStream for $dir")

  private def isOpen(stream: SecureDirectoryStream[JPath]): Boolean =
    scala.util
      .Try(stream.getFileAttributeView(classOf[BasicFileAttributeView]).readAttributes())
      .isSuccess

  private def fill(stage: JPath): Unit =
    Files.createDirectories(stage.resolve("live").resolve("nested"))
    Files.writeString(stage.resolve("live").resolve("nested").resolve("000001.sst"), "table")
    Files.writeString(stage.resolve("state"), "state")
    val _ = Files.writeString(stage.resolve(StaleStageCleanup.StageLockFile), "")

  private def names(dir: JPath): Set[String] =
    scala.util.Using.resource(Files.list(dir))(
      _.iterator.asScala.map(_.getFileName.toString).toSet
    )

  test("a stage filled after its descriptor was opened is drained, its lock file last") {
    StorageTestKit.tempDir.use { root =>
      IO.blocking {
        val stage = Files.createDirectory(root.toNioPath.resolve("stage"))
        val under = secure(stage)
        val held =
          new HeldSinceEmpty(under, (path, options) => under.newDirectoryStream(path, options*))
        fill(stage)
        val removed = StaleStageCleanup.drainAndRemoveSecureDirectory(
          held,
          Some(StaleStageCleanup.StageLockFile),
          () =>
            assertEquals(names(stage), Set.empty[String], "drained before its removal")
            assert(isOpen(under), "the held descriptor is open while the directory is removed")
            Files.delete(stage)
            Right(true)
        )
        assertEquals(removed, Right(true))
        assert(!Files.exists(stage), "the stage is removed")
        assert(!isOpen(under), "the held descriptor is closed")
      }
    }
  }

  test("nothing is removed when the held directory reopens as another one") {
    StorageTestKit.tempDir.use { root =>
      IO.blocking {
        val stage = Files.createDirectory(root.toNioPath.resolve("stage"))
        val other = Files.createDirectory(root.toNioPath.resolve("other"))
        val under = secure(stage)
        val wrong = secure(other)
        val held = new HeldSinceEmpty(under, (_, _) => wrong)
        fill(stage)
        fill(other)
        val before = (names(stage), names(other))
        val removed = StaleStageCleanup.drainAndRemoveSecureDirectory(
          held,
          Some(StaleStageCleanup.StageLockFile),
          () => fail("the directory must not be removed")
        )
        assert(removed.isLeft, s"refused, got $removed")
        assertEquals((names(stage), names(other)), before, "both directories keep their entries")
        assert(!isOpen(under), "the held descriptor is closed")
        assert(!isOpen(wrong), "the other descriptor is closed")
      }
    }
  }

  test("a leased stage filled while it is held is gone after its release") {
    StorageTestKit.tempDir.use { root =>
      for
        locks <- DatabaseOwnership.Locks.make[IO]
        given DatabaseOwnership.Locks[IO] = locks
        _ <- StorageTestKit.ok(
          StaleStageCleanup
            .leasedStage[IO](root.toNioPath, "scarab-scls-base-")
            .use(stage => IO.blocking(fill(stage.toNioPath)))
        )
        left <- IO.blocking(names(root.toNioPath))
      yield assertEquals(left, Set.empty[String], "the parent of the stage is empty")
    }
  }
