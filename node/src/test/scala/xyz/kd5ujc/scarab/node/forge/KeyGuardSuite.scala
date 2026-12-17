// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import cats.effect.{IO, Ref, Resource}
import cats.mtl.Handle
import cats.syntax.all.*
import java.io.{BufferedReader, InputStreamReader, OutputStreamWriter}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, StandardCopyOption}
import java.nio.file.attribute.PosixFilePermissions
import munit.CatsEffectSuite
import xyz.kd5ujc.scarab.ledger.{ForgeError, ForgeKeyProblem}
import xyz.kd5ujc.scarab.storage.DatabaseOwnership

/** The permission check mirrors `checkVRFFilePermissions` of cardano-node 11.1.3: any "other"
  * access refuses, any "group" access warns, owner-only passes. The lock is ours.
  */
class KeyGuardSuite extends CatsEffectSuite:
  private val dbLocksFixture = ResourceSuiteLocalFixture(
    "db-locks",
    DatabaseOwnership.Locks.resource[IO]
  )
  override def munitFixtures = List(dbLocksFixture)
  private given dbLocks(using DummyImplicit): DatabaseOwnership.Locks[IO] = dbLocksFixture()

  private def file(dir: Path, name: String, mode: String): Path =
    val p = Files.createFile(dir.resolve(name))
    Files.setPosixFilePermissions(p, PosixFilePermissions.fromString(mode))
    p

  private val dir = FunFixture[Path](
    _ => Files.createTempDirectory("key-guard"),
    d =>
      Files
        .walk(d)
        .sorted(java.util.Comparator.reverseOrder())
        .forEach(Files.delete(_))
  )

  dir.test("0600 and 0400 pass without a warning") { d =>
    assertEquals(
      KeyFilePermissions.check(file(d, "a", "rw-------")),
      Right(KeyFileAccess.OwnerOnly)
    )
    assertEquals(
      KeyFilePermissions.check(file(d, "b", "r--------")),
      Right(KeyFileAccess.OwnerOnly)
    )
  }

  dir.test("0640 and 0660 warn, 0610 too (any group bit)") { d =>
    assertEquals(
      KeyFilePermissions.check(file(d, "a", "rw-r-----")),
      Right(KeyFileAccess.GroupAccess(0x1a0))
    )
    assertEquals(
      KeyFilePermissions.check(file(d, "b", "rw-rw----")),
      Right(KeyFileAccess.GroupAccess(0x1b0))
    )
    assertEquals(
      KeyFilePermissions.check(file(d, "c", "rw---x---")),
      Right(KeyFileAccess.GroupAccess(0x188))
    )
  }

  dir.test("every other bit refuses, group bits or not") { d =>
    List("rw-r--r--" -> 0x1a4, "rw----r--" -> 0x184, "rw------x" -> 0x181).zipWithIndex
      .foreach { case ((m, mode), i) =>
        val p = file(d, s"f$i", m.take(9))
        assertEquals(
          KeyFilePermissions.check(p),
          Left(ForgeError.KeyFile(p.toString, ForgeKeyProblem.OtherPermissions(mode)))
        )
      }
  }

  dir.test("a missing file is a typed Io error") { d =>
    assert(
      KeyFilePermissions.check(d.resolve("none")).left.exists {
        case ForgeError.KeyFile(_, ForgeKeyProblem.Io(_)) => true
        case _                                            => false
      }
    )
  }

  private def guarded[A](
      vrf: Path,
      kes: Path,
      lock: Boolean,
      seen: Ref[IO, Vector[ForgeEvent]]
  )(body: IO[A]): IO[Either[ForgeError, A]] =
    Handle
      .allow[ForgeError] {
        KeyGuard
          .resource[IO](
            vrf,
            kes,
            lock,
            new ForgeEvents[IO]:
              def emit(event: ForgeEvent): IO[Unit] = seen.update(_ :+ event)
          )
          .use(_ => body)
          .map(Right(_))
      }
      .rescue(e => IO.pure(Left(e)))

  dir.test("group access is reported as an event and does not stop the start") { d =>
    val vrf = file(d, "vrf", "rw-r-----")
    val kes = file(d, "kes", "rw-------")
    Ref.of[IO, Vector[ForgeEvent]](Vector.empty).flatMap { seen =>
      guarded(vrf, kes, lock = true, seen)(IO.unit).flatMap { r =>
        assertEquals(r, Right(()))
        seen.get
          .map(e => assertEquals(e, Vector(ForgeEvent.KeyFileGroupAccess(vrf.toString, 0x1a0))))
      }
    }
  }

  dir.test("other access refuses before anything is locked") { d =>
    val vrf = file(d, "vrf", "rw-r--r--")
    val kes = file(d, "kes", "rw-------")
    Ref.of[IO, Vector[ForgeEvent]](Vector.empty).flatMap { seen =>
      guarded(vrf, kes, lock = true, seen)(IO.unit).map { r =>
        assertEquals(
          r,
          Left(ForgeError.KeyFile(vrf.toString, ForgeKeyProblem.OtherPermissions(0x1a4)))
        )
        assert(!Files.exists(KeyGuard.lockFile(kes)))
      }
    }
  }

  dir.test("a second acquire is refused while the first is held, and works after release") { d =>
    val vrf = file(d, "vrf", "rw-------")
    val kes = file(d, "kes", "rw-------")
    Ref.of[IO, Vector[ForgeEvent]](Vector.empty).flatMap { seen =>
      val refused = Left(
        ForgeError.KeyFile(
          kes.toString,
          ForgeKeyProblem.InstanceLocked(KeyGuard.lockFile(kes).toString)
        )
      )
      for
        outer <- guarded(vrf, kes, lock = true, seen)(
          guarded(vrf, kes, lock = true, seen)(IO.unit)
        )
        _ = assertEquals(outer, Right(refused))
        again <- guarded(vrf, kes, lock = true, seen)(IO.unit)
        _ = assertEquals(again, Right(()))
      yield ()
    }
  }

  dir.test("with the lock off a second instance starts") { d =>
    val vrf = file(d, "vrf", "rw-------")
    val kes = file(d, "kes", "rw-------")
    Ref.of[IO, Vector[ForgeEvent]](Vector.empty).flatMap { seen =>
      guarded(vrf, kes, lock = true, seen)(guarded(vrf, kes, lock = false, seen)(IO.unit))
        .map(r => assertEquals(r, Right(Right(()))))
    }
  }

  dir.test("the lock sits beside the key, named after it") { d =>
    val kes = file(d, "kes.skey", "rw-------")
    Handle
      .allow[ForgeError](KeyGuard.held[IO](kes, lock = true).use(IO.pure))
      .rescue(e => IO.raiseError(new AssertionError(e.message)))
      .map(held => assertEquals(held, Some(d.resolve(".kes.skey.scarab-lock"))))
  }

  dir.test(
    "a rotation that switches the key's link and removes the old generation does not free the lock"
  ) { d =>
    // the rotation driver's layout (`scripts/pool/rotate_kes.py`): the key is read through `current`
    val first = Files.createDirectory(d.resolve("gen-000000-00000000"))
    file(first, "kes.skey", "rw-------")
    Files.createSymbolicLink(d.resolve("current"), first.getFileName)
    val kes = d.resolve("current").resolve("kes.skey")
    def second: IO[Option[ForgeError]] =
      Handle
        .allow[ForgeError](KeyGuard.held[IO](kes, lock = true).use_.as(Option.empty[ForgeError]))
        .rescue(e => IO.pure(Some(e)))
    // what the driver does once the node took the new pair: a new link renamed over `current`, then
    // the old generation overwritten and removed
    def rotate: IO[Unit] = IO.blocking {
      val next = Files.createDirectory(d.resolve("gen-000001-00000040"))
      file(next, "kes.skey", "rw-------")
      val link = Files.createSymbolicLink(d.resolve("current.tmp"), next.getFileName)
      Files.move(link, d.resolve("current"), StandardCopyOption.ATOMIC_MOVE)
      Files
        .walk(first)
        .sorted(java.util.Comparator.reverseOrder())
        .forEach(Files.delete(_))
    }
    Handle
      .allow[ForgeError](
        KeyGuard.held[IO](kes, lock = true).use(held => rotate *> second.map((held, _)))
      )
      .rescue(e => IO.raiseError(new AssertionError(e.message)))
      .map { (held, other) =>
        other match
          case Some(ForgeError.KeyFile(file, ForgeKeyProblem.InstanceLocked(lock))) =>
            assertEquals(file, kes.toString)
            assertEquals(Some(Path.of(lock)), held)
          case found =>
            fail(s"a second instance after the rotation: expected InstanceLocked, got $found")
        // beside the link, in the key directory the rotation leaves alone
        assertEquals(held, Some(d.resolve(".current.kes.skey.scarab-lock")))
      }
  }

  /** What [[KeyGuard.loaded]] of `load` ends with: `Right` when it gives credentials, or the error
    * raised.
    */
  private def loadedOf(load: => Either[ForgeError, PoolCredentials]): IO[Either[ForgeError, Unit]] =
    Handle
      .allow[ForgeError](KeyGuard.loaded[IO](load).as[Either[ForgeError, Unit]](Right(())))
      .rescue(error => IO.pure(Left(error)))

  test("a read of the credentials that throws fails the start with a typed defect") {
    val broken = new IllegalStateException("a reader that threw")
    loadedOf(throw broken).map(r => assertEquals(r, Left(ForgeError.KeyFilesDefect(broken))))
  }

  test("a read of the credentials that refuses fails the start with its own error") {
    val refused = ForgeError.KeyFile("kes", ForgeKeyProblem.Io(new java.io.IOException("gone")))
    loadedOf(Left(refused)).map(r => assertEquals(r, Left(refused)))
  }

  dir.test(
    "first-time KES lease is refused while an ancestor deletion lock is held, and succeeds once released"
  ) { d =>
    val keysDir = Files.createDirectory(d.resolve("keys"))
    val kes = file(keysDir, "kes.skey", "rw-------")
    val siblingLock = d.resolve(".keys.scarab-lock")
    val holderScript =
      """import fcntl, os, sys
        |fd = os.open(sys.argv[1], os.O_CREAT | os.O_RDWR | os.O_NOFOLLOW | os.O_NONBLOCK, 0o600)
        |fcntl.lockf(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        |sys.stdout.write("LOCKED\n")
        |sys.stdout.flush()
        |sys.stdin.readline()
        |os.close(fd)
        |""".stripMargin
    val holder = Resource.make(
      IO.blocking {
        val pb = new ProcessBuilder("python3", "-c", holderScript, siblingLock.toString)
        pb.redirectErrorStream(true)
        val proc = pb.start()
        val reader = new BufferedReader(
          new InputStreamReader(proc.getInputStream, StandardCharsets.UTF_8)
        )
        val ready = reader.readLine()
        assertEquals(ready, "LOCKED")
        (proc, reader)
      }
    ) { case (proc, reader) =>
      IO.blocking {
        val _ = Either.catchNonFatal {
          val w = new OutputStreamWriter(proc.getOutputStream, StandardCharsets.UTF_8)
          w.write("\n")
          w.flush()
          w.close()
        }
        val _ = Either.catchNonFatal(reader.close())
        val _ = proc.waitFor()
        if proc.isAlive then proc.destroyForcibly()
      }
    }

    def attemptHeld: IO[Either[ForgeError, Option[Path]]] =
      Handle
        .allow[ForgeError](KeyGuard.held[IO](kes, lock = true).use(p => IO.pure(Right(p))))
        .rescue(e => IO.pure(Left(e)))

    for
      blocked <- holder.use(_ =>
        attemptHeld.map { res =>
          (res, Files.exists(KeyGuard.lockFile(kes)))
        }
      )
      (whileHeld, createdWhileHeld) = blocked
      _ = assertEquals(
        whileHeld,
        Left(
          ForgeError.KeyFile(
            kes.toString,
            ForgeKeyProblem.InstanceLocked(KeyGuard.lockFile(kes).toString)
          )
        )
      )
      _ = assert(!createdWhileHeld, "first-time KES lock file must not be created during teardown")
      afterRelease <- attemptHeld
      _ = assertEquals(afterRelease, Right(Some(KeyGuard.lockFile(kes))))
    yield ()
  }

  dir.test(
    "an unlocked persistent ancestor lease behind a symlinked parent does not block KES startup"
  ) { d =>
    val real = Files.createDirectory(d.resolve("real"))
    val realKeys = Files.createDirectory(real.resolve("keys"))
    file(realKeys, "kes.skey", "rw-------")
    // Unlocked persistent sibling leases left behind by earlier teardown.
    Files.createFile(real.resolve(".keys.scarab-lock"))
    Files.createFile(d.resolve(".real.scarab-lock"))
    val alias = Files.createSymbolicLink(d.resolve("alias"), real.getFileName)
    val kesViaAlias = alias.resolve("keys").resolve("kes.skey")

    Handle
      .allow[ForgeError](KeyGuard.held[IO](kesViaAlias, lock = true).use(p => IO.pure(Right(p))))
      .rescue(e => IO.pure(Left(e)))
      .map { got =>
        assertEquals(got, Right(Some(KeyGuard.lockFile(kesViaAlias))))
        assert(Files.exists(realKeys.resolve(".kes.skey.scarab-lock")))
      }
  }
