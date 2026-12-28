// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

import cats.data.NonEmptyVector
import cats.effect.{IO, Poll}
import cats.mtl.{Handle, Raise}
import cats.syntax.all.*
import java.nio.charset.StandardCharsets.US_ASCII
import java.util.Base64
import scala.collection.immutable.SortedSet
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.{BytesSize, ElId, LeiosJobPool, OfferedHalves}
import xyz.kd5ujc.scarab.consensus.leios.fetch.{
  Acceptance,
  ArrivalBytes,
  AttemptKey,
  ClientRef,
  Expiry,
  FetchRequest,
  FetchSettings,
  MonotonicTime,
  PendingClaim,
  PendingOwner,
  RuntimeState,
  TxOffsets
}
import xyz.kd5ujc.scarab.network.{
  FailsOnUncaught,
  LeiosFetchJob,
  LeiosFetchPipelined,
  LeiosFetchRequestHandler,
  LeiosFetchServer,
  MuxChannel,
  NetworkError,
  Peers,
  Progress,
  ProtocolDeadline,
  Protocols,
  Settled
}
import xyz.kd5ujc.scarab.network.selection.FailureClass
import xyz.kd5ujc.scarab.node.{FailurePolicy, Fault as PeerFault, Peer}
import xyz.kd5ujc.scarab.protocol.{
  EbPoint,
  IncrementalDecoder,
  LeiosFetch,
  LeiosFetchFault,
  TxBitmaps
}
import xyz.kd5ujc.scarab.storage.{
  ForwardingLeiosStore,
  LeiosPromise,
  LeiosStore,
  LeiosStoreError,
  LeiosSubmission,
  LeiosWrite,
  TxWriteReceipt
}

import MemoryLeiosWriter.Write
import RepliesFixture.*

/** The node's LeiosFetch client over the wire: the cases of
  * `Test/Consensus/Leios/LeiosFetch/Wire.hs` (ouroboros-consensus ee9649b0) that run the client
  * against a server, and Scarab's own on how the client ends. All are in simulated time, over an
  * in-memory connection and a writer that keeps what it is given.
  */
