// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import cats.effect.{Deferred, IO, Ref, Resource}
import cats.mtl.{Handle, Raise, Stateful}
import cats.syntax.all.*
import fs2.Stream
import java.io.IOException
import java.nio.file.{Files, Path}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.{FollowerEvent, VolatileChain}
import xyz.kd5ujc.scarab.consensus.state.MirrorState
import xyz.kd5ujc.scarab.ledger.{
  Address,
  Block,
  Datum,
  Header,
  NodeError,
  StorageError,
  TxIn,
  TxOut,
  Value
}
import xyz.kd5ujc.scarab.ledger.state.{SlotNo, WithOrigin}
import xyz.kd5ujc.scarab.node.assertions.Assertions
import xyz.kd5ujc.scarab.node.log.NodeEvent
import xyz.kd5ujc.scarab.node.read.ChainRead.given
import xyz.kd5ujc.scarab.plutus.PlutusBackend
import xyz.kd5ujc.scarab.protocol.Era
import xyz.kd5ujc.scarab.storage.{MemoryUtxoStore, UtxoPinnedReadView, UtxoStore}

/** [[StateDump.Dumper]] decides an epoch boundary or a slot target from the state a block was
  * applied to and the state it produced, over the captured `devnet.py up-eras` chain
  * (`fixtures/eras`): a Byron epoch, then one Shelley-based epoch per protocol step.
  */
