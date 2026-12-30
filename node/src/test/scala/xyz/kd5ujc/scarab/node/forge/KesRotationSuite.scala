// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import cats.effect.{IO, Ref, Resource}
import cats.mtl.{Handle, Raise}
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.{Files, LinkOption, Path}
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.nio.channels.FileChannel
import java.io.IOException
import java.util.concurrent.CountDownLatch
import scala.collection.mutable.ArrayBuffer
import scala.jdk.CollectionConverters.*
import scala.concurrent.duration.*
import munit.CatsEffectSuite
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.kes.Sum6KesSigning
import xyz.kd5ujc.scarab.crypto.secret.Scratch
import xyz.kd5ujc.scarab.crypto.vrf.Draft03Prover
import xyz.kd5ujc.scarab.ledger.{
  Block,
  ForgeError,
  ForgeKeyProblem,
  Header,
  KesFileFailureCause,
  KesFileOperation,
  KesStageMismatch,
  KeyJsonProblem,
  OCertError
}
import xyz.kd5ujc.scarab.ledger.TestLedger
import xyz.kd5ujc.scarab.ledger.json.JsonKind
import xyz.kd5ujc.scarab.ledger.TestLedger.Key
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.storage.DatabaseOwnership
import xyz.kd5ujc.scarab.crypto.bls.{
  BlsFixtures,
  SecretKey as BlsSecret,
  VerificationKey as BlsVerification
}

/** KES key persistence, erasure and rotation (H2a, #116): the evolved key is written back and its
  * predecessor overwritten; a crash at any step leaves a usable key; SIGHUP's reload switches only
  * to credentials the chain would accept.
  */
