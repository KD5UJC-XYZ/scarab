// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import cats.effect.IO
import cats.mtl.Handle
import cats.syntax.all.*
import fs2.io.file.Path
import java.nio.charset.StandardCharsets
import java.nio.file.{Files as JFiles, Path as JPath}
import munit.CatsEffectSuite
import scala.jdk.CollectionConverters.*
import scala.util.Using
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{FirstImmutableProblem, StorageError}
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

  /** Every regular file under `dir` and its bytes. */
  private def tree(dir: Path): IO[Map[String, Vector[Byte]]] = IO.blocking(
    Using.resource(JFiles.walk(dir.toNioPath))(
      _.iterator.asScala
        .filter(JFiles.isRegularFile(_))
        .map(p => dir.toNioPath.relativize(p).toString -> JFiles.readAllBytes(p).toVector)
        .toMap
    )
  )

  // the store's open refuses it, which is after 12.0 records its genesis
  test("12.0 refuses an endorser-block store it cannot open before it binds the database") {
    val record = Bytes.wrap("SCRBLEIO".getBytes ++ Array[Byte](0, 0, 0, 1))
    def made(leios: Path): IO[Unit] =
      LeiosStoreLocks
        .resource[IO]
        .flatMap(locks => LeiosStoreSuite.allowing(RocksLeiosStore.resource[IO](leios, locks)))
        .use_
    def another(leios: Path): IO[Unit] =
      made(leios) *> IO.blocking(LeiosStoreSuite.rewriteFormat(leios, record))
    // the newest immutable point, which the open decodes
    val key = Bytes.wrap(Array.fill[Byte](3)(-1))
    def corrupt(leios: Path): IO[Unit] =
      made(leios) *> IO.blocking(LeiosStoreSuite.put(leios, "imm.ebs", key, Bytes.empty))
    // an import cut short as it put its store in place
    def cutShort(leios: Path): IO[Unit] = IO.blocking {
      val _ = JFiles.createDirectories(
        RocksLeiosStore.importRoot(leios.toNioPath).resolve("previous")
      )
    }
    val occupied = (leios: Path) =>
      LeiosStoreError.StageOccupied(
        Path.fromNioPath(RocksLeiosStore.importRoot(leios.toNioPath))
      )
    List[(Path => IO[Unit], Path => LeiosStoreError)](
      (another, _ => LeiosStoreError.UnknownFormat(record)),
      (corrupt, _ => LeiosStoreError.Corrupt(LeiosRecord.PointKey, key)),
      (cutShort, occupied)
    ).traverse_ { (make, refusal) =>
      tempDir.use { dir =>
        for
          db <- unboundWith(dir)(_ => ())
          leios = db / "leios"
          _ <- make(leios)
          before <- tree(dir)
          alone <- judged(db, ReferenceBuild.Release12_0, confirm = true)
          others <- ReferenceBuild.values.toList
            .filterNot(_ == ReferenceBuild.Release12_0)
            .traverse(judged(db, _))
          after <- tree(dir)
        yield
          assertEquals(alone, Left(StorageError.LeiosStore(refusal(leios))))
          assertEquals(others, others.as(admitted))
          assertEquals(after, before)
      }
    }
  }

  test("the builds that keep endorser blocks are not admitted where leios links to no store") {
    val none = setup.identity.copy(dijkstraGenesis = None).render
    // the identity is about to be recorded, or is there
    List(None, Some(none), Some(setup.identity.render)).traverse_ { recorded =>
      tempDir.use { dir =>
        val (db, disk) = (dir / "db", dir / "disk")
        val leios = db / "leios"
        def results = ReferenceBuild.values.toList.traverse(build =>
          judged(db, build, confirm = true).tupleLeft(build)
        )
        for
          _ <- IO.blocking {
            JFiles.createDirectory(db.toNioPath)
            linked(leios, disk)
          }
          _ <- recorded.traverse_(seeded(db, _))
          before <- tree(dir)
          dangling <- results
          _ <- IO.blocking(JFiles.createDirectory(disk.toNioPath))
          empty <- results
          after <- tree(dir)
          _ <- LeiosStoreLocks
            .resource[IO]
            .flatMap(locks => LeiosStoreSuite.allowing(RocksLeiosStore.resource[IO](disk, locks)))
            .use_
          held <- results
        yield
          (dangling ++ empty).foreach {
            case (build @ (ReferenceBuild.Leios | ReferenceBuild.Release12_0), result) =>
              assertEquals(
                result,
                Left(StorageError.LeiosStore(LeiosStoreError.LinkWithoutStore(leios))),
                build.name
              )
            case (build, result) => assert(result.isRight, s"${build.name}: $result")
          }
          assertEquals(after, before)
          assert(held.forall(_._2.isRight), held.toString)
      }
    }
  }

  test("what an interrupted first record of the identity leaves is no data; a log's file is") {
    ReferenceBuild.values.toList.traverse_ { build =>
      tempDir.use { dir =>
        for
          // the record cut short as it writes its file
          _ <- attempt(
            AtomicFile.replaceStreaming[IO](dir / NetworkIdentityFile.FileName)(out =>
              IO.blocking(out.write(1)) *> IO.raiseError(new java.io.IOException("cut short"))
            )
          )
          left <- tree(dir)
          interrupted <- judged(dir, build)
          _ <- IO.blocking(JFiles.writeString((dir / "node.log").toNioPath, "a line"))
          logged <- judged(dir, build)
        yield
          assertEquals(left.size, 1, left.keySet.toString)
          assertEquals(interrupted, Right(NetworkIdentityFile.Admission.WriteFresh), build.name)
          assertEquals(
            logged,
            Left(StorageError.MissingIdentityNeedsConfirmation(dir.toString)),
            build.name
          )
      }
    }
  }

  // a hard-linked copy of a directory whose first start was cut short, once that one started again;
  // and a link, beside an identity that 12.0 binds, as a link is data where there is none
  test("the record of an identity leaves alone what its unfinished file is linked to") {
    val foreign = setup.identity.copy(magic = setup.identity.magic + 1).render
    val hard = (at: JPath, to: JPath) => JFiles.createLink(at, to)
    val symbolic = (at: JPath, to: JPath) => JFiles.createSymbolicLink(at, to)
    val unbound = setup.identity.copy(dijkstraGenesis = None).render
    (ReferenceBuild.values.toList.map((_, hard, None)) :+
      (ReferenceBuild.Release12_0, symbolic, Some(unbound))).traverse_ { (build, link, before) =>
      tempDir.use { dir =>
        val (db, other) = (dir / "db", dir / "other")
        for
          _ <- IO.blocking {
            JFiles.createDirectory(db.toNioPath)
            JFiles.createDirectory(other.toNioPath)
          }
          _ <- seeded(other, foreign)
          _ <- before.traverse_(seeded(db, _))
          _ <- IO.blocking(
            link(
              (db / s"${NetworkIdentityFile.FileName}.tmp").toNioPath,
              (other / NetworkIdentityFile.FileName).toNioPath
            )
          )
          result <- attempt(
            AdmittedDatabase.admit[IO](
              db,
              AdmittedDatabase.Request(Some(setup.identity), BigInt(0), build)
            )
          )
          recorded <- text(db)
          kept <- text(other)
        yield
          assert(result.isRight, build.name)
          assertEquals(recorded, setup.identity.render, build.name)
          assertEquals(kept, foreign, build.name)
      }
    }
  }

  test("12.0 is admitted to no database without a Dijkstra genesis configured, the others are") {
    val none = Some(setup.identity.copy(dijkstraGenesis = None))
    ReferenceBuild.values.toList.traverse_ { build =>
      tempDir.use { dir =>
        for
          result <- attempt(StorageTestKit.checked(dir, none, referenceBuild = build))
          left <- tree(dir)
        yield
          assertEquals(
            result,
            if build == ReferenceBuild.Release12_0 then
              Left(StorageError.DijkstraGenesisNotConfigured(build))
            else Right(NetworkIdentityFile.Admission.WriteFresh),
            build.name
          )
          assertEquals(left, Map.empty)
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

  test("12.0 binds no database with a chunk that no index lists, which the open would delete") {
    // no index, or one that a crash left with its header alone
    List(None, Some(FileImmutableStore.IndexMagic)).traverse_(index =>
      tempDir.use { dir =>
        for
          db <- unboundWith(dir) { db =>
            JFiles.createDirectory((db / "immutable").toNioPath)
            index.foreach(JFiles.write((db / "immutable" / "00000.index").toNioPath, _))
            val _ = JFiles.write((db / "immutable" / "00000.chunk").toNioPath, Array[Byte](1, 2))
          }
          before <- tree(dir)
          results <- ReferenceBuild.values.toList
            .traverse(build => judged(db, build, confirm = true).tupleLeft(build))
          after <- tree(dir)
          _ <- seeded(db, setup.identity.render)
          bound <- judged(db, ReferenceBuild.Release12_0)
          // a chunk that a crash left empty holds nothing to lose
          _ <- seeded(db, setup.identity.copy(dijkstraGenesis = None).render)
          _ <- IO.blocking(
            JFiles.write((db / "immutable" / "00000.chunk").toNioPath, Array.emptyByteArray)
          )
          empty <- judged(db, ReferenceBuild.Release12_0, confirm = true)
        yield
          results.foreach {
            case (ReferenceBuild.Release12_0, result) =>
              assertEquals(
                result,
                Left(StorageError.FirstImmutable(FirstImmutableProblem.InvalidIndexEntry))
              )
            case (build, result) => assertEquals(result, admitted, build.name)
          }
          assertEquals(after, before)
          assertEquals((bound, empty), (admitted, admitted))
      }
    )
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
