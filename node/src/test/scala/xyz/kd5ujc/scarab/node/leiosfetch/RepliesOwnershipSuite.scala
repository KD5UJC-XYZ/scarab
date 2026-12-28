// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

import cats.data.NonEmptyVector
import cats.effect.{IO, Poll, Ref}
import cats.mtl.Raise
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import scala.collection.immutable.SortedSet
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.{LeiosAcquisition, LeiosJobPool, OfferedHalves}
import xyz.kd5ujc.scarab.consensus.leios.fetch.{
  Acceptance,
  ArrivalBytes,
  AttemptKey,
  ClientRef,
  EbProgress,
  FetchEvent,
  FetchRequest,
  MonotonicTime,
  PendingClaim,
  PendingOwner,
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
    ctx.assign(from, point, OfferedHalves.Closure, at)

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

  /** A request sent (`dispatchTx`, `Wire.hs:199-205` at ee9649b0). */
  private def dispatched(ctx: Context, hedge: Hedge): IO[Unit] =
    ctx.facts.commitRequest(hedge.client, hedge.key).map(assertEquals(_, true)) *>
      ctx.facts.observeSend(hedge.client, later)

  /** The answer to a request sent, off the wire and handled (`deliverTx`, `Wire.hs:207-216` at
    * ee9649b0).
    */
  private def delivered(
      ctx: Context,
      hedge: Hedge,
      txs: Vector[Bytes]
  ): IO[Either[LeiosFetchFault, Unit]] =
    needed(ctx.facts.installReceiver(hedge.client, hedge.key)) *>
      ctx.facts.completeWire(hedge.client, hedge.key, later) *>
      answered(ctx, hedge, txs).guarantee(
        ctx.facts
          .finishHandler(hedge.client, hedge.key, RuntimeState.workOf(hedge.request), later)
      )

  private val later = MonotonicTime.of(20.seconds)

  /** `takeReady`: takes the signal if it is given, with no timer. */
  private def takeReady(ctx: Context): IO[Boolean] =
    ctx.facts.readiness
      .waitForWakeup(Some(MonotonicTime.of(Duration.Zero)))
      .map(_ == Readiness.WakeReason.Signalled)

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
                  ctx.replies.block(ownership, peer, fixture.request(), fixture.eb.encoded).void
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
        Hedge(from, client, key, request, ReplyOwnership.of(ctx.facts.runtime, key, request))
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

  /** A writer that takes the first write of transactions, and never answers another. */
  private def onceThenBlocked(calls: Ref[IO, Int]): Writer =
    new Writer(
      txs = IO.pure(TxWriteReceipt.BodyPresent(both, SortedSet.empty)),
      room = Some(calls.updateAndGet(_ + 1).flatMap(n => IO.never[Unit].whenA(n > 1)))
    )

  // `discardedTx` (`Wire.hs:221-256` at ee9649b0). The first copy of completed work is the only
  // write, and there is none where the work was pruned or is the forge's.
  Discarded.values.foreach { mode =>
    simulated(s"discarded TX submission: ${mode.named}")(
      for
        calls <- IO.ref(0)
        ctx <- context(onceThenBlocked(calls))
        _ <- ctx.live(
          hedged(ctx)((first, second) =>
            for
              _ <- mode match
                case Discarded.Pruned => ctx.outstanding.update(_.prunedToImmTip(slot(6)))
                case Discarded.Forged => ctx.outstanding.update(_.markReceivingFromForge(point))
                case Discarded.Completed | Discarded.BadCount | Discarded.BadSize =>
                  answered(ctx, first, fixture.txs).map(assertEquals(_, Right(()))) *> settled *>
                    ctx.pending.map(assertEquals(_, Set.empty[Work[EbPoint]]))
              before <- calls.get
              result <- dispatched(ctx, second) *> delivered(
                ctx,
                second,
                mode match
                  case Discarded.BadCount => Vector.empty
                  case Discarded.BadSize  => fixture.txs.updated(0, ascii("tx zero longer"))
                  case Discarded.Completed | Discarded.Pruned | Discarded.Forged => fixture.txs
              )
              after <- calls.get
              out <- ctx.outstanding.read
              facts <- ctx.facts.facts
            yield
              assertEquals(
                result.leftMap {
                  case LeiosFetchFault.TxsCountMismatch(_, _, _) => Discarded.BadCount.some
                  case LeiosFetchFault.JobByteSizeMismatch(_, _) => Discarded.BadSize.some
                  case _                                         => none[Discarded]
                },
                mode match
                  case Discarded.BadCount | Discarded.BadSize                    => Left(Some(mode))
                  case Discarded.Completed | Discarded.Pruned | Discarded.Forged => Right(())
              )
              assertEquals(after, before)
              assertEquals(out.requestedJobs.contains(otherPeer), false)
              assertEquals(facts.ledger.leases.contains(second.key), false)
          )
        )
      yield ()
    )
  }

  // `retryDiscardedCopy` (`Wire.hs:280-323` at ee9649b0)
  simulated("discarded copy can retry after its unsubmitted winner is cancelled")(
    for
      gate <- hold
      calls <- IO.ref(0)
      ctx <- context(
        Writer(
          txs = IO.pure(TxWriteReceipt.BodyPresent(both, SortedSet.empty)),
          room = Some(calls.getAndUpdate(_ + 1).flatMap(n => gate.pass.whenA(n == 0)))
        )
      )
      _ <- ctx.live(
        hedged(ctx)((first, second) =>
          for
            winner <- answered(ctx, first, fixture.txs).start
            _ <- gate.awaitHeld(1)
            _ <- dispatched(ctx, second) *>
              delivered(ctx, second, fixture.txs).map(assertEquals(_, Right(())))
            claims <- ctx.facts.facts.map(_.pending.toMap)
            out <- ctx.outstanding.read
            // the loser neither took the winning claim nor kept its assignment
            _ = assertEquals(
              claims,
              Map(
                RuntimeState.workOf(first.request) ->
                  PendingClaim(PendingOwner.Network(first.key), Acceptance.Submitting)
              )
            )
            _ = assertEquals(out.requestedJobs.keySet.toSet, Set(peer))
            _ <- winner.cancel
            again <- picked(ctx)
            _ = assertEquals(again, givenBack)
            // a fresh copy of the same work is written
            _ <- assigned(ctx, otherPeer, later)
            fresh <- needed(taken(ctx, second.client, otherPeer))
            _ <- dispatched(ctx, fresh) *>
              delivered(ctx, fresh, fixture.txs).map(assertEquals(_, Right(())))
            _ <- settled
            claims <- ctx.pending
            _ = assertEquals(claims, Set.empty[Work[EbPoint]])
            _ <- ctx.assertNoJobLeft(point)
            submitted <- calls.get
          yield assertEquals(submitted, 2)
        )
      )
    yield ()
  )

  // `earlyReceiptTraceFailure` (`Wire.hs:328-372` at ee9649b0): the first write confirms nothing,
  // so its job is picked again while the first handler is still in its event's sink.
  simulated("an early receipt and late trace failure preserve the next logical assignment")(
    for
      receipt <- hold
      telling <- hold
      told <- IO.ref(false)
      writes <- IO.ref(0)
      ctx <- context(
        Writer(txs =
          writes
            .getAndUpdate(_ + 1)
            .flatMap(n =>
              if n == 0 then
                receipt.pass.as(TxWriteReceipt.BodyPresent(SortedSet.empty, SortedSet.empty))
              else IO.pure(TxWriteReceipt.BodyPresent(both, SortedSet.empty))
            )
        )
      ).map(
        _.copy(tracing = {
          case FetchEvent.TxsArrived(_, _, _) =>
            told
              .getAndSet(true)
              .ifM(IO.unit, telling.pass *> IO.raiseError(OwnershipSuite.Startup))
          case _ => IO.unit
        })
      )
      _ <- ctx.live(
        hedged(ctx)((first, second) =>
          for
            old <- delivered(ctx, first, fixture.txs).attempt.start
            _ <- telling.awaitHeld(1)
            _ <- dispatched(ctx, second) *> delivered(ctx, second, fixture.txs)
            _ <- receipt.release *> settled
            _ <- assigned(ctx, peer, later)
            fresh <- needed(taken(ctx, first.client, peer))
            _ <- telling.release
            _ <- old.joinWithNever.map(assertEquals(_, Left(OwnershipSuite.Startup)))
            jobs <- picked(ctx)
            _ = assertEquals(jobs, (true, Vector(1)), "the next pick is not the old handler's")
            _ <- dispatched(ctx, fresh) *> delivered(ctx, fresh, fixture.txs) *> settled
          yield ()
        )
      )
      _ <- ctx.pending.map(assertEquals(_, Set.empty[Work[EbPoint]]))
      _ <- ctx.assertNoJobLeft(point)
    yield ()
  )

  // `logicalDiscardReadiness` (`Wire.hs:258-278` at ee9649b0)
  simulated("logical discard still wakes after physical credit already disappeared")(
    for
      ctx <- context(Writer())
      _ <- ctx.live(
        hedged(ctx)((first, _) =>
          for
            // its lease goes, its assignment stays
            _ <- ctx.facts.discardAttempt(first.key)
            _ <- takeReady(ctx)
            before <- ctx.outstanding.read
            result <- answered(ctx, first, Vector.empty)
            woken <- takeReady(ctx)
            after <- ctx.outstanding.read
          yield
            assertEquals(result.isLeft, true)
            assertEquals(before.requestedJobs.keySet.toSet, Set(peer, otherPeer))
            assertEquals(woken, true)
            assertEquals(after.requestedJobs.keySet.toSet, Set(otherPeer))
        )
      )
    yield ()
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
      client: ClientRef[Int],
      key: AttemptKey[Int],
      request: FetchRequest.Transactions,
      ownership: ReplyOwnership[Int]
  )

  /** `TxDiscardCase` (`Wire.hs:218-219` at ee9649b0). */
  enum Discarded(val named: String) derives CanEqual:
    case Completed extends Discarded("completed work bypasses blocked writer admission")
    case Pruned extends Discarded("pruned work bypasses blocked writer admission")
    case Forged extends Discarded("forge-owned work bypasses blocked writer admission")
    case BadCount extends Discarded("completed work still checks reply count")
    case BadSize extends Discarded("completed work still checks job size")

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
      case LeiosWrite.EbBodyOffsets(_, _, _, _) =>
        LeiosPromise(bodies.as(SortedSet.empty[Int].asRight))
      case LeiosWrite.Txs(_, _)       => LeiosPromise(txs.map(_.asRight))
      case LeiosWrite.TxsLanded(_, _) => LeiosPromise(txs.as(().asRight))

    override def submit[R](write: LeiosWrite[R], poll: Poll[IO])(using
        Raise[IO, LeiosStoreError]
    ): IO[LeiosPromise[IO, R]] = write match
      case LeiosWrite.EbBody(_, _, _, _) | LeiosWrite.EbBodyOffsets(_, _, _, _) =>
        IO.pure(promised(write))
      case LeiosWrite.Txs(_, _) | LeiosWrite.TxsLanded(_, _) =>
        poll(room.sequence_).as(promised(write))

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