class StateDumpBoundarySuite extends xyz.kd5ujc.scarab.network.FailsOnUncaught:
  private val fixtures = Path.of("fixtures/eras")

  private val setup: NodeSetup =
    NodeSetup
      .fromDirectory(ReferenceBuild.Default)(fixtures.resolve("genesis"))
      .fold(e => fail(e.message), identity)

  private val headers: Vector[(Header, Bytes)] =
    Files
      .readAllLines(fixtures.resolve("blocks.hex"))
      .asScala
      .toVector
      .filter(_.nonEmpty)
      .map { line =>
        val raw = Bytes.fromHex(line).fold(e => fail(e.message), identity)
        Block
          .decode(raw, setup.geometry.byron.epochSlots)
          .fold(e => fail(e.message), b => b.header -> raw)
      }

  /** Each block with the state it was applied to and the state it produced, until the first block
    * that takes a Shelley-based state into a later epoch.
    */
  private lazy val steps: Vector[(Header, MirrorState, MirrorState)] =
    val all = headers.iterator
      .scanLeft(Option.empty[(Header, MirrorState, MirrorState)] -> setup.mirrorStart) {
        case ((_, state), (header, raw)) =>
          val next =
            MirrorSteps.block(setup, state, header, raw).fold(e => fail(e.toString), identity)
          Some((header, state, next)) -> next
      }
      .flatMap(_._1)
    val (before, rest) = all.span((_, a, b) => a.era == Era.Byron || a.ledgerEpoch == b.ledgerEpoch)
    before.toVector ++ rest.take(2).toVector

  private def digests(dir: Path): Vector[String] =
    Files
      .list(dir)
      .iterator
      .asScala
      .map(_.getFileName.toString)
      .filter(_.endsWith(".json"))
      .toVector

  private def after(
      dumper: StateDump.Dumper[IO, MirrorState],
      step: (Header, MirrorState, MirrorState)
  ) =
    Handle
      .allow[StorageError](
        dumper.afterBlock(step._1, step._2, step._3).map(_.asRight[StorageError])
      )
      .rescue(e => IO.pure(Left(e)))
      .map(_.fold(e => fail(e.toString), identity))

  test("a replacement of a rolled-back boundary block is a boundary; the end of Byron is not") {
    val handover = steps.indexWhere((_, a, b) => a.era == Era.Byron && b.era != Era.Byron)
    val boundary = steps.length - 2
    assert(handover >= 0 && handover < boundary, s"handover $handover, boundary $boundary")
    val (header, before, state) = steps(boundary)
    val shelley = header match
      case h: Header.Shelley => h
      case other             => fail(s"not a Shelley header: $other")
    val replacement = shelley.copy(hash = Bytes.wrap(Array.fill(32)(0x5a.toByte)))
    val dir = Files.createTempDirectory("state-dump-suite")
    val removed = IO.blocking {
      Files.list(dir).iterator.asScala.foreach(Files.delete)
      Files.delete(dir)
    }
    (for
      dumper <- StateDump.Dumper.create[IO, MirrorState](
        dir,
        StateDump.Targets.EpochBoundaries(1),
        None,
        _ => IO.unit
      )
      _ <- steps.take(boundary).traverse_(after(dumper, _))
      atHandover <- IO.blocking(digests(dir))
      _ <- after(dumper, steps(boundary))
      _ <- after(dumper, (replacement, before, state))
      atBoundary <- IO.blocking(digests(dir))
      _ <- after(dumper, steps(boundary + 1))
      atEnd <- IO.blocking(digests(dir))
    yield
      assertEquals(atHandover, Vector.empty, "no digest up to the block before the boundary")
      assertEquals(
        atBoundary.sorted,
        Vector(shelley, replacement)
          .map(h => f"${h.slot.toLong}%012d-${h.hash.hex}.json")
          .sorted,
        "one digest of the boundary block and one of its replacement"
      )
      assertEquals(atEnd.sorted, atBoundary.sorted, "a later block of the epoch is not a boundary")
    ).guarantee(removed)
  }

  /** A Shelley-based block after the handover that is not the last of [[steps]], and a slot target
    * above the tip of the state it was applied to and at or below its own slot.
    */
  private lazy val slotTarget: (Int, Header.Shelley, BigInt) =
    val handover = steps.indexWhere((_, a, b) => a.era == Era.Byron && b.era != Era.Byron)
    val at = handover + 2
    assert(handover >= 0 && at < steps.length - 1, s"handover $handover, steps ${steps.length}")
    val (header, before, state) = steps(at)
    val shelley = header match
      case h: Header.Shelley => h
      case other             => fail(s"not a Shelley header: $other")
    val below = before.tipSlot match
      case WithOrigin.At(slot) => slot.toBigInt
      case WithOrigin.Origin   => fail("the state before the block is at the origin")
    assert(below < shelley.slot, s"tip $below before block slot ${shelley.slot}")
    assertEquals(state.tipSlot, WithOrigin.At(SlotNo.fromUnsigned(shelley.slot.toLong)))
    (at, shelley, below + 1)

  private def name(h: Header.Shelley): String = f"${h.slot.toLong}%012d-${h.hash.hex}.json"

  private def slotRun(
      run: StateDump.Dumper[IO, MirrorState] => IO[Unit]
  ): IO[(Vector[String], List[NodeEvent])] =
    val (_, _, target) = slotTarget
    val dir = Files.createTempDirectory("state-dump-slots")
    val removed = IO.blocking {
      Files.list(dir).iterator.asScala.foreach(Files.delete)
      Files.delete(dir)
    }
    (for
      events <- Ref.of[IO, List[NodeEvent]](Nil)
      dumper <- StateDump.Dumper.create[IO, MirrorState](
        dir,
        StateDump.Targets.Slots(List(target)),
        None,
        e => events.update(e :: _)
      )
      _ <- run(dumper)
      written <- IO.blocking(digests(dir))
      seen <- events.get
    yield (written.sorted, seen.reverse.collect { case r: NodeEvent.StateDumpRefused => r }))
      .guarantee(removed)

  test("a replacement of a rolled-back block that met a slot target gets one digest") {
    val (at, shelley, _) = slotTarget
    val (_, before, state) = steps(at)
    val replacement = shelley.copy(hash = Bytes.wrap(Array.fill(32)(0x5a.toByte)))
    slotRun { dumper =>
      steps.take(at + 1).traverse_(after(dumper, _)) *>
        after(dumper, (replacement, before, state)) *>
        after(dumper, steps(at + 1))
    }.map { (written, refused) =>
      assertEquals(refused, Nil, "no projection refused")
      assertEquals(
        written,
        Vector(name(shelley), name(replacement)).sorted,
        "one digest of the block that met the target and one of its replacement"
      )
    }
  }

  test("a digest is named in ASCII digits under fa-IR and ar-EG") {
    val (_, shelley, _) = slotTarget
    // the slot in twelve ASCII digits, written without a formatter (`Long.toString` is ASCII)
    val slot = shelley.slot.toLong.toString
    val expected = Vector(s"${"0" * (12 - slot.length)}$slot-${shelley.hash.hex}.json")
    List("fa-IR", "ar-EG").traverse_ { tag =>
      xyz.kd5ujc.scarab.storage.StorageTestKit
        .underLocale(java.util.Locale.forLanguageTag(tag))
        .surround(slotRun(dumper => steps.traverse_(after(dumper, _))))
        .map { (written, refused) =>
          assertEquals(refused, Nil, s"no projection refused under $tag")
          assertEquals(written, expected, s"one digest, named in ASCII digits, under $tag")
        }
    }
  }

  test("a slot target met with no rollback gets exactly one digest") {
    val (_, shelley, _) = slotTarget
    slotRun(dumper => steps.traverse_(after(dumper, _))).map { (written, refused) =>
      assertEquals(refused, Nil, "no projection refused")
      assertEquals(written, Vector(name(shelley)), "one digest, of the block that met the target")
    }
  }

  /** A [[UtxoStore]] double delegating to an in-memory store except for `scan`. */
  private def storeWithScan(
      onScan: Raise[IO, StorageError] ?=> IO[Nothing]
  ): IO[UtxoStore[IO]] =
    MemoryUtxoStore[IO].map { base =>
      new UtxoStore[IO]:
        def read(keys: Iterable[TxIn])(using Raise[IO, StorageError]) = base.read(keys)
        def stamp(using Raise[IO, StorageError]) = base.stamp
        def all(using Raise[IO, StorageError]) = base.all
        def select(keep: TxOut => Boolean)(using Raise[IO, StorageError]) = base.select(keep)
        def selectAddresses(addresses: Set[Bytes])(using Raise[IO, StorageError]) =
          base.selectAddresses(addresses)
        def write(changes: Iterable[(TxIn, Option[TxOut])], stamp: Long)(using
            Raise[IO, StorageError]
        ) = base.write(changes, stamp)
        def flushed(using Raise[IO, StorageError]) = base.flushed
        def readView: Resource[IO, Either[StorageError, UtxoPinnedReadView[IO]]] = base.readView
        def scan[A](zero: A)(step: (A, TxIn, TxOut) => A)(using Raise[IO, StorageError]): IO[A] =
          onScan
        def entries(using Raise[IO, StorageError]): Stream[IO, (TxIn, TxOut)] = base.entries
        def size(using Raise[IO, StorageError]) = base.size
        def checkpoint(dir: fs2.io.file.Path)(using Raise[IO, StorageError]) = base.checkpoint(dir)
        def verifyCheckpoint(dir: fs2.io.file.Path)(using Raise[IO, StorageError]) =
          base.verifyCheckpoint(dir)
        def restore(dir: fs2.io.file.Path)(using Raise[IO, StorageError]) = base.restore(dir)
        def reset(using Raise[IO, StorageError]) = base.reset
        def memory(using Raise[IO, StorageError]) = base.memory
    }

  test(
    "an unwritable --dump-state path adopts the valid block with no NoVerdict across all builds (#1158)"
  ) {
    val (at, targetHeader, targetSlot) = slotTarget
    val prefixCount = at + 2
    val prefix = headers.take(prefixCount)
    val lastHeader = prefix.last._1
    ReferenceBuild.values.toList.traverse_ { build =>
      val buildSetup =
        EveryBuildGenesis
          .setup(build)(fixtures.resolve("genesis"))
          .fold(e => fail(e.message), identity)
      val notADir = Files.createTempFile(s"state-dump-unwritable-$build", ".file")
      val removed = IO.blocking(Files.deleteIfExists(notADir)).void
      given Assertions[IO] = Assertions.noop[IO]
      (for
        delivered <- prefix.traverse((h, raw) =>
          BlockPool.Delivered
            .checked(h, raw, BlockPool.Matched.unrevealed, build)
            .fold(e => IO(fail(e.message)), IO.pure)
        )
        chainRef <- Ref.of[IO, VolatileChain[MirrorState]](
          VolatileChain.genesis(
            buildSetup.chainStoreK.blocks,
            buildSetup.mirrorStart,
            buildSetup.origin
          )
        )
        given Stateful[IO, VolatileChain[MirrorState]] = RefStateful(chainRef)
        nodeEvents <- Ref.of[IO, Vector[NodeEvent]](Vector.empty)
        followerEvents <- Ref.of[IO, Vector[FollowerEvent]](Vector.empty)
        fatals <- Ref.of[IO, Vector[Fatal]](Vector.empty)
        reachedTip <- Deferred[IO, Unit]
        dumper <- StateDump.Dumper.create[IO, MirrorState](
          notADir,
          StateDump.Targets.Slots(List(targetSlot)),
          None,
          e => nodeEvents.update(_ :+ e)
        )
        rules = MirrorRules[IO](
          buildSetup.praos,
          buildSetup.globals,
          buildSetup.byronRules,
          buildSetup.handOver,
          buildSetup.byronHistory,
          PlutusBackend.default,
          afterBlock = Some((h, b, s) => dumper.afterBlock(h, b, s))
        )
        follower <- Follower.create[IO, MirrorState](
          rules,
          event =>
            followerEvents.update(_ :+ event) *>
              (event match
                case FollowerEvent.Extended(ref, _, _, _) if ref.hash == lastHeader.hash =>
                  reachedTip.complete(()).void
                case _ => IO.unit),
          buildSetup.geometry,
          epochOf = Some((s, slot) => s.geometry(buildSetup.geometry).epochOf(slot))
        )
        pool <- BlockPool.create[IO](
          BlockPool.FetchPolicy(),
          BlockPool.AttributionPolicy(),
          build
        )
        _ <- follower.installInvalidBlocks(pool.invalidBlocks)
        work <- SelectionWork.create[IO](IO.unit)
        given BlockSelection.Before[IO] = BlockSelection.Before.noop[IO]
        _ <- Handle
          .allow[NodeError] {
            follower
              .blockSelection(pool, work, f => fatals.update(_ :+ f), buildSetup.origin)
              .use { _ =>
                pool.session.use { sender =>
                  sender.claim(delivered.map(_.header.hash)) *>
                    sender.fillDelivered(delivered) *>
                    pool.admissions.reprocess *>
                    reachedTip.get.timeoutTo(
                      15.seconds,
                      IO(fail(s"tip did not reach ${lastHeader.point} under $build"))
                    )
                }
              }
          }
          .rescue(e => IO(fail(s"unexpected node error under $build: ${e.message}")))
        tip <- chainRef.get.map(_.tip)
        withheld <- pool.noVerdictBlocks.hashes
        seenNode <- nodeEvents.get
        seenFollower <- followerEvents.get
        seenFatals <- fatals.get
      yield
        assertEquals(tip, lastHeader.point, s"valid blocks adopted past failing dump under $build")
        assertEquals(withheld, Set.empty[Bytes], s"no block withheld under $build")
        assertEquals(
          seenFollower.collect { case e: FollowerEvent.NoVerdict => e },
          Vector.empty,
          s"no FollowerEvent.NoVerdict emitted under $build"
        )
        assertEquals(seenFatals, Vector.empty, s"no fatal reported under $build")
        assertEquals(
          seenNode.collect { case d: NodeEvent.StateDumped => d },
          Vector.empty,
          s"no StateDumped emitted on failed write under $build"
        )
        val notWritten = seenNode.collect { case n: NodeEvent.StateDumpNotWritten => n }
        assertEquals(notWritten.size, 1, s"one StateDumpNotWritten emitted under $build")
        notWritten.head match
          case NodeEvent.StateDumpNotWritten(slot, hash, _, StateDump.Failure.Write(file, _)) =>
            assertEquals(slot, targetHeader.slot)
            assertEquals(hash, targetHeader.hash)
            assertEquals(file, notADir.resolve(name(targetHeader)))
          case other =>
            fail(s"expected StateDump.Failure.Write under $build, got $other")
      ).guarantee(removed)
    }
  }

  test(
    "an unwritable --dump-state-full target logs StateDumpNotWritten and re-entry completes both files"
  ) {
    val (at, shelley, target) = slotTarget
    val dir = Files.createTempDirectory("state-dump-full-fail")
    val jsonPath = dir.resolve(name(shelley))
    val fullPath = dir.resolve(name(shelley).stripSuffix(".json") + ".full")
    val removed = IO.blocking {
      Files.list(dir).iterator.asScala.foreach(Files.delete)
      Files.delete(dir)
    }
    (for
      _ <- IO.blocking(Files.createDirectory(fullPath))
      events <- Ref.of[IO, Vector[NodeEvent]](Vector.empty)
      dumper <- StateDump.Dumper.create[IO, MirrorState](
        dir,
        StateDump.Targets.Slots(List(target)),
        None,
        e => events.update(_ :+ e),
        full = true
      )
      _ <- after(dumper, steps(at))
      afterFail <- events.get
      dirEntriesAfterFail <- IO.blocking(
        Files.list(dir).iterator.asScala.map(_.getFileName.toString).toVector.sorted
      )
      stillObstructed <- IO.blocking(Files.isDirectory(fullPath))
      _ <- IO.blocking(Files.delete(fullPath))
      _ <- after(dumper, steps(at))
      afterRetry <- events.get
      jsonParsed <- IO.blocking(io.circe.parser.parse(Files.readString(jsonPath)))
      fullParsed <- IO.blocking(io.circe.parser.parse(Files.readString(fullPath)))
      // a third call sees both outputs already present and does nothing
      _ <- after(dumper, steps(at))
      afterThird <- events.get
    yield
      assert(stillObstructed, "pre-existing obstruction at .full survives failed write")
      assertEquals(
        dirEntriesAfterFail,
        Vector(jsonPath.getFileName.toString, fullPath.getFileName.toString).sorted,
        "no leftover temporary file after failed .full write"
      )
      assertEquals(afterFail.collect { case d: NodeEvent.StateDumped => d }, Vector.empty)
      val notWritten = afterFail.collect { case n: NodeEvent.StateDumpNotWritten => n }
      assertEquals(notWritten.size, 1)
      notWritten.head match
        case NodeEvent.StateDumpNotWritten(slot, hash, _, StateDump.Failure.Write(file, _)) =>
          assertEquals(slot, shelley.slot)
          assertEquals(hash, shelley.hash)
          assertEquals(file, fullPath)
        case other => fail(s"expected Failure.Write for full file, got $other")
      assertEquals(
        afterRetry.collect { case d: NodeEvent.StateDumped => d }.size,
        1,
        "re-entry after clearing obstruction completes and logs StateDumped"
      )
      assert(jsonParsed.isRight, s"digest JSON parses: $jsonParsed")
      assert(fullParsed.isRight, s"full projection JSON parses: $fullParsed")
      assertEquals(afterThird, afterRetry, "completed outputs are skipped on subsequent call")
    ).guarantee(removed)
  }

  test(
    "an existing directory at the digest path or legacy .tmp name survives and emits a warning"
  ) {
    val (at, shelley, target) = slotTarget
    val dir = Files.createTempDirectory("state-dump-obstruction")
    val jsonPath = dir.resolve(name(shelley))
    val legacyTmpPath = dir.resolve(name(shelley) + ".tmp")
    val removed = IO.blocking {
      Files.list(dir).iterator.asScala.foreach(Files.delete)
      Files.delete(dir)
    }
    (for
      _ <- IO.blocking(Files.createDirectory(jsonPath))
      _ <- IO.blocking(Files.createDirectory(legacyTmpPath))
      events <- Ref.of[IO, Vector[NodeEvent]](Vector.empty)
      dumper <- StateDump.Dumper.create[IO, MirrorState](
        dir,
        StateDump.Targets.Slots(List(target)),
        None,
        e => events.update(_ :+ e)
      )
      _ <- after(dumper, steps(at))
      seen <- events.get
      jsonStillDir <- IO.blocking(Files.isDirectory(jsonPath))
      legacyTmpStillDir <- IO.blocking(Files.isDirectory(legacyTmpPath))
      entries <- IO.blocking(
        Files.list(dir).iterator.asScala.map(_.getFileName.toString).toVector.sorted
      )
    yield
      assert(jsonStillDir, "directory at digest target path survives")
      assert(legacyTmpStillDir, "pre-existing directory at legacy .tmp name survives")
      assertEquals(
        entries,
        Vector(jsonPath.getFileName.toString, legacyTmpPath.getFileName.toString).sorted,
        "no leftover temporary file"
      )
      assertEquals(seen.collect { case d: NodeEvent.StateDumped => d }, Vector.empty)
      val notWritten = seen.collect { case n: NodeEvent.StateDumpNotWritten => n }
      assertEquals(notWritten.size, 1)
      notWritten.head match
        case NodeEvent.StateDumpNotWritten(slot, hash, _, StateDump.Failure.Write(file, _)) =>
          assertEquals(slot, shelley.slot)
          assertEquals(hash, shelley.hash)
          assertEquals(file, jsonPath)
        case other => fail(s"expected Failure.Write for obstructed digest path, got $other")
    ).guarantee(removed)
  }

  test("a diagnostic exception inside UtxoStore.scan callback is isolated even under guardE") {
    val (at, shelley, target) = slotTarget
    val dir = Files.createTempDirectory("state-dump-scan-callback-defect")
    val removed = IO.blocking(Files.deleteIfExists(dir)).void
    // Mimic RocksUtxoStore.guardE: any exception escaping `step` becomes StorageError.Io.
    val brokenOut = TxOut(
      Bytes.empty,
      null.asInstanceOf[Address],
      Value(BigInt(0), Map.empty),
      Datum.NoDatum,
      None,
      0
    )
    val guardedStore: IO[UtxoStore[IO]] = MemoryUtxoStore[IO].map { base =>
      new UtxoStore[IO]:
        def read(keys: Iterable[TxIn])(using Raise[IO, StorageError]) = base.read(keys)
        def stamp(using Raise[IO, StorageError]) = base.stamp
        def all(using Raise[IO, StorageError]) = base.all
        def select(keep: TxOut => Boolean)(using Raise[IO, StorageError]) = base.select(keep)
        def selectAddresses(addresses: Set[Bytes])(using Raise[IO, StorageError]) =
          base.selectAddresses(addresses)
        def write(changes: Iterable[(TxIn, Option[TxOut])], stamp: Long)(using
            Raise[IO, StorageError]
        ) = base.write(changes, stamp)
        def flushed(using Raise[IO, StorageError]) = base.flushed
        def readView: Resource[IO, Either[StorageError, UtxoPinnedReadView[IO]]] = base.readView
        def scan[A](zero: A)(step: (A, TxIn, TxOut) => A)(using Raise[IO, StorageError]): IO[A] =
          IO.delay(step(zero, TxIn(Bytes.empty, BigInt(0)), brokenOut)).attempt.flatMap {
            case Right(a) => IO.pure(a)
            case Left(e)  => Raise[IO, StorageError].raise(StorageError.Io("utxo scan", e))
          }
        def entries(using Raise[IO, StorageError]): Stream[IO, (TxIn, TxOut)] = base.entries
        def size(using Raise[IO, StorageError]) = base.size
        def checkpoint(dir: fs2.io.file.Path)(using Raise[IO, StorageError]) = base.checkpoint(dir)
        def verifyCheckpoint(dir: fs2.io.file.Path)(using Raise[IO, StorageError]) =
          base.verifyCheckpoint(dir)
        def restore(dir: fs2.io.file.Path)(using Raise[IO, StorageError]) = base.restore(dir)
        def reset(using Raise[IO, StorageError]) = base.reset
        def memory(using Raise[IO, StorageError]) = base.memory
    }
    (for
      store <- guardedStore
      events <- Ref.of[IO, Vector[NodeEvent]](Vector.empty)
      dumper <- StateDump.Dumper.create[IO, MirrorState](
        dir,
        StateDump.Targets.Slots(List(target)),
        Some(store),
        e => events.update(_ :+ e)
      )
      _ <- after(dumper, steps(at))
      seen <- events.get
    yield
      val notWritten = seen.collect { case n: NodeEvent.StateDumpNotWritten => n }
      assertEquals(notWritten.size, 1)
      notWritten.head match
        case NodeEvent.StateDumpNotWritten(slot, hash, _, StateDump.Failure.Dumper(_)) =>
          assertEquals(slot, shelley.slot)
          assertEquals(hash, shelley.hash)
        case other => fail(s"expected Failure.Dumper, got $other")
    ).guarantee(removed)
  }

  test(
    "a non-IOException defect in the dumper logs StateDumpNotWritten.Dumper and does not throw"
  ) {
    val (at, shelley, target) = slotTarget
    val dir = Files.createTempDirectory("state-dump-defect")
    val removed = IO.blocking(Files.deleteIfExists(dir)).void
    val boom = new IllegalStateException("injected dumper defect")
    (for
      store <- storeWithScan(IO.raiseError(boom))
      events <- Ref.of[IO, Vector[NodeEvent]](Vector.empty)
      dumper <- StateDump.Dumper.create[IO, MirrorState](
        dir,
        StateDump.Targets.Slots(List(target)),
        Some(store),
        e => events.update(_ :+ e)
      )
      _ <- after(dumper, steps(at))
      seen <- events.get
    yield
      val notWritten = seen.collect { case n: NodeEvent.StateDumpNotWritten => n }
      assertEquals(notWritten.size, 1)
      notWritten.head match
        case NodeEvent.StateDumpNotWritten(slot, hash, _, StateDump.Failure.Dumper(cause)) =>
          assertEquals(slot, shelley.slot)
          assertEquals(hash, shelley.hash)
          assertEquals(cause, boom)
        case other => fail(s"expected Failure.Dumper, got $other")
    ).guarantee(removed)
  }

  test("a StorageError from the backing UtxoStore still raises through Raise[F, StorageError]") {
    val (at, _, target) = slotTarget
    val dir = Files.createTempDirectory("state-dump-storage-error")
    val removed = IO.blocking(Files.deleteIfExists(dir)).void
    val storageFailure: StorageError =
      StorageError.Io("utxo", new IOException("injected store failure"))
    (for
      store <- storeWithScan(Raise[IO, StorageError].raise(storageFailure))
      events <- Ref.of[IO, Vector[NodeEvent]](Vector.empty)
      dumper <- StateDump.Dumper.create[IO, MirrorState](
        dir,
        StateDump.Targets.Slots(List(target)),
        Some(store),
        e => events.update(_ :+ e)
      )
      outcome <- Handle
        .allow[StorageError](
          dumper.afterBlock(steps(at)._1, steps(at)._2, steps(at)._3).as(Right(()))
        )
        .rescue(e => IO.pure(Left(e)))
      seen <- events.get
    yield
      assertEquals(outcome, Left(storageFailure))
      assertEquals(seen, Vector.empty)
    ).guarantee(removed)
  }