class FetchClientSuite extends FailsOnUncaught:
  import FetchClientSuite.*

  private val point = fixture.point

  private def simulated(name: String)(scenario: IO[Unit] ?=> IO[Unit])(using munit.Location): Unit =
    test(name)(Settled(settle => scenario(using settle)))

  private def settled(using settle: IO[Unit]): IO[Unit] = settle

  // `testPipeline` (`Wire.hs:500-597` at ee9649b0)
  simulated("early body reply precedes send return; individual jobs pipeline")(
    for
      writer <- MemoryLeiosWriter.create()
      ctx <- contextOf[Int](
        writer,
        Vector(point),
        identity,
        settings = FetchSettings.default.copy(jobTarget = BytesSize.wrap(6))
      )
      firstSend <- IO.deferred[Unit]
      releaseTx <- IO.deferred[Unit]
      asked <- IO.ref(Vector.empty[Vector[Int]])
      sends <- IO.ref(0)
      serving = answering(
        fixture.eb.encoded,
        bitmaps =>
          asked
            .updateAndGet(_ :+ offsetsOf(bitmaps))
            .flatMap(all => releaseTx.get.whenA(all.size == 1))
      )
      slowToReturn = (channel: MuxChannel[IO]) =>
        new Peers.ForwardingChannel(channel):
          override def send(message: Bytes)(using Raise[IO, NetworkError]): IO[Unit] =
            super
              .send(message) *> sends.getAndUpdate(_ + 1).flatMap(n => firstSend.get.whenA(n == 0))
      _ <- ctx.live(
        wired(ctx, serving, channel = slowToReturn)(run =>
          for
            _ <- run.asks(fixture.request())
            _ <- settled
            notes <- ctx.notes
            before <- ctx.facts.facts
            _ <- firstSend.complete(()) *> settled
            _ <- closureOffered(ctx)
            _ <- settled
            // the server holds its answer to the first request, and the second was sent
            overlap <- (sends.get, asked.get).tupled
            _ <- releaseTx.complete(()) *> settled
            after <- ctx.facts.facts
            batches <- asked.get
            all <- ctx.notes
            _ <- run.stop
            ended <- run.ended
          yield
            assertEquals(notes, Vector(Note.Body(point)))
            assertEquals(before.attempts.size, 1)
            assertEquals(before.ledger.leases.isEmpty, true)
            assertEquals(overlap, (3, Vector(Vector(0))))
            assertEquals(batches, Vector(Vector(0), Vector(1)))
            assertEquals(all, Vector(Note.Body(point), Note.Closure(point)))
            assertEquals(after.attempts.isEmpty, true)
            assertEquals(after.pending.isEmpty, true)
            assertEquals(ended, Right(()))
        )
      )
    yield ()
  )

  // `testObsoleteAtDepth` (`Wire.hs:706-779` at ee9649b0)
  simulated("a winner makes a dequeued command obsolete during a full pipeline wait")(
    for
      writer <- MemoryLeiosWriter.create()
      other = fixture.at(6)
      ctx <- contextOf[Int](writer, Vector(point, other.point), identity)
      gate <- hold
      served <- IO.ref(Vector.empty[EbPoint])
      serving = new LeiosFetchRequestHandler[IO]:
        def block(at: EbPoint)(using Raise[IO, NetworkError]): IO[Bytes] =
          served.update(_ :+ at) *> gate.pass.as(fixture.eb.encoded)
        def blockTxs(at: EbPoint, bitmaps: TxBitmaps)(using
            Raise[IO, NetworkError]
        ): IO[Vector[Bytes]] =
          IO.raiseError(new AssertionError("asked for transactions"))
      _ <- ctx.live(
        wired(ctx, serving, LeiosFetchPipelined.Settings(depth = 1))(run =>
          for
            _ <- run.asks(fixture.request())
            obsolete <- run.asks(other.request())
            _ <- gate.awaitHeld(1) *> settled
            queued <- ctx.facts.facts.map(_.sessions.get(peer).map(_.queued.size))
            _ <- ctx.outstanding.update(_.acquireEbBody(other.point, LeiosJobPool.empty))
            _ <- gate.release *> settled
            state <- ctx.facts.facts
            _ <- run.stop
            ended <- run.ended
            asked <- served.get
          yield
            assertEquals(queued, Some(0), "the second has left the queue")
            assertEquals(state.attempts.contains(obsolete), false)
            assertEquals(state.ledger.leases.isEmpty, true)
            assertEquals(ended, Right(()))
            assertEquals(asked, Vector(point))
        )
      )
    yield ()
  )

  // `testClosing` (`Wire.hs:647-661` at ee9649b0)
  simulated("shutdown refunds an already-dequeued unsent command")(
    for
      ctx <- MemoryLeiosWriter.create().flatMap(context(_))
      _ <- needed(
        ctx
          .client(peer)
          .use(client =>
            for
              key <- asked(ctx, client, fixture.request())
              job <- refusing(ctx.fetching.next(client, _ => IO.unit))
              _ <- ctx.live(IO.unit)
              sent <- job match
                case Right(LeiosFetchJob.Block(_, actions, _)) =>
                  refusing(actions.beforeDispatch)
                case other => fail(s"not the body: $other")
              state <- ctx.facts.facts
            yield
              assertEquals(sent, false)
              assertEquals(state.ledger.leases.contains(key), false)
              assertEquals(state.attempts.isEmpty, true)
          )
      )
    yield ()
  )

  // `unpick` (`Client/Replies.hs:418-423,465` at ee9649b0)
  simulated("a request for transactions no longer wanted gives its jobs back unsent")(
    for
      ctx <- MemoryLeiosWriter.create().flatMap(context(_))
      _ <- ctx.live(
        needed(
          ctx
            .client(peer)
            .use(client =>
              for
                _ <- ctx.receive(otherPeer, fixture) *> settled
                _ <- closureOffered(ctx)
                before <- ctx.outstanding.read
                job <- refusing(ctx.fetching.next(client, _ => IO.unit))
                // a certificate moves the election's focus to another endorser block
                _ <- ctx.outstanding.update(
                  _.focusCertifiedEb(ElId(point.slot, electee), hashOf(ascii("another")))
                )
                sent <- job match
                  case Right(LeiosFetchJob.BlockTxs(_, _, actions, _)) =>
                    refusing(actions.beforeDispatch)
                  case other => fail(s"not the transactions: $other")
                after <- ctx.outstanding.read
                state <- ctx.facts.facts
              yield
                assertEquals(before.requestedJobs.keySet.toSet, Set(peer))
                assertEquals(sent, false)
                assertEquals(after.requestedJobs.isEmpty, true)
                assertEquals(state.ledger.leases.isEmpty, true)
            )
        )
      )
    yield ()
  )

  // `testBodyPoolClosure` (`Wire.hs:453-498` at ee9649b0)
  simulated("body-pool closure discards a reply and drains without a peer failure")(
    for
      ctx <- MemoryLeiosWriter.create().flatMap(context(_))
      _ <- OwnershipSuite
        .caught[Fault, Unit](ctx.facts.withBodyWorkers(IO.unit))
        .map(assertEquals(_, Right(())))
      _ <- ctx.receiving(
        wired(ctx, answering(fixture.eb.encoded))(run =>
          for
            _ <- run.asks(fixture.request()) *> settled
            arrivals <- ctx.blockArrivals
            _ <- run.stop
            ended <- run.ended
            state <- ctx.facts.facts
            notes <- ctx.notes
          yield
            assertEquals(arrivals, Vector((peer, point, ArrivalBytes.evicted(fixture.size))))
            assertEquals(ended, Right(()))
            assertGone(state)
            assertEquals(state.pending.isEmpty, true)
            assertEquals(notes, Vector.empty[Note])
        )
      )
    yield ()
  )

  // `testPendingBody` (`Wire.hs:599-644` at ee9649b0)
  simulated("one accepted body owner suppresses competing delivery through disconnect")(
    for
      gate <- hold
      writer <- MemoryLeiosWriter.create(landing = _ => gate.pass)
      ctx <- context(writer)
      _ <- ctx.live(
        needed(
          (ctx.client(peer), ctx.client(otherPeer)).tupled.use((a, b) =>
            for
              keyA <- asked(ctx, a, fixture.request())
              _ <- ctx.facts.commitRequest(a, keyA).map(assertEquals(_, true))
              _ <- ctx.facts.observeSend(a, MonotonicTime.of(Duration.Zero))
              _ <- ctx.facts.expireHeads(MonotonicTime.of(10.seconds), _ => true)
              keyB <- asked(ctx, b, fixture.request())
              reply = (from: Int, key: AttemptKey[Int]) =>
                caught(
                  ctx.replies
                    .block(
                      ReplyOwnership.of(ctx.facts.runtime, key, fixture.request()),
                      from,
                      fixture.request(),
                      fixture.eb.encoded
                    )
                    .void
                ).map(assertEquals(_, Right(())))
              _ <- reply(peer, keyA) *> gate.awaitHeld(1)
              _ <- ctx.facts.closePeer(peer) *> ctx.facts.closePeer(peer)
              // B already physically owes a response, but cannot become another local writer
              // while A's accepted receipt owns this body.
              _ <- reply(otherPeer, keyB) *> settled
              pending <- ctx.pending
              _ <- gate.release *> ctx.awaitNotes(1) *> settled
              after <- ctx.pending
              writes <- writer.writes
            yield
              assertEquals(pending.size, 1)
              assertEquals(after.isEmpty, true)
              assertEquals(writes, Vector(Write.Body(point)))
          )
        )
      )
    yield ()
  )

  // `testSilentGuard` (`Wire.hs:665-704` at ee9649b0)
  test("silent source hits the original 60-second guard and releases its registration")(
    Settled.timed(_ =>
      for
        ctx <- MemoryLeiosWriter.create().flatMap(context(_))
        _ <- ctx.receiving(
          wired(ctx, silent)(run =>
            for
              _ <- run.asks(fixture.request())
              ended <- run.ended
              now <- IO.monotonic
              state <- ctx.facts.facts
            yield
              assert(timedOut(ended), clue(ended))
              assertEquals(now, 60.seconds)
              assertGone(state)
          )
        )
      yield ()
    )
  )

  // `decodePause` (`Wire.hs:830-897` at ee9649b0): the decoder here is a function that takes no
  // time, so its pause, of two seconds, comes just before it, once the channel told of the chunk.
  List(
    true -> "already received input cannot earn a stall while our decoder is paused",
    false -> "needing more input after decoding retains the original absolute deadline"
  ).foreach { (whole, name) =>
    test(name)(
      Settled.advanced((settle, advance) =>
        for
          ctx <- MemoryLeiosWriter.create().flatMap(context(_))
          chunk <- hold
          decoder <- hold
          _ <- ctx.live(
            wired(
              ctx,
              silent,
              channel = pausing(decoder, _),
              server = (theirs, _) => onceSending(whole, chunk)(theirs)
            )(run =>
              for
                key <- run.asks(fixture.request())
                fired = IO.monotonic.flatMap(now =>
                  ctx.facts.expireHeads(MonotonicTime.of(now), _ => true) *> ctx.facts.facts
                    .map(_.attempts.get(key).exists(_.clock.expiry == Expiry.Fired))
                )
                _ <- chunk.awaitHeld(1) *> advance(100.millis) *> chunk.release
                _ <- decoder.awaitHeld(1) *> advance(1.second)
                first <- fired
                _ <- advance(1.second) *> decoder.release *> settle *> advance(100.millis)
                second <- fired
                _ <- run.stop.whenA(whole)
                _ <- run.ended.map(assertEquals(_, Right(()))).whenA(whole)
              yield assertEquals((first, second), (false, !whole), name)
            )
          )
        yield ()
      )
    )
  }

  // `completeWire` (`NodeToNode/LeiosFetch.hs:158-212` at ee9649b0)
  test("a reply's receipt is the time its last byte was read, however long its handler takes")(
    Settled.advanced((settle, advance) =>
      for
        parked <- hold
        serving <- hold
        store <- MemoryLeiosWriter.create().map(FullForTxs(_, parked))
        ctx <- context(store)
        _ <- ctx.live(
          wired(ctx, answering(fixture.eb.encoded, _ => serving.pass))(_ =>
            for
              _ <- ctx.receive(otherPeer, fixture) *> ctx.awaitNotes(1)
              _ <- closureOffered(ctx) *> serving.awaitHeld(1) *> advance(300.millis)
              _ <- serving.release *> parked.awaitHeld(1) *> settle *> advance(5.seconds)
              receipts <- ctx.facts.facts.map(_.attempts.values.toVector.map(_.clock.receipt))
              _ <- parked.release *> ctx.awaitNotes(2)
            yield assertEquals(receipts, Vector(Some(MonotonicTime.of(300.millis))))
          )
        )
      yield ()
    )
  )

  // `propReceiptRemoval` (`Wire.hs:783-820` at ee9649b0)
  test("accepted ownership survives removal and stale settlement, across interleavings")(
    (1 to 40).toList.traverse_(seed =>
      Settled.seeded(Base64.getEncoder.encodeToString(s"$seed".getBytes(US_ASCII)))(_ =>
        MemoryLeiosWriter.create().flatMap(context(_)).flatMap { ctx =>
          val at = MonotonicTime.of(Duration.Zero)
          val work = RuntimeState.workOf(fixture.request())
          needed(
            ctx
              .client(peer)
              .use(original =>
                for
                  old <- asked(ctx, original, fixture.request())
                  _ <- ctx.facts.commitRequest(original, old).map(assertEquals(_, true))
                  _ <- ctx.facts.observeSend(original, at)
                  _ <- ctx.facts.installReceiver(original, old)
                  _ <- ctx.facts.completeWire(original, old, at)
                  claimed <- ctx.facts.claimUseful(old)
                  _ <- (ctx.facts.acceptReply(old, work), ctx.facts.closePeer(peer)).parTupled
                  _ <- ctx
                    .client(peer)
                    .use(replacement =>
                      for
                        blocked <- ctx.facts.enqueue(replacement, at, fixture.request())
                        _ <- ctx.facts.settleReceipt(old, work)
                        fresh <- asked(ctx, replacement, fixture.request())
                        following <- ctx.facts.claimUseful(fresh)
                        // an old receipt again, now that the replacement owns the same work
                        _ <- ctx.facts.settleReceipt(old, work)
                        state <- ctx.facts.facts
                      yield
                        assertEquals(claimed, true)
                        assertEquals(blocked.isLeft, true)
                        assertNotEquals(old, fresh)
                        assertEquals(following, true)
                        assertEquals(
                          state.pending.get(work),
                          Some(PendingClaim(PendingOwner.Network(fresh), Acceptance.Submitting))
                        )
                    )
                yield ()
              )
          )
        }
      )
    )
  )

  // The reference's abort stops the thread that submits, which is its client's
  // (`ReceiptTasks.hs:160-174` at ee9649b0).
  simulated("a client whose reply the failing node stopped ends, and asks for nothing more")(
    for
      parked <- hold
      started <- IO.deferred[Unit]
      failing <- IO.deferred[Unit]
      store <- MemoryLeiosWriter.create().map(FullForTxs(_, parked))
      ctx <- context(store)
      failed <- ctx
        .running(started.complete(()) *> failing.get *> IO.raiseError[Unit](OwnershipSuite.Startup))
        .attempt
        .start
      _ <- wired(ctx, answering(fixture.eb.encoded))(run =>
        for
          _ <- started.get *> ctx.receive(otherPeer, fixture) *> settled
          _ <- closureOffered(ctx) *> parked.awaitHeld(1)
          _ <- failing.complete(())
          ended <- run.ended
          state <- ctx.facts.facts
        yield
          assertEquals(ended, Left(NetworkError.BearerClosed(NetworkError.Closure.Aborted)))
          assertGone(state)
      )
      _ <- failed.joinWithNever.map(assertEquals(_, Left(OwnershipSuite.Startup)))
    yield ()
  )

  // `takeRequest` throws `ClientClosed` (`Runtime.hs:372-379` at ee9649b0), which no rethrow policy
  // names, so that the peer is tried again after a delay. What unregistered the peer, a fault of
  // another of its clients, must stay the connection's fault.
  simulated("a client whose peer is unregistered ends as one cut short, with no fault of its own")(
    for
      ctx <- MemoryLeiosWriter.create().flatMap(context(_))
      _ <- ctx.live(
        wired(ctx, silent)(run =>
          (settled *> ctx.facts.closePeer(peer) *> run.ended).map {
            case Left(ended) =>
              assertEquals(ended, NetworkError.BearerClosed(NetworkError.Closure.Aborted))
              Peer.networkFault(ended) match
                case PeerFault.Failed(error) =>
                  assertEquals(FailurePolicy.classify(error), FailureClass.Transient)
                case PeerFault.Defect(cause) => fail(s"a defect: $cause")
            case Right(()) => fail("the client ended by itself")
          }
        )
      )
    yield ()
  )

  // `Client/Replies.hs:1079` at ee9649b0: `throwTo owner`, the thread of the client that sent them
  List(true -> "ends the client that sent it", false -> "harms no one once that client ended")
    .foreach { (runs, what) =>
      simulated(s"a fault only the store's receipt shows $what")(
        for
          gate <- hold
          store <- MemoryLeiosWriter.create().map(wrongSizes(_, gate))
          ctx <- context(store)
          _ <- ctx.live(
            wired(ctx, answering(fixture.eb.encoded))(run =>
              for
                _ <- ctx.receive(otherPeer, fixture) *> settled
                _ <- closureOffered(ctx) *> gate.awaitHeld(1) *> settled
                before <- ctx.facts.facts
                _ <- if runs then gate.release else run.stop
                ended <- run.ended
                _ <- gate.release *> settled
                state <- ctx.facts.facts
              yield
                assertEquals(before.sessions.contains(peer), true)
                assertEquals(
                  ended,
                  if runs then
                    Left(
                      NetworkError.LeiosFetchInvalidReply(
                        LeiosFetchFault.TxsWrongSize(point, NonEmptyVector.of(0, 1))
                      )
                    )
                  else Right(())
                )
                assertGone(state)
                assertEquals(state.pending.isEmpty, true)
            )
          )
        yield ()
      )
    }

  simulated("a reply the client refuses ends it with the peer's fault and leaves nothing of it")(
    for
      ctx <- MemoryLeiosWriter.create().flatMap(context(_))
      wrong = blockOf(5, ascii("another"))
      _ <- ctx.live(
        wired(ctx, answering(wrong.eb.encoded))(run =>
          for
            _ <- run.asks(fixture.request())
            ended <- run.ended
            state <- ctx.facts.facts
          yield
            assertEquals(
              ended,
              Left(
                NetworkError.LeiosFetchInvalidReply(
                  LeiosFetchFault.BodyHashMismatch(point, wrong.point.hash)
                )
              )
            )
            assertGone(state)
        )
      )
    yield ()
  )

