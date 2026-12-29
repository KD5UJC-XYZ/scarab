// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.preview

import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import xyz.kd5ujc.scarab.storage.haskell.state.ReferenceLayout
import cats.effect.{ExitCode, IO, IOApp, Ref}
import cats.mtl.{Ask, Handle, Raise}
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import fs2.io.file.Path as FsPath
import io.circe.Json
import io.circe.syntax.*
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.{Bytes, DomainError}
import xyz.kd5ujc.scarab.consensus.BlockRef
import xyz.kd5ujc.scarab.consensus.state.{ConsensusMirrorEnv, MirrorState}
import xyz.kd5ujc.scarab.ledger.{
  ConfigError,
  ConfigProblem,
  Header,
  NativeLibraryError,
  NativeLibraryProblem,
  NodeError,
  PlutusReleases,
  PlutusStats,
  StorageError
}
import xyz.kd5ujc.scarab.node.{
  MirrorRules,
  NodeSetup,
  ParallelPlutus,
  ReceivedBlockRecovery,
  VerificationCache
}
import xyz.kd5ujc.scarab.node.read.ChainRead.given
import xyz.kd5ujc.scarab.plutus.{PlutusBackend, PlutusVm, UnknownPlutusVm}
import xyz.kd5ujc.scarab.plutus.scalus.{
  NativeCryptoProblem,
  NativeCryptoReport,
  ScalusEvaluator,
  ScalusNativeCrypto,
  ScalusSupport
}
import xyz.kd5ujc.scarab.storage.*

/** Offline acceptance through the production startup replay, from genesis. The caller stages an
  * immutable prefix in a fresh private database, with archived inputs mounted read-only. No peer or
  * follower is constructed. Snapshot and checkpoint writes have the production policy (V5,
  * retention two). The endpoint/count are independently authenticated by the staging manifest.
  *
  * Arguments: [--plutus-vm scarab|scalus] scratch-db genesis-dir reference-index output-dir blocks
  * last-slot last-header-hash.
  */
