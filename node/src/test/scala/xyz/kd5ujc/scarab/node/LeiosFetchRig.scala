// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.Functor
import cats.data.NonEmptyVector
import cats.effect.{IO, Resource}
import cats.mtl.{Handle, Raise}
import cats.syntax.all.*
import fs2.Stream
import scala.collection.immutable.SortedMap
import scala.concurrent.duration.{Duration, FiniteDuration}
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.fetch.{
  FetchConfig,
  FetchEvent,
  FetchOutstanding,
  LeiosVotingHorizon,
  MonotonicTime,
  RuntimeError,
  WorkCapacities
}
import xyz.kd5ujc.scarab.consensus.leios.{
  AnnouncementFields,
  AnnouncingHeader,
  EbBounds,
  IsBigLedgerPeer,
  PeerOffer,
  StdGen
}
import xyz.kd5ujc.scarab.crypto.bls.RbHash
import xyz.kd5ujc.scarab.ledger.{ForgeError, LeiosBlock, LeiosHeader}
import xyz.kd5ujc.scarab.network.{
  HotBundle,
  IngressLimits,
  KeepAliveRtt,
  LeiosFetchObserver,
  LeiosFetchPipelined,
  Mux,
  MuxChannel,
  NetworkError,
  NodeToNode,
  NodeToNodeServer,
  Progress
}
import xyz.kd5ujc.scarab.network.selection.PeerPopulation
import xyz.kd5ujc.scarab.node.forge.ForgedLeiosEb
import xyz.kd5ujc.scarab.node.leiosfetch.{
  Admission,
  FetchKernel,
  FetchPeer,
  FetchShared,
  KernelFault,
  LocalReuse,
  Readiness
}
import xyz.kd5ujc.scarab.node.mempool.LeiosTxIndex
import xyz.kd5ujc.scarab.protocol.{EbPoint, NtnVersion, ReferenceBuild}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.storage.{
  LeiosEb,
  LeiosStore,
  LeiosStoreError,
  LeiosStoreSuite,
  UnexpectedLeiosStore,
  writeEbBody
}

/** The node's Leios fetch as the suites run it: over a store, with no mempool, and with what it
  * acquires readable in order.
  */
