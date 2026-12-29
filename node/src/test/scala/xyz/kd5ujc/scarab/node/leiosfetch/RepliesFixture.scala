// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

import cats.Order
import cats.data.{NonEmptyMap, NonEmptyVector}
import cats.effect.{Deferred, IO, Resource}
import cats.mtl.{Handle, Raise}
import cats.syntax.all.*
import fs2.concurrent.SignallingRef
import fs2.io.file.Path
import java.nio.charset.StandardCharsets
import munit.Assertions.{assertEquals, fail}
import munit.Location
import scala.collection.immutable.SortedMap
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.{
  BytesSize,
  EbBounds,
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
  ClosureSummary,
  EbProgress,
  FetchConfig,
  FetchDecision,
  FetchEvent,
  FetchOutstanding,
  FetchRequest,
  FetchSettings,
  InvalidFetchSettings,
  LocalToken,
  MonotonicTime,
  RuntimeError,
  Work,
  WorkCapacities
}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraCorpus
import xyz.kd5ujc.scarab.ledger.era.rules.DijkstraClosure
import xyz.kd5ujc.scarab.node.{LeiosAnnouncementToFocus, LeiosTxCache}
import xyz.kd5ujc.scarab.node.forge.ForgedLeiosEb
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word32, Word64}
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint, LeiosFetchFault, LeiosTxHash}
import xyz.kd5ujc.scarab.storage.{
  LandingLeiosStore,
  LeiosEb,
  LeiosStore,
  LeiosStoreError,
  LeiosStoreLocks,
  LeiosStoreSuite,
  LeiosWrite,
  RocksLeiosStore
}

import LocalReuse.LocalSource

/** The fixtures of `Test/Consensus/Leios/LeiosFetch/Replies.hs` (ouroboros-consensus ee9649b0),
  * which its Preparation and LocalReuse suites share: an endorser block, and the reply handlers
  * over the node's facts, a real cache and a Leios store, whose events and acquisitions are kept.
  */
