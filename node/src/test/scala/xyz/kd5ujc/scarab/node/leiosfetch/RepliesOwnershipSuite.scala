// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

import cats.data.NonEmptyVector
import cats.effect.{IO, Poll}
import cats.mtl.Raise
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import scala.collection.immutable.SortedSet
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.{LeiosAcquisition, LeiosJobPool, OfferedHalves, PeerOffer}
import xyz.kd5ujc.scarab.consensus.leios.fetch.{
  Acceptance,
  ArrivalBytes,
  AttemptKey,
  ClientRef,
  EbProgress,
  FetchDecision,
  FetchRequest,
  FetchRuntime,
  FetchTransactions,
  MonotonicTime,
  PendingClaim,
  PendingOwner,
  RttObservation,
  RuntimeError,
  RuntimeState,
  Work
}
import xyz.kd5ujc.scarab.network.{FailsOnUncaught, Settled}
import xyz.kd5ujc.scarab.protocol.{EbPoint, LeiosFetchFault, LeiosTxHash}
import xyz.kd5ujc.scarab.storage.{
  BodyWriteReceipt,
  LeiosEb,
  LeiosPromise,
  LeiosStoreError,
  LeiosSubmission,
  LeiosWrite,
  TxWriteReceipt,
  UnexpectedLeiosStore
}

import LocalReuse.LocalSource
import RepliesFixture.*

/** Beyond the reference's cases of the reply handlers: the claims of a real request through them
  * ([[ReplyOwnership.of]]), and where a claim or a job goes when the writer refuses, waits or finds
  * a fault, or when the point goes while its body is prepared. Everything runs on a simulated
  * runtime, over a writer each case answers for.
  */
