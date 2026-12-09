// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{Async, Clock, Deferred, Ref, Resource}
import cats.effect.std.{Queue, Supervisor}
import cats.effect.syntax.all.*
import cats.mtl.{Ask, Handle, Raise, Stateful, Tell}
import cats.syntax.all.*
import com.comcast.ip4s.{Host, IpAddress, SocketAddress}
import java.time.Instant
import scala.collection.immutable.ListMap
import scala.concurrent.duration.*
import io.circe.Json
import io.circe.syntax.*
import xyz.kd5ujc.scarab.ledger.{
  EpochGeometry,
  GovernorFault,
  LedgerRelay,
  NodeError,
  PeerError,
  StorageError
}
import xyz.kd5ujc.scarab.network.*
import xyz.kd5ujc.scarab.network.selection.*
import xyz.kd5ujc.scarab.storage.ImmutableStore
import xyz.kd5ujc.scarab.node.assertions.Assertions

/** The outbound peer network of the node: the governor ([[PeerGovernor]]), the connections it moves
  * between temperatures ([[OutboundPeers]]), the Genesis State Machine ([[GsmRunner]]) that tells
  * it whether the ledger is too old, and the regime that sets its targets. This assembles them and
  * gives the node one effect to run, which never ends unless the governor stops the node.
  */
