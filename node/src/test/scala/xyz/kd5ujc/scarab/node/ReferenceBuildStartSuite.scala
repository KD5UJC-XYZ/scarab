// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{ExitCode, IO}
import cats.syntax.all.*
import java.nio.file.{Files, Path}
import munit.CatsEffectSuite
import scala.jdk.CollectionConverters.*
import scala.util.Using
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.FormatVersion
import xyz.kd5ujc.scarab.node.tools.LedgerSnapshotExportCommand
import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import xyz.kd5ujc.scarab.storage.{
  DatabasePlace,
  FileImmutableStore,
  LeiosStoreLocks,
  LeiosStoreSuite,
  NetworkIdentityFile,
  RocksLeiosStore,
  StorageTestKit
}

/** `follow --reference-build` end to end (#826): `11.2` runs as `11.1` does (#1002), `12.0` runs on
  * a configuration that names a Dijkstra genesis (#1979), a Leios build or `12.0` without a
  * database directory is refused at start, and an unknown build with the usage. `11.2` 's layout is
  * read and written (#1002), so `export-ledger-snapshot` takes it as it takes `11.1`.
  */
class ReferenceBuildStartSuite extends CatsEffectSuite:
  private val eras = "fixtures/eras/genesis"

  private def follow(db: String, build: String, genesis: String = eras): List[String] =
    List(
      "follow",
      "--genesis-dir",
      genesis,
      "--db",
      db,
      "--peer",
      "127.0.0.1:1",
      "--seconds",
      "5",
      "--reference-build",
      build
    )

  List("11.1", "11.2").foreach { build =>
    test(s"follow runs under $build and records it in the database it opens") {
      StorageTestKit.tempDir.use { dir =>
        val db = dir / "db"
        for
          code <- Main.run(follow(db.toString, build))
          opened <- cats.effect.IO.blocking(Files.isDirectory(db.toNioPath))
        yield
          assertEquals(code, ExitCode.Success)
          assert(opened, "no database directory")
      }
    }
  }

  /** The files of [[eras]] and a Dijkstra genesis, in a directory of `dir`. */
  private def withDijkstra(dir: fs2.io.file.Path): cats.effect.IO[Path] =
    cats.effect.IO.blocking(
      DijkstraGenesisBeside.copy(
        Path.of(eras),
        "configuration.yaml",
        Files.createDirectory((dir / "genesis").toNioPath)
      )
    )

  test("follow runs under 12.0, its endorser-block store in the database it opens") {
    StorageTestKit.tempDir.use { dir =>
      val db = dir / "db"
      for
        genesis <- withDijkstra(dir)
        code <- Main.run(follow(db.toString, "12.0", genesis.toString))
        opened <- cats.effect.IO.blocking(Files.isDirectory((db / "leios").toNioPath))
      yield
        assertEquals(code, ExitCode.Success)
        assert(opened, "no endorser-block store in the database directory")
    }
  }

  test("12.0 without a Dijkstra genesis, or without --db or DatabasePath, is refused at start") {
    StorageTestKit.tempDir.use { dir =>
      val db = dir / "db"
      for
        none <- Main.run(follow(db.toString, "12.0"))
        opened <- cats.effect.IO.blocking(Files.exists(db.toNioPath))
        genesis <- withDijkstra(dir)
        noStore <- Main.run(
          follow(db.toString, "12.0", genesis.toString).filterNot(Set("--db", db.toString))
        )
      yield
        assertEquals((none, noStore), (ExitCode(1), ExitCode(1)))
        assert(!opened, "a database directory was made")
    }
  }

  /** Every file under `dir` and its bytes. */
  private def tree(dir: Path): cats.effect.IO[Map[String, Vector[Byte]]] = cats.effect.IO.blocking {
    Using.resource(Files.walk(dir))(
      _.iterator.asScala
        .filter(Files.isRegularFile(_))
        .map(file => dir.relativize(file).toString -> Files.readAllBytes(file).toVector)
        .toMap
    )
  }

  // an 11.1 run stopped before its first snapshot leaves nothing that records its build: only the
  // missing Dijkstra binding of its identity tells its database from one of 12.0
  test("12.0 refuses an 11.1 database without a snapshot, which 11.1 then opens as it was") {
    StorageTestKit.tempDir.use { dir =>
      val db = dir / "db"
      val confirm = "--adopt-legacy-network-identity"
      for
        genesis <- withDijkstra(dir)
        first <- Main.run(follow(db.toString, "11.1"))
        written <- tree(db.toNioPath)
        refused <- Main.run(follow(db.toString, "12.0", genesis.toString))
        kept <- tree(db.toNioPath)
        reopened <- Main.run(follow(db.toString, "11.1"))
        confirmed <- Main.run(follow(db.toString, "12.0", genesis.toString) :+ confirm)
      yield
        assertEquals(first, ExitCode.Success)
        assert(written.keySet.exists(_.startsWith("immutable")), written.keySet)
        assert(!written.keySet.exists(_.startsWith("snapshots")), written.keySet)
        assertEquals(refused, ExitCode(1))
        assertEquals(kept, written)
        assertEquals(reopened, ExitCode.Success)
        assertEquals(confirmed, ExitCode.Success)
    }
  }

  test("12.0 refuses an 11.1 database reached through a link, or whose immutable store is one") {
    StorageTestKit.tempDir.use { dir =>
      val (db, link, disk) = (dir / "db", dir / "link", dir / "disk")
      for
        genesis <- withDijkstra(dir)
        first <- Main.run(follow(db.toString, "11.1"))
        _ <- IO.blocking(Files.createSymbolicLink(link.toNioPath, db.toNioPath))
        whole <- tree(db.toNioPath)
        throughLink <- Main.run(follow(link.toString, "12.0", genesis.toString))
        keptWhole <- tree(db.toNioPath)
        // the only store left is the one behind the link
        _ <- IO.blocking {
          Files.move((db / "immutable").toNioPath, disk.toNioPath)
          Files.createSymbolicLink((db / "immutable").toNioPath, disk.toNioPath)
        }
        _ <- List("volatile", "received", "snapshots", "utxo").traverse_(name =>
          fs2.io.file.Files[IO].deleteRecursively(db / name).attempt
        )
        store <- (tree(db.toNioPath), tree(disk.toNioPath)).tupled
        linkedStore <- Main.run(follow(db.toString, "12.0", genesis.toString))
        keptStore <- (tree(db.toNioPath), tree(disk.toNioPath)).tupled
        reopened <- Main.run(follow(db.toString, "11.1"))
      yield
        assertEquals((first, reopened), (ExitCode.Success, ExitCode.Success))
        assertEquals((throughLink, linkedStore), (ExitCode(1), ExitCode(1)))
        assertEquals(keptWhole, whole)
        assertEquals(keptStore, store)
    }
  }

  test("12.0 refuses an immutable store of another chunk size before it writes anything") {
    StorageTestKit.tempDir.use { dir =>
      val db = dir / "db"
      val format = (db / "immutable" / "format").toNioPath
      for
        genesis <- withDijkstra(dir)
        first <- Main.run(follow(db.toString, "11.1"))
        _ <- IO.blocking(
          Files.writeString(
            format,
            Files.readString(format).replaceAll("chunkSlots=.*", "chunkSlots=99")
          )
        )
        before <- tree(db.toNioPath)
        code <- Main.run(
          follow(db.toString, "12.0", genesis.toString) :+ "--adopt-legacy-network-identity"
        )
        after <- tree(db.toNioPath)
      yield
        assertEquals((first, code), (ExitCode.Success, ExitCode(1)))
        assertEquals(after, before)
    }
  }

  // the open refuses a finished chunk whose index is cut, and it runs after the binding is recorded
  test("12.0 does not take over an 11.1 database with a cut immutable index, and writes nothing") {
    StorageTestKit.tempDir.use { dir =>
      val db = dir / "db"
      for
        genesis <- withDijkstra(dir)
        first <- Main.run(follow(db.toString, "11.1"))
        _ <- IO.blocking {
          def write(name: String, bytes: Array[Byte]) =
            Files.write((db / "immutable" / name).toNioPath, bytes)
          write("00000.index", FileImmutableStore.IndexMagic :+ 1.toByte)
          write("00000.chunk", Array.emptyByteArray)
          write("00001.index", FileImmutableStore.IndexMagic)
          write("00001.chunk", Array.emptyByteArray)
        }
        before <- tree(db.toNioPath)
        code <- Main.run(
          follow(db.toString, "12.0", genesis.toString) :+ "--adopt-legacy-network-identity"
        )
        after <- tree(db.toNioPath)
      yield
        assertEquals((first, code), (ExitCode.Success, ExitCode(1)))
        assertEquals(after, before)
    }
  }

  // the node's UTxO store refuses the link, and it opens after the binding is recorded
  test("12.0 records nothing in a directory whose utxo store is a link") {
    StorageTestKit.tempDir.use { dir =>
      val db = dir / "db"
      for
        genesis <- withDijkstra(dir)
        first <- Main.run(follow(db.toString, "11.1"))
        _ <- fs2.io.file.Files[IO].deleteRecursively(db / "utxo")
        _ <- IO.blocking {
          Files.createDirectory((dir / "disk").toNioPath)
          Files.createSymbolicLink((db / "utxo").toNioPath, (dir / "disk").toNioPath)
        }
        before <- tree(db.toNioPath)
        code <- Main.run(
          follow(db.toString, "12.0", genesis.toString) :+ "--adopt-legacy-network-identity"
        )
        after <- tree(db.toNioPath)
      yield
        assertEquals((first, code), (ExitCode.Success, ExitCode(1)))
        assertEquals(after, before)
    }
  }

  // the node opens the store once the binding is recorded
  test("12.0 records nothing in a database whose endorser-block store is of another version") {
    StorageTestKit.tempDir.use { dir =>
      val db = dir / "db"
      val leios = db / "leios"
      val record = Bytes.wrap("SCRBLEIO".getBytes ++ Array[Byte](0, 0, 0, 1))
      for
        genesis <- withDijkstra(dir)
        first <- Main.run(follow(db.toString, "11.1"))
        _ <- LeiosStoreLocks
          .resource[IO]
          .flatMap(locks => LeiosStoreSuite.allowing(RocksLeiosStore.resource[IO](leios, locks)))
          .use_
        _ <- IO.blocking(LeiosStoreSuite.rewriteFormat(leios, record))
        before <- tree(db.toNioPath)
        code <- Main.run(
          follow(db.toString, "12.0", genesis.toString) :+ "--adopt-legacy-network-identity"
        )
        after <- tree(db.toNioPath)
        reopened <- Main.run(follow(db.toString, "11.1"))
      yield
        assertEquals((first, code), (ExitCode.Success, ExitCode(1)))
        assertEquals(after, before)
        assertEquals(reopened, ExitCode.Success)
    }
  }

  test("12.0 starts again after a first start that ended as it recorded the identity") {
    StorageTestKit.tempDir.use { dir =>
      val db = dir / "db"
      for
        genesis <- withDijkstra(dir)
        _ <- IO.blocking {
          Files.createDirectory(db.toNioPath)
          Files.writeString((db / s"${NetworkIdentityFile.FileName}.tmp").toNioPath, "SCRB")
        }
        code <- Main.run(follow(db.toString, "12.0", genesis.toString))
        left <- fs2.io.file.Files[IO].exists(db / s"${NetworkIdentityFile.FileName}.tmp")
      yield
        assertEquals(code, ExitCode.Success)
        assert(!left)
    }
  }

  // as before 12.0: the log's file is data of nobody's in a directory without an identity
  test("a new database directory that holds the node's log is refused, under every build") {
    StorageTestKit.tempDir.use { dir =>
      for
        genesis <- withDijkstra(dir)
        codes <- ReferenceBuild.values.toList.traverse { build =>
          val db = dir / build.name
          Main.run(
            follow(db.toString, build.name, genesis.toString) ++
              List("--log-file", (db / "node.log").toString)
          ) <* IO.blocking(
            assert(!Files.exists((db / NetworkIdentityFile.FileName).toNioPath), build.name)
          )
        }
      yield assertEquals(codes, ReferenceBuild.values.toList.as(ExitCode(1)))
    }
  }

  test("12.0 makes its endorser-block store where an empty linked directory is") {
    StorageTestKit.tempDir.use { dir =>
      val (db, disk) = (dir / "db", dir / "disk")
      for
        genesis <- withDijkstra(dir)
        _ <- Main.run(follow(db.toString, "12.0", genesis.toString))
        _ <- fs2.io.file.Files[IO].deleteRecursively(db / "leios")
        _ <- IO.blocking {
          Files.createDirectory(disk.toNioPath)
          Files.createSymbolicLink((db / "leios").toNioPath, disk.toNioPath)
        }
        code <- Main.run(follow(db.toString, "12.0", genesis.toString))
        linked <- IO.blocking(Files.isSymbolicLink((db / "leios").toNioPath))
        made <- IO.blocking(Files.exists((disk / "CURRENT").toNioPath))
      yield assertEquals((code, linked, made), (ExitCode.Success, true, true))
    }
  }

  // the log's file is there before the database is judged
  test("12.0 starts with its log in a directory that holds only an unbound identity, and again") {
    StorageTestKit.tempDir.use { dir =>
      val db = dir / "db"
      for
        genesis <- withDijkstra(dir)
        unbound = NodeSetup
          .fromDirectory(ReferenceBuild.Release12_0)(genesis)
          .fold(e => fail(e.message), _.identity)
          .copy(dijkstraGenesis = None)
        _ <- IO.blocking {
          Files.createDirectory(db.toNioPath)
          Files.writeString((db / NetworkIdentityFile.FileName).toNioPath, unbound.render)
        }
        args = follow(db.toString, "12.0", genesis.toString) ++
          List("--log-file", (db / "node.log").toString)
        first <- Main.run(args)
        again <- Main.run(args)
        logged <- IO.blocking(Files.size((db / "node.log").toNioPath))
        left <- fs2.io.file.Files[IO].list(db).compile.to(Set)
      yield
        // whatever else a run leaves is a store, which the admission of another build looks into
        assertEquals(
          (left -- DatabasePlace.paths(db)).map(_.fileName.toString),
          Set(NetworkIdentityFile.FileName, "leios.lock", "node.log")
        )
        assertEquals((first, again), (ExitCode.Success, ExitCode.Success))
        assert(logged > 0)
    }
  }

  test("12.0 reopens its own database without a snapshot, and one made in an empty directory") {
    StorageTestKit.tempDir.use { dir =>
      val db = dir / "db"
      for
        genesis <- withDijkstra(dir)
        _ <- cats.effect.IO.blocking(Files.createDirectory(db.toNioPath))
        first <- Main.run(follow(db.toString, "12.0", genesis.toString))
        written <- tree(db.toNioPath)
        again <- Main.run(follow(db.toString, "12.0", genesis.toString))
      yield
        assertEquals((first, again), (ExitCode.Success, ExitCode.Success))
        assert(!written.keySet.exists(_.startsWith("snapshots")), written.keySet)
    }
  }

  // the start records the Dijkstra genesis before it makes any file, so neither it nor the next
  // one takes the first start's files for another build's
  test("12.0 starts on a directory that holds only an identity without a binding, and again") {
    StorageTestKit.tempDir.use { dir =>
      for
        genesis <- withDijkstra(dir)
        identity = NodeSetup
          .fromDirectory(ReferenceBuild.Release12_0)(genesis)
          .fold(e => fail(e.message), _.identity)
        _ = assert(identity.dijkstraGenesis.isDefined)
        unbound = identity.copy(dijkstraGenesis = None)
        _ <- List("v6" -> unbound.renderAs(FormatVersion.V6), "v9" -> unbound.render).traverse_ {
          (name, recorded) =>
            val db = dir / name
            for
              _ <- IO.blocking {
                Files.createDirectory(db.toNioPath)
                Files.writeString((db / NetworkIdentityFile.FileName).toNioPath, recorded)
              }
              first <- Main.run(follow(db.toString, "12.0", genesis.toString))
              text <- IO.blocking(
                Files.readString((db / NetworkIdentityFile.FileName).toNioPath)
              )
              again <- Main.run(follow(db.toString, "12.0", genesis.toString))
            yield
              assertEquals((first, again), (ExitCode.Success, ExitCode.Success), name)
              assertEquals(text, identity.render, name)
        }
      yield ()
    }
  }

  // without a database directory the Leios build has no endorser-block store, so a certifying
  // block could never be applied: refused at start, before any store opens (#54)
  test(
    "leios-rc-2026w51 without --db or DatabasePath is refused at start, before any store opens"
  ) {
    Main
      .run(
        List(
          "follow",
          "--genesis-dir",
          "fixtures/dijkstra-devnet-w49/genesis",
          "--peer",
          "127.0.0.1:1",
          "--seconds",
          "5",
          "--reference-build",
          "leios-rc-2026w51"
        )
      )
      .map(assertEquals(_, ExitCode(1)))
  }

  // the database directory the configuration names is the run's (`DatabasePath`, completed into
  // the options before the store is admitted and opened there)
  test("leios-rc-2026w51 with DatabasePath from --config and no --db opens its store there") {
    StorageTestKit.tempDir.use { dir =>
      val genesis =
        java.nio.file.Path.of("fixtures", "dijkstra-devnet-w49", "genesis").toAbsolutePath
      val source = Files.readString(genesis.resolve("config.json"))
      val config = io.circe.parser
        .parse(source)
        .flatMap(_.asObject.toRight(new IllegalArgumentException("not an object")))
        .fold(e => fail(e.toString), identity)
      val rewritten = io.circe.Json
        .fromJsonObject(
          config.toList
            .foldLeft(config) { case (obj, (key, value)) =>
              if key.endsWith("GenesisFile") then
                value.asString.fold(obj)(file =>
                  obj.add(key, io.circe.Json.fromString(genesis.resolve(file).toString))
                )
              else obj
            }
            .add("DatabasePath", io.circe.Json.fromString((dir / "db").toString))
        )
        .noSpaces
      val file = (dir / "config.json").toNioPath
      for
        _ <- cats.effect.IO.blocking(Files.writeString(file, rewritten))
        code <- Main.run(
          List(
            "follow",
            "--config",
            file.toString,
            "--peer",
            "127.0.0.1:1",
            "--seconds",
            "2",
            "--reference-build",
            "leios-rc-2026w51"
          )
        )
        opened <- cats.effect.IO.blocking(Files.isDirectory((dir / "db" / "leios").toNioPath))
      yield
        assertEquals(code, ExitCode.Success)
        assert(opened, "no endorser-block store in the configured database directory")
    }
  }

  test("export-ledger-snapshot takes 11.2 as it takes 11.1: an empty database fails alike") {
    StorageTestKit.tempDir.use { dir =>
      def exported(build: String) =
        LedgerSnapshotExportCommand.run(
          List("--db", (dir / "db").toString, "--out", (dir / "out").toString) ++
            List("--reference-build", build)
        )
      for
        under11_1 <- exported("11.1")
        under11_2 <- exported("11.2")
      yield
        assertEquals(under11_2, under11_1)
        assertEquals(under11_2, ExitCode(1))
    }
  }

  test("an unknown build is refused as a usage error, exit status 2") {
    StorageTestKit.tempDir.use { dir =>
      Main.run(follow((dir / "db").toString, "11.1.3")).map(assertEquals(_, ExitCode(2)))
    }
  }
