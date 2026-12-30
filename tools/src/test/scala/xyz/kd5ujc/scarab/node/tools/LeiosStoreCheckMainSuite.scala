// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.tools

import cats.effect.{ExitCode, IO}
import fs2.io.file.{Files, Path}
import munit.CatsEffectSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.storage.{LeiosStoreLocks, LeiosStoreSuite, RocksLeiosStore}
import xyz.kd5ujc.scarab.storage.StorageTestKit.tempDir

/** What [[LeiosStoreCheckMain]] says of a stopped node's endorser-block store, and that it makes
  * none: `devnet.py leios-traffic` runs it between two starts of a node (#1979).
  */
class LeiosStoreCheckMainSuite extends CatsEffectSuite:
  private def check(db: Path): IO[ExitCode] =
    LeiosStoreCheckMain.run(List("--db", db.toString, "--points", s"7:${"ab" * 32}"))

  private def entries(dir: Path): IO[Set[String]] =
    Files[IO].walk(dir).map(dir.relativize(_).toString).compile.to(Set)

  test("a database without an endorser-block store is refused, and none is made in it") {
    tempDir.use { dir =>
      for
        before <- entries(dir)
        absent <- check(dir)
        kept <- entries(dir)
        _ <- Files[IO].createDirectory(dir / "leios")
        emptied <- entries(dir)
        empty <- check(dir)
        keptEmpty <- entries(dir)
      yield
        assertEquals((absent, empty), (ExitCode.Error, ExitCode.Error))
        assertEquals((kept, keptEmpty), (before, emptied))
    }
  }

  test("a store is asked for the points") {
    tempDir.use { dir =>
      LeiosStoreLocks
        .resource[IO]
        .flatMap(locks =>
          LeiosStoreSuite.allowing(RocksLeiosStore.resource[IO](dir / "leios", locks))
        )
        .use_ *> check(dir).map(assertEquals(_, ExitCode.Success))
    }
  }

  test("the digest of a closure tells its transactions' bytes, their order and their bounds") {
    val (a, b) = (Bytes(Vector[Byte](1, 2)), Bytes(Vector[Byte](3, 4)))
    val closures = Vector(
      Vector(a, b),
      Vector(b, a),
      Vector(a),
      Vector.empty,
      Vector(a ++ b),
      Vector(a.take(1), a.drop(1) ++ b)
    )
    val digests = closures.map(LeiosStoreCheckMain.closureDigest)
    assertEquals(digests.distinct.size, closures.size)
    assertEquals(LeiosStoreCheckMain.closureDigest(Vector(a.compact, b)), digests(0))
  }