object LeiosFetchRig:
  private val ingress = IngressLimits.nodeToNode(ReferenceBuild.Leios)

  /** The version both sides offer at most: 16, the first whose connections run the Leios
    * mini-protocols (`versionHasLeios`, `Ouroboros/Consensus/Network/NodeToNode.hs:1694-1695` at
    * ouroboros-consensus ee9649b0).
    */
  private val version = NtnVersion.V16

  /** A connection the Leios build dials, with its ingress limits: a reply to a client that is not
    * running ends it.
    */
  val dialling: NodeToNode.Settings = NodeToNode.Settings(
    bundle = HotBundle.Leios,
    mux = Mux.Config(ingress = ingress),
    maxVersion = version
  )

  /** A connection the Leios build accepts, with the same limits and versions. */
  val accepting: NodeToNodeServer.Settings = NodeToNodeServer.Settings(
    bundle = HotBundle.Leios,
    mux = Mux.Config(role = Mux.Role.Responder, ingress = ingress),
    maxVersion = version
  )

  /** The node's fetch over `store`, from its complete closures, acquiring on `acquisitions`, with
    * the mempool's transactions `mempool` and the transaction cache `txCache` gives.
    */
  def node(
      store: LeiosStore[IO],
      acquisitions: LeiosAcquisitions[IO],
      slotOnset: BigInt => IO[BigInt] = LeiosNotifyRelaySuite.justBegun,
      limits: LeiosAnnouncementAgeLimits = LeiosAnnouncementAgeLimits.Default,
      mempool: LeiosTxIndex = emptyMempool,
      capacities: WorkCapacities = WorkCapacities.default,
      txCache: IO[LeiosTxCache[IO]] = LeiosTxCache.create[IO],
      events: FetchEvent[LeiosPeerLifetimeId[LeiosPeer]] => IO[Unit] = _ => IO.unit
  ): IO[LeiosFetchNode[IO]] =
    LeiosStoreSuite.ok(
      txCache
        .flatMap(cache =>
          LeiosFetchNode.create[IO](
            store,
            StdGen.mk(4),
            LeiosStoreSuite.slot(0),
            IO.monotonic,
            _ => IO.pure(None),
            slotOnset,
            acquisitions,
            IO.pure(mempool),
            cache,
            limits,
            events,
            capacities = capacities
          )
        )
    )

  /** What the peers of a node's fetch and its forge share, over a store that is not to be used. */
  def shared: IO[FetchShared[IO, Int]] =
    (LeiosTxCache.create[IO], LeiosAcquisitions.create[IO]).flatMapN((txCache, acquisitions) =>
      FetchShared.create[IO, Int](
        FetchOutstanding.empty(StdGen.mk(4), LeiosStoreSuite.slot(0)),
        new UnexpectedLeiosStore("nothing is stored here"),
        txCache,
        LocalReuse.of(LocalReuse.mempool(IO.pure(emptyMempool))),
        acquisitions,
        IO.monotonic,
        IO.unit,
        _ => IO.unit
      )
    )

  private def emptyMempool: LeiosTxIndex = LeiosTxIndex(Map.empty, None)

  /** `peer` registered with `shared` as one of its mini-protocols registers it. */
  def registered(shared: FetchShared[IO, Int], peer: Int): Resource[IO, LeiosPeerLifetimeId[Int]] =
    given Raise[IO, RuntimeError] = failing
    shared.peers.registered(peer, IsBigLedgerPeer.NotBigLedgerPeer)

  /** What `shared` holds of the registered peer. */
  def held[P](shared: FetchShared[IO, P], peer: LeiosPeerLifetimeId[P]): IO[FetchPeer] =
    shared.facts.peers.flatMap(
      _.get(peer).liftTo[IO](new AssertionError(s"$peer is not registered"))
    )

  /** The coordinator's signal taken if it is given, with no timer. */
  def woken[P](shared: FetchShared[IO, P]): IO[Boolean] =
    shared.facts.readiness
      .waitForWakeup(Some(MonotonicTime.of(Duration.Zero)))
      .map(_ == Readiness.WakeReason.Signalled)

  /** What was admitted before settled, and nothing admitted after: the workers run until their
    * queues are drained, and the fetch is closed.
    */
  def drained[P](shared: FetchShared[IO, P]): IO[Unit] =
    given Raise[IO, KernelFault] = failing
    shared.kernel.withWorkers(IO.unit)

  /** The endorser block of `fields` announced to `node`, whose workers give it its election's
    * focus.
    */
  def tracked(node: LeiosFetchNode[IO], fields: AnnouncementFields): IO[Unit] =
    RbHash
      .fromBytes(fields.ebHash.bytes)
      .liftTo[IO](new AssertionError("not a hash of 32 bytes"))
      .flatMap(node.shared.kernel.admitAnnouncement(_, LeiosAnnouncementToFocus(fields, None)))
      .flatMap(admission => IO(munit.Assertions.assertEquals(admission, Admission.Admitted())))

  /** `use` while `connection` , registered as a peer of `node` , offers `offers`. */
  def offering[A](node: LeiosFetchNode[IO], connection: LeiosPeer)(
      offers: Vector[(EbPoint, PeerOffer)]
  )(use: IO[A])(using Raise[IO, NetworkError]): IO[A] =
    node
      .registered(connection, PeerPopulation.Ordinary)
      .use(peer => offers.traverse_(node.shared.peers.recordOffer(peer, _, _)) *> use)

  /** A connection whose KeepAlive has measured nothing. */
  val unmeasured: IO[KeepAliveRtt.Reader[IO]] =
    KeepAliveRtt.Registration.resource[IO].use(registration => IO.pure(registration.reader))

  def failing[E]: Raise[IO, E] = new Raise[IO, E]:
    def functor: Functor[IO] = summon
    def raise[E2 <: E, A](e: E2): IO[A] = IO.raiseError(new AssertionError(e.toString))

  /** Forecasts of no bounds, every slot within ten of the current one worth voting on. */
  val unbounded: FetchKernel.Forecasts[Unit] =
    FetchKernel.Forecasts(_ => Left(()), horizon)

  /** Forecasts of `bounds` at every slot, with the same horizon. */
  def bounded(bounds: EbBounds): FetchKernel.Forecasts[Unit] =
    FetchKernel.Forecasts(_ => Right(bounds), horizon)

  private def horizon(current: Word64): Option[LeiosVotingHorizon] =
    Some(LeiosVotingHorizon(current, LeiosStoreSuite.slot(10)))

  /** The fetch's threads at `slot`, with `forecasts` , its immutable tip staying where it is and no
    * claim verified.
    */
  def running(
      node: LeiosFetchNode[IO],
      slot: Option[Word64],
      forecasts: FetchKernel.Forecasts[Unit] = unbounded
  ): Resource[IO, Unit] =
    node.kernel[Unit](
      IO.pure(slot),
      IO.pure(forecasts),
      Stream.empty,
      IO.never,
      fault => IO.raiseError(new AssertionError(fault.toString))
    )

  /** The testnet's block 64,853, which announces an endorser block. */
  lazy val block: LeiosBlock =
    java.nio.file.Files
      .readAllLines(java.nio.file.Path.of("fixtures", "leios", "testnet", "blocks-rc-2026w44.tsv"))
      .asScala
      .map(_.split('\t'))
      .collectFirst { case r if r(0) == "announcing-with-txs" => Bytes.fromHex(r(5)).toOption }
      .flatten
      .flatMap(LeiosBlock.decode(_).toOption)
      .getOrElse(throw new AssertionError("no block 64,853"))

  /** Its header, for an announcement whose fields a test gives. */
  def header: LeiosHeader = block.header

  /** `eb` , announced by `anc` , handed to `node` as its forge hands it. */
  def forge(node: LeiosFetchNode[IO], anc: AnnouncingHeader, eb: ForgedLeiosEb): IO[Unit] =
    Handle
      .allow[ForgeError](node.onForged.forged(anc, eb))
      .rescue(e => IO.raiseError(new AssertionError(e.toString)))

  /** The LeiosFetch client over `next` , with nobody told of what arrives and what is sent. */
  def unobserved(
      channel: MuxChannel[IO],
      next: Raise[IO, NetworkError] ?=> IO[LeiosFetchPipelined.Instruction[IO, Unit]],
      settings: LeiosFetchPipelined.Settings = LeiosFetchPipelined.Settings()
  )(using Raise[IO, NetworkError]): IO[Unit] =
    tellingSends(channel, next, _ => IO.unit, settings)

  /** The LeiosFetch client over `next`, with `told` given the time of each request's send. */
  def tellingSends(
      channel: MuxChannel[IO],
      next: Raise[IO, NetworkError] ?=> IO[LeiosFetchPipelined.Instruction[IO, Unit]],
      told: FiniteDuration => IO[Unit],
      settings: LeiosFetchPipelined.Settings = LeiosFetchPipelined.Settings()
  )(using Raise[IO, NetworkError]): IO[Unit] =
    val observer = new LeiosFetchObserver[IO]:
      def receiving(using Raise[IO, NetworkError]): IO[Progress.ReceiveScope[IO]] =
        IO.pure(Progress.ReceiveScope(IO.unit, IO.unit, (_, _) => IO.unit, _ => IO.unit))
      def sent(at: FiniteDuration): IO[Unit] = told(at)
    // the node's own bound ([[leiosfetch.FetchClient.run]]): one read may hold a whole reply
    Progress.ChunkBound
      .from(FetchConfig.MaxIngressBytes.toBigInt.toLong)
      .fold(
        e => IO.raiseError(new AssertionError(e.toString)),
        LeiosFetchPipelined.run[IO, Unit](channel, next, observer, _, settings)
      )

  /** `anc` accepted by `central` , with nothing owed for it, and relayed, for as long as the node
    * runs, or not at all.
    */
  def announced(
      central: LeiosChainSync.Central[IO],
      relay: ShouldRelay,
      anc: AnnouncingHeader,
      publishLocally: IO[Unit] = IO.unit
  ): IO[Unit] =
    val until = relay match
      case ShouldRelay.DoRelay    => LeiosNotifyRelaySuite.never
      case ShouldRelay.DoNotRelay => None
    announcedUntil(central, until, anc, publishLocally)

  /** `anc` accepted by `central` , with nothing owed for it, and relayed until `until`, if at all.
    */
  def announcedUntil(
      central: LeiosChainSync.Central[IO],
      until: Option[BigInt],
      anc: AnnouncingHeader,
      publishLocally: IO[Unit] = IO.unit
  ): IO[Unit] =
    LeiosCentral
      .announced(central, until, anc, _ => IO.pure(Admission.Admitted()), publishLocally)
      .void

  /** `eb` 's body and the transactions `txs`, at their offsets, written at `point`. */
  def write(store: LeiosStore[IO], point: EbPoint, eb: LeiosEb, txs: Vector[(Int, Bytes)])(using
      Raise[IO, LeiosStoreError]
  ): IO[Unit] = store.writeEbBody(point, eb, Vector.empty, SortedMap.from(txs)).void

  /** The endorser block of `txs`. */
  def endorsing(txs: NonEmptyVector[Bytes]): LeiosEb =
    LeiosStoreSuite.eb(txs.map(LeiosStoreSuite.entry))
