// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.consensus
import xyz.kd5ujc.scarab.consensus.{
  Anchor,
  Background,
  BlockRef,
  FollowerEvent,
  FollowerEvents,
  Scheduling,
  VolatileChain
}
import xyz.kd5ujc.scarab.ledger.Header
import xyz.kd5ujc.scarab.crypto.bls.{Blst, BlstProblem, BlstReport}
import xyz.kd5ujc.scarab.plutus.{PlutusBackend, PlutusVm}
import xyz.kd5ujc.scarab.plutus.scalus.{
  NativeCryptoProblem,
  NativeCryptoReport,
  ScalusEvaluator,
  ScalusNativeCrypto,
  ScalusSupport
}
import xyz.kd5ujc.scarab.ledger.{
  Block,
  ClockProblem,
  ConfigError,
  ConfigProblem,
  LedgerRelay,
  NativeLibraryError,
  NativeLibraryProblem,
  NodeError,
  PlutusReleases,
  StorageError
}
import cats.data.{EitherT, NonEmptyList, NonEmptyVector}
import cats.effect.{Deferred, ExitCode, IO, IOApp, Ref, Resource, Sync}
import cats.effect.std.{Mutex, Supervisor}
import cats.effect.metrics.CpuStarvationWarningMetrics
import xyz.kd5ujc.scarab.storage.{
  ChainPersistence,
  ChainStorage,
  ImmutableStore,
  LeiosStore,
  LeiosStoreError,
  LeiosStoreLocks,
  NetworkIdentityFile,
  MemoryUtxoStore,
  RocksUtxoStore,
  ReceivedBlocks,
  SnapshotFormat,
  SnapshotCheck,
  SnapshotMigration,
  SnapshotPolicy,
  SnapshotV10,
  StateAdmission,
  StateBacking,
  UtxoBacking,
  UtxoHandle,
  UtxoStore
}
import cats.mtl.{Ask, Handle, Raise, Stateful, Tell}
import xyz.kd5ujc.scarab.consensus.state.{ConsensusMirrorEnv, MirrorState}
import xyz.kd5ujc.scarab.ledger.rules.contramap
import cats.syntax.all.*
import java.io.IOException
import java.nio.file.{
  FileVisitResult,
  Files,
  InvalidPathException,
  LinkOption,
  NoSuchFileException,
  Path,
  SimpleFileVisitor
}
import java.nio.file.attribute.BasicFileAttributes
import java.time.Instant
import com.comcast.ip4s.{Host, IpAddress, Port, SocketAddress}
import xyz.kd5ujc.scarab.protocol.{
  ChainSync,
  ConnectionState,
  Era,
  NtcVersionOffer,
  PeerSharing,
  ReferenceBuild
}
import xyz.kd5ujc.scarab.storage.haskell.state.ReferenceLayout
import xyz.kd5ujc.scarab.protocol.NtNHeader
import xyz.kd5ujc.scarab.protocol.CardanoBlockFetch.RawNtNBlock
import xyz.kd5ujc.scarab.network.{
  AcceptedConnectionsLimit,
  OutboundLimit,
  Word32,
  BearerServer,
  ConnectionEvents,
  ConnectionId,
  ConnectionManager,
  NodeToClientServer,
  ChainSyncServer,
  TxSubmissionServer,
  LocalStateQueryServer,
  LocalTxMonitorServer,
  LocalTxSubmissionServer,
  NodeToNodeServer,
  NetworkError,
  DiffusionEvent,
  DiffusionFailure,
  Errno,
  LocalAddress,
  LocalServer,
  LocalSockets,
  NodeAddresses,
  ServerHandlers,
  SocketStep,
  TcpSocketError,
  SocketConfigError,
  TcpListeners
}
import xyz.kd5ujc.scarab.node.forge.{
  BlockForgingState,
  ConwaySnapshots,
  EarlierSnapshots,
  DijkstraSnapshots,
  ForgeEvent,
  ForgeEvents,
  Forger,
  HotKeySource,
  KeyGuard,
  LeiosCertifying,
  PoolCredentials,
  ProducerSignal
}
import xyz.kd5ujc.scarab.node.assertions.{Assertions, Property}
import io.circe.{Encoder, JsonObject}
import io.circe.syntax.*
import xyz.kd5ujc.scarab.node.leiosfetch.KernelFault
import xyz.kd5ujc.scarab.node.log.{
  EventKind,
  LibraryLogs,
  Log,
  LogDefaults,
  LogRouter,
  LogSettings,
  NodeEvent,
  PlutusVmSelection,
  Severity,
  Sink,
  StandardStream,
  Traced
}
import xyz.kd5ujc.scarab.node.metrics.EventSink.alongside
import xyz.kd5ujc.scarab.node.metrics.{
  Catalogue,
  Collectors,
  EventMetrics,
  HotDemotionGauges,
  MeteredRules,
  Metrics,
  PhaseLabel
}
import xyz.kd5ujc.scarab.node.mempool.{
  GenTx,
  LocalMonitor,
  LocalSubmission,
  Mempool,
  MempoolEnv,
  MempoolState,
  MempoolSync,
  PoolLedger
}
import xyz.kd5ujc.scarab.ledger.rules.Hfc
import xyz.kd5ujc.scarab.storage.{PlutusVmDatabase, StorageEvent, StorageEvents}
import xyz.kd5ujc.scarab.network.ConnectionEvent
import xyz.kd5ujc.scarab.node.ntc.{EraHistory, LedgerConfig, QueryEnv, StateQuerySource}
import xyz.kd5ujc.scarab.node.read.ChainRead.given
import xyz.kd5ujc.scarab.node.read.TxClock
import xyz.kd5ujc.scarab.network.{
  HotBundle,
  IngressLimits,
  Mux,
  MuxCounters,
  NodeToNode,
  PeerSharingServer
}
import xyz.kd5ujc.scarab.network.selection.{
  DiffusionMode,
  Churn,
  FetchMode,
  LedgerPeerSnapshot,
  PeerMetrics,
  Targets,
  UseLedgerPeers
}
import xyz.kd5ujc.scarab.node.relay.{ChainServer, Persistence}
import scala.concurrent.duration.*

/** `follow (--network preview|preprod|mainnet | (--genesis-dir <dir> | --config <config.json>)
  * (--peer <host>:<port> [--peer ...] | --topology <topology.json>)) [--listen <host>:<port>]
  * [--seconds N] [--query-listen off|P] [--query-port P] [--metrics-listen <host>:<port>]
  * [--plutus-cases <dir>] [--db <dir>] [--snapshot-every <N|Nslots|Nepochs>] [--keep-snapshots N]
  * [--snapshot-check structure|full] [--mempool-bytes N] [--utxo-store memory|rocksdb]
  * [--utxo-cache-mb N] [--utxo-warm-mb N] [--memory-report-seconds N] [--stall-minutes N]
  * [--read-ahead N] [--chain-sync-low N] [--chain-sync-high N] [--max-inbound N] [--max-outbound N]
  * [--cpu-threads N] [--plutus-workers N] [--plutus-vm scarab|scalus] [--dump-state <dir>
  * [--dump-state-at <epoch-boundaries|epoch-boundaries/N|slot,slot,...>] [--dump-state-full]]
  * [--local-socket <path>] [--forge --vrf-skey <file> --kes-skey <file> --opcert <file>]`
  *
  * With `--config` the node reads the Haskell node's `config.json` as `cardano-node run` does (the
  * genesis files it names, relative to it, with every hash it lists verified, the hard-fork epochs,
  * `RequiresNetworkMagic`, `PBftSignatureThreshold`, and, unless given as flags, `SocketPath`,
  * `DatabasePath` and `MempoolCapacityBytesOverride`) and with `--topology` its P2P `topology.json`
  * (the peers of the local roots and the bootstrap peers). `--genesis-dir` and `--peer` keep
  * working; with `--config` too, `--genesis-dir` is where the named genesis files are looked up.
  * `--network` names the official `config.json` and `topology.json` of a public network, built into
  * the node ([[OfficialNetwork]], #1635), in place of the three, and they are read as with them.
  *
  * Follows the peers from genesis, applying the full ledger rules and Praos chain selection among
  * the peers' chains, and serves the retained ledger states on loopback for comparison against a
  * reference node. With `--db` the blocks older than `k` and periodic state snapshots are
  * persisted, and a restart resumes from the newest valid snapshot plus a replay of the stored
  * blocks instead of from genesis. With `--listen` the node is a relay: it accepts node-to-node
  * connections and serves its chain (ChainSync, BlockFetch), collects transactions into its mempool
  * (TxSubmission2) and offers the mempool to the peers it follows. With `--forge` and the pool's
  * VRF key, KES key and operational certificate it also produces blocks in the slots it leads.
  */