class KesRotationSuite extends CatsEffectSuite with FailsOnUncaught with ForgeFixture:
  private val dbLocksFixture = ResourceSuiteLocalFixture(
    "db-locks",
    DatabaseOwnership.Locks.resource[IO]
  )
  override def munitFixtures = List(dbLocksFixture)
  private given dbLocks(using DummyImplicit): DatabaseOwnership.Locks[IO] = dbLocksFixture()

  // ---- fixtures

  private def be8(n: Long) = Array.tabulate[Byte](8)(i => (n >> (8 * (7 - i))).toByte)

  /** Credentials for `cold`'s pool: the KES key of `seed` at period 0 and a certificate for it. */
  private def hotFor(cold: Key, seed: Int, start: Int, sequence: Int): HotCredentials =
    val kes = Sum6KesSigning.generate(Bytes.fromArray(Array.fill(32)(seed.toByte))).toOption.get
    val signable =
      Bytes.fromArray(kes.verificationKey.toArray ++ be8(sequence) ++ be8(start))
    HotCredentials(
      kes,
      Header.OpCert(kes.verificationKey, sequence, start, cold.sign(signable)),
      cold.vkey
    )

  private def head(major: Int, n: Int): String =
    if n < 24 then f"${(major << 5) + n}%02x"
    else if n < 256 then f"${(major << 5) + 24}%02x$n%02x"
    else f"${(major << 5) + 25}%02x$n%04x"

  private def bstr(b: Bytes): String = head(2, b.size) + b.hex

  private def opCertText(h: HotCredentials): String =
    val oc = h.opCert
    val cbor = "82" + "84" + bstr(oc.hotVkey) + head(0, oc.sequence.toInt) +
      head(0, oc.kesPeriod.toInt) + bstr(oc.sigma) + bstr(h.coldVkey)
    s"""{"type": "${KeyFiles.OpCertType}", "description": "", "cborHex": "$cbor"}"""

  private def vrfText(key: Draft03Prover.SigningKey): String =
    s"""{"type": "${KeyFiles.VrfSigningKeyType}", "description": "", "cborHex": "${bstr(
        key.toBytes
      )}"}"""

  private final case class Files3(dir: Path):
    val vrf: Path = dir.resolve("vrf.skey")
    val kes: Path = dir.resolve("kes.skey")
    val cert: Path = dir.resolve("node.cert")
    def next: Path = dir.resolve("kes.skey.next")

    /** What an operator (or the rotation driver) leaves in the key directory. */
    /** The pool's own credentials: its VRF key, KES key and certificate. */
    def installPool(p: Pool): Unit =
      Files.writeString(vrf, vrfText(p.creds.vrf))
      install(p.creds.hot)

    def install(h: HotCredentials): Unit =
      Files.writeString(kes, LegacyKeyFiles.kesEnvelope(kes.toString, h.kes).toOption.get)
      Files.writeString(cert, opCertText(h))

    /** The key as the file holds it, without any recovery. */
    def onDisk: Sum6KesSigning.SigningKey =
      KeyFiles.kesSigningKey(kes.toString, Files.readString(kes)).toOption.get

  /** A key directory with a VRF key in it, which a reload reads; a forging test puts the pool's own
    * there ([[Files3.installPool]]).
    */
  private def withDir[A](body: Files3 => IO[A]): IO[A] =
    IO.blocking {
      val files = Files3(Files.createTempDirectory("kes-rotation"))
      val vrf = Draft03Prover.SigningKey.fromSeed(Bytes.fromArray(Array.fill(32)(9.toByte)))
      Files.writeString(files.vrf, vrfText(vrf.toOption.get))
      files
    }.flatMap { files =>
      body(files).guarantee(IO.blocking(removeTree(files.dir)))
    }

  private def removeTree(dir: Path): Unit =
    if Files.exists(dir) then
      Files
        .walk(dir)
        .sorted(java.util.Comparator.reverseOrder())
        .forEach(p => Files.deleteIfExists(p))

  private def source(files: Files3): IO[HotKeySource[IO]] =
    HotKeySource.files[IO](files.vrf, files.kes, files.cert, files.kes)

  private def evolvedTo(h: HotCredentials, period: Int): Sum6KesSigning.SigningKey =
    h.kes.evolveTo(period).toOption.get
    h.kes

  private def refusals(h: Harness): IO[Vector[ReloadRefusal]] =
    h.seen.map(_.collect { case ForgeEvent.KesReloadRefused(r) => r })

  private def sequenceOf(raw: Bytes): BigInt =
    Block.decode(raw, geometry.byron.epochSlots).toOption.get.header match
      case s: Header.Shelley => s.opCert.sequence
      case other             => fail(s"not a Praos header: $other")

  private def rightOrFail[A](value: Either[ForgeError, A]): A =
    value.fold(error => fail(error.message), identity)

  /** The recovery a start makes of the key file of `f`, whose certificate is the one installed. */
  private def recovered(f: Files3): Either[ForgeError, Sum6KesSigning.SigningKey] =
    KesFiles.recover(f.kes, certified(f))

  private def recoveredWith(
      f: Files3,
      ops: KesFiles.FileOps,
      parsed: Path => Either[ForgeError, Sum6KesSigning.SigningKey] = KeyFiles.kesSigningKey(_)
  ): Either[ForgeError, Sum6KesSigning.SigningKey] =
    KesFiles.recoverWith(f.kes, ops, certified(f), parsed)

  private def certified(f: Files3): Bytes =
    rightOrFail(KeyFiles.opCert(f.cert.toString, Files.readString(f.cert)))._1.hotVkey

  /** The rename protocol: the write-back where there is no atomic exchange, and recovery. */
  private trait Renaming extends KesFiles.FileOps:
    override def exchange(next: Path, file: Path): KesFiles.Exchange =
      KesFiles.Exchange.Unsupported(NoExchange.Refused(22))

  /** The exchange protocol, with the exchange done in three moves: the same outcomes as
    * `renameat2(RENAME_EXCHANGE)` (nothing moves when either file is not there), on any file
    * system, for the boundaries.
    */
  private trait Swapping extends KesFiles.FileOps:
    override def exchange(next: Path, file: Path): KesFiles.Exchange =
      if !Files.exists(file) || !Files.exists(next) then KesFiles.Exchange.Absent
      else
        val aside = file.resolveSibling(file.getFileName.toString + ".swap")
        Files.move(file, aside)
        Files.move(next, file)
        Files.move(aside, next)
        KesFiles.Exchange.Swapped

  // ---- the key file: replacement and recovery

  test("an evolved key replaces the key in the file, which no longer holds the earlier one") {
    withDir { f =>
      IO {
        val h = hotFor(TestLedger.key(), 5, 0, 0)
        f.install(h)
        val first = Files.readString(f.kes)
        val key = f.onDisk
        assertEquals(key.period, 0)
        key.evolveTo(7)
        assert(KesFiles.persist(f.kes, key).isInstanceOf[Persisted.Written])
        assertEquals(f.onDisk.period, 7)
        assertEquals(f.onDisk.verificationKey, h.kes.verificationKey)
        assertNotEquals(Files.readString(f.kes), first)
        assert(!Files.exists(f.next), "the staging file is gone")
        // the same key again, or an earlier one, changes nothing
        assertEquals(KesFiles.persist(f.kes, key), Persisted.Unchanged)
        assertEquals(KesFiles.persist(f.kes, f.onDisk.copy), Persisted.Unchanged)
        // another KES key in the file is somebody's rotation: left alone
        val other = hotFor(TestLedger.key(), 6, 0, 1)
        assertEquals(KesFiles.persist(f.kes, other.kes), Persisted.Superseded)
        assertEquals(f.onDisk.verificationKey, h.kes.verificationKey)
      }
    }
  }

  test("a crash between writing the new key and erasing the old one loses neither") {
    withDir { f =>
      IO {
        val h = hotFor(TestLedger.key(), 5, 0, 0)
        f.install(h)
        val evolved = f.onDisk
        evolved.evolveTo(9)
        // crashed after step 1: both files are complete; the later one is used and the swap finished
        assertEquals(KesFiles.stage(f.kes, evolved), Right(()))
        assertEquals(f.onDisk.period, 0)
        assert(Files.exists(f.next))
        assertEquals(recovered(f).map(_.period), Right(9))
        assert(!Files.exists(f.next))
        assertEquals(KeyFiles.kesSigningKey("k", Files.readString(f.kes)).map(_.period), Right(9))
      }
    }
  }

  test("a crash after the old key was erased, before the rename, leaves the new key") {
    withDir { f =>
      IO {
        f.install(hotFor(TestLedger.key(), 5, 0, 0))
        val evolved = f.onDisk
        evolved.evolveTo(12)
        assertEquals(KesFiles.stage(f.kes, evolved), Right(()))
        assertEquals(KesFiles.scrub(f.kes), Right(()))
        assert(Files.readAllBytes(f.kes).forall(_ == 0), "the old key is overwritten")
        assertEquals(recovered(f).map(_.period), Right(12))
        assert(!Files.exists(f.next))
        assertEquals(f.onDisk.period, 12)
      }
    }
  }

  test("staging and predecessor scrub finish deterministic short writes") {
    withDir { f =>
      IO {
        val h = hotFor(TestLedger.key(), 51, 0, 0)
        f.install(h)
        val evolved = f.onDisk
        evolved.evolveTo(6)
        val writes = ArrayBuffer.empty[Int]
        val short = new Renaming:
          override def write(channel: FileChannel, bytes: ByteBuffer, position: Long): Int =
            val originalLimit = bytes.limit()
            bytes.limit(math.min(originalLimit, bytes.position() + 7))
            val count = channel.write(bytes, position)
            bytes.limit(originalLimit)
            writes += count
            count
        assertEquals(
          KesFiles.persistWith(f.kes, evolved, short),
          Persisted.Written(WriteProtocol.Renamed(NoExchange.Refused(22)))
        )
        assert(writes.size > 2, s"expected repeated partial writes, saw ${writes.size}")
        assertEquals(f.onDisk.period, 6)
        assert(Files.readAllBytes(f.kes).exists(_ != 0), "the replacement key is complete")
        assert(!Files.exists(f.next))
      }
    }
  }

  test("a zero-progress staged write is a typed failure and leaves the predecessor intact") {
    withDir { f =>
      IO {
        f.install(hotFor(TestLedger.key(), 52, 0, 0))
        val before = Files.readAllBytes(f.kes).toVector
        val evolved = f.onDisk
        evolved.evolveTo(4)
        val stalled = new Renaming:
          override def write(channel: FileChannel, bytes: ByteBuffer, position: Long): Int = 0
        KesFiles.persistWith(f.kes, evolved, stalled) match
          case Persisted.Failed(
                ForgeError.KesFileFailure(
                  _,
                  KesFileOperation.StageWrite,
                  KesFileFailureCause.NoWriteProgress
                )
              ) =>
            ()
          case other => fail(s"expected typed staged-write failure, found $other")
        assertEquals(Files.readAllBytes(f.kes).toVector, before)
      }
    }
  }

  test("staged readback rejects a different KES period") {
    withDir { f =>
      IO {
        f.install(hotFor(TestLedger.key(), 56, 0, 0))
        val expected = f.onDisk
        expected.evolveTo(7)
        val wrongPeriod = f.onDisk
        wrongPeriod.evolveTo(6)
        val wrongPeriodText = rightOrFail(LegacyKeyFiles.kesEnvelope("staged", wrongPeriod))
        val wrongPeriodOps = new Renaming:
          override def readStage(s: Scratch, file: Path): s.Buffer =
            s.adopt(wrongPeriodText.getBytes(StandardCharsets.UTF_8))
        KesFiles.stageWith(f.kes, expected, wrongPeriodOps) match
          case Left(
                ForgeError.KesFileFailure(
                  _,
                  KesFileOperation.StageReadback,
                  KesFileFailureCause.StagedKeyMismatch(KesStageMismatch.Period(7, 6))
                )
              ) =>
            ()
          case other => fail(s"expected staged period mismatch, found $other")
        expected.forget()
        wrongPeriod.forget()
      }
    }
  }

  test("staged readback rejects a different verification key") {
    withDir { f =>
      IO {
        f.install(hotFor(TestLedger.key(), 57, 0, 0))
        val expected = f.onDisk
        expected.evolveTo(7)
        val foreign = hotFor(TestLedger.key(), 58, 0, 0).kes
        foreign.evolveTo(7)
        val foreignText = rightOrFail(LegacyKeyFiles.kesEnvelope("staged", foreign))
        val foreignOps = new Renaming:
          override def readStage(s: Scratch, file: Path): s.Buffer =
            s.adopt(foreignText.getBytes(StandardCharsets.UTF_8))
        KesFiles.stageWith(f.kes, expected, foreignOps) match
          case Left(
                ForgeError.KesFileFailure(
                  _,
                  KesFileOperation.StageReadback,
                  KesFileFailureCause.StagedKeyMismatch(
                    KesStageMismatch.VerificationKey(_, _)
                  )
                )
              ) =>
            ()
          case other => fail(s"expected staged identity mismatch, found $other")
        expected.forget()
        foreign.forget()
      }
    }
  }

  test("staged readback preserves malformed-envelope causes as typed failures") {
    withDir { f =>
      IO {
        f.install(hotFor(TestLedger.key(), 59, 0, 0))
        val evolved = f.onDisk
        evolved.evolveTo(3)
        val malformed = new Renaming:
          override def readStage(s: Scratch, file: Path): s.Buffer =
            s.adopt("not a KES envelope".getBytes(StandardCharsets.UTF_8))
        KesFiles.stageWith(f.kes, evolved, malformed) match
          case Left(
                ForgeError.KesFileFailure(
                  _,
                  KesFileOperation.StageReadback,
                  KesFileFailureCause.StageReadback(_)
                )
              ) =>
            ()
          case other => fail(s"expected typed staged readback failure, found $other")
        evolved.forget()
      }
    }
  }

  test("a failed rename after scrub recovers the sole valid staged key on retry") {
    withDir { f =>
      IO {
        f.install(hotFor(TestLedger.key(), 54, 0, 0))
        val evolved = f.onDisk
        evolved.evolveTo(8)
        var failed = false
        val failFirstRename = new Renaming:
          override def rename(next: Path, file: Path): Unit =
            if !failed then
              failed = true
              throw new IOException("injected atomic rename refusal")
            else super.rename(next, file)
        KesFiles.persistWith(f.kes, evolved, failFirstRename) match
          case Persisted.Failed(ForgeError.KesFileFailure(_, KesFileOperation.Rename, _)) => ()
          case other => fail(s"expected injected rename boundary failure, found $other")
        assert(Files.readAllBytes(f.kes).forall(_ == 0), "the predecessor was scrubbed")
        assert(Files.exists(f.next), "the staged key is the only valid key")
        assertEquals(
          KesFiles.persistWith(f.kes, evolved, failFirstRename),
          Persisted.Written(WriteProtocol.Renamed(NoExchange.Refused(22))),
          "the retry replaced the key file, by the rename"
        )
        assertEquals(f.onDisk.period, 8)
        assert(!Files.exists(f.next))
      }
    }
  }

  test("a post-rename directory sync failure is retried when the key is already in place") {
    withDir { f =>
      IO {
        f.install(hotFor(TestLedger.key(), 55, 0, 0))
        val evolved = f.onDisk
        evolved.evolveTo(9)
        var failSync = true
        var syncAttempts = 0
        val failOnce = new Renaming:
          override def forceDirectoryAfterRename(channel: FileChannel): Unit =
            syncAttempts += 1
            if failSync then
              failSync = false
              throw new IOException("injected post-rename sync failure")
        KesFiles.persistWith(f.kes, evolved, failOnce) match
          case Persisted.FailedAfterRename(
                ForgeError.KesFileFailure(_, KesFileOperation.DirectorySyncAfterRename, _),
                NoExchange.Refused(22)
              ) =>
            ()
          case other => fail(s"expected typed post-rename sync failure, found $other")
        assertEquals(f.onDisk.period, 9)
        assertEquals(KesFiles.persistWith(f.kes, evolved, failOnce), Persisted.Unchanged)
        assertEquals(syncAttempts, 2)
      }
    }
  }

  /** The removals of a stage and the forces of the directory, in their order. */
  private enum Entry:
    case Removed, Forced

  private class Entries(failing: Boolean = false) extends Swapping:
    var made: Vector[Entry] = Vector.empty
    private def forcing(): Unit =
      made :+= Entry.Forced
      if failing then throw new IOException("injected directory sync failure")
    override def remove(next: Path): Unit =
      super.remove(next)
      made :+= Entry.Removed
    override def forceDirectoryBeforeErase(channel: FileChannel): Unit = forcing()
    override def forceDirectoryAfterRename(channel: FileChannel): Unit = forcing()
    override def forceDirectoryAfterErase(channel: FileChannel): Unit = forcing()

  test("the directory is forced after the stage's name is removed, before the key is on disk") {
    withDir { f =>
      IO {
        f.install(hotFor(TestLedger.key(), 56, 0, 0))
        val evolved = f.onDisk
        evolved.evolveTo(1)
        def afterRemoval(entries: Entries) =
          entries.made.dropWhile(_ != Entry.Removed).take(2)
        val written = new Entries()
        assertEquals(
          KesFiles.persistWith(f.kes, evolved, written),
          Persisted.Written(WriteProtocol.Exchanged)
        )
        assertEquals(afterRemoval(written), Vector(Entry.Removed, Entry.Forced))
        // a second name of the key file, made after its force, is removed, and that is forced too
        val linked = new Entries():
          override def forceDirectoryAfterRename(channel: FileChannel): Unit =
            super.forceDirectoryAfterRename(channel)
            val _ = Files.createLink(f.next, f.kes)
        assertEquals(KesFiles.persistWith(f.kes, evolved, linked), Persisted.Unchanged)
        assertEquals(afterRemoval(linked), Vector(Entry.Removed, Entry.Forced))
        assert(!Files.exists(f.next))
      }
    }
  }

  test("a later key put over the key file once it was forced is forced too, before the erasure") {
    withDir { f =>
      IO {
        f.install(hotFor(TestLedger.key(), 58, 0, 0))
        val later = f.onDisk
        later.evolveTo(3)
        assertEquals(KesFiles.stage(f.kes, f.onDisk), Right(()))
        var forces = 0
        var beforeErasure = 0
        val ops = new Swapping:
          override def forceDirectoryAfterRename(channel: FileChannel): Unit =
            forces += 1
            if forces == 1 then publish(f, later)
          override def forcePredecessorFile(channel: FileChannel): Unit = beforeErasure = forces
        assertEquals(recoveredWith(f, ops).map(_.period), Right(3))
        assertEquals(beforeErasure, 2)
        assert(!Files.exists(f.next))
      }
    }
  }

  test("a recovery that finds nothing to put in order forces the directory, and takes the key") {
    withDir { f =>
      IO {
        f.install(hotFor(TestLedger.key(), 57, 0, 0))
        // a force that fails refuses nothing: nothing is erased after it
        Vector(false, true).foreach { failing =>
          val entries = new Entries(failing)
          assertEquals(recoveredWith(f, entries).map(_.period), Right(0))
          assertEquals(entries.made, Vector(Entry.Forced))
        }
      }
    }
  }

  test("the exchange leaves the new key in the file and no copy of the predecessor") {
    withDir { f =>
      IO {
        f.install(hotFor(TestLedger.key(), 65, 0, 0))
        val evolved = f.onDisk
        evolved.evolveTo(6)
        assertEquals(
          KesFiles.persistWith(f.kes, evolved, new Swapping {}),
          Persisted.Written(WriteProtocol.Exchanged)
        )
        assertEquals(f.onDisk.period, 6)
        assertEquals(listing(f.dir), Set("vrf.skey", "kes.skey", "node.cert"))
        evolved.forget()
      }
    }
  }

  // ---- #918: a key file moved away is never made again by the write-back

  test(
    "a key file moved away before the write-back looks is not made again, and nothing is staged"
  ) {
    // the write-back checks first, so this holds before either protocol is reached
    withDir { f =>
      IO {
        f.install(hotFor(TestLedger.key(), 66, 0, 0))
        val key = f.onDisk
        Files.move(f.kes, f.dir.resolve("moved-away"))
        key.evolveTo(3)
        assertEquals(KesFiles.persist(f.kes, key), Persisted.Absent(f.kes.toString))
        assertEquals(listing(f.dir), Set("vrf.skey", "node.cert", "moved-away"))
        key.forget()
      }
    }
  }

  List[(String, () => KesFiles.FileOps)](
    "exchange" -> (() => new Swapping {}),
    "rename" -> (() => new Renaming {})
  ).foreach { case (protocol, ops) =>
    test(s"$protocol: a key file moved away while the new key is being staged is not made again") {
      withDir { f =>
        IO {
          f.install(hotFor(TestLedger.key(), 67, 0, 0))
          val key = f.onDisk
          key.evolveTo(4)
          val base = ops()
          // the operator's `mv` lands after the write-back looked at the key file
          val moving = new KesFiles.FileOps:
            override def forceDirectoryBeforeErase(channel: FileChannel): Unit =
              Files.move(f.kes, f.dir.resolve("moved-away"))
            override def exchange(next: Path, file: Path): KesFiles.Exchange =
              base.exchange(next, file)
          assertEquals(KesFiles.persistWith(f.kes, key, moving), Persisted.Absent(f.kes.toString))
          assertEquals(listing(f.dir), Set("vrf.skey", "node.cert", "moved-away"))
          assertEquals(
            KeyFiles
              .kesSigningKey("k", Files.readString(f.dir.resolve("moved-away")))
              .map(_.period),
            Right(0),
            "the moved file is untouched"
          )
          key.forget()
        }
      }
    }
  }

  test("renameat2 RENAME_EXCHANGE swaps two files, and refuses when the key file is not there") {
    withDir { f =>
      IO {
        val a = f.dir.resolve("a")
        val b = f.dir.resolve("b")
        Files.writeString(a, "A")
        Files.writeString(b, "B")
        val swapped = KesFiles.AtomicExchange(a, b)
        assume(
          System.getProperty("os.name", "").startsWith("Linux"),
          "renameat2 is Linux's; elsewhere the write-back renames"
        )
        // on Linux it must work: a binding defect or a refusal here is a failure, not a skip
        assertEquals(swapped, KesFiles.Exchange.Swapped)
        assertEquals((Files.readString(a), Files.readString(b)), ("B", "A"))
        Files.delete(b)
        assertEquals(KesFiles.AtomicExchange(a, b), KesFiles.Exchange.Absent)
        assert(!Files.exists(b), "nothing is made at the key file's path")
        assertEquals(Files.readString(a), "B")
      }
    }
  }

  test("an exchange that finds the stage gone while the key file is there is a typed failure") {
    withDir { f =>
      IO {
        f.install(hotFor(TestLedger.key(), 69, 0, 0))
        val evolved = f.onDisk
        evolved.evolveTo(2)
        val vanishing = new Swapping:
          override def exchange(next: Path, file: Path): KesFiles.Exchange =
            Files.delete(next)
            super.exchange(next, file)
        KesFiles.persistWith(f.kes, evolved, vanishing) match
          case Persisted.Failed(
                ForgeError.KesFileFailure(
                  _,
                  KesFileOperation.Rename,
                  KesFileFailureCause.FileSystem(_: java.nio.file.NoSuchFileException)
                )
              ) =>
            ()
          case other => fail(s"expected a missing stage, not an absent key file: $other")
        assertEquals(f.onDisk.period, 0)
        evolved.forget()
      }
    }
  }

  test("an exchange errno and a binding defect are typed failures, never a quiet rename") {
    withDir { f =>
      IO {
        f.install(hotFor(TestLedger.key(), 70, 0, 0))
        val evolved = f.onDisk
        evolved.evolveTo(2)
        val defect = new IllegalStateException("binding")
        def outcome(e: KesFiles.Exchange) =
          KesFiles.persistWith(
            f.kes,
            evolved,
            new KesFiles.FileOps:
              override def exchange(next: Path, file: Path): KesFiles.Exchange = e
          )
        assertEquals(
          outcome(KesFiles.Exchange.Failed(5)),
          Persisted.Failed(
            ForgeError
              .KesFileFailure(
                f.kes.toString,
                KesFileOperation.Rename,
                KesFileFailureCause.Exchange(5)
              )
          )
        )
        outcome(KesFiles.Exchange.Defect(defect)) match
          case Persisted.Failed(
                ForgeError.KesFileFailure(
                  _,
                  KesFileOperation.Rename,
                  KesFileFailureCause.FileSystem(c)
                )
              ) =>
            assertEquals(c, defect)
          case other => fail(s"expected the defect, found $other")
        assertEquals(f.onDisk.period, 0, "nothing was renamed")
        evolved.forget()
      }
    }
  }

  test("recovery does not make a key file that is not there from a stage") {
    withDir { f =>
      IO {
        f.install(hotFor(TestLedger.key(), 71, 0, 0))
        val evolved = f.onDisk
        evolved.evolveTo(5)
        assertEquals(KesFiles.stage(f.kes, evolved), Right(()))
        Files.move(f.kes, f.dir.resolve("moved-away"))
        recovered(f) match
          case Left(
                ForgeError.KeyFile(_, ForgeKeyProblem.Io(_: java.nio.file.NoSuchFileException))
              ) =>
            ()
          case other => fail(s"expected the missing key file, found $other")
        assert(!Files.exists(f.kes), "the key file is not made")
        assert(Files.exists(f.next), "the stage is kept")
        evolved.forget()
      }
    }
  }

  test("a write-back by the rename says so once") {
    val p = pool(kesStart = 50, seed = 83)
    for
      seen <- Ref.of[IO, Vector[ForgeEvent]](Vector.empty)
      src = new HotKeySource[IO]:
        def read = HotKeySource.reading(IO.pure(Left(ForgeError.KesUpdateInterrupted)))
        def persist(key: Sum6KesSigning.SigningKey) =
          IO.pure(Persisted.Written(WriteProtocol.Renamed(NoExchange.Refused(22))))
      keys <- HotKeys.create[IO](p.creds, Some(src), config, e => seen.update(_ :+ e))
      // each period written back once a slot of it has passed the forecast check
      confirmed = (slot: BigInt) =>
        Forecastable.check(None, BigInt(1000000), slot).fold(r => fail(r.toString), identity)
      _ <- Forger.scoped(toPeriod(keys, 51) *> keys.confirm(confirmed(5100)))
      _ <- Forger.scoped(toPeriod(keys, 52) *> keys.confirm(confirmed(5200)))
      events <- seen.get
    yield assertEquals(
      events.collect { case e: ForgeEvent.KesWrittenByRename => e },
      Vector(ForgeEvent.KesWrittenByRename(NoExchange.Refused(22)))
    )
  }

  // ---- recovery beside a damaged key file, and erasures that fail (#1401): a sample over the
  // files as they are; [[KesFilesSpaceSuite]] has the whole space

  test("a crash in the middle of the erasure of the key file leaves its successor to recover") {
    // the erased bytes reach the disk in any order: the head zero and the tail old, or the reverse
    Vector[Array[Byte] => Array[Byte]](
      old => new Array[Byte](512) ++ old.drop(512),
      old => old.dropRight(512) ++ new Array[Byte](512),
      old => old.take(512) ++ new Array[Byte](512) ++ old.drop(1024)
    ).traverse_ { torn =>
      withDir { f =>
        IO {
          f.install(hotFor(TestLedger.key(), 67, 0, 0))
          val evolved = f.onDisk
          evolved.evolveTo(3)
          assertEquals(KesFiles.stage(f.kes, evolved), Right(()))
          Files.write(f.kes, torn(Files.readAllBytes(f.kes)))
          assertEquals(recovered(f).map(_.period), Right(3))
          assertEquals(f.onDisk.period, 3)
          assert(!Files.exists(f.next))
        }
      }
    }
  }

  test("a key file damaged after the exchange is not replaced by its predecessor") {
    withDir { f =>
      IO {
        f.install(hotFor(TestLedger.key(), 68, 0, 0))
        val evolved = f.onDisk
        evolved.evolveTo(8)
        val crash = new Swapping:
          override def checkpoint(at: KesFileBoundary): Unit =
            if at == KesFileBoundary.AtomicExchangeCompleted then throw new IOException("crash")
        assert(KesFiles.persistWith(f.kes, evolved, crash).isInstanceOf[Persisted.Failed])
        // the period-8 key is in the key file, the period-0 key at the stage's name
        val predecessor = Files.readAllBytes(f.next).toVector
        val damaged = Files.readAllBytes(f.kes).dropRight(40)
        Files.write(f.kes, damaged)
        def refused(got: Either[ForgeError, Any]): Unit = got match
          case Left(ForgeError.KeyFile(file, ForgeKeyProblem.Json(_))) =>
            assertEquals(file, f.kes.toString)
          case other => fail(s"expected the key file's own refusal, found $other")
        refused(recovered(f))
        refused(KesFiles.readHot(f.kes, f.cert))
        refused(KesFiles.reread(f.vrf, f.kes, f.cert))
        assertEquals(Files.readAllBytes(f.kes).toVector, damaged.toVector)
        assertEquals(Files.readAllBytes(f.next).toVector, predecessor)
        // the key in memory, further on than both, is still written
        assert(KesFiles.persist(f.kes, evolved).isInstanceOf[Persisted.Written])
        assertEquals(f.onDisk.period, 8)
        assert(!Files.exists(f.next))
      }
    }
  }

  /** The write-back `got` failed at the replacement, for `cause`. */
  private def renaming(got: Persisted, cause: KesFileFailureCause)(using munit.Location): Unit =
    got match
      case Persisted.Failed(ForgeError.KesFileFailure(_, KesFileOperation.Rename, found)) =>
        assertEquals(found, cause)
      case other => fail(s"expected $cause, found $other")

  test("the key in memory leaves a new pair half in place, which a SIGHUP then recovers") {
    val p = pool(kesStart = 50, seed = 87)
    withDir { f =>
      f.installPool(p)
      val incoming = hotFor(p.cold, seed = 88, start = 50, sequence = 1)
      for
        seen <- Ref.of[IO, Vector[ForgeEvent]](Vector.empty)
        src <- source(f)
        keys <- HotKeys.create[IO](
          p.creds.copy(kesFile = Some(f.kes)),
          Some(src),
          config,
          e => seen.update(_ :+ e)
        )
        // the pair of a rename that failed after the erasure, with its certificate
        _ = Files.writeString(f.cert, opCertText(incoming))
        _ = assertEquals(KesFiles.stage(f.kes, incoming.kes), Right(()))
        _ = assertEquals(KesFiles.scrub(f.kes), Right(()))
        before = bothOf(f)
        written <- Forger.scoped(toPeriod(keys, 51) *> keys.confirm(confirmed(5100)))
        _ = assertEquals(written, Right(()))
        _ = assertEquals(bothOf(f), before)
        reloaded <- Forger.scoped(keys.reload(51, None, IO.pure(HotKeys.From.NextKnown)))
        events <- seen.get
      yield
        assertEquals(reloaded, Right(()))
        events.collect { case ForgeEvent.KesPersistFailed(_, why, retry) => why -> retry } match
          case Vector((why, KesRetry.ByNode)) =>
            renaming(Persisted.Failed(why), KesFileFailureCause.OtherKeyStaged)
          case other => fail(s"expected one failed write-back, found $other")
        assertEquals(events.count(_.isInstanceOf[ForgeEvent.KesReloaded]), 1)
        assertEquals(f.onDisk.verificationKey, incoming.kes.verificationKey)
        assert(!Files.exists(f.next))
    }
  }

  // ---- the key file replaced from outside while the write-back replaces it (#1401)

  /** `key` put at the key file's name at once, as an operator's `mv` does. */
  private def publish(f: Files3, key: Sum6KesSigning.SigningKey): Unit =
    val made = f.dir.resolve("incoming")
    Files.writeString(made, LegacyKeyFiles.kesEnvelope("k", key).toOption.get)
    val _ = Files.move(
      made,
      f.kes,
      java.nio.file.StandardCopyOption.ATOMIC_MOVE,
      java.nio.file.StandardCopyOption.REPLACE_EXISTING
    )

  test("a key moved aside that cannot be moved back is kept, whatever is written back later") {
    val third = hotFor(TestLedger.key(), 91, 0, 0).kes
    // the second exchange fails; or the key file is replaced once more before it, which stays
    Vector(false, true).traverse_ { again =>
      withDir { f =>
        IO {
          f.install(hotFor(TestLedger.key(), 89, 0, 0))
          val incoming = hotFor(TestLedger.key(), 90, 0, 0).kes
          val evolved = f.onDisk
          evolved.evolveTo(1)
          var exchanges = 0
          val ops = new Swapping:
            override def exchange(next: Path, file: Path): KesFiles.Exchange =
              exchanges += 1
              if exchanges > 1 then KesFiles.Exchange.Failed(5)
              else
                publish(f, incoming)
                val swapped = super.exchange(next, file)
                if again then publish(f, third)
                swapped
          renaming(
            KesFiles.persistWith(f.kes, evolved, ops),
            KesFileFailureCause.ReplacedKeyDisplaced
          )
          assertEquals(exchanges, if again then 1 else 2)
          val live = if again then third else evolved
          assertEquals(f.onDisk.verificationKey, live.verificationKey)
          val kept = bothOf(f)
          assert(rightOrFail(KeyFiles.kesSigningKey(f.next)).sameMaterial(incoming))
          if !again then
            // the key moved aside is not the node's to erase, and each write-back says that it is
            // there, also while the key file holds the key in memory
            renaming(KesFiles.persist(f.kes, evolved), KesFileFailureCause.OtherKeyStaged)
            evolved.evolveTo(3)
            renaming(KesFiles.persist(f.kes, evolved), KesFileFailureCause.OtherKeyStaged)
          assertEquals(bothOf(f), kept)
        }
      }
    }
  }

  test("a recovery does not take an earlier key put in the stage's place before the rename") {
    withDir { f =>
      IO {
        f.install(hotFor(TestLedger.key(), 61, 0, 0))
        val (earlier, held, later) = (f.onDisk, f.onDisk, f.onDisk)
        earlier.evolveTo(1)
        held.evolveTo(2)
        later.evolveTo(3)
        publish(f, held)
        assertEquals(KesFiles.stage(f.kes, later), Right(()))
        val ops = new Renaming:
          override def rename(next: Path, file: Path): Unit =
            Files.writeString(next, LegacyKeyFiles.kesEnvelope(next.toString, earlier).toOption.get)
            super.rename(next, file)
        recoveredWith(f, ops) match
          case Left(
                ForgeError.KesFileFailure(
                  _,
                  KesFileOperation.Rename,
                  KesFileFailureCause.KeyFileReplaced
                )
              ) =>
            ()
          case Left(other) => fail(s"expected the replaced key file's failure, found $other")
          case Right(key)  => fail(s"the key at period ${key.period} is taken")
        assert(f.onDisk.sameMaterial(earlier))
      }
    }
  }

  test("a new stage stays where the earlier one put in place before it was another key's") {
    withDir { f =>
      IO {
        f.install(hotFor(TestLedger.key(), 59, 0, 0))
        val incoming = hotFor(TestLedger.key(), 60, 0, 0).kes
        val evolved = f.onDisk
        assertEquals(KesFiles.stage(f.kes, f.onDisk), Right(()))
        // the key file's erasure was cut short, and the stage holds an earlier period than memory's
        assertEquals(KesFiles.scrub(f.kes), Right(()))
        evolved.evolveTo(2)
        var renames = 0
        val ops = new Renaming:
          override def rename(next: Path, file: Path): Unit =
            renames += 1
            Files.writeString(
              next,
              LegacyKeyFiles.kesEnvelope(next.toString, incoming).toOption.get
            )
            super.rename(next, file)
        KesFiles.persistWith(f.kes, evolved, ops) match
          case Persisted.FailedAfterRename(
                ForgeError.KesFileFailure(_, _, KesFileFailureCause.KeyFileReplaced),
                NoExchange.Refused(22)
              ) =>
            ()
          case other => fail(s"expected the replaced key file's failure, found $other")
        assertEquals(renames, 1)
        assert(f.onDisk.sameMaterial(incoming))
        assert(rightOrFail(KeyFiles.kesSigningKey(f.next)).sameMaterial(evolved))
      }
    }
  }

  test("a third key put in place as the second is moved back is kept too") {
    withDir { f =>
      IO {
        f.install(hotFor(TestLedger.key(), 89, 0, 0))
        val incoming = hotFor(TestLedger.key(), 90, 0, 0).kes
        val third = hotFor(TestLedger.key(), 91, 0, 0).kes
        val evolved = f.onDisk
        evolved.evolveTo(1)
        val puts = Iterator(incoming, third)
        val ops = new Swapping:
          override def exchange(next: Path, file: Path): KesFiles.Exchange =
            publish(f, puts.next())
            super.exchange(next, file)
        renaming(
          KesFiles.persistWith(f.kes, evolved, ops),
          KesFileFailureCause.ReplacedKeyDisplaced
        )
        assert(f.onDisk.sameMaterial(incoming))
        assert(rightOrFail(KeyFiles.kesSigningKey(f.next)).sameMaterial(third))
      }
    }
  }

  test("a displaced file that cannot be read is moved back, and its own read is the failure") {
    withDir { f =>
      IO {
        f.install(hotFor(TestLedger.key(), 89, 0, 0))
        val evolved = f.onDisk
        evolved.evolveTo(1)
        val before = Files.readAllBytes(f.kes).toVector
        var exchanges = 0
        val counted = new Swapping:
          override def exchange(next: Path, file: Path): KesFiles.Exchange =
            exchanges += 1
            super.exchange(next, file)
        // the predecessor reads until it is at the stage's name
        def once(path: Path) =
          if exchanges == 1 && path == f.next then unreadable(f.next)(path)
          else KeyFiles.kesSigningKey(path)
        unread(KesFiles.persistWith(f.kes, evolved, counted, once), f.kes)
        assertEquals(exchanges, 2)
        assertEquals(Files.readAllBytes(f.kes).toVector, before)
        assert(rightOrFail(KeyFiles.kesSigningKey(f.next)).sameMaterial(evolved))
        // nothing is lost by it: the next attempt puts the stage in place
        assert(KesFiles.persist(f.kes, evolved).isInstanceOf[Persisted.Written])
        assertEquals(f.onDisk.period, 1)
        assert(!Files.exists(f.next))
      }
    }
  }

  test("a key path whose link leads nowhere is a missing key file, also once the target is back") {
    val p = pool(kesStart = 50, seed = 97)
    withDir { f =>
      IO {
        f.installPool(p)
        val target = f.dir.resolve("target")
        Files.move(f.kes, target)
        Files.createSymbolicLink(f.kes, target.getFileName)
        assertEquals(rightOrFail(KesFiles.resolved(f.kes)), target.toRealPath())
        Files.delete(target)
        def missing(got: Either[ForgeError, Any]) = got match
          case Left(
                ForgeError.KeyFile(n, ForgeKeyProblem.Io(_: java.nio.file.NoSuchFileException))
              ) =>
            assertEquals(n, f.kes.toString)
          case other => fail(s"expected the missing key file, found $other")
        missing(KesFiles.resolved(f.kes))
        missing(KesFiles.readHotWith(f.kes, f.cert, (_, _) => Right(p.creds.kes)))
      }
    }
  }

  test("a stage that cannot be erased is a typed failure, and is left for the next attempt") {
    val unwritable = new Swapping:
      override def write(channel: FileChannel, bytes: ByteBuffer, position: Long): Int =
        throw new IOException("injected erasure failure")
    val unforced = new Swapping:
      override def forcePredecessorFile(channel: FileChannel): Unit =
        throw new IOException("injected erasure sync failure")
    def failure(error: ForgeError, operation: KesFileOperation, f: Files3): Unit = error match
      case ForgeError.KesFileFailure(file, found, KesFileFailureCause.FileSystem(_)) =>
        assertEquals(file, f.next.toString)
        assertEquals(found, operation)
      case other => fail(s"expected the erasure's failure, found $other")
    Vector(unwritable -> KesFileOperation.ScrubWrite, unforced -> KesFileOperation.ScrubSync)
      .traverse_ { (ops, operation) =>
        withDir { f =>
          IO {
            val h = hotFor(TestLedger.key(), 71, 0, 0)
            f.install(h)
            val evolved = f.onDisk
            evolved.evolveTo(5)
            assert(KesFiles.persist(f.kes, evolved).isInstanceOf[Persisted.Written])
            // the predecessor a crash after the exchange left at the stage's name
            assertEquals(KesFiles.stage(f.kes, h.kes), Right(()))
            recoveredWith(f, ops) match
              case Left(error) => failure(error, operation, f)
              case Right(_)    => fail("the failed erasure was not reported")
            assert(Files.exists(f.next), "the stage was removed without its erasure")
            KesFiles.persistWith(f.kes, evolved, ops) match
              case Persisted.Failed(error) => failure(error, operation, f)
              case other                   => fail(s"expected a failed write-back, found $other")
            assert(Files.exists(f.next), "the stage was removed without its erasure")
            // the next start erases it
            assertEquals(recovered(f).map(_.period), Right(5))
            assert(!Files.exists(f.next))
          }
        }
      }
  }

  /** The bytes of the key file and of its stage. */
  private def bothOf(f: Files3): (Vector[Byte], Vector[Byte]) =
    (Files.readAllBytes(f.kes).toVector, Files.readAllBytes(f.next).toVector)

  /** The reads of `f` with the read of `file` failing, as a disk that cannot read it does. */
  private def unreadable(file: Path): KesFiles.Parsed = path =>
    if path == file then
      Left(ForgeError.KeyFile(path.toString, ForgeKeyProblem.Io(new IOException("injected read"))))
    else KeyFiles.kesSigningKey(path)

  private def unread(got: Persisted, file: Path)(using munit.Location): Unit = got match
    case Persisted.Failed(ForgeError.KeyFile(named, ForgeKeyProblem.Io(_: IOException))) =>
      assertEquals(named, file.toString)
    case other => fail(s"expected the failed read of $file, found $other")

  test("a key file moved away while the write-back reads it is absent, not a failed read") {
    withDir { f =>
      IO {
        f.install(hotFor(TestLedger.key(), 75, 0, 0))
        val evolved = f.onDisk
        evolved.evolveTo(4)
        def moved(path: Path) =
          Files.deleteIfExists(path)
          KeyFiles.kesSigningKey(path)
        assertEquals(
          KesFiles.persistWith(f.kes, evolved, new Swapping {}, moved),
          Persisted.Absent(f.kes.toString)
        )
        assert(!Files.exists(f.kes))
        assert(!Files.exists(f.next))
      }
    }
  }

  /** The files as they are, with the lookup of `file` failing without saying whether it is there.
    */
  private def lookupFails(file: Path): KesFiles.FileOps = new Swapping:
    override def lookUp(path: Path): BasicFileAttributes =
      if path == file then throw new IOException("injected lookup") else super.lookUp(path)

  test("a lookup that fails is not an absence: a recovery and a write-back leave both files") {
    // the key file at the period of the key in memory, and behind it
    (Vector(4, 2), Vector[Files3 => Path](_.kes, _.next)).tupled.traverse_ { (filed, which) =>
      withDir { f =>
        IO {
          val h = hotFor(TestLedger.key(), 80, 0, 0)
          f.install(h)
          val evolved = f.onDisk
          evolved.evolveTo(filed)
          assert(KesFiles.persist(f.kes, evolved).isInstanceOf[Persisted.Written])
          evolved.evolveTo(4)
          val file = which(f)
          val alone = Files.readAllBytes(f.kes).toVector
          def failed(got: Either[ForgeError, Any]) = got match
            case Left(ForgeError.KeyFile(named, ForgeKeyProblem.Io(_: IOException))) =>
              assertEquals(named, file.toString)
            case other => fail(s"expected the failed lookup of $file, found $other")
          // with no stage there
          failed(recoveredWith(f, lookupFails(file)))
          unread(KesFiles.persistWith(f.kes, evolved, lookupFails(file)), file)
          assertEquals(Files.readAllBytes(f.kes).toVector, alone)
          assert(!Files.exists(f.next), "no stage was made")
          // and with one, of the same key at a later period
          assertEquals(KesFiles.stage(f.kes, evolvedTo(h, 6)), Right(()))
          val before = bothOf(f)
          failed(recoveredWith(f, lookupFails(file)))
          unread(KesFiles.persistWith(f.kes, evolved, lookupFails(file)), file)
          assertEquals(bothOf(f), before)
        }
      }
    }
  }

  /** The reload in `events` failed on a file operation: said as a failure of the write-back, once,
    * with its error, and refused.
    */
  private def unrecovered(events: Vector[ForgeEvent])(using munit.Location): ForgeError =
    assertEquals(
      events.collect { case ForgeEvent.KesReloadRefused(ReloadRefusal.Unreadable(_)) => () }.size,
      1
    )
    events.collect { case ForgeEvent.KesPersistFailed(_, error, _) => error } match
      case Vector(error) => error
      case other         => fail(s"expected one failure, found $other")

  /** The stage could not be read: `file` is its name. */
  private def unreadableStage(error: ForgeError, file: Path)(using munit.Location): Unit =
    error match
      case ForgeError.KeyFile(n, ForgeKeyProblem.Io(_: IOException)) =>
        assertEquals(Path.of(n).getFileName, file.getFileName)
      case other => fail(s"expected the failed read of $file, found $other")

  /** A symbolic link is at the name `file`. */
  private def linked(error: ForgeError, file: Path)(using munit.Location): Unit = error match
    case ForgeError.KesFileFailure(n, KesFileOperation.LookUp, KesFileFailureCause.SymbolicLink) =>
      assertEquals(Path.of(n).getFileName, file.getFileName)
    case other => fail(s"expected the refusal of the link $file, found $other")

  /** A named pipe made at `file`: opening it to read waits for a writer. */
  private def pipe(file: Path)(using munit.Location): Path =
    assertEquals(new ProcessBuilder("mkfifo", file.toString).start().waitFor(), 0, "mkfifo")
    file

  test(
    "a stage that is a link or cannot be read refuses a start and a SIGHUP, which keeps the credentials"
  ) {
    // a link to itself, a directory, which no user can read as a file, and a pipe nobody writes to
    Vector[(Files3 => Path, (ForgeError, Path) => Unit, Path => Unit)](
      (
        f => Files.createSymbolicLink(f.next, f.next.getFileName),
        linked(_, _),
        next => assertEquals(Files.readSymbolicLink(next), next.getFileName)
      ),
      (
        f => Files.createDirectory(f.next),
        unreadableStage(_, _),
        next => assert(Files.isDirectory(next, LinkOption.NOFOLLOW_LINKS))
      ),
      (
        f => pipe(f.next),
        unreadableStage(_, _),
        next =>
          assert(
            Files
              .readAttributes(next, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
              .isOther
          )
      )
    ).traverse_ { (put, refused, stays) =>
      val p = pool(kesStart = 50, seed = 15)
      withDir { f =>
        f.installPool(p)
        withHandle {
          for
            src <- source(f)
            h <- harness(p, ledgerWith(p, 1), source = Some(src))
            _ <- IO.blocking(put(f))
            key <- IO.blocking(Files.readAllBytes(f.kes).toVector)
            _ <- IO.blocking(KeyFiles.load(f.vrf, f.kes, f.cert)).map {
              case Left(error) => refused(error, f.next)
              case Right(_)    => fail("the start was not refused")
            }
            result <- h.forger.reload
            events <- h.seen
            current <- currentHot(h.forger.hot)
          yield
            assertEquals(result, Right(()))
            refused(unrecovered(events), f.next)
            assert(!current.kes.isForgotten, "the key in use stays")
            assertEquals(Files.readAllBytes(f.kes).toVector, key)
            stays(f.next)
        }
      }
    }
  }

  test("a lookup of the stage that fails at a SIGHUP is a file operation to be made again") {
    withDir { f =>
      IO {
        f.install(hotFor(TestLedger.key(), 83, 0, 0))
        KesFiles.rereadWith(
          f.vrf,
          f.kes,
          f.cert,
          None,
          KeyFiles.loadBlsSigningKeys,
          lookupFails(f.next)
        ) match
          case Right(KesFiles.Reread.Unrecovered(error, at)) =>
            unreadableStage(error, f.next)
            assertEquals(at.flatMap(_.file), Some(f.kes.toRealPath()))
          case other => fail(s"expected the failed lookup of the stage, found $other")
      }
    }
  }

  test("a symbolic link at either name is refused, and neither it nor any file is changed") {
    // to nothing, to the other of the two names, and to another key's file
    val links = Vector[(Files3 => Path, Files3 => Path)](
      (_.kes, _.dir.resolve("nowhere")),
      (_.kes, _.next),
      (_.kes, _.vrf),
      (_.next, _.dir.resolve("nowhere")),
      (_.next, _.kes),
      (_.next, _.vrf)
    )
    val protocols = Vector[KesFiles.FileOps](new Swapping {}, new Renaming {})
    // the key in memory is the one on disk, or further on
    (links, protocols, Vector(0, 3)).tupled.traverse_ { case ((at, to), ops, period) =>
      withDir { f =>
        IO {
          val h = hotFor(TestLedger.key(), 84, 0, 0)
          f.install(h)
          val inMemory = f.onDisk
          inMemory.evolveTo(period)
          val link = at(f)
          if link == f.kes then Files.move(f.kes, f.next)
          val _ = Files.createSymbolicLink(link, to(f).getFileName)
          def files = Vector(f.vrf, f.kes, f.next).map(file =>
            if Files.isSymbolicLink(file) then Left(Files.readSymbolicLink(file).toString)
            else if Files.exists(file) then Right(Files.readAllBytes(file).toVector)
            else Left("absent")
          )
          val before = files
          recoveredWith(f, ops) match
            case Left(error) => linked(error, link)
            case Right(_)    => fail("the link was followed")
          assertEquals(files, before)
          KesFiles.persistWith(f.kes, inMemory, ops) match
            case Persisted.Failed(error) => linked(error, link)
            case other                   => fail(s"the link was followed: $other")
          assertEquals(files, before)
        }
      }
    }
  }

  test("a link put at a name after its lookup is not opened for writing") {
    withDir { f =>
      IO {
        val h = hotFor(TestLedger.key(), 85, 0, 0)
        f.install(h)
        val elsewhere = Files.write(f.dir.resolve("elsewhere"), Files.readAllBytes(f.vrf))
        val held = Files.readAllBytes(elsewhere).toVector
        def linkAt(file: Path): Unit =
          Files.delete(file)
          val _ = Files.createSymbolicLink(file, elsewhere.getFileName)
        def notOpened(got: Either[ForgeError, Any], file: Path, operation: KesFileOperation) =
          got match
            case Left(ForgeError.KesFileFailure(n, o, KesFileFailureCause.FileSystem(_))) =>
              assertEquals((n, o), (file.toString, operation))
            case other => fail(s"expected $file not to be opened, found $other")
          assertEquals(Files.readAllBytes(elsewhere).toVector, held)
        // the stage, to be erased
        assertEquals(KesFiles.stage(f.kes, h.kes), Right(()))
        linkAt(f.next)
        notOpened(KesFiles.scrub(f.next), f.next, KesFileOperation.ScrubWrite)
        Files.delete(f.next)
        // the key file, to be written again before the stage beside it is erased
        assertEquals(KesFiles.stage(f.kes, h.kes), Right(()))
        def swapped(path: Path) =
          val read = KeyFiles.kesSigningKey(path)
          if path == f.next then linkAt(f.kes)
          read
        notOpened(
          recoveredWith(f, new Swapping {}, swapped),
          f.kes,
          KesFileOperation.DirectorySyncAfterRename
        )
        assert(Files.exists(f.next), "the stage stays")
      }
    }
  }

  test("a stage that is another file of the pool is kept, as another KES key's is") {
    val voting = xyz.kd5ujc.scarab.ledger.KeyEnvelopeType.BlsSigningKey.text
    val otherType: PartialFunction[ForgeKeyProblem, Unit] = {
      case ForgeKeyProblem.EnvelopeType(_, _) => ()
    }
    val array: PartialFunction[ForgeKeyProblem, Unit] = {
      case ForgeKeyProblem.Json(KeyJsonProblem.NotAnEnvelope(JsonKind.Array)) => ()
    }
    Vector[(Files3 => String, PartialFunction[ForgeKeyProblem, Unit])](
      (f => Files.readString(f.vrf), otherType),
      (f => Files.readString(f.cert), otherType),
      (_ => s"""{"type": "of another tool", "description": "", "cborHex": "4100"}""", otherType),
      (_ => s"""[{"type": "$voting", "description": "", "cborHex": "4100"}]""", array)
    ).traverse_ { (text, problem) =>
      withDir { f =>
        IO {
          val h = hotFor(TestLedger.key(), 86, 0, 0)
          f.install(h)
          val key = f.onDisk
          Files.writeString(f.next, text(f))
          val before = bothOf(f)
          assertEquals(recovered(f).map(_.verificationKey), Right(h.kes.verificationKey))
          assertEquals(bothOf(f), before)
          renaming(KesFiles.persist(f.kes, key), KesFileFailureCause.OtherKeyStaged)
          key.evolveTo(2)
          renaming(KesFiles.persist(f.kes, key), KesFileFailureCause.OtherKeyStaged)
          assertEquals(bothOf(f), before)
          // and at the key file's name it is not the write-back's to replace, which fails
          def refused(got: Persisted) =
            got match
              case Persisted.Failed(ForgeError.KeyFile(file, found)) =>
                assertEquals(file, f.kes.toString)
                assert(problem.isDefinedAt(found), found.toString)
              case other => fail(s"expected the refusal of the file, found $other")
            assertEquals(Files.readString(f.kes), text(f))
            assert(!Files.exists(f.next))
          Files.delete(f.next)
          Files.writeString(f.kes, text(f))
          refused(KesFiles.persist(f.kes, key))
          assert(recovered(f).isLeft)
          // also when it comes there once the key is on disk, before the last look
          Files.write(f.kes, before._1.toArray)
          refused(
            KesFiles.persistWith(
              f.kes,
              h.kes,
              new Swapping:
                override def forceDirectoryAfterRename(channel: FileChannel): Unit =
                  val _ = Files.writeString(f.kes, text(f))
            )
          )
        }
      }
    }
  }

  /** The key file's and the stage's own writes and forces, in their order. */
  private enum Step:
    case Rewritten, StageForced, KeyForced, Erased

  test("what a failed force left is written again before the other copy is erased") {
    withDir { f =>
      IO {
        val h = hotFor(TestLedger.key(), 87, 0, 0)
        f.install(h)
        val evolved = f.onDisk
        evolved.evolveTo(1)
        val failing = new Swapping:
          override def forceStageFile(channel: FileChannel): Unit =
            throw new IOException("injected EIO")
        class Steps extends Swapping:
          var made: Vector[Step] = Vector.empty
          private def step(now: Step): Unit = if !made.lastOption.contains(now) then made :+= now
          override def rewrite(channel: FileChannel, bytes: ByteBuffer, position: Long): Int =
            step(Step.Rewritten)
            super.rewrite(channel, bytes, position)
          override def forceStageFile(channel: FileChannel): Unit = step(Step.StageForced)
          override def forceKeyFile(channel: FileChannel): Unit = step(Step.KeyForced)
          override def forcePredecessorFile(channel: FileChannel): Unit = step(Step.Erased)
        val byStage = Vector(Step.Rewritten, Step.StageForced, Step.KeyForced, Step.Erased)
        // the stage, reused by a write-back made again and by a start
        assert(KesFiles.persistWith(f.kes, evolved, failing).isInstanceOf[Persisted.Failed])
        val again = new Steps
        assertEquals(
          KesFiles.persistWith(f.kes, evolved, again),
          Persisted.Written(WriteProtocol.Exchanged)
        )
        assertEquals(again.made.take(4), byStage)
        evolved.evolveTo(2)
        assert(KesFiles.persistWith(f.kes, evolved, failing).isInstanceOf[Persisted.Failed])
        val started = new Steps
        assertEquals(recoveredWith(f, started).map(_.period), Right(2))
        assertEquals(started.made.take(4), byStage)
        // the key file, before the stage beside it is erased
        assertEquals(KesFiles.stage(f.kes, h.kes), Right(()))
        val beside = new Steps
        assertEquals(recoveredWith(f, beside).map(_.period), Right(2))
        assertEquals(beside.made.take(3), Vector(Step.Rewritten, Step.KeyForced, Step.Erased))
        // which the write-back does not write once more: the key file is then the only copy
        assertEquals(KesFiles.stage(f.kes, h.kes), Right(()))
        val saved = new Steps
        assertEquals(KesFiles.persistWith(f.kes, evolved, saved), Persisted.Unchanged)
        assertEquals(
          saved.made,
          Vector(Step.Rewritten, Step.KeyForced, Step.Erased, Step.KeyForced)
        )
        // a stage this call wrote and forced is not written again
        evolved.evolveTo(3)
        val fresh = new Steps
        assert(KesFiles.persistWith(f.kes, evolved, fresh).isInstanceOf[Persisted.Written])
        assertEquals(
          fresh.made,
          Vector(Step.StageForced, Step.KeyForced, Step.Erased)
        )
        // nor is the key file at a start that erases nothing
        val plain = new Steps
        assertEquals(recoveredWith(f, plain).map(_.period), Right(3))
        assertEquals(plain.made, Vector(Step.KeyForced))
      }
    }
  }

  test("a stage that appears after its lookup is not replaced by the write-back") {
    withDir { f =>
      IO {
        val h = hotFor(TestLedger.key(), 81, 0, 0)
        f.install(h)
        val evolved = f.onDisk
        evolved.evolveTo(4)
        assertEquals(KesFiles.stage(f.kes, evolvedTo(h, 6)), Right(()))
        val before = bothOf(f)
        var staging = false
        val late = new Swapping:
          override def envelope[A](key: Sum6KesSigning.SigningKey)(use: ByteBuffer => A): A =
            staging = true
            super.envelope(key)(use)
          override def lookUp(path: Path): BasicFileAttributes =
            if path == f.next && !staging then
              throw new java.nio.file.NoSuchFileException(path.toString)
            else super.lookUp(path)
        KesFiles.persistWith(f.kes, evolved, late) match
          case Persisted.Failed(
                ForgeError.KesFileFailure(
                  _,
                  KesFileOperation.StageWrite,
                  KesFileFailureCause.FileSystem(_: java.nio.file.FileAlreadyExistsException)
                )
              ) =>
            ()
          case other => fail(s"expected the stage not to be created, found $other")
        assertEquals(bothOf(f), before)
      }
    }
  }

  test("a stage that is a hard link to the key file loses the name, and nothing is erased") {
    def link(f: Files3) = Files.createLink(f.next, f.kes)
    val protocols = Vector[KesFiles.FileOps](new Swapping {}, new Renaming {})
    protocols.traverse_ { ops =>
      withDir { f =>
        IO {
          f.install(hotFor(TestLedger.key(), 82, 0, 0))
          val before = Files.readAllBytes(f.kes).toVector
          val inMemory = f.onDisk
          def alone(period: Int) =
            assert(!Files.exists(f.next, java.nio.file.LinkOption.NOFOLLOW_LINKS))
            assertEquals(f.onDisk.period, period)
          val _ = link(f)
          assertEquals(recoveredWith(f, ops).map(_.period), Right(0))
          alone(0)
          assertEquals(Files.readAllBytes(f.kes).toVector, before)
          // a write-back of the key the file holds
          val _ = link(f)
          assertEquals(KesFiles.persistWith(f.kes, inMemory, ops), Persisted.Unchanged)
          alone(0)
          assertEquals(Files.readAllBytes(f.kes).toVector, before)
          // and of one further on, a crash before it takes the key file's place
          val _ = link(f)
          inMemory.evolveTo(3)
          val crash = new Swapping:
            override def checkpoint(at: KesFileBoundary): Unit =
              if at == KesFileBoundary.StagedWriteCompleted then throw new IOException("crash")
          assert(KesFiles.persistWith(f.kes, inMemory, crash).isInstanceOf[Persisted.Failed])
          assertEquals(Files.readAllBytes(f.kes).toVector, before)
          Files.delete(f.next)
          val _ = link(f)
          assert(KesFiles.persistWith(f.kes, inMemory, ops).isInstanceOf[Persisted.Written])
          alone(3)
        }
      }
    }
  }

  test("beside a key file the certificate does not name, neither file is touched") {
    val a = hotFor(TestLedger.key(), 76, 0, 0)
    val b = hotFor(TestLedger.key(), 77, 0, 0)
    // the certificate names b; the key file holds a, the stage a further on, or b
    Vector(76, 77).traverse_ { staged =>
      withDir { f =>
        IO {
          f.install(a)
          Files.writeString(f.cert, opCertText(b))
          assertEquals(
            KesFiles.stage(f.kes, evolvedTo(hotFor(TestLedger.key(), staged, 0, 0), 3)),
            Right(())
          )
          val before = bothOf(f)
          val refused =
            ForgeError.KesKeyNotCertified(b.kes.verificationKey, a.kes.verificationKey)
          assertEquals(recovered(f).void, Left(refused))
          assertEquals(KeyFiles.load(f.vrf, f.kes, f.cert).void, Left(refused))
          assertEquals(KesFiles.reread(f.vrf, f.kes, f.cert).void, Left(refused))
          assertEquals(bothOf(f), before)
        }
      }
    }
  }

  test("a SIGHUP beside a key file the certificate does not name is refused as not certified") {
    val p = pool(kesStart = 50, seed = 13)
    TestControl.executeEmbed(
      withDir { f =>
        f.installPool(p)
        withHandle {
          for
            src <- source(f)
            h <- harness(p, ledgerWith(p, 1), live = true, source = Some(src))
            _ = f.install(hotFor(p.cold, seed = 28, start = 50, sequence = 1))
            _ = Files.writeString(
              f.cert,
              opCertText(hotFor(p.cold, seed = 29, start = 50, sequence = 1))
            )
            _ = assertEquals(
              KesFiles.stage(f.kes, evolvedTo(hotFor(p.cold, 28, 50, 1), 2)),
              Right(())
            )
            before = bothOf(f)
            _ <- h.forger.reload
            seen <- refusals(h)
            current <- currentHot(h.forger.hot)
          yield
            assertEquals(seen, Vector(ReloadRefusal.KeyNotCertified))
            assertEquals(current.opCert.sequence, BigInt(0))
            assertEquals(bothOf(f), before)
        }
      }
    )
  }

  test(
    "a key file and a stage that are both damaged stay, and the key file's error is the answer"
  ) {
    withDir { f =>
      IO {
        f.install(hotFor(TestLedger.key(), 78, 0, 0))
        Files.write(f.kes, Files.readAllBytes(f.kes).dropRight(30))
        Files.write(f.next, Array[Byte](0x7b, 0xff.toByte, 0x7d))
        val before = bothOf(f)
        val own = KeyFiles.kesSigningKey(f.kes).void
        assert(own.isLeft, "the key file is damaged")
        assertEquals(recovered(f).void, own)
        assertEquals(KesFiles.reread(f.vrf, f.kes, f.cert).void, own)
        assertEquals(bothOf(f), before)
      }
    }
  }

  test(
    "a SIGHUP whose recovery cannot erase the stage says which operation failed, and is refused"
  ) {
    val p = pool(kesStart = 50, seed = 14)
    val failing = new Swapping:
      override def checkpoint(at: KesFileBoundary): Unit =
        if at == KesFileBoundary.PredecessorScrubCompleted then throw new IOException("read-only")
    withDir { f =>
      f.installPool(p)
      val key = Files.readAllBytes(f.kes).toVector
      // a stage at the key's own period, which a recovery erases
      assertEquals(KesFiles.stage(f.kes, p.creds.kes), Right(()))
      withHandle {
        for
          inner <- source(f)
          src = new HotKeySource[IO]:
            def read = HotKeySource.reading(
              IO.blocking(
                KesFiles.rereadWith(f.vrf, f.kes, f.cert, None, _ => Right(Vector.empty), failing)
              ).map(_.map {
                case KesFiles.Reread.Unrecovered(error, at) =>
                  HotKeySource.Read.Unrecovered(error, at)
                case other => fail(s"expected a failure, found $other")
              })
            )
            def persist(key: Sum6KesSigning.SigningKey) = inner.persist(key)
          h <- harness(p, ledgerWith(p, 1), source = Some(src))
          result <- h.forger.reload
          events <- h.seen
          current <- currentHot(h.forger.hot)
        yield
          assertEquals(result, Right(()))
          events.collect { case ForgeEvent.KesPersistFailed(_, error, _) => error } match
            case Vector(
                  error @ ForgeError.KesFileFailure(
                    _,
                    KesFileOperation.ScrubWrite,
                    KesFileFailureCause.FileSystem(_: IOException)
                  )
                ) =>
              assertEquals(
                events.collect { case ForgeEvent.KesReloadRefused(why) => why },
                Vector(ReloadRefusal.Unreadable(error))
              )
            case other => fail(s"expected the failed erasure, found $other")
          assert(!current.kes.isForgotten, "the key in use stays")
          assert(Files.exists(f.next), "the stage keeps its name")
          assertEquals(Files.readAllBytes(f.kes).toVector, key)
      }
    }
  }

  test("beside a good key file a torn or stale stage is erased, and one of another key stays") {
    withDir { f =>
      IO {
        val h = hotFor(TestLedger.key(), 5, 0, 0)
        f.install(h)
        val key = f.onDisk
        key.evolveTo(3)
        KesFiles.persist(f.kes, key)
        // torn: the crash came while the new key was being written
        Files.writeString(f.next, """{"type": "KesSigningKey_ed25519_kes_2^6", "cborHex": "5902""")
        assertEquals(recovered(f).map(_.period), Right(3))
        assert(!Files.exists(f.next))
        // stale: the same key at an earlier period than the file's
        val stale = hotFor(TestLedger.key(), 5, 0, 0).kes
        KesFiles.stage(f.kes, stale)
        assertEquals(recovered(f).map(_.period), Right(3))
        assert(!Files.exists(f.next))
        // a whole key, but another KES key: the start goes on, the next write-back does not
        val other = hotFor(TestLedger.key(), 6, 0, 0).kes
        other.evolveTo(8)
        assertEquals(KesFiles.stage(f.kes, other), Right(()))
        val before = bothOf(f)
        assertEquals(recovered(f).map(_.verificationKey), Right(h.kes.verificationKey))
        key.evolveTo(4)
        renaming(KesFiles.persist(f.kes, key), KesFileFailureCause.OtherKeyStaged)
        assertEquals(bothOf(f), before)
      }
    }
  }

  // ---- the forger writes the evolved key back

  test(
    "a refused KES evolution retains its crypto cause without changing the key or emitting events"
  ) {
    val p = pool(kesStart = 50, seed = 3)
    val before = p.creds.kes.toBytes
    for
      seen <- Ref.of[IO, Vector[ForgeEvent]](Vector.empty)
      keys <- HotKeys.create[IO](p.creds, None, config, e => seen.update(_ :+ e))
      // a key past the slot's period changes nothing, with no admission
      at = Forecastable.check(None, BigInt(1000000), 4900).fold(r => fail(r.toString), identity)
      result <- Forger.scoped(keys.locked(c => keys.evolvedFor(c, at, None)))
      _ = assertEquals(
        result,
        Right(
          Some(Right(Left(ForgeError.KesEvolution(Sum6KesSigning.Failure.PeriodOutOfRange(-1)))))
        )
      )
      _ = assertEquals(p.creds.kes.period, 0)
      _ = assertEquals(p.creds.kes.toBytes, before)
      events <- seen.get
      _ = assertEquals(events, Vector.empty)
    yield ()
  }

  test("restart across a KES boundary: the file holds the evolved key and forging goes on") {
    val p = pool(kesStart = 50, seed = 3)
    withDir { f =>
      f.installPool(p)
      val first = Files.readString(f.kes)
      withHandle {
        for
          src <- source(f)
          h <- harness(p, ledgerWith(p, 1), source = Some(src))
          // slots 5000..5299 are KES periods 50..52
          _ <- (5000 until 5300).toList.traverse_(s => h.forger.step(s))
          forged <- forgedIn(h)
          _ = assertEquals(f.onDisk.period, 2)
          _ = assertNotEquals(Files.readString(f.kes), first)
          // a restart: the credentials are read from the files, the earlier key is not needed
          restarted = KesFiles.readHot(f.kes, f.cert).toOption.get
          _ = assertEquals(restarted.kes.period, 2)
          p2 = p.copy(creds = p.creds.withHot(restarted))
          h2 <- harness(p2, ledgerWith(p2, 1), source = Some(src))
          _ <- (5300 until 5400).toList.traverse_(s => h2.forger.step(s))
          forged2 <- forgedIn(h2)
          events2 <- h2.seen
        yield
          assert(forged.nonEmpty && forged2.nonEmpty)
          assertEquals(forged2.map(_.relativeKesPeriod).distinct, Vector(3))
          assertEquals(events2.collect { case ForgeEvent.KesEvolved(_, r) => r }, Vector(3))
          assert(!events2.exists(_.isInstanceOf[ForgeEvent.Failed]), events2.toString)
          assertEquals(f.onDisk.period, 3)
      }
    }
  }

  test("the key is evolved and written at the period boundary, whether or not the pool leads") {
    val p = pool(kesStart = 50, seed = 8)
    withDir { f =>
      f.installPool(p)
      withHandle {
        for
          src <- source(f)
          // a ledger without this pool: it is never elected
          other = pool(kesStart = 50, seed = 9)
          h <- harness(p, ledgerWith(other, 1), source = Some(src))
          _ <- h.forger.step(5099)
          _ = assertEquals(f.onDisk.period, 0)
          _ <- h.forger.step(5100)
          events <- h.seen
        yield
          assertEquals(f.onDisk.period, 1)
          assertEquals(
            events.collect { case ForgeEvent.KesEvolved(k, r) => (k, r) },
            Vector((BigInt(51), 1))
          )
      }
    }
  }

  /** The credential files of `f`, whose KES key is written back by what `writes` holds now. */
  private def writingWith(
      f: Files3,
      writes: Ref[IO, Sum6KesSigning.SigningKey => Persisted]
  ): IO[HotKeySource[IO]] =
    source(f).map(inner =>
      new HotKeySource[IO]:
        def read = inner.read
        def persist(key: Sum6KesSigning.SigningKey) =
          writes.get.flatMap(write => IO.blocking(write(key)))
    )

  private def confirmed(slot: BigInt): Forecastable =
    Forecastable.check(None, BigInt(1000000), slot).fold(why => fail(why.toString), identity)

  test("beside a key file it cannot read the node signs on, and writes the key back once it can") {
    val p = pool(kesStart = 50, seed = 4)
    withDir { f =>
      f.installPool(p)
      withHandle {
        for
          writes <- Ref.of[IO, Sum6KesSigning.SigningKey => Persisted](
            KesFiles.persistWith(f.kes, _, new Swapping {}, unreadable(f.kes))
          )
          src <- writingWith(f, writes)
          before = Files.readAllBytes(f.kes).toVector
          h <- harness(p, ledgerWith(p, 1), source = Some(src))
          failed <- (5100 until 5200).toList.traverse(s => h.forger.step(s))
          forged <- forgedIn(h)
          first <- h.seen
          chain <- h.chain
          _ = assertEquals(failed.toSet, Set[Either[xyz.kd5ujc.scarab.node.Fatal, Unit]](Right(())))
          _ = assert(forged.nonEmpty, "blocks are signed")
          _ = assertEquals(
            forged.map(_.relativeKesPeriod).distinct,
            Vector(1),
            "with the evolved key, never the one in the file"
          )
          _ = assert(chain.tipRef.isDefined, "and adopted")
          _ = assertEquals(
            first.collect { case ForgeEvent.KesPersistFailed(period, _, _) => period },
            Vector(BigInt(51)),
            "said once in the period"
          )
          _ = assertEquals(Files.readAllBytes(f.kes).toVector, before, "byte for byte")
          _ = assert(!Files.exists(f.next))
          // the disk reads again
          _ <- writes.set(KesFiles.persistWith(f.kes, _, new Swapping {}))
          _ <- h.forger.step(5200)
        yield
          assertEquals(f.onDisk.period, 2)
          assert(!Files.exists(f.next))
      }
    }
  }

  test("after a failure at any point, the next write-back, of a later key, erases the old one") {
    val shared = Vector(
      KesFileBoundary.StagedWriteCompleted,
      KesFileBoundary.StagedFileForced,
      KesFileBoundary.StagedReadbackValidated,
      KesFileBoundary.DirectoryForcedBeforeErase,
      KesFileBoundary.DirectoryForcedAfterRename,
      KesFileBoundary.PredecessorScrubCompleted,
      KesFileBoundary.PredecessorFileForced
    )
    def swapping(at: KesFileBoundary): KesFiles.FileOps = new Swapping:
      override def checkpoint(now: KesFileBoundary): Unit =
        if now == at then throw new IOException(s"failure at $at")
    def renaming(at: KesFileBoundary): KesFiles.FileOps = new Renaming:
      override def checkpoint(now: KesFileBoundary): Unit =
        if now == at then throw new IOException(s"failure at $at")
    val cases: Vector[(KesFileBoundary, KesFiles.FileOps, KesFiles.FileOps)] =
      (shared ++ Vector(
        KesFileBoundary.AtomicExchangeCompleted,
        KesFileBoundary.DirectoryForcedAfterErase
      )).map(b =>
        (b, swapping(b), new Swapping {})
      ) ++ (shared :+ KesFileBoundary.AtomicRenameCompleted).map(b =>
        (b, renaming(b), new Renaming {})
      )
    (cases, Vector(1, 2)).tupled.traverse_ { case ((boundary, failing, whole), later) =>
      val p = pool(kesStart = 50, seed = 85)
      withDir { f =>
        f.installPool(p)
        // the first key's bytes under a name the write-back does not know
        val old = Files.createLink(f.dir.resolve("old"), f.kes)
        for
          seen <- Ref.of[IO, Vector[ForgeEvent]](Vector.empty)
          writes <- Ref.of[IO, Sum6KesSigning.SigningKey => Persisted](
            KesFiles.persistWith(f.kes, _, failing)
          )
          src <- writingWith(f, writes)
          keys <- HotKeys.create[IO](p.creds, Some(src), config, e => seen.update(_ :+ e))
          first <- Forger.scoped(toPeriod(keys, 51) *> keys.confirm(confirmed(5100)))
          signs <- currentHot(keys).map(_.kes.period)
          _ <- writes.set(KesFiles.persistWith(f.kes, _, whole))
          // the same key once it is time to try it again, or the key of a later period
          again <- Forger.scoped(
            toPeriod(keys, 50 + later) *> keys.confirm(confirmed(5100 + HotKeys.SlotsToRetry))
          )
          events <- seen.get
        yield
          val at = s"$boundary, $later"
          assertEquals((first, again), (Right(()), Right(())), at)
          assertEquals(signs, 1, at)
          assertEquals(events.count(_.isInstanceOf[ForgeEvent.KesPersistFailed]), 1, at)
          // said once, whichever attempt made the rename, and if both did
          assertEquals(
            events.count(_.isInstanceOf[ForgeEvent.KesWrittenByRename]),
            if whole.isInstanceOf[Renaming] then 1 else 0,
            at
          )
          assertEquals(f.onDisk.period, later, at)
          assert(!Files.exists(f.next), at)
          assert(Files.readAllBytes(old).forall(_ == 0), s"the old key is erased: $at")
      }
    }
  }

  test("a directory force that failed is made again after a SIGHUP that takes the same file") {
    val p = pool(kesStart = 50, seed = 93)
    withDir { f =>
      f.installPool(p)
      for
        forces <- IO(new java.util.concurrent.atomic.AtomicInteger(0))
        ops = new Renaming:
          override def forceDirectoryAfterRename(channel: FileChannel): Unit =
            if forces.incrementAndGet() == 1 then throw new IOException("injected sync failure")
        seen <- Ref.of[IO, Vector[ForgeEvent]](Vector.empty)
        src <- HotKeySource.filesWith[IO](
          f.kes,
          KesFiles.reread(f.vrf, f.kes, f.cert),
          KesFiles.persistWith(_, _, ops)
        )
        keys <- HotKeys.create[IO](
          p.creds.copy(kesFile = Some(rightOrFail(KesFiles.resolved(f.kes)))),
          Some(src),
          config,
          e => seen.update(_ :+ e)
        )
        _ <- Forger.scoped(toPeriod(keys, 51) *> keys.confirm(confirmed(5100)))
        // the new key is in place, and the reload finds it there with no stage beside it
        _ = assertEquals(f.onDisk.period, 1)
        _ = assert(!Files.exists(f.next))
        reloaded <- Forger.scoped(keys.reload(51, None, IO.pure(HotKeys.From.NextKnown)))
        byReload = forces.get
        _ <- Forger.scoped(keys.confirm(confirmed(5101)))
        _ <- Forger.scoped(keys.confirm(confirmed(5102)))
        events <- seen.get
      yield
        assertEquals(reloaded, Right(()))
        assertEquals(events.count(_.isInstanceOf[ForgeEvent.KesReloaded]), 1)
        assertEquals(byReload, 1)
        assertEquals(forces.get, 2, "made again once, at the next slot")
        assertEquals(events.count(_.isInstanceOf[ForgeEvent.KesPersistFailed]), 1)
    }
  }

  /** What a recovery that failed at a SIGHUP leaves: `at` is the file and key it was for, given the
    * pool's own; `retries` whether the node is to try it again by itself.
    */
  private def afterFailedRecovery(retries: KesRetry, disabled: Boolean = false)(
      at: KeyOnFile => Option[KeyOnFile]
  ): IO[Unit] =
    val p = pool(kesStart = 50, seed = 94)
    val file = Path.of("kes.skey")
    val failure = ForgeError.KesFileFailure(
      "kes.skey.next",
      KesFileOperation.ScrubWrite,
      KesFileFailureCause.FileSystem(new IOException("read-only"))
    )
    for
      seen <- Ref.of[IO, Vector[ForgeEvent]](Vector.empty)
      tried <- Ref.of[IO, Int](0)
      works <- Ref.of[IO, Boolean](false)
      src = new HotKeySource[IO]:
        def read = HotKeySource.reading(
          IO.pure(
            Right(
              HotKeySource.Read
                .Unrecovered(failure, at(KeyOnFile(Some(file), p.creds.opCert.hotVkey)))
            )
          )
        )
        def persist(key: Sum6KesSigning.SigningKey) =
          tried.update(_ + 1) *> works.get.map(
            if _ then Persisted.Unchanged else Persisted.Failed(failure)
          )
      keys <- HotKeys.create[IO](
        p.creds.copy(kesFile = Some(file)),
        Some(src),
        config,
        e => seen.update(_ :+ e),
        enabled = !disabled
      )
      _ <- Forger.scoped(keys.reload(50, None, IO.pure(HotKeys.From.NextKnown)))
      // the key in the file is the key in memory: no period to write
      slots = (from: Int) =>
        (from until from + 50).toList.traverse_(s => Forger.scoped(keys.confirm(confirmed(s))))
      _ <- slots(5000)
      once <- tried.get
      _ <- works.set(true)
      _ <- slots(5300)
      twice <- tried.get
      events <- seen.get
    yield
      assertEquals(
        events.collect { case ForgeEvent.KesPersistFailed(_, _, retry) => retry }.headOption,
        Some(retries)
      )
      assertEquals((once, twice), if retries == KesRetry.ByNode then (1, 2) else (0, 0))

  test("a recovery that failed at a SIGHUP is tried again for the key and file in use only") {
    afterFailedRecovery(KesRetry.ByNode)(Some(_)) *>
      afterFailedRecovery(KesRetry.AtReload)(k => Some(k.copy(file = Some(Path.of("other"))))) *>
      afterFailedRecovery(KesRetry.AtReload)(k =>
        Some(k.copy(verificationKey = Bytes.fromArray(Array.fill(32)(1.toByte))))
      ) *>
      afterFailedRecovery(KesRetry.AtReload)(_ => None) *>
      afterFailedRecovery(KesRetry.AtReload, disabled = true)(Some(_))
  }

  test("a write-back is made again until it succeeds or the key file holds another key") {
    def failed(cause: KesFileFailureCause) =
      ForgeError.KesFileFailure("kes.skey", KesFileOperation.Rename, cause)
    val failure = failed(KesFileFailureCause.Exchange(5))
    val later = failed(KesFileFailureCause.LaterKeyOnFile)
    val foreign = ForgeError.KeyFile(
      "kes.skey",
      ForgeKeyProblem.Json(KeyJsonProblem.NotAnEnvelope(JsonKind.Array))
    )
    val absent = Persisted.Absent("kes.skey")
    val reason = NoExchange.Refused(22)
    def retries(events: Vector[ForgeEvent]) =
      events.collect { case ForgeEvent.KesPersistFailed(_, _, retry) => retry }
    // what each attempt gives, and how many are made in 1500 slots; a file that is away neither fails
    // nor ends what was left to do
    Vector[(Vector[Persisted], Int, Vector[KesRetry])](
      (Vector(Persisted.Unchanged), 1, Vector.empty),
      (Vector(Persisted.Written(WriteProtocol.Exchanged)), 1, Vector.empty),
      (Vector(Persisted.Superseded), 1, Vector.empty),
      (Vector(Persisted.Failed(failure), Persisted.Unchanged), 2, Vector(KesRetry.ByNode)),
      (Vector(Persisted.Failed(failure), Persisted.Superseded), 2, Vector(KesRetry.ByNode)),
      (Vector(Persisted.Failed(later), Persisted.Unchanged), 2, Vector(KesRetry.ByNode)),
      (
        Vector(Persisted.Failed(foreign), Persisted.Failed(foreign), Persisted.Unchanged),
        3,
        Vector(KesRetry.ByNode, KesRetry.ByNode)
      ),
      (
        Vector(Persisted.FailedAfterRename(failure, reason), Persisted.Unchanged),
        2,
        Vector(KesRetry.ByNode)
      ),
      (Vector(absent, absent, Persisted.Unchanged), 3, Vector.empty),
      (Vector(Persisted.Failed(failure), absent, Persisted.Unchanged), 3, Vector(KesRetry.ByNode))
    ).traverse_ { (gives, attempts, said) =>
      for
        seen <- Ref.of[IO, Vector[ForgeEvent]](Vector.empty)
        at <- Ref.of[IO, Vector[Int]](Vector.empty)
        slot <- Ref.of[IO, Int](0)
        src = new HotKeySource[IO]:
          def read = HotKeySource.reading(IO.pure(Left(ForgeError.KesUpdateInterrupted)))
          def persist(key: Sum6KesSigning.SigningKey) =
            slot.get.flatMap(s =>
              at.modify(made => (made :+ s, gives.lift(made.size).getOrElse(Persisted.Unchanged)))
            )
        keys <- HotKeys.create[IO](
          pool(kesStart = 50, seed = 98).creds,
          Some(src),
          config,
          e => seen.update(_ :+ e)
        )
        _ <- Forger.scoped(toPeriod(keys, 51))
        _ <- (5100 until 6600 by 10).toList
          .traverse_(s => slot.set(s) *> Forger.scoped(keys.confirm(confirmed(s))))
        made <- at.get
        events <- seen.get
      yield
        assertEquals(made, Vector.tabulate(attempts)(n => 5100 + 300 * n), gives.toString)
        assertEquals(retries(events), said, gives.toString)
        assertEquals(
          events.count(_.isInstanceOf[ForgeEvent.KesWrittenByRename]),
          gives.count(_.isInstanceOf[Persisted.FailedAfterRename])
        )
    }
  }

  test("a key file at a later period is written back as soon as the key in memory gets there") {
    val p = pool(kesStart = 50, seed = 97)
    withDir { f =>
      f.installPool(p)
      val ahead = f.onDisk
      ahead.evolveTo(3)
      for
        seen <- Ref.of[IO, Vector[ForgeEvent]](Vector.empty)
        made <- Ref.of[IO, Vector[Persisted]](Vector.empty)
        src = new HotKeySource[IO]:
          def read = HotKeySource.reading(IO.pure(Left(ForgeError.KesUpdateInterrupted)))
          def persist(key: Sum6KesSigning.SigningKey) =
            IO(KesFiles.persist(f.kes, key)).flatTap(got => made.update(_ :+ got))
        keys <- HotKeys.create[IO](p.creds, Some(src), config, e => seen.update(_ :+ e))
        _ <- IO(KesFiles.persistWith(f.kes, ahead, new Swapping {})).map(got =>
          assertEquals(got, Persisted.Written(WriteProtocol.Exchanged))
        )
        _ <- Forger.scoped(toPeriod(keys, 52) *> keys.confirm(confirmed(5299)))
        said <- seen.get
        behind <- made.get
        // the next period, long before the same key would be tried again
        _ <- Forger.scoped(toPeriod(keys, 53) *> keys.confirm(confirmed(5300)))
        // and nothing is left to do
        _ <- Forger.scoped(keys.confirm(confirmed(5300 + HotKeys.SlotsToRetry)))
        events <- seen.get
        all <- made.get
      yield
        assertEquals(behind.size, 1)
        assertEquals(
          said.collect { case ForgeEvent.KesPersistFailed(_, error, retry) => (error, retry) },
          Vector(
            ForgeError.KesFileFailure(
              f.kes.toString,
              KesFileOperation.Rename,
              KesFileFailureCause.LaterKeyOnFile
            ) -> KesRetry.ByNode
          )
        )
        assertEquals(all.drop(1), Vector(Persisted.Unchanged))
        assertEquals(events.count(_.isInstanceOf[ForgeEvent.KesPersistFailed]), 1)
        assertEquals(f.onDisk.period, 3)
    }
  }

  test("a stage that a SIGHUP failed to erase is erased by the write-back made again") {
    val p = pool(kesStart = 50, seed = 99)
    withDir { f =>
      f.installPool(p)
      // the same period as the key file's: no period is left to write
      assertEquals(KesFiles.stage(f.kes, p.creds.kes), Right(()))
      val refused = new Swapping:
        override def forceDirectoryAfterRename(channel: FileChannel): Unit =
          throw new IOException("injected directory sync failure")
      for
        seen <- Ref.of[IO, Vector[ForgeEvent]](Vector.empty)
        src <- HotKeySource.filesWith[IO](
          f.kes,
          KesFiles.rereadWith(f.vrf, f.kes, f.cert, None, _ => Right(Vector.empty), refused),
          KesFiles.persist
        )
        keys <- HotKeys.create[IO](
          p.creds.copy(kesFile = Some(rightOrFail(KesFiles.resolved(f.kes)))),
          Some(src),
          config,
          e => seen.update(_ :+ e)
        )
        _ <- Forger.scoped(keys.reload(50, None, IO.pure(HotKeys.From.NextKnown)))
        left = Files.exists(f.next)
        _ <- Forger.scoped(keys.confirm(confirmed(5001)))
        events <- seen.get
      yield
        assert(left, "the stage stays while the key file is not known to be on disk")
        assert(!Files.exists(f.next))
        assertEquals(f.onDisk.period, 0)
        assertEquals(
          events.collect { case ForgeEvent.KesPersistFailed(_, _, retry) => retry },
          Vector(KesRetry.ByNode)
        )
    }
  }

  test("the key is written back to the file it was read from, though the link moved meanwhile") {
    val p = pool(kesStart = 50, seed = 95)
    withDir { f =>
      f.installPool(p)
      val link = f.dir.resolve("current")
      def generation(name: String, h: HotCredentials): Files3 =
        val made = Files3(Files.createDirectory(f.dir.resolve(name)))
        made.install(h)
        made
      val first = generation("gen-0", p.creds.hot)
      val second = generation("gen-1", hotFor(p.cold, seed = 96, start = 50, sequence = 1))
      def point(to: Files3): Unit =
        Files.deleteIfExists(link)
        val _ = Files.createSymbolicLink(link, to.dir.getFileName)
      val kes = link.resolve("kes.skey")
      val cert = link.resolve("node.cert")
      point(first)
      // a start: the link moves once the key was read
      val started = rightOrFail(KeyFiles.load(f.vrf, kes, cert))
      point(second)
      assertEquals(started.kesFile, Some(first.kes.toRealPath()))
      // a reload: the link moves back once the files were read
      def reread =
        point(second)
        val read = KesFiles.reread(f.vrf, kes, cert)
        point(first)
        read
      val untouched = Files.readAllBytes(second.kes).toVector
      for
        src <- HotKeySource
          .filesWith[IO](started.kesFile.getOrElse(second.kes), reread, KesFiles.persist)
        keys <- HotKeys.create[IO](started, Some(src), config, _ => IO.unit)
        _ <- Forger.scoped(toPeriod(keys, 51) *> keys.confirm(confirmed(5100)))
        atStart = (first.onDisk.period, Files.readAllBytes(second.kes).toVector)
        former = Files.readAllBytes(first.kes).toVector
        reloaded <- Forger.scoped(keys.reload(51, None, IO.pure(HotKeys.From.NextKnown)))
        _ <- Forger.scoped(toPeriod(keys, 52) *> keys.confirm(confirmed(5200)))
      yield
        assertEquals(atStart, (1, untouched))
        assertEquals(reloaded, Right(()))
        assertEquals(second.onDisk.period, 2)
        assertEquals(Files.readAllBytes(first.kes).toVector, former)
    }
  }

  // ---- the reload

  test("a reload with a good certificate and key switches, and blocks then carry the new counter") {
    val p = pool(kesStart = 50, seed = 11)
    TestControl.executeEmbed(
      withDir { f =>
        f.installPool(p)
        val next = hotFor(p.cold, seed = 21, start = 50, sequence = 1)
        withHandle {
          for
            src <- source(f)
            h <- harness(p, ledgerWith(p, 1), live = true, source = Some(src))
            _ <- (5000 until 5030).toList.traverse_(s => h.forger.step(s))
            old <- h.raws.get
            _ = f.install(next)
            _ <- h.forger.reload
            _ <- (5030 until 5080).toList.traverse_(s => h.forger.step(s))
            all <- h.raws.get
            events <- h.seen
            current <- currentHot(h.forger.hot)
          yield
            assert(p.creds.kes.isForgotten, "the earlier key is erased from memory")
            assertEquals(current.opCert.sequence, BigInt(1))
            assertEquals(
              events.collect { case e: ForgeEvent.KesReloaded => e },
              Vector(ForgeEvent.KesReloaded(1, 50, 62, 50))
            )
            assert(old.nonEmpty && all.size > old.size)
            assertEquals(old.values.map(sequenceOf).toSet, Set(BigInt(0)))
            assertEquals(
              all.removedAll(old.keys).values.map(sequenceOf).toSet,
              Set(BigInt(1))
            )
            assert(!events.exists(_.isInstanceOf[ForgeEvent.Failed]), events.toString)
        }
      }
    )
  }

  test("a key poisoned past its window is usable again once a reload installs a new one") {
    val p = pool(kesStart = 0, seed = 13) // the window is periods 0..61, slot 6200 is period 62
    TestControl.executeEmbed(
      withDir { f =>
        f.installPool(p)
        val next = hotFor(p.cold, seed = 23, start = 62, sequence = 0)
        withHandle {
          for
            src <- source(f)
            h <- harness(
              p,
              ledgerWith(p, 1),
              source = Some(src),
              clock = Some(IO.pure(java.time.Instant.EPOCH.plusSeconds(6200)))
            )
            _ <- h.forger.step(6200)
            _ <- h.forger.step(6201)
            _ = f.install(next)
            _ <- h.forger.reload
            _ <- (6202 until 6240).toList.traverse_(s => h.forger.step(s))
            traces <- tracesIn(h)
            events <- h.seen
          yield
            assertEquals(
              traces.collect { case ForgeTrace.ForgeStateUpdateError(s, e) =>
                (s.toInt, e.productPrefix)
              },
              Vector(6200 -> "CouldNotEvolve", 6201 -> "KeyAlreadyPoisoned")
            )
            assert(events.exists(_.isInstanceOf[ForgeEvent.KesReloaded]), events.toString)
            // the forge state is updated again, with the new key, and the leader check follows
            // (in epoch 6 the fixture's pool has no stake left, so it leads no slot there)
            assertEquals(
              events.collect { case ForgeEvent.StateInfo(info) => info }.distinct,
              Vector(KesInfo(62, 124, 0))
            )
            assertEquals(
              traces.collect { case ForgeTrace.NodeNotLeader(s) => s.toInt },
              (6202 until 6240).toVector
            )
        }
      }
    )
  }

  test("a reload that is refused keeps the credentials in force and says why") {
    val p = pool(kesStart = 50, seed = 12)
    val stranger = TestLedger.key()
    TestControl.executeEmbed(
      withDir { f =>
        f.installPool(p)
        val good = hotFor(p.cold, seed = 22, start = 50, sequence = 1)
        // the certificate is for another KES key than the one in the file
        def mismatch() =
          f.install(good)
          Files.writeString(f.cert, opCertText(hotFor(p.cold, seed = 23, start = 50, sequence = 1)))
        // the certificate's signature has been altered
        def forged() =
          val bad = hotFor(p.cold, seed = 24, start = 50, sequence = 1)
          val sigma = bad.opCert.sigma.toArray
          sigma(0) = (sigma(0) ^ 1).toByte
          f.install(bad.copy(opCert = bad.opCert.copy(sigma = Bytes.fromArray(sigma))))
        withHandle {
          for
            src <- source(f)
            h <- harness(p, ledgerWith(p, 1), live = true, source = Some(src))
            _ = mismatch()
            _ <- h.forger.reload
            _ = forged()
            _ <- h.forger.reload
            _ = f.install(hotFor(stranger, seed = 25, start = 50, sequence = 1))
            _ <- h.forger.reload
            _ = f.install(hotFor(p.cold, seed = 26, start = 50, sequence = 5))
            _ <- h.forger.reload
            _ = f.install(hotFor(p.cold, seed = 27, start = 60, sequence = 1))
            _ <- h.forger.reload
            seen <- refusals(h)
            current <- currentHot(h.forger.hot)
            _ <- (5000 until 5040).toList.traverse_(s => h.forger.step(s))
            blocks <- h.raws.get
          yield
            assertEquals(
              seen.map(_.productPrefix),
              Vector(
                "KeyNotCertified",
                "BadCertificateSignature",
                "WrongPool",
                "Counter",
                "NotYetValid"
              )
            )
            assertEquals(seen(3), ReloadRefusal.Counter(OCertError.CounterOutOfRange(0, 5)))
            assertEquals(seen(4), ReloadRefusal.NotYetValid(50, 60))
            assertEquals(current.opCert.sequence, BigInt(0))
            assert(!current.kes.isForgotten)
            assert(blocks.nonEmpty)
            assertEquals(blocks.values.map(sequenceOf).toSet, Set(BigInt(0)))
        }
      }
    )
  }

  test("a reload of the key already in use keeps its evolved state, never going back a period") {
    val p = pool(kesStart = 50, seed = 13)
    TestControl.executeEmbed(
      withDir { f =>
        f.installPool(p)
        withHandle {
          for
            src <- source(f)
            h <- harness(p, ledgerWith(p, 1), live = true, source = Some(src))
            _ <- (5000 until 5300).toList.traverse_(s => h.forger.step(s))
            _ <- IO.sleep(250.seconds) // the clock has reached slot 5250, period 52
            // someone puts the period-0 file back
            _ = f.install(hotFor(p.cold, seed = 13, start = 50, sequence = 0))
            _ <- h.forger.reload
            current <- currentHot(h.forger.hot)
            periodAfter = current.kes.period
            _ <- (5300 until 5330).toList.traverse_(s => h.forger.step(s))
            events <- h.seen
          yield
            assertEquals(events.collect { case e: ForgeEvent.KesReloaded => e }.size, 1)
            assertEquals(periodAfter, 2)
            assert(!events.exists(_.isInstanceOf[ForgeEvent.Failed]), events.toString)
        }
      }
    )
  }

  test(
    "the key is written where it was read: a refused reload changes nothing, a good one moves it"
  ) {
    val p = pool(kesStart = 50, seed = 17)
    TestControl.executeEmbed(
      withDir { f =>
        val link = f.dir.resolve("current")
        val (gen0, gen1) = (f.dir.resolve("gen-0"), f.dir.resolve("gen-1"))
        def install(gen: Path, h: HotCredentials): Unit =
          Files.createDirectories(gen)
          Files.writeString(
            gen.resolve("kes.skey"),
            LegacyKeyFiles.kesEnvelope("k", h.kes).toOption.get
          )
          Files.writeString(gen.resolve("node.cert"), opCertText(h))
        def point(gen: Path): Unit =
          val tmp = f.dir.resolve("current.tmp")
          Files.deleteIfExists(tmp)
          Files.createSymbolicLink(tmp, gen.getFileName)
          Files.move(tmp, link, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        def periodIn(gen: Path): Int =
          KeyFiles.kesSigningKey("k", Files.readString(gen.resolve("kes.skey"))).toOption.get.period
        Files.writeString(f.vrf, vrfText(p.creds.vrf))
        install(gen0, p.creds.hot)
        point(gen0)
        withHandle {
          for
            src <- HotKeySource.files[IO](
              f.vrf,
              link.resolve("kes.skey"),
              link.resolve("node.cert"),
              rightOrFail(KesFiles.resolved(link.resolve("kes.skey")))
            )
            h <- harness(p, ledgerWith(p, 1), live = true, source = Some(src))
            // a rotation the node will refuse (counter 5), as the driver leaves it before the signal
            _ = install(gen1, hotFor(p.cold, seed = 41, start = 50, sequence = 5))
            _ = point(gen1)
            _ <- h.forger.reload
            refused <- refusals(h)
            // the driver puts the old pair back and erases the refused one
            _ = point(gen0)
            _ = removeTree(gen1)
            _ <- h.forger.step(5100)
            afterRefusal = periodIn(gen0)
            // a good rotation: the new pair is where the key is written from now on
            _ = install(gen1, hotFor(p.cold, seed = 42, start = 50, sequence = 1))
            _ = point(gen1)
            _ <- h.forger.reload
            _ <- h.forger.step(5200)
            events <- h.seen
          yield
            assertEquals(refused.map(_.productPrefix), Vector("Counter"))
            assertEquals(afterRefusal, 1, "the evolved key went to the pair still in force")
            assertEquals(periodIn(gen1), 2, "after the reload the key goes to the new pair")
            assertEquals(
              periodIn(gen0),
              1,
              "and the old pair is left as it was, for the driver to erase"
            )
            assert(!events.exists(_.isInstanceOf[ForgeEvent.KesPersistFailed]), events.toString)
        }
      }
    )
  }

  // ---- dynamic block forging (#906): an absent credential file disables forging on SIGHUP, the
  // files found again enable it (cardano-node 11.1.3 `Run.hs` 620-668)

  private def listing(dir: Path): Set[String] =
    scala.util.Using.resource(Files.list(dir))(
      _.iterator.asScala.map(_.getFileName.toString).toSet
    )

  private def updates(events: Vector[ForgeEvent]): Vector[BlockForgingState] =
    events.collect { case ForgeEvent.BlockForgingUpdate(state) => state }

  private val atSlot5100 = Some(IO.pure(java.time.Instant.EPOCH.plusSeconds(5100)))

  private val credentialFiles: List[(String, Files3 => Path)] =
    List("VRF key" -> (_.vrf), "certificate" -> (_.cert), "KES key" -> (_.kes))

  credentialFiles.zipWithIndex.foreach { case ((name, file), i) =>
    test(s"SIGHUP with the $name moved away disables forging: nothing leads, signs or is written") {
      val p = pool(kesStart = 50, seed = 60 + i)
      withDir { f =>
        f.installPool(p)
        val moved = f.dir.resolve("moved-away")
        withHandle {
          for
            src <- source(f)
            h <- harness(p, ledgerWith(p, 1), source = Some(src))
            _ <- (5000 until 5060).toList.traverse_(s => h.forger.step(s))
            before <- h.raws.get
            _ <- IO.blocking(Files.move(file(f), moved))
            reload <- h.forger.reload
            reloaded <- h.seen
            enabled <- h.forger.hot.enabled
            inUse <- Forger.scoped(h.forger.hot.locked(IO.pure))
            // the slots of KES periods 51 and 52: a forging node would lead, evolve and write back
            _ <- (5060 until 5260).toList.traverse_(s => h.forger.step(s))
            events <- h.seen
            after <- h.raws.get
            left <- IO.blocking(listing(f.dir))
          yield
            val kesNow = if name == "KES key" then moved else f.kes
            assertEquals(reload, Right(()))
            assert(before.nonEmpty, "the pool forged before")
            assertEquals(updates(reloaded), Vector(BlockForgingState.DisabledBlockForging))
            assert(!reloaded.exists(_.isInstanceOf[ForgeEvent.KesReloadRefused]), reloaded.toString)
            assert(!enabled)
            assertEquals(inUse, Right(None))
            assert(p.creds.kes.isForgotten, "the key in use is erased from memory")
            assertEquals(events.drop(reloaded.size), Vector.empty, "no slot is attempted")
            assertEquals(after, before, "no block is signed")
            assertEquals(
              left,
              Set("vrf.skey", "kes.skey", "node.cert", "moved-away") - file(f).getFileName.toString
            )
            assertEquals(
              KeyFiles.kesSigningKey("k", Files.readString(kesNow)).map(_.period),
              Right(0),
              "the key file is not written"
            )
        }
      }
    }
  }

  test("SIGHUP with the files back enables forging, after the checks of any reload") {
    val p = pool(kesStart = 50, seed = 70)
    withDir { f =>
      f.installPool(p)
      val next = hotFor(p.cold, seed = 71, start = 50, sequence = 1)
      withHandle {
        for
          src <- source(f)
          h <- harness(p, ledgerWith(p, 1), source = Some(src), clock = atSlot5100)
          _ <- IO.blocking(Files.delete(f.kes))
          _ <- h.forger.reload
          _ <- (5100 until 5150).toList.traverse_(s => h.forger.step(s))
          during <- h.raws.get
          _ = f.install(next)
          _ <- h.forger.reload
          current <- currentHot(h.forger.hot)
          _ <- (5150 until 5200).toList.traverse_(s => h.forger.step(s))
          blocks <- h.raws.get
          events <- h.seen
        yield
          assertEquals(during, Map.empty[Bytes, Bytes])
          assertEquals(
            updates(events),
            Vector(BlockForgingState.DisabledBlockForging, BlockForgingState.EnabledBlockForging)
          )
          assertEquals(
            events.collect { case e: ForgeEvent.KesReloaded => e },
            Vector(ForgeEvent.KesReloaded(1, 50, 62, 51))
          )
          assertEquals(current.opCert.sequence, BigInt(1))
          assertEquals(current.vrf, p.creds.vrf.publicKey)
          assert(blocks.nonEmpty)
          assertEquals(blocks.values.map(sequenceOf).toSet, Set(BigInt(1)))
          // the period-0 key put back in period 51 is brought to the present and written back
          assertEquals(f.onDisk.period, 1)
      }
    }
  }

  private def vrfKeyOf(raw: Bytes): Bytes =
    Block.decode(raw, geometry.byron.epochSlots).toOption.get.header match
      case s: Header.Shelley => s.vrfVkey
      case other             => fail(s"not a Praos header: $other")

  test("a reload forges with the VRF key it read, as the reference's new block forging does") {
    val p = pool(kesStart = 50, seed = 80)
    val other =
      Draft03Prover.SigningKey.fromSeed(Bytes.fromArray(Array.fill(32)(81.toByte))).toOption.get
    // the ledger knows the pool by the new VRF key
    val registered = p.copy(creds = p.creds.copy(vrf = other))
    withDir { f =>
      f.installPool(p)
      withHandle {
        for
          src <- source(f)
          h <- harness(p, ledgerWith(registered, 1), source = Some(src), clock = atSlot5100)
          _ <- (5100 until 5130).toList.traverse_(s => h.forger.step(s))
          before <- h.raws.get
          _ = Files.writeString(f.vrf, vrfText(other))
          _ <- h.forger.reload
          current <- currentHot(h.forger.hot)
          _ <- (5130 until 5180).toList.traverse_(s => h.forger.step(s))
          after <- h.raws.get
        yield
          val since = after.removedAll(before.keys)
          assertEquals(current.vrf, other.publicKey)
          assert(before.values.forall(vrfKeyOf(_) == p.creds.vrf.publicKey), before.toString)
          assert(since.nonEmpty, "the pool leads and forges with the new key")
          assertEquals(since.values.map(vrfKeyOf).toSet, Set(other.publicKey))
      }
    }
  }

  test("a reload refused while forging is disabled keeps it disabled and says why") {
    val p = pool(kesStart = 50, seed = 72)
    val foreign = hotFor(TestLedger.key(), seed = 73, start = 50, sequence = 0)
    withDir { f =>
      f.installPool(p)
      withHandle {
        for
          src <- source(f)
          h <- harness(p, ledgerWith(p, 1), source = Some(src), clock = atSlot5100)
          _ <- IO.blocking(Files.delete(f.cert))
          _ <- h.forger.reload
          _ = f.install(foreign)
          _ <- h.forger.reload
          enabled <- h.forger.hot.enabled
          _ <- (5100 until 5150).toList.traverse_(s => h.forger.step(s))
          blocks <- h.raws.get
          seen <- refusals(h)
          events <- h.seen
        yield
          assertEquals(seen.map(_.productPrefix), Vector("WrongPool"))
          assert(!enabled)
          assertEquals(blocks, Map.empty[Bytes, Bytes])
          assertEquals(updates(events), Vector(BlockForgingState.DisabledBlockForging))
          assertEquals(f.onDisk.period, 0)
      }
    }
  }

  test("a node started as non-producing forges nothing until a reload finds its files") {
    val p = pool(kesStart = 50, seed = 74)
    withDir { f =>
      f.installPool(p)
      withHandle {
        for
          src <- source(f)
          h <- harness(
            p,
            ledgerWith(p, 1),
            source = Some(src),
            clock = atSlot5100,
            enabled = false
          )
          erased = p.creds.kes.isForgotten
          _ <- (5100 until 5150).toList.traverse_(s => h.forger.step(s))
          quiet <- h.seen
          _ <- h.forger.reload
          _ <- (5150 until 5200).toList.traverse_(s => h.forger.step(s))
          blocks <- h.raws.get
          events <- h.seen
        yield
          assert(erased, "the key read at start-up is erased at once")
          assertEquals(quiet, Vector.empty)
          assertEquals(updates(events), Vector(BlockForgingState.EnabledBlockForging))
          assert(blocks.nonEmpty)
          assertEquals(blocks.values.map(sequenceOf).toSet, Set(BigInt(0)))
          assertEquals(f.onDisk.period, 1)
      }
    }
  }

  test("the forger traces at start whether it forges, as the reference's BlockForgingUpdate") {
    List(true, false).traverse_ { on =>
      val p = pool(kesStart = 50, seed = if on then 75 else 76)
      TestControl.executeEmbed(
        withHandle {
          for
            h <- harness(p, ledgerWith(p, 1), live = true, unbounded = true, enabled = on)
            ended <- h.forger.run.timeoutTo(3.seconds, IO.pure(Right(())))
            events <- h.seen
          yield
            assertEquals(ended, Right(()))
            if on then
              assertEquals(updates(events), Vector(BlockForgingState.EnabledBlockForging))
              assertEquals(
                events.take(1),
                Vector(ForgeEvent.BlockForgingUpdate(BlockForgingState.EnabledBlockForging))
              )
              assert(events.lift(1).exists(_.isInstanceOf[ForgeEvent.Started]), events.toString)
            else
              assertEquals(
                events,
                Vector(ForgeEvent.BlockForgingUpdate(BlockForgingState.DisabledBlockForging))
              )
        }
      )
    }
  }

  test("#918: a KES key file moved away before the SIGHUP is not made again by a period change") {
    val p = pool(kesStart = 50, seed = 82)
    withDir { f =>
      f.installPool(p)
      withHandle {
        for
          real <- IO.blocking(f.kes.toRealPath())
          src <- source(f)
          h <- harness(p, ledgerWith(p, 1), source = Some(src), clock = atSlot5100)
          _ <- (5050 until 5100).toList.traverse_(s => h.forger.step(s))
          // only the KES key is moved, and a period boundary passes before the SIGHUP
          _ <- IO.blocking(Files.move(f.kes, f.dir.resolve("moved-away")))
          _ <- (5100 until 5110).toList.traverse_(s => h.forger.step(s))
          during <- h.seen
          names <- IO.blocking(listing(f.dir))
          _ <- h.forger.reload
          enabled <- h.forger.hot.enabled
          events <- h.seen
        yield
          assertEquals(
            during.collect { case ForgeEvent.KesFileAbsent(period, file) => (period, file) },
            Vector((BigInt(51), real.toString))
          )
          assertEquals(names, Set("vrf.skey", "node.cert", "moved-away"))
          assertEquals(updates(events), Vector(BlockForgingState.DisabledBlockForging))
          assert(!enabled, "the SIGHUP finds the key file absent and forging stops")
      }
    }
  }

  test("the key lock stays held while forging is disabled, and nothing appears at the key's path") {
    val p = pool(kesStart = 50, seed = 78)
    withDir { f =>
      f.installPool(p)
      def second: IO[Option[ForgeError]] =
        Handle
          .allow[ForgeError](
            KeyGuard.held[IO](f.kes, lock = true).use_.as(Option.empty[ForgeError])
          )
          .rescue(e => IO.pure(Some(e)))
      withHandle {
        Handle
          .allow[ForgeError](
            KeyGuard.held[IO](f.kes, lock = true).use { held =>
              for
                src <- source(f)
                h <- harness(p, ledgerWith(p, 1), source = Some(src), clock = atSlot5100)
                _ <- IO.blocking(Files.move(f.kes, f.dir.resolve("moved-away")))
                _ <- h.forger.reload
                _ <- (5100 until 5300).toList.traverse_(s => h.forger.step(s))
                other <- second
                names <- IO.blocking(listing(f.dir))
              yield (held, other, names)
            }
          )
          .rescue(e => IO.raiseError(new AssertionError(e.message)))
      }.map { (held, other, names) =>
        assertEquals(
          other,
          held.map(lock =>
            ForgeError.KeyFile(f.kes.toString, ForgeKeyProblem.InstanceLocked(lock.toString))
          )
        )
        assertEquals(
          names,
          Set("vrf.skey", "node.cert", "moved-away") ++ held.map(_.getFileName.toString)
        )
      }
    }
  }

  test("the credentials a start read are erased when it ends, also before the forger took them") {
    val p = pool(kesStart = 50, seed = 79)
    withDir { f =>
      f.installPool(p)
      val bls = f.dir.resolve("bls.skey")
      Files.writeString(bls, blsText(1))
      def ended(run: IO[Unit]): IO[PoolCredentials] =
        Ref.of[IO, Option[PoolCredentials]](None).flatMap { read =>
          Handle
            .allow[ForgeError](
              KeyGuard
                .credentials[IO](f.vrf, f.kes, f.cert, lock = true, Some(bls))
                .use(pool => read.set(Some(pool)) *> run)
                .start
                .flatMap(_.join)
                .void
            )
            .rescue(e => IO.raiseError(new AssertionError(e.message))) *>
            read.get.map(_.getOrElse(fail("no credentials were read")))
        }
      val failed = IO.raiseError[Unit](new IOException("the stale socket stays"))
      Vector(failed, IO.canceled, IO.unit).traverse_(run =>
        ended(run).map { pool =>
          assertEquals(
            pool.vrf.output(Bytes.empty),
            Left(Draft03Prover.Failure.MissingSigningKey),
            "the VRF key"
          )
          assert(pool.kes.isForgotten, "the KES key")
          assertEquals(pool.voting.size, 1)
          assert(pool.voting.forall(_.secret.isForgotten), "the voting key")
        }
      )
    }
  }

  test(
    "a second start while the first instance stages its evolved key is refused before it reads a file"
  ) {
    val p = pool(kesStart = 0, seed = 80)
    withDir { f =>
      f.installPool(p)
      // the first instance's write-back stops once its stage is written, before it is forced, until
      // the second start is over
      val staged = new CountDownLatch(1)
      val resume = new CountDownLatch(1)
      val pausing = new Swapping:
        override def checkpoint(at: KesFileBoundary): Unit =
          if at == KesFileBoundary.StagedWriteCompleted then
            staged.countDown()
            resume.await()
      def start(using Raise[IO, ForgeError]) =
        KeyGuard.credentials[IO](f.vrf, f.kes, f.cert, lock = true)
      def second: IO[Option[ForgeError]] =
        Handle
          .allow[ForgeError](start.use_.as(Option.empty[ForgeError]))
          .rescue(e => IO.pure(Some(e)))
      def bytes(file: Path): IO[Option[Bytes]] =
        IO.blocking(Option.when(Files.exists(file))(Bytes.fromArray(Files.readAllBytes(file))))
      Handle
        .allow[ForgeError](
          start.use { first =>
            first.kes.evolveTo(1)
            // the write-back is released and finished before the lock is let go and the directory
            // removed, however the test ends
            Resource
              .make(IO.blocking(KesFiles.persistWith(f.kes, first.kes, pausing)).start)(writeBack =>
                IO.blocking(resume.countDown()) *> writeBack.join.void
              )
              .use { writeBack =>
                for
                  reached <- IO.race(IO.interruptible(staged.await()), writeBack.join)
                  stage <- bytes(f.next)
                  key <- bytes(f.kes)
                  other <- second
                  stageAfter <- bytes(f.next)
                  keyAfter <- bytes(f.kes)
                  _ <- IO.blocking(resume.countDown())
                  written <- writeBack.joinWithNever
                yield (reached.isLeft, stage, key, other, stageAfter, keyAfter, written)
              }
          }
        )
        .rescue(e => IO.raiseError(new AssertionError(e.message)))
        .map { case (reached, stage, key, other, stageAfter, keyAfter, written) =>
          assert(reached, "the first instance's write-back ended before it staged its key")
          assert(stage.isDefined, "the stage is on disk while the second instance starts")
          other match
            case Some(ForgeError.KeyFile(file, ForgeKeyProblem.InstanceLocked(_))) =>
              assertEquals(file, f.kes.toString)
            case found => fail(s"expected the second start refused by the lock, got $found")
          assertEquals(stageAfter, stage, "the second start left the stage as it was")
          assertEquals(keyAfter, key, "the second start left the key file as it was")
          assertEquals(written, Persisted.Written(WriteProtocol.Exchanged))
          assertEquals(f.onDisk.period, 1)
        }
    }
  }

  test("a reload reads the VRF key, the certificate and the KES key in the reference's order") {
    withDir { f =>
      IO {
        f.install(hotFor(TestLedger.key(), 79, 0, 0))
        def reread = KesFiles.reread(f.vrf, f.kes, f.cert)
        reread match
          case Right(KesFiles.Reread.Found(found, _, _)) => found.kes.forget()
          case other => fail(s"expected the credentials, found $other")
        // the first absent file in that order is the one named, whatever follows it
        Files.move(f.kes, f.dir.resolve("k"))
        assertEquals(reread, Right(KesFiles.Reread.Absent(f.kes)))
        Files.move(f.cert, f.dir.resolve("c"))
        assertEquals(reread, Right(KesFiles.Reread.Absent(f.cert)))
        Files.move(f.vrf, f.dir.resolve("v"))
        assertEquals(reread, Right(KesFiles.Reread.Absent(f.vrf)))
        // a damaged file read before an absent one fails the read, as the reference's does
        Files.writeString(f.vrf, "not an envelope")
        reread match
          case Left(ForgeError.KeyFile(file, ForgeKeyProblem.Json(_))) =>
            assertEquals(file, f.vrf.toString)
          case other => fail(s"expected a damaged VRF key, found $other")
        // a directory and a link that leads nowhere do not exist for `doesFileExist`
        Files.delete(f.vrf)
        Files.createDirectory(f.vrf)
        assertEquals(reread, Right(KesFiles.Reread.Absent(f.vrf)))
        Files.delete(f.vrf)
        Files.createSymbolicLink(f.vrf, f.dir.resolve("nowhere"))
        assertEquals(reread, Right(KesFiles.Reread.Absent(f.vrf)))
      }
    }
  }

  // ---- the voting keys of --shelley-bls-key at a reload (cardano-node b004fe0c `Run.hs:701-755`)

  /** A throwaway BLS key made here, in the envelope `cardano-cli dijkstra node key-gen-BLS` writes.
    */
  private def blsKey(n: Int): BlsSecret =
    BlsFixtures.right(BlsSecret.generate(BlsFixtures.seed(n)))
  private def blsText(n: Int): String =
    s"""{"type": "${KeyFiles.BlsSigningKeyType}", "description": "", "cborHex": "${bstr(
        blsKey(n).toBytes
      )}"}"""
  private def votingOf(c: HotKeys.Signer): Vector[Bytes] = c.voting.map(_.verification.bytes)
  private def verificationOf(n: Int): Bytes =
    BlsFixtures
      .right(BlsVerification.derive(blsKey(n)))
      .bytes

  test("a reload reads the voting keys after the VRF key and before the certificate") {
    withDir { f =>
      IO {
        val bls = f.dir.resolve("bls.skey")
        Files.writeString(bls, s"[${blsText(1)}, ${blsText(2)}]")
        f.install(hotFor(TestLedger.key(), 80, 0, 0))
        def reread = KesFiles.reread(f.vrf, f.kes, f.cert, Some(bls))
        reread match
          case Right(KesFiles.Reread.Found(found, _, voting)) =>
            found.kes.forget()
            assertEquals(
              voting.map(_.verification.bytes),
              Vector(verificationOf(1), verificationOf(2))
            )
          case other => fail(s"expected the credentials, found $other")
        // a voting key file that cannot be read is named before an absent certificate, after the VRF
        Files.move(f.cert, f.dir.resolve("c"))
        Files.delete(bls)
        assertEquals(reread, Right(KesFiles.Reread.Absent(bls)))
        Files.move(f.vrf, f.dir.resolve("v"))
        assertEquals(reread, Right(KesFiles.Reread.Absent(f.vrf)))
        Files.move(f.dir.resolve("v"), f.vrf)
        // `BS.readFile` fails on a directory too: `CredentialsReadError`, as for a removed file
        Files.createDirectory(bls)
        assertEquals(reread, Right(KesFiles.Reread.Absent(bls)))
        Files.delete(bls)
        // one that reads but is no envelope is an error that names it, before the certificate
        Files.writeString(bls, "not an envelope")
        reread match
          case Left(ForgeError.KeyFile(file, ForgeKeyProblem.Json(_))) =>
            assertEquals(file, bls.toString)
          case other => fail(s"expected a damaged voting key file, found $other")
      }
    }
  }

  private def blsCase(
      seed: Int
  )(change: (Files3, Path) => Unit)(
      check: (Vector[ForgeEvent], Boolean, Option[HotKeys.Signer]) => Unit
  ) =
    val p = pool(kesStart = 50, seed = seed)
    withDir { f =>
      f.installPool(p)
      val bls = f.dir.resolve("bls.skey")
      Files.writeString(bls, blsText(1))
      withHandle {
        for
          src <- HotKeySource.files[IO](f.vrf, f.kes, f.cert, f.kes, Some(bls))
          h <- harness(p, ledgerWith(p, 1), source = Some(src), clock = atSlot5100)
          _ <- IO.blocking(change(f, bls))
          _ <- h.forger.reload
          events <- h.seen
          enabled <- h.forger.hot.enabled
          inUse <- Forger.scoped(h.forger.hot.locked(IO.pure))
        yield check(events, enabled, inUse.toOption.flatten)
      }
    }

  test("SIGHUP with the voting key file removed disables forging, as CredentialsReadError does") {
    blsCase(81)((_, bls) => Files.delete(bls)) { (events, enabled, inUse) =>
      assertEquals(updates(events), Vector(BlockForgingState.DisabledBlockForging))
      assert(!enabled)
      assertEquals(inUse, None)
    }
  }

  test("SIGHUP with a new voting key adopts it with the other credentials") {
    blsCase(82)((_, bls) => Files.writeString(bls, s"[${blsText(3)}]")) {
      (events, enabled, inUse) =>
        assert(enabled)
        assert(!events.exists(_.isInstanceOf[ForgeEvent.KesReloadRefused]), events.toString)
        assertEquals(inUse.map(votingOf), Some(Vector(verificationOf(3))))
    }
  }

  test("SIGHUP with a voting key file that does not parse refuses the reload and keeps forging") {
    blsCase(83)((_, bls) => Files.writeString(bls, "{")) { (events, enabled, inUse) =>
      assert(enabled)
      assertEquals(updates(events), Vector.empty)
      assert(
        events.exists {
          case ForgeEvent.KesReloadRefused(
                ReloadRefusal.Unreadable(ForgeError.KeyFile(_, ForgeKeyProblem.Json(_)))
              ) =>
            true
          case _ => false
        },
        events.toString
      )
      assertEquals(inUse.map(votingOf), Some(Vector.empty), "the credentials in force stay")
    }
  }

  // ---- the rules of a reload, on their own

  private val config0 = config

  private def decide(
      p: Pool,
      candidate: HotCredentials,
      period: Int,
      counter: Option[BigInt]
  ): Either[ReloadRefusal, Unit] =
    HotKeys.validate(p.creds.poolId, Some(p.creds.kes), candidate, period, counter, config0)

  test("a certificate whose window has passed, or has not begun, is refused") {
    val p = pool(kesStart = 0, seed = 14)
    val cert = hotFor(p.cold, 31, start = 10, sequence = 0)
    assertEquals(decide(p, cert, 71, None), Right(()))
    assertEquals(decide(p, cert, 72, None), Left(ReloadRefusal.Expired(72, 10, 62)))
    assertEquals(decide(p, cert, 9, None), Left(ReloadRefusal.NotYetValid(9, 10)))
  }

  test("the counter must be the one on the chain or the next; lower and higher are refused") {
    val p = pool(kesStart = 0, seed = 15)
    def at(sequence: Int) = hotFor(p.cold, 32, start = 0, sequence = sequence)
    val onChain = Some(BigInt(5))
    assertEquals(decide(p, at(5), 3, onChain), Right(()))
    assertEquals(decide(p, at(6), 3, onChain), Right(()))
    assertEquals(
      decide(p, at(3), 3, onChain),
      Left(ReloadRefusal.Counter(OCertError.CounterOutOfRange(5, 3)))
    )
    assertEquals(
      decide(p, at(7), 3, onChain),
      Left(ReloadRefusal.Counter(OCertError.CounterOutOfRange(5, 7)))
    )
    // a pool with no counter on the chain yet starts at 0 or 1
    assertEquals(decide(p, at(1), 3, None), Right(()))
    assertEquals(
      decide(p, at(2), 3, None),
      Left(ReloadRefusal.Counter(OCertError.CounterOutOfRange(0, 2)))
    )
  }

  test("a key already evolved past the period it must sign in is refused") {
    val p = pool(kesStart = 0, seed = 16)
    val cert = hotFor(p.cold, 33, start = 0, sequence = 0)
    val fresh = cert.copy(kes = evolvedTo(cert, 10))
    assertEquals(decide(p, fresh, 10, None), Right(()))
    assertEquals(decide(p, fresh, 9, None), Left(ReloadRefusal.KeyPastPeriod(10, 9)))
  }

  test("a malformed certificate reload retains its cause and leaves the active keys unchanged") {
    val p = pool(kesStart = 50, seed = 31)
    val good = hotFor(p.cold, seed = 32, start = 50, sequence = 1)
    val candidate = good.copy(opCert = good.opCert.copy(sigma = Bytes.empty))
    val cause = xyz.kd5ujc.scarab.crypto.opcert.OperationalCertificate.Failure.Signature(
      xyz.kd5ujc.scarab.crypto.witness.WitnessInputError.MalformedSignatureLength(0)
    )
    val expected = ReloadRefusal.CertificateFailure(cause)
    assertEquals(
      HotKeys.validate(p.creds.poolId, Some(p.creds.kes), candidate, 50, Some(0), config),
      Left(expected)
    )
    // the VRF key the refused read found, the read's own
    val vrf = p.vrfRead
    for
      seen <- Ref.of[IO, Vector[ForgeEvent]](Vector.empty)
      adopted <- Ref.of[IO, Boolean](false)
      src = new HotKeySource[IO]:
        def read =
          HotKeySource.reading(
            IO.pure(Right(HotKeySource.Read.Found(candidate, vrf, adopted.set(true))))
          )
        def persist(key: Sum6KesSigning.SigningKey) = IO.pure(Persisted.Unchanged)
      keys <- HotKeys.create[IO](p.creds, Some(src), config, e => seen.update(_ :+ e))
      _ <- Forger
        .scoped(keys.reload(50, Some(0), IO.pure(HotKeys.From.Slot(0))))
        .map(result => assertEquals(result, Right(())))
      current <- currentHot(keys)
      events <- seen.get
      switched <- adopted.get
    yield
      assertEquals(current, HotKeys.Signer.of(p.creds))
      assertEquals(events, Vector(ForgeEvent.KesReloadRefused(expected)))
      assert(!switched)
      assert(!current.kes.isForgotten)
      assert(candidate.kes.isForgotten)
      assertEquals(
        vrf.toBytes.take(32),
        hex(Array.fill(32)(0.toByte)),
        "the refused read's VRF key"
      )
      assert(p.creds.vrf.prove(Bytes.empty).isRight, "the VRF key in force was erased")
  }

  private val wideWindow = config.copy(maxKesEvolutions = (BigInt(1) << 64) - 1)
  private val exhaustedTargets = Vector(
    BigInt(64),
    BigInt(Int.MaxValue) + 1,
    BigInt(1) << 32,
    (BigInt(1) << 32) + 63,
    (BigInt(1) << 64) - 2
  )

  exhaustedTargets.foreach { target =>
    test(s"an in-window KES target $target beyond the signing lifetime is terminal") {
      val p = pool(kesStart = 0, seed = 3)
      for
        seen <- Ref.of[IO, Vector[ForgeEvent]](Vector.empty)
        keys <- HotKeys.create[IO](p.creds, None, wideWindow, e => seen.update(_ :+ e))
        result <- Forger.scoped(toPeriod(keys, target))
        later <- Forger.scoped(keys.locked(_ => IO.unit))
        events <- seen.get
      yield
        assertEquals(
          result,
          Left(
            xyz.kd5ujc.scarab.node.Fatal.Internal(
              ForgeError.KesEvolution(Sum6KesSigning.Failure.PeriodOutOfRange(target))
            )
          )
        )
        assertEquals(later.left.toOption, result.left.toOption, "the failure remains terminal")
        assertEquals(events, Vector.empty, "failed evolution emits no success event")
    }

    test(s"reload cannot wrap the KES target $target into a successful evolution") {
      val p = pool(kesStart = 0, seed = 3)
      val next = hotFor(p.cold, seed = 21, start = 0, sequence = 1)
      val src = new HotKeySource[IO]:
        def read = HotKeySource.reading(
          IO(Right(HotKeySource.Read.Found(next, p.vrfRead, IO.unit)))
        )
        def persist(key: Sum6KesSigning.SigningKey) =
          IO.pure(Persisted.Written(WriteProtocol.Exchanged))
      for
        seen <- Ref.of[IO, Vector[ForgeEvent]](Vector.empty)
        keys <- HotKeys.create[IO](p.creds, Some(src), wideWindow, e => seen.update(_ :+ e))
        result <- Forger.scoped(keys.reload(target, Some(BigInt(0)), IO.pure(HotKeys.From.Slot(0))))
        later <- Forger.scoped(keys.locked(_ => IO.unit))
        events <- seen.get
      yield
        assertEquals(
          result,
          Left(
            xyz.kd5ujc.scarab.node.Fatal.Internal(
              ForgeError.KesEvolution(Sum6KesSigning.Failure.PeriodOutOfRange(target))
            )
          )
        )
        assertEquals(
          later.left.toOption,
          result.left.toOption,
          "the failed reload cannot leave usable credentials"
        )
        assertEquals(events, Vector.empty, "failed evolution emits no reload success")
    }
  }

  test("the last signing period remains usable with a larger configured window") {
    val p = pool(kesStart = 0, seed = 3)
    for
      seen <- Ref.of[IO, Vector[ForgeEvent]](Vector.empty)
      keys <- HotKeys.create[IO](p.creds, None, wideWindow, e => seen.update(_ :+ e))
      result <- Forger.scoped(toPeriod(keys, 63))
      events <- seen.get
    yield
      assertEquals(
        result,
        Right(Some(Right(Right(Right(KesInfo(0, wideWindow.maxKesEvolutions, 63))))))
      )
      assertEquals(p.creds.kes.period, 63)
      assertEquals(events, Vector(ForgeEvent.KesEvolved(63, 63)))
  }

  test("configured window expiry precedes signing lifetime exhaustion") {
    val p = pool(kesStart = 0, seed = 3)
    val info = KesInfo(0, 64, 0)
    for
      keys <- HotKeys.create[IO](p.creds, None, config.copy(maxKesEvolutions = 64), _ => IO.unit)
      first <- Forger.scoped(toPeriod(keys, 64))
      later <- Forger.scoped(toPeriod(keys, 65))
    yield
      assertEquals(
        first,
        Right(Some(Right(Right(Left(KesEvolutionError.CouldNotEvolve(info, 64))))))
      )
      assertEquals(
        later,
        Right(Some(Right(Right(Left(KesEvolutionError.KeyAlreadyPoisoned(info, 65))))))
      )
      assert(p.creds.kes.isForgotten, "expiry erases the key")
  }

  test("reloading the same key cannot wrap an exhausted target into success") {
    val p = pool(kesStart = 0, seed = 3)
    val candidate = hotFor(p.cold, seed = 3, start = 0, sequence = 0)
    val target = BigInt(1) << 32
    val src = new HotKeySource[IO]:
      def read = HotKeySource.reading(
        IO(Right(HotKeySource.Read.Found(candidate, p.vrfRead, IO.unit)))
      )
      def persist(key: Sum6KesSigning.SigningKey) =
        IO.pure(Persisted.Written(WriteProtocol.Exchanged))
    for
      seen <- Ref.of[IO, Vector[ForgeEvent]](Vector.empty)
      keys <- HotKeys.create[IO](p.creds, Some(src), wideWindow, e => seen.update(_ :+ e))
      result <- Forger.scoped(keys.reload(target, Some(BigInt(0)), IO.pure(HotKeys.From.Slot(0))))
      later <- Forger.scoped(keys.locked(_ => IO.unit))
      events <- seen.get
    yield
      assertEquals(
        result,
        Left(
          xyz.kd5ujc.scarab.node.Fatal.Internal(
            ForgeError.KesEvolution(Sum6KesSigning.Failure.PeriodOutOfRange(target))
          )
        )
      )
      assertEquals(
        later.left.toOption,
        result.left.toOption,
        "the reused key remains terminal after failed evolution"
      )
      assertEquals(events, Vector.empty, "failed evolution emits no reload success")
  }

  test("a defect in the read of the key file or its stage leaves both files, and is the answer") {
    withDir { f =>
      IO {
        f.install(hotFor(TestLedger.key(), 5, 0, 0))
        val evolved = f.onDisk
        evolved.evolveTo(9)
        assertEquals(KesFiles.stage(f.kes, evolved), Right(()))
        val key = Files.readAllBytes(f.kes).toVector
        val stage = Files.readAllBytes(f.next).toVector
        val defect = ForgeError.KesKey(
          f.next.toString,
          Sum6KesSigning.Failure.Sha512Unavailable(
            new java.security.NoSuchAlgorithmException("no SHA-512 here")
          )
        )
        def stageDefect(path: Path) =
          if path == f.next then Left(defect) else KeyFiles.kesSigningKey(path)
        assertEquals(
          recoveredWith(f, new Renaming {}, stageDefect).map(_.period),
          Left(defect),
          "a defect in the stage's read"
        )
        assertEquals(
          recoveredWith(f, new Renaming {}, _ => Left(defect)).map(_.period),
          Left(defect),
          "a defect in both reads, as a JDK without SHA-512 gives"
        )
        assertEquals(Files.readAllBytes(f.kes).toVector, key, "the key file is as it was")
        assertEquals(Files.readAllBytes(f.next).toVector, stage, "the stage is as it was")
        // once the reads are judged, the replacement completes as before
        assertEquals(recovered(f).map(_.period), Right(9))
        assert(!Files.exists(f.next))
      }
    }
  }

  test("the keys read for a recovery are forgotten, but for the one that is its answer") {
    withDir { f =>
      IO {
        f.install(hotFor(TestLedger.key(), 5, 0, 0))
        val evolved = f.onDisk
        evolved.evolveTo(9)
        assertEquals(KesFiles.stage(f.kes, evolved), Right(()))
        val reads = ArrayBuffer.empty[Sum6KesSigning.SigningKey]
        def recorded(path: Path) = KeyFiles.kesSigningKey(path).map { key =>
          reads += key
          key
        }
        val refused = new Renaming:
          override def forceDirectoryBeforeErase(channel: FileChannel): Unit =
            throw new IOException("injected directory sync refusal")
        assert(recoveredWith(f, refused, recorded).isLeft)
        assert(reads.nonEmpty && reads.forall(_.isForgotten), "a key was kept after a failure")
        reads.clear()
        val broken = new IllegalStateException("a stage read that threw")
        def throwing(path: Path) = if path == f.kes then recorded(path) else throw broken
        assertEquals(
          intercept[IllegalStateException](recoveredWith(f, new Renaming {}, throwing)),
          broken
        )
        assert(reads.nonEmpty && reads.forall(_.isForgotten), "a key was kept after a throw")
        reads.clear()
        val answer = rightOrFail(recoveredWith(f, new Renaming {}, recorded))
        assertEquals(answer.period, 9)
        assertEquals(reads.filterNot(_.isForgotten).toVector, Vector(answer))
      }
    }
  }

  test("a stage that is not UTF-8 beside a valid key is destroyed, and the key is read") {
    withDir { f =>
      IO {
        f.install(hotFor(TestLedger.key(), 5, 0, 0))
        Files.write(f.next, Array[Byte](0x7b, 0xff.toByte, 0x7d))
        assertEquals(recovered(f).map(_.period), Right(0))
        assert(!Files.exists(f.next), "the stage that is no key file is gone")
      }
    }
  }

  test("a key file whose erasure was cut short, no longer UTF-8, is replaced by its valid stage") {
    withDir { f =>
      IO {
        f.install(hotFor(TestLedger.key(), 5, 0, 0))
        val evolved = f.onDisk
        evolved.evolveTo(9)
        assertEquals(KesFiles.stage(f.kes, evolved), Right(()))
        Files.write(f.kes, Array[Byte](0, 0xc3.toByte, 0x28))
        assertEquals(recovered(f).map(_.period), Right(9))
        assert(!Files.exists(f.next))
        assertEquals(f.onDisk.period, 9)
      }
    }
  }

  test("a stage that cannot be read leaves both files, and the read's failure is the answer") {
    withDir { f =>
      IO {
        f.install(hotFor(TestLedger.key(), 5, 0, 0))
        val key = Files.readAllBytes(f.kes).toVector
        // a directory where the stage would be: its read fails (EISDIR) for every user, root too
        Files.createDirectory(f.next)
        recovered(f) match
          case Left(ForgeError.KeyFile(_, ForgeKeyProblem.Io(_: IOException))) => ()
          case other => fail(s"expected the stage read's I/O failure, found $other")
        assertEquals(Files.readAllBytes(f.kes).toVector, key, "the key file is as it was")
        assert(Files.isDirectory(f.next), "the stage is as it was")
      }
    }
  }
