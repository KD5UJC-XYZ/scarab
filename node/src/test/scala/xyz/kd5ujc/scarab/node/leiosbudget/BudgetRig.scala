// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosbudget

import cats.data.NonEmptyVector
import cats.effect.{IO, Ref, Resource}
import cats.mtl.{Handle, Raise}
import cats.syntax.all.*
import fs2.concurrent.SignallingRef
import munit.Assertions.{assertEquals, fail}
import munit.Location
import scala.collection.immutable.SortedMap
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.{
  BytesSize,
  ElId,
  IsBigLedgerPeer,
  LeiosAcquisition,
  LeiosJobPool,
  OfferedHalves,
  PeerOffer,
  StdGen,
  VersionWord16
}
import xyz.kd5ujc.scarab.consensus.leios.fetch.{
  ArrivalBytes,
  FetchEvent,
  FetchRequest,
  LeiosVotingHorizon,
  MonotonicTime,
  RuntimeError
}
import xyz.kd5ujc.scarab.consensus.leios.peerbudget.{
  BudgetDecision,
  BudgetOutstanding,
  EbFetchState,
  FetchLimits
}
import xyz.kd5ujc.scarab.node.{
  LeiosAcquisitions,
  LeiosAnnouncementAgeLimits,
  LeiosFetchRig,
  LeiosNodeContext,
  LeiosPeerLifetimeId,
  LeiosTxCache
}
import xyz.kd5ujc.scarab.node.forge.ForgedLeiosEb
import xyz.kd5ujc.scarab.node.leiosfetch.{MVar, Readiness, RepliesFixture}
import xyz.kd5ujc.scarab.node.leiosfetch.Replies.Handled
import xyz.kd5ujc.scarab.node.leiosfetch.RepliesFixture.{Block, Note, electee, slot, unbounded}
import xyz.kd5ujc.scarab.node.mempool.LeiosTxIndex
import xyz.kd5ujc.scarab.protocol.{EbPoint, LeiosFetchFault, LeiosTxHash}
import xyz.kd5ujc.scarab.storage.{LeiosEb, LeiosStore, LeiosStoreError, LeiosStoreSuite}

/** The fetch of cardano-node 12.0.0 as its suites run it: the reply handlers over a Leios store and
  * a real cache, with what they acquire and tell kept, as `newContextGated` and `withTraces` make
  * them (`Test/Consensus/Leios/LeiosFetch/Replies.hs` of ouroboros-consensus ea09ca5b), and the
  * whole of it with no client.
  */