object K1OfflineMain extends IOApp:
  enum Error extends DomainError:
    case Arguments
    case PlutusVmUnknown(cause: UnknownPlutusVm)
    case NotFresh(path: Path)
    case BlockOrder(expected: BigInt, actual: BigInt)
    case InitialParent(expected: Option[Bytes], actual: Option[Bytes])
    case NotShelley
    case Link(cause: ReplayInputs.Error)
    case ObservationCounters(
        initial: PlutusStats,
        actual: PlutusStats,
        observed: ReplayTrace.Counts
    )
    case ReferencePoint(slot: BigInt, expected: String, actual: String)
    case Endpoint(expectedBlocks: Long, actualBlocks: Long, slot: BigInt, hash: String)
    case MissingTargets(slots: Set[BigInt])
    case SnapshotEvents(events: Vector[StorageEvent])
    case Projection(cause: xyz.kd5ujc.scarab.ledger.state.MirrorError)

  private[preview] final case class Config(
      db: Path,
      genesis: Path,
      index: Path,
      out: Path,
      blocks: Long,
      slot: BigInt,
      hash: String,
      plutusVm: PlutusVm = PlutusVm.Default
  )

  private[preview] def parseArgs(args: List[String]): Either[Error, Config] =
    @annotation.tailrec
    def extract(
        rest: List[String],
        vm: Option[PlutusVm],
        positional: Vector[String]
    ): Either[Error, (PlutusVm, Vector[String])] = rest match
      case Nil => Right((vm.getOrElse(PlutusVm.Default), positional))
      case "--plutus-vm" :: value :: tail =>
        if vm.isDefined then Left(Error.Arguments)
        else
          PlutusVm.parse(value) match
            case Left(unknown) => Left(Error.PlutusVmUnknown(unknown))
            case Right(parsed) => extract(tail, Some(parsed), positional)
      case "--plutus-vm" :: Nil => Left(Error.Arguments)
      case flag :: tail if flag.startsWith("--plutus-vm=") =>
        if vm.isDefined then Left(Error.Arguments)
        else
          PlutusVm.parse(flag.drop("--plutus-vm=".length)) match
            case Left(unknown) => Left(Error.PlutusVmUnknown(unknown))
            case Right(parsed) => extract(tail, Some(parsed), positional)
      case other :: tail => extract(tail, vm, positional :+ other)

    extract(args, None, Vector.empty).flatMap {
      case (vm, Vector(db, genesis, index, out, blocks, slot, hash))
          if blocks.toLongOption
            .exists(_ > 0) && scala.util.Try(BigInt(slot)).toOption.exists(_ >= 0) &&
            hash.matches("[0-9a-f]{64}") =>
        Right(
          Config(
            Path.of(db),
            Path.of(genesis),
            Path.of(index),
            Path.of(out),
            blocks.toLong,
            BigInt(slot),
            hash,
            vm
          )
        )
      case _ => Left(Error.Arguments)
    }
  private final case class Progress(
      blocks: Long = 0,
      slot: BigInt = -1,
      hash: String = "",
      counts: ReplayTrace.Counts = ReplayTrace.Counts(),
      failed: Vector[String] = Vector.empty,
      exported: Set[BigInt] = Set.empty,
      last: Option[BlockRef] = None
  )

  private[preview] def link(
      previous: Option[BlockRef],
      origin: Option[Bytes],
      header: Header
  ): Either[Error, BlockRef] =
    previous match
      case None =>
        for
          _ <- Either.cond(header.blockNo == 0, (), Error.BlockOrder(0, header.blockNo))
          _ <- Either.cond(
            header.prevHash == origin && header.predecessor.isEmpty,
            (),
            Error.InitialParent(origin, header.prevHash)
          )
        yield BlockRef(header.slot, header.hash, header.blockNo, header.isBoundary)
      case Some(prev) =>
        // Byron epoch-boundary blocks after a main block repeat blockNo, and a Byron main block
        // immediately after its epoch-0/N boundary block shares the boundary block's slot
        // (`expectedNextBlockNo`, ouroboros-consensus 82ecba32 `Byron/Ledger/HeaderValidation.hs`).
        // After origin, the predecessor must be a block hash (`header.predecessor`), not a
        // genesis-tagged Byron boundary header (`Ouroboros/Consensus/HeaderValidation.hs:371-384`).
        val expectedBlockNo =
          if header.isBoundary && !prev.boundary then prev.blockNo else prev.blockNo + 1
        val slotOk =
          if prev.boundary && !header.isBoundary then header.slot >= prev.slot
          else header.slot > prev.slot
        for
          _ <- Either.cond(
            header.predecessor.contains(prev.hash),
            (),
            Error.Link(ReplayInputs.Error.PreviousHash(prev.hash, header.predecessor))
          )
          _ <- Either.cond(
            slotOk,
            (),
            Error.Link(ReplayInputs.Error.SlotOrder(prev.slot, header.slot))
          )
          _ <- Either.cond(
            header.blockNo == expectedBlockNo,
            (),
            Error.Link(ReplayInputs.Error.BlockNumber(expectedBlockNo, header.blockNo))
          )
        yield BlockRef(header.slot, header.hash, header.blockNo, header.isBoundary)

  private[preview] def reconcile(
      initial: PlutusStats,
      actual: PlutusStats,
      observed: ReplayTrace.Counts
  ): Either[Error, Unit] =
    Either.cond(
      observed.unavailableTransactions == 0 && observed.collectionFailures == 0 &&
        actual.scripts - initial.scripts == observed.evaluatedScripts &&
        actual.failed - initial.failed == observed.failedTransactions &&
        actual.succeeded - initial.succeeded + actual.failed - initial.failed == observed.reachedTransactions,
      (),
      Error.ObservationCounters(initial, actual, observed)
    )

  private def refuse[A](error: Error)(using Raise[IO, StorageError]): IO[A] =
    StorageError.Corrupt("offline K1 acceptance", error).raise[IO, A]

  private def guard[A](path: Path)(body: => A)(using Raise[IO, StorageError]): IO[A] =
    AtomicFile.guard[IO, A](path.toString)(body)

  private def runReplay(c: Config)(using Raise[IO, NodeError]): IO[Unit] =
    for
      release = PlutusReleases.of(ReferenceBuild.Default)
      _ <- c.plutusVm match
        case PlutusVm.Scarab => IO.unit
        case PlutusVm.Scalus =>
          ScalusSupport.eligibilityFor(release) match
            case ScalusSupport.Eligibility.Unsupported =>
              ConfigError(
                ConfigProblem.PlutusVmBuildUnsupported(
                  PlutusVm.Scalus,
                  ReferenceBuild.Default,
                  release
                )
              ).raise[IO, Unit]
            case _ => IO.unit
      verifiedCrypto <- c.plutusVm match
        case PlutusVm.Scarab => IO.pure(None)
        case PlutusVm.Scalus =>
          Handle
            .allow[NativeCryptoProblem](ScalusNativeCrypto.verify[IO])
            .rescue(problem =>
              NativeLibraryError(NativeLibraryProblem.PlutusCrypto(problem))
                .raise[IO, NativeCryptoReport]
            )
            .map(Some(_))
      resolvedDbFs <- DatabaseOwnership.resolve[IO](FsPath.fromNioPath(c.db))
      resolvedDb = resolvedDbFs.toNioPath
      // `received` among them: the startup reads that log as the default build and cuts it at the
      // first block that build refuses, so a log another build wrote would lose blocks; the staging
      // makes none
      checkDbFresh = Vector(
        resolvedDb.resolve("snapshots"),
        resolvedDb.resolve("utxo"),
        resolvedDb.resolve("volatile"),
        resolvedDb.resolve("received")
      ).traverse_(path =>
        guard(path)(Files.exists(path)).flatMap(exists =>
          refuse[Unit](Error.NotFresh(path)).whenA(exists)
        )
      )
      _ <- guard(c.out)(Files.exists(c.out)).flatMap(exists =>
        refuse[Unit](Error.NotFresh(c.out)).whenA(exists)
      )
      _ <- checkDbFresh
      loaded <- IO
        .delay(NodeSetup.fromDirectory(ReferenceBuild.Default)(c.genesis))
        .flatMap(_.fold(_.raise[IO, NodeSetup], IO.pure))
      targets <- guard(c.index)(Files.readAllLines(c.index).asScala.toVector)
        .flatMap(lines =>
          ReplayInputs
            .referenceTargets(lines)
            .fold(
              error => StorageError.Corrupt(c.index.toString, error).raise[IO, Map[BigInt, String]],
              IO.pure
            )
        )
        .map(_.filter((slot, _) => slot <= c.slot))
      _ <- guard(c.out)(Files.createDirectories(c.out))
      progress <- Ref.of[IO, Progress](Progress())
      storageFailures <- Ref.of[IO, Vector[StorageEvent]](Vector.empty)
      observations <- IO.delay(new ReplayObservations)
      started <- IO.monotonic
      given DatabaseOwnership.Locks[IO] <- DatabaseOwnership.Locks.make[IO]
      _ <- DatabaseOwnership.resource[IO](resolvedDbFs).use { _ =>
        checkDbFresh *>
          PlutusVmDatabase.admit[IO](resolvedDb, c.plutusVm) *>
          ChainStorage
            .preflight[IO](
              resolvedDbFs,
              Some(loaded.identity),
              confirmLegacy = false,
              byronEpochSlots = loaded.geometry.byron.epochSlots,
              referenceBuild = ReferenceBuild.Default
            )
            .flatMap(NetworkIdentityFile.admit[IO](resolvedDbFs, loaded.identity, _)) *>
          PlutusVmDatabase.mark[IO](resolvedDb, c.plutusVm) *>
          (
            RocksUtxoStore.resource[IO](FsPath.fromNioPath(resolvedDb.resolve("utxo/live"))),
            VerificationCache.resource[IO](loaded.layout)
          ).tupled.use { (store, cache) =>
            val setup = loaded.copy(praos = loaded.praos.copy(verdicts = cache))
            given Ask[IO, ConsensusMirrorEnv] = Ask.const(setup.mirrorEnv())
            given SnapshotFormat[IO, MirrorState] =
              SnapshotV10.format[IO](SnapshotCheck.Full, ReferenceLayout.Release11_1)
            val backing = new UtxoBacking[IO, MirrorState](
              store,
              FsPath.fromNioPath(resolvedDb.resolve("utxo/checkpoints"))
            )
            val after = (header: Header, _: MirrorState, state: MirrorState) =>
              (storage: Raise[IO, StorageError]) ?=>
                for
                  _ <- IO.delay(cache.noteEpochNonce(state.ledgerEpoch, state.protocol.epochNonce))
                  traces <- IO.delay(observations.drain())
                  previous <- progress.get
                  linked <- link(previous.last, setup.origin, header)
                    .fold(refuse[BlockRef], IO.pure)
                  counts = previous.counts.add(traces)
                  _ <- reconcile(setup.mirrorStart.plutus, state.plutus, counts)
                    .fold(refuse[Unit], IO.pure)
                  exported <- targets.get(header.slot).traverse { expected =>
                    for
                      _ <- refuse[Unit](
                        Error.ReferencePoint(header.slot, expected, header.hash.hex)
                      )
                        .unlessA(header.hash.hex == expected)
                      _ <- header match
                        case shelley: Header.Shelley =>
                          K1Projection
                            .write(shelley, state, store, c.out.resolve("dump"))
                            .flatMap(
                              _.fold(error => refuse[Path](Error.Projection(error)), IO.pure)
                            )
                            .void
                        case _ =>
                          refuse[Unit](Error.ReferencePoint(header.slot, expected, header.hash.hex))
                    yield header.slot
                  }
                  _ <- progress.set(
                    Progress(
                      previous.blocks + 1,
                      header.slot,
                      header.hash.hex,
                      counts,
                      previous.failed ++ traces.collect {
                        case t @ ReplayTrace
                              .Transaction(_, _, _, ReplayTrace.Outcome.Failed(_, _)) =>
                          t.id.hex
                      },
                      previous.exported ++ exported,
                      Some(linked)
                    )
                  )
                yield ()
            val events = new StorageEvents[IO]:
              def emit(event: StorageEvent): IO[Unit] =
                val retain = event match
                  case _: StorageEvent.SnapshotFailed | _: StorageEvent.SnapshotRefused |
                      _: StorageEvent.SnapshotSkipped =>
                    storageFailures.update(_ :+ event)
                  case _ => IO.unit
                retain *> IO.println(s"K1_STORAGE $event")
            ParallelPlutus.Workers
              .from(4)
              .fold(
                error => StorageError.Corrupt("Plutus worker count", error).raise[IO, Unit],
                workers =>
                  ParallelPlutus.create[IO](workers).flatMap { parallel =>
                    val maxHeap = Runtime.getRuntime.maxMemory()
                    val backend: PlutusBackend = c.plutusVm match
                      case PlutusVm.Scarab =>
                        PlutusReleases.backend(ReferenceBuild.Default, maxHeap)
                      case PlutusVm.Scalus =>
                        ScalusEvaluator.forHeap(maxHeap, PlutusReleases.of(ReferenceBuild.Default))
                    val rules = MirrorRules[IO](
                      setup.praos,
                      setup.globals,
                      setup.byronRules,
                      setup.handOver,
                      setup.byronHistory,
                      backend,
                      phase2Observer = Some(observations.observer),
                      utxoStore = Some(store),
                      afterBlock = Some(after),
                      parallelPlutus = Some(parallel)
                    )
                    ChainStorage
                      .open[IO, MirrorState](
                        resolvedDbFs,
                        ChainStorage.Config(
                          SnapshotPolicy.reference(setup.genesis.geometry.k),
                          keepSnapshots = 2,
                          byronEpochSlots = setup.geometry.byron.epochSlots,
                          progressEvery = 10000,
                          identity = Some(setup.identity),
                          referenceBuild = ReferenceBuild.Default
                        ),
                        rules,
                        setup.mirrorStart,
                        events,
                        backing,
                        raw => cache.warm[IO](raw, setup.praos)
                      )(
                        ReceivedBlockRecovery
                          .startUp(setup.geometry.byron.epochSlots, ReferenceBuild.Default)
                      )
                      .use(_ => IO.unit)
                  }
              )
          }
      }
      finished <- IO.monotonic
      result <- progress.get
      failures <- storageFailures.get
      _ <- refuse[Unit](Error.SnapshotEvents(failures)).whenA(failures.nonEmpty)
      _ <- refuse[Unit](Error.Endpoint(c.blocks, result.blocks, result.slot, result.hash))
        .unlessA(result.blocks == c.blocks && result.slot == c.slot && result.hash == c.hash)
      missing = targets.keySet -- result.exported
      _ <- refuse[Unit](Error.MissingTargets(missing)).whenA(missing.nonEmpty)
      scalusMeta = verifiedCrypto.toList.flatMap(v =>
        List(
          "scalusEligibility" -> ScalusSupport.eligibilityFor(release).label.asJson,
          "plutusCryptoSha256" -> v.library.digest.map(_.hex).asJson
        )
      )
      summary = Json.obj(
        (List(
          "plutusVm" -> c.plutusVm.name.asJson,
          "blocks" -> result.blocks.asJson,
          "lastSlot" -> result.slot.asJson,
          "lastHash" -> result.hash.asJson,
          "workers" -> 4.asJson,
          "elapsedNanos" -> (finished - started).toNanos.asJson,
          "referenceTargetsExpected" -> targets.size.asJson,
          "referenceTargetsExported" -> result.exported.size.asJson,
          "reachedTransactions" -> result.counts.reachedTransactions.asJson,
          "evaluatedScripts" -> result.counts.evaluatedScripts.asJson,
          "failedTransactions" -> result.counts.failedTransactions.asJson,
          "failedScripts" -> result.counts.failedScripts.asJson,
          "unavailableTransactions" -> result.counts.unavailableTransactions.asJson,
          "collectionFailures" -> result.counts.collectionFailures.asJson,
          "usedMemory" -> result.counts.used.mem.toString.asJson,
          "usedSteps" -> result.counts.used.steps.toString.asJson,
          "failedTransactionIds" -> result.failed.asJson
        ) ++ scalusMeta)*
      )
      _ <- AtomicFile.replace[IO](
        FsPath.fromNioPath(c.out.resolve("summary.json")),
        summary.noSpaces.getBytes(java.nio.charset.StandardCharsets.UTF_8)
      )
      _ <- IO.println(s"K1_COMPLETE ${summary.noSpaces}")
    yield ()

  def run(args: List[String]): IO[ExitCode] =
    parseArgs(args) match
      case Right(config) =>
        Handle
          .allow[NodeError](runReplay(config).as(ExitCode.Success))
          .rescue(error => IO.println(s"K1_REFUSED ${error.message}").as(ExitCode.Error))
      case Left(error) => IO.println(s"K1_REFUSED $error").as(ExitCode.Error)