object RepliesFixture:
  /** A fault of the node's owned work in these cases. */
  enum Fault derives CanEqual:
    case Storage(cause: LeiosStoreError)
    case Defect(cause: Throwable)
    case Cancelled
    case Ownerless

  /** The facts as the node holds them, its peers told apart by a `P`. */
  type FactsOf[P] = FetchFacts[IO, P, LeiosAnnouncementToFocus, ForgedLeiosEb, Fault]
  type Facts = FactsOf[Int]
  type Step[A] = ReplyOwnership.Step[Int, A]

  val peer: Int = 0
  val otherPeer: Int = 1

  def slot(n: Long): Word64 = Word64.fromUnsigned(n)
  def sized(raw: Bytes): BytesSize = BytesSize.wrap(raw.size.toLong)
  def ascii(text: String): Bytes = Bytes(text.getBytes(StandardCharsets.US_ASCII).toVector)
  val version: Int => VersionWord16 = major =>
    VersionWord16.toVersionWord16(
      xyz.kd5ujc.scarab.ledger.era.Version.mkVersion(BigInt(major)).getOrElse(fail("version"))
    )

  /** An endorser block, the transactions it lists, and where it is announced. */
  final case class Block(point: EbPoint, eb: LeiosEb, txs: Vector[Bytes]):
    def size: BytesSize = BytesSize.wrap(eb.encodedSize)
    def hashes: Vector[LeiosTxHash] = txs.map(LeiosEb.hashTx)
    def refs: Vector[(LeiosTxHash, BytesSize)] = Replies.references(eb).values.toVector
    def closure: BytesSize = refs.map(_._2).foldLeft(BytesSize.zero)(_ + _)
    def at(n: Long): Block = copy(point = point.copy(slot = slot(n)))
    def supplied: SortedMap[Int, Bytes] = SortedMap.from(txs.zipWithIndex.map(_.swap))
    def request(offered: BytesSize = size, bounds: EbBounds = unbounded): FetchRequest.Body =
      FetchRequest.Body(point, offered, bounds)

  val unbounded: EbBounds =
    EbBounds(BytesSize.wrap(0xffffffffL), BytesSize.wrap(0xffffffffL), Word64.fromUnsigned(-1L))

  def hashOf(raw: Bytes): EbHash = EbHash.fromBytes(Blake2b.hash256.hash(raw))
  def blockOf(at: Long, eb: LeiosEb, txs: Vector[Bytes]): Block =
    Block(EbPoint(slot(at), hashOf(eb.encoded)), eb, txs)
  def blockOf(at: Long, tx: Bytes, more: Bytes*): Block =
    blockOf(at, LeiosEb.of(NonEmptyVector.of(tx, more*)), tx +: more.toVector)

  /** `fixture`: an endorser block of two transactions, announced in slot 5. */
  val fixture: Block = blockOf(5, ascii("tx zero"), ascii("tx one"))

  /** The endorser block the node forges in these cases, in slot 5: its transactions are of the
    * public testnet's chain, as only what decodes is forged.
    */
  lazy val forged: ForgedLeiosEb =
    ForgedLeiosEb.forge(
      BigInt(5),
      version(12),
      NonEmptyVector.fromVectorUnsafe(
        DijkstraCorpus.chainContextCases
          .map(j => DijkstraCorpus.hex(DijkstraCorpus.str(j, "bytes")))
          .distinct
          .flatMap(DijkstraClosure.deserializeTxForLeios(_).toOption)
          .take(2)
          .toVector
      )
    )

  /** [[forged]] as a peer sends it. */
  lazy val forgedBlock: Block =
    blockOf(5, forged.body, forged.closure.toVector.map(_._2))

  val electee: Bytes = Bytes(Vector.fill(28)(0.toByte))

  val faults: Faults[Fault] = Faults(Fault.Defect(_), Fault.Cancelled, Fault.Ownerless)

  /** Bounds a step that must not hang; nothing in a case waits for it to pass. */
  extension [A](io: IO[A]) def soon: IO[A] = io.timeout(30.seconds)

  /** A write's receipt held until it is let go: told of each write that reaches it. */
  final case class Hold(reached: SignallingRef[IO, Int], open: Deferred[IO, Unit]):
    def pass: IO[Unit] = reached.update(_ + 1) *> open.get
    def awaitHeld(n: Int): IO[Unit] = reached.waitUntil(_ >= n).soon
    def release: IO[Unit] = open.complete(()).void

  def hold: IO[Hold] = (SignallingRef[IO].of(0), IO.deferred[Unit]).mapN(Hold(_, _))

  /** `store`, each of whose writes lands as `change` makes of it. */
  def landing(store: LeiosStore[IO])(
      change: [R] => (LeiosWrite[R], IO[R]) => IO[R]
  ): LeiosStore[IO] = new LandingLeiosStore(store):
    def landing[R](write: LeiosWrite[R])(land: IO[R])(using Raise[IO, LeiosStoreError]): IO[R] =
      change(write, land)

  def holdingBodies(store: LeiosStore[IO], held: Hold): LeiosStore[IO] =
    landing(store)(
      [R] =>
        (write: LeiosWrite[R], land: IO[R]) =>
          write match
            case LeiosWrite.EbBody(_, _, _, _) | LeiosWrite.EbBodyOffsets(_, _, _, _) =>
              held.pass *> land
            case LeiosWrite.Txs(_, _) | LeiosWrite.TxsLanded(_, _) => land
    )

  def holdingTxs(store: LeiosStore[IO], held: Hold): LeiosStore[IO] =
    landing(store)(
      [R] =>
        (write: LeiosWrite[R], land: IO[R]) =>
          write match
            case LeiosWrite.EbBody(_, _, _, _) | LeiosWrite.EbBodyOffsets(_, _, _, _) => land
            case LeiosWrite.Txs(_, _) | LeiosWrite.TxsLanded(_, _) => held.pass *> land
    )

  def stored(dir: Path): Resource[IO, RocksLeiosStore[IO]] =
    LeiosStoreLocks
      .resource[IO]
      .flatMap(locks => LeiosStoreSuite.allowing(RocksLeiosStore.resource[IO](dir, locks)))

  /** A source that has these transactions, validated under `under` if it says so. */
  def sourceOf(txs: Vector[Bytes], under: Option[VersionWord16] = None): LocalSource[IO, Bytes] =
    val held = txs.map(raw => LeiosEb.hashTx(raw) -> raw).toMap
    LocalSource(_ => IO.pure((held, under)), raw => IO.pure(raw.some))

  val noSource: LocalReuse[IO] = LocalReuse.of(sourceOf(Vector.empty))

  /** `LeiosFetchClientContext`: what the handlers run over, and what they told. */
  final case class ContextOf[P: Order](
      facts: FactsOf[P],
      outstanding: MVar[IO, FetchOutstanding[P]],
      cache: LeiosTxCache[IO],
      store: LeiosStore[IO],
      acquisitions: SignallingRef[IO, Vector[LeiosAcquisition]],
      events: SignallingRef[IO, Vector[FetchEvent[P]]],
      sessions: cats.effect.Ref[IO, Int],
      anonymous: Int => P,
      config: FetchConfig,
      reuse: LocalReuse[IO] = noSource,
      now: FiniteDuration = 0.seconds,
      tracing: FetchEvent[P] => IO[Unit] = (_: FetchEvent[P]) => IO.unit,
      prevalidate: Option[(EbPoint, Vector[(Int, LeiosTxHash, Bytes)]) => IO[Unit]] = None,
      emitting: Vector[LeiosAcquisition] => IO[Unit] = _ => IO.unit
  ):
    private type Own[X] = ReplyOwnership.Step[P, X]

    private def told(event: FetchEvent[P]): IO[Unit] =
      tracing(event) *> events.update(_ :+ event)

    def replies: Replies[IO, P, LeiosAnnouncementToFocus, ForgedLeiosEb, Fault] =
      Replies(
        config,
        outstanding,
        facts,
        cache,
        reuse,
        store,
        acquired => acquisitions.update(_ ++ acquired) *> emitting(acquired),
        IO.pure(now),
        told,
        Fault.Storage(_),
        prevalidate
      )

    /** The node's part of the fetch over these. */
    def kernel(
        published: IO[Unit] = IO.unit
    ): FetchKernel[IO, P, Fault] =
      FetchKernel(facts, outstanding, replies, cache, faults, published, told)

    /** The LeiosFetch client over these. */
    def fetching: FetchClient[IO, P, LeiosAnnouncementToFocus, ForgedLeiosEb, Fault] =
      FetchClient(facts, outstanding, replies)

    /** The node's receipts and body workers while `action` runs, then their drain. */
    def running[A](action: IO[A]): IO[Either[Fault, A]] =
      Handle
        .allow[Fault](
          facts.receipts
            .withReceiptTasks(facts.withBodyWorkers(action))
            .map(_.asRight[Fault])
        )
        .rescue(fault => IO.pure(fault.asLeft[A]))

    /** The node's receipts alone while `action` runs, as [[live]]. */
    def receiving[A](action: IO[A]): IO[A] =
      Handle
        .allow[Fault](facts.receipts.withReceiptTasks(action))
        .rescue(fault => IO.raiseError(new AssertionError(s"the node failed: $fault")))

    /** [[running]] of a case in which the node does not fail. */
    def live[A](action: IO[A]): IO[A] = running(action).soon.flatMap(
      _.fold(fault => IO.raiseError(new AssertionError(s"the node failed: $fault")), IO.pure)
    )

    /** `unitOwnership`: what the claims come to is checked apart ([[RepliesOwnershipSuite]]). */
    private val unit: ReplyOwnership[P] =
      val nothing = ().pure[Own]
      ReplyOwnership(
        true.pure[Own],
        none[LocalToken].pure[Own],
        nothing,
        nothing,
        nothing,
        nothing
      )

    /** A body sent, its claim made local as `claimReceivedBody` does: by a short-lived client of a
      * peer of its own.
      */
    def body(
        from: P,
        request: FetchRequest.Body,
        bytes: Bytes
    ): IO[Either[LeiosFetchFault, Unit]] =
      def sent(
          claim: ReplyOwnership.Step[P, Option[LocalToken]]
      ): IO[Either[LeiosFetchFault, Unit]] =
        caught(replies.block(unit.copy(claimBody = claim), from, request, bytes).void)
      val asked = FetchRequest.Body(request.point, BytesSize.zero, unbounded)
      sessions
        .updateAndGet(_ - 1)
        .flatMap(id =>
          needed(
            client(anonymous(id)).use(source =>
              facts
                .enqueue(source, MonotonicTime.of(Duration.Zero), asked)
                .flatMap(
                  _.fold(
                    _ => sent(none[LocalToken].pure[Own]),
                    key => sent(ReplyOwnership.of(facts.runtime, key, asked).claimBody)
                  )
                )
            )
          )
        )

    def body(from: P, block: Block): IO[Either[LeiosFetchFault, Unit]] =
      body(from, block.request(), block.eb.encoded)

    /** A body sent that nobody is blamed for. */
    def receive(from: P, block: Block)(using Location): IO[Unit] =
      body(from, block).map(assertEquals(_, Right(())))

    def client(id: P)(using
        Raise[IO, RuntimeError]
    ): Resource[IO, xyz.kd5ujc.scarab.consensus.leios.fetch.ClientRef[P]] =
      facts.connection.flatMap(facts.client(id, IsBigLedgerPeer.NotBigLedgerPeer, _))

    def transactions(
        from: P,
        request: FetchRequest.Transactions,
        txs: Vector[Bytes],
        ownership: ReplyOwnership[P] = unit,
        late: LeiosFetchFault => IO[Unit] = fault =>
          IO.raiseError(new AssertionError(s"a late fault: $fault"))
    ): IO[Either[LeiosFetchFault, Unit]] =
      caught(replies.transactions(ownership, from, request, txs, late).void)

    def receiveTxs(from: P, request: FetchRequest.Transactions, txs: Vector[Bytes])(using
        Location
    ): IO[Unit] = transactions(from, request, txs).map(assertEquals(_, Right(())))

    /** The transactions of all pending jobs at the point (`closureRequest`). */
    def closureRequest(point: EbPoint): IO[FetchRequest.Transactions] =
      outstanding.read.map(o =>
        o.ebState.get(point).map(_.progress) match
          case Some(EbProgress.BodyAcquired(pool)) =>
            NonEmptyMap
              .fromMap(pool.jobs.map((id, held) => id -> held.job))
              .fold(fail("no pending fixture jobs"))(FetchRequest.Transactions(point, _))
          case other => fail(s"fixture body not acquired: $other")
      )

    def forge(eb: ForgedLeiosEb): IO[Option[IO[Boolean]]] =
      Handle
        .allow[Fault](replies.submitForged(eb.point, eb))
        .rescue(fault => IO.raiseError(new AssertionError(s"the forge failed: $fault")))

    /** Marked as the kernel marks it, then submitted, which nothing refuses. */
    def forgeMarked(eb: ForgedLeiosEb)(using Location): IO[IO[Boolean]] =
      outstanding.update(_.markReceivingFromForge(eb.point)) *>
        forge(eb).map(_.getOrElse(fail("fixture forge admission rejected")))

    /** One pass of the decision at `at`, `from` offering `halves` of the endorser block at `point`,
      * within bounds that refuse nothing.
      */
    def assign(from: P, point: EbPoint, halves: OfferedHalves, at: MonotonicTime): IO[Unit] =
      outstanding.evalUpdate(o =>
        needed(
          FetchDecision[FetchFacts.RoundTrips, P].assignRequests[IO, Unit](
            facts.transactions,
            at,
            _ => Right(unbounded),
            None,
            Map.empty,
            Map(from -> Map(point -> PeerOffer(Some(unbounded), halves))),
            o
          )
        ).map(_._1)
      )

    def awaitNotes(n: Int): IO[Vector[Note]] =
      (acquisitions.waitUntil(_.sizeIs >= n) *> notes).soon
    def notes: IO[Vector[Note]] = acquisitions.get.map(_.map {
      case LeiosAcquisition.Eb(point, _, _, _) => Note.Body(point)
      case LeiosAcquisition.EbTxs(point)       => Note.Closure(point)
    })

    def awaitEvent(p: FetchEvent[P] => Boolean): IO[Unit] = events.waitUntil(_.exists(p)).soon
    def blockArrivals: IO[Vector[(P, EbPoint, ArrivalBytes)]] = events.get.map(_.collect {
      case FetchEvent.BlockArrived(from, point, bytes) => (from, point, bytes)
    })
    def txsArrivals: IO[Vector[(P, EbPoint, ArrivalBytes)]] = events.get.map(_.collect {
      case FetchEvent.TxsArrived(from, point, bytes) => (from, point, bytes)
    })
    def summaries: IO[Vector[(EbPoint, ClosureSummary)]] = events.get.map(_.collect {
      case FetchEvent.ClosureCompleted(point, summary) => (point, summary)
    })
    def pending: IO[Set[Work[EbPoint]]] = facts.facts.map(_.pending.keySet.toSet)
    def progress(point: EbPoint): IO[Option[EbProgress]] =
      outstanding.read.map(_.ebState.get(point).map(_.progress))
    def lookup(raw: Bytes): IO[Option[LeiosTxCache.State]] =
      cache.lookup.map(_(LeiosEb.hashTx(raw)))

    def assertNoJobLeft(point: EbPoint)(using Location): IO[Unit] =
      progress(point).map(assertEquals(_, Some(EbProgress.BodyAcquired(LeiosJobPool.empty))))

    /** `assertRetired`: no fetch, coverage or claim is left, and the cache points nowhere. */
    def assertRetired(block: Block)(using Location): IO[Unit] =
      for
        _ <- assertNoJobLeft(block.point)
        covered <- outstanding.read.map(_.coverage.keySet.toSet)
        claims <- pending
        located <- cache.insertBody(block.point, block.eb)
      yield
        assertEquals(covered, Set.empty[EbPoint])
        assertEquals(claims, Set.empty[Work[EbPoint]])
        assertEquals(located._2.keySet.toSet, Set.empty[Int])

  type Context = ContextOf[Int]

  /** What an acquisition says, comparably (`Acquired`). */
  enum Note derives CanEqual:
    case Body(point: EbPoint)
    case Closure(point: EbPoint)

  def configOf(settings: FetchSettings): FetchConfig = FetchConfig
    .from(FetchConfig.MaxIngressBytes, settings)
    .fold(e => fail(s"settings refused: $e"), identity)

  lazy val config: FetchConfig = configOf(FetchSettings.default)

  /** `newContextOver`: fresh facts and state over `store`, fetching the endorser block at `block`.
    */
  def context(store: LeiosStore[IO], block: Block = fixture): IO[Context] =
    contextOf(store, Vector(block.point), identity)

  /** [[context]] with peers told apart by a `P`, fetching the endorser blocks at `points`; the
    * short-lived peers that send bodies are those `anonymous` gives.
    */
  def contextOf[P: Order](
      store: LeiosStore[IO],
      points: Vector[EbPoint],
      anonymous: Int => P,
      capacities: WorkCapacities = WorkCapacities.default,
      settings: FetchSettings = FetchSettings.default
  ): IO[ContextOf[P]] =
    for
      facts <- Handle
        .allow[InvalidFetchSettings](
          FetchFacts.create[IO, P, LeiosAnnouncementToFocus, ForgedLeiosEb, Fault](
            settings,
            capacities,
            faults
          )
        )
        .rescue(e => IO.raiseError(new AssertionError(s"settings refused: $e")))
      outstanding <- MVar.of[IO, FetchOutstanding[P]](
        points.foldLeft(FetchOutstanding.empty[P](StdGen.mk(0), slot(0)))(announced(_, _))
      )
      cache <- LeiosTxCache.create[IO]
      acquisitions <- SignallingRef[IO].of(Vector.empty[LeiosAcquisition])
      events <- SignallingRef[IO].of(Vector.empty[FetchEvent[P]])
      sessions <- IO.ref(0)
    yield ContextOf(
      facts,
      outstanding,
      cache,
      store,
      acquisitions,
      events,
      sessions,
      anonymous,
      configOf(settings)
    )

  def announced[P](o: FetchOutstanding[P], point: EbPoint): FetchOutstanding[P] =
    o.recordReferencedPoint(point, None)
      .focusElectionIfUnfocused(ElId(point.slot, electee), point.hash)

  def caught(
      action: Raise[IO, LeiosFetchFault] ?=> IO[Unit]
  ): IO[Either[LeiosFetchFault, Unit]] =
    Handle
      .allow[LeiosFetchFault](action.map(_.asRight[LeiosFetchFault]))
      .rescue(fault => IO.pure(fault.asLeft[Unit]))

  def needed[A](action: Raise[IO, RuntimeError] ?=> IO[A]): IO[A] =
    Handle
      .allow[RuntimeError](action.map(_.asRight[RuntimeError]))
      .rescue(e => IO.pure(e.asLeft[A]))
      .flatMap(
        _.fold(e => IO.raiseError(new AssertionError(s"runtime fault: $e")), IO.pure)
      )

  def word32(size: BytesSize): Word32 = Word32.wrap(size.toLong)