object PeerNetwork:
  /** A peer is named by its access point, as the topology writes it. */
  type Addr = SocketAddress[Host]

  given Ordering[Addr] = Ordering.by(_.toString)

  private[node] def runSnapshotCheck[F[_]: Async, A](
      check: F[Boolean],
      canceled: F[Unit],
      generation: BigInt,
      events: Queue[F, Event[A]]
  ): F[Unit] =
    Async[F].race(check, canceled).flatMap {
      case Left(matches) => events.offer(Event.SnapshotVerificationCompleted(generation, matches))
      case Right(())     => Async[F].unit
    }

  /** The verification of the peer snapshot against the immutable chain, as the reference's
    * `jobVerifyPeerSnapshot` (ouroboros-network c5117705 `cardano-diffusion/lib/Cardano/Network/
    * PeerSelection/Governor/Monitor.hs` 689-708): a job whose failure of any kind is `false` (`Job
    * job (const (completion False))`), never a stop of the node. A failed store is told to
    * `storageFailed` first, so the cause is not lost behind "no match" (an owner-approved
    * deviation, 2026-10-28, issue 586); the node's other storage paths still stop it on such a
    * failure.
    */
  private[node] def snapshotMatches[F[_]: Async](
      check: Raise[F, StorageError] ?=> F[Boolean],
      storageFailed: StorageError => F[Unit]
  ): F[Boolean] =
    Async[F]
      .defer(
        Handle
          .allow[StorageError](check.map(_.asRight[StorageError]))
          .rescue(error => Async[F].pure(error.asLeft[Boolean]))
      )
      .handleError(_ => false.asRight[StorageError])
      .flatMap(_.fold(error => storageFailed(error).as(false), Async[F].pure))

  /** A completed check's verdict, said when its root generation is the one in force, whether or not
    * the snapshot it checked was replaced since: the reference traces every result of
    * `jobVerifyPeerSnapshot` and changes no state with it (cardano-diffusion c45735a5
    * `Cardano/Network/PeerSelection/Governor/Monitor.hs` 689-708), and `ledgerPeerSnapshotChange`
    * cancels no job. A check of a generation replaced is dropped, as the arming per generation
    * cancels it.
    */
  private[node] def publishSnapshotVerification[F[_]: Async, A](
      event: Event[A],
      activeGeneration: F[BigInt],
      publish: Boolean => F[Unit]
  ): F[Unit] = event match
    case Event.SnapshotVerificationCompleted(generation, matches) =>
      activeGeneration.flatMap(current =>
        if current == generation then publish(matches) else Async[F].unit
      )
    case _ => Async[F].unit

  /** Whether the governor takes `next` for the Genesis verification, as `ledgerPeerSnapshotChange`
    * does (ouroboros-network c45735a5
    * `ouroboros-network/lib/Ouroboros/Network/PeerSelection/Governor/Monitor.hs` 432-459): not
    * `None`, nor a version 23 snapshot at the block point of the one `taken` last.
    */
  private[node] def snapshotTaken[R](
      next: Option[LedgerPeerSnapshot[R]],
      taken: Option[LedgerPeerSnapshot[R]]
  ): Boolean = (next, taken) match
    case (None, _) => false
    case (Some(LedgerPeerSnapshot.V23(point, _, _)), Some(LedgerPeerSnapshot.V23(last, _, _)))
        if point == last =>
      false
    case _ => true

  /** The Genesis verification of the peer snapshot, one value changed at once: the snapshot the
    * governor took last (the `ledgerPeerSnapshot` of its state, which `ledgerPeerSnapshotChange`
    * replaces together with its judgement in one decision, ouroboros-network c45735a5
    * `Governor/Monitor.hs` 432-459, cardano-diffusion c45735a5 `Governor/Types.hs` 172-173), how
    * many it has taken (`revision`), and the check claimed last, by root generation and snapshot
    * taken. A claim reads the snapshot it checks, so no check starts for a snapshot replaced before
    * it, and no two for one generation and snapshot. A check started is not stopped by a snapshot
    * taken after it, and its verdict is said ([[publishSnapshotVerification]]).
    */
  private[node] final case class SnapshotCheck[R](
      taken: Option[LedgerPeerSnapshot[R]],
      revision: BigInt,
      claimed: Option[SnapshotCheck.Key]
  ):
    /** `next` written: taken as the governor takes it ([[snapshotTaken]]), at a new revision; true
      * when taken, so that its check is armed again.
      */
    def take(next: Option[LedgerPeerSnapshot[R]]): (SnapshotCheck[R], Boolean) =
      if snapshotTaken(next, taken) then (copy(taken = next, revision = revision + 1), true)
      else (this, false)

    /** A check of the snapshot taken, in `generation`: its point, unless a check was claimed for
      * this generation and snapshot, or a later one, or the snapshot has no block point.
      */
    def claim(generation: BigInt): (SnapshotCheck[R], Option[SnapshotCheck.Claim]) =
      val key = SnapshotCheck.Key(generation, revision)
      taken
        .collect { case LedgerPeerSnapshot.V23(SnapshotPoint.Block(slot, hash), _, _) =>
          SnapshotCheck.Claim(key, slot, hash)
        }
        .filter(_ => claimed.forall(_.before(key))) match
        case Some(claim) => (copy(claimed = Some(key)), Some(claim))
        case None        => (this, None)

  private[node] object SnapshotCheck:
    /** A check, by the root generation and the revision of the snapshot taken it was claimed in. */
    final case class Key(generation: BigInt, revision: BigInt):
      def before(other: Key): Boolean =
        generation < other.generation ||
          (generation == other.generation && revision < other.revision)

    /** A check to run: the block point of the snapshot it was claimed for. */
    final case class Claim(key: Key, slot: BigInt, hash: xyz.kd5ujc.scarab.codec.Bytes)

    def initial[R](snapshot: Option[LedgerPeerSnapshot[R]]): SnapshotCheck[R] =
      SnapshotCheck(snapshot, BigInt(0), None)

  /** Long-lived supervisor children report unexpected failures to the network owner. Cancellation
    * remains cancellation; the fatal Deferred carries the original defect cause unchanged.
    */
  private[node] def reportBackgroundDefect[F[_]: Async, A](
      job: F[A],
      fatal: Deferred[F, GovernorFault],
      toFault: Throwable => GovernorFault
  ): F[A] =
    val F = Async[F]
    F.handleErrorWith(job) { cause =>
      fatal.complete(toFault(cause)).void *> F.never[A]
    }

  private[node] def fatalForGovernor(fault: GovernorFault): Option[Fatal] = fault match
    case GovernorFault.LocalDnsRefreshDefect(cause) => Some(Fatal.Defect(cause))
    case _                                          => None

  /** The roots of the node, from `--peer` and the topology, as the reference's providers take them
    * (`producerAddresses`, `ouroboros-network/lib/Ouroboros/Network/Diffusion/Topology.hs: 94-125`
    * at ouroboros-network c45735a5): access points, the names not yet looked up.
    *
    * @param local
    *   The local root groups: `--peer` as one group first, then the topology's, each without
    *   repeats (`Map.fromList`).
    * @param public
    *   The public roots of the topology, used when the node is not in the sensitive state, each
    *   with whether it may be advertised: the first group's, when two groups name it (`foldMap
    *   Map.fromList`, a left-biased union).
    * @param bootstrap
    *   The bootstrap peers, the only source in the sensitive state, as the file lists them; none
    *   when not configured (`UseBootstrapPeers`, compared whole; its lookups take each once,
    *   `Map.fromList`).
    * @param ledger
    *   `useLedgerAfterSlot`: whether and after which slot the node takes ledger peers.
    * @param snapshotFile
    *   The peer snapshot file the topology names, which a reload reads again: the reference's
    *   `ledgerPeerSnapshotPathVar` (cardano-node 11.1.3 `Run.hs` 371). The network does not read
    *   it.
    */
  final case class Roots(
      local: List[RootGroupSpec[RelayAccessPoint]],
      public: ListMap[RelayAccessPoint, Boolean],
      bootstrap: Option[Vector[RelayAccessPoint]],
      ledger: UseLedgerPeers,
      snapshotFile: Option[java.nio.file.Path] = None
  ):
    /** Whether the topology enables ledger peers (it matters for the association mode). */
    def ledgerPeers: Boolean = ledger.isEnabled

    /** An explicitly empty bootstrap list still enables the policy. */
    def bootstrapConfigured: Boolean = bootstrap.isDefined

    /** An explicitly empty bootstrap list, the association mode's `bootstrapEmpty`. */
    def bootstrapEmpty: Boolean = bootstrap.exists(_.isEmpty)

  /** @param targets
    *   The targets of the node when it is not syncing: the relay or producer defaults, as
    *   configured.
    * @param intervals
    *   The sleep between churn rounds and the waits of their steps (3300 s with fuzz 600 s in the
    *   fetch mode deadline, 900 s with 60 s in bulk sync, the reference's; shortened by the
    *   test-only flag of the `governor` scenario).
    * @param snapshot
    *   The peer snapshot the start read: the first value of what the ledger-peers worker reads
    *   ([[Running.setSnapshot]]), the reference's `ledgerPeerSnapshotVar` (cardano-node 11.1.3
    *   `Run.hs` 372).
    */
  final case class Settings(
      roots: Roots,
      targets: Targets,
      consensusMode: ConsensusMode = ConsensusMode.PraosMode,
      syncTargets: Targets = Targets.sync,
      minBigLedgerPeersForTrustedState: Long = 5,
      policy: Policy = Policy(),
      peerSharing: Boolean = false,
      intervals: Churn.Intervals = Churn.Intervals(),
      timeouts: Churn.Timeouts = Churn.Timeouts(),
      seed: Long,
      snapshot: Option[LedgerPeerSnapshot[LedgerRelay]] = None,
      diffusionMode: DiffusionMode = DiffusionMode.InitiatorAndResponder
  )

  final case class Runtime[F[_]](
      generation: BigInt,
      roots: Roots,
      resolvedLocalRoots: List[RootGroupSpec[Addr]],
      localDnsCache: LocalRootDnsCache.State[NodeRootProvider.LocalDnsKey, Addr],
      worker: LedgerPeersWorker[F],
      association: AssociationMode,
      churn: ChurnLoop.Config,
      snapshotCheckCanceled: Deferred[F, Unit]
  )

  /** What the node reads of its chain for the Genesis State Machine and the fetch mode. */
  trait ChainView[F[_]]:
    /** The slot of the tip and an identity of the selection; none for an empty chain. */
    def tip: F[Option[(BigInt, Long)]]

    /** The era history as the chain knows it now (a chain whose Byron span is derived learns it).
      */
    def geometry: F[EpochGeometry]

  /** The running network: what is shared with the rest of the node.
    *
    * @param metrics
    *   The peer metrics the hot sessions report to and the governor ranks demotions by.
    * @param churnMode
    *   Reads the churn mode the churn governor last wrote and the governor ranks hot demotions by
    *   (the reference's `churnModeVar`, [[ChurnMode]]).
    * @param reloadRoots
    *   Replace a fully parsed topology as one root-provider update.
    * @param setSnapshot
    *   Write the peer snapshot, `None` included, as the reference's reload writes its
    *   `ledgerPeerSnapshotVar` (cardano-node 11.1.3 `Run.hs` 757): the ledger-peers worker reads it
    *   at its next rebuild, and in Genesis mode a snapshot at another block point than the one last
    *   taken arms the verification again ([[SnapshotCheck]]). No root generation.
    * @param run
    *   Never returns normally; raises through `fatal` when the governor stops the node.
    */
  final class Running[F[_], A](
      val state: Ref[F, GovernorState[A]],
      val outbound: OutboundPeers[F, A],
      val connections: Ref[F, OutboundConnectionsState],
      val fetchMode: Ref[F, FetchMode],
      val judgement: Ref[F, LedgerStateJudgement],
      val metrics: Ref[F, PeerMetrics[A]],
      val churnMode: F[ChurnMode],
      val reloadRoots: Roots => F[Unit],
      val setSnapshot: Option[LedgerPeerSnapshot[LedgerRelay]] => F[Unit],
      val run: F[Nothing],
      val fatal: Deferred[F, GovernorFault]
  )

  /** The roots of a node: `--peer` as one local root group with `hotValency = warmValency = n`
    * (owner decision 1), then the groups of the topology with their own valencies, flags and
    * provenance; the public roots and the bootstrap peers of the topology.
    */
  def roots(
      peers: List[Addr],
      topology: Option[Topology]
  ): Roots =
    val given_ = RootConfig(
      advertise = false,
      DiffusionMode.InitiatorAndResponder,
      xyz.kd5ujc.scarab.protocol.ConnectionState.Provenance.Outbound,
      trustable = false
    )
    val cli =
      Option.when(peers.nonEmpty)(
        RootGroupSpec(peers.size, peers.size, peers.map(RelayAccessPoint.of(_) -> given_))
      )
    val file = topology.toList.flatMap(_.localRoots).map { g =>
      val config = RootConfig(
        g.advertise,
        g.diffusionMode,
        if g.behindFirewall then xyz.kd5ujc.scarab.protocol.ConnectionState.Provenance.Inbound
        else xyz.kd5ujc.scarab.protocol.ConnectionState.Provenance.Outbound,
        g.trustable
      )
      RootGroupSpec(g.hotValency, g.warmValency, g.accessPoints.distinct.toList.map(_ -> config))
    }
    val public =
      topology.toList.flatMap(_.publicRoots).foldLeft(ListMap.empty[RelayAccessPoint, Boolean]) {
        (named, group) =>
          group.accessPoints.foldLeft(named)((acc, point) =>
            if acc.contains(point) then acc else acc.updated(point, group.advertise)
          )
      }
    Roots(
      local = cli.toList ++ file,
      public = public,
      bootstrap = topology.flatMap(_.bootstrapPeers),
      ledger = topology.fold[UseLedgerPeers](UseLedgerPeers.Disabled)(_.useLedgerAfterSlot)
    )

  /** Whether there is anything to start from: a local root, a public root or a bootstrap peer. */
  extension (roots: Roots)
    def hasPeers: Boolean =
      roots.local.exists(_.members.nonEmpty) || roots.public.nonEmpty ||
        roots.bootstrap.exists(_.nonEmpty)

  /** The peers the governor knows, with their temperature, for `GET /connections`. */
  def json(state: GovernorState[Addr], now: Time): Json =
    val view = state.view(now)
    def temperature(r: PeerRecord): String = r.status match
      case Status.Cold(_)      => "cold"
      case Status.Connecting   => "connecting"
      case Status.Warm(_)      => "warm"
      case Status.Activating   => "activating"
      case Status.Hot          => "hot"
      case Status.Deactivating => "deactivating"
      case Status.Closing      => "closing"
      case Status.Cooling      => "cooling"
    val c = view.counters
    Json.obj(
      "counters" -> Json.obj(
        "cold" -> c.cold.asJson,
        "warm" -> c.warm.asJson,
        "hot" -> c.hot.asJson,
        "known" -> c.known.asJson,
        "root" -> c.root.asJson
      ),
      "bigLedger" -> Json.obj(
        "known" -> c.knownBigLedger.asJson,
        "established" -> c.establishedBigLedger.asJson,
        "active" -> c.activeBigLedger.asJson
      ),
      "targets" -> Json.obj(
        "root" -> state.targets.root.asJson,
        "known" -> state.targets.known.asJson,
        "established" -> state.targets.established.asJson,
        "active" -> state.targets.active.asJson,
        "knownBigLedger" -> state.targets.knownBig.asJson,
        "establishedBigLedger" -> state.targets.establishedBig.asJson,
        "activeBigLedger" -> state.targets.activeBig.asJson
      ),
      "judgement" -> state.sensitivity.judgement.toString.asJson,
      "sensitive" -> state.sensitivity.sensitive.asJson,
      "peers" -> state.peers.toList.map { (peer, r) =>
        Json.obj(
          "peer" -> peer.toString.asJson,
          "temperature" -> temperature(r).asJson,
          "origin" -> r.origin.toString.asJson,
          "failCount" -> r.failCount.asJson,
          "advertise" -> r.advertise.asJson,
          "everConnected" -> r.everConnected.asJson,
          "peerSharing" -> r.sharing.asJson
        )
      }.asJson
    )

  /** The local roots as the governor takes them: `--peer` and the topology, repaired. */

  /** @param fetchMode
    *   The fetch mode, written here every second and read by BlockFetch ([[BlockPool]]) and by the
    *   churn governor; the caller owns the cell so that it can hand it to both before the network
    *   starts.
    * @param ledgerSource
    *   The ledger the ledger peers are taken from.
    * @param peerMetrics
    *   A caller-owned board shared with inbound duplex clients; otherwise allocate a private board.
    */
  def resource[F[_]: Async](
      settings: Settings,
      transport: Transport[F, Addr],
      manager: ConnectionManager[F],
      config: OutboundPeers.Config,
      hot: OutboundPeers.Hot[F],
      chain: ChainView[F],
      fetchMode: Ref[F, FetchMode],
      emit: Output[Addr] => F[Unit],
      gsm: (Gsm.Phase, Gsm.Event) => F[Unit],
      gsmInitial: Gsm.Phase => F[Unit],
      fetchModeChanged: FetchMode => F[Unit],
      marker: GsmRunner.Marker[F],
      ledgerSource: LedgerPeersSource[F],
      sharing: Option[PeerSharingRuntime[F]] = None,
      immutable: Option[ImmutableStore[F]] = None,
      genesisReadings: Option[F[Vector[Gsm.PeerReading]]] = None,
      peerMetrics: Option[Ref[F, PeerMetrics[Addr]]] = None,
      egress: Option[W49NodeEgress[F]] = None,
      listening: Option[NodeAddresses] = None,
      poolDns: Option[Resource[F, Option[PeerDns[F]]]] = None
  )(using
      node: Handle[F, NodeError],
      dnsResource: Resource[F, PeerDns[F]],
      assertions: Assertions[F]
  ): Resource[F, Running[F, Addr]] =
    val F = Async[F]
    val base: Targets = settings.targets
    val bootstrapOn = settings.roots.bootstrapConfigured
    val association = AssociationMode.of(
      useLedgerPeers = settings.roots.ledgerPeers,
      peerSharing = settings.peerSharing,
      useBootstrapPeers = bootstrapOn,
      bootstrapEmpty = settings.roots.bootstrapEmpty
    )
    val workerTrace = new Tell[F, LedgerPeersTrace]:
      def functor = F
      def tell(l: LedgerPeersTrace): F[Unit] = emit(Output.LedgerPeers(l))
    // the worker reads the peer snapshot from `snapshot` when it rebuilds its maps
    def createWorker(
        roots: Roots,
        snapshot: F[Versioned[Option[LedgerPeerSnapshot[LedgerRelay]]]]
    ): F[LedgerPeersWorker[F]] =
      given Tell[F, LedgerPeersTrace] = workerTrace
      val workerRng = Rng(settings.seed).split._1
      LedgerPeersWorker.create[F](roots.ledger, ledgerSource, snapshot, workerRng)
    for
      supervisor <- Supervisor[F](await = false)
      // the monitors of the outbound connections, released before `supervisor` ends the
      // connections ([[OutboundPeers.create]])
      monitors <- Supervisor[F](await = false)
      dns <- dnsResource
      dnsRng <- Resource.eval(Ref.of[F, Rng](Rng(settings.seed).split._2))
      // Static roots are usable before the owned refresh worker obtains DNS answers.
      initialDnsTime <- Resource.eval(Clock[F].monotonic)
      initialLocalDnsCache = LocalRootDnsCache.track(
        LocalRootDnsCache.empty[NodeRootProvider.LocalDnsKey, Addr],
        NodeRootProvider.localDnsEntries(settings.roots.local).map(_.key),
        initialDnsTime
      )
      initialLocal = NodeRootProvider.localGroupsFromCache(
        settings.roots.local,
        initialLocalDnsCache
      )
      roots = LocalRoots.fromGroups(initialLocal)
      localHot = roots.groups.map(_.hot.value).sum
      events <- Resource.eval(JobPool.Unbounded[F, Event[Addr]])
      rootInstallAcks <- Resource.eval(
        Ref.of[F, Map[BigInt, (Runtime[F], Deferred[F, Unit])]](Map.empty)
      )
      nextRootGeneration <- Resource.eval(Ref.of[F, BigInt](BigInt(0)))
      bootstrapIds <- Resource.eval(
        Ref.of[F, Map[Option[Vector[RelayAccessPoint]], BootstrapSources]](Map.empty)
      )
      // the governor's value of the configured bootstrap peers: one identity per configuration,
      // the relays in their order, so that it compares them whole as the reference compares its
      // `UseBootstrapPeers` (`monitorBootstrapPeersFlag`, issue 810)
      bootstrapPeersOf = (configured: Roots) =>
        if !configured.bootstrapConfigured then F.pure(BootstrapPeers.DontUse)
        else
          bootstrapIds.modify { ids =>
            val key = configured.bootstrap
            val id = ids.getOrElse(key, BootstrapSources(BigInt(ids.size)))
            (ids.updated(key, id), BootstrapPeers.Use(id))
          }
      initialBootstrap <- Resource.eval(bootstrapPeersOf(settings.roots))
      rootRefreshWake <- Resource.eval(Queue.bounded[F, Unit](1))
      _ <- sharing.traverse_(runtime =>
        Resource
          .eval(
            supervisor.supervise(
              (runtime.changed *> Clock[F].monotonic.flatMap(at => events.offer(Event.Wake(at))))
                .foreverM[Unit]
            )
          )
          .void
      )
      fatal <- Resource.eval(Deferred[F, GovernorFault])
      initialKind = Regime.kind(settings.consensusMode, FetchMode.BulkSync, bootstrapOn)
      initialBase = Churn.targetsFor(
        settings.consensusMode,
        LedgerStateJudgement.TooOld,
        base,
        settings.syncTargets
      )
      state <- Resource.eval(
        Ref.of[F, GovernorState[Addr]](
          GovernorState
            .initial[Addr](
              settings.seed,
              roots,
              Regime.initial(settings.consensusMode, initialKind, initialBase, localHot),
              Sensitivity.initial(
                initialBootstrap,
                settings.consensusMode,
                settings.syncTargets,
                base,
                settings.minBigLedgerPeersForTrustedState
              )
            )
            .copy(sharing = PeerShare.Governor[Addr](enabled = settings.peerSharing))
        )
      )
      _ <- Resource.eval(
        egress.traverse_(schedule =>
          schedule.publishResolvedRoots(0, roots) *> (state.get, Clock[F].monotonic)
            .flatMapN(schedule.publish)
        )
      )
      initialCounters <- Resource.eval(
        (state.get, Clock[F].monotonic).mapN((st, now) => st.view(now).counters)
      )
      churnTargets <- Resource.eval(
        ChurnTargets.create[F](
          initialCounters,
          Churn.Proposal.from(
            Regime.initial(settings.consensusMode, initialKind, initialBase, localHot)
          )
        )
      )
      connections <- Resource.eval(
        Ref.of[F, OutboundConnectionsState](OutboundConnectionsState.UntrustedState)
      )
      metrics <- Resource.eval(
        peerMetrics.fold(Ref.of[F, PeerMetrics[Addr]](PeerMetrics.empty[Addr]()))(F.pure)
      )
      judgement <- Resource.eval(Ref.of[F, LedgerStateJudgement](LedgerStateJudgement.TooOld))
      // the reference's `ledgerPeerSnapshotVar`, which the ledger-peers worker reads, and the
      // Genesis verification of the snapshot its governor took last
      snapshotSource <- Resource.eval(
        Ref.of[F, Versioned[Option[LedgerPeerSnapshot[LedgerRelay]]]](
          Versioned(BigInt(0), settings.snapshot)
        )
      )
      snapshotCheck <- Resource.eval(
        Ref.of[F, SnapshotCheck[LedgerRelay]](SnapshotCheck.initial(settings.snapshot))
      )
      worker <- Resource.eval(createWorker(settings.roots, snapshotSource.get))
      initialSnapshotCheckCanceled <- Resource.eval(Deferred[F, Unit])
      runtime <- Resource.eval(
        Ref.of[F, Runtime[F]](
          Runtime(
            BigInt(0),
            settings.roots,
            initialLocal,
            initialLocalDnsCache,
            worker,
            association,
            ChurnLoop.Config(
              base = base,
              regime = Regime.kind(settings.consensusMode, _, bootstrapOn),
              consensusMode = settings.consensusMode,
              syncTargets = settings.syncTargets,
              intervals = settings.intervals,
              timeouts = settings.timeouts,
              seed = settings.seed
            ),
            snapshotCheckCanceled = initialSnapshotCheckCanceled
          )
        )
      )
      egressSetting <- Resource.eval(
        W49PoolRelays.configure(
          egress.map(_.allowances),
          settings.diffusionMode,
          listening,
          settings.roots.ledger
        )
      )
      outbound <- Resource.eval(
        OutboundPeers.create[F, Addr](
          transport,
          manager,
          config,
          hot,
          supervisor,
          monitors,
          events.offer,
          RefStateful(metrics),
          sharing.map(s =>
            (peer: Addr, remote: SocketAddress[IpAddress]) => s.connected(peer, remote)
          )
        )
      )
    yield
      given Stateful[F, GovernorState[Addr]] = RefStateful(state)
      given Ask[F, GovernorConfig] = new Ask[F, GovernorConfig]:
        def applicative = F
        def ask[E2 >: GovernorConfig]: F[E2] =
          runtime.get.map(value => GovernorConfig(settings.policy, value.association): E2)
      given Ask[F, PeerMetrics[Addr]] = RefStateful.reader(metrics)
      given Ask[F, PeerGovernor.ChurnWritten] = new Ask[F, PeerGovernor.ChurnWritten]:
        def applicative = F
        def ask[E2 >: PeerGovernor.ChurnWritten]: F[E2] = churnTargets.written.widen
      given Raise[F, GovernorError] = new Raise[F, GovernorError]:
        def functor = F
        def raise[E2 <: GovernorError, B](e: E2): F[B] =
          val fault = e match
            case GovernorError.InvariantBroken(vs) =>
              GovernorFault.InvariantBroken(vs)
            case GovernorError.BootstrapPeersCriticalTimeout =>
              GovernorFault.BootstrapPeersCriticalTimeout
          fatal.complete(fault) *> F.never[B]
      given Tell[F, Output[Addr]] = new Tell[F, Output[Addr]]:
        def functor = F
        def tell(l: Output[Addr]): F[Unit] =
          (l match
            case Output.Connections(s)    => connections.set(s)
            case Output.Counted(counters) => churnTargets.publish(counters)
            case _                        => F.unit
          ) *> emit(l)

      val rootProvider: RootProvider[F, Addr] = NodeRootProvider.dynamic(runtime, dns, dnsRng)

      def publishRootUpdate(staged: Runtime[F], local: List[RootGroupSpec[Addr]]): F[Unit] =
        (bootstrapPeersOf(staged.roots), Deferred[F, Unit]).flatMapN { (bootstrap, installed) =>
          F.uncancelable { _ =>
            val resolved = LocalRoots.fromGroups(local)
            for
              _ <- rootInstallAcks.update(_ + (staged.generation -> (staged, installed)))
              _ <- egress.traverse_(_.publishResolvedRoots(staged.generation, resolved))
              _ <- events.offer(
                Event.RootsConfigured(
                  resolved,
                  bootstrap,
                  Some(staged.generation)
                )
              )
            yield ()
          } *> installed.get
        }

      val judgementCell: Ref[F, LedgerStateJudgement] = judgement

      /** Start the snapshot monitor once per published root generation, and once more in it for a
        * snapshot taken at another block point ([[setSnapshot]]); it checks the snapshot taken
        * last, read where its check is claimed ([[SnapshotCheck.claim]]). The result is only
        * traced, a snapshot taken since or not; a reload that wins while the wait is suspended
        * makes the completion stale.
        */
      def verifySnapshot(j: LedgerStateJudgement): F[Unit] =
        if settings.consensusMode != ConsensusMode.GenesisMode ||
          j != LedgerStateJudgement.TooOld
        then F.unit
        else
          runtime.get.flatMap { captured =>
            // the snapshot is read and its check claimed in one step
            snapshotCheck
              .modify(_.claim(captured.generation))
              .flatMap(_.traverse_ { claim =>
                val check = immutable.fold(F.pure(false)) { store =>
                  PeerNetwork.snapshotMatches[F](
                    ImmutablePeerSnapshotVerifier.matches(store, claim.slot, claim.hash),
                    error =>
                      emit(Output.LedgerPeers(LedgerPeersTrace.SnapshotVerificationFailed(error)))
                  )
                }
                supervisor
                  .supervise(
                    runSnapshotCheck(
                      check,
                      captured.snapshotCheckCanceled.get,
                      captured.generation,
                      events
                    )
                  )
                  .void
              })
          }
      // the fetch mode of the node, once a second (the reference reads it from consensus when it needs
      // it); published for BlockFetch and the churn governor, told when it changes
      val modes: F[Nothing] =
        F.tailRecM[FetchMode, Nothing](FetchMode.BulkSync) { previous =>
          F.sleep(1.second) *> (for
            mode <- currentFetchMode(state, chain)
            _ <- fetchMode.set(mode)
            _ <- fetchModeChanged(mode).whenA(mode != previous)
          yield Left(mode))
        }

      // the targets: the head start, then the churn rounds; the one writer of the governor's targets
      val churn: F[Nothing] =
        given Ask[F, ChurnLoop.Config] = new Ask[F, ChurnLoop.Config]:
          def applicative = F
          def ask[E2 >: ChurnLoop.Config]: F[E2] = runtime.get.map(_.churn: E2)
        given Tell[F, Churn.Trace] = new Tell[F, Churn.Trace]:
          def functor = F
          def tell(l: Churn.Trace): F[Unit] = emit(Output.Churned(l))
        ChurnLoop.run[F](new ChurnWorld[F]:
          def counters = churnTargets.counters
          def awaitCounters(predicate: GovernorState.Counters => Boolean) =
            churnTargets.awaitCounters(predicate)
          def localHot = state.get.map { st =>
            val effective = st.localRoots.groups.map(_.hot.value).sum
            if effective > 0 then effective else st.configuredRoots.groups.map(_.hot.value).sum
          }
          def fetchMode = currentFetchMode(state, chain)
          def judgement = judgementCell.get
          def requested = churnTargets.requested
          def request(mode: ChurnMode, targets: Churn.Proposal) =
            updateTargets(mode, _ => targets).void
          def updateTargets(mode: ChurnMode, change: Churn.Proposal => Churn.Proposal) =
            runtime.get.flatMap(current =>
              churnTargets
                .change(current.generation, mode)(change)
                .flatTap(_ => events.offer(Event.ChurnTargetsChanged(current.generation)))
            )
          def setChurnMode(mode: ChurnMode) = churnTargets.setMode(mode))

      val gsmLoop: F[Nothing] =
        GsmRunner.run[F](
          GsmRunner.Env[F](
            reading = gsmReading(outbound, connections, chain, genesisReadings),
            marker = marker,
            publish = j =>
              judgement.set(j) *> events.offer(Event.JudgementReported(j)) *> verifySnapshot(j),
            initial = gsmInitial,
            emit = gsm,
            seed = settings.seed
          )
        )

      val governor: F[Nothing] =
        val actions = sharing.map { runtime =>
          new PeerSharingActions[F, Addr]:
            def inbound = runtime.inbound
            def publish(st: GovernorState[Addr]) = runtime.publish(st)
            def request(peer: Addr, amount: xyz.kd5ujc.scarab.protocol.PeerSharing.Amount) =
              outbound.requestPeerShare(peer, amount)(address =>
                PeerSharingAddress.socket(address).map(ip => SocketAddress[Host](ip.host, ip.port))
              )
        }
        PeerGovernor.run[F, Addr](
          outbound,
          rootProvider,
          events,
          supervisor,
          actions,
          connections = Some(outbound),
          publishEgress = egress.map(_.publish),
          beforeEventApplied = Some {
            case Event.RootsConfigured(_, _, Some(generation)) =>
              rootInstallAcks.get.flatMap(_.get(generation).traverse_ { (staged, _) =>
                installRuntimeGeneration(runtime, staged).flatMap(installed =>
                  egressSetting.traverse_(_.setting.set(staged.roots.ledger)).whenA(installed)
                )
              }) *> judgement.get.flatMap(verifySnapshot)
            case _ => F.unit
          },
          onEventApplied = Some {
            case event @ Event.SnapshotVerificationCompleted(_, _) =>
              publishSnapshotVerification(
                event,
                runtime.get.map(_.generation),
                matches => emit(Output.LedgerPeers(LedgerPeersTrace.SnapshotVerified(matches)))
              )
            case Event.RootsConfigured(_, _, Some(generation)) =>
              state.get.flatMap { current =>
                if current.rootsGeneration < generation then F.unit
                else
                  rootInstallAcks
                    .modify { pending =>
                      val (installed, remaining) =
                        pending.partition(_._1 <= current.rootsGeneration)
                      (remaining, installed.values.map(_._2).toList)
                    }
                    .flatMap(_.traverse_(_.complete(()).void)) *>
                    // The owner wakes DNS even if a reload caller stopped waiting for its ack.
                    rootRefreshWake.tryOffer(()).void
              }
            case _ => F.unit
          }
        )

      // the Genesis verification armed again for a snapshot taken, in the root generation in
      // force: no new generation, as the reference's governor takes it without one
      val setSnapshot: Option[LedgerPeerSnapshot[LedgerRelay]] => F[Unit] = next =>
        snapshotSource.update(_.next(next)) *>
          snapshotCheck
            .modify(_.take(next))
            .flatMap(judgement.get.flatMap(verifySnapshot).whenA(_))

      /** Reload must publish configured IP roots and kept DNS answers before new lookups, as in
        * ouroboros-network 6a49b6f6, RootPeersDNS/LocalRootPeers.hs. At c45735a5, which
        * cardano-node 11.1.3 links, a reconfiguration publishes nothing until a domain's lookup
        * answers (`LocalRootPeers.hs` 98, 153-168, 234-246), so its IP roots wait and a topology
        * without DNS names is not applied: a bug of the linked packages, not reproduced (issue 956,
        * D10; decisions.md 2026-11-14). The public and bootstrap roots the governor knows are kept:
        * the configured ones are read by the next request for roots (issue 810).
        */
      val reloadRoots: Roots => F[Unit] = next =>
        for
          previous <- runtime.get
          nextWorker <- createWorker(next, snapshotSource.get)
          now <- Clock[F].monotonic
          nextLocalDnsCache = LocalRootDnsCache.reconfigure(
            previous.localDnsCache,
            NodeRootProvider.localDnsEntries(next.local).map(_.key),
            _.input,
            now
          )
          resolvedLocal = NodeRootProvider.localGroupsFromCache(next.local, nextLocalDnsCache)
          nextAssociation = AssociationMode.of(
            useLedgerPeers = next.ledgerPeers,
            peerSharing = settings.peerSharing,
            useBootstrapPeers = next.bootstrapConfigured,
            bootstrapEmpty = next.bootstrapEmpty
          )
          generation <- nextRootGeneration.modify(value => (value + 1, value + 1))
          snapshotCheckCanceled <- Deferred[F, Unit]
          staged = Runtime(
            generation,
            next,
            resolvedLocal,
            nextLocalDnsCache,
            nextWorker,
            nextAssociation,
            previous.churn.copy(
              base = settings.targets,
              regime = Regime.kind(settings.consensusMode, _, next.bootstrapConfigured)
            ),
            snapshotCheckCanceled = snapshotCheckCanceled
          )
          _ <- publishRootUpdate(staged, resolvedLocal)
        yield ()

      val refreshLocalRoots: F[Nothing] =
        F.tailRecM[Unit, Nothing](()) { _ =>
          runtime.get.flatMap { captured =>
            // The reference restarts its resolvers only when the configuration it resolves has
            // changed (`localRootPeersProvider`, `check (a /= domainsGroups)`, LocalRootPeers.hs of
            // ouroboros-network c45735a5). A wake whose generation this pass already resolves is
            // spent: restarting would cancel lookups of the installed configuration for nothing.
            F.race(
              refreshLocalDnsCache(captured.roots, captured.localDnsCache, dns, dnsRng),
              (rootRefreshWake.take *> runtime.get).iterateUntil(
                _.generation != captured.generation
              )
            ).flatMap {
              case Right(_) => F.pure(Left(()))
              case Left((cache, error)) =>
                val resolved = NodeRootProvider.localGroupsFromCache(captured.roots.local, cache)
                // The groups are compared as local roots, whose members are sets: the reference's
                // provider writes its groups, whose members are a map, only when they changed
                // (`monitorDomain`, LocalRootPeers.hs 236-246, the groups' type 261-267, of
                // ouroboros-network c45735a5), and
                // its governor acts only on local roots that differ (`localRoots`,
                // `cardano-diffusion/lib/Cardano/Network/PeerSelection/Governor/Monitor.hs` 255),
                // so an answer of the same addresses in another order is no new generation.
                val changed =
                  LocalRoots.fromGroups(resolved) !=
                    LocalRoots.fromGroups(captured.resolvedLocalRoots)
                for
                  latest <- runtime.get
                  current <-
                    if latest.generation != captured.generation then F.pure(latest)
                    else if changed then
                      for
                        generation <- nextRootGeneration.modify { value =>
                          if value == captured.generation then (value + 1, Some(value + 1))
                          else (value, None)
                        }
                        _ <- generation.traverse_ { installedGeneration =>
                          for
                            snapshotCheckCanceled <- Deferred[F, Unit]
                            staged = captured.copy(
                              generation = installedGeneration,
                              resolvedLocalRoots = resolved,
                              localDnsCache = cache,
                              snapshotCheckCanceled = snapshotCheckCanceled
                            )
                            _ <- publishRootUpdate(staged, resolved)
                          yield ()
                        }
                        installed <- runtime.get
                      yield installed
                    else
                      runtime.modify { current =>
                        if current.generation == captured.generation then
                          (current.copy(localDnsCache = cache), current.copy(localDnsCache = cache))
                        else (current, current)
                      }
                  // a lookup that threw is traced and the lookups start again at once, as the
                  // reference restarts its domain monitors after one of them fails
                  // (`TraceLocalRootError`, LocalRootPeers.hs 146-168 of ouroboros-network
                  // c45735a5); it is still due, so the next pass asks for it again
                  _ <- error.traverse_(trace => emit(Output.LocalRoots(trace)))
                  _ <- (for
                    now <- Clock[F].monotonic
                    delay = LocalRootDnsCache
                      .nextDelay(current.localDnsCache, now)
                      .getOrElse(900.seconds)
                    _ <- F.race(F.sleep(delay), rootRefreshWake.take).void
                  yield ()).whenA(error.isEmpty)
                yield Left(())
            }
          }
        }

      val governed = egressSetting
        .map { worker =>
          W49PoolRelays.run[F](
            runtime.get,
            worker.setting,
            poolDns.getOrElse(dnsResource.map(Some(_))),
            worker.local,
            worker.allowances,
            cause => workerTrace.tell(LedgerPeersTrace.PoolRelaysResolveFailed(cause))
          )
        }
        .fold(governor)(worker => F.race(governor, worker).map(_.merge))

      val loops: F[Nothing] =
        F.race(governed, F.race(modes, F.race(churn, gsmLoop)))
          .flatMap(_.fold(identity, _.fold(identity, _.fold(identity, identity))))
      Running(
        state,
        outbound,
        connections,
        fetchMode,
        judgement,
        metrics,
        churnTargets.written.map(_.mode),
        reloadRoots,
        setSnapshot,
        supervisor
          .supervise(
            reportBackgroundDefect(
              refreshLocalRoots,
              fatal,
              GovernorFault.LocalDnsRefreshDefect.apply
            )
          )
          .void *> loops,
        fatal
      )

  private[node] def installRuntimeGeneration[F[_]: Async](
      runtime: Ref[F, Runtime[F]],
      staged: Runtime[F]
  ): F[Boolean] =
    runtime
      .modify { current =>
        if staged.generation > current.generation then (staged, Some(current))
        else (current, None)
      }
      .flatMap {
        case Some(previous) => previous.snapshotCheckCanceled.complete(()).as(true)
        case None           => Async[F].pure(false)
      }

  private val LocalDnsParallelism = 4

  /** Run due local DNS lookups with a fixed job bound and apply each result to its own key. */
  /** One pass over the local roots' DNS names that are due: the cache it leaves, and the first
    * lookup that threw, if any. A lookup that throws is the reference's domain monitor that fails
    * (`waitAnyCatchSTMWithCtx`, LocalRootPeers.hs 146-158 of ouroboros-network c45735a5): it is
    * traced, never a stop of the node, and the answers of the other names are kept.
    */
  private[node] def refreshLocalDnsCache[F[_]: Async](
      roots: Roots,
      previous: LocalRootDnsCache.State[NodeRootProvider.LocalDnsKey, Addr],
      dns: PeerDns[F],
      rng: Ref[F, Rng]
  ): F[(LocalRootDnsCache.State[NodeRootProvider.LocalDnsKey, Addr], Option[LocalRootsTrace])] =
    val F = Async[F]
    for
      now <- Clock[F].monotonic
      entries = NodeRootProvider.localDnsEntries(roots.local)
      activeKeys = entries.map(_.key)
      tracked = LocalRootDnsCache.track(previous, activeKeys, now)
      requests = LocalRootDnsCache.due(tracked, activeKeys, now)
      byKey = entries.map(entry => entry.key -> entry).toMap
      completed <- requests.parTraverseN(LocalDnsParallelism) { request =>
        byKey.get(request.key).traverse { entry =>
          NodeRootProvider
            .resolveLocalDns(entry, dns, rng)
            .product(Clock[F].monotonic)
            .attempt
            .map(
              _.bimap(
                cause => LocalRootsTrace.Error(entry.key.input.name, cause),
                (result, at) => (request, result, at)
              )
            )
        }
      }
      (threw, answered) = completed.flatten.separate
      updated <- answered.foldLeftM(tracked) { case (state, (request, result, at)) =>
        LocalRootDnsCache.complete(state, request, at, result) match
          case Left(LocalRootDnsCache.CacheError.StaleRequest) => F.pure(state)
          case Right(next)                                     => F.pure(next)
      }
    yield (updated, threw.headOption)

  /** `readFetchModeDefault` (Praos): bulk sync in the sensitive state, else by the distance of the
    * chain from the wall clock.
    */
  private def currentFetchMode[F[_]: Async](
      state: Ref[F, GovernorState[Addr]],
      chain: ChainView[F]
  ): F[FetchMode] =
    for
      st <- state.get
      tip <- chain.tip
      now <- Clock[F].realTime.map(d => Instant.ofEpochMilli(d.toMillis))
      geometry <- chain.geometry
      started = geometry.systemStart.isBefore(now)
      mode = FetchMode.of(
        st.sensitivity.sensitive,
        Option.when(started)(geometry.slotAt(now)),
        tip.map(_._1)
      )
    yield mode

  /** The conditions of the Genesis State Machine: peers, selection, the assumption. */
  private def gsmReading[F[_]: Async](
      outbound: OutboundPeers[F, Addr],
      connections: Ref[F, OutboundConnectionsState],
      chain: ChainView[F],
      genesisReadings: Option[F[Vector[Gsm.PeerReading]]]
  ): F[Gsm.Reading] =
    for
      peers <- genesisReadings.getOrElse(outbound.readings)
      assumption <- connections.get.map(_ == OutboundConnectionsState.TrustedStateWithExternalPeers)
      tip <- chain.tip
      geometry <- chain.geometry
      now <- Clock[F].realTime.map(d => Instant.ofEpochMilli(d.toMillis))
      onset = geometry.slotStart(tip.fold(BigInt(0))(_._1))
      limit = onset.plusSeconds(MaxCaughtUpAge.toSeconds)
      age =
        if !limit.isAfter(now) then Gsm.DurationFromNow.Already
        // a tip whose slot no clock reaches (#734) is reported a century young, compared before
        // it is converted, leaving the GSM room to add its own durations to it
        else if java.time.Duration.between(now, limit).toDays >= LongestAge.toDays then
          Gsm.DurationFromNow.After(LongestAge)
        else Gsm.DurationFromNow.After((limit.toEpochMilli - now.toEpochMilli).millis)
    yield Gsm.Reading(assumption, peers, tip.fold(-1L)(_._2), Some(age))

  /** The oldest tip a caught up node tolerates (`llrnMaxCaughtUpAge`, `Node.hs` 1106). */
  val MaxCaughtUpAge: FiniteDuration = 20.minutes

  /** The longest a tip is reported young: a century, far inside what a `FiniteDuration` holds. */
  private val LongestAge: FiniteDuration = 36500.days

  /** A failed DNS resolution, retaining its operating-system cause. */
  def unresolved(host: Host, t: java.io.IOException): PeerError =
    PeerError.Unavailable(PeerError.Unavailability.Resolution(host.toString, t))

  /** Only DNS/operating-system failures are recoverable peer failures. The caller's worker owns
    * every unexpected defect; keep its original throwable for that boundary.
    */
  private[node] def resolve[F[_]: cats.MonadThrow, A](
      host: Host,
      result: F[A]
  ): F[Either[PeerError, A]] =
    result.attempt.flatMap {
      case Right(value)                     => value.asRight[PeerError].pure[F]
      case Left(cause: java.io.IOException) => unresolved(host, cause).asLeft[A].pure[F]
      case Left(cause)                      => cats.MonadThrow[F].raiseError(cause)
    }

  /** The TCP transport: the first address a name resolves to, and a socket configured and bound as
    * the reference's connection manager does before it connects (`ConnectionManager/Core.hs`
    * 1472-1491, [[OutboundPlan]]): bound to the node's own listening address of the remote's family
    * in `InitiatorAndResponder` mode, so a peer sees the connection come from that address.
    */
  def tcp[F[_]: Async](connectTimeout: FiniteDuration, own: NodeAddresses): Transport[F, Addr] =
    new Transport[F, Addr]:
      def resolve(peer: Addr) = PeerNetwork.resolve(peer.host, ConnectionManager.resolve[F](peer))

      def bearer(peer: Addr, remote: SocketAddress[IpAddress], mode: DiffusionMode)(using
          Raise[F, NetworkError]
      ) =
        TcpSockets.dial[F](OutboundPlan.of(remote, own, mode), connectTimeout).map(_.bearer)