object FetchClientSuite:
  type Net = Raise[IO, NetworkError]

  def asked(ctx: Context, client: ClientRef[Int], request: FetchRequest): IO[AttemptKey[Int]] =
    IO.monotonic
      .flatMap(now => needed(ctx.facts.enqueue(client, MonotonicTime.of(now), request)))
      .flatMap(
        _.fold(r => IO.raiseError(new AssertionError(s"admission rejected: $r")), IO.pure)
      )

  /** The decision once [[peer]] offers the fixture's transactions. */
  def closureOffered(ctx: Context): IO[Unit] =
    IO.monotonic.flatMap(now =>
      ctx.assign(peer, fixture.point, OfferedHalves.Closure, MonotonicTime.of(now))
    )

  /** Nothing is left of the session of [[peer]], nor of any request. */
  def assertGone(state: RuntimeState[FetchFacts.RoundTrips, Int])(using munit.Location): Unit =
    munit.Assertions.assertEquals(state.sessions.contains(peer), false)
    munit.Assertions.assertEquals(state.ledger.leases.isEmpty, true)
    munit.Assertions.assertEquals(state.attempts.isEmpty, true)

  def refusing[A](body: Handle[IO, NetworkError] ?=> IO[A]): IO[A] =
    Peers.typed(body).flatMap(_.fold(e => IO.raiseError(new AssertionError(e.toString)), IO.pure))

  def timedOut(ended: Either[NetworkError, Unit]): Boolean = ended match
    case Left(NetworkError.Timeout(Protocols.LeiosFetch, _)) => true
    case _                                                   => false

  def offsetsOf(bitmaps: TxBitmaps): Vector[Int] =
    TxOffsets.bitmapOffsets(
      bitmaps.windows.map((window, mask) => (window.toInt, mask.toBigInt.toLong))
    )

  /** A server that answers with this body and the fixture's transactions, once `asked` returns. */
  def answering(
      body: Bytes,
      asked: TxBitmaps => IO[Unit] = _ => IO.unit
  ): LeiosFetchRequestHandler[IO] = new LeiosFetchRequestHandler[IO]:
    def block(at: EbPoint)(using Net): IO[Bytes] = IO.pure(body)
    def blockTxs(at: EbPoint, bitmaps: TxBitmaps)(using Net): IO[Vector[Bytes]] =
      asked(bitmaps).as(offsetsOf(bitmaps).map(fixture.txs))

  /** A server that never answers. */
  val silent: LeiosFetchRequestHandler[IO] = new LeiosFetchRequestHandler[IO]:
    def block(at: EbPoint)(using Net): IO[Bytes] = IO.never
    def blockTxs(at: EbPoint, bitmaps: TxBitmaps)(using Net): IO[Vector[Bytes]] = IO.never

  /** A run of the client of [[peer]]. */
  final class Run(ctx: Context, client: ClientRef[Int], result: IO[Either[NetworkError, Unit]]):
    def asks(request: FetchRequest): IO[AttemptKey[Int]] = asked(ctx, client, request)
    def stop: IO[Unit] = ctx.facts.stop(client)
    def ended: IO[Either[NetworkError, Unit]] = result

  /** `test` beside the client of [[peer]] and a `server` that answers with `serving`. */
  def wired[A](
      ctx: Context,
      serving: LeiosFetchRequestHandler[IO],
      settings: LeiosFetchPipelined.Settings = LeiosFetchPipelined.Settings(),
      channel: MuxChannel[IO] => MuxChannel[IO] = identity,
      server: (MuxChannel[IO], LeiosFetchRequestHandler[IO]) => Net ?=> IO[Unit] =
        LeiosFetchServer.run(_, _)
  )(test: Run => IO[A]): IO[A] =
    refusing(
      Peers
        .linked(protocols = Set(Protocols.LeiosFetch))
        .use((c, s) =>
          (c.channel(Protocols.LeiosFetch), s.channel(Protocols.LeiosFetch)).flatMapN(
            (mine, theirs) =>
              needed(
                ctx
                  .client(peer)
                  .use(client =>
                    IO.deferred[Either[NetworkError, Unit]]
                      .flatMap(result =>
                        (
                          Peers.typed(server(theirs, serving)).background,
                          Peers
                            .typed(ctx.fetching.run(client, channel(mine), settings))
                            .flatMap(result.complete)
                            .background
                        ).tupled.surround(test(Run(ctx, client, result.get)))
                      )
                  )
              )
          )
        )
    )

  /** The client's channel, which stops after each chunk it told the client of until `decoder` lets
    * it go on: a decoder that takes its time. What the client is told, and when, stays the
    * channel's own.
    */
  def pausing(decoder: Hold, underlying: MuxChannel[IO]): MuxChannel[IO] =
    new Peers.ForwardingChannel(underlying):
      override def recvObserved[A](
          limit: Progress.MessageLimit,
          observer: Progress.Observer[IO],
          acquire: IO[Progress.ReceiveScope[IO]],
          deadline: ProtocolDeadline,
          state: String
      )(decoding: IncrementalDecoder[A])(using Handle[IO, NetworkError]): IO[A] =
        super.recvObserved(
          limit,
          observer,
          acquire.map(scope => scope.copy(receivedChunk = scope.receivedChunk *> decoder.pass)),
          deadline,
          state
        )(decoding)

  /** A peer that sends the fixture's body once `chunk` lets it, whole or its first two bytes, and
    * nothing else.
    */
  def onceSending(whole: Boolean, chunk: Hold)(channel: MuxChannel[IO])(using Net): IO[Unit] =
    LeiosFetch
      .encode(LeiosFetch.Message.Block(fixture.eb.encoded))
      .fold(
        e => IO.raiseError(new AssertionError(e.toString)),
        reply => chunk.pass *> channel.send(if whole then reply else reply.take(2)) *> IO.never
      )

  /** `store`, whose queue is full for transactions: what waits for room waits at `parked`. */
  final class FullForTxs(store: LeiosStore[IO], parked: Hold) extends ForwardingLeiosStore(store):
    override def submit[R](write: LeiosWrite[R], poll: Poll[IO])(using
        Raise[IO, LeiosStoreError]
    ): IO[LeiosPromise[IO, R]] = write match
      case LeiosWrite.Txs(_, _) | LeiosWrite.TxsLanded(_, _) =>
        poll(parked.pass) *> super.submit(write, poll)
      case LeiosWrite.EbBody(_, _, _, _) | LeiosWrite.EbBodyOffsets(_, _, _, _) =>
        super.submit(write, poll)
    override def trySubmit[R](write: LeiosWrite[R])(using
        Raise[IO, LeiosStoreError]
    ): IO[LeiosSubmission[IO, R]] = write match
      case LeiosWrite.Txs(_, _) | LeiosWrite.TxsLanded(_, _) => IO.pure(LeiosSubmission.Full())
      case LeiosWrite.EbBody(_, _, _, _) | LeiosWrite.EbBodyOffsets(_, _, _, _) =>
        super.trySubmit(write)

  /** `store`, which finds both transactions of the fixture of another size once `gate` lets the
    * write land.
    */
  def wrongSizes(store: LeiosStore[IO], gate: Hold): LeiosStore[IO] =
    landing(store)(
      [R] =>
        (write: LeiosWrite[R], land: IO[R]) =>
          write match
            case LeiosWrite.EbBody(_, _, _, _) | LeiosWrite.EbBodyOffsets(_, _, _, _) => land
            case LeiosWrite.TxsLanded(_, _)                                           => land
            case LeiosWrite.Txs(_, _) =>
              gate.pass.as(TxWriteReceipt.BodyPresent(SortedSet.empty, SortedSet(0, 1)))
    )
