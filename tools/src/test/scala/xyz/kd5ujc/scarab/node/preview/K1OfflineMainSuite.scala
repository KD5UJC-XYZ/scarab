// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.preview

import java.nio.charset.StandardCharsets
import java.nio.file.{Files as JFiles, Path as JPath}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import cats.effect.{ExitCode, IO}
import cats.syntax.all.*
import fs2.io.file.Path as FsPath
import munit.CatsEffectSuite
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.BlockRef
import xyz.kd5ujc.scarab.ledger.{Block, Header, PlutusStats, PreparedBlockFixture, Unsigned}
import xyz.kd5ujc.scarab.node.NodeSetup
import xyz.kd5ujc.scarab.plutus.PlutusVm
import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import xyz.kd5ujc.scarab.storage.{FileImmutableStore, NetworkIdentityFile, PlutusVmDatabase}
import xyz.kd5ujc.scarab.storage.StorageTestKit.{ok, tempDir}

class K1OfflineMainSuite extends CatsEffectSuite:
  override def munitIOTimeout: Duration = 3.minutes

  test("genesis replay checks the first parent and every subsequent stored link") {
    val hash = Bytes.fromArray(Array.fill[Byte](32)(1))
    val first = PreparedBlockFixture.header.copy(blockNo = 0, slot = 0, prevHash = None)
    assert(K1OfflineMain.link(None, None, first).isRight)
    assert(K1OfflineMain.link(None, Some(hash), first) match {
      case Left(K1OfflineMain.Error.InitialParent(Some(_), None)) => true
      case _                                                      => false
    })
    assert(K1OfflineMain.link(None, None, first.copy(blockNo = 1)) match {
      case Left(K1OfflineMain.Error.BlockOrder(_, _)) => true
      case _                                          => false
    })
    val previous = BlockRef(0, hash, 0)
    val next = first.copy(blockNo = 1, slot = 1, prevHash = Some(hash))
    assert(K1OfflineMain.link(Some(previous), None, next).isRight)
    assert(K1OfflineMain.link(Some(previous), None, next.copy(prevHash = None)) match {
      case Left(K1OfflineMain.Error.Link(ReplayInputs.Error.PreviousHash(_, None))) => true
      case _                                                                        => false
    })
    assert(K1OfflineMain.link(Some(previous), None, next.copy(slot = 0)) match {
      case Left(K1OfflineMain.Error.Link(ReplayInputs.Error.SlotOrder(_, _))) => true
      case _                                                                  => false
    })
    assert(K1OfflineMain.link(Some(previous), None, next.copy(blockNo = 2)) match {
      case Left(K1OfflineMain.Error.Link(ReplayInputs.Error.BlockNumber(_, _))) => true
      case _                                                                    => false
    })
    // Mid-chain Byron boundary header carrying `prev.hash` in raw `prevHash` bytes but tagged as
    // genesis (`genesisTag = true`, so `header.predecessor == None`) must be refused.
    val genesisTaggedBoundary = Header.Byron(
      raw = Bytes(Vector.empty),
      hash = Bytes.fromArray(Array.fill[Byte](32)(2)),
      boundary = true,
      epoch = BigInt(1),
      slotInEpoch = BigInt(0),
      epochSlots = BigInt(21600),
      blockNo = BigInt(0),
      prevHash = Some(hash),
      blockSizeHint = Unsigned.wrapping[Unsigned.Width.W32](0),
      genesisTag = true
    )
    assert(K1OfflineMain.link(Some(previous), None, genesisTaggedBoundary) match {
      case Left(K1OfflineMain.Error.Link(ReplayInputs.Error.PreviousHash(exp, None))) =>
        exp == hash
      case _ => false
    })
    // Normal mid-chain Byron boundary header (genesisTag = false) with matching predecessor passes.
    assert(
      K1OfflineMain
        .link(Some(previous), None, genesisTaggedBoundary.copy(genesisTag = false))
        .isRight
    )
    // only a Byron main block shares the slot of the boundary block before it
    val boundary = BlockRef(1, hash, 0, boundary = true)
    val main = genesisTaggedBoundary.copy(
      boundary = false,
      epoch = BigInt(0),
      slotInEpoch = BigInt(1),
      blockNo = BigInt(1),
      genesisTag = false
    )
    assert(K1OfflineMain.link(Some(boundary), None, main).isRight)
    assert(K1OfflineMain.link(Some(boundary), None, next) match {
      case Left(K1OfflineMain.Error.Link(ReplayInputs.Error.SlotOrder(_, _))) => true
      case _                                                                  => false
    })
    assert(K1OfflineMain.link(Some(boundary), None, next.copy(slot = 2)).isRight)
  }

  test("observer totals must equal applied state counters including a nonzero initial baseline") {
    val initial = PlutusStats(10, 2, 45, 100)
    val applied = PlutusStats(12, 3, 52, 103)
    val observed = ReplayTrace.Counts(
      reachedTransactions = 3,
      evaluatedScripts = 7,
      failedTransactions = 1,
      failedScripts = 2
    )
    assert(K1OfflineMain.reconcile(initial, applied, observed).isRight)
    assert(K1OfflineMain.reconcile(initial, applied, observed.copy(reachedTransactions = 2)) match {
      case Left(K1OfflineMain.Error.ObservationCounters(_, _, _)) => true
      case _                                                      => false
    })
    assert(K1OfflineMain.reconcile(initial, applied, observed.copy(evaluatedScripts = 6)) match {
      case Left(K1OfflineMain.Error.ObservationCounters(_, _, _)) => true
      case _                                                      => false
    })
    assert(K1OfflineMain.reconcile(initial, applied, observed.copy(failedTransactions = 0)) match {
      case Left(K1OfflineMain.Error.ObservationCounters(_, _, _)) => true
      case _                                                      => false
    })
    assert(
      K1OfflineMain.reconcile(initial, applied, observed.copy(unavailableTransactions = 1)) match {
        case Left(K1OfflineMain.Error.ObservationCounters(_, _, _)) => true
        case _                                                      => false
      }
    )
    assert(K1OfflineMain.reconcile(initial, applied, observed.copy(collectionFailures = 1)) match {
      case Left(K1OfflineMain.Error.ObservationCounters(_, _, _)) => true
      case _                                                      => false
    })
  }

  test(
    "parseArgs defaults to scarab and accepts --plutus-vm before or after positional arguments"
  ) {
    val hash = "0" * 64
    val base = List("/db", "/genesis", "/index.jsonl", "/out", "10", "42", hash)
    assertEquals(K1OfflineMain.parseArgs(base).map(_.plutusVm), Right(PlutusVm.Scarab))
    assertEquals(
      K1OfflineMain.parseArgs(List("--plutus-vm", "scalus") ++ base).map(_.plutusVm),
      Right(PlutusVm.Scalus)
    )
    assertEquals(
      K1OfflineMain.parseArgs(base ++ List("--plutus-vm=scalus")).map(_.plutusVm),
      Right(PlutusVm.Scalus)
    )
    assert(K1OfflineMain.parseArgs(List("--plutus-vm", "unknown") ++ base) match {
      case Left(K1OfflineMain.Error.PlutusVmUnknown(_)) => true
      case _                                            => false
    })
    assertEquals(
      K1OfflineMain.parseArgs(List("--plutus-vm", "scalus", "--plutus-vm", "scarab") ++ base),
      Left(K1OfflineMain.Error.Arguments)
    )
  }

  test("replays retained preprod Byron-to-Shelley prefix from genesis on both scarab and scalus") {
    val preprodGenesis = JPath.of("fixtures/preprod/genesis")
    val setup = NodeSetup
      .fromDirectory(ReferenceBuild.Default)(preprodGenesis)
      .fold(e => fail(e.message), identity)
    val raws = JFiles
      .readAllLines(JPath.of("fixtures/preprod/blocks.hex"))
      .asScala
      .toVector
      .filter(_.nonEmpty)
      .map(l => Bytes.fromHex(l).fold(e => fail(e.message), identity))
    val decoded = raws.map(
      Block.decode(_, setup.geometry.byron.epochSlots).fold(e => fail(e.message), identity)
    )
    assert(decoded.head.header.isBoundary, "preprod fixture must start with Byron epoch 0 EBB")
    val last = decoded.last.header
    assert(!last.isBoundary, "preprod fixture must end in Shelley")

    def seedPreprodDb(db: FsPath): IO[Unit] =
      ok(NetworkIdentityFile.write[IO](db, setup.identity)) *>
        ok(
          FileImmutableStore.open[IO](db / "immutable").use { (store, _) =>
            decoded
              .zip(raws)
              .traverse_ { case (block, raw) =>
                val h = block.header
                store.append(BlockRef(h.slot, h.hash, h.blockNo, h.isBoundary), raw)
              } *> store.sync
          }
        )

    tempDir.use { root =>
      val dbScarab = root / "db-scarab"
      val dbScalus = root / "db-scalus"
      val outScarab = root / "out-scarab"
      val outScalus = root / "out-scalus"
      val indexFile = root.toNioPath.resolve("index.jsonl")
      val indexLine = s"""{"slot":${last.slot},"hash":"${last.hash.hex}"}""" + "\n"
      for
        _ <- IO.blocking(JFiles.write(indexFile, indexLine.getBytes(StandardCharsets.UTF_8)))
        _ <- seedPreprodDb(dbScarab)
        _ <- seedPreprodDb(dbScalus)
        codeScarab <- K1OfflineMain.run(
          List(
            "--plutus-vm",
            "scarab",
            dbScarab.toString,
            preprodGenesis.toString,
            indexFile.toString,
            outScarab.toString,
            decoded.size.toString,
            last.slot.toString,
            last.hash.hex
          )
        )
        _ = assertEquals(codeScarab, ExitCode.Success)
        codeScalus <- K1OfflineMain.run(
          List(
            "--plutus-vm",
            "scalus",
            dbScalus.toString,
            preprodGenesis.toString,
            indexFile.toString,
            outScalus.toString,
            decoded.size.toString,
            last.slot.toString,
            last.hash.hex
          )
        )
        _ = assertEquals(codeScalus, ExitCode.Success)
        // Scalus DB is marked; Scarab DB is unmarked
        scarabMarked <- ok(PlutusVmDatabase.isScalusMarked[IO](dbScarab.toNioPath))
        scalusMarked <- ok(PlutusVmDatabase.isScalusMarked[IO](dbScalus.toNioPath))
        _ = assert(!scarabMarked)
        _ = assert(scalusMarked)
        // Exported Shelley K1 projection dumps are byte-for-byte identical
        dumpScarab <- IO.blocking(
          JFiles.list(outScarab.toNioPath.resolve("dump")).iterator().asScala.toVector
        )
        dumpScalus <- IO.blocking(
          JFiles.list(outScalus.toNioPath.resolve("dump")).iterator().asScala.toVector
        )
        _ = assertEquals(dumpScarab.size, 1)
        _ = assertEquals(dumpScalus.size, 1)
        bytesScarab <- IO.blocking(JFiles.readAllBytes(dumpScarab.head))
        bytesScalus <- IO.blocking(JFiles.readAllBytes(dumpScalus.head))
        _ = assertEquals(Bytes.fromArray(bytesScarab), Bytes.fromArray(bytesScalus))

        // Wrong-network DB is refused before writing `.plutus-vm-scalus` or opening RocksDB
        wrongDb = root / "db-wrong-network"
        wrongOut = root / "out-wrong-network"
        wrongId = setup.identity.copy(magic = setup.identity.magic + 1L)
        _ <- ok(NetworkIdentityFile.write[IO](wrongDb, wrongId))
        _ <- ok(
          FileImmutableStore.open[IO](wrongDb / "immutable").use { (store, _) =>
            decoded
              .zip(raws)
              .traverse_ { case (block, raw) =>
                val h = block.header
                store.append(BlockRef(h.slot, h.hash, h.blockNo, h.isBoundary), raw)
              } *> store.sync
          }
        )
        wrongCode <- K1OfflineMain.run(
          List(
            "--plutus-vm",
            "scalus",
            wrongDb.toString,
            preprodGenesis.toString,
            indexFile.toString,
            wrongOut.toString,
            decoded.size.toString,
            last.slot.toString,
            last.hash.hex
          )
        )
        _ = assertEquals(wrongCode, ExitCode.Error)
        wrongMarked <- ok(PlutusVmDatabase.isScalusMarked[IO](wrongDb.toNioPath))
        _ = assert(
          !wrongMarked,
          "wrong-network refusal must not mark database with .plutus-vm-scalus"
        )

        // a staged database that holds a log of received blocks is refused before the startup reads
        // it, which would cut it at the first block the default build refuses
        usedDb = root / "db-received"
        usedOut = root / "out-received"
        log = (usedDb / "received" / "00000000.log").toNioPath
        logged = Vector.tabulate[Byte](64)(_.toByte)
        _ <- seedPreprodDb(usedDb)
        _ <- IO.blocking {
          JFiles.createDirectories(log.getParent)
          JFiles.write(log, logged.toArray)
        }
        usedCode <- K1OfflineMain.run(
          List(
            usedDb.toString,
            preprodGenesis.toString,
            indexFile.toString,
            usedOut.toString,
            decoded.size.toString,
            last.slot.toString,
            last.hash.hex
          )
        )
        held <- IO.blocking(JFiles.readAllBytes(log).toVector)
        _ = assertEquals(held, logged)
        _ = assertEquals(usedCode, ExitCode.Error)
        started <- IO.blocking(JFiles.exists((usedDb / "volatile").toNioPath))
        _ = assert(!started, "the startup must not have run")
      yield ()
    }
  }
