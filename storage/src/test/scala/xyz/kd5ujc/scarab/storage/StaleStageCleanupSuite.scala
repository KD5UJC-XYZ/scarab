// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import cats.effect.IO
import java.io.IOException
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

  /** `under`, but listing `listed`, giving `reopened` for its directory opened again, and running
    * `beforeDelete` with the name of each file it is asked to delete.
    */
  private final class Listing(
      under: SecureDirectoryStream[JPath],
      listed: Vector[JPath],
      reopened: () => SecureDirectoryStream[JPath],
      beforeDelete: JPath => Unit = _ => ()
  ) extends SecureDirectoryStream[JPath]:
    def iterator(): java.util.Iterator[JPath] = listed.iterator.asJava
    def close(): Unit = under.close()
    def newDirectoryStream(path: JPath, options: LinkOption*): SecureDirectoryStream[JPath] =
      if path == JPath.of(".") then reopened() else under.newDirectoryStream(path, options*)
    def newByteChannel(
        path: JPath,
        options: java.util.Set[? <: OpenOption],
        attrs: FileAttribute[?]*
    ): SeekableByteChannel = under.newByteChannel(path, options, attrs*)
    def deleteFile(path: JPath): Unit =
      beforeDelete(path)
      under.deleteFile(path)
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
    val _ = Files.writeString(stage.resolve("state"), "state")

  /** A lock file no process holds. Never call it on a leased stage: closing a second descriptor of
    * the file ends the process's POSIX lock on it.
    */
  private def mark(stage: JPath): Unit =
    val _ = Files.writeString(stage.resolve(StaleStageCleanup.StageLockFile), "")

  private def names(dir: JPath): Set[String] =
    scala.util.Using.resource(Files.list(dir))(
      _.iterator.asScala.map(_.getFileName.toString).toSet
    )

  private val lockFile = JPath.of(StaleStageCleanup.StageLockFile)

  test("a stage filled after its descriptor was opened is drained, its lock file last") {
    StorageTestKit.tempDir.use { root =>
      IO.blocking {
        val stage = Files.createDirectory(root.toNioPath.resolve("stage"))
        val under = secure(stage)
        fill(stage)
        mark(stage)
        val again = secure(stage)
        // the lock file is listed first, so that only its deferral keeps it to the end
        val fresh = new Listing(
          again,
          Vector(lockFile, JPath.of("live"), JPath.of("state")),
          () => fail("the fresh descriptor is not opened again"),
          name =>
            if name == lockFile then
              assertEquals(names(stage), Set(StaleStageCleanup.StageLockFile), "only it is left")
        )
        val removed = StaleStageCleanup.drainAndRemoveSecureDirectory(
          new Listing(under, Vector.empty, () => fresh),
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
        assert(!isOpen(again), "the fresh descriptor is closed")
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
        Vector(stage, other).foreach { dir =>
          fill(dir)
          mark(dir)
        }
        val before = (names(stage), names(other))
        StaleStageCleanup.drainAndRemoveSecureDirectory(
          new Listing(under, Vector.empty, () => wrong),
          Some(StaleStageCleanup.StageLockFile),
          () => fail("the directory must not be removed")
        ) match
          case Left(_: StaleStageCleanup.HeldDirectoryReplaced) => ()
          case unexpected => fail(s"expected the refusal of another directory, got $unexpected")
        assertEquals((names(stage), names(other)), before, "both directories keep their entries")
        assert(!isOpen(under), "the held descriptor is closed")
        assert(!isOpen(wrong), "the other descriptor is closed")
      }
    }
  }

  test("a removal that throws is the result, and both descriptors are closed") {
    StorageTestKit.tempDir.use { root =>
      IO.blocking {
        val stage = Files.createDirectory(root.toNioPath.resolve("stage"))
        val under = secure(stage)
        val again = secure(stage)
        val thrown = new IOException("removal")
        val removed = StaleStageCleanup.drainAndRemoveSecureDirectory(
          new Listing(under, Vector.empty, () => again),
          None,
          () => throw thrown
        )
        assertEquals(removed, Left(thrown))
        assert(!isOpen(under), "the held descriptor is closed")
        assert(!isOpen(again), "the fresh descriptor is closed")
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