class RepliesOwnershipSuite extends FailsOnUncaught:
  import RepliesOwnershipSuite.*

  private val point = fixture.point
  private val body: Work[EbPoint] = Work.Body(point)

  private def simulated(name: String)(scenario: IO[Unit] ?=> IO[Unit])(using munit.Location): Unit =
    test(name)(Settled(settle => scenario(using settle)))

  /** Every other fiber has done all it can. */
  private def settled(using settle: IO[Unit]): IO[Unit] = settle

  /** The fixture's body acquired with nothing at hand, then `next` with the request for its
    * transactions that the decision makes of `peer` 's offer.
    */
  private def requested(ctx: Context)(
      next: (FetchRequest.Transactions, ReplyOwnership[Int]) => IO[Unit]
  )(using IO[Unit]): IO[Unit] =
    ctx.receive(peer, fixture) *> settled *> needed(
      ctx
        .client(peer)
        .use(client =>
          assigned(ctx, peer, MonotonicTime.of(Duration.Zero)) *> ctx.facts
            .takeRequest(client)
            .flatMap {
              case Some((key, request: FetchRequest.Transactions)) =>
                picked(ctx).map(assertEquals(_, (true, Vector(1)))) *>
                  next(request, ReplyOwnership.of(ctx.facts.runtime, key, request))
              case other => IO(fail(s"no request for the transactions: $other"))
            }
        )
    )

  /** One pass of the decision at `at`, `from` offering the closure. */
  private def assigned(ctx: Context, from: Int, at: MonotonicTime): IO[Unit] =
    val transactions = new FetchTransactions[IO, FetchFacts.RoundTrips, Int]:
      def atomically[A](transaction: Step[A]): IO[A] = ctx.facts.atomically(transaction)
      def withRoundTrips[A](
          transaction: (
              FetchFacts.RoundTrips => Option[RttObservation]
          ) => FetchRuntime.Transact[FetchFacts.RoundTrips, Int, A]
      ): IO[A] = needed(ctx.facts.withRoundTrips(transaction))
    ctx.outstanding.evalUpdate(
      FetchDecision[FetchFacts.RoundTrips, Int]
        .assignRequests[IO, Unit](
          transactions,
          at,
          _ => Right(unbounded),
          None,
          Map.empty,
          Map(from -> Map(point -> PeerOffer(Some(unbounded), OfferedHalves.Closure))),
          _
        )
        .map(_._1)
    )

  /** Whether any peer has jobs in flight, and how many requests each job left has. */
  private def picked(ctx: Context): IO[(Boolean, Vector[Int])] =
    ctx.outstanding.read.map(o =>
      (
        o.requestedJobs.nonEmpty,
        o.ebState.get(point).map(_.progress).toVector.flatMap {
          case EbProgress.BodyAcquired(pool) => pool.jobs.values.toVector.map(_.multiplicity)
          case EbProgress.NoBody | EbProgress.ReceivingFromForge(_) => Vector.empty
        }
      )
    )

  /** The writer has accepted what this request's answer submitted. */
  private def claimOf(hedge: Hedge): Map[Work[EbPoint], PendingClaim[Int]] =
    Map(
      RuntimeState.workOf(hedge.request) ->
        PendingClaim(PendingOwner.Network(hedge.key), Acceptance.Accepted)
    )

  private def answered(
      ctx: Context,
      hedge: Hedge,
      txs: Vector[Bytes]
  ): IO[Either[LeiosFetchFault, Unit]] =
    ctx.transactions(hedge.from, hedge.request, txs, hedge.ownership)

  private val givenBack = (false, Vector(0))

  private def admitted(
      ctx: Context,
      client: xyz.kd5ujc.scarab.consensus.leios.fetch.ClientRef[Int],
      request: FetchRequest
  ): IO[AttemptKey[Int]] =
    needed(ctx.facts.enqueue(client, MonotonicTime.of(Duration.Zero), request))
      .flatMap(
        _.fold(r => IO.raiseError(new AssertionError(s"admission rejected: $r")), IO.pure)
      )

  simulated("a body's claim is the request's until admission, then local until its write settled")(
    for
      gate <- hold
      ctx <- context(Writer(bodies = gate.pass))
      _ <- ctx.live(
        needed(
          ctx
            .client(peer)
            .use(client =>
              for
                key <- admitted(ctx, client, fixture.request())
                ownership = ReplyOwnership.of(ctx.facts.runtime, key, fixture.request())
                sent <- caught(
                  ctx.replies.block(ownership, peer, fixture.request(), fixture.eb.encoded)
                )
                _ = assertEquals(sent, Right(()))
                _ <- gate.awaitHeld(1)
                held <- ctx.pending
              yield assertEquals(held, Set(body))
            )
        ) *> ctx.pending.map(assertEquals(_, Set(body))) *> gate.release
      )
      after <- ctx.pending
    yield assertEquals(after, Set.empty[Work[EbPoint]])
  )

  simulated("a body whose point goes while its transactions are looked for is not written")(
    for
      asked <- IO.deferred[Unit]
      answer <- IO.deferred[Unit]
      source = LocalSource[IO, Bytes](
        _ => asked.complete(()) *> answer.get.as((Map.empty, None)),
        raw => IO.pure(raw.some)
      )
      ctx <- context(new UnexpectedLeiosStore("wrote a body nobody wants"))
        .map(_.copy(reuse = LocalReuse.of(source)))
      _ <- ctx.live(
        ctx.receive(peer, fixture) *> asked.get *>
          ctx.outstanding.update(_.prunedToImmTip(slot(6))) *> answer.complete(())
      )
      arrivals <- ctx.blockArrivals
      claims <- ctx.pending
      retained <- ctx.cache.classifyTxs(point, fixture.refs)
    yield
      assertEquals(arrivals, Vector((peer, point, ArrivalBytes.evicted(fixture.size))))
      assertEquals(claims, Set.empty[Work[EbPoint]])
      assertEquals(retained, ArrivalBytes.evicted(fixture.closure))
  )

  simulated("a body refused for its queue is no fault of the peer's, whatever size it offered")(
    for
      ctx <- context(Writer())
      // the workers' scope alone fails: the queue is closed, the fetch is not
      failed <- OwnershipSuite
        .caught[Fault, Unit](
          ctx.facts.withBodyWorkers(IO.raiseError[Unit](OwnershipSuite.Startup))
        )
        .attempt
      _ = assertEquals(failed, Left(OwnershipSuite.Startup))
      sent <- ctx.body(
        peer,
        fixture.request(fixture.size + fixture.size),
        fixture.eb.encoded
      )
      claims <- ctx.pending
      arrivals <- ctx.blockArrivals
    yield
      assertEquals(sent, Right(()))
      assertEquals(claims, Set.empty[Work[EbPoint]])
      assertEquals(arrivals, Vector((peer, point, ArrivalBytes.evicted(fixture.size))))
  )

  /** The fixture's body acquired, and two peers each with a request of its own for its
    * transactions, as the decision hedges: the second is admitted once the first's reply is
    * overdue.
    */
  private def hedged(ctx: Context)(
      next: (Hedge, Hedge) => IO[Unit]
  )(using IO[Unit]): IO[Unit] =
    val sent = MonotonicTime.of(Duration.Zero)
    ctx.receive(peer, fixture) *> settled *> needed(
      (ctx.client(peer), ctx.client(otherPeer)).tupled.use((first, second) =>
        for
          _ <- assigned(ctx, peer, sent)
          mine <- taken(ctx, first, peer)
          committed <- ctx.facts.commitRequest(first, mine.key)
          _ = assert(committed)
          _ <- ctx.facts.observeSend(first, sent)
          overdue <- ctx.facts.nextDeadline.map(_.getOrElse(fail("no deadline")))
          _ <- ctx.facts.expireHeads(overdue, _ => true)
          _ <- assigned(ctx, otherPeer, overdue)
          theirs <- taken(ctx, second, otherPeer)
          _ <- next(mine, theirs)
        yield ()
      )
    )

  private def taken(
      ctx: Context,
      client: ClientRef[Int],
      from: Int
  )(using Raise[IO, RuntimeError]): IO[Hedge] =
    ctx.facts.takeRequest(client).map {
      case Some((key, request: FetchRequest.Transactions)) =>
        Hedge(from, key, request, ReplyOwnership.of(ctx.facts.runtime, key, request))
      case other => fail(s"no request for the transactions: $other")
    }

  simulated("of two hedges one submits; its claim is accepted with the write, then its receipt's")(
    for
      gate <- hold
      writes <- IO.ref(0)
      ctx <- context(
        Writer(txs =
          writes.update(_ + 1) *> gate.pass.as(TxWriteReceipt.BodyPresent(both, SortedSet.empty))
        )
      )
      _ <- ctx.live(
        hedged(ctx)((winner, loser) =>
          for
            leased <- ctx.facts.facts.map(_.ledger.leases.keySet.toSet)
            _ = assertEquals(leased, Set(winner.key, loser.key))
            _ <- answered(ctx, winner, fixture.txs).map(assertEquals(_, Right(())))
            _ <- gate.awaitHeld(1)
            accepted <- ctx.facts.facts
            _ = assertEquals(accepted.pending.toMap, claimOf(winner))
            _ = assertEquals(accepted.ledger.leases.keySet.toSet, Set(loser.key))
            // the receipt's to complete or give back, not the handler's
            jobs <- picked(ctx)
            _ = assertEquals(jobs, (true, Vector(2)))
            _ <- answered(ctx, loser, fixture.txs).map(assertEquals(_, Right(())))
            _ <- settled
            offered <- writes.get
            _ = assertEquals(offered, 1)
            after <- ctx.facts.facts
            _ = assertEquals(after.pending.toMap, claimOf(winner))
            arrivals <- ctx.txsArrivals
          yield assertEquals(
            arrivals,
            Vector(
              (peer, point, ArrivalBytes.good(fixture.closure)),
              (otherPeer, point, ArrivalBytes.extra(fixture.closure))
            )
          )
        ) *> gate.release
      )
      claims <- ctx.pending
      _ <- ctx.assertNoJobLeft(point)
      jobs <- picked(ctx)
    yield
      assertEquals(claims, Set.empty[Work[EbPoint]])
      assertEquals(jobs, (false, Vector.empty))
  )

  // The reference's `readMVar` waits for the settlement that holds the state (Client/Replies.hs
  // 1023 and 1135-1161 at ee9649b0), so the second answer finds no pending job and is not hashed.
  simulated("an answer that comes as another settles the job is extra, whatever it commits to")(
    for
      telling <- hold
      ctx <- context(
        Writer(txs = IO.pure(TxWriteReceipt.BodyPresent(both, SortedSet.empty)))
      ).map(
        _.copy(emitting =
          acquired => telling.pass.whenA(acquired.contains(LeiosAcquisition.EbTxs(point)))
        )
      )
      others = Vector(ascii("xx zero"), ascii("xx one"))
      _ <- ctx.live(
        hedged(ctx)((first, second) =>
          for
            _ <- answered(ctx, first, fixture.txs).map(assertEquals(_, Right(())))
            _ <- telling.awaitHeld(1)
            late <- answered(ctx, second, others).start
            _ <- settled
            _ <- telling.release
            sent <- late.joinWithNever
          yield assertEquals(sent, Right(()))
        )
      )
      arrivals <- ctx.txsArrivals
    yield assertEquals(
      arrivals,
      Vector(
        (peer, point, ArrivalBytes.good(fixture.closure)),
        (otherPeer, point, ArrivalBytes.extra(fixture.closure))
      )
    )
  )

  simulated("a store that refuses transactions fails the node, not the peer, and the claim goes")(
    for
      ctx <- context(Writer(refused = Some(refusal)))
      sent <- IO.deferred[Either[LeiosFetchFault, Unit]]
      claims <- IO.deferred[Set[Work[EbPoint]]]
      ended <- ctx.running(
        requested(ctx)((request, ownership) =>
          IO.uncancelable(_ =>
            ctx.transactions(peer, request, fixture.txs, ownership).flatMap(sent.complete) *>
              ctx.pending.flatMap(claims.complete)
          ).void
        ) *> IO.never[Unit]
      )
      answer <- sent.get
      left <- claims.get
      jobs <- picked(ctx)
    yield
      assertEquals(ended, Left(Fault.Storage(refusal)))
      assertEquals(answer, Right(()))
      assertEquals(left, Set.empty[Work[EbPoint]])
      assertEquals(jobs, givenBack)
  )

  simulated("a handler stopped while the writer's queue is full gives its jobs and claim back")(
    for
      gate <- hold
      ctx <- context(Writer(room = Some(gate.pass)))
      _ <- ctx.live(
        requested(ctx)((request, ownership) =>
          for
            handler <- ctx.transactions(peer, request, fixture.txs, ownership).start
            _ <- gate.awaitHeld(1)
            waiting <- ctx.pending
            _ = assertEquals(waiting.size, 1)
            _ <- handler.cancel
            claims <- ctx.pending
            jobs <- picked(ctx)
          yield
            assertEquals(claims, Set.empty[Work[EbPoint]])
            assertEquals(jobs, givenBack)
        )
      )
      arrivals <- ctx.txsArrivals
    yield assertEquals(arrivals, Vector.empty)
  )

  // The commitments rule it out; the receipt's own finding is still the peer's fault.
  simulated("sizes the store refuses reach the client that sent them, and nothing is acquired")(
    for
      ctx <- context(
        Writer(txs = IO.pure(TxWriteReceipt.BodyPresent(SortedSet.empty, SortedSet(0, 1))))
      )
      late <- IO.ref(Vector.empty[LeiosFetchFault])
      _ <- ctx.live(
        requested(ctx)((request, ownership) =>
          ctx
            .transactions(peer, request, fixture.txs, ownership, f => late.update(_ :+ f))
            .map(assertEquals(_, Right(()))) *> settled
        )
      )
      faults <- late.get
      notes <- ctx.notes
      progress <- ctx.progress(point)
      claims <- ctx.pending
      covered <- ctx.outstanding.read.map(_.coverage.contains(point))
    yield
      assertEquals(
        faults,
        Vector(LeiosFetchFault.TxsWrongSize(point, NonEmptyVector.of(0, 1)))
      )
      assertEquals(notes, Vector(Note.Body(point)))
      assertEquals(progress, Some(EbProgress.BodyAcquired(LeiosJobPool.empty)))
      assertEquals(claims, Set.empty[Work[EbPoint]])
      assert(!covered)
  )

  simulated("a voting node is offered the confirmed transactions, and only those")(
    for
      offers <- IO.ref(Vector.empty[(EbPoint, Vector[(Int, LeiosTxHash, Bytes)])])
      ctx <- context(
        Writer(txs = IO.pure(TxWriteReceipt.BodyPresent(SortedSet(1), SortedSet.empty)))
      ).map(_.copy(prevalidate = Some((at, txs) => offers.update(_ :+ (at -> txs)))))
      _ <- ctx.live(
        requested(ctx)((request, ownership) =>
          ctx.transactions(peer, request, fixture.txs, ownership).void
        )
      )
      told <- offers.get
    yield assertEquals(
      told,
      Vector(point -> Vector((1, LeiosEb.hashTx(fixture.txs(1)), fixture.txs(1))))
    )
  )

  simulated("a closing node writes no forged endorser block, and says so")(
    for
      ctx <- context(new UnexpectedLeiosStore("nothing is written"), forgedBlock)
      _ <- ctx.live(IO.unit)
      submitted <- ctx.forge(forged)
    yield assertEquals(submitted.isEmpty, true)
  )

