// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{IO, Resource}
import cats.mtl.{Handle, Raise}
import cats.syntax.all.*
import fs2.io.file.{Files, Path}
import munit.CatsEffectSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.StorageError
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint, ReferenceBuild}
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word32, Word64}
import xyz.kd5ujc.scarab.storage.{
  AdmittedDatabase,
  LeiosStore,
  LeiosStoreError,
  LeiosStoreLocks,
  LeiosStoreSuite
}

/** The node's endorser-block store ([[LeiosStorage]]): the Leios build's run opens it at `leios/`
  * in its database directory and closes it with the run, as cardano-node b004fe0c opens and closes
  * its LeiosDB (`Run.hs:383-402`); a release build's run opens none, nor does a run whose
  * `LeiosDbConfig` keeps the store in memory or that has no database directory.
  */
class LeiosStorageSuite extends CatsEffectSuite:
  import LeiosStorageSuite.{*, given}

  private val dirs = ResourceFunFixture(Files.forAsync[IO].tempDirectory)

  private def opened(
      build: ReferenceBuild,
      db: Option[Path]
  ): Resource[IO, Option[LeiosStore[IO]]] =
    LeiosStoreLocks
      .resource[IO]
      .flatMap(locks =>
        // a configuration `follow` refuses opens nothing
        LeiosStorage
          .follows(build, db)
          .fold(
            _ => Resource.pure[IO, Option[LeiosStore[IO]]](None),
            _ =>
              db.flatTraverse(dir =>
                Resource
                  .make(
                    ok(admitted(build, dir).flatMap(LeiosStorage.resource[IO](_, locks).allocated))
                  )(_._2)
                  .map(_._1)
              )
          )
      )

  private def admitted(build: ReferenceBuild, db: Path)(using
      Raise[IO, StorageError]
  ): IO[AdmittedDatabase] =
    AdmittedDatabase.admit[IO](db, AdmittedDatabase.Request(None, BigInt(0), build))

  private def exists(path: Path): IO[Boolean] = Files.forAsync[IO].exists(path)

  dirs.test(
    "the Leios build opens the store at leios/ of the database, and closes it with the run"
  ) { db =>
    for
      written <- opened(ReferenceBuild.Leios, Some(db)).use {
        case None => IO.raiseError(new AssertionError("no store under the Leios build"))
        case Some(s) =>
          for
            _ <- ok(LeiosFetchRig.write(s, point, LeiosStoreSuite.body(1), Vector.empty))
            points <- ok(s.scanEbPoints)
            opened <- exists(db / "leios")
          yield (points, opened)
      }
      // released: the next run opens it again and finds what the last one wrote
      again <- opened(ReferenceBuild.Leios, Some(db)).use(
        _.traverse(s => ok(s.scanEbPoints))
      )
    yield
      assertEquals(written, (Vector(point), true))
      assertEquals(again, Some(Vector(point)))
  }

  dirs.test("the store refuses calls once the run has released it") { db =>
    opened(ReferenceBuild.Leios, Some(db)).allocated.flatMap { (store, release) =>
      release *> store
        .traverse(s => attempt(s.scanEbPoints))
        .map(r => assertEquals(r, Some(Left(StorageError.LeiosStore(LeiosStoreError.Closed)))))
    }
  }

  dirs.test("a release build's run opens no store and makes nothing of it") { db =>
    Vector(ReferenceBuild.Release11_1, ReferenceBuild.Release11_2)
      .traverse(build => opened(build, Some(db)).use(store => IO.pure(store.isEmpty)))
      .flatMap(none =>
        (exists(db / "leios"), exists(db / "leios.lock")).tupled
          .map(made => assertEquals((none, made), (Vector(true, true), (false, false))))
      )
  }

  dirs.test("a Leios run without a database is refused and opens nothing") { db =>
    (opened(ReferenceBuild.Leios, None).use(s => IO.pure(s.isEmpty)), exists(db / "leios")).tupled
      .map(r => assertEquals(r, (true, false)))
  }

  test("a build that keeps a store names the missing database directory on refusal") {
    import xyz.kd5ujc.scarab.ledger.{ConfigError, ConfigProblem}
    val dir = Path("db")
    val missing = ConfigProblem.LeiosStoreRequired(ReferenceBuild.Leios)
    assertEquals(LeiosStorage.follows(ReferenceBuild.Leios, Some(dir)), Right(()))
    assertEquals(LeiosStorage.follows(ReferenceBuild.Leios, None), Left(ConfigError(missing)))
    assert(missing.message.startsWith("--db:"))
    Vector(ReferenceBuild.Release11_1, ReferenceBuild.Release11_2).foreach { build =>
      assertEquals(LeiosStorage.follows(build, None), Right(()))
    }
  }

  dirs.test("a store the node cannot open raises the store's typed cause") { db =>
    // a file where the store's directory goes: not a database
    Files
      .forAsync[IO]
      .writeAll(db / "leios")(fs2.Stream.emits(Array[Byte](1, 2, 3)))
      .compile
      .drain *>
      LeiosStoreLocks
        .resource[IO]
        .use(locks =>
          attempt(
            admitted(ReferenceBuild.Leios, db).flatMap(LeiosStorage.resource[IO](_, locks).use_)
          )
        )
        .map {
          case Left(StorageError.LeiosStore(_: LeiosStoreError)) => ()
          case other => fail(s"expected the store's typed refusal, got $other")
        }
  }

object LeiosStorageSuite:
  val point: EbPoint =
    EbPoint(
      Word64.from(BigInt(7)).fold(e => throw new AssertionError(e.toString), identity),
      EbHash.fromBytes(Bytes(Vector.fill(32)(1.toByte)))
    )

  def word32(n: Long): Word32 =
    Word32.from(BigInt(n)).fold(e => throw new AssertionError(e.toString), identity)

  def attempt[A](body: Handle[IO, StorageError] ?=> IO[A]): IO[Either[StorageError, A]] =
    Handle
      .allow[StorageError](body.map(_.asRight[StorageError]))
      .rescue(e => IO.pure(e.asLeft[A]))

  def ok[A](body: Handle[IO, StorageError] ?=> IO[A]): IO[A] =
    attempt(body).flatMap(_.fold(e => IO.raiseError(new AssertionError(e.toString)), IO.pure))

  /** The store's own calls, with its errors as the node lifts them. */
  given (using Handle[IO, StorageError]): cats.mtl.Raise[IO, LeiosStoreError] =
    LeiosStorage.lifted[IO]