object Main extends IOApp:
  /** Land a backend error after the network adapter has released its protocol resources: on a
    * node-to-client connection it ends that connection only ([[ListenerFailures.reportLocal]]).
    */
  private[node] def landLocalBackend(
      result: IO[Either[StorageError, LocalTxSubmissionServer.End]]
  ): IO[InboundEnd] =
    result.map(_.fold(InboundEnd.Storage(_), InboundEnd.Local(_)))

  /** What serves one node-to-client connection: [[NodeToClientServer.acceptBackend]]'s backends. */
  private[node] final case class LocalBackends(
      submit: xyz.kd5ujc.scarab.codec.Bytes => IO[LocalTxSubmissionServer.Response],
      stateQuery: Option[LocalStateQueryServer.Source[IO, StorageError]],
      chainSync: Option[Resource[IO, ChainSyncServer.Source[IO, RawNtNBlock]]],
      txMonitor: Option[LocalTxMonitorServer.Source[IO]]
  )

  /** The node-to-client server at `path`: each client is served by the backends `backends` makes
    * for it, given how that client's own fault ends it. Whatever ends a client ends that client
    * alone and is logged ([[ListenerFailures.reportLocal]]); the value completes only if the accept
    * loop stops, which stops the node as the reference's `DiffusionErrored` does.
    */
  private[node] def localServer(
      sockets: LocalSockets[IO],
      path: String,
      magic: Long,
      logged: NodeEvent => IO[Unit],
      writer: NodeToClientServer.LocalWriter,
      counters: Option[MuxCounters[IO]] = None,
      offer: NtcVersionOffer = NtcVersionOffer.Release
  )(backends: (Fatal => IO[Unit]) => LocalBackends)(using
      Raise[IO, DiffusionFailure]
  ): Resource[IO, IO[DiffusionFailure]] =
    LocalServer
      .resource[IO, NetworkError](
        sockets,
        LocalAddress(path),
        trace => logged(NodeEvent.LocalServer(trace))
      )((_, failure) => ListenerFailures.reportLocal(path, failure, logged)) { (bearer, _) =>
        // what would stop the node on a node-to-node connection ends this client
        // only (the reference's local rethrow policy): the backends report it here
        Deferred[IO, Fatal].flatMap { failed =>
          val serving = backends(fault => failed.complete(fault).void)
          val served = landLocalBackend(
            NodeToClientServer.acceptBackend[IO, StorageError](
              bearer,
              magic,
              serving.submit,
              GenTx.reader,
              serving.stateQuery,
              chainSync = serving.chainSync,
              txMonitor = serving.txMonitor,
              openMux = NodeToClientServer.MuxFactory.of[IO](writer, counters),
              offer = offer
            )
          )
          logged(NodeEvent.Inbound(path, InboundEvent.Accepted)) *>
            IO.race(failed.get.map(InboundEnd.Fault(_)), served)
              .map(_.merge)
              .flatMap(reason => logged(NodeEvent.Inbound(path, InboundEvent.Closed(reason))))
        }
      }
      .evalTap(_ => logged(NodeEvent.Listening(path)))

  /** Where the mempool's watcher revalidates the pool ([[MempoolSync]]), decided once the pool's
    * lock is held from the chain as it is then ([[Mempool.synchronise]]). Nowhere when the pool is
    * at the chain's tip and its slot (the reference's `TraceMempoolSyncNotNeeded`,
    * ouroboros-consensus 82ecba32 `Mempool/Update.hs` 589-594); otherwise the chain's state ticked
    * to the slot after its tip, with the ids of the transactions in the blocks the pool has not
    * been revalidated past ([[MempoolSync.unseen]]), which leave it as adopted. Those blocks are
    * read from the chain's volatile window, whose bytes `bytesOf` gives (the chain server holds
    * them), so nothing is kept for the pool but `synced`: the chain it was last revalidated at, as
    * the hashes of its anchor and blocks. A transaction in a block that is no longer volatile when
    * the pool catches up leaves it with its reason, as the reference reports every transaction it
    * removes (`TraceMempoolRemoveTxs`).
    */
  private[node] def mempoolTarget(
      scheduling: Scheduling[IO],
      epochSlots: BigInt,
      transition: Hfc.Transition,
      bytesOf: xyz.kd5ujc.scarab.codec.Bytes => IO[Option[xyz.kd5ujc.scarab.codec.Bytes]],
      synced: Ref[IO, Vector[Option[xyz.kd5ujc.scarab.codec.Bytes]]]
  )(using Ask[IO, MempoolEnv]): MempoolSync.Target[IO, VolatileChain[MirrorState]] =
    new MempoolSync.Target[IO, VolatileChain[MirrorState]]:
      def apply(pool: MempoolState, chain: VolatileChain[MirrorState])(using
          Raise[IO, NodeError]
      ): IO[Option[Mempool.Target]] =
        val identities = chain.anchor.block.map(_.hash) +: chain.blocks.map(b => Some(b._1.hash))
        val tipHash = chain.tipRef.map(_.hash)
        val tipSlot = chain.tipRef.fold(BigInt(-1))(_.slot)
        synced.getAndSet(identities).flatMap { previous =>
          if pool.tipHash == tipHash && pool.tipSlot == tipSlot then IO.pure(None)
          else
            val fresh =
              chain.blocks.takeRight(MempoolSync.unseen(previous, pool.tipHash, identities))
            for
              raws <- fresh.traverse(b => bytesOf(b._1.hash)).map(_.flatten)
              environment <- Ask[IO, MempoolEnv].ask
              decoded <- scheduling.compute.within(
                IO.delay(
                  raws.traverse(Block.decode(_, epochSlots, environment.globals.referenceBuild))
                )
              )
              blocks <- decoded.fold(error => summon[Raise[IO, NodeError]].raise(error), IO.pure)
              // a ranking block's own transactions; a certifying block's closure is not read here
              // from the endorser-block store, so its held transactions leave as dropped (#54)
              adopted = blocks.flatMap {
                case block: Block.Shelley  => block.transactions.map(_.id)
                case block: Block.Dijkstra => block.block.transactions.map(_.id)
                case _                     => Vector.empty
              }.toSet
              ledger <- scheduling.compute
                .within(
                  IO.delay(
                    PoolLedger
                      .at(
                        chain.state,
                        chain.tipRef,
                        environment.copy(geometry = chain.state.geometry(environment.geometry)),
                        transition
                      )
                      .leftMap(_.stop(chain.tipRef.fold(BigInt(0))(_.slot + 1)))
                  )
                )
                .flatMap(Raise[IO, NodeError].fromEither(_))
            // a transaction revalidation has no verdict on leaves the pool with its reason (#567)
            yield Some(Mempool.Target(ledger, tipSlot, adopted, tipHash))
        }

  /** Each block of the selected chain that the start resumed, given to the received log
    * ([[ReceivedBlocks.restoreSelected]]): a block the log lacks only if it passes the log's
    * start-up check ([[ReceivedBlockRecovery.startUp]]), which every record the open indexed has
    * passed, so that the pool is seeded from the log without checking a body again
    * ([[seedReceived]]). A resume does not check all of a block (a Byron boundary block's body is
    * not decoded). A block the check refuses is logged ([[NodeEvent.ReceivedBlockDiscarded]]) and
    * not added.
    */
  private[node] def restoreReceived(
      received: ReceivedBlocks[IO],
      resumed: Vector[(BlockRef, xyz.kd5ujc.scarab.codec.Bytes)],
      epochSlots: BigInt
  )(using Raise[IO, NodeError], Log[IO]): IO[Unit] =
    restoreReceivedWith(received, resumed, epochSlots, None)

  private[node] def restoreReceived(
      received: ReceivedBlocks[IO],
      resumed: Vector[(BlockRef, xyz.kd5ujc.scarab.codec.Bytes)],
      epochSlots: BigInt,
      build: ReferenceBuild
  )(using Raise[IO, NodeError], Log[IO]): IO[Unit] =
    restoreReceivedWith(received, resumed, epochSlots, Some(build))

  private def restoreReceivedWith(
      received: ReceivedBlocks[IO],
      resumed: Vector[(BlockRef, xyz.kd5ujc.scarab.codec.Bytes)],
      epochSlots: BigInt,
      build: Option[ReferenceBuild]
  )(using Raise[IO, NodeError], Log[IO]): IO[Unit] =
    received.holds.flatMap(held =>
      resumed.traverse_ { (ref, raw) =>
        val restore = received.restoreSelected(ref, raw)
        if held(ref.hash) then restore
        else
          build
            .fold(ReceivedBlockRecovery.checked(ref, raw, epochSlots))(
              ReceivedBlockRecovery.checked(ref, raw, epochSlots, _)
            )
            .fold(
              error => Log[IO].emit(NodeEvent.ReceivedBlockDiscarded(ref.hash, error)),
              _ => restore
            )
      }
    )

  private[node] def seedReceived(
      pool: BlockPool[IO],
      received: Option[ReceivedBlocks[IO]],
      epochSlots: BigInt
  )(using Raise[IO, NodeError], Log[IO]): IO[Unit] =
    seedReceivedWith(pool, received, epochSlots, None)

  private[node] def seedReceived(
      pool: BlockPool[IO],
      received: Option[ReceivedBlocks[IO]],
      epochSlots: BigInt,
      build: ReferenceBuild
  )(using Raise[IO, NodeError], Log[IO]): IO[Unit] =
    seedReceivedWith(pool, received, epochSlots, Some(build))

  private def seedReceivedWith(
      pool: BlockPool[IO],
      received: Option[ReceivedBlocks[IO]],
      epochSlots: BigInt,
      build: Option[ReferenceBuild]
  )(using Raise[IO, NodeError], Log[IO]): IO[Unit] =
    received.traverse_(cache =>
      cache.refs.flatMap { refs =>
        refs
          .traverse { ref =>
            // each body is read and dropped at once: the forest keeps the metadata and reads the
            // body back from the log, so the start does not hold every recovered body. Each block
            // has passed the log's start-up check (ReceivedBlockRecovery.startUp): the open ran it
            // on every record it indexed, and the start on each block of the selected chain it
            // added after it, nothing else written since; so only its header is read here, and a
            // refusal, not expected, is of a block the log keeps but the pool is not seeded with
            cache.get(ref.hash).flatMap {
              case None => IO.pure(None)
              case Some((_, raw)) =>
                build.fold(ReceivedBlockRecovery.seeded(raw, epochSlots))(
                  ReceivedBlockRecovery.seeded(raw, epochSlots, _)
                ) match
                  case Right(metadata) => IO.pure(Some(metadata))
                  case Left(error) =>
                    Log[IO].emit(NodeEvent.ReceivedBlockDiscarded(ref.hash, error)).as(None)
            }
          }
          .flatMap(items => pool.seedRecoveredMetadata(items.flatten))
          .flatMap(_.fold(summon[Raise[IO, NodeError]].raise(_), IO.pure))
      }
    )

  private def selectionWorker(
      follower: Follower[IO, MirrorState],
      pool: BlockPool[IO],
      work: Option[SelectionWork[IO]],
      received: Option[ReceivedBlocks[IO]],
      preverify: Peer.Prepare[IO],
      holds: xyz.kd5ujc.scarab.codec.Bytes => IO[Boolean],
      verifier: Option[VerifyAhead.Verifier[IO]],
      readAhead: ReadAheadStore[IO],
      speculator: Resource[IO, ScriptsAhead[IO]],
      collectors: Collectors.Registry[IO],
      fatal: Fatal => IO[Unit],
      origin: Option[xyz.kd5ujc.scarab.codec.Bytes],
      precheck: (
          Header,
          xyz.kd5ujc.scarab.codec.Bytes,
          BlockPool.Matched
      ) => IO[Option[xyz.kd5ujc.scarab.ledger.ValidationError]],
      atStart: IO[Unit]
  )(using Raise[IO, NodeError], Log[IO], Metrics[IO]): Resource[IO, Unit] =
    (
      verifier.fold(Resource.eval(VerifyAhead.idle[IO]))(VerifyAhead.resource[IO]),
      speculator
    ).tupled.flatMap { (verifyAhead, scriptsAhead) =>
      // a Shelley-based block's store reads, read ahead of the worker from the selected chain's
      // tip as a reader finds it (#1484)
      def readsAhead(
          @scala.annotation.unused header: Header,
          raw: xyz.kd5ujc.scarab.codec.Bytes
      ) =
        readAhead.ahead(
          follower.committedChain.get.map(chain => ReadAheadStore.inputs(raw, chain.state))
        )
      given BlockSelection.Before[IO] =
        BlockSelection.Before.delivered[IO](
          received,
          preverify,
          holds,
          verifyAhead,
          readsAhead,
          Some(scriptsAhead),
          Some(precheck),
          Some(atStart)
        )
      // a reader of the read-ahead, the verifier of the checks made ahead, or the speculator of
      // the scripts evaluated ahead, that ends stops the node, raised here (FIB-2)
      readAhead.stopped.flatMap(fatal).background *>
        verifyAhead.stopped.flatMap(fatal).background *>
        scriptsAhead.stopped.flatMap(fatal).background *>
        Resource.eval(collectors.add(Collectors.verifyAhead(verifyAhead))) *>
        Resource.eval(collectors.add(Collectors.scriptsAhead(scriptsAhead))) *> Resource
          .eval(
            work.fold(
              SelectionWork
                .create[IO](pool.fetchCoordinator.refreshGenesis, events = Some(Log.genesis[IO]))
            )(IO.pure)
          )
          .flatMap(shared => follower.blockSelection(pool, shared, fatal, origin))
    }

  /** What the checks of a queued block made ahead of the worker are ([[VerifyAhead]], #1499): the
    * worker's own two checks of whether it would prepare the block, as far as the committed chain
    * and the pool say now; the block's signature checks into `cache` on at most half its threads
    * ([[VerifyAhead.parallelism]]), with the rule configuration as it is then, and whether the
    * cache holds the block with all of them made; and the decoded block they leave there, dropped
    * for a block the worker passes by. None on a machine with no processor to spare beside the
    * worker.
    */
  private[node] def verifier(
      follower: Follower[IO, MirrorState],
      pool: BlockPool[IO],
      cache: VerificationCache,
      praosConfig: Ref[IO, consensus.PraosConfig]
  ): Option[VerifyAhead.Verifier[IO]] =
    VerifyAhead.parallelism(cache.parallelism).map { threads =>
      VerifyAhead.Verifier[IO](
        wanted(follower, pool),
        (header, raw) =>
          praosConfig.get.flatMap(cache.warm[IO](Vector(raw), _, threads)) *>
            IO(cache.holds(header.hash)),
        hash => IO(cache.takePrepared(hash)).void
      )
    }

  /** Whether the worker would still prepare a queued block: younger than the immutable tip and not
    * processed yet, as far as the committed chain and the pool say now (its own two checks).
    */
  private def wanted(follower: Follower[IO, MirrorState], pool: BlockPool[IO])(
      header: Header
  ): IO[Boolean] =
    (
      follower.committedChain.get.map(Follower.youngerThanImmutable(_, header)),
      pool.processedForest.map(!_.contains(header.hash))
    ).mapN(_ && _)

  /** The speculator of the scripts of queued blocks ([[ScriptsAhead]], #1499): the worker's own two
    * checks of whether it would prepare a block ([[wanted]]); the selected chain at the worker's
    * tip as the committed chain gives it, its blocks' scripts by `rules`, the outputs of its UTxO
    * set read from its diff and else from the store, taking nothing the worker's read-ahead keeps
    * (`ReadAheadStore.peekFor`); and the machines run by the rules' own evaluator `underlying` on
    * [[ScriptsAhead.parallelism]] threads of their own, the results and collections kept in
    * `results`, which the rules' evaluator and collections take from (`MirrorRules.Ahead`). Idle on
    * a machine with fewer than four processors.
    */
  private[node] def speculator(
      follower: Follower[IO, MirrorState],
      pool: BlockPool[IO],
      rules: MirrorRules[IO],
      readAhead: ReadAheadStore[IO],
      underlying: xyz.kd5ujc.scarab.plutus.ScriptEvaluator[cats.Id],
      results: ScriptsAhead.Results
  ): Resource[IO, ScriptsAhead[IO]] =
    ScriptsAhead
      .parallelism(Runtime.getRuntime.availableProcessors())
      .fold(Resource.eval(ScriptsAhead.idle[IO](results))) { threads =>
        Resource
          .pure[IO, ScriptsAhead.Evaluate[IO]](ScriptsAhead.evaluating[IO](underlying))
          .flatMap { evaluate =>
            val tip = follower.committedChain.get.map { chain =>
              val state = chain.state
              new ScriptsAhead.Tip[IO]:
                def hash: Option[xyz.kd5ujc.scarab.codec.Bytes] = chain.tipRef.map(_.hash)
                def scripts(header: Header, raw: xyz.kd5ujc.scarab.codec.Bytes) =
                  rules.scriptsAhead(state, header, raw)
                def outputs(keys: Set[xyz.kd5ujc.scarab.ledger.TxIn]) =
                  xyz.kd5ujc.scarab.consensus.state.MirrorStep
                    .utxoOf(state)
                    .fold(
                      IO.pure(
                        Map.empty[xyz.kd5ujc.scarab.ledger.TxIn, xyz.kd5ujc.scarab.ledger.TxOut]
                      )
                    ) { utxo =>
                      val known = keys.iterator.flatMap(k => utxo.get(k).map(k -> _)).toMap
                      val missing = utxo.missing(keys)
                      if missing.isEmpty then IO.pure(known)
                      else
                        xyz.kd5ujc.scarab.network.Fibers
                          .scoped[IO, xyz.kd5ujc.scarab.ledger.StorageError, Map[
                            xyz.kd5ujc.scarab.ledger.TxIn,
                            xyz.kd5ujc.scarab.ledger.TxOut
                          ]](xyz.kd5ujc.scarab.ledger.StorageError.Io("scripts ahead", _))(
                            readAhead.peekFor(utxo, missing)
                          )
                          .map(read => known ++ read.getOrElse(Map.empty))
                    }
            }
            ScriptsAhead.resource[IO](
              ScriptsAhead.Speculator[IO](wanted(follower, pool), tip, evaluate, threads),
              results
            )
          }
      }

  private def createGenesisRuntime(
      setup: NodeSetup,
      follower: Follower[IO, MirrorState],
      blockPool: BlockPool[IO],
      geometry: IO[xyz.kd5ujc.scarab.ledger.EpochGeometry],
      headers: HeaderCheck.Grafting[IO]
  )(using Log[IO]): IO[Option[GenesisRuntime[IO]]] =
    val windowAt =
      (state: MirrorState, tip: BigInt, slot: BigInt) =>
        GenesisHistory.window(state, tip, slot, setup)
    for
      governor <- Option
        .when(
          setup.config.settings.consensusMode ==
            xyz.kd5ujc.scarab.network.selection.ConsensusMode.GenesisMode
        )(
          follower
            .genesisView(windowAt)
            .flatMap(view =>
              GenesisGovernor.create[IO](
                view,
                GenesisGovernor.Config(
                  setup.config.settings.genesis.enableLoEAndGDD,
                  ((setup.config.settings.genesis.gddIntervalPicos.max(0) + 999) / 1000)
                    .min(BigInt(Long.MaxValue))
                    .toLong
                    .nanos
                ),
                events = Some(Log.genesis[IO])
              )
            )
        )
        .sequence
      runtime <- governor.traverse(g =>
        GenesisRuntime.create[IO](
          g,
          setup.config.settings.genesis,
          follower.fetchSelection,
          geometry,
          setup.retainedHeaders,
          IO.realTime.map(now =>
            BigInt(now.toNanos) * 1000 -
              (BigInt(setup.geometry.systemStart.getEpochSecond) * 1000000000000L +
                BigInt(setup.geometry.systemStart.getNano) * 1000)
          ),
          blockPool.fetchCoordinator.refreshGenesis,
          headers,
          events = Some(Log.genesis[IO])
        )
      )
      _ <- runtime.traverse_ { runtime =>
        follower.installGenesis(runtime.governor, windowAt) *>
          blockPool.fetchCoordinator.installGenesis(
            FetchCoordinator.GenesisControl(
              (runtime.governor.phase, IO.monotonic, runtime.work.snapshot).mapN {
                (phase, now, starvation) =>
                  FetchCoordinator.GenesisContext(
                    phase,
                    BigInt(now.toNanos) * 1000,
                    starvation,
                    setup.config.settings.genesis.blockFetchGracePicos
                  )
              },
              runtime.demoteDynamo,
              Log.genesis[IO]
            )
          )
      }
    yield runtime

  /** NodeKernel.hs:382–393 (consensus 82ecba329): the node owns the BlockFetch loop, independently
    * of how many peer sessions currently exist.
    */
  private def maintainDecisions(
      pool: BlockPool[IO],
      runtime: Option[GenesisRuntime[IO]],
      fatal: Fatal => IO[Unit]
  ): Resource[IO, Unit] =
    IO.both(pool.fetchCoordinator.run, runtime.fold(IO.never[Unit])(_.governor.run.void))
      .handleErrorWith(cause => fatal(Fatal.Defect(cause)) *> IO.never)
      .background
      .void

  /** @param metricsListen
    *   `--metrics-listen host:port`: where the Prometheus endpoint (and nothing else) listens.
    * @param snapshotEvery
    *   `--snapshot-every`: none is the reference node's policy ([[SnapshotPolicy.reference]]).
    * @param snapshotCheck
    *   `--snapshot-check structure|full`: what a snapshot write proves before it is kept.
    * @param mempoolBytes
    *   `--mempool-bytes`, else the configuration's `MempoolCapacityBytesOverride`: the override in
    *   bytes, a `Word32` as the configuration's, rounded up to whole blocks. `None`: no override,
    *   two blocks of the protocol parameters in force.
    * @param configFile
    *   `--config`: the Haskell node's configuration file.
    * @param topologyFile
    *   `--topology`: the Haskell node's P2P topology file.
    * @param command
    *   `follow` or `run`: under `run` the configuration file's `TraceOptions` choose the lines, as
    *   cardano-node's do ([[log.TraceOptions]]), and stdout writes the reference's format.
    * @param shutdownOn
    *   `--shutdown-on-slot-synced` or `--shutdown-on-block-synced`: the run ends, with exit code 0,
    *   once the tip of the node's chain reaches the slot or block number ([[ShutdownOn]]).
    * @param network
    *   `--network`: the public network whose official files, built into the node, the node reads in
    *   place of `--config`, `--topology` and `--genesis-dir`, which it excludes. [[official]] names
    *   them as `configFile` and `topologyFile` once they are open, before the run reads them.
    * @param utxoStore
    *   `memory` or `rocksdb`; the default is rocksdb with `--db` and memory without.
    * @param memoryReportSeconds
    *   Log a `memory` event (heap, buffers, process, container, RocksDB) every N seconds; 0: off.
    * @param stallMinutes
    *   Log a `stalled` event (and count it) when no block was extended for N minutes while a peer
    *   announced a longer chain ([[StallWatchdog]]); 0: off.
    * @param stallDump
    *   `--stall-dump <dir>`: when a stall begins, also write the runtime's live-fiber snapshot to
    *   `<dir>/fiber-dump-<epoch ms>-<n>.txt` ([[StallDiagnostics.fiberDump]]); the `stallState`
    *   event is logged either way. Off by default; the devnet scenarios turn it on.
    * @param stallExitAfter
    *   End the node (exit code [[StallExitCode]], after the shutdown snapshot) when a stall has
    *   lasted this long; needs `--stall-minutes` and is longer than it. Off by default.
    * @param readAhead
    *   Maximum headers per ordered body-publication chunk; ChainSync request watermarks are
    *   separate.
    * @param cpuThreads
    *   Threads of the pool the CPU-bound rules run on (default: one per available CPU; 0: none).
    * @param dumpState
    *   `--dump-state <dir> [--dump-state-at epoch-boundaries|epoch-boundaries/N|<slot,slot,...>]`:
    *   write a ledger-state digest ([[StateDump]]) at those points, for the db-analyser comparison.
    * @param dumpStateFull
    *   `--dump-state-full`: also write the whole projection (UTxO included) next to each digest.
    * @param keyLock
    *   `--key-lock on|off`: with `--forge`, hold an exclusive lock for the KES key file, taken
    *   before the credentials are read (see [[forge.KeyGuard]]).
    * @param jitWorkaround
    *   `--jit-workaround required|optional`: whether a JVM known to run without the JIT workaround
    *   of #1521 is refused, the default, or only warned of ([[JitWorkaround]]).
    * @param producerSignal
    *   `--producer-id scarab|opt-out`: with `--forge`, what the minor protocol version of the
    *   forged headers says of the software (CIP-0203,
    *   [[xyz.kd5ujc.scarab.node.forge.ProducerSignal]]): Scarab's identifier 73 by default, or the
    *   opt-out 255.
    * @param startAsNonProducingNode
    *   `--start-as-non-producing-node`, or its hidden, deprecated alias `--non-producing-node`
    *   (cardano-node 11.1.3 `Parsers.hs` 414-436): start with forging disabled even though
    *   credentials are given (see [[startsNonProducing]]).
    * @param maxInbound
    *   `--max-inbound`: overrides the hard limit of accepted connections (G2), the `hardLimit` of
    *   the configuration's `AcceptedConnectionsLimit` (default 512, with soft 384 and delay 5 s:
    *   see [[AcceptedConnectionsLimit]] and [[ConfigSettings]]).
    * @param maxOutbound
    *   `--max-outbound`: the opt-in limit on the connections the node dials and still uses
    *   ([[OutboundLimit]]); it wins over the configuration's `MaxOutboundConnections`, and without
    *   either there is none, as in the reference.
    * @param log
    *   `--log-*`: the log's sinks, thresholds and sampling ([[LogSettings]]).
    * @param roots
    *   The roots of the peer governor: `--peer` as one local root group and the topology's groups,
    *   public roots and bootstrap peers; filled in by [[configured]].
    * @param snapshot
    *   The peer snapshot the start read from the file the topology names; filled in by
    *   [[configured]].
    * @param churnInterval
    *   `--churn-interval <Ns|Nm>`, for tests: the churn governor's rounds follow each other this
    *   often and no step waits longer than it (the reference's are 3300 s and 900 s with fuzz and
    *   waits of up to 300 s). Off by default.
    * @param assertionsFile
    *   `--assertions-file <path>`: record the node's Antithesis assertions there, in the fallback
    *   SDK's lines ([[xyz.kd5ujc.scarab.node.assertions.Assertions.recording]], #1032). Off by
    *   default.
    * @param utxoWarmMb
    *   `--utxo-warm-mb N`: the heap budget, in MiB, of the warm tier in front of a RocksDB UTxO
    *   store ([[WarmUtxoStore]], #1484); 0: no tier; none: a sixteenth of the maximum heap, at most
    *   256 MiB ([[WarmUtxoStore.Budget.forHeap]]).
    */
  final case class Options(
      genesisDir: Option[Path],
      peers: List[SocketAddress[Host]],
      seconds: Option[Long],
      query: QueryListen,
      metricsListen: Option[SocketAddress[Host]] = None,
      plutusCases: Option[Path] = None,
      db: Option[Path] = None,
      snapshotEvery: Option[SnapshotInterval] = None,
      keepSnapshots: Int = SnapshotPolicy.ReferenceKeep,
      snapshotCheck: SnapshotCheck = SnapshotCheck.Structure,
      listen: Option[SocketAddress[Host]] = None,
      mempoolBytes: Option[Word32] = None,
      configFile: Option[Path] = None,
      topologyFile: Option[Path] = None,
      localSocket: Option[String] = None,
      forge: Option[ForgeFiles] = None,
      utxoStore: Option[String] = None,
      utxoCacheMb: Int = 256,
      memoryReportSeconds: Int = 0,
      stallMinutes: Int = 10,
      stallExitAfter: Option[FiniteDuration] = None,
      readAhead: Int = 128,
      cpuThreads: Int = math.max(1, Runtime.getRuntime.availableProcessors()),
      dumpState: Option[(Path, StateDump.Targets)] = None,
      dumpStateFull: Boolean = false,
      maxInbound: Option[Word32] = None,
      log: LogSettings = LogSettings.default,
      roots: Option[PeerNetwork.Roots] = None,
      snapshot: SnapshotUse = SnapshotUse.Unused,
      churnInterval: Option[FiniteDuration] = None,
      adoptLegacyNetworkIdentity: Boolean = false,
      plutusWorkers: ParallelPlutus.Workers = ParallelPlutus.Workers.default,
      plutusVm: PlutusVm = PlutusVm.Default,
      chainSyncWindow: xyz.kd5ujc.scarab.network.ChainSyncPipelineDecision.Window =
        xyz.kd5ujc.scarab.network.ChainSyncPipelineDecision.Window.Default,
      stallDump: Option[Path] = None,
      keyLock: Boolean = true,
      jitWorkaround: JitWorkaround.Policy = JitWorkaround.Policy.Required,
      producerSignal: ProducerSignal = ProducerSignal.Default,
      referenceBuild: ReferenceBuild = ReferenceBuild.Default,
      startAsNonProducingNode: Boolean = false,
      assertionsFile: Option[Path] = None,
      maxOutbound: Option[OutboundLimit.Connections] = None,
      utxoWarmMb: Option[Int] = None,
      network: Option[OfficialNetwork] = None,
      shutdownOn: Option[ShutdownOn] = None,
      command: Command = Command.Follow
  ):
    /** `ncStartAsNonProducingNode` of the reference: the flags give `Just True` or nothing
      * (`Parsers.hs` 70-72), the configuration file's `StartAsNonProducingNode` a value or nothing
      * (`Configuration/POM.hs` 325), and the last value given wins in
      * `defaultPartialNodeConfiguration <> configYamlPc <> cmdPc` (`Run.hs` 217), whose default is
      * false (`POM.hs` 738). So a flag starts the node non-producing whatever the file says.
      */
    def startsNonProducing(settings: ConfigSettings): Boolean =
      startAsNonProducingNode || settings.startAsNonProducingNode.getOrElse(false)

    /** The configuration's limits, with the hard limit of `--max-inbound` where given. */
    def accepted(settings: ConfigSettings): AcceptedConnectionsLimit =
      maxInbound.fold(settings.acceptedConnectionsLimit)(hard =>
        settings.acceptedConnectionsLimit.copy(acceptedConnectionsHardLimit = hard)
      )

    /** The outbound limit: `--max-outbound`, else the configuration's `MaxOutboundConnections`,
      * else none.
      */
    def outboundLimit(settings: ConfigSettings): OutboundLimit =
      maxOutbound
        .orElse(settings.maxOutboundConnections)
        .fold(OutboundLimit.Unlimited)(OutboundLimit.AtMost(_))

  /** What the chain database (or its absence) hands the node at start. */
  private final case class Storage[S](
      anchor: Option[BlockRef],
      state: S,
      resumed: Vector[ChainStorage.Resumed[S]],
      persistence: Option[ChainPersistence[IO, S]],
      immutable: Option[ImmutableStore[IO]],
      received: Option[ReceivedBlocks[IO]],
      acquired: xyz.kd5ujc.scarab.consensus.AcquiredLeiosEbs
  )

  /** `--forge --vrf-skey <file> --kes-skey <file> --opcert <file> [--shelley-bls-key <file>]`: the
    * pool's key files, and its Leios voting keys, read with the others (`shelleyBLSFile`,
    * cardano-node b004fe0c `Cardano/Node/Types.hs:183`).
    */
  final case class ForgeFiles(
      vrfSkey: Path,
      kesSkey: Path,
      opCert: Path,
      blsSkey: Option[Path] = None
  )

  /** `--snapshot-every`: a number of slots (`50000` or `50000slots`) or of epochs (`2epochs`). */
  enum SnapshotInterval:
    case Slots(n: Long)
    case Epochs(n: Long)

  object SnapshotInterval:
    def parse(text: String): Option[SnapshotInterval] =
      val digits = text.takeWhile(_.isDigit)
      val unit = text.drop(digits.length)
      digits.toLongOption.filter(_ > 0).flatMap { n =>
        unit match
          case "" | "slots"       => Some(Slots(n))
          case "epochs" | "epoch" => Some(Epochs(n))
          case _                  => None
      }

  /** The runtime's CPU starvation warning as a `Node.CpuStarvation` line in the node's log, in
    * place of the plain text cats-effect writes to stderr, which a reader of the JSON log (the
    * devnet harness among them) cannot parse.
    */
  override protected def onCpuStarvationWarn(metrics: CpuStarvationWarningMetrics): IO[Unit] =
    val event = NodeEvent.CpuStarvation(
      metrics.clockDrift,
      metrics.starvationThreshold,
      metrics.starvationInterval
    )
    LibraryLogs
      .report[IO](event, Severity.Warning, s"cpu starvation: clock drift ${metrics.clockDrift}")

  // the owner's rule for names (#953): an argument the rule refuses is refused before any file is
  // touched. A name read from a file that the JVM cannot encode, which the JDK refuses with
  // `InvalidPathException` where the name is used, gives the same kind of line; the configuration's
  // own names are checked once `follow` has read its setup, so this catches the names read before
  // that or never checked (the genesis files read first, those of the import commands)
  /** Whether `--forge` with `--plutus-vm scalus` is allowed. The shipping CLI (`Main.run` and
    * `Main.parse`) always uses [[ForgingVmPolicy.Production]] and refuses Scalus forging: block
    * production with Scalus waits for the full Scalus mode (ADR 0027, amendment of 2026-12-25).
    * Only the devnet-only test entry point in `tools` passes [[ForgingVmPolicy.DevnetTestOnly]]
    * (ADR 0027, amendment of 2026-12-14).
    */
  private[scarab] enum ForgingVmPolicy:
    case Production
    case DevnetTestOnly

  def run(args: List[String]): IO[ExitCode] =
    runReading(IO.realTimeInstant, args, ForgingVmPolicy.Production)

  /** The run of `args`, the node's start read from `now` first, before anything else the run does
    * ([[StartFloor]], #1970).
    */
  private[scarab] def runReading(
      now: IO[Instant],
      args: List[String],
      forgingVmPolicy: ForgingVmPolicy
  ): IO[ExitCode] =
    StartFloor.read(now).flatMap(runWith(args, forgingVmPolicy, _))

  /** The run of `args` for a node that started at `startedAt`, which its entry point read first. */
  private[scarab] def runWith(
      args: List[String],
      forgingVmPolicy: ForgingVmPolicy,
      startedAt: StartFloor
  ): IO[ExitCode] =
    CommandLine.utf8Output[IO] *> CommandLine
      .encoding[IO]
      .flatMap(encoding =>
        CommandLine
          .exact(args, encoding)
          .fold(
            refused,
            dispatch(_, forgingVmPolicy, startedAt).recoverWith {
              case refusal: InvalidPathException =>
                refused(NameError.of(refusal, encoding))
            }
          )
      )

  /** A name the rule for names refuses: said on standard error, and exit code 2. */
  private def refused(error: NameError): IO[ExitCode] = failedStart(error.message).as(ExitCode(2))

  private def dispatch(
      args: List[String],
      forgingVmPolicy: ForgingVmPolicy,
      startedAt: StartFloor
  ): IO[ExitCode] =
    args match
      case "export-scls" :: rest => xyz.kd5ujc.scarab.node.tools.SclsCommand.runExport(rest)
      case "import-scls" :: rest => xyz.kd5ujc.scarab.node.tools.SclsCommand.runImport(rest)
      case "import-haskell-db" :: rest =>
        xyz.kd5ujc.scarab.node.tools.HaskellImportCommand.run(rest)
      case "import-scalus-db" :: rest =>
        xyz.kd5ujc.scarab.node.tools.ScalusDbImportCommand.run(rest)
      case "import-mithril" :: rest =>
        xyz.kd5ujc.scarab.node.tools.MithrilBootstrapCommand.run(rest)
      case "import-ledger-snapshot" :: rest =>
        xyz.kd5ujc.scarab.node.tools.LedgerSnapshotImportCommand.run(rest)
      case "export-ledger-snapshot" :: rest =>
        xyz.kd5ujc.scarab.node.tools.LedgerSnapshotExportCommand.run(rest)
      case _ => runFollow(args, forgingVmPolicy, startedAt)

  /** Why the command line did not give a node to start: a flag (the usage, on stdout, exit 2); the
    * JVM it runs on ([[JitWorkaround]]), on stderr with exit 1; or the configuration file's tracing
    * options, which the reference reports as a configuration exception on stderr with exit 1
    * (cardano-node 11.1.3 `Cardano/Node/Run.hs` 235-242).
    */
  private enum Refused:
    case Usage(error: ConfigError)
    case Runtime(error: ConfigError)
    case Configuration(error: ConfigError)

  /** The options and what there is to say of the JVM, which is judged before any file is opened,
    * the log's included, so that no other refusal hides its own.
    */
  private def commandLine(
      args: List[String],
      forgingVmPolicy: ForgingVmPolicy
  ): EitherT[IO, Refused, (Options, Option[NodeEvent])] =
    for
      parsed <- EitherT.fromEither[IO](parseWith(args, forgingVmPolicy)).leftMap(Refused.Usage(_))
      warning <- EitherT(
        JitWorkaround.running[IO].map(JitWorkaround.assess(_, parsed.jitWorkaround))
      ).leftMap(Refused.Runtime(_))
      options <- EitherT(traced(parsed)).leftMap(Refused.Configuration(_))
    yield options -> warning

  private def runFollow(
      args: List[String],
      forgingVmPolicy: ForgingVmPolicy,
      startedAt: StartFloor
  ): IO[ExitCode] =
    commandLine(args, forgingVmPolicy).value
      .flatMap:
        case Left(Refused.Usage(error))   => IO.println(error.message).as(ExitCode(2))
        case Left(Refused.Runtime(error)) => failedStart(error.message).as(ExitCode.Error)
        case Left(Refused.Configuration(error)) =>
          failedStart(error.message).as(ExitCode.Error)
        case Right((options, warning)) =>
          LogRouter.resource[IO](options.log).use { router =>
            given Log[IO] = router
            def logged(event: NodeEvent) = Log[IO].emit(event)
            // released once the run is over, the start's failure included, so that what the node
            // asserted last is written
            assertions(options.assertionsFile).use { case given Assertions[IO] =>
              warning.traverse_(logged) *> Handle
                .allow[NodeError](
                  official(options, OfficialNetwork.files[IO](_))(requested =>
                    follow(requested, router.dropped, startedAt)
                  )
                )
                .rescue { error =>
                  val (event, code) = startupFailure(error)
                  startupFatal(error).traverse_(stopped) *>
                    logged(event) *> failedStart(error.message).as(code)
                }
            }
          }

  /** Under `run`, the log's thresholds from the configuration file's `TraceOptions`, as
    * cardano-node takes them ([[log.TraceOptions]]). The file's bytes are decoded as the start
    * decodes them ([[NodeSetup.readConfig]]), so both read the same text. A file that cannot be
    * read sets the defaults here: the node's start reads it again and reports it.
    */
  private def traced(options: Options): IO[Either[ConfigError, Options]] =
    options.command match
      case Command.Follow => IO.pure(Right(options))
      case Command.Run =>
        options.configFile
          .flatTraverse(file =>
            IO.blocking(Files.readAllBytes(file))
              .attempt
              .map(_.toOption.map(file -> _))
          )
          .flatMap {
            case Some((file, bytes)) =>
              envelopeTracing(options.referenceBuild, file, bytes)
                .getOrElse(
                  IO.pure(
                    log.TraceOptions
                      .fromConfig(Some(new String(bytes, "UTF-8")), options.referenceBuild)
                  )
                )
            case None => IO.pure(log.TraceOptions.fromConfig(None, options.referenceBuild))
          }
          .map(
            _.map(thresholds =>
              options.copy(log = options.log.copy(defaults = LogDefaults.Reference(thresholds)))
            )
          )

  /** The thresholds of an envelope configuration, under a build that reads one: cardano-config's
    * `resolveTracingConfiguration` (`src/Cardano/Configuration/File/Tracing.hs` 110-122 at
    * 6ab54503) of the tracing source the reader finds ([[cardanoconfig.Envelope.tracingSource]]),
    * which the node takes as it is. None names `mkConfiguration`; an object, its options over the
    * root's fallback alone; a path, the file it names against the configuration's directory,
    * canonicalised, read as trace-dispatcher reads it ([[tracingFile]]). A document the reader
    * refuses sets the fallback here: the start's reading of the configuration refuses it, in the
    * reader's words and order. `None` for a flat file or a build that reads none.
    */
  private[node] def envelopeTracing(
      build: ReferenceBuild,
      file: Path,
      bytes: Array[Byte]
  ): Option[IO[Either[ConfigError, Map[log.EventKind, log.Threshold]]]] =
    cardanoconfig.ConfigFormat
      .of(build)
      .flatMap(format =>
        xyz.kd5ujc.scarab.ledger.json.NativeJson
          .decodeStrict(xyz.kd5ujc.scarab.codec.Bytes.fromArray(bytes), format.repeatedKey)
          .toOption
          .filter(cardanoconfig.Envelope.classify)
          .map(document =>
            cardanoconfig.Envelope.tracingSource(format, file.toString, document) match
              case Left(_) | Right(None) => IO.pure(Right(log.TraceOptions.fallback))
              case Right(Some(cardanoconfig.Sections.TracingSource.Inline(options))) =>
                IO.pure(
                  xyz.kd5ujc.scarab.ledger.json.AesonFile
                    .toCirce(xyz.kd5ujc.scarab.ledger.json.JsonValue.Object(options))
                    .asObject
                    .fold(Right(log.TraceOptions.fallback))(
                      log.TraceOptions.thresholds(_, log.TraceOptions.Base.FallbackOnly, build)
                    )
                )
              case Right(Some(cardanoconfig.Sections.TracingSource.File(named))) =>
                beside(file.toAbsolutePath, named).fold(
                  refusal => IO.pure(Left(refusal)),
                  path =>
                    IO.blocking(canonical(path))
                      .flatMap(tracingFile(build, _, TracingRedirects))
                )
          )
      )

  /** The file `named` against the directory of `file` (`takeDirectory file </> named`); a name the
    * file system cannot hold is refused as a file that cannot be read.
    */
  private def beside(file: Path, named: String): Either[ConfigError, Path] =
    Either
      .catchOnly[InvalidPathException](
        Option(file.getParent).getOrElse(Path.of(".")).resolve(named)
      )
      .leftMap(e => ConfigError(ConfigProblem.FileRead(named, e)))

  /** `canonicalizePath` of an absolute `path` (directory 1.3.9.0, `System/Directory/OsPath.hs`):
    * the longest prefix of it that exists, with its links resolved, and the rest of it as written
    * but for its `.` components, which the final simplification drops, so that a missing directory
    * followed by `..` still names no file.
    */
  private def canonical(path: Path): Path =
    val count = path.getNameCount
    // from the whole path down to the root alone, which always exists
    (count to 0 by -1).iterator
      .map(n =>
        Either
          .catchNonFatal(
            (if n == 0 then path.getRoot else path.getRoot.resolve(path.subpath(0, n))).toRealPath()
          )
          .toOption
          .map(real =>
            (n until count).iterator
              .map(path.getName)
              .filterNot(_.toString == ".")
              .foldLeft(real)(_.resolve(_))
          )
      )
      .collectFirst { case Some(resolved) => resolved }
      .getOrElse(path)

  /** The redirects trace-dispatcher follows from one tracing file to the next. */
  private val TracingRedirects = 4

  /** A tracing configuration file as trace-dispatcher reads one (`readConfigurationInt`'s `go`,
    * trace-dispatcher 2.13.4 `src/Cardano/Logging/ConfigurationParser.hs` 226-232): an object whose
    * `HermodTracing` is a string names the next file, against this one's directory, up to four
    * times over; any other is read for its options over the root's fallback alone. The file is read
    * as JSON (YAML is #1002's gap).
    */
  private def tracingFile(
      build: ReferenceBuild,
      file: Path,
      redirects: Int
  ): IO[Either[ConfigError, Map[log.EventKind, log.Threshold]]] =
    IO.blocking(new String(Files.readAllBytes(file), "UTF-8")).attempt.flatMap {
      case Left(error) => IO.pure(Left(ConfigError(ConfigProblem.FileRead(file.toString, error))))
      case Right(text) =>
        io.circe.parser.parse(text) match
          case Left(failure) =>
            IO.pure(Left(ConfigError(ConfigProblem.JsonSyntax(file.toString, failure))))
          case Right(json) =>
            val top = json.asObject
            top.flatMap(_("HermodTracing")).flatMap(_.asString) match
              case Some(next) if redirects > 0 =>
                beside(file, next).fold(
                  refusal => IO.pure(Left(refusal)),
                  tracingFile(build, _, redirects - 1)
                )
              case Some(_) =>
                IO.pure(Left(ConfigError(ConfigProblem.TracingRedirects(file.toString))))
              case None =>
                IO.pure(
                  top
                    .toRight(ConfigError(ConfigProblem.ExpectedObject(file.toString, json)))
                    .flatMap(
                      log.TraceOptions.thresholds(_, log.TraceOptions.Base.FallbackOnly, build)
                    )
                )
    }

  /** The node's Antithesis assertions: with `--assertions-file`, recorded to that file, appended
    * to; without it, none. A file that cannot be written is said once, as an `error` line, and the
    * node goes on without them.
    */
  private def assertions(file: Option[Path])(using Log[IO]): Resource[IO, Assertions[IO]] =
    file.fold(Resource.pure[IO, Assertions[IO]](Assertions.noop[IO]))(path =>
      Assertions.recording[IO](
        Assertions.appending[IO](path),
        failure => Log[IO].emit[NodeEvent](NodeEvent.AssertionsFailed(path, failure))
      )
    )

  /** Replay has no verdict when the evaluator is unavailable, just as live adoption has none. A
    * stored block was adopted by an earlier run, so the chain cannot be rebuilt past a block the
    * node has no verdict on, and the node stops.
    */
  private[scarab] def startupFailure(error: NodeError): (NodeEvent, ExitCode) =
    startupFatal(error).fold((NodeEvent.Failed(error), ExitCode(1)))(faulted)

  /** The fault a failed start stops the node for, as a fault of the run would: none for an error
    * that only fails the start.
    */
  private[node] def startupFatal(error: NodeError): Option[Fatal] =
    SessionEnd.of(error) match
      case SessionEnd.Unavailable(unavailable) => Some(Fatal.Unavailable(unavailable))
      case SessionEnd.Unverifiable(defect)     => Some(Fatal.Unverifiable(defect))
      case SessionEnd.Returned | SessionEnd.NoMoreIntersection |
          SessionEnd.RolledBackPastIntersection(_) | SessionEnd.Failed(_) | SessionEnd.Rejected(_) |
          SessionEnd.Storage(_) | SessionEnd.Internal(_) | SessionEnd.Defect(_) |
          SessionEnd.Cancelled | SessionEnd.Stopped(_) =>
        None

  /** The node stops on `fault`: asserted unreachable, except for the stop for a clock moved back
    * further than the forger's rewind limit ([[ClockProblem.SystemClockMovedBack]]), which
    * cardano-node makes too. It is left out by its typed cause. The run's faults and the start's
    * come here, where they are logged as `fatal`.
    */
  private[node] def stopped(fault: Fatal)(using Assertions[IO]): IO[Unit] = fault match
    case Fatal.Internal(ClockProblem.SystemClockMovedBack(_, _)) => IO.unit
    case Fatal.Unavailable(_) | Fatal.Storage(_) | Fatal.Internal(_) | Fatal.Defect(_) |
        Fatal.Unverifiable(_) | Fatal.LeiosVoting(_) =>
      Assertions[IO].unreachable(Property.Unreachable.StoppedOnFault, Stop(fault))

  /** The reporter of the faults that stop the node ([[FatalReporter]]): the first is logged (`log`,
    * which offers the line and never waits for it to be written), then, in the step that runs once
    * the fault is claimed whatever becomes of the log, asserted ([[stopped]]) and handed to
    * `faulted`, which ends the run. A log that fails loses neither the assertion nor the stop.
    */
  private[node] def faultReporter(faulted: Deferred[IO, Fatal], log: Fatal => IO[Unit])(using
      Assertions[IO]
  ): IO[FatalReporter[IO]] =
    FatalReporter.create[IO](log, fault => stopped(fault).guarantee(faulted.complete(fault).void))

  /** A failure a loop beside the node ended with ([[Background.ending]]) stops the node: it goes to
    * `fatal`, the fatal sink, from a fiber of the resource's life (FIB-2).
    */
  private[node] def raised(fatal: Fatal => IO[Unit])(stopped: IO[Throwable]): Resource[IO, Unit] =
    stopped.flatMap(cause => fatal(Fatal.Defect(cause))).background.void

  /** `body`, a loop beside the node, for the life of the resource; its failure stops the node. */
  private[node] def lasting(fatal: Fatal => IO[Unit])(body: IO[Nothing]): Resource[IO, Unit] =
    Background.ending(body).flatMap(ended => raised(fatal)(ended.get))

  /** What the assertion of a stop reports: the fault, as the `fatal` line gives it. */
  private final case class Stop(fault: Fatal)

  private object Stop:
    given Encoder.AsObject[Stop] = Encoder.AsObject.instance(s =>
      JsonObject(
        "kind" -> s.fault.productPrefix.asJson,
        "message" -> s.fault.message.asJson,
        "exitCode" -> FaultExitCode(s.fault).code.asJson
      )
    )

  /** A ledger snapshot written, asserted from the storage's typed event. */
  private[node] def snapshots(using Assertions[IO]): StorageEvents[IO] = new StorageEvents[IO]:
    def emit(event: StorageEvent): IO[Unit] = event match
      case StorageEvent.SnapshotWritten(name, anchor, bytes, _) =>
        Assertions[IO].sometimes(
          Property.Sometimes.SnapshotWritten,
          true,
          JsonObject(
            "name" -> name.asJson,
            "slot" -> anchor.map(_.slot).asJson,
            "bytes" -> bytes.asJson
          )
        )
      case StorageEvent.FormatMigrated(_) | StorageEvent.ImmutableOpened(_) |
          StorageEvent.SnapshotSkipped(_, _) | StorageEvent.SnapshotRestored(_, _) |
          StorageEvent.SnapshotUnbound(_, _) | StorageEvent.SnapshotStarted(_) |
          StorageEvent.SnapshotFailed(_) | StorageEvent.SnapshotRefused(_, _, _) |
          StorageEvent.ReplayStarted(_, _) | StorageEvent.ReplayProgress(_, _, _) |
          StorageEvent.ReplayFinished(_, _, _) | StorageEvent.NetworkRecorded(_, _, _) |
          StorageEvent.VolatileOpened(_) | StorageEvent.ReceivedOpened(_) |
          StorageEvent.ReceivedTruncated(_) | StorageEvent.ReceivedInvalidFileNames(_) |
          StorageEvent.ReceivedBlockAlreadyHere(_) |
          StorageEvent.ReceivedReadmittedForgottenBlock(_) | StorageEvent.ScheduledGC(_, _) |
          StorageEvent.PerformedGC(_) | StorageEvent.ImmutableIncomplete(_) |
          StorageEvent.VolatileResumed(_, _, _) | StorageEvent.ShutdownSnapshot(_, _) |
          StorageEvent.SnapshotDeleted(_) | StorageEvent.SnapshotNotDeleted(_, _) |
          StorageEvent.CheckpointNotDeleted(_, _) =>
        IO.unit

  private def faulted(fatal: Fatal): (NodeEvent, ExitCode) =
    (NodeEvent.Faulted(fatal), FaultExitCode(fatal))

  /** Remove any stale or torn `utxo/live` directory under `dbDir` before `RocksUtxoStore.resource`
    * opens it. Every node start rebuilds the live RocksDB store from a checkpoint (`restore`) or
    * empties it (`reset`), so its prior content is never used, whereas a torn directory left by a
    * crash during a prior rebuild (such as a zero-length `CURRENT` or one naming a missing
    * manifest) would make `RocksDB.open` fail before recovery can run (#1156).
    *
    * Symbolic links are never followed: a symlinked `utxo` parent or `utxo/live` target is refused
    * with [[StorageError.Io]], and any symlink nested inside a real `utxo/live` directory is
    * unlinked without traversing its target.
    */
  private[node] def clearLiveUtxo[F[_]: Sync](
      dbDir: Path
  )(using Raise[F, StorageError]): F[Unit] =
    val utxoDir = dbDir.resolve("utxo")
    val liveDir = utxoDir.resolve("live")
    def readAttrs(p: Path): Either[StorageError, Option[BasicFileAttributes]] =
      Either
        .catchOnly[IOException](
          Files.readAttributes(p, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
        )
        .fold(
          {
            case _: NoSuchFileException => Right(None)
            case err                    => Left(StorageError.Io(p.toString, err))
          },
          attrs => Right(Some(attrs))
        )
    def deleteTree(root: Path): Either[StorageError, Unit] =
      Either
        .catchOnly[IOException] {
          val _ = Files.walkFileTree(
            root,
            new SimpleFileVisitor[Path]:
              override def visitFile(
                  file: Path,
                  attrs: BasicFileAttributes
              ): FileVisitResult =
                Files.delete(file)
                FileVisitResult.CONTINUE

              override def postVisitDirectory(
                  dir: Path,
                  error: IOException
              ): FileVisitResult =
                super.postVisitDirectory(dir, error)
                Files.delete(dir)
                FileVisitResult.CONTINUE
          )
        }
        .leftMap(StorageError.Io(root.toString, _))
    Sync[F]
      .blocking {
        readAttrs(utxoDir).flatMap {
          case None => Right(())
          case Some(attrs) if attrs.isSymbolicLink =>
            Left(
              StorageError.Io(
                utxoDir.toString,
                new IOException(s"refusing to traverse symbolic link: $utxoDir")
              )
            )
          case Some(attrs) if !attrs.isDirectory =>
            Left(
              StorageError.Io(
                utxoDir.toString,
                new IOException(s"not a directory: $utxoDir")
              )
            )
          case Some(_) =>
            readAttrs(liveDir).flatMap {
              case None => Right(())
              case Some(attrs) if attrs.isSymbolicLink =>
                Left(
                  StorageError.Io(
                    liveDir.toString,
                    new IOException(s"refusing to clear symbolic link: $liveDir")
                  )
                )
              case Some(attrs) if !attrs.isDirectory =>
                Left(
                  StorageError.Io(
                    liveDir.toString,
                    new IOException(s"not a directory: $liveDir")
                  )
                )
              case Some(_) =>
                deleteTree(liveDir)
            }
        }
      }
      .attempt
      .flatMap {
        case Right(Right(())) => Sync[F].unit
        case Right(Left(err)) => Raise[F, StorageError].raise(err)
        case Left(err) => Raise[F, StorageError].raise(StorageError.Io(liveDir.toString, err))
      }

  /** The UTxO store, its warm tier if it has one, and where the checkpoints that keep it in step
    * with the snapshots live (none: the store is in memory and nothing is kept). The backing itself
    * ([[backing]]) is of the form of the chain's state. A store on disk clears any prior
    * `utxo/live` directory first ([[clearLiveUtxo]], #1156), has a warm tier of `--utxo-warm-mb` in
    * front of it ([[WarmUtxoStore]], none for 0) and reads the queued blocks' entries ahead through
    * it ([[ReadAheadStore]], #1484): the read-ahead store is the only handle on the store the node
    * keeps, so that every change of the store passes the tier. One in memory has no disk to wait
    * on, and has neither.
    */
  private[node] def utxoBacking(options: Options)(using
      Handle[IO, NodeError]
  ): Resource[
    IO,
    (ReadAheadStore[IO], Option[WarmUtxoStore[IO]], Option[fs2.io.file.Path])
  ] =
    val kind = options.utxoStore.getOrElse(if options.db.isDefined then "rocksdb" else "memory")
    (kind, options.db) match
      case ("rocksdb", Some(dir)) =>
        val root = fs2.io.file.Path.fromNioPath(dir) / "utxo"
        for
          budget <- Resource.eval(
            options.utxoWarmMb.fold(
              IO(Runtime.getRuntime.maxMemory).map(WarmUtxoStore.Budget.forHeap)
            )(mib => IO.pure(WarmUtxoStore.Budget.mib(mib)))
          )
          _ <- Resource.eval(clearLiveUtxo[IO](dir))
          rocks <- RocksUtxoStore
            .resource[IO](root / "live", options.utxoCacheMb.toLong * 1024 * 1024)
          warm <- Resource.eval(
            if budget.bytes > 0 then WarmUtxoStore[IO](rocks, budget).map(Some(_))
            else IO.pure(None)
          )
          reads <- ReadAheadStore.resource[IO](warm.getOrElse(rocks))
        yield (reads, warm, Option(root / "checkpoints"))
      case (_, db) =>
        val root =
          db.fold(fs2.io.file.Path("utxo-memory"))(d => fs2.io.file.Path.fromNioPath(d) / "utxo")
        Resource
          .eval(MemoryUtxoStore[IO].flatMap(ReadAheadStore.idle[IO](_)))
          .map((_, None, db.map(_ => root / "checkpoints")))

  /** The backing of the UTxO set of the chain's state. */
  private def backing(
      store: UtxoStore[IO],
      checkpoints: Option[fs2.io.file.Path]
  ): StateBacking[IO, MirrorState] =
    checkpoints.fold(StateBacking.none[IO, MirrorState])(new UtxoBacking[IO, MirrorState](store, _))

  /** `run` of the options with the official files of `--network`, opened by `open`, named as
    * `--config` and `--topology` name theirs, inside the scope that holds them open: the whole of
    * `run` reads them where they are built in, a SIGHUP's reload included, and they are closed once
    * it ends. Without `--network`, `run` of the options as they are, nothing opened. `runFollow`
    * runs the node through it with the files built into the node ([[OfficialNetwork.files]]), and
    * `OfficialNetworkSuite` with a JAR of its own, so the scope the suite checks is the node's.
    */
  private[node] def official[A](
      options: Options,
      open: OfficialNetwork => Resource[IO, OfficialFiles]
  )(run: Options => IO[A]): IO[A] =
    options.network.fold(run(options))(network =>
      open(network).use(files =>
        run(
          options.copy(
            configFile = Some(files.config(options.referenceBuild)),
            topologyFile = Some(files.topology)
          )
        )
      )
    )

  /** The node configuration and topology the options point to, and the options completed from them:
    * the roots of `--peer` and of the topology, and, with `--config`, the socket, database and
    * mempool capacity the file names are the defaults of the flags.
    */
  private[node] def configured(
      options: Options
  ): Either[ConfigError, (Options, NodeSetup, Option[Topology])] =
    for
      setup <- nodeSetup(options)
      read <- readTopology(options, setup)
      done <- completed(options, setup, read.map(_.topology))
    yield done

  /** The node configuration and genesis the options point to. Those of `--network` are read once
    * [[official]] has named them as `--config` would. A gRPC server without the node's socket is
    * refused here, before a genesis is read or a socket touched, as the reference's
    * `makeNodeConfiguration` refuses it.
    */
  private[node] def nodeSetup(options: Options): Either[ConfigError, NodeSetup] =
    options.configFile match
      case Some(file) =>
        for
          read <- NodeSetup.readConfigFile(options.referenceBuild)(file, configCommandLine(options))
          config = read.config
          _ <- config.settings.rpc
            .withNodeSocket(read.rpcSocket(options.localSocket))
            .leftMap(_.refusal)
          setup <- NodeSetup.fromConfig(options.referenceBuild)(config, file, options.genesisDir)
          _ <- submissionLogic(setup)
        yield setup
      case None =>
        options.genesisDir
          .toRight(
            ConfigError(
              ConfigProblem.RequiredOneOf(Set("--config", "--genesis-dir", "--network"))
            )
          )
          .flatMap(NodeSetup.fromDirectory(options.referenceBuild))
          .flatTap(submissionLogic)

  /** The transaction submission window, which the reference checks as its node kernel starts, once
    * the configuration and the genesis files are read, and stops for: here before the database is
    * opened ([[TxSubmissionLogic.checked]]).
    */
  private def submissionLogic(setup: NodeSetup): Either[ConfigError, Unit] =
    setup.config.settings.node12.txSubmission.checked
      .leftMap(e => ConfigError(ConfigProblem.Ancillary(e)))

  /** The command line as cardano-config's `parseCliArgs` reads the flags the node shares with it,
    * against which an envelope configuration is resolved ([[NodeSetup.readConfigFile]]): the
    * database and socket paths, the forging credentials and `--start-as-non-producing-node`. The
    * node has no gRPC flags.
    */
  private[node] def configCommandLine(options: Options): cardanoconfig.Resolve.CommandLine =
    import cardanoconfig.Resolve.{Credentials, KesSource}
    cardanoconfig.Resolve.CommandLine(
      options.db.map(path => cardanoconfig.Sections.DatabasePaths.Single(path.toString)),
      options.localSocket,
      options.forge.fold(Credentials.empty)(files =>
        Credentials.empty.copy(
          shelleyKes = Some(KesSource.KeyFile(files.kesSkey.toString)),
          shelleyVrfKey = Some(files.vrfSkey.toString),
          shelleyOperationalCertificate = Some(files.opCert.toString),
          shelleyBlsKey = files.blsSkey.map(_.toString)
        )
      ),
      Option.when(options.startAsNonProducingNode)(true),
      None,
      None
    )

  /** The top-level keys of the configuration the node does not read, which it reports at start for
    * a genesis directory's configuration (`--genesis-dir` alone), its own way to be configured. A
    * `--config` file is read as cardano-node 11.1.3 reads it, which reports none.
    */
  private[node] def ignoredKeysReported(
      options: Options,
      setup: NodeSetup
  ): Option[cats.data.NonEmptyList[String]] =
    options.configFile.fold(cats.data.NonEmptyList.fromList(setup.config.ignoredKeys))(_ => None)

  /** The node-to-client socket path: `--local-socket`, else, with `--config`, the file's
    * `SocketPath`, as it was written (the reference's `ncSocketPath`, not normalised).
    */
  private[node] def socketPath(options: Options, setup: NodeSetup): Option[String] =
    options.localSocket.orElse(
      Option.when(options.configFile.isDefined)(setup.config.settings.socketPath).flatten
    )

  /** The options completed from the configuration `setup` and the `topology` read from the file
    * they point to ([[readTopology]]).
    */
  private[node] def completed(
      options: Options,
      setup: NodeSetup,
      topology: Option[Topology]
  ): Either[ConfigError, (Options, NodeSetup, Option[Topology])] =
    for
      _ <- outboundLimitFits(options, setup)
      (roots, snapshot) <- topologyRoots(options, setup, topology)
      settings = setup.config.settings
      fromFile = options.configFile.isDefined
      // `run`'s default database comes after the file's, as the reference's defaults come before
      // its configuration file (`defaultPartialNodeConfiguration <> configYamlPc <> cmdPc`,
      // cardano-node 11.1.3 `Run.hs` 212-217)
      database = options.db
        .orElse(Option.when(fromFile)(settings.databasePath).flatten.map(Path.of(_)))
        .orElse(
          options.command.defaultDatabase.map(defaultPath =>
            options.plutusVm match
              case PlutusVm.Scarab => defaultPath
              case PlutusVm.Scalus => Path.of(PlutusVmDatabase.DefaultScalusDatabase)
          )
        )
    yield (
      options.copy(
        roots = Some(roots),
        snapshot = snapshot,
        db = database,
        localSocket = socketPath(options, setup),
        mempoolBytes = options.mempoolBytes.orElse(
          Option.when(fromFile)(settings.mempoolCapacityBytes).flatten
        )
      ),
      setup,
      topology
    )

  /** The network configuration in force, the reference's variables (cardano-node 11.1.3 `Run.hs`
    * 367-372): the topology's roots with the snapshot file they name, and the peer snapshot written
    * last.
    */
  private[node] final case class NetworkConfig(
      roots: PeerNetwork.Roots,
      snapshot: Option[LedgerPeerSnapshot[LedgerRelay]]
  )

  /** How a SIGHUP's reload of the network configuration ended ([[reloadNetwork]]). Where it stops
    * short, the reference's handler ends on an exception and does nothing after it.
    */
  private[node] enum NetworkReload:
    /** It got to its end. */
    case Completed

    /** The topology could not be read or used: nothing changed. */
    case TopologyRefused

    /** The new topology is installed and the snapshot refused: the snapshot in force stays. */
    case SnapshotRefused

  /** A SIGHUP's reload of the network configuration, as the reference's handlers do it
    * (cardano-node 11.1.3, `cardano-node/src/Cardano/Node/Run.hs` 419-430 before consensus has
    * initialised, 603-612 after): the topology read again and installed
    * (`updateTopologyConfiguration`, 673-703), then, on its own, the peer snapshot it names
    * (`updateLedgerPeerSnapshot` in `phase`, 705-757). `network` holds the configuration in force,
    * the reference's variables (367-372); `install` hands the network a new topology, and `write` a
    * new snapshot.
    *
    *   - A topology that cannot be read or used is logged and changes nothing, and the snapshot is
    *     not read again: the reference's `readTopologyFileOrError` calls `error`, which the `try`
    *     for a `FatalError` there does not catch (684-689; checked by running, 2026-11-17). A
    *     `peerSnapshotFile` the JDK cannot make a path of is refused the same way (#953).
    *   - The new topology is installed, once, before the snapshot is read, as the reference writes
    *     the topology's variables (697-702) before it reads the file. Then the snapshot is read
    *     again ([[PeerSnapshot.use]]): what was read is said ([[snapshotSaid]]), and the snapshot
    *     it gives is written, `None` included, whether it changed or not (757); a refusal (any in
    *     [[SnapshotPhase.Startup]], one older than `useLedgerAfterSlot` in
    *     [[SnapshotPhase.Runtime]]) is logged and writes nothing, so the snapshot in force stays
    *     (721, 755).
    *
    * Without `--topology` there is nothing to read again. The roots are read with the command
    * line's own peers (`cliPeers`) and the topology read again, so a peer removed from the topology
    * does not stay.
    */
  private[node] def reloadNetwork(
      options: Options,
      cliPeers: List[SocketAddress[Host]],
      loaded: NodeSetup,
      phase: SnapshotPhase,
      network: Ref[IO, NetworkConfig],
      install: PeerNetwork.Roots => IO[Unit],
      write: Option[LedgerPeerSnapshot[LedgerRelay]] => IO[Unit]
  )(using Log[IO]): IO[NetworkReload] =
    val reread = options.copy(peers = cliPeers)
    def refused(what: String, error: ConfigError, outcome: NetworkReload): IO[NetworkReload] =
      Log[IO]
        .emit[NodeEvent](
          NodeEvent.Library("scarab.topology", Severity.Warning, s"$what: ${error.message}", None)
        )
        .as(outcome)
    def snapshotRead(topology: PeerNetwork.Roots): IO[NetworkReload] =
      network.update(_.copy(roots = topology)) *> install(topology) *>
        IO.blocking(ledgerPeerSnapshot(topology, loaded, phase, options.referenceBuild)).flatMap {
          case Left(refusal) =>
            refused(
              "peer snapshot reload refused, the snapshot in force is kept",
              ConfigError(ConfigProblem.PeerSnapshot(refusal)),
              NetworkReload.SnapshotRefused
            )
          case Right(use) =>
            snapshotSaid(use) *> network.update(_.copy(snapshot = use.snapshot)) *>
              write(use.snapshot).as(NetworkReload.Completed)
        }
    options.topologyFile.fold(IO.pure(NetworkReload.Completed)) { _ =>
      (for
        read <- EitherT(IO.blocking(readTopology(reread, loaded)))
        _ <- EitherT.liftF(noticed(read))
        topology <- EitherT.fromEither[IO](networkRoots(reread, read.map(_.topology)))
      yield topology).foldF(
        refused("topology reload refused", _, NetworkReload.TopologyRefused),
        snapshotRead
      )
    }

  /** What was made of a peer snapshot file just read, said once where it is read, at start-up and
    * at a reload, as the reference traces `LedgerPeerSnapshotLoaded` where it reads the file
    * (`Run.hs` 746-753): `snapshotLoaded`, or `snapshotIgnored` for a file Praos mode could not
    * read. Nothing for no file, or a dropped one, of which the reference says nothing either.
    */
  private def snapshotSaid(use: SnapshotUse)(using Log[IO]): IO[Unit] =
    def said(trace: LedgerPeersTrace) = Log[IO].emit[NodeEvent](NodeEvent.LedgerPeers(trace))
    use match
      case SnapshotUse.Loaded(s)      => said(LedgerPeersTrace.SnapshotLoaded(s.slot, s.pools.size))
      case SnapshotUse.Ignored(error) => said(LedgerPeersTrace.SnapshotIgnored(error))
      case SnapshotUse.Dropped(_) | SnapshotUse.Unused => IO.unit

  /** What the reading of the topology said of it, each as the reference traces it. */
  private def noticed(read: Option[TopologyNotice.Read])(using Log[IO]): IO[Unit] =
    read.toList
      .flatMap(_.notices)
      .traverse_(n => Log[IO].emit[NodeEvent](NodeEvent.NetworkConfigUpdate(n)))

  /** The network configuration at start-up, in the order of the reference's `handleSimpleNode`
    * (cardano-node 11.1.3, `cardano-node/src/Cardano/Node/Run.hs` 349-379): the topology and what
    * its reading says of it, the warning of a producer with peer sharing on (360-366), then the
    * roots and the peer snapshot, whose refusal stops the start. The options completed, as
    * [[completed]] makes them.
    */
  private[node] def networkAtStart(requested: Options, setup: NodeSetup)(using
      Log[IO]
  ): IO[Either[ConfigError, (Options, NodeSetup, Option[Topology])]] =
    EitherT(IO.blocking(readTopology(requested, setup)))
      .semiflatTap(noticed)
      .semiflatTap(_ =>
        Log[IO]
          .emit[NodeEvent](NodeEvent.PeerSharingOnProducer)
          .whenA(
            PeerSharingWarning.due(
              NodeRole.of(requested.forge),
              setup.config.settings.peerSharingEnabled(requested.forge.isDefined)
            )
          )
      )
      .flatMapF(read => IO.blocking(completed(requested, setup, read.map(_.topology))))
      .semiflatTap((options, _, _) => snapshotSaid(options.snapshot))
      .value

  /** The topology file as the reference's `readTopologyFile` reads it (cardano-node 11.1.3,
    * `cardano-node/src/Cardano/Node/Configuration/TopologyP2P.hs` 53-108): parsed and checked
    * ([[Topology.read]]), then what the consensus mode and the node's role call for, and in Genesis
    * mode without its bootstrap peers ([[TopologyNotice.read]]). None without `--topology`.
    */
  private[node] def readTopology(
      options: Options,
      setup: NodeSetup
  ): Either[ConfigError, Option[TopologyNotice.Read]] =
    options.topologyFile.traverse(
      Topology
        .read(_)
        .map(
          TopologyNotice.read(_, setup.config.settings.consensusMode, NodeRole.of(options.forge))
        )
    )

  /** The topology read from the file the options point to and its roots, the snapshot read, before
    * any running network state changes.
    */
  private[node] def topologyRoots(
      options: Options,
      setup: NodeSetup
  ): Either[ConfigError, (Option[Topology], PeerNetwork.Roots)] =
    for
      read <- readTopology(options, setup)
      topology = read.map(_.topology)
      (roots, _) <- topologyRoots(options, setup, topology)
    yield (topology, roots)

  /** The roots of the `topology` read ([[readTopology]]), with the peers of the command line, and
    * the peer snapshot of the file it names, as at start-up: [[networkRoots]], then the snapshot
    * ([[ledgerPeerSnapshot]]), whose refusal stops the start.
    */
  private[node] def topologyRoots(
      options: Options,
      setup: NodeSetup,
      topology: Option[Topology]
  ): Either[ConfigError, (PeerNetwork.Roots, SnapshotUse)] =
    networkRoots(options, topology).flatMap(roots =>
      ledgerPeerSnapshot(roots, setup, SnapshotPhase.Startup, options.referenceBuild)
        .bimap(r => ConfigError(ConfigProblem.PeerSnapshot(r)), roots -> _)
    )

  /** The roots of the `topology` read ([[readTopology]]), with the peers of the command line, and
    * the peer snapshot file it names: what the reference's `updateTopologyConfiguration` writes
    * (`Run.hs` 694-702); the snapshot is not among them. A topology that names no peer at all is
    * not refused, as the reference does not refuse one (its own
    * `testnet-template-topology-empty-p2p.json` is such a file).
    */
  private[node] def networkRoots(
      options: Options,
      topology: Option[Topology]
  ): Either[ConfigError, PeerNetwork.Roots] =
    // `peerSnapshotFile` is relative to the topology file, as the reference reads it. A name the
    // JDK cannot make a path of (NUL, or a character its file-name encoding cannot encode) is a
    // typed refusal, not an exception, so a SIGHUP reload refuses it as any other topology (#953)
    (for
      file <- options.topologyFile
      name <- topology.flatMap(_.peerSnapshotFile)
    yield Either
      .catchOnly[InvalidPathException](file.resolveSibling(name))
      .leftMap(e => ConfigError(ConfigProblem.InvalidPath(name, e)))).sequence
      .map(file => PeerNetwork.roots(options.peers, topology).copy(snapshotFile = file))

  /** The connection manager's limits: those the command line and the configuration state, and the
    * configured idle and time-wait timeouts.
    */
  private[node] def connectionLimits(
      options: Options,
      settings: ConfigSettings,
      seed: Long
  ): ConnectionManager.Limits =
    ConnectionManager.Limits(
      accepted = options.accepted(settings),
      outbound = options.outboundLimit(settings),
      timeWait = settings.node12.timeWait,
      outboundIdle = settings.protocolIdleTimeout,
      seed = seed
    )

  /** The responder side of every connection, accepted or dialled. */
  private[node] def responderSettings(
      options: Options,
      settings: ConfigSettings,
      bundle: HotBundle
  ): NodeToNodeServer.Settings =
    NodeToNodeServer.Settings(
      protocolIdleTimeout = settings.protocolIdleTimeout,
      mux = Mux.Config(
        role = Mux.Role.Responder,
        ingress = IngressLimits.ofWindow(options.referenceBuild, options.chainSyncWindow.high)
      ),
      chainSync = ChainSyncServer.Settings(idle = settings.node12.chainSyncIdle),
      transactions = TxSubmissionServer.Settings(
        initDelay = settings.node12.txSubmissionInitDelay,
        bodiesPerRequest = TxSubmissionServer.bodiesPerRequest(options.referenceBuild)
      ),
      offerPeerSharing = settings.peerSharingEnabled(options.forge.isDefined),
      maxVersion = settings.maxNtnVersion(bundle.versions),
      peerSharing = PeerSharingServer.Settings(PeerSharing.Limits.of(options.referenceBuild)),
      bundle = bundle
    )

  /** The governor's targets: the deadline ones (the defaults of the node's role with the
    * configuration's `TargetNumberOf...`) and the sync ones (`SyncTargetNumberOf...`), or why they
    * are not sane.
    */
  private[node] def governorTargets(
      options: Options,
      setup: NodeSetup
  ): Either[ConfigError, (Targets, Targets)] =
    val defaults = if options.forge.isDefined then Targets.blockProducer else Targets.relay
    (
      setup.config.settings.peerTargets(defaults),
      setup.config.settings.syncTargets(Targets.sync)
    ).tupled

  /** The outbound limit in force, refused below the counted dials the governor uses at once
    * ([[OutboundLimit.Needed]]): its largest established target and its largest established target
    * of big ledger peers. Local roots are left out of the limit, so the topology does not enter it,
    * and a topology reload is never refused for it. Without a limit nothing is checked.
    */
  private[node] def outboundLimitFits(
      options: Options,
      setup: NodeSetup
  ): Either[ConfigError, OutboundLimit] =
    options.outboundLimit(setup.config.settings) match
      case OutboundLimit.Unlimited => Right(OutboundLimit.Unlimited)
      case limit @ OutboundLimit.AtMost(_) =>
        governorTargets(options, setup).flatMap { (deadline, sync) =>
          limit
            .fits(OutboundLimit.Needed.of(deadline, sync, setup.config.settings.consensusMode))
            .leftMap(below =>
              ConfigError(
                ConfigProblem.OutboundLimitBelowTargets(
                  below.limit.value,
                  below.needed.established,
                  below.needed.establishedBig
                )
              )
            )
        }

  /** The peer snapshot of the file `roots` name, as the reference's `updateLedgerPeerSnapshot`
    * reads it in `phase` (`Run.hs` 705-757; [[PeerSnapshot.use]]) with the aeson of `build`, or why
    * it is refused: the snapshot in force then stays.
    */
  private[node] def ledgerPeerSnapshot(
      roots: PeerNetwork.Roots,
      setup: NodeSetup,
      phase: SnapshotPhase,
      build: ReferenceBuild
  ): Either[PeerSnapshotRefusal, SnapshotUse] =
    given ReferenceBuild = build
    PeerSnapshot.use(
      roots.snapshotFile,
      setup.genesis.networkMagic,
      roots.ledger,
      setup.config.settings.consensusMode,
      phase
    )

  /** The native libraries the JVM is going to load, checked before anything evaluates a script:
    * `jblst` for Leios certificates and the own evaluator's BLS12-381 builtins (ADR 0012, ADR 0025,
    * ADR 0027), always checked at start-up; and `libscalus_crypto` lazily only when `--plutus-vm
    * scalus` is selected (ADR 0020, amendment of 2026-12-14), so `--plutus-vm scarab` stays
    * independent of `scalus-crypto-jni`. Each report is logged; a refusal is a
    * [[NativeLibraryError]].
    */
  private[node] def nativeLibrary(plutusVm: PlutusVm)(using
      Handle[IO, NodeError],
      Log[IO]
  ): IO[Unit] =
    val checkBlst =
      Handle
        .allow[BlstProblem](Blst.verify[IO])
        .rescue(problem =>
          Handle[IO, NodeError]
            .raise[NodeError, BlstReport](NativeLibraryError(NativeLibraryProblem.Bls(problem)))
        )
        .flatMap(report => Log[IO].emit[NodeEvent](NodeEvent.Blst(report)))
    val checkScalusCrypto =
      plutusVm match
        case PlutusVm.Scarab => IO.unit
        case PlutusVm.Scalus =>
          Handle
            .allow[NativeCryptoProblem](ScalusNativeCrypto.verify[IO])
            .rescue(problem =>
              Handle[IO, NodeError].raise[NodeError, NativeCryptoReport](
                NativeLibraryError(NativeLibraryProblem.PlutusCrypto(problem))
              )
            )
            .flatMap(report => Log[IO].emit[NodeEvent](NodeEvent.PlutusCrypto(report)))
    checkBlst *> checkScalusCrypto

  /** A start that fails says why on standard error as well as in the log, as the reference's
    * top-level handler does before it exits with 1 (cardano-node 11.1.3,
    * `cardano-node/src/Cardano/Node/Handlers/TopLevel.hs` 190-195). The write is waited for at most
    * [[FailedStartBound]], then abandoned, never cancelled or joined, as the log's own summary at
    * its closing is (ADR 0028): a stderr nobody reads does not keep the process from its end. It
    * takes its turn with what else writes to stderr ([[log.StandardStream]]).
    */
  private[node] def failedStart(text: String): IO[Unit] =
    StallDiagnostics.bounded[IO](FailedStartBound)(
      IO.blocking(StandardStream.errorln(s"scarab: $text"))
    )

  /** How long a failed start's line waits for stderr: the bound of the log's summary. */
  private val FailedStartBound = 1.second

  /** The node's own address from `--listen`, resolved once before any socket is opened: the
    * listener binds to it, and outbound connections in `InitiatorAndResponder` mode are bound to it
    * ([[NodeAddresses]]). An IPv6 address is refused here, before any bind (an approved deviation,
    * issue 854; [[NodeAddresses.listening]]).
    */
  private def nodeAddress(
      address: SocketAddress[Host]
  ): IO[Either[ConfigError, Listening]] =
    def refused(cause: TcpSocketError) =
      ConfigError(ConfigProblem.ListenAddress(address.toString, cause))
    ConnectionManager.resolve[IO](address).attempt.flatMap {
      case Right(resolved) =>
        IO.pure(
          NodeAddresses
            .listening(resolved)
            .bimap(refused, Listening(resolved, _))
        )
      case Left(e: java.io.IOException) =>
        IO.pure(Left(refused(TcpSocketError.Failed(SocketStep.Resolve(address.host), Errno.of(e)))))
      case Left(other) => IO.raiseError(other)
    }

  /** Where the node listens for node-to-node connections, and its own addresses for the outbound
    * ones.
    */
  private final case class Listening(address: SocketAddress[IpAddress], own: NodeAddresses)

  private def follow(requested: Options, logDropped: IO[Map[Sink, Long]], startedAt: StartFloor)(
      using
      Handle[IO, NodeError],
      Log[IO],
      Assertions[IO]
  ): IO[ExitCode] =
    def admitted[A](result: Either[ConfigError, A]): IO[A] =
      result.fold(e => Handle[IO, NodeError].raise[NodeError, A](e), IO.pure)
    // the VRF key's permissions, then the credentials: before the sockets, the topology and the
    // database, as the reference's `runNode` reads them before `handleSimpleNode` (`Run.hs` 193-201).
    // The key lock, which the reference does not have, is taken just before them and held until the
    // node ends, so a second instance reads no key file ([[KeyGuard.credentials]])
    def credentials(files: ForgeFiles)(using
        xyz.kd5ujc.scarab.storage.DatabaseOwnership.Locks[IO]
    ): Resource[IO, PoolCredentials] =
      KeyGuard.credentials[IO](
        files.vrfSkey,
        files.kesSkey,
        files.opCert,
        requested.keyLock,
        files.blsSkey
      )
    // the stale socket goes once the configuration is read, before the topology and the database,
    // as the reference's `gatherConfiguredSockets` (`Run.hs` 317-324)
    def removedStale(setup: NodeSetup): IO[Either[SocketConfigError, Unit]] =
      Handle
        .allow[SocketConfigError](
          socketPath(requested, setup)
            .traverse_(LocalServer.removeStale(LocalSockets.jdk[IO], _))
            .map(_.asRight[SocketConfigError])
        )
        .rescue(error => IO.pure(error.asLeft[Unit]))
    // the start once the setup's names are taken
    def startFrom(setup: NodeSetup, startedAt: StartFloor)(using
        xyz.kd5ujc.scarab.storage.DatabaseOwnership.Locks[IO]
    ): IO[ExitCode] = for
      layout <- referenceLayout(
        requested.referenceBuild,
        setup.config.settings.experimentalHardForksEnabled
      )
      code <- requested.forge.traverse(credentials).use { pool =>
        for
          listening <- listenAddress(requested, setup.config.settings)
            .traverse(nodeAddress(_).flatMap(admitted))
          removal <- removedStale(setup)
          code <- removal.fold(
            error =>
              Log[IO].emit[NodeEvent](NodeEvent.SocketConfigError(error)) *>
                failedStart(error.message).as(ExitCode.Error),
            _ =>
              networkAtStart(requested, setup)
                .flatMap(admitted)
                .flatMap((rawOptions, setup, topology) =>
                  rawOptions.db
                    .traverse(db =>
                      xyz.kd5ujc.scarab.storage.DatabaseOwnership
                        .resolve[IO](fs2.io.file.Path.fromNioPath(db))
                    )
                    .flatMap { resolvedDb =>
                      val options =
                        resolvedDb.fold(rawOptions)(d => rawOptions.copy(db = Some(d.toNioPath)))
                      // the endorser-block store a Leios build's rules read, in the database directory
                      // the run opens (its `--db` or the configuration's), before any store opens
                      admitted(
                        LeiosStorage.follows(
                          options.referenceBuild,
                          options.db.map(fs2.io.file.Path.fromNioPath)
                        )
                      ).flatMap(leiosStore =>
                        started(
                          options,
                          setup,
                          topology,
                          requested.peers,
                          pool,
                          layout,
                          listening,
                          leiosStore,
                          logDropped,
                          startedAt
                        )
                      )
                    }
                )
          )
        yield code
      }
    yield code
    for
      _ <- nativeLibrary(requested.plutusVm)
      vmSelection = requested.plutusVm match
        case PlutusVm.Scarab => PlutusVmSelection.Scarab
        case PlutusVm.Scalus =>
          PlutusVmSelection.Scalus(
            ScalusSupport.eligibilityFor(PlutusReleases.of(requested.referenceBuild))
          )
      _ <- Log[IO].emit[NodeEvent](NodeEvent.PlutusVmChosen(vmSelection))
      // which official set `--network` reads, before any of its files is
      _ <- requested.network.traverse_(network =>
        Log[IO].emit[NodeEvent](NodeEvent.OfficialConfiguration(network, requested.referenceBuild))
      )
      // the configuration, then the VRF key's permissions, then the genesis and the credentials
      // (`Run.hs` 183-201)
      // what reading it had to say, on stdout as the reference's early tracer writes it (`Run.hs`
      // 203-205 at 206291115)
      _ <- requested.configFile.traverse_(file =>
        IO.blocking(
          NodeSetup.readConfigFile(requested.referenceBuild)(file, configCommandLine(requested))
        ).flatMap(admitted)
          .flatMap(_.report.traverse_(IO.println))
      )
      _ <- requested.forge.traverse_(files =>
        KeyGuard.permissions[IO](files.vrfSkey, Log.sink[ForgeEvents, ForgeEvent, IO])
      )
      setup <- IO.blocking(nodeSetup(requested)).flatMap(admitted)
      _ <- ignoredKeysReported(requested, setup).traverse_(keys =>
        Log[IO].emit[NodeEvent](NodeEvent.ConfigKeysIgnored(keys))
      )
      encoding <- CommandLine.encoding[IO]
      // the file names of the configuration the setup was read from, under the owner's rule for
      // names (#953), before any is used to remove or make a file: the configuration's text is
      // decoded leniently, so a byte that is not UTF-8 reads as U+FFFD. The genesis files it names
      // are only read, and their hashes checked, before this. Allocates one process-owned lease
      // coordinator shared by KES key and database locks (EFF-4).
      code <- NameError
        .among(setup.config.fileNames, encoding)
        .fold(
          xyz.kd5ujc.scarab.storage.DatabaseOwnership.Locks
            .resource[IO]
            .use(dbLocks => startFrom(setup, startedAt)(using dbLocks))
        )(refused)
    yield code

  /** The reference build the node mirrors, logged with its pins, and a warning when an unstable
    * build runs without `ExperimentalHardForksEnabled`; then the codec of its layout.
    */
  private def referenceLayout(build: ReferenceBuild, experimentalHardForksEnabled: Boolean)(using
      Log[IO]
  ): IO[ReferenceLayout] =
    Log[IO].emit[NodeEvent](NodeEvent.ReferenceBuildChosen(build)) *>
      Log[IO]
        .emit[NodeEvent](NodeEvent.UnstableReferenceBuild(build))
        .whenA(ReferenceBuildFlag.warns(build, experimentalHardForksEnabled))
        .as(ReferenceBuildFlag.layout(build))

  /** The database ownership lock, Scalus VM admission check, storage preflight and network-identity
    * admission, and durable Scalus VM marker that every node startup opens before touching storage
    * (ADR 0027, amendment of 2026-12-14).
    */
  private[node] def databaseResources(options: Options, setup: NodeSetup)(using
      Handle[IO, NodeError],
      xyz.kd5ujc.scarab.storage.DatabaseOwnership.Locks[IO]
  ): Resource[IO, Unit] =
    val resolvedDb = Resource.eval(
      options.db.traverse(db =>
        xyz.kd5ujc.scarab.storage.DatabaseOwnership.resolve[IO](fs2.io.file.Path.fromNioPath(db))
      )
    )
    resolvedDb.flatMap { dbOpt =>
      val ownership = dbOpt.fold(Resource.unit[IO])(db =>
        xyz.kd5ujc.scarab.storage.DatabaseOwnership.resource[IO](db)
      )
      val admitVm = Resource.eval(
        dbOpt.traverse_(db => PlutusVmDatabase.admit[IO](db.toNioPath, options.plutusVm))
      )
      val compatible = Resource.eval(
        dbOpt.traverse_(db =>
          ChainStorage
            .preflight[IO](
              db,
              Some(setup.identity),
              options.adoptLegacyNetworkIdentity,
              setup.genesis.geometry.byron.epochSlots,
              referenceBuild = Some(options.referenceBuild)
            )
            .flatMap(admission =>
              NetworkIdentityFile.admit[IO](
                db,
                setup.identity,
                admission
              )
            )
        )
      )
      val markVm = Resource.eval(
        dbOpt.traverse_(db => PlutusVmDatabase.mark[IO](db.toNioPath, options.plutusVm))
      )
      ownership *> admitVm *> compatible *> markVm
    }

  /** The node from its completed options on: the database, the stores and the run. */
  private def started(
      options: Options,
      setup: NodeSetup,
      topology: Option[Topology],
      cliPeers: List[SocketAddress[Host]],
      credentials: Option[PoolCredentials],
      layout: ReferenceLayout,
      listening: Option[Listening],
      leiosStore: LeiosStorage.Plan,
      logDropped: IO[Map[Sink, Long]],
      startedAt: StartFloor
  )(using
      Handle[IO, NodeError],
      Log[IO],
      Assertions[IO],
      xyz.kd5ujc.scarab.storage.DatabaseOwnership.Locks[IO]
  ): IO[ExitCode] =
    (
      options.db
        .traverse(db =>
          xyz.kd5ujc.scarab.storage.DatabaseOwnership.resolve[IO](fs2.io.file.Path.fromNioPath(db))
        ),
      RunFaults.create[IO](fault => Log[IO].emit(NodeEvent.Faulted(fault)))
    )
      .flatMapN { (resolvedDb, faults) =>
        val resolvedOptions = resolvedDb.fold(options)(d => options.copy(db = Some(d.toNioPath)))
        val database = databaseResources(resolvedOptions, setup)
        // from here a SIGHUP is the reference's initial one until the run installs the full handler
        val hangup = Resource
          .eval(
            (
              Ref.of[IO, Option[NetworkConfig]](None),
              Ref.of[IO, NetworkConfig](
                NetworkConfig(
                  resolvedOptions.roots.getOrElse(
                    PeerNetwork.Roots(
                      Nil,
                      scala.collection.immutable.ListMap.empty,
                      None,
                      UseLedgerPeers.Disabled
                    )
                  ),
                  resolvedOptions.snapshot.snapshot
                )
              ),
              Ref.of[IO, ForgeEvents[IO]](Log.sink[ForgeEvents, ForgeEvent, IO])
            ).mapN(StartupHangup.apply)
          )
          .flatTap(h => Signals.hangup[IO](startupHangup(resolvedOptions, cliPeers, setup, h)))
        // the endorser-block store once the database is ours and of this network, as the reference
        // opens its LeiosDB once the database's marker is checked (`Run.hs:372-402` at b004fe0c); opened
        // first and released last, after the chain database, as the reference closes it after the run
        val leios = LeiosStoreLocks
          .resource[IO]
          .flatMap(
            LeiosStorage.resource[IO](
              leiosStore,
              _,
              Some(error => faults.closing(stopped)(Fatal.Storage(error)))
            )
          )
        (
          hangup,
          database *> (
            leios,
            utxoBacking(resolvedOptions),
            VerificationCache.resource[IO](setup.layout),
            Scheduling.resource[IO](resolvedOptions.cpuThreads),
            Supervisor[IO](await = false)
          ).tupled
        ).tupled
          .use {
            case (
                  hup,
                  (leiosStore, (store, warm, checkpoints), cache, scheduling, supervisor)
                ) =>
              followWith(
                resolvedOptions,
                cliPeers,
                setup,
                topology,
                store,
                warm,
                leiosStore,
                backing(store, checkpoints),
                cache,
                scheduling,
                StallDiagnostics.abandoning(supervisor),
                credentials,
                layout,
                listening,
                hup,
                logDropped,
                faults,
                startedAt
              )
          }
          // the stores are closed: a fault said while they closed decides too
          .flatMap(faults.exit)
      }

  /** What every phase of a run reads: the completed options and setup, and what was opened before
    * the run ([[started]]). `setup` is `loaded` with the verification cache as its verdicts.
    * `plutus` is the Plutus backend, one for the run: the rules, the mempool and the forger
    * evaluate and admit scripts with it, and with nothing else (ADR 0027). `logDropped` reads the
    * lines each log sink's full queue dropped, for their counter. `faults` are the run's, from
    * before its stores are opened until they are closed. `startedAt` is the node's start, read by
    * its entry point before anything else ([[runReading]], #1970).
    */
  private final case class Startup(
      options: Options,
      cliPeers: List[SocketAddress[Host]],
      loaded: NodeSetup,
      setup: NodeSetup,
      topology: Option[Topology],
      store: ReadAheadStore[IO],
      warm: Option[WarmUtxoStore[IO]],
      leios: Option[LeiosStore[IO]],
      txCache: LeiosTxCache[IO],
      cache: VerificationCache,
      scheduling: Scheduling[IO],
      credentials: Option[PoolCredentials],
      listening: Option[Listening],
      hangup: StartupHangup,
      layout: ReferenceLayout,
      plutus: PlutusBackend,
      logDropped: IO[Map[Sink, Long]],
      faults: RunFaults[IO],
      startedAt: StartFloor
  ):
    def genesis: xyz.kd5ujc.scarab.ledger.ShelleyGenesis = setup.genesis

  /** What a SIGHUP does before the node runs its forger and its network: the reference's initial
    * handler (cardano-node 11.1.3, `cardano-node/src/Cardano/Node/Run.hs` 412-435), installed
    * before the chain database is opened and replayed. It reads the network configuration again as
    * at start-up ([[reloadNetwork]], [[SnapshotPhase.Startup]]) into `network`, the configuration
    * in force, which both handlers share, and the network starts from what it read (`pending`,
    * until the network takes it); it does not reload the forging credentials, which only the full
    * handler does once consensus has started, and says so (`BlockForgingUpdate NotEffective`, to
    * `events`: the log, and the metrics once they exist). Without it a SIGHUP would end the JVM.
    */
  private[node] final case class StartupHangup(
      pending: Ref[IO, Option[NetworkConfig]],
      network: Ref[IO, NetworkConfig],
      events: Ref[IO, ForgeEvents[IO]]
  )

  /** The initial handler's work (`Run.hs` 419-432): the network configuration read again, then
    * `BlockForgingUpdate NotEffective`, which a reload that stops short does not reach, as an
    * exception ends the reference's handler before it.
    */
  private[node] def startupHangup(
      options: Options,
      cliPeers: List[SocketAddress[Host]],
      setup: NodeSetup,
      h: StartupHangup
  )(using Log[IO]): IO[Unit] =
    val handedOn = h.network.get.flatMap(c => h.pending.set(Some(c)))
    reloadNetwork(
      options,
      cliPeers,
      setup,
      SnapshotPhase.Startup,
      h.network,
      _ => handedOn,
      _ => handedOn
    )
      .flatMap {
        case NetworkReload.Completed =>
          h.events.get.flatMap(
            _.emit(ForgeEvent.BlockForgingUpdate(BlockForgingState.NotEffective))
          )
        case NetworkReload.TopologyRefused | NetworkReload.SnapshotRefused => IO.unit
      }

  /** What the run measures and reports with, made before any store is open. */
  private final case class Instruments(
      metrics: Metrics[IO],
      measured: EventMetrics[IO],
      stall: StallDiagnostics.Watch[IO],
      faulted: Deferred[IO, Fatal],
      synced: Deferred[IO, BlockRef],
      fatalSink: Fatal => IO[Unit],
      watchdog: StallWatchdog[IO],
      collectors: Collectors.Registry[IO],
      eraStarts: Ref[IO, Map[Era, BigInt]],
      followerEvents: FollowerEvents[IO],
      headersLogged: Ref[IO, Long],
      rounds: Ref[IO, (Long, Long, Long, Long, Int)],
      muxCounters: Option[NodeMuxCounters[IO]]
  )

  /** The block rules, and the rule configuration the signature pre-verification reads. */
  private final case class Rules(
      praosConfig: Ref[IO, consensus.PraosConfig],
      warm: Peer.Prepare[IO],
      rules: MirrorRules[IO],
      scripts: ScriptsAhead.Results,
      leiosClaims: LeiosClaims[IO]
  )

  /** The selected chain once the stores are open, with what serves and extends it, and the
    * mempool's watcher on its tip (`synchronization`), run beside the selection worker.
    */
  private final case class Chain(
      ref: Ref[IO, VolatileChain[MirrorState]],
      server: ChainServer[IO],
      txClock: TxClock[MirrorState],
      mempoolEnvironment: Ask[IO, MempoolEnv],
      mempool: Mempool[IO],
      synchronization: Resource[IO, Unit],
      chainGate: Mutex[IO],
      follower: Follower[IO, MirrorState],
      stateful: Stateful[IO, VolatileChain[MirrorState]],
      opened: Option[BlockRef],
      credit: Option[W49FreshBytes[IO]]
  ):
    def fresh: Option[IO[xyz.kd5ujc.scarab.network.egress.W49PoolAllowances.Reading]] =
      credit.map(_.read)

  /** How the sessions check headers, and what they observe. */
  private final case class Headers(
      nodeChain: HeaderCheck.Grafting[IO],
      observePeer: Peer.Observation => IO[Unit],
      slotClock: SlotClock[IO],
      rules: NodeHeaderRules[MirrorState]
  )

  /** The blocks fetched ahead, shared by every session, the Genesis runtime when it runs, and the
    * Leios build's endorser-block fetch, whose completions chain selection reads
    * ([[LeiosAcquired]]).
    */
  private final case class Supply(
      blockPool: BlockPool[IO],
      genesisRuntime: Option[GenesisRuntime[IO]],
      leiosFetch: Option[LeiosNode.Any[IO]],
      leiosVotes: Option[LeiosVotes[IO]],
      leiosElections: Option[LeiosVoteElections[IO]],
      voting: Resource[IO, Unit],
      leiosClaims: LeiosClaims[IO],
      forgedCertRb: Header => IO[xyz.kd5ujc.scarab.consensus.leios.CertRb],
      caughtUp: Ref[IO, Boolean]
  )

  /** The connections: the manager, the inbound governor, the outbound network and the listener. */
  private final case class Connections(
      manager: ConnectionManager[IO],
      governor: InboundGovernor[IO],
      network: Resource[IO, PeerNetwork.Running[IO, PeerNetwork.Addr]],
      relay: Raise[IO, DiffusionFailure] => Resource[IO, IO[DiffusionFailure]]
  )

  /** The services beside the network: the node-to-client server, the forger and the watchers. */
  private final case class Services(
      local: Raise[IO, DiffusionFailure] => Resource[IO, IO[DiffusionFailure]],
      forging: Option[Forger[IO, MirrorState]],
      production: Resource[IO, Unit],
      watching: Resource[IO, Unit],
      reporting: Resource[IO, Unit]
  )

  /** Construct the Plutus backend for the chosen VM and reference build, with its program cache
    * bounded by `maxHeap`.
    */
  private[node] def plutusBackend(
      vm: PlutusVm,
      build: ReferenceBuild,
      maxHeap: Long
  ): PlutusBackend = vm match
    case PlutusVm.Scarab => PlutusReleases.backend(build, maxHeap)
    case PlutusVm.Scalus => ScalusEvaluator.forHeap(maxHeap, PlutusReleases.of(build))

  private def followWith(
      options: Options,
      cliPeers: List[SocketAddress[Host]],
      loaded: NodeSetup,
      topology: Option[Topology],
      store: ReadAheadStore[IO],
      warm: Option[WarmUtxoStore[IO]],
      leios: Option[LeiosStore[IO]],
      backing: StateBacking[IO, MirrorState],
      cache: VerificationCache,
      scheduling: Scheduling[IO],
      background: IO[Unit] => IO[Unit],
      credentials: Option[PoolCredentials],
      layout: ReferenceLayout,
      listening: Option[Listening],
      hangup: StartupHangup,
      logDropped: IO[Map[Sink, Long]],
      faults: RunFaults[IO],
      startedAt: StartFloor
  )(using
      handle: Handle[IO, NodeError],
      log: Log[IO],
      assertions: Assertions[IO]
  ): IO[ExitCode] =
    val setup = loaded.copy(praos = loaded.praos.copy(verdicts = cache))
    // the node's LeiosTxCache, and the Plutus backend of the run, of the selected VM and the
    // plutus release the build whose rules the ledger follows links, its program cache bounded by
    // the heap
    (
      LeiosTxCache.create[IO],
      IO(Runtime.getRuntime.maxMemory).map(maxHeap =>
        plutusBackend(options.plutusVm, setup.globals.referenceBuild, maxHeap)
      )
    )
      .flatMapN { (txCache, plutus) =>
        val run =
          Startup(
            options,
            cliPeers,
            loaded,
            setup,
            topology,
            store,
            warm,
            leios.map(LeiosCacheRetirement.under(options.referenceBuild)(txCache, _)),
            txCache,
            cache,
            scheduling,
            credentials,
            listening,
            hangup,
            layout,
            plutus,
            logDropped,
            faults,
            startedAt
          )
        instrumented(run, background)
          .flatTap(i => hangup.events.set(forgeEvents(i.measured)))
          .flatMap { instruments =>
            given Metrics[IO] = instruments.metrics
            // the timer monitor, which runs from before the database is opened, stops the node
            // if it fails, from as soon as the fatal sink exists (FIB-2)
            Main
              .raised(instruments.fatalSink)(run.scheduling.stopped)
              .surround(ruled(run).flatMap { rules =>
                // The mirror's environment as the snapshots ask for it: the configuration, and the eras this
                // node has seen begin so far.
                given Ask[IO, ConsensusMirrorEnv] = setup.mirrorAsk(instruments.eraStarts.get)
                // A restored state no chain of the build reaches is refused (`StateAdmission`).
                given SnapshotFormat[IO, MirrorState] =
                  SnapshotV10
                    .format[IO](options.snapshotCheck, layout)
                    .admitting(StateAdmission.restored(layout.build))
                // What a scrape reads besides the counters the events keep: each source answers for itself
                // and is added when it exists, so the endpoint can listen before the stores are opened (a
                // collector that is not there yet leaves its gauges absent).
                val exposed = options.metricsListen.fold(Resource.unit[IO])(address =>
                  MetricsServer.resource[IO](address, instruments.collectors.scrape).void
                )
                exposed
                  .surround(
                    storage(run, instruments, rules, backing)
                      .use(following(run, instruments, rules, _))
                  )
                  .map(exitCode)
              })
          }
      }

  /** The run's instruments, in the order the run makes them. */
  private def instrumented(run: Startup, background: IO[Unit] => IO[Unit])(using
      Log[IO],
      Assertions[IO]
  ): IO[Instruments] =
    import run.{options, scheduling}
    def logged(event: NodeEvent): IO[Unit] = Log[IO].emit(event)
    // The measurements: every event goes to the log and to the metrics ([[EventSink]]).
    Metrics.create[IO](Catalogue.registered).flatMap { metrics =>
      given Metrics[IO] = metrics
      for
        headersLogged <- Ref.of[IO, Long](0L)
        rounds <- Ref.of[IO, (Long, Long, Long, Long, Int)]((0L, 0L, 0L, 0L, 0))
        eraStarts <- Ref.of[IO, Map[xyz.kd5ujc.scarab.protocol.Era, BigInt]](Map.empty)
        measured <- EventMetrics.create[IO](HotDemotionGauges.Rule.of(options.referenceBuild))
        // a follower that stops extending its chain while a peer has more says so (issue 130)
        // (and, from issue 371, where its report reads from once the block pool exists)
        stall <- StallDiagnostics.Watch.create[IO](options.stallDump, e => logged(e), background)
        // a session that ends in a way no peer policy handles stops the node ([[Fatal]]): the event
        // is logged where it happens, and the run ends like a signal does (the stores close, the
        // shutdown snapshot is taken) with an exit code of its own
        faulted <- Deferred[IO, Fatal]
        // the tip that reached `--shutdown-on-slot-synced` or `--shutdown-on-block-synced`
        synced <- Deferred[IO, BlockRef]
        fatalReporter <- faultReporter(faulted, run.faults.log)
        watchdog <- StallWatchdog.create[IO](
          BigInt(0),
          options.stallMinutes.minutes,
          options.stallExitAfter,
          stall.react(measured.stall)
        )
        collectors <- Collectors.Registry.create[IO]
        _ <- collectors.add(Collectors.jvm[IO])
        _ <- collectors.add(Collectors.logDropped(run.logDropped))
        _ <- collectors.add(Collectors.scheduling(scheduling.stats))
        _ <- collectors.add(Collectors.utxoReads(run.store, run.warm))
        // the build's mux counters, which the muxes count in; their loop runs with the peer network
        // ([[NodeMuxCounters.during]])
        muxCounters <- NodeMuxCounters
          .forBuild[IO](options.referenceBuild, localSocket = options.localSocket.isDefined)
      yield
        val followerLog = Log.follower[IO](Some(scheduling.stats))
        // an adoption's line, whose views hash the issuer's key, is built only where a sink wants it
        val adoptions = options.log.admits(EventKind.AddedToCurrentChain) ||
          options.log.admits(EventKind.SwitchedToAFork)
        val events = new FollowerEvents[IO]:
          def emit(event: FollowerEvent): IO[Unit] =
            (event match
              case FollowerEvent.EraEntered(_, to, _, epoch) =>
                eraStarts.update(_.updatedWith(to)(_.orElse(Some(epoch))))
              case FollowerEvent.Extended(block, _, peerTip, _) =>
                peerTip.traverse_(t => watchdog.announced(t.blockNo.value)) *>
                  watchdog.extended(block.blockNo)
              case _ => IO.unit
            ) *> (event match
              case FollowerEvent.AddedToCurrentChain(_, _) |
                  FollowerEvent.SwitchedToAFork(_, _, _, _) if !adoptions =>
                IO.unit
              case _ => followerLog.emit(event))
        Instruments(
          metrics,
          measured,
          stall,
          faulted,
          synced,
          (fault: Fatal) => fatalReporter.report(fault),
          watchdog,
          collectors,
          eraStarts,
          events.alongside(measured.follower),
          headersLogged,
          rounds,
          muxCounters
        )
    }

  /** The block rules: what each applied block also does, and where its scripts run. */
  private def ruled(run: Startup)(using Log[IO]): IO[Rules] =
    import run.{cache, options, scheduling, setup, store}
    def logged(event: NodeEvent): IO[Unit] = Log[IO].emit(event)
    for
      blocks <- Ref.of[IO, Long](0L)
      // The rule configuration the signature pre-verification uses: a chain with a derived Byron
      // span learns its first Shelley epoch from the state.
      praosConfig <- Ref.of[IO, consensus.PraosConfig](setup.praos)
      cases = options.plutusCases.map { dir =>
        java.nio.file.Files.createDirectories(dir)
        tools.PlutusCases(dir, perKind = 2, max = 400)
      }
      dumper <- options.dumpState.traverse { (dir, targets) =>
        StateDump.Dumper.create[IO, MirrorState](
          dir,
          targets,
          Some(store),
          logged,
          options.dumpStateFull
        )
      }
      afterBlock = (header: Header, before: MirrorState, s: MirrorState) =>
        (storageError: cats.mtl.Raise[IO, xyz.kd5ujc.scarab.ledger.StorageError]) ?=>
          IO.delay(cache.noteEpochNonce(s.ledgerEpoch, s.protocol.epochNonce)) *>
            dumper.traverse_(_.afterBlock(header, before, s)) *>
            // the cases not written since the last block, said and gone past
            cases.traverse_(c =>
              IO.delay(c.failed())
                .flatMap(_.traverse_(f => logged(NodeEvent.PlutusCaseNotWritten(f))))
            ) *>
            praosConfig
              .update(c => c.copy(geometry = s.geometry(c.geometry)))
              .whenA(s.consensus.byron.firstShelleyEpoch.isDefined) *>
            blocks.updateAndGet(_ + 1).flatMap { n =>
              logged(NodeEvent.VerificationCache(cache.summary)).whenA(n % 20000 == 0)
            }
      parallelPlutus <- ParallelPlutus.create[IO](options.plutusWorkers)
      // the results and collections of the scripts made ahead of the worker, which the rules'
      // evaluator and collections take from (#1499); the mempool and the forger keep their own
      scripts <- IO(ScriptsAhead.Results.create(ScriptsAhead.Bounds))
      committees <- Ref.of[IO, MirrorRules.SeatedCommittees](MirrorRules.SeatedCommittees.empty)
      // the ChainDB's certified claims and the queue of the new ones (`cdbLeiosValidClaims`,
      // `NewLeiosValidClaims`, ouroboros-consensus ee9649b0), recorded by the check of each block
      // the selection worker adds ([[LeiosClaimCheck]]), the new ones consumed by the Recovery Path
      // ([[leiosfetch.FetchKernel.focusForever]]), and read by the rules, which judge again before
      // its endorser block is applied a certificate whose claim is not held
      // ([[LeiosClaimCheck.backstop]])
      leiosClaims <- LeiosClaims.empty[IO]
    yield Rules(
      praosConfig,
      raw => praosConfig.get.flatMap(cache.warm[IO](raw, _)),
      MirrorRules[IO](
        setup.praos,
        setup.globals,
        setup.byronRules,
        setup.handOver,
        setup.byronHistory,
        run.plutus.copy(evaluator = scripts.evaluator(run.plutus.evaluator)),
        phase2Observer = cases.map(c =>
          MirrorRules.Phase2Observer(c.observeAlonzo, c.observeBabbage, c.observeConway)
        ),
        utxoStore = Some(store),
        afterBlock = Some(afterBlock),
        compute = Some(scheduling.compute),
        parallelPlutus = Some(parallelPlutus),
        leios = run.leios.map(MirrorRules.Leios(_, committees, leiosClaims.held)),
        dijkstraObserver = cases.map(c => c.observeDijkstra),
        ahead = scripts.ahead
      ),
      scripts,
      leiosClaims
    )

  /** The chain database, or without `--db` the state the node starts from. */
  private def storage(
      run: Startup,
      instruments: Instruments,
      rules: Rules,
      backing: StateBacking[IO, MirrorState]
  )(using
      SnapshotFormat[IO, MirrorState],
      Handle[IO, NodeError],
      Log[IO],
      Assertions[IO]
  ): Resource[IO, Storage[MirrorState]] =
    import run.{genesis, options, scheduling, setup}
    val k = setup.chainStoreK.blocks
    val storageEvents =
      Log
        .storage[IO](options.log.admits)
        .alongside(instruments.measured.storage)
        .alongside(snapshots)
    options.db.fold(
      Resource.pure[IO, Storage[MirrorState]](
        Storage(
          None,
          setup.mirrorStart,
          Vector.empty,
          Some(ChainPersistence.backingOnly[IO, MirrorState](backing)),
          None,
          None,
          xyz.kd5ujc.scarab.consensus.AcquiredLeiosEbs.empty
        )
      )
    ) { dir =>
      val policy = options.snapshotEvery match
        case None                            => setup.defaultSnapshotPolicy
        case Some(SnapshotInterval.Slots(n)) => SnapshotPolicy.EverySlots(BigInt(n))
        case Some(SnapshotInterval.Epochs(n)) =>
          SnapshotPolicy.EverySlots(BigInt(n) * genesis.geometry.epochSize)
      // the run's endorser-block store goes to the chain database, whose copies promote in it and
      // whose collections collect it, as the reference's ChainDB background drives its LeiosDB
      // (`copyToImmutableDB`, `garbageCollectBlocks`, `ChainDB/Impl/Background.hs:230-292,
      // 547-559` at ouroboros-consensus 2416493b)
      ChainStorage
        .open[IO, MirrorState](
          fs2.io.file.Path.fromNioPath(dir),
          ChainStorage.Config(
            policy,
            options.keepSnapshots,
            byronEpochSlots = genesis.geometry.byron.epochSlots,
            identity = Some(setup.identity),
            adoptLegacyNetworkIdentity = options.adoptLegacyNetworkIdentity,
            referenceBuild = Some(options.referenceBuild)
          ),
          rules.rules,
          setup.mirrorStart,
          storageEvents,
          backing,
          rules.warm,
          Some(scheduling.compute),
          Some(SnapshotMigration.toCurrent[IO]),
          Some(TransitionRecount.reopen[IO](genesis.geometry)),
          run.leios
        )(ReceivedBlockRecovery.startUp(genesis.geometry.byron.epochSlots, options.referenceBuild))
        // a failed copy to the immutable store or collection of the received log stops the node,
        // as the failure of the reference's copy runner or collection ends the thread it is linked
        // to (consensus 82ecba329 Storage/ChainDB/Impl/Background.hs:116-125,140-142)
        .flatTap(r =>
          r.backgroundStopped.flatMap {
            case ChainStorage.BackgroundStopped.Failed(error) =>
              instruments.fatalSink(Fatal.Storage(error))
            case ChainStorage.BackgroundStopped.Undecodable(problem) =>
              instruments.fatalSink(Fatal.of(problem))
            case ChainStorage.BackgroundStopped.Defect(cause) =>
              instruments.fatalSink(Fatal.Defect(cause))
          }.background
        )
        .evalMap { r =>
          // the acquired endorser blocks at the open, before the volatile chain is replayed, as the
          // ChainDB seeds them before its initial chain selection (`ChainDB/Impl.hs:236-259` at
          // ouroboros-consensus 2416493b): the replay parks what that selection hides
          run.leios
            .fold(IO.pure(xyz.kd5ujc.scarab.consensus.AcquiredLeiosEbs.empty))(
              LeiosAcquired.scanned[IO](_, r.anchor.map(_.slot))
            )
            .flatMap(acquired =>
              ChainStorage
                .resume[IO, MirrorState](
                  r,
                  k,
                  setup.origin,
                  rules.rules,
                  genesis.geometry.byron.epochSlots,
                  storageEvents,
                  rules.warm,
                  acquired,
                  Some(scheduling.compute),
                  referenceBuild = Some(options.referenceBuild)
                )
                .map(resumed =>
                  Storage(
                    r.anchor,
                    r.state,
                    resumed,
                    Some(r.persistence),
                    Some(r.store),
                    Some(r.received),
                    acquired
                  )
                )
            )
        }
    }

  /** The run once the stores are open and the stored blocks applied, until it ends. */
  private def following(
      run: Startup,
      instruments: Instruments,
      rules: Rules,
      opened: Storage[MirrorState]
  )(using Handle[IO, NodeError], Log[IO], Metrics[IO], Assertions[IO]): IO[RunEnd] =
    import run.setup
    // A chain whose Byron span is derived learns the first Shelley epoch when it enters
    // Shelley. A restored state can supply that boundary at startup.
    val globals =
      opened.state.consensus.byron.firstShelleyEpoch.fold(setup.globals)(e =>
        setup.globals.copy(firstEpoch = e)
      )
    selected(run, instruments, rules, opened, globals).flatMap { chain =>
      given Stateful[IO, VolatileChain[MirrorState]] = chain.stateful
      given Ask[IO, consensus.ChainSelection.Local] = new Ask[
        IO,
        consensus.ChainSelection.Local
      ]:
        val applicative: cats.Applicative[IO] = cats.Applicative[IO]
        def ask[E2 >: consensus.ChainSelection.Local]: IO[E2] =
          chain.follower.fetchSelection.widen[E2]
      given Tell[IO, xyz.kd5ujc.scarab.ledger.GenesisInternalProblem] =
        new Tell[IO, xyz.kd5ujc.scarab.ledger.GenesisInternalProblem]:
          val functor: cats.Functor[IO] = cats.Functor[IO]
          def tell(problem: xyz.kd5ujc.scarab.ledger.GenesisInternalProblem): IO[Unit] =
            instruments.fatalSink(Fatal.Internal(problem))
      val headers = headerChecks(run, instruments, rules, chain)
      for
        supply <- supplied(
          run,
          instruments,
          rules,
          chain,
          headers,
          opened.received,
          opened.acquired,
          run.startedAt
        )
        connections <- connected(run, instruments, chain, headers, supply, opened.immutable)
        services <- served(
          run,
          instruments,
          chain,
          headers.rules,
          globals,
          run.leios,
          supply.leiosFetch,
          supply.leiosVotes,
          supply.caughtUp.get,
          run.startedAt
        )
        ended <- ran(run, instruments, rules, chain, supply, connections, services, opened.received)
      yield ended
    }

  /** The selected chain: the volatile chain from the stored blocks, its server, the mempool at its
    * tip and the follower that extends it.
    */
  private def selected(
      run: Startup,
      instruments: Instruments,
      rules: Rules,
      opened: Storage[MirrorState],
      globals: xyz.kd5ujc.scarab.ledger.LedgerGlobals
  )(using Handle[IO, NodeError], Log[IO], Metrics[IO], Assertions[IO]): IO[Chain] =
    import run.{genesis, options, scheduling, setup, store}
    import instruments.{collectors, fatalSink, measured}
    import opened.{anchor, persistence, resumed, state}
    def fail[A](e: NodeError): IO[A] = Handle[IO, NodeError].raise(e)
    val geometry = state.geometry(genesis.geometry)
    val k = setup.chainStoreK.blocks
    for
      // Older databases have only the selected-chain log. Preserve those known originals
      // without inventing downloaded fork history that the old writer never recorded.
      _ <- opened.received.traverse_(received =>
        restoreReceived(
          received,
          resumed.map(block => block.ref -> block.raw),
          genesis.geometry.byron.epochSlots,
          options.referenceBuild
        )
      )
      // the stores are open and the stored blocks applied
      _ <- measured.phase(PhaseLabel.Following)
      _ <- rules.praosConfig.update(c => c.copy(geometry = state.geometry(c.geometry)))
      ref <- Ref.of[IO, VolatileChain[MirrorState]](
        VolatileChain(
          k,
          Anchor(anchor, state),
          resumed.map(r => r.ref -> r.state),
          setup.origin
        )
      )
      given Stateful[IO, VolatileChain[MirrorState]] = RefStateful(ref)
      _ <- collectors.add(Collectors.chain[IO, MirrorState](_.geometry(genesis.geometry)))
      _ <- opened.received.traverse_(r => collectors.add(Collectors.received(r)))
      server <- ChainServer.open[IO](
        opened.immutable,
        anchor,
        ChainServer.headerOfBlock(genesis.geometry.byron.epochSlots, options.referenceBuild),
        fatalSink,
        ChainServer.Held(opened.received, setup.origin)
      )
      _ <- resumed.traverse_(r =>
        server
          .persistence[MirrorState]
          .extended(r.ref, r.raw, Vector.empty, Anchor(anchor, state))
      )
      // the transactions' time translation, placed by the node's era history parameters: the
      // mempool and the forger use it as the block rules translate time
      txClock = setup.txClock
      mempoolEnvironment = new cats.mtl.Ask[IO, MempoolEnv]:
        val applicative = summon[cats.Applicative[IO]]
        def ask[E >: MempoolEnv]: IO[E] =
          ref.get.map { chain =>
            val tip = chain.tipRef.fold(BigInt(0))(_.slot)
            // the clock of a transaction of the pool's era, in a block of the slot after the tip
            val clock = (era: Era) => txClock.at(chain.state, era, tip + 1)
            MempoolEnv(
              globals,
              chain.state.geometry(genesis.geometry),
              run.plutus.interruptible,
              run.plutus.decoder,
              clock = Some(clock)
            ): E
          }
      mempoolLedger <- scheduling.compute
        .within(IO.delay {
          val tip = resumed.lastOption.map(_.ref).orElse(anchor)
          val current = resumed.lastOption.fold(state)(_.state)
          PoolLedger
            .at(
              current,
              tip,
              MempoolEnv(
                globals,
                current.geometry(genesis.geometry),
                run.plutus.evaluator,
                run.plutus.decoder
              ),
              setup.praos.forks.transition(genesis.geometry.k)
            )
            .left
            .map(_.stop(tip.fold(BigInt(0))(_.slot + 1)))
        })
        .flatMap(_.fold(fail, IO.pure))
      mempool <- Mempool.create[IO](
        mempoolLedger,
        resumed.lastOption.map(_.ref).orElse(anchor).fold(BigInt(-1))(_.slot),
        MempoolEnv(globals, geometry, run.plutus.interruptible, run.plutus.decoder),
        options.mempoolBytes,
        Log.mempool[IO](options.log.admits).alongside(measured.mempool),
        utxoStore = Some(store),
        environment = Some(mempoolEnvironment),
        tipHash = resumed.lastOption.map(_.ref).orElse(anchor).map(_.hash),
        timeouts = Some(setup.config.settings.mempoolTimeouts)
      )
      credit <- W49FreshBytes.forChain(options.referenceBuild.egress, setup, ref.get)
      _ <- collectors.add(Collectors.mempool(mempool))
      served = server.persistence[MirrorState]
      chainGate <- Mutex[IO]
      follower <- Follower.create[IO, MirrorState](
        MeteredRules[IO, MirrorState](
          AppliedBlockTotals.traced(
            options.referenceBuild,
            rules.rules,
            instruments.followerEvents
          )
        ),
        instruments.followerEvents,
        genesis.geometry,
        NodeRules.observe(genesis.geometry),
        Some(persistence.fold(served)(Persistence.both(_, served))),
        epochOf = Some((s, slot) => s.geometry(genesis.geometry).epochOf(slot)),
        initialViews = resumed.map(r => r.ref.hash -> r.view).toMap,
        compute = Some(scheduling.compute),
        chainGate = Some(chainGate),
        adopted = credit.map(m => (headers, s) => m.adopted(headers, s.geometry(genesis.geometry)))
      )
      // the pool was made at this chain's tip: the chain it was last revalidated at
      synced <- ref.get.flatMap(c =>
        Ref.of[IO, Vector[Option[xyz.kd5ujc.scarab.codec.Bytes]]](
          c.anchor.block.map(_.hash) +: c.blocks.map(b => Some(b._1.hash))
        )
      )
      synchronization = MempoolSync.resource[IO, VolatileChain[MirrorState]](
        mempool,
        follower.committedChain,
        _.tip,
        mempoolTarget(
          scheduling,
          genesis.geometry.byron.epochSlots,
          setup.praos.forks.transition(genesis.geometry.k),
          server.volatileBlock,
          synced
        )(using mempoolEnvironment),
        fatalSink
      )
    yield Chain(
      ref,
      server,
      txClock,
      mempoolEnvironment,
      mempool,
      synchronization,
      chainGate,
      follower,
      summon[Stateful[IO, VolatileChain[MirrorState]]],
      anchor,
      credit
    )

  /** The sessions' header checks and what they observe of each peer. */
  private def headerChecks(
      run: Startup,
      instruments: Instruments,
      rules: Rules,
      chain: Chain
  )(using
      Log[IO],
      Stateful[IO, VolatileChain[MirrorState]],
      Ask[IO, consensus.ChainSelection.Local],
      Tell[IO, xyz.kd5ujc.scarab.ledger.GenesisInternalProblem]
  ): Headers =
    import run.{cache, genesis, options, scheduling, setup}
    import instruments.{headersLogged, measured, rounds}
    def logged(event: NodeEvent): IO[Unit] = Log[IO].emit(event)
    // header-first validation (G6), in every session, as the reference has no block-only
    // mode: signatures are verified through the cache's keeping view, so the block's own
    // validation does not repeat them. Every live session also holds its headers to the node's
    // clock (AUD-01, #153).
    val slotClock = SlotClock.system[IO](chain.ref.get.map(_.state.geometry(genesis.geometry)))
    val headerRules = {
      given HeaderTimeRead[MirrorState] = HeaderTimeRead.mirror(setup.byronHistory)
      NodeHeaderRules(
        setup.praos.copy(verdicts = cache.forHeaders),
        setup.globals,
        setup.byronRules,
        setup.handOver
      )
    }
    // the node's own check, which every session uses; a Genesis node is built with it, as its
    // gates can graft
    val nodeChain = HeaderClock.grafting[IO](
      slotClock,
      HeaderCheck.forNodeChain[IO, MirrorState](
        headerRules,
        scheduling.compute,
        setup.retainedHeaders,
        warm = Some((headers, state) =>
          state.protocol.traverse_(protocol =>
            rules.praosConfig.get.flatMap(cache.warmHeaders[IO](headers, protocol, _))
          )
        ),
        observe = Some(counts =>
          headersLogged
            .modify(last =>
              if counts.validated - last >= 50000 then (counts.validated, true)
              else (last, false)
            )
            .flatMap(
              logged(
                NodeEvent
                  .HeadersChecked(counts.validated, counts.unchecked, counts.waited)
              ).whenA(_)
            )
        ),
        added = Some(measured.headers),
        changes = Some(chain.follower.headerChanges)
      )
    )
    // how long the ChainSync pipeline's rounds take (D3), summarised every 200 rounds
    val observeRounds = (requested: Int, received: Int, millis: Long) =>
      rounds
        .modify { case (n, headers, total, max, depth) =>
          val next = (
            n + 1,
            headers + received,
            total + millis,
            max.max(millis),
            depth.max(requested)
          )
          if next._1 % 200 == 0 then (next, Some(next)) else (next, None)
        }
        .flatMap(_.traverse_ { case (n, headers, total, max, depth) =>
          logged(NodeEvent.ChainSyncRounds(n, headers, total / n, max, depth))
        })
    def diffused(connection: Option[ConnectionId], event: DiffusionEvent, at: Instant): IO[Unit] =
      Log[IO].emit(Traced.Timed[NodeEvent](NodeEvent.Diffusion(connection, event), at))
    val observePeer = (o: Peer.Observation) =>
      measured.peer(o) *> (o match
        case Peer.Observation.Fetched(millis) =>
          logged(NodeEvent.SlowFetch(millis)).whenA(millis >= 250)
        case Peer.Observation.Round(requested, received, millis) =>
          observeRounds(requested, received, millis)
        case Peer.Observation.Announced(tip) =>
          instruments.watchdog.announced(tip.blockNo.value) *> chain.follower.announce(tip)
        // a line of a block's way in is built, and its slot's onset read, only where a sink wants it
        case Peer.Observation.HeaderDownloaded(_, _, _)
            if !options.log.admits(EventKind.DownloadedHeader) =>
          IO.unit
        case Peer.Observation.FetchRequested(_, _, _, _)
            if !options.log.admits(EventKind.SendFetchRequest) =>
          IO.unit
        case Peer.Observation.BlockDownloaded(_, _, _, _)
            if !options.log.admits(EventKind.CompletedBlockFetch) =>
          IO.unit
        case Peer.Observation.HeaderDownloaded(connection, header, at) =>
          diffused(
            connection,
            DiffusionEvent.DownloadedHeader(header.slot, header.blockNo, header.hash),
            at
          )
        case Peer.Observation.FetchRequested(connection, head, length, at) =>
          diffused(connection, DiffusionEvent.SendFetchRequest(head.hash, length), at)
        case Peer.Observation.BlockDownloaded(connection, header, arrived, _) =>
          // the delay runs from the slot's onset to the block's arrival, the line's time is now
          (slotClock.geometry, IO.realTimeInstant).flatMapN { (geometry, now) =>
            val delay =
              java.time.Duration.between(geometry.slotStart(header.slot), arrived).toNanos.nanos
            diffused(
              connection,
              DiffusionEvent
                .CompletedBlockFetch(header.hash, FetchCoordinator.estimatedBytes(header), delay),
              now
            )
          }
        case Peer.Observation.HeaderReceived | Peer.Observation.HeadersArrived(_, _) |
            Peer.Observation.BlocksArrived(_, _) | Peer.Observation.Intersected(_) =>
          IO.unit)
    Headers(nodeChain, observePeer, slotClock, headerRules)

  /** The blocks fetched ahead, shared by the sessions of all peers (one peer fetches each block),
    * seeded from the received log, and the Genesis runtime in Genesis mode.
    */
  private def supplied(
      run: Startup,
      instruments: Instruments,
      rules: Rules,
      chain: Chain,
      headers: Headers,
      receivedBlocks: Option[ReceivedBlocks[IO]],
      acquired: xyz.kd5ujc.scarab.consensus.AcquiredLeiosEbs,
      started: StartFloor
  )(using
      Handle[IO, NodeError],
      Log[IO],
      Metrics[IO]
  ): IO[Supply] =
    import run.{genesis, setup}
    import instruments.{collectors, fatalSink, stall}
    import chain.follower
    for
      fetchSalt <- cats.effect.std.Random.scalaUtilRandom[IO].flatMap(_.nextLong)
      fetchPolicy = BlockPool.FetchPolicy(
        deadlineConcurrency = setup.config.settings.deadlineConcurrency,
        bulkConcurrency = setup.config.settings.bulkConcurrency,
        peerSalt = fetchSalt
      )
      // a block read back from the received log in the calling session's fiber, under a scope of
      // its own: a failure of the file system stops the node, as one of `put` does
      readBack = (
        read: xyz.kd5ujc.scarab.codec.Bytes => cats.mtl.Raise[IO, StorageError] ?=> IO[
          Option[(BlockRef, xyz.kd5ujc.scarab.codec.Bytes)]
        ]
      ) =>
        (hash: xyz.kd5ujc.scarab.codec.Bytes) =>
          Handle
            .allow[StorageError](read(hash).map(found => Right(found.map(_._2))))
            .rescue(error => IO.pure(Left(error)))
            .flatMap {
              case Right(found) => IO.pure(found)
              case Left(error)  => fatalSink(Fatal.Storage(error)) *> IO.never
            }
      // the run's build decides what a fetch request holds of its headers
      // ([[FetchCoordinator.Matching]]); the certified claims are pruned with the acquired
      // endorser blocks, in the pool's collection
      blockPool <- BlockPool.create[IO](
        fetchPolicy,
        BlockPool.AttributionPolicy(),
        run.options.referenceBuild,
        Some(follower.fetchSelection),
        receivedBlocks.map(received =>
          BlockPool.Recovered[IO](
            received.holds,
            readBack(received.get),
            readBack(received.original),
            received.invalidate,
            received.forgetLeiosCertsAtStartUpExcept
          )
        ),
        Some(rules.leiosClaims)
      )
      _ <- stall.reporter.install(
        StallDiagnostics.Sources(
          blockPool.fetchCoordinator,
          blockPool.admissions,
          blockPool.noVerdictBlocks
        )
      ) *> seedReceived(
        blockPool,
        receivedBlocks,
        genesis.geometry.byron.epochSlots,
        run.options.referenceBuild
      ) *>
        follower.installFetchCoordinator(blockPool.fetchCoordinator) *>
        follower.installInvalidBlocks(blockPool.invalidBlocks) *>
        collectors.add(Collectors.pool(blockPool)) *>
        // the acquired endorser blocks the chain database opened with, before the first chain
        // selection (`ChainDB/Impl.hs:236-247` at ouroboros-consensus 2416493b)
        blockPool.leios.seed(acquired)
      genesisRuntime <- createGenesisRuntime(
        setup,
        follower,
        blockPool,
        chain.ref.get.map(_.state.geometry(genesis.geometry)),
        headers.nodeChain
      )
      // the fetch logic's state from the store's complete closures at or after the immutable tip,
      // its generator a draw of the node's (`initInternalState`, `NodeKernel.hs:938-951` at
      // ouroboros-consensus 2416493b)
      // a slot's onset since the system start, as `hdrSlotTime` places it
      onset = (slot: BigInt) =>
        headers.slotClock.geometry.map(g =>
          Option(java.time.Duration.between(g.systemStart, g.slotStart(slot)).toNanos.nanos)
        )
      // the time since the system start
      sinceStart = (headers.slotClock.geometry, headers.slotClock.now).mapN((g, now) =>
        java.time.Duration.between(g.systemStart, now).toNanos.nanos
      )
      // the same onset in picoseconds since the Unix epoch, which an announcement's age is read from
      slotOnset = (slot: BigInt) =>
        headers.slotClock.geometry.map(g => LeiosNotifyHandling.picos(g.slotStart(slot)))
      // a voting node's queue of fetched closure transactions to pre-validate ([[LeiosPrevalidation]],
      // an Improvement, #79); a node that never votes pre-validates nothing
      prevalidation <- Option
        .when(run.leios.isDefined && run.credentials.exists(_.voting.nonEmpty))(())
        .traverse(_ =>
          cats.effect.std.Queue
            .bounded[IO, LeiosPrevalidation.Arrived](LeiosPrevalidation.QueueDepth)
        )
      leiosFetch <- (run.leios, LeiosFetchPolicy.of(run.options.referenceBuild)).tupled.traverse {
        (store, policy) =>
          (
            cats.effect.std.Random.scalaUtilRandom[IO].flatMap(_.nextLong),
            chain.ref.get.map(_.anchor.block.map(_.slot).getOrElse(BigInt(0)))
          ).flatMapN { (seed, tip) =>
            // a slot past every `Word64` has no endorser block at or after it, and prunes all; a
            // body's transactions are looked up in the mempool's index of them by the hash an endorser
            // block lists them by (`leiosTxsInMempool`, `NodeKernel.hs:1065-1079` at
            // ouroboros-consensus d6856cd1)
            LeiosNode.of[IO](
              policy,
              LeiosNodeContext(
                store,
                xyz.kd5ujc.scarab.consensus.leios.StdGen.mk(seed),
                xyz.kd5ujc.scarab.protocol.LeiosWord.Word64.clamped(tip),
                sinceStart,
                onset,
                slotOnset,
                blockPool.leios.acquisitions,
                chain.mempool.leiosTxIndex,
                run.txCache,
                setup.config.settings.leios.announcementAges,
                event => Log[IO].emit(NodeEvent.LeiosFetch(event)),
                prevalidation.map(LeiosPrevalidation.offer[IO])
              )
            )(using summon, LeiosStorage.lifted[IO])
          }
      }
      // the vote state of the Leios build, of the committee of the selection's tip for the node's
      // own votes, read for each vote, taking those only for the newest blocks of the selection
      // (`newLeiosVoteState`, `withinVoteWindow`, `NodeKernel.hs:986-998` at ouroboros-consensus
      // d91b3557), and of each election's committee for a peer's (`addVote`, ouroboros-consensus
      // a65b396b `Ouroboros/Consensus/Leios/VoteState.hs:225-279`); half the processors may check
      // votes' signatures ahead of their turn at once, as the closures' pre-validation is bounded;
      // a certificate it cannot assemble is logged
      leiosVotes <- leiosFetch.traverse(node =>
        LeiosVotes.create[IO](
          node.relayed,
          chain.ref.get
            .flatMap(c => rules.rules.committeeOf(c.state))
            .map(_.getOrElse(Right(None))),
          chain.ref.get.map(c =>
            xyz.kd5ujc.scarab.consensus.leios.LeiosVoteState.withinVoteWindow(
              c.blocks.reverseIterator
                .take(xyz.kd5ujc.scarab.consensus.leios.LeiosVoteState.VoteWindow)
                .flatMap(b => xyz.kd5ujc.scarab.crypto.bls.RbHash.fromBytes(b._1.hash))
                .toVector
            )
          ),
          math.max(1, VerificationCache.defaultParallelism / 2),
          Some(failed =>
            Log[IO].emit(
              NodeEvent.LeiosNotify(LeiosNotifyEvent.AggregationFailed(failed.rbHash, failed.cause))
            )
          )
        )
      )
      // the elections the LeiosNotify clients judge votes by, forecast from the immutable tip, their
      // committees seated as the node's other committees are (`checkLeiosVotes`,
      // ouroboros-consensus a65b396b
      // `Ouroboros/Consensus/MiniProtocol/LeiosNotify/Client/State.hs:489-499`)
      leiosElections <- leiosFetch.traverse(_ => LeiosVoteElections.create[IO](rules.rules.seated))
      // the voting thread of a Leios build, over the node's one vote state, with the voting keys of the credentials read at
      // start-up, also for a node started as non-producing (`topLevelConfigVotingKeys`,
      // `Cardano/Node.hs:836-840` at ouroboros-consensus 2416493b, forked by the node kernel,
      // `NodeKernel.hs:655-671`): its failure stops the node, as the reference's is linked to it
      // the node's own votes are judged as a peer's are, against their election's committee as the
      // immutable tip forecasts it (`castVotes`, ouroboros-consensus a65b396b
      // `Ouroboros/Consensus/Leios/Voting.hs:477-508`); the keeper and the voter read the chain as
      // it is committed, its tip, its changes and the state a closure is checked on alike
      // the voter's subscription to what is acquired, made before anything can be
      votingWith <- NonEmptyVector
        .fromVector(run.credentials.fold(Vector.empty)(_.voting))
        .filter(_ => leiosFetch.isDefined)
        .traverse(keys =>
          blockPool.leios.acquisitions.subscribed.map(LeiosVotingRun.Voting(keys, _))
        )
      voting = (
        run.leios,
        leiosVotes,
        leiosFetch,
        leiosElections,
        headers.rules.announcementRules,
        headers.rules.leiosViews
      ).tupled.fold(Resource.unit[IO]) { (store, vs, fetch, elections, check, views) =>
        Handle
          .allow[LeiosVotingFault] {
            val fault = summon[cats.mtl.Raise[IO, LeiosVotingFault]]
            given cats.mtl.Raise[IO, xyz.kd5ujc.scarab.consensus.leios.LeiosVotingDefect] =
              fault.contramap(LeiosVotingFault.Vote(_))
            given cats.mtl.Raise[IO, xyz.kd5ujc.scarab.storage.LeiosStoreError] =
              fault.contramap(e => LeiosVotingFault.Storage(StorageError.LeiosStore(e)))
            LeiosVotingRun.run(
              LeiosVoter.env[IO](
                chain.follower.committedChain,
                chain.ref.get.map(c =>
                  LeiosImmutableTip.of(headers.rules, check, views)(c.anchor.state, c.anchor.block)
                ),
                elections.of,
                fetch.hasAnnouncement,
                fetch.shared.announcements,
                store.lookupEbBody(_),
                store.lookupEbClosure(_),
                LeiosVoter.validateClosure[IO](
                  Some(run.store),
                  run.txCache,
                  run.cache,
                  chain.mempoolEnvironment.ask[MempoolEnv],
                  chain.txClock
                ),
                vs
              ),
              votingWith,
              event => Log[IO].emit(event),
              started
            )
          }
          .rescue(failed => fatalSink(failed.fatal))
          // an exception of the rules or a store ends the thread too, and stops the node
          .handleErrorWith(cause => fatalSink(Fatal.Defect(cause)))
          .background
          .void
      }
      // the pre-validation fiber beside the voting thread, on the queue the fetch logic offers to;
      // an exception of the rules is no verdict there (`LeiosPrevalidation`), any other stops the
      // node as the voting thread's does
      prevalidating = prevalidation.fold(Resource.unit[IO])(queue =>
        LeiosPrevalidation
          .run[IO](
            LeiosPrevalidation.Env(
              chain.ref.get,
              chain.mempoolEnvironment.ask[MempoolEnv],
              chain.txClock,
              LeiosPrevalidation.Work(
                Some(run.store),
                run.txCache,
                math.max(1, VerificationCache.defaultParallelism / 2),
                event =>
                  Log[IO].emit(
                    event: LeiosKernelEvent[LeiosVoter.Invalid]
                  )
              )
            ),
            queue
          )
          .handleErrorWith(cause => fatalSink(Fatal.Defect(cause)))
          .background
          .void
      )
      // the fetched closures' part of the egress credits, subscribed to before anything is acquired
      // (`freshClosureBytes`, `NodeKernel.hs:741-753` at ouroboros-consensus d6856cd1)
      credited <- chain.credit.traverse(credit =>
        blockPool.leios.acquisitions.subscribed.map(_.take.flatMap(credit.acquired))
      )
      crediting = credited.traverse_(next =>
        next.foreverM.void
          .handleErrorWith(cause => fatalSink(Fatal.Defect(cause)))
          .background
          .void
      )
      // the pruning of the vote state and of what is relayed: the votes of every election whose
      // deadline passed, and what is worth relaying no more, every second
      // ([[LeiosNotifyRelay.deadlinePruner]]), and the certificates below the immutable tip as it
      // moves (`pruneCertificates` of `pruneLeiosNotifyToImmTip`, ouroboros-consensus a65b396b
      // `Network/NodeToNode/LeiosNotify.hs:244-255`)
      pruning = (leiosFetch, leiosVotes).tupled.fold(Resource.unit[IO])((node, vs) =>
        (
          node.deadlinePruner(vs),
          immutableTips(chain)
            .evalMap(slot =>
              vs.pruneCertificates(xyz.kd5ujc.scarab.protocol.LeiosWord.Word64.clamped(slot))
            )
            .compile
            .drain
        ).parTupled.void
          // linked to the node, as the reference forks it (`forkLinkedThread`,
          // `NodeKernel.hs:566-567` at a65b396b): an exception stops the node
          .handleErrorWith(cause => fatalSink(Fatal.Defect(cause)))
          .background
          .void
      )
      // the ChainDB's certified claims, which the rules read too ([[Rules]])
      leiosClaims = rules.leiosClaims
      // whether the GSM's state is CaughtUp, which the adaptive endorsements read
      // (`(== GSM.CaughtUp) <$> readTVar varGsmState`, ouroboros-consensus d6856cd1
      // `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel.hs:690`)
      caughtUp <- Ref.of[IO, Boolean](false)
      // what checking a forged block's certificate takes, from the block it extends on the
      // selection, as the forge finds it ([[LeiosClaimCheck.forged]])
      forgedCertRb = (header: Header) =>
        chain.ref.get.map(LeiosClaimCheck.forged(headers.rules)(_, header))
    yield Supply(
      blockPool,
      genesisRuntime,
      leiosFetch,
      leiosVotes,
      leiosElections,
      crediting *> voting.flatMap(_ => prevalidating).flatMap(_ => pruning),
      leiosClaims,
      forgedCertRb,
      caughtUp
    )

  /** The slot of the ledger's immutable tip each time it moves, which what the node relays, votes
    * on and fetches is pruned at as soon as it does (`leiosImmutableTipPruner`,
    * `NodeKernel.hs:1104-1128` at ouroboros-consensus d6856cd1). What the ChainDB keeps is pruned
    * as a collection is scheduled instead ([[LeiosAcquired.immutableSlots]]).
    */
  private def immutableTips(chain: Chain): fs2.Stream[IO, BigInt] =
    chain.follower.committedChain.discrete.map(_.anchor.block.map(_.slot)).unNone.changes

  /** The node's connections: the manager, the inbound governor, the outbound peer network and the
    * relay's listener.
    */
  private def connected(
      run: Startup,
      instruments: Instruments,
      chain: Chain,
      headers: Headers,
      supply: Supply,
      immutable: Option[ImmutableStore[IO]]
  )(using
      Handle[IO, NodeError],
      Log[IO],
      Metrics[IO],
      Assertions[IO]
  ): IO[Connections] =
    import run.{genesis, options, scheduling, setup}
    import instruments.{collectors, fatalSink, measured}
    import chain.{follower, mempool, ref, server}
    import supply.{blockPool, genesisRuntime, leiosElections, leiosFetch, leiosVotes}
    def fail[A](e: NodeError): IO[A] = Handle[IO, NodeError].raise(e)
    def logged(event: NodeEvent): IO[Unit] = Log[IO].emit(event)
    val genesisGovernor = genesisRuntime.map(_.governor)
    // a build with Leios adds LeiosNotify and LeiosFetch to every connection's hot protocols, where
    // it has an endorser-block store; the other builds' connections are as they were
    val bundle = leiosFetch.fold(HotBundle.Release)(_ => HotBundle.of(options.referenceBuild))
    val peerSharing = setup.config.settings.peerSharingEnabled(options.forge.isDefined)
    val responders = responderSettings(options, setup.config.settings, bundle)
    // the connection manager (G2): one connection per peer address, limits, accounting
    val connectionEvents =
      Log.sink[ConnectionEvents, ConnectionEvent, IO].alongside(measured.connection)
    for
      seed <- IO.delay(java.util.concurrent.ThreadLocalRandom.current().nextLong())
      sharing <- PeerSharingRuntime.create[IO](seed)
      // whether the immutable tip can forecast the current slot, which the LeiosNotify clients wait
      // for before each request (`awaitImmTipCanForecastNow`), kept beside the fetch decision
      leiosGate <- LeiosForecastGate.create[IO]
      // the servers tell of what they send only where a sink wants the lines
      handlers = ServerHandlers[IO, NtNHeader](
        NtNHeader.codec,
        server.source,
        server.blocks,
        mempool.sink(fatalSink),
        peerSharing = Some(sharing.source),
        leiosFetch = leiosFetch.map(_.responder),
        leiosNotify = leiosFetch.map(_.notifier),
        diffusion = Option.when(EventKind.served.exists(options.log.admits))((connection, event) =>
          if options.log.admits(EventKind.of(event)) then
            logged(NodeEvent.Diffusion(connection, event))
          else IO.unit
        )
      )
      manager <- ConnectionManager.create[IO](
        connectionLimits(options, setup.config.settings, seed),
        Some(connectionEvents)
      )
      egress <- chain.fresh.flatTraverse(reading =>
        W49NodeEgress.create[IO](
          options.referenceBuild.egress,
          setup.config.settings.leios,
          seed,
          options.churnInterval.getOrElse(Churn.Intervals().deadline),
          reading
        )
      )
      registerEgress = W49NodeEgress.writers(
        options.referenceBuild.egress,
        setup.config.settings.leios.egressPollInterval,
        egress.map(_.connections)
      )
      _ <- collectors.add(Collectors.connections(manager))
      fetchModeRef <- Ref.of[IO, FetchMode](FetchMode.BulkSync)
      peerMetrics <- Ref.of[IO, PeerMetrics[PeerNetwork.Addr]](PeerMetrics.empty())
      chainSyncHeights = new Peer.HeightSnapshot[IO]:
        def capture = ref.get.map { chain =>
          val refs = chain.anchor.block.toVector ++ chain.blocks.map(_._1)
          Peer.HeightSnapshot.Captured(
            chain.blocks.reverse.map(_._1.point) :+ chain.anchor.point,
            refs
              .map(block => block.point -> Option(block.blockNo))
              .toMap
              .updated(ChainSync.Point.Origin, None)
          )
        }
        def unavailable[A](cause: xyz.kd5ujc.scarab.ledger.ChainSyncInternalProblem): IO[A] =
          fatalSink(Fatal.Internal(cause)) *> IO.never[A]
      // The inbound governor serves our chain on accepted connections and tracks the peer's
      // activity; our clients run only where the outbound governor promotes a peer.
      governor <- InboundGovernor.create[IO](
        manager,
        InboundGovernor.Config(
          genesis.networkMagic,
          responders
        ),
        handlers,
        events = Some(Log.inbound[IO].alongside(measured.inbound)),
        sharing = Some(sharing),
        egress = registerEgress,
        muxCounters = instruments.muxCounters.map(_.remote)
      )
      // The outbound peer network (G1): the governor chooses the peers, moves them between
      // temperatures and replaces the ones that fail; the Genesis State Machine tells it
      // whether the ledger is too old.
      (targets, syncTargets) <- governorTargets(options, setup)
        .fold(e => fail[(Targets, Targets)](e), IO.pure)
      lost <- Reconnects.create[IO](instruments.followerEvents)
    yield
      val chainView = new PeerNetwork.ChainView[IO]:
        def tip = ref.get.map(c => c.tipRef.map(t => (t.slot, t.hash.hashCode.toLong)))
        def geometry = ref.get.map(_.state.geometry(genesis.geometry))
      val marker =
        options.db.fold(GsmRunner.Marker.none[IO])(d => GsmRunner.Marker.file[IO](d.resolve("gsm")))
      // the inbound governor runs beside the server, so dialled duplex connections are registered
      // with it only when the node listens (responder mode)
      val inboundGovernor =
        run.listening.map(_ => sharing.tracked(_, ConnectionState.DataFlow.Duplex, _))
      val hot = OutboundPeers.Hot[IO](
        magic = genesis.networkMagic,
        network = NodeToNode
          .Settings(
            offerPeerSharing = peerSharing,
            maxVersion = setup.config.settings.maxNtnVersion(bundle.versions),
            bundle = bundle
          )
          .sharing(options.referenceBuild)
          .pipelining(options.referenceBuild, options.chainSyncWindow.high)
          .offering(options.referenceBuild),
        peer = Peer.Settings(
          SocketAddress.Wildcard,
          genesis.networkMagic,
          readAhead = options.readAhead,
          network = NodeToNode
            .Settings()
            .sharing(options.referenceBuild)
            .pipelining(options.referenceBuild, options.chainSyncWindow.high)
            .offering(options.referenceBuild),
          byronEpochSlots = genesis.geometry.byron.epochSlots,
          pipelineWindow = options.chainSyncWindow,
          referenceBuild = Some(options.referenceBuild)
        ),
        follow = (peer, track) => scheduling.compute.within(follower.session(peer, track)),
        heightSnapshot = chainSyncHeights,
        headers = Some(headers.nodeChain),
        transactions = Some(mempool.source),
        observe = Some(headers.observePeer),
        pool = blockPool,
        versus = candidate => follower.versus(candidate),
        lost = lost,
        fatal = fatalSink,
        serve = Some(handlers),
        server = responders,
        genesis = genesisRuntime,
        inboundGovernor = inboundGovernor,
        egress = registerEgress,
        muxCounters = instruments.muxCounters.map(_.remote),
        leios = leiosFetch,
        leiosNotify = (
          leiosVotes,
          leiosElections,
          headers.rules.announcementRules,
          headers.rules.leiosViews
        ).mapN { (votes, elections, check, views) =>
          LeiosNotifyContext[IO](
            votes,
            new LeiosNotifyView[IO]:
              def immutable = ref.get.map(c =>
                LeiosImmutableTip.of(headers.rules, check, views)(c.anchor.state, c.anchor.block)
              )
              def election(
                  imm: LeiosImmutableTip,
                  at: xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
              ) = elections.of(imm, at)
              def gate = leiosGate.gate
            ,
            headers.slotClock,
            event => logged(NodeEvent.LeiosNotify(event)),
            AnnouncedHeaders(genesis.geometry.byron.epochSlots, options.referenceBuild)
          )
        }
      )
      val emitOutput = (out: Output[PeerNetwork.Addr]) =>
        measured.peerSelection(out) *> (out match
          case Output.EstablishmentFailed(peer, error) =>
            logged(NodeEvent.PeerEstablishmentFailed(peer, error))
          case Output.Traced(trace)      => logged(NodeEvent.PeerSelection(trace))
          case Output.Churned(trace)     => logged(NodeEvent.PeerChurn(trace))
          case Output.LedgerPeers(trace) => logged(NodeEvent.LedgerPeers(trace))
          case Output.LocalRoots(trace)  => logged(NodeEvent.LocalRoots(trace))
          case Output.Counted(c)         => logged(NodeEvent.PeerCounters(c))
          case Output.Connections(c)     => logged(NodeEvent.OutboundConnections(c)))
      // the network starts from the configuration in force, which a SIGHUP during start-up may
      // have read again, as the reference's diffusion reads the variables its initial handler
      // wrote (`Run.hs` 412-435)
      // the Leios fetch decision loop runs as long as the peer network does, reading the slot the
      // node's blockchain time publishes and the closure's bound forecast from the immutable tip
      // (`NodeKernel.hs:580-593` at ouroboros-consensus 2416493b)
      val leiosKernel = leiosFetch.traverse_(node =>
        BlockchainTime
          .ofChain[IO, MirrorState](
            headers.slotClock,
            ref.get,
            chain.txClock,
            problem => fatalSink(Fatal.Internal(problem)),
            cause => fatalSink(Fatal.Defect(cause))
          )
          // The kernel takes the claims for the Recovery Path (`leiosFetchCertificateFocuser`,
          // `LeiosFetch/Kernel.hs` 764-796 at ouroboros-consensus ee9649b0): each claim the check
          // newly establishes focuses its election on the endorser block it certifies, which is how
          // one whose announcement was missed is fetched (issue 1566). The pool prunes the claims,
          // with the acquired set.
          .flatMap(time =>
            node.kernel[LeiosFetchNode.Unforecast](
              time.currentSlot.map(_.map(xyz.kd5ujc.scarab.protocol.LeiosWord.Word64.clamped)),
              ref.get.map(current =>
                LeiosFetchNode.forecasts(
                  headers.rules,
                  current.anchor,
                  genesis.geometry.slotLengthMillis
                )
              ),
              immutableTips(chain),
              supply.leiosClaims.consume,
              fault =>
                fatalSink(fault match
                  case KernelFault.Storage(cause) => Fatal.Storage(StorageError.LeiosStore(cause))
                  case KernelFault.Defect(cause)  => Fatal.Defect(cause))
            ) *>
              leiosGate.kept(
                time,
                blockPool.leios.immutableSlots,
                slot =>
                  ref.get.map(current =>
                    LeiosFetchNode
                      .forecast(
                        headers.rules,
                        current.anchor,
                        xyz.kd5ujc.scarab.protocol.LeiosWord.Word64.clamped(slot)
                      )
                      .isRight
                  ),
                cause => fatalSink(Fatal.Defect(cause))
              )
          )
      )
      val network = leiosKernel *> Resource
        .eval(run.hangup.pending.set(None) *> run.hangup.network.get)
        .flatMap(inForce =>
          PeerNetwork.resource[IO](
            PeerNetwork.Settings(
              inForce.roots,
              targets,
              consensusMode = setup.config.settings.consensusMode,
              diffusionMode =
                setup.config.settings.diffusionMode.getOrElse(DiffusionMode.InitiatorAndResponder),
              syncTargets = syncTargets,
              minBigLedgerPeersForTrustedState =
                setup.config.settings.minBigLedgerPeersForTrustedState,
              peerSharing = peerSharing,
              intervals = options.churnInterval.fold(Churn.Intervals())(Churn.Intervals.every),
              timeouts = options.churnInterval.fold(Churn.Timeouts())(Churn.Timeouts().within),
              seed = seed,
              snapshot = inForce.snapshot
            ),
            PeerNetwork.tcp[IO](10.seconds, run.listening.fold(NodeAddresses.none)(_.own)),
            manager,
            OutboundPeers.Config(),
            hot,
            chainView,
            fetchModeRef,
            emitOutput,
            (phase, event) =>
              blockPool.fetchCoordinator.transitionGenesis(
                genesisGovernor.traverse_(_.setPhase(phase))
              ) *> supply.caughtUp
                .set(phase == xyz.kd5ujc.scarab.network.selection.Gsm.Phase.CaughtUp) *>
                measured.gsm(phase) *>
                logged(NodeEvent.GsmTransition(phase, event)),
            phase =>
              blockPool.fetchCoordinator.transitionGenesis(
                genesisGovernor.traverse_(_.setPhase(phase))
              ) *> supply.caughtUp
                .set(phase == xyz.kd5ujc.scarab.network.selection.Gsm.Phase.CaughtUp) *>
                measured.gsm(phase),
            mode =>
              blockPool.fetchCoordinator.setMode(mode) *>
                measured.fetchMode(mode) *> logged(NodeEvent.FetchModeChanged(mode)),
            marker,
            LedgerPeersSource.fromChain[IO, MirrorState](ref.get),
            sharing = Some(sharing),
            immutable = immutable,
            genesisReadings = genesisRuntime.map(_.gsmReadings(follower.versusHeaders)),
            peerMetrics = Some(peerMetrics),
            egress = egress,
            listening = run.listening.map(_.own),
            poolDns = Some(PeerDns.w49Pools[IO])
          )
        )
      // the node-to-node server; a failure to set up its socket, or an accept loop that stops,
      // stops the node, as the reference's `Server.with` that throws ends its diffusion
      // (`Diffusion.hs` 738-760 and 905-911)
      val relay = (raise: Raise[IO, DiffusionFailure]) =>
        given Raise[IO, TcpSocketError] =
          Peer.contramapped[IO, DiffusionFailure, TcpSocketError](raise)(
            DiffusionFailure.NodeToNode(_)
          )
        run.listening.fold(Resource.pure[IO, IO[DiffusionFailure]](IO.never))(listening =>
          BearerServer
            .listen[IO, NetworkError](
              TcpListeners.configured[IO],
              listening.address,
              trace => logged(NodeEvent.RemoteServer(trace)),
              maxConnections = None,
              beforeAccept = Some(
                AcceptedConnectionsLimit
                  .rateLimit(manager, options.accepted(setup.config.settings), connectionEvents)
              )
            )((remote, failure) =>
              ListenerFailures.report(remote.toString, failure, logged, fatalSink)
            ) { (bearer, remote) =>
              governor.serve(bearer, remote).void
            }
            // the inbound governor's loop runs while the server does, and a defect of it ends the
            // server, as the reference's `Server.with` runs both and ends with either
            .evalMap(server =>
              logged(NodeEvent.Listening(server.address.toString))
                .as(IO.race(server.stopped, governor.run).map(_.merge))
            )
        )
      Connections(manager, governor, network, relay)

  /** What the forger reports: to the log and the metrics. */
  private def forgeEvents(measured: EventMetrics[IO])(using Log[IO]): ForgeEvents[IO] =
    Log.forge(measured.forge)

  /** The services beside the peer network: the node-to-client server, the forger with `--forge`,
    * the stall watchdog and the memory report.
    */
  /** What the adaptive-endorsement controller reads ([[LeiosAdaptiveEndorsements.Env]]): whether
    * the GSM's state is CaughtUp; what a state's tip announced (`getCertifiableLeiosAnnouncement`,
    * its chain-dependent state's announcement, [[LeiosCertification.announcement]]); whether a
    * block in a slot could certify it, as header validation decides it on the state ticked to the
    * slot (`leiosAnnouncementToCertify`, ouroboros-consensus d6856cd1
    * `Ouroboros/Consensus/Leios/AdaptiveEndorsements.hs:181-188`): an announcement of the slot's
    * epoch (the tick across a boundary leaves none, `Praos2.State.newEpoch`) whose certification
    * gap of the state's parameters has elapsed by the slot (`minCertificationSlot`, a gap that
    * cannot be computed counting as not certifiable, as the reference's `either (const False)`);
    * and whether the vote state holds the announcing block's certificate (`getCertificate`).
    */
  private def adaptiveEnv(
      baseGeometry: xyz.kd5ujc.scarab.ledger.EpochGeometry,
      votes: LeiosVotes[IO],
      caught: IO[Boolean]
  ): LeiosAdaptiveEndorsements.Env[IO, MirrorState] =
    new LeiosAdaptiveEndorsements.Env[IO, MirrorState]:
      def caughtUp: IO[Boolean] = caught
      def announced(state: MirrorState): Option[xyz.kd5ujc.scarab.protocol.EbPoint] =
        xyz.kd5ujc.scarab.consensus.leios.LeiosCertification.announcement(state.protocol.dep)
      def certifiable(state: MirrorState, slot: BigInt): Boolean =
        (
          announced(state),
          xyz.kd5ujc.scarab.consensus.state.MirrorStep
            .nesOf(state)
            .flatMap(MirrorDijkstra.inDijkstra)
        ).tupled
          .exists { (point, nes) =>
            val geometry = state.geometry(baseGeometry)
            val pp = xyz.kd5ujc.scarab.ledger.rules.EraLedger.curPParams(nes.es.ls.utxo.gov)
            geometry.epochOf(slot) == geometry.epochOf(point.slot.toBigInt) &&
            xyz.kd5ujc.scarab.consensus.leios.LeiosVoting
              .minCertificationGap(
                BigInt(geometry.slotLengthMillis),
                pp.leiosAnnouncementPeriodLength,
                pp.leiosVotePeriodLength,
                pp.leiosDiffusionPeriodLength
              )
              .exists(gap => slot >= point.slot.toBigInt + gap)
          }
      def reached(announcer: xyz.kd5ujc.scarab.crypto.bls.RbHash): IO[Boolean] =
        votes.certificate(announcer).map(_.isDefined)

  private def served(
      run: Startup,
      instruments: Instruments,
      chain: Chain,
      headerRules: NodeHeaderRules[MirrorState],
      globals: xyz.kd5ujc.scarab.ledger.LedgerGlobals,
      leiosStore: Option[LeiosStore[IO]],
      leiosFetch: Option[LeiosNode.Any[IO]],
      leiosVotes: Option[LeiosVotes[IO]],
      caughtUp: IO[Boolean],
      started: StartFloor
  )(using
      Log[IO],
      Metrics[IO],
      Stateful[IO, VolatileChain[MirrorState]],
      Assertions[IO]
  ): IO[Services] =
    import run.{credentials, genesis, options, setup, store}
    import instruments.{collectors, fatalSink, measured, watchdog}
    import chain.{chainGate, follower, mempool, ref, server}
    def logged(event: NodeEvent): IO[Unit] = Log[IO].emit(event)
    def lasting(body: IO[Nothing]): Resource[IO, Unit] = Main.lasting(fatalSink)(body)
    val byronGenesis = setup.byronParams
    val ledgerConfig = LedgerConfig.answer(setup.ledgerConfig)
    val queryEnv = instruments.eraStarts.get.map(observed =>
      QueryEnv(
        byronGenesis
          .map(_.startTime)
          .fold(genesis.geometry.systemStart)(java.time.Instant.ofEpochSecond),
        genesis.geometry,
        setup.praos.forks,
        byronGenesis.fold(
          EraHistory.ByronParams(
            genesis.geometry.k * 10,
            BigInt(20000),
            genesis.geometry.k
          )
        )(b =>
          EraHistory
            .ByronParams(b.epochSlots, b.slotLengthMillis, b.securityParam)
        ),
        setup.globals.maxSupply,
        genesis.raw,
        setup.mirrorEnv(observed).ledger,
        observed,
        genesis.networkMagic,
        ledgerConfig,
        run.layout
      )
    )
    // the node-to-client server; a failure to set it up, or an accept loop that stops,
    // stops the node as the reference's `DiffusionErrored` does
    val local = (raise: Raise[IO, DiffusionFailure]) =>
      given Raise[IO, DiffusionFailure] = raise
      options.localSocket.fold(Resource.pure[IO, IO[DiffusionFailure]](IO.never))(path =>
        localServer(
          LocalSockets.jdk[IO],
          path,
          genesis.networkMagic,
          logged,
          W49NodeEgress.localWriter(options.referenceBuild.egress),
          instruments.muxCounters.flatMap(_.local),
          setup.config.settings.ntcVersionOffer(options.referenceBuild)
        ) { ends =>
          // the Leios build sends a certifying block with its endorser block's transactions
          // (consensus#2566, [[ntc.CertifiedEbTxs]]); a release build sends blocks as stored
          val blocks = leiosStore.fold(server.blockSource(ends)) { leios =>
            server
              .blockSource(ends)
              .evalMap(stored =>
                ntc.CertifiedEbTxs.following[IO](
                  stored,
                  eb =>
                    Handle
                      .allow[LeiosStoreError](leios.lookupEbClosure(eb).map(_.map(_.map(_._2))))
                      .rescue(e => ends(Fatal.Storage(StorageError.LeiosStore(e))) *> IO.never),
                  point => StorageBoundary.run(ends)(server.blockAt(point)),
                  reason => ends(Fatal.Internal(reason)) *> IO.never,
                  options.referenceBuild
                )
              )
          }
          LocalBackends(
            LocalSubmission.handler(mempool, globals.referenceBuild)(ends),
            Some(
              StateQuerySource[IO, MirrorState](ref, queryEnv, store, chainGate, run.layout.layout)
            ),
            Some(blocks),
            Some(LocalMonitor.source(mempool, globals.referenceBuild))
          )
        }
      )
    // adaptive endorsements (`readEbCapacityScale`, ouroboros-consensus d6856cd1
    // `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel.hs:678-692`):
    // configured in the Leios build, a controller follows the selection and moves the share of the
    // endorser-block capacity the forger forges with; else the forger forges at the whole capacity
    val adaptive = (setup.config.settings.leios.adaptiveEndorsements, leiosVotes).tupled
    for
      adaptiveScale <- adaptive.traverse(_ =>
        Ref.of[IO, xyz.kd5ujc.scarab.node.mempool.EbCapacityScale](
          xyz.kd5ujc.scarab.node.mempool.EbCapacityScale.full
        )
      )
      // the credentials were read at start-up, before the sockets ([[follow]]), also for a node
      // started as non-producing, as the reference reads them (`Run.hs` 195-201)
      forging <- (options.forge, credentials).tupled.traverse { (files, pool) =>
        for
          source <- HotKeySource.files[IO](
            files.vrfSkey,
            files.kesSkey,
            files.opCert,
            files.blsSkey
          )
          forger <- {
            given TxClock[MirrorState] = chain.txClock
            // the pool's snapshot of a Conway or a Dijkstra slot (`getSnapshotFor`) is its held
            // transactions revalidated on the ticked state of the slot (`ConwaySnapshots.ofPool`,
            // `DijkstraSnapshots.ofPool`);
            // the endorser blocks it forges go to the fetch's handlers and store; the node does not
            // adapt their capacity (`LeiosAdaptiveEndorsements`, #54)
            // a block of the Leios build certifies what its parent announced once the store
            // has downloaded the closure and the vote state holds a certificate for the parent
            // (`decideLeiosCertify`, `partitionMempool`, `NodeKernel/Forge.hs:324-396, 760-869`
            // at ouroboros-consensus 2416493b)
            val snapshotEvents =
              Some(Log.mempool[IO](options.log.admits).alongside(measured.mempool))
            val certifying = (leiosStore, leiosVotes).tupled.map { (leios, votes) =>
              LeiosCertifier[IO](
                leios,
                votes.certificate,
                Some(store),
                (state, slot) =>
                  MirrorDijkstra.envAt(
                    state,
                    slot,
                    xyz.kd5ujc.scarab.protocol.Era.Dijkstra,
                    setup.praos,
                    globals,
                    setup.byronHistory,
                    run.plutus
                  )
              )
            }
            // the certified closure applied off the forging path as soon as the tip announces an
            // endorser block whose closure the store holds, kept for the block that certifies it
            // (`Forger.warming`, [[LeiosCertifying.memoized]], #1380)
            (
              certifying.traverse(LeiosCertifying.memoized[IO, MirrorState](_)),
              // the pool's snapshots, with the certifying view `Forger.warming` keeps (#1380)
              DijkstraSnapshots.ofPool[IO](
                mempool,
                Some(store),
                chain.mempoolEnvironment.ask[MempoolEnv],
                snapshotEvents
              )
            ).flatMapN { (memoized, dijkstraSnapshots) =>
              Forger.create[IO, MirrorState](
                setup.praos,
                globals,
                run.plutus,
                setup.forgedProtocolVersion(options.producerSignal),
                pool,
                follower,
                mempool,
                headerRules,
                forgeEvents(measured),
                started,
                utxoStore = Some(store),
                source = Some(source),
                enabled = !options.startsNonProducing(setup.config.settings),
                handOver = setup.handOver,
                earlierSnapshots = Some(
                  new EarlierSnapshots(
                    mempool,
                    Some(store),
                    chain.mempoolEnvironment.ask[MempoolEnv],
                    snapshotEvents
                  )
                ),
                conwaySnapshots = Some(
                  ConwaySnapshots.ofPool[IO](
                    mempool,
                    Some(store),
                    chain.mempoolEnvironment.ask[MempoolEnv],
                    snapshotEvents
                  )
                ),
                dijkstraSnapshots = Some(dijkstraSnapshots),
                onForgedEb = leiosFetch.map(_.onForged),
                ebCapacityScale = adaptiveScale.map(_.get),
                certifying = memoized,
                preparedForging = setup.config.settings.leios.preparedForging,
                poolEnvironment = Some(chain.mempoolEnvironment.ask[MempoolEnv])
              )
            }
          }
        yield forger
      }
      // a node without credentials traces that it does not forge, as the reference does
      // (`Run.hs` 248-252, with no block forging)
      _ <- forgeEvents(measured)
        .emit(ForgeEvent.BlockForgingUpdate(BlockForgingState.DisabledBlockForging))
        .whenA(forging.isEmpty)
      _ <- forging.traverse_(f =>
        collectors.add(Collectors.forging(f.stats)) *>
          collectors.add(Collectors.schedule(f.scheduleView)) *>
          collectors.add(Collectors.adoptionPending(f.adoptionView))
      )
      // the chain we start from is progress made: the watchdog counts from here
      _ <- ref.get.flatMap(c => c.tipRef.traverse_(t => watchdog.extended(t.blockNo)))
    yield
      // the adaptive-endorsement controller, forked with the node kernel whether or not it forges
      // (`forkLinkedThread registry "NodeKernel.leiosAdaptiveEndorsements"`, `NodeKernel.hs:682-692`
      // at ouroboros-consensus d6856cd1)
      val adapting = (adaptive, adaptiveScale).tupled.fold(Resource.unit[IO]) {
        case ((config, votes), scale) =>
          LeiosAdaptiveEndorsements
            .run[IO, MirrorState](
              config,
              adaptiveEnv(genesis.geometry, votes, caughtUp),
              follower.committedChain.discrete.map(LeiosAdaptiveEndorsements.Tip.of),
              scale,
              sample =>
                Log[IO].emit(
                  LeiosKernelEvent.AdaptiveEb(sample): LeiosKernelEvent[LeiosVoter.Invalid]
                )
            )
            .background
            .void
      }
      // The process owns the forger loop; SIGHUP is installed with the live network below.
      val production = adapting *> forging.fold(Resource.unit[IO])(f =>
        f.run.flatMap(_.fold(fatalSink, _ => IO.unit)).background.void
      )
      // the reference arms the limit once its chain database is open, and watches the tip of the
      // current chain (`maybeSpawnOnSlotSyncedShutdownHandler`, cardano-node 11.1.3
      // `Cardano/Node/Handlers/Shutdown.hs` 152-187; `Run.hs` 400-402)
      val limited = options.shutdownOn.fold(Resource.unit[IO])(limit =>
        Resource.eval(logged(NodeEvent.ShutdownArmedAt(limit))) *>
          ShutdownOn
            .reached(limit, follower.committedChain.discrete.map(_.tipRef))
            .flatMap(
              _.traverse_(tip =>
                logged(NodeEvent.RequestingShutdown(limit, tip)) *> instruments.synced.complete(tip)
              )
            )
            .attempt
            .flatMap(_.fold(cause => fatalSink(Fatal.Defect(cause)), IO.pure))
            .background
            .void
      )
      val watching =
        limited *>
          (if options.stallMinutes <= 0 then Resource.unit[IO]
           else
             val period = (options.stallMinutes.minutes / 10).max(1.second).min(30.seconds)
             lasting(watchdog.run(period)))
      val reporting =
        if options.memoryReportSeconds <= 0 then Resource.unit[IO]
        else
          val stores = Handle
            .allow[NodeError](store.memory)
            .rescue(_ => IO.pure(Map.empty[String, Long]))
          lasting(
            (IO.sleep(options.memoryReportSeconds.seconds) *>
              MemoryReport
                .sample(stores)
                .flatMap(sample => logged(NodeEvent.Memory(sample)))).foreverM
          )
      val sampling =
        if !options.log.admits(EventKind.ResourceStats) then Resource.unit[IO]
        else
          Resource
            .eval(ResourceStats.Sampler.create[IO])
            .flatMap(sampler =>
              lasting(
                fs2.Stream
                  .fixedRateStartImmediately[IO](1.second)
                  .evalMap(_ =>
                    sampler.sample.flatMap(_.traverse_(s => logged(NodeEvent.Resources(s))))
                  )
                  .compile
                  .drain *> IO.never
              )
            )
      // The clock is acquired within the fiber, as the reference's metrics thread runs apart from
      // the node's start (`async ledgerMetricsThread`, cardano-node 938cba99 `LedgerMetrics.hs`
      // 52-53): before the system start it waits there, and the peer network starts without it.
      // The thread is linked to the node's, so a failure of its clock ends the node, as that of the
      // Leios kernel's clock does: a relay has no forger's clock to say what is wrong with the time
      val measuring =
        if !options.log.admits(EventKind.LedgerMetrics) then Resource.unit[IO]
        else
          BlockchainTime
            .ofChain[IO, MirrorState](
              SlotClock.system[IO](ref.get.map(_.state.geometry(genesis.geometry))),
              ref.get,
              chain.txClock,
              problem => fatalSink(Fatal.Internal(problem)),
              cause => fatalSink(Fatal.Defect(cause))
            )
            .use(time =>
              LedgerMetrics
                .perSlot(time)(slot =>
                  // a state whose ledger cannot be read has no line: the reference's always can
                  ref.get.flatMap(now =>
                    LedgerMetrics
                      .of(slot, now)
                      .traverse_(metrics => logged(NodeEvent.LedgerMeasured(metrics)))
                  )
                )
                .compile
                .drain
            )
            // a failure of the clock's acquisition, its first reading included, ends the node too
            .handleErrorWith(cause => fatalSink(Fatal.Defect(cause)))
            .background
            .void
      Services(local, forging, production, watching, reporting *> sampling *> measuring)

  /** The run itself: the decision loops, the selection worker and the peer network with the
    * services beside it, until a signal, a fault, a stall exit, `--seconds` or a failure of the
    * node-to-client side ends it.
    */
  private def ran(
      run: Startup,
      instruments: Instruments,
      rules: Rules,
      chain: Chain,
      supply: Supply,
      connections: Connections,
      services: Services,
      receivedBlocks: Option[ReceivedBlocks[IO]]
  )(using
      Handle[IO, NodeError],
      Log[IO],
      Metrics[IO]
  ): IO[RunEnd] =
    import run.{cliPeers, genesis, loaded, options, scheduling, setup, store, topology}
    import instruments.{collectors, fatalSink, metrics, stall}
    import chain.{follower, ref}
    import supply.{blockPool, genesisRuntime}
    import connections.{manager, network, relay}
    import services.{forging, local, production, reporting, watching}
    def fail[A](e: NodeError): IO[A] = Handle[IO, NodeError].raise(e)
    def logged(event: NodeEvent): IO[Unit] = Log[IO].emit(event)
    val decisionMaintenance = maintainDecisions(blockPool, genesisRuntime, fatalSink)
    // the certificate check of each block added, with what validating its header revealed
    // ([[LeiosClaimCheck]]), its outcome traced; a rejected claim is the block's invalidity
    // (`checkLeiosCert`, ouroboros-consensus ee9649b0 `Storage/ChainDB/Impl/ChainSel.hs` 527-546)
    val precheck = LeiosClaimCheck.arrival[IO](
      LeiosClaimCheck.precheck[IO](supply.leiosClaims, rules.rules.seated, supply.forgedCertRb),
      logged
    )
    // the certifying blocks the start does not select are forgotten, once the start's chain
    // selection is done and under its lock, before any other selection
    // (`forgetLeiosCertsAtStartUpExcept`, ouroboros-consensus 2416493b
    // `Storage/ChainDB/Impl.hs:266-274`; `docs/website/contents/explanations/valid_claims_startup.md`):
    // block fetch fetches one again when a candidate needs it, and its admission prechecks its
    // certificate, which no block stored before the start would otherwise meet (issue 1566). The
    // selection kept is the start's whole: from the immutable tip the stores opened at, through
    // the blocks the selection made immutable, to its tip
    val forgetCertifying: IO[Unit] =
      (ref.get, receivedBlocks.traverse(_.links)).flatMapN { (c, links) =>
        val immutable =
          (links, c.anchor.block).mapN((l, at) => ReceivedBlocks.ancestry(l, at.hash, chain.opened))
        blockPool
          .forgetLeiosCertsExcept(
            immutable.getOrElse(Set.empty) ++ chain.opened.map(_.hash) ++
              c.anchor.block.map(_.hash) ++ c.blocks.map(_._1.hash)
          )
          .flatMap(gone => logged(NodeEvent.ForgotLeiosCertBlocks(gone.size)))
      }
    // the mux counters' loop runs while the network and its servers do, from before they accept
    // until they end, as the reference's `withCounters` races it with diffusion: whichever ends
    // first ends the other, and a failure of the loop's ends the run as a diffusion error does
    def counted[A](raise: Raise[IO, DiffusionFailure])(body: IO[A]): IO[A] =
      NodeMuxCounters.during(
        instruments.muxCounters,
        metrics,
        (set, counts) => logged(NodeEvent.MuxCountersRead(set, counts)),
        cause => raise.raise(DiffusionFailure.Defect(cause))
      )(body)
    val running = (raise: Raise[IO, DiffusionFailure]) =>
      decisionMaintenance
        // the expiry worker's failure stops the node, raised here (FIB-2)
        .flatMap(_ => blockPool.maintenance.flatMap(ended => Main.raised(fatalSink)(ended.get)))
        // the mempool's watcher, forked before anything adopts, as `openMempool` forks it
        .flatMap(_ => chain.synchronization)
        .flatMap(_ =>
          selectionWorker(
            follower,
            blockPool,
            genesisRuntime.map(_.work),
            receivedBlocks,
            rules.warm,
            hash => IO(run.cache.holds(hash)),
            verifier(follower, blockPool, run.cache, rules.praosConfig),
            store,
            speculator(
              follower,
              blockPool,
              rules.rules,
              store,
              run.plutus.evaluator,
              rules.scripts
            ),
            collectors,
            fatalSink,
            setup.origin,
            precheck,
            forgetCertifying
          )
        )
        .surround(counted(raise)(network.use { net =>
          val reloadTopology: IO[Unit] =
            reloadNetwork(
              options,
              cliPeers,
              loaded,
              SnapshotPhase.Runtime,
              run.hangup.network,
              net.reloadRoots,
              net.setSnapshot
            ).void
          // a node without credentials finds none again (`updateBlockForging` with no credential
          // files reads an empty list, `Run.hs` 641-648)
          val reload =
            forging.fold(
              forgeEvents(instruments.measured)
                .emit(ForgeEvent.BlockForgingUpdate(BlockForgingState.DisabledBlockForging))
            )(f => f.reload.flatMap(_.fold(fatalSink, _ => IO.unit))) *>
              reloadTopology
          // the full handler (`installSigHUPHandler`, `Run.hs` 596), on every node as in the
          // reference; what a start-up SIGHUP read after the network took its own is applied
          val signals =
            Signals.hangup[IO](reload) *> Resource.eval(
              run.hangup.pending
                .getAndSet(None)
                .flatMap(_.traverse_(c => net.reloadRoots(c.roots) *> net.setSnapshot(c.snapshot)))
            )
          // the governor ends the node only by a fault (an invariant, the bootstrap timeout)
          val sync: IO[Unit] =
            collectors.add(Collectors.peerMetrics(net.metrics)) *>
              collectors.add(
                Collectors.txSubmissionServed(
                  net.outbound.sessionReports.map(_.map(_._2.lifetime))
                )
              ) *>
              IO.race(net.run, net.fatal.get).flatMap {
                case Left(done) => done
                case Right(fault) =>
                  PeerNetwork.fatalForGovernor(fault) match
                    case Some(nodeFault) => fatalSink(nodeFault) *> IO.never
                    case None            => fail[Unit](fault)
              }
          QueryServer
            .resource[IO, MirrorState](
              ChainView.fromRef(ref),
              options.query,
              follower.committedChain.discrete.map(_.tip),
              Some(store),
              Some(scheduling.stats.total.map(Reports.schedulingTotal)),
              Some(
                (manager.snapshot, net.state.get, net.outbound.sessionReports, IO.monotonic).mapN {
                  (connections, selection, sessions, now) =>
                    InboundGovernor
                      .json(connections)
                      .deepMerge(io.circe.Json.obj("sessions" -> OutboundPeers.json(sessions)))
                      .deepMerge(
                        io.circe.Json.obj(
                          "peerSelection" -> PeerNetwork.json(selection, now)
                        )
                      )
                }
              ),
              forging.map(f => (f.stats.byEpoch, f.hot.enabled).mapN(Reports.forgeReport)),
              Some(collectors.scrape)
            )(fatalSink)
            .flatMap(_ => relay(raise))
            .flatMap(relayStopped => local(raise).map(IO.race(relayStopped, _).map(_.merge)))
            .flatTap(_ => signals)
            .flatTap(_ => production)
            .flatTap(_ => supply.voting)
            .flatTap(_ => reporting)
            .flatTap(_ => watching)
            .use(serverStopped =>
              IO.race(sync, serverStopped.flatMap(raise.raise[DiffusionFailure, Unit])).void
            )
        }))
    for
      _ <- metrics.set(
        Catalogue.buildInfo,
        (BuildInfo.version, BuildInfo.scalaVersion, BuildInfo.gitCommit),
        1.0
      )
      _ <- logged(
        NodeEvent.started(options.peers, genesis, setup.config, topology, run.startedAt.reading)
      )
      // Praos mode with far to sync and no trusted roots says so once (ADR 0022)
      advisory <- (IO.realTimeInstant, ref.get).mapN((now, chain) =>
        SyncAdvisory.assess(
          setup.config.settings.consensusMode,
          topology,
          SyncAdvisory.position(chain.tipRef.map(_.slot), now, genesis.geometry)
        )
      )
      _ <- advisory.traverse_(logged)
      // a stall that lasts --stall-exit-after ends the run like a signal does: the stores
      // close and the shutdown snapshot is taken, then the process exits with its own code
      // SIGINT while the node runs ends the run as the reference's `UserInterrupt` does: traced
      // as `DiffusionErrored` (`Diffusion.hs` 905-911), the process then exits as interrupted
      interrupted <- Deferred[IO, Unit]
      ended <- Signals
        .interrupt[IO](interrupted.complete(()).void)
        .surround(
          IO.race(
            Handle
              .allow[DiffusionFailure] {
                val raised = running(summon[Raise[IO, DiffusionFailure]])
                options.seconds
                  .fold(raised)(s => raised.timeoutTo(s.seconds, IO.unit))
                  .as(Option.empty[DiffusionFailure])
              }
              .rescue(failure => IO.pure(Some(failure))),
            NonEmptyList
              .of(
                stall.exit.get.as(RunEnd.Stalled),
                instruments.faulted.get.map(RunEnd.Faulted(_)),
                interrupted.get.as(RunEnd.Interrupted),
                instruments.synced.get.map(RunEnd.Synced(_))
              )
              .reduceLeft((one, other) => IO.race(one, other).map(_.merge))
          )
        )
        .map {
          case Left(None)          => RunEnd.Finished
          case Left(Some(failure)) => RunEnd.Errored(failure)
          case Right(end)          => end
        }
      _ <- ended match
        case RunEnd.Interrupted =>
          logged(NodeEvent.DiffusionErrored(DiffusionFailure.UserInterrupt))
        case RunEnd.Errored(failure) =>
          logged(NodeEvent.DiffusionErrored(failure)) *>
            failedStart(s"DiffusionError ${failure.show}")
        case _ => IO.unit
      last <- ref.get
      _ <- finishedLine(ended, logged(NodeEvent.finished(last)))
    yield ended

  /** The `finished` line. After a stall exit the log may be the very thing that is stuck, and the
    * exit code must not wait for its last line.
    */
  /** The address the node-to-node server listens on: none when the configuration's `DiffusionMode`
    * is `InitiatorOnly`, whatever the flags say, as the reference then starts only its outbound
    * side and no server (ouroboros-network c45735a5 `Ouroboros/Network/Diffusion.hs` 765-803).
    */
  private[node] def listenAddress(
      options: Options,
      settings: ConfigSettings
  ): Option[SocketAddress[Host]] =
    options.listen.filterNot(_ => settings.diffusionMode.contains(DiffusionMode.InitiatorOnly))

  private[node] def finishedLine(ended: RunEnd, line: IO[Unit]): IO[Unit] = ended match
    case RunEnd.Stalled => StallDiagnostics.bounded[IO](5.seconds)(line)
    case _              => line

  /** How a run ended. */
  private[node] enum RunEnd:
    case Finished
    case Stalled
    case Faulted(fault: Fatal)

    /** A server of the node stopped, the node-to-node listener or the node-to-client one (the
      * reference's `DiffusionErrored`): the process exits with 1, as the reference's top-level
      * handler does.
      */
    case Errored(failure: DiffusionFailure)

    /** SIGINT ended the run. */
    case Interrupted

    /** The chain's tip reached `--shutdown-on-slot-synced` or `--shutdown-on-block-synced`: the
      * process exits with 0, as the reference's does (`throwIO ExitSuccess`, `Shutdown.hs` 181 and
      * 186).
      */
    case Synced(tip: BlockRef)

  private[node] def exitCode(end: RunEnd): ExitCode = end match
    case RunEnd.Finished       => ExitCode.Success
    case RunEnd.Stalled        => StallExitCode
    case RunEnd.Faulted(fault) => FaultExitCode(fault)
    case RunEnd.Errored(_)     => ExitCode.Error
    case RunEnd.Interrupted    => InterruptExitCode
    case RunEnd.Synced(_)      => ExitCode.Success

  /** The exit code of a run that ended because a stall lasted `--stall-exit-after`. */
  val StallExitCode: ExitCode = ExitCode(4)

  /** A run ended by SIGINT exits as a process killed by it would (128 + 2), as the reference's
    * does: GHC re-raises the signal once `UserInterrupt` reaches its top-level handler.
    */
  val InterruptExitCode: ExitCode = ExitCode(130)

  /** The exit code of a run that a session's failure stopped: the storage failed (5), the node
    * failed itself (6), something threw that nobody expected (7), or evaluation was unavailable
    * (8); the voting thread's failure is the node's own (6). A supervisor restarts the node from
    * its database; a storage failure is the one the reference also ends the node for
    * (`consensusRethrowPolicy`, `ShutdownNode`).
    */
  def FaultExitCode(fault: Fatal): ExitCode = fault match
    case _: Fatal.Unavailable => ExitCode(8)
    case _: Fatal.Storage     => ExitCode(5)
    case _: Fatal.Internal    => ExitCode(6)
    case _: Fatal.LeiosVoting => ExitCode(6)
    case _: Fatal.Defect      => ExitCode(7)
    // a library failed where a verdict is needed: the same class as an exception from a library
    case _: Fatal.Unverifiable => ExitCode(7)

  /** `30s`, `10m`, `2h`: a positive whole number of seconds, minutes or hours. */
  private[node] def parseDuration(text: String): Option[FiniteDuration] =
    val Pattern = raw"(\d+)([smh])".r
    text match
      case Pattern(n, unit) =>
        n.toLongOption.filter(_ > 0).map { count =>
          unit match
            case "s" => count.seconds
            case "m" => count.minutes
            case _   => count.hours
        }
      case _ => None

  /** The flags of the rule sets and the harness that J2.9 removed with them. A node started with
    * one is refused, not run: `--rules old` would otherwise run the era-indexed rules while the
    * operator believes it runs the old ones, and a flag that selected a rule set must never be
    * ignored in a consensus node. The refusal is a typed [[ConfigProblem.RemovedFlag]] and says
    * what to do.
    */
  private enum RemovedFlag(val flag: String, val instead: String):
    case Rules
        extends RemovedFlag(
          "rules",
          "the era-indexed rules are the only rules; drop the flag"
        )
    case MirrorCheck
        extends RemovedFlag(
          "mirror-check",
          "the chain's state is the mirror, so there is nothing to convert; `--snapshot-check full` reads each snapshot back and compares it"
        )
    case OnDivergence
        extends RemovedFlag("on-divergence", "the differential rules are gone; drop the flag")
    case ReproDir extends RemovedFlag("repro-dir", "the differential rules are gone; drop the flag")

    def refusal(usage: String): ConfigError =
      ConfigError(ConfigProblem.WithUsage(ConfigProblem.RemovedFlag(flag), s"$instead\n$usage"))

  private object RemovedFlag:
    def named(argument: String): Option[RemovedFlag] =
      values.find(r => argument == s"--${r.flag}")

  private val Usage =
    "usage: follow (--network preview|preprod|mainnet [--peer <host>:<port> ...] | (--genesis-dir <dir> | --config <config.json>) (--peer <host>:<port> [--peer ...] | --topology <topology.json>)) [--listen <host>:<port>] [--seconds N] [--query-listen off|P] [--query-port P] [--metrics-listen <host>:<port>] [--plutus-cases <dir>] [--db <dir>] [--adopt-legacy-network-identity] [--snapshot-every <N|Nslots|Nepochs>] [--keep-snapshots N] [--snapshot-check structure|full] [--mempool-bytes N] [--utxo-store memory|rocksdb] [--utxo-cache-mb N] [--utxo-warm-mb N] [--memory-report-seconds N] [--stall-minutes N] [--stall-exit-after <Ns|Nm|Nh>] [--stall-dump <dir>] [--churn-interval <Ns|Nm>] [--read-ahead N] [--chain-sync-low N] [--chain-sync-high N] [--max-inbound N] [--max-outbound N] [--cpu-threads N] [--plutus-workers N] [--plutus-vm scarab|scalus] [--dump-state <dir> [--dump-state-at <epoch-boundaries|epoch-boundaries/N|slot,slot,...>] [--dump-state-full]] [--local-socket <path>] [--forge --vrf-skey <file> --kes-skey <file> --opcert <file> [--shelley-bls-key <file>] [--key-lock on|off] [--producer-id scarab|opt-out]] [--start-as-non-producing-node] [--reference-build <build>] [--jit-workaround required|optional] [--assertions-file <path>] [--shutdown-on-slot-synced SLOT | --shutdown-on-block-synced BLOCK] " + LogSettings.Usage +
      "\n" + ReferenceBuildFlag.Help

  private val RunUsage =
    "usage: run [--config <config.json>] [--topology <topology.json>] [--database-path <dir>] " +
      "[--socket-path <path>] [--host-addr <IPv4 address>] [--port N] [--shelley-vrf-key <file> " +
      "--shelley-kes-key <file> --shelley-operational-certificate <file>] " +
      "[--shutdown-on-slot-synced SLOT | --shutdown-on-block-synced BLOCK] [a flag of follow ...]\n" +
      "The flags of cardano-node run, with its defaults; the credentials make the node forge.\n" + Usage

  /** Flags that take a value and may repeat. */
  private val RepeatedFlags = Set("peer") ++ LogSettings.RepeatedFlags

  /** Flags taking a value, other than the repeated ones. */
  private val ValueFlags = LogSettings.ValueFlags ++ Set(
    "genesis-dir",
    "config",
    "topology",
    "network",
    "seconds",
    "query-port",
    "query-listen",
    "metrics-listen",
    "plutus-cases",
    "db",
    "snapshot-every",
    "keep-snapshots",
    "snapshot-check",
    "listen",
    "mempool-bytes",
    "utxo-store",
    "utxo-cache-mb",
    "utxo-warm-mb",
    "memory-report-seconds",
    "stall-minutes",
    "stall-exit-after",
    "stall-dump",
    "churn-interval",
    "read-ahead",
    "chain-sync-low",
    "chain-sync-high",
    "max-inbound",
    "max-outbound",
    "cpu-threads",
    "plutus-workers",
    "plutus-vm",
    "dump-state",
    "dump-state-at",
    "local-socket",
    "vrf-skey",
    "kes-skey",
    "opcert",
    "shelley-bls-key",
    "key-lock",
    "jit-workaround",
    "producer-id",
    "reference-build",
    "assertions-file",
    ShutdownOn.SlotFlag,
    ShutdownOn.BlockFlag
  )

  private[node] def parse(args: List[String]): Either[ConfigError, Options] =
    parseWith(args, ForgingVmPolicy.Production)

  private[scarab] def parseWith(
      args: List[String],
      forgingVmPolicy: ForgingVmPolicy
  ): Either[ConfigError, Options] =
    args match
      case "follow" :: rest =>
        flags(Command.Follow, Usage)(rest, Map.empty).flatMap(
          optionsOf(_, Usage, Command.Follow, forgingVmPolicy)
        )
      case "run" :: rest =>
        flags(Command.Run, RunUsage)(rest, Map.empty)
          .flatMap(RunFlags.resolve(_, RunUsage))
          .flatMap(optionsOf(_, RunUsage, Command.Run, forgingVmPolicy))
      case _ => Left(ConfigError(ConfigProblem.WithUsage(ConfigProblem.Usage("follow"), Usage)))

  /** The flags of `command`, each name with its values. */
  private def flags(command: Command, usage: String)(
      rest: List[String],
      acc: Map[String, List[String]]
  ): Either[ConfigError, Map[String, List[String]]] =
    def bad[A](problem: ConfigProblem): Either[ConfigError, A] =
      Left(ConfigError(ConfigProblem.WithUsage(problem, usage)))
    def takesValue(name: String): Boolean =
      ValueFlags.contains(name) || RepeatedFlags(name) || command.adds(name)
    @annotation.tailrec
    def go(
        rest: List[String],
        acc: Map[String, List[String]]
    ): Either[ConfigError, Map[String, List[String]]] =
      rest match
        case Nil => Right(acc)
        // a value attached to an option that takes one; attached to a switch, the token is no
        // option at all, as optparse-applicative's switch matcher refuses it, and attached to a
        // removed flag it is refused as the flag alone is, with what to do instead
        case token :: tail if command.attached(token).isDefined =>
          command.attached(token).filter((flag, _) => takesValue(flag.drop(2))) match
            case Some((flag, value)) => go(flag :: value :: tail, acc)
            case None =>
              command
                .attached(token)
                .flatMap((flag, _) => RemovedFlag.named(flag))
                .fold(bad(ConfigProblem.UnknownFlag(token)))(removed =>
                  Left(removed.refusal(usage))
                )
        case "--forge" :: tail =>
          if acc.contains("forge") then bad(ConfigProblem.DuplicateFlag("--forge"))
          else go(tail, acc.updated("forge", List("true")))
        case (flag @ ("--start-as-non-producing-node" | "--non-producing-node")) :: tail =>
          val name = flag.drop(2)
          if acc.contains(name) then bad(ConfigProblem.DuplicateFlag(flag))
          else go(tail, acc.updated(name, List("true")))
        case flag :: _ if RemovedFlag.named(flag).isDefined =>
          Left(
            RemovedFlag
              .named(flag)
              .fold(ConfigError(ConfigProblem.WithUsage(ConfigProblem.UnknownFlag(flag), usage)))(
                _.refusal(usage)
              )
          )
        case "--dump-state-full" :: tail =>
          if acc.contains("dump-state-full") then
            bad(ConfigProblem.DuplicateFlag("--dump-state-full"))
          else go(tail, acc.updated("dump-state-full", List("true")))
        case "--adopt-legacy-network-identity" :: tail =>
          if acc.contains("adopt-legacy-network-identity") then
            bad(ConfigProblem.DuplicateFlag("--adopt-legacy-network-identity"))
          else go(tail, acc.updated("adopt-legacy-network-identity", List("true")))
        case flag :: value :: tail if RepeatedFlags(flag.drop(2)) && flag.startsWith("--") =>
          val name = flag.drop(2)
          go(tail, acc.updated(name, acc.getOrElse(name, Nil) :+ value))
        case flag :: value :: tail if flag.startsWith("--") =>
          val name = flag.drop(2)
          if !ValueFlags.contains(name) && !command.adds(name) then
            bad(ConfigProblem.UnknownFlag(flag))
          else if acc.contains(name) then bad(ConfigProblem.DuplicateFlag(flag))
          else go(tail, acc.updated(name, List(value)))
        // a final flag that takes no value here is unknown, as the reference's parser says an option it
        // does not know is invalid before it asks for an argument
        case flag :: Nil if flag.startsWith("--") =>
          val name = flag.drop(2)
          if ValueFlags.contains(name) || RepeatedFlags(name) || command.adds(name) then
            bad(ConfigProblem.MissingFlagValue(flag))
          else bad(ConfigProblem.UnknownFlag(flag))
        case other :: _ => bad(ConfigProblem.UnexpectedArgument(other))
    go(rest, acc)

  /** The options the flags give to `command`, whose usage is `usage`. */
  private def optionsOf(
      multi: Map[String, List[String]],
      usage: String,
      command: Command,
      forgingVmPolicy: ForgingVmPolicy
  ): Either[ConfigError, Options] =
    for
      // a flag given more than once (a repeated flag) reads its last value here
      flags = multi.flatMap((name, values) => values.lastOption.map(name -> _))
      invalid = (flag: String) =>
        ConfigError(
          ConfigProblem.WithUsage(
            ConfigProblem.FlagValue(flag, flags.getOrElse(flag, "")),
            usage
          )
        )
      dir = flags.get("genesis-dir").map(Path.of(_))
      config = flags.get("config").map(Path.of(_))
      topology = flags.get("topology").map(Path.of(_))
      network <- flags
        .get("network")
        .traverse(name => OfficialNetwork.byName.get(name).toRight(invalid("network")))
      // `--network` names the official files these name, so it is given without them
      replaced = Set("genesis-dir", "config", "topology").filter(flags.contains)
      _ <- Either.cond(
        network.isEmpty || replaced.isEmpty,
        (),
        ConfigError(
          ConfigProblem.WithUsage(
            ConfigProblem.ExclusiveFlags("--network", replaced.map(flag => s"--$flag")),
            usage
          )
        )
      )
      _ <- Either.cond(
        dir.isDefined || config.isDefined || network.isDefined,
        (),
        ConfigError(ConfigProblem.RequiredOneOf(Set("--genesis-dir", "--config", "--network")))
      )
      _ <- Either.cond(
        !flags.contains("adopt-legacy-network-identity") || flags.contains("db"),
        (),
        ConfigError(
          ConfigProblem.WithUsage(
            ConfigProblem.FlagDependency(Set("--adopt-legacy-network-identity"), "--db"),
            usage
          )
        )
      )
      peerTexts = multi.getOrElse("peer", Nil)
      _ <- Either.cond(
        peerTexts.nonEmpty || topology.isDefined || network.isDefined,
        (),
        ConfigError(ConfigProblem.RequiredOneOf(Set("--peer", "--topology", "--network")))
      )
      peers <- peerTexts.traverse(t =>
        Peer.parseAddress(t).leftMap(e => ConfigError(ConfigProblem.PeerAddress(e)))
      )
      seconds <- flags.get("seconds").traverse(_.toLongOption.toRight(invalid("seconds")))
      query <- (flags.get("query-listen"), flags.get("query-port")) match
        case (Some(_), Some(_)) => Left(invalid("query-listen"))
        case (Some(t), None)    => QueryListen.parse(t).toRight(invalid("query-listen"))
        case (None, Some(t)) =>
          Port.fromString(t).map(QueryListen.Loopback(_)).toRight(invalid("query-port"))
        case (None, None) => Right(command.defaultQuery)
      metricsListen <- flags
        .get("metrics-listen")
        .traverse(t => Peer.parseAddress(t).leftMap(e => ConfigError(ConfigProblem.PeerAddress(e))))
      interval <- flags
        .get("snapshot-every")
        .traverse(t => SnapshotInterval.parse(t).toRight(invalid("snapshot-every")))
      keep <- flags
        .get("keep-snapshots")
        .fold(Right(SnapshotPolicy.ReferenceKeep))(
          _.toIntOption.filter(_ > 0).toRight(invalid("keep-snapshots"))
        )
      check <- flags
        .get("snapshot-check")
        .fold(Right(SnapshotCheck.Structure))(t =>
          SnapshotCheck.parse(t).toRight(invalid("snapshot-check"))
        )
      listen <- flags
        .get("listen")
        .traverse(t => Peer.parseAddress(t).leftMap(e => ConfigError(ConfigProblem.PeerAddress(e))))
      localSocket = flags.get("local-socket")
      mempool <- flags
        .get("mempool-bytes")
        .traverse(_.toLongOption.flatMap(Word32.fromLong).toRight(invalid("mempool-bytes")))
      plutusVm <- flags
        .get("plutus-vm")
        .fold(Right(PlutusVm.Default))(v =>
          PlutusVm
            .parse(v)
            .leftMap(e =>
              ConfigError(ConfigProblem.WithUsage(ConfigProblem.PlutusVmUnknown(e), usage))
            )
        )
      _ <- Either.cond(
        forgingVmPolicy == ForgingVmPolicy.DevnetTestOnly || !flags.contains("forge") ||
          plutusVm != PlutusVm.Scalus,
        (),
        ConfigError(
          ConfigProblem.WithUsage(ConfigProblem.PlutusVmForgingUnsupported(plutusVm), usage)
        )
      )
      forge <-
        if !flags.contains("forge") then Right(None)
        else
          (
            flags.get("vrf-skey").toRight(invalid("vrf-skey")),
            flags.get("kes-skey").toRight(invalid("kes-skey")),
            flags.get("opcert").toRight(invalid("opcert"))
          ).mapN((v, k, o) =>
            Some(
              ForgeFiles(
                Path.of(v),
                Path.of(k),
                Path.of(o),
                flags.get("shelley-bls-key").map(Path.of(_))
              )
            )
          )
      utxoKind <- flags
        .get("utxo-store")
        .traverse(k => Either.cond(Set("memory", "rocksdb")(k), k, invalid("utxo-store")))
      cacheMb <- flags
        .get("utxo-cache-mb")
        .fold(Right(256))(_.toIntOption.filter(_ > 0).toRight(invalid("utxo-cache-mb")))
      warmMb <- flags
        .get("utxo-warm-mb")
        .traverse(_.toIntOption.filter(_ >= 0).toRight(invalid("utxo-warm-mb")))
      memoryReport <- flags
        .get("memory-report-seconds")
        .fold(Right(0))(_.toIntOption.filter(_ >= 0).toRight(invalid("memory-report-seconds")))
      stallMinutes <- flags
        .get("stall-minutes")
        .fold(Right(10))(_.toIntOption.filter(_ >= 0).toRight(invalid("stall-minutes")))
      stallExit <- flags
        .get("stall-exit-after")
        .traverse(v =>
          parseDuration(v)
            .filter(d => stallMinutes > 0 && d > stallMinutes.minutes)
            .toRight(invalid("stall-exit-after"))
        )
      churnInterval <- flags
        .get("churn-interval")
        .traverse(v =>
          parseDuration(v).filter(_ > Duration.Zero).toRight(invalid("churn-interval"))
        )
      readAhead <- flags
        .get("read-ahead")
        .fold(Right(128))(_.toIntOption.filter(_ > 0).toRight(invalid("read-ahead")))
      chainSyncLow <- flags
        .get("chain-sync-low")
        .fold(Right(200))(_.toIntOption.toRight(invalid("chain-sync-low")))
      chainSyncHigh <- flags
        .get("chain-sync-high")
        .fold(Right(300))(_.toIntOption.filter(_ > 0).toRight(invalid("chain-sync-high")))
      chainSyncWindow <- xyz.kd5ujc.scarab.network.ChainSyncPipelineDecision.Window
        .checked(chainSyncLow, chainSyncHigh)
        .leftMap(_ => invalid("chain-sync-low/chain-sync-high"))
      keyLock <- flags
        .get("key-lock")
        .fold(Right(true))(v =>
          Map("on" -> true, "off" -> false).get(v).toRight(invalid("key-lock"))
        )
      jitWorkaround <- flags
        .get("jit-workaround")
        .fold(Right(JitWorkaround.Policy.Required))(v =>
          JitWorkaround.Policy.byName.get(v).toRight(invalid("jit-workaround"))
        )
      producerSignal <- flags
        .get("producer-id")
        .fold(Right(ProducerSignal.Default))(v =>
          ProducerSignal.byName.get(v).toRight(invalid("producer-id"))
        )
      maxInbound <- flags
        .get("max-inbound")
        .traverse(
          _.toLongOption
            .flatMap(Word32.fromLong)
            .filter(_.toLong > 0)
            .toRight(invalid("max-inbound"))
        )
      maxOutbound <- flags
        .get("max-outbound")
        .traverse(
          _.toIntOption
            .flatMap(OutboundLimit.Connections.from(_).toOption)
            .toRight(invalid("max-outbound"))
        )
      cpuThreads <- flags
        .get("cpu-threads")
        .fold(Right(math.max(1, Runtime.getRuntime.availableProcessors())))(
          _.toIntOption.filter(_ >= 0).toRight(invalid("cpu-threads"))
        )
      plutusWorkers <- flags
        .get("plutus-workers")
        .fold(Right(ParallelPlutus.Workers.default))(
          _.toIntOption
            .flatMap(n => ParallelPlutus.Workers.from(n).toOption)
            .toRight(invalid("plutus-workers"))
        )
      dump <- flags.get("dump-state").traverse { d =>
        flags
          .get("dump-state-at")
          .fold(Right(StateDump.Targets.EpochBoundaries(1)))(t =>
            StateDump.Targets.parse(t).toRight(invalid("dump-state-at"))
          )
          .map(Path.of(d) -> _)
      }
      _ <- Either.cond(
        dump.isDefined || !flags.contains("dump-state-at"),
        (),
        invalid("dump-state-at")
      )
      log <- LogSettings
        .parse(flags, multi, command.stdoutFormat)
        .leftMap(e => ConfigError(ConfigProblem.WithUsage(e.problem, usage)))
      referenceBuild <- ReferenceBuildFlag.parse(flags.get("reference-build"), usage)
      // a peer that reads slowly would end the connection on a longer pipeline (`IngressQueueOverRun`)
      _ <- Either.cond(
        chainSyncWindow.high <= IngressLimits.chainSyncRequestsHeld(referenceBuild),
        (),
        invalid("chain-sync-high")
      )
      shutdownOn <- (flags.get(ShutdownOn.SlotFlag), flags.get(ShutdownOn.BlockFlag)) match
        case (Some(_), Some(_)) =>
          Left(
            ConfigError(
              ConfigProblem.WithUsage(
                ConfigProblem.ExclusiveFlags(
                  s"--${ShutdownOn.SlotFlag}",
                  Set(s"--${ShutdownOn.BlockFlag}")
                ),
                usage
              )
            )
          )
        case (Some(slot), None) =>
          RunFlags
            .integer(slot)
            .flatMap(ShutdownOn.slot)
            .map(Some(_))
            .toRight(invalid(ShutdownOn.SlotFlag))
        case (None, Some(block)) =>
          RunFlags
            .integer(block)
            .flatMap(ShutdownOn.block)
            .map(Some(_))
            .toRight(invalid(ShutdownOn.BlockFlag))
        case (None, None) => Right(None)
      _ <- plutusVm match
        case PlutusVm.Scarab => Right(())
        case PlutusVm.Scalus =>
          val release = PlutusReleases.of(referenceBuild)
          Either.cond(
            ScalusSupport.eligibilityFor(release) != ScalusSupport.Eligibility.Unsupported,
            (),
            ConfigError(
              ConfigProblem.WithUsage(
                ConfigProblem.PlutusVmBuildUnsupported(plutusVm, referenceBuild, release),
                usage
              )
            )
          )
    yield Options(
      dir,
      peers,
      seconds,
      query,
      metricsListen,
      flags.get("plutus-cases").map(Path.of(_)),
      flags.get("db").map(Path.of(_)),
      interval,
      keep,
      check,
      listen,
      mempool,
      config,
      topology,
      localSocket,
      forge,
      utxoKind,
      cacheMb,
      memoryReport,
      stallMinutes,
      stallExit,
      readAhead,
      cpuThreads,
      dump,
      flags.contains("dump-state-full"),
      maxInbound,
      log
    ).copy(
      churnInterval = churnInterval,
      stallDump = flags.get("stall-dump").map(Path.of(_)),
      plutusWorkers = plutusWorkers,
      plutusVm = plutusVm,
      chainSyncWindow = chainSyncWindow,
      adoptLegacyNetworkIdentity = flags.contains("adopt-legacy-network-identity"),
      keyLock = keyLock,
      jitWorkaround = jitWorkaround,
      producerSignal = producerSignal,
      referenceBuild = referenceBuild,
      startAsNonProducingNode =
        flags.contains("start-as-non-producing-node") || flags.contains("non-producing-node"),
      assertionsFile = flags.get("assertions-file").map(Path.of(_)),
      maxOutbound = maxOutbound,
      utxoWarmMb = warmMb,
      network = network,
      shutdownOn = shutdownOn,
      command = command
    )
