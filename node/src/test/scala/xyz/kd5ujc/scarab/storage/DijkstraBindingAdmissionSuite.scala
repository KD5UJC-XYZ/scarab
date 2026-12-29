// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import cats.effect.IO
import cats.mtl.Handle
import cats.syntax.all.*
import fs2.io.file.Path
import java.nio.charset.StandardCharsets
import java.nio.file.Files as JFiles
import munit.CatsEffectSuite
import xyz.kd5ujc.scarab.ledger.StorageError
import xyz.kd5ujc.scarab.node.NodeSetup

import StorageTestKit.*

/** Which builds adopt the configured Dijkstra genesis into an identity that records none
  * ([[AdmittedDatabase]], #1979): 12.0, which records it in every database it makes, only into a
  * database that holds nothing else, or on the operator's confirmation.
  */
class DijkstraBindingAdmissionSuite extends CatsEffectSuite:
  private val setup = NodeSetup
    .fromConfigFile(ReferenceBuild.Default)(
      java.nio.file.Path.of("fixtures/dijkstra-devnet/genesis/config.json")
    )
    .fold(e => fail(e.message), identity)
  private val v6 = JFiles.readString(
    java.nio.file.Path.of("fixtures/network-identity-v6/network-identity"),
    StandardCharsets.UTF_8
  )

  private def attempt[A](body: Handle[IO, StorageError] ?=> IO[A]): IO[Either[StorageError, A]] =
    Handle
      .allow[StorageError](body.map(_.asRight[StorageError]))
      .rescue(e => IO.pure(e.asLeft[A]))

  private def seeded(dir: Path, text: String): IO[Unit] =
    IO.blocking(JFiles.writeString((dir / NetworkIdentityFile.FileName).toNioPath, text)).void

  private def text(dir: Path): IO[String] =
    IO.blocking(JFiles.readString((dir / NetworkIdentityFile.FileName).toNioPath))

  test("12.0 adopts no Dijkstra genesis into a database that holds data, the other builds do") {
    val none = setup.identity.copy(dijkstraGenesis = None).render
    def preflighted(dir: Path, build: ReferenceBuild, confirm: Boolean = false) =
      attempt(
        StorageTestKit.checked(
          dir,
          Some(setup.identity),
          confirmLegacy = confirm,
          referenceBuild = build
        )
      )
    List("a V9 file recording none" -> none, "a V6 file" -> v6).traverse_ { (what, recorded) =>
      tempDir.use { dir =>
        for
          _ <- seeded(dir, recorded)
          // an identity alone: no data of any build's
          alone <- preflighted(dir, ReferenceBuild.Release12_0)
          // what an interrupted write of the identity leaves
          _ <- IO.blocking(
            JFiles.write((dir / s"${NetworkIdentityFile.FileName}.tmp").toNioPath, Array[Byte](1))
          )
          interrupted <- preflighted(dir, ReferenceBuild.Release12_0)
          _ <- IO.blocking {
            JFiles.createDirectory((dir / "volatile").toNioPath)
            JFiles.write((dir / "volatile" / "00000000.log").toNioPath, Array[Byte](1, 2, 3))
          }
          results <- ReferenceBuild.values.toList.traverse(b => preflighted(dir, b).tupleLeft(b))
          confirmed <- preflighted(dir, ReferenceBuild.Release12_0, confirm = true)
          left <- text(dir)
          _ <- seeded(dir, setup.identity.render)
          bound <- preflighted(dir, ReferenceBuild.Release12_0)
        yield
          val admitted = Right(NetworkIdentityFile.Admission.Unchanged)
          assertEquals((alone, interrupted), (admitted, admitted), what)
          results.foreach {
            case (build @ ReferenceBuild.Release12_0, result) =>
              assertEquals(
                result,
                Left(StorageError.DijkstraBindingNeedsConfirmation(dir.toString, build)),
                what
              )
            case (build, result) => assertEquals(result, admitted, s"$what, ${build.name}")
          }
          assertEquals(confirmed, admitted, what)
          assertEquals(left, recorded, what)
          assertEquals(bound, admitted, what)
      }
    }
  }

  /** An unbound identity in `dir / "db"`, and what `more` makes beside it; the database. */
  private def unboundWith(dir: Path)(more: Path => Unit): IO[Path] =
    val db = dir / "db"
    IO.blocking(JFiles.createDirectory(db.toNioPath)) *>
      seeded(db, setup.identity.copy(dijkstraGenesis = None).render) *>
      IO.blocking(more(db)).as(db)

  private def linked(link: Path, target: Path): Unit =
    val _ = JFiles.createSymbolicLink(link.toNioPath, target.toNioPath)

  private def judged(db: Path, build: ReferenceBuild, confirm: Boolean = false) =
    attempt(StorageTestKit.checked(db, Some(setup.identity), confirm, referenceBuild = build))

  private val admitted: Either[StorageError, NetworkIdentityFile.Admission] =
    Right(NetworkIdentityFile.Admission.Unchanged)

  // a store kept on another disk, or the whole database, reached through a link
  test("12.0 sees the data of a store, and of a database, that is reached through a link") {
    tempDir.use { dir =>
      for
        db <- unboundWith(dir) { db =>
          JFiles.createDirectory((dir / "disk").toNioPath)
          JFiles.writeString((dir / "disk" / "00000.chunk").toNioPath, "data")
          linked(db / "immutable", dir / "disk")
        }
        store <- judged(db, ReferenceBuild.Release12_0)
        others <- ReferenceBuild.values.toList
          .filterNot(_ == ReferenceBuild.Release12_0)
          .traverse(judged(db, _))
        _ <- IO.blocking {
          JFiles.delete((db / "immutable").toNioPath)
          JFiles.createDirectory((db / "volatile").toNioPath)
          JFiles.writeString((db / "volatile" / "00000000.log").toNioPath, "data")
          linked(dir / "link", db)
        }
        whole <- judged(dir / "link", ReferenceBuild.Release12_0)
      yield
        val refused = Left(
          StorageError.DijkstraBindingNeedsConfirmation(db.toString, ReferenceBuild.Release12_0)
        )
        assertEquals(store, refused)
        assertEquals(others, others.as(admitted))
        assertEquals(whole, refused)
    }
  }

  test("12.0 refuses a store it cannot look into, on the operator's confirmation too") {
    tempDir.use { dir =>
      for
        db <- unboundWith(dir)(db => linked(db / "received", dir / "unmounted"))
        alone <- judged(db, ReferenceBuild.Release12_0)
        confirmed <- judged(db, ReferenceBuild.Release12_0, confirm = true)
        others <- ReferenceBuild.values.toList
          .filterNot(_ == ReferenceBuild.Release12_0)
          .traverse(judged(db, _))
      yield
        List(alone, confirmed).foreach {
          case Left(StorageError.Io(path, _)) => assertEquals(path, (db / "received").toString)
          case other                          => fail(s"admitted, or refused otherwise: $other")
        }
        assertEquals(others, others.as(admitted))
    }
  }

  // the error of `Main.clearLiveUtxo`, which has the same judge
  test("12.0 refuses a linked UTxO store before it binds the database, and not once it is bound") {
    List("utxo", "utxo/live").traverse_ { name =>
      tempDir.use { dir =>
        for
          db <- unboundWith(dir) { db =>
            JFiles.createDirectory((dir / "disk").toNioPath)
            if name != "utxo" then JFiles.createDirectory((db / "utxo").toNioPath)
            linked(db / name, dir / "disk")
          }
          alone <- judged(db, ReferenceBuild.Release12_0, confirm = true)
          others <- ReferenceBuild.values.toList
            .filterNot(_ == ReferenceBuild.Release12_0)
            .traverse(judged(db, _))
          _ <- seeded(db, setup.identity.render)
          bound <- judged(db, ReferenceBuild.Release12_0)
        yield
          alone match
            case Left(StorageError.Io(path, cause)) =>
              assertEquals(path, (db / name).toString)
              assert(cause.getMessage.contains("symbolic link"), cause.getMessage)
            case other => fail(s"admitted, or refused otherwise: $other")
          assertEquals(others, others.as(admitted))
          assertEquals(bound, admitted)
      }
    }
  }

  test("a file of the operator's own, and an empty store, are no data of another build's") {
    tempDir.use { dir =>
      unboundWith(dir) { db =>
        JFiles.writeString((db / "node.log").toNioPath, "a line")
        val _ = JFiles.createDirectory((db / "immutable").toNioPath)
      }.flatMap(judged(_, ReferenceBuild.Release12_0)).map(assertEquals(_, admitted))
    }
  }

  // the open's recovery owns the newest chunk a crash cut short, so it refuses no start of 12.0
  test("12.0 checks the versions of the immutable store, and not what a crash cut short") {
    tempDir.use { dir =>
      for
        db <- unboundWith(dir) { db =>
          JFiles.createDirectory((db / "immutable").toNioPath)
          JFiles.write(
            (db / "immutable" / "00000.index").toNioPath,
            FileImmutableStore.IndexMagic :+ 1.toByte
          )
          val _ = JFiles.write((db / "immutable" / "00001.index").toNioPath, Array[Byte](1, 2))
        }
        _ <- seeded(db, setup.identity.render)
        cut <- judged(db, ReferenceBuild.Release12_0)
        _ <- IO.blocking(
          JFiles.writeString((db / "immutable" / "00000.index").toNioPath, "NOTANIDX")
        )
        foreign <- judged(db, ReferenceBuild.Release12_0)
      yield
        assertEquals(cut, admitted)
        assert(foreign.isLeft, foreign.toString)
    }
  }

  test("12.0 has recorded its Dijkstra genesis once it is admitted, the other builds have not") {
    val none = setup.identity.copy(dijkstraGenesis = None).render
    List("a V9 file recording none" -> none, "a V6 file" -> v6).traverse_ { (what, recorded) =>
      ReferenceBuild.values.toList.traverse_ { build =>
        tempDir.use { dir =>
          for
            _ <- seeded(dir, recorded)
            admitted <- attempt(
              AdmittedDatabase.admit[IO](
                dir,
                AdmittedDatabase.Request(Some(setup.identity), BigInt(0), build)
              )
            )
            left <- text(dir)
          yield
            val clue = s"$what, ${build.name}"
            assert(admitted.isRight, clue)
            assertEquals(
              left,
              if build == ReferenceBuild.Release12_0 then setup.identity.render else recorded,
              clue
            )
        }
      }
    }
  }