object RepliesOwnershipSuite:
  val both: SortedSet[Int] = SortedSet(0, 1)

  /** A peer's admitted request for the transactions, and what its handler does with its claims. */
  final case class Hedge(
      from: Int,
      key: AttemptKey[Int],
      request: FetchRequest.Transactions,
      ownership: ReplyOwnership[Int]
  )

  val refusal: LeiosStoreError = LeiosStoreError.ForgedWriteIncomplete(fixture.point, 2, 0)

  /** A writer each case answers for: how a body's write lands, with nothing held; what a write of
    * transactions gives; a refusal of every offer of transactions; and, where its queue is full,
    * what waits for room.
    */
  final class Writer(
      bodies: IO[Unit] = IO.unit,
      txs: IO[TxWriteReceipt] = IO.pure(TxWriteReceipt.BodyUnavailable),
      refused: Option[LeiosStoreError] = None,
      room: Option[IO[Unit]] = None
  ) extends UnexpectedLeiosStore("not a write"):
    private def promised[R](write: LeiosWrite[R]): LeiosPromise[IO, R] = write match
      case LeiosWrite.EbBody(_, _, _, _) =>
        LeiosPromise(bodies.as(BodyWriteReceipt.BodyPresent(SortedSet.empty).asRight))
      case LeiosWrite.Txs(_, _) => LeiosPromise(txs.map(_.asRight))

    override def submit[R](write: LeiosWrite[R], poll: Poll[IO])(using
        Raise[IO, LeiosStoreError]
    ): IO[LeiosPromise[IO, R]] = write match
      case LeiosWrite.EbBody(_, _, _, _) => IO.pure(promised(write))
      case LeiosWrite.Txs(_, _)          => poll(room.sequence_).as(promised(write))

    override def trySubmit[R](write: LeiosWrite[R])(using
        Raise[IO, LeiosStoreError]
    ): IO[LeiosSubmission[IO, R]] =
      refused.fold(
        IO.pure(
          room.fold[LeiosSubmission[IO, R]](LeiosSubmission.Accepted(promised(write)))(_ =>
            LeiosSubmission.Full()
          )
        )
      )(_.raise[IO, LeiosSubmission[IO, R]])