object BudgetRig:
  val peer: Int = 0
  val otherPeer: Int = 1
  val emptyMempool: LeiosTxIndex = LeiosTxIndex(Map.empty, None)

  /** The mempool that holds these transactions, validated under `under`. */
  def mempoolOf(txs: Vector[Bytes], under: VersionWord16): LeiosTxIndex =
    LeiosTxIndex(txs.map(raw => LeiosEb.hashTx(raw) -> raw).toMap, Some(under))

  def announced[P](o: BudgetOutstanding[P], point: EbPoint): BudgetOutstanding[P] =
    o.recordReferencedPoint(point, None)
      .focusElectionIfUnfocused(ElId(point.slot, electee), point.hash)

  /** What the handlers run over, and what they told. */
  final case class Context(
      outstanding: MVar[IO, BudgetOutstanding[Int]],
      readiness: Readiness[IO],
      cache: LeiosTxCache[IO],
      store: LeiosStore[IO],
      acquisitions: SignallingRef[IO, Vector[LeiosAcquisition]],
      events: SignallingRef[IO, Vector[FetchEvent[Int]]],
      failures: Ref[IO, Vector[LeiosStoreError]],
      mempool: LeiosTxIndex = emptyMempool,
      limits: FetchLimits = FetchLimits.default,
      now: FiniteDuration = 0.seconds,
      emitting: Vector[LeiosAcquisition] => IO[Unit] = _ => IO.unit,
      prevalidate: Option[(EbPoint, Vector[(Int, LeiosTxHash, Bytes)]) => IO[Unit]] = None
  ):
    def replies: BudgetReplies[IO, Int] = BudgetReplies(
      limits,
      outstanding,
      readiness,
      cache,
      IO.pure(mempool),
      store,
      acquired => acquisitions.update(_ ++ acquired) *> emitting(acquired),
      IO.pure(now),
      event => events.update(_ :+ event),
      error => failures.update(_ :+ error),
      prevalidate
    )

    def body(
        from: Int,
        request: FetchRequest.Body,
        raw: Bytes
    ): IO[Either[LeiosFetchFault, Handled]] =
      caught(replies.block(from, request, raw))
    def body(from: Int, block: Block): IO[Either[LeiosFetchFault, Handled]] =
      body(from, block.request(), block.eb.encoded)

    /** A body sent that nobody is blamed for. */
    def receive(from: Int, block: Block)(using Location): IO[Unit] =
      body(from, block).map(assertEquals(_, Right(Handled.Done)))

    def transactions(
        from: Int,
        request: FetchRequest.Transactions,
        txs: Vector[Bytes]
    ): IO[Either[LeiosFetchFault, Handled]] = caught(replies.transactions(from, request, txs))
    def receiveTxs(from: Int, request: FetchRequest.Transactions, txs: Vector[Bytes])(using
        Location
    ): IO[Unit] = transactions(from, request, txs).map(assertEquals(_, Right(Handled.Done)))

    def forge(eb: ForgedLeiosEb): IO[Unit] =
      LeiosStoreSuite.ok(replies.forged(ElId(eb.point.slot, electee), eb))

    /** The requests the decision makes of a peer that offers these halves of the endorser blocks at
      * these points.
      */
    def requests(from: Int, halves: OfferedHalves, points: EbPoint*): IO[Vector[FetchRequest]] =
      outstanding.modify { o =>
        val decided = BudgetDecision.iteration[Int, Unit](
          limits,
          _ => Right(unbounded),
          Some(LeiosVotingHorizon(points.map(_.slot).maxBy(_.toBigInt), slot(10))),
          Map(from -> points.map(_ -> PeerOffer(None, halves)).toMap),
          Map.empty,
          o
        )
        (decided.outstanding, decided.requests.get(from).fold(Vector.empty)(_.toVector))
      }

    /** The one request the decision makes of a peer that offers the closure of the endorser block
      * at this point, whose body is held (`closureRequest`).
      */
    def closureRequest(point: EbPoint, from: Int = peer)(using
        Location
    ): IO[FetchRequest.Transactions] =
      requests(from, OfferedHalves.Closure, point).map {
        case Vector(txs: FetchRequest.Transactions) => txs
        case other                                  => fail(s"expected one request, got $other")
      }

    def notes: IO[Vector[Note]] = acquisitions.get.map(_.map {
      case LeiosAcquisition.Eb(point, _, _, _) => Note.Body(point)
      case LeiosAcquisition.EbTxs(point)       => Note.Closure(point)
    })
    def blockArrivals: IO[Vector[(Int, EbPoint, ArrivalBytes)]] = events.get.map(_.collect {
      case FetchEvent.BlockArrived(from, point, bytes) => (from, point, bytes)
    })
    def txsArrivals: IO[Vector[(Int, EbPoint, ArrivalBytes)]] = events.get.map(_.collect {
      case FetchEvent.TxsArrived(from, point, bytes) => (from, point, bytes)
    })
    def fetching(point: EbPoint): IO[Option[EbFetchState]] =
      outstanding.read.map(_.ebState.get(point).map(_.fetch))
    def lookup(raw: Bytes): IO[Option[LeiosTxCache.State]] =
      cache.lookup.map(_(LeiosEb.hashTx(raw)))
    def assertNoJobLeft(point: EbPoint)(using Location): IO[Unit] =
      fetching(point).map(assertEquals(_, Some(EbFetchState.BodyAcquired(LeiosJobPool.empty))))
    def assertJobsLeft(point: EbPoint)(using Location): IO[Unit] = fetching(point).map {
      case Some(EbFetchState.BodyAcquired(jobs)) if !jobs.isEmpty => ()
      case other => fail(s"no job left at the point: $other")
    }

    /** Whether the decision was woken since this was last asked. */
    def woken: IO[Boolean] = IO.monotonic
      .flatMap(now => readiness.waitForWakeup(Some(MonotonicTime.of(now))))
      .map(_.tookSignal)

  /** A context over `store`, fetching the endorser blocks at `points`. */
  def context(store: LeiosStore[IO], points: EbPoint*): IO[Context] =
    for
      outstanding <- MVar.of[IO, BudgetOutstanding[Int]](
        points.foldLeft(BudgetOutstanding.empty[Int](StdGen.mk(0), slot(0)))(announced(_, _))
      )
      readiness <- Readiness.create[IO]
      cache <- LeiosTxCache.create[IO]
      acquisitions <- SignallingRef[IO].of(Vector.empty[LeiosAcquisition])
      events <- SignallingRef[IO].of(Vector.empty[FetchEvent[Int]])
      failures <- IO.ref(Vector.empty[LeiosStoreError])
    yield Context(outstanding, readiness, cache, store, acquisitions, events, failures)

  /** The whole fetch over `store`, its immutable tip at `tip`. */
  def shared(
      store: LeiosStore[IO],
      tip: Long = 0,
      published: IO[Unit] = IO.unit,
      acquisitions: Option[LeiosAcquisitions[IO]] = None
  ): IO[BudgetShared[IO, Int]] =
    for
      cache <- LeiosTxCache.create[IO]
      own <- LeiosAcquisitions.create[IO]
      shared <- LeiosStoreSuite.ok(
        BudgetShared.create[IO, Int](
          LeiosNodeContext(
            store,
            StdGen.mk(4),
            slot(tip),
            IO.monotonic,
            _ => IO.pure(None),
            _ => IO.pure(BigInt(0)),
            acquisitions.getOrElse(own),
            IO.pure(emptyMempool),
            cache,
            LeiosAnnouncementAgeLimits.Default,
            _ => IO.unit
          ),
          published
        )
      )
    yield shared

  /** `id` registered with `shared` as one of its mini-protocols registers it. */
  def registered(
      shared: BudgetShared[IO, Int],
      id: Int
  ): Resource[IO, (LeiosPeerLifetimeId[Int], RequestsToSend[IO])] =
    given Raise[IO, RuntimeError] = LeiosFetchRig.failing
    shared.peers.withRequests(id, IsBigLedgerPeer.NotBigLedgerPeer)

  /** The requests queued and not taken, taken: those before one queued now, or all until the stop.
    */
  def queued(requests: RequestsToSend[IO]): IO[Vector[FetchRequest]] =
    val last =
      FetchRequest.Body(EbPoint(slot(0), LeiosStoreSuite.hash(255)), BytesSize.zero, unbounded)
    requests.offer(NonEmptyVector.one(last)) *> Vector
      .empty[FetchRequest]
      .tailRecM(taken =>
        requests.take.map {
          case RequestsToSend.Taken.Request(request) if request != last    => Left(taken :+ request)
          case RequestsToSend.Taken.Request(_) | RequestsToSend.Taken.Stop => Right(taken)
        }
      )

  def held(
      shared: BudgetShared[IO, Int],
      id: LeiosPeerLifetimeId[Int]
  ): IO[BudgetPeer[IO]] = shared.registry.get.flatMap(
    _.peers.get(id).liftTo[IO](new AssertionError(s"$id is not held"))
  )

  val fullOffer: PeerOffer = PeerOffer(
    Some(unbounded),
    OfferedHalves.BodyAndClosure(RepliesFixture.fixture.size)
  )

  def caught[A](action: Raise[IO, LeiosFetchFault] ?=> IO[A]): IO[Either[LeiosFetchFault, A]] =
    Handle
      .allow[LeiosFetchFault](action.map(_.asRight[LeiosFetchFault]))
      .rescue(fault => IO.pure(fault.asLeft[A]))

  def offsets(request: FetchRequest.Transactions): Vector[Int] =
    request.jobs.toSortedMap.values.flatMap(_.offsets.toSortedSet).toVector.sorted

  def held(txs: Vector[Bytes]): SortedMap[Int, Bytes] =
    SortedMap.from(txs.zipWithIndex.map(_.swap))
