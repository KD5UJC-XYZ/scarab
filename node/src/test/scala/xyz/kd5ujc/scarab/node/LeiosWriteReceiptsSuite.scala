// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.data.NonEmptyVector
import cats.effect.{Deferred, IO, Poll, Ref, Resource}
import cats.effect.std.Queue
import cats.mtl.Raise
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import scala.collection.immutable.{SortedMap, SortedSet}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.LeiosOrders.given
import xyz.kd5ujc.scarab.consensus.leios.{
  AcquiredFrom,
  AnnouncementFields,
  AnnouncingHeader,
  BytesSize,
  EbBounds,
  EbFetchState,
  ElId,
  IsBigLedgerPeer,
  LeiosAcquisition,
  LeiosFetchRequest,
  LeiosFetchStaticEnv,
  LeiosJobId,
  LeiosOutstanding,
  LocalWrites,
  OfferedHalves,
  PeerOffer,
  StdGen,
  VersionWord16
}
import xyz.kd5ujc.scarab.ledger.era.Version
import xyz.kd5ujc.scarab.ledger.era.rules.DijkstraClosure
import xyz.kd5ujc.scarab.network.{
  FailsOnUncaught,
  LeiosFetchRequestHandler,
  LeiosFetchServer,
  NetworkError,
  Protocols,
  Settled
}
import xyz.kd5ujc.scarab.network.Peers.{linked, typed}
import xyz.kd5ujc.scarab.node.forge.{AnnouncedEb, ForgedLeiosEb}
import xyz.kd5ujc.scarab.protocol.{EbPoint, LeiosFetchFault, TxBitmaps}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.storage.{
  BodyWriteReceipt,
  LeiosPromise,
  LeiosStoreError,
  LeiosStoreSuite,
  LeiosSubmission,
  LeiosWrite,
  TxWriteReceipt,
  UnexpectedLeiosStore
}

/** What the node does between the writer's acceptance of an answer, or of an endorser block it
  * forged, and the store's receipt: the handler returned at the acceptance, a receipt task settles
  * the write once it lands, and meanwhile the decision asks nobody for what is being written, as
  * rc-2026w51's does not (`acceptReply`, `workEligible`, ouroboros-consensus ee9649b0
  * `MiniProtocol/LeiosFetch/Runtime.hs:299-307,567-594`).
  */
class LeiosWriteReceiptsSuite extends FailsOnUncaught:
  import LeiosStoreSuite.slot
  import LeiosWriteReceiptsSuite.*

  private type Id = LeiosPeerLifetimeId[Int]

  private val issuer = Bytes(Vector.fill(28)(5.toByte))

  private lazy val forged: ForgedLeiosEb =
    import xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraCorpus
    ForgedLeiosEb.forge(
      BigInt(5),
      VersionWord16.toVersionWord16(Version.lit(12)),
      NonEmptyVector
        .fromVector(
          DijkstraCorpus.chainContextCases
            .map(j => DijkstraCorpus.hex(DijkstraCorpus.str(j, "bytes")))
            .flatMap(DijkstraClosure.deserializeTxForLeios(_).toOption)
            .distinct
            .take(2)
            .toVector
        )
        .getOrElse(fail("no transaction"))
    )
  private lazy val eb = forged.body
  private lazy val txs = forged.closure.toVector.map(_._2)
  private lazy val point = forged.point
  private lazy val size = BytesSize.wrap(eb.encodedSize)
  private lazy val announcement = AnnouncementFields(ElId(point.slot, issuer), point.hash, size)
  private lazy val offer = PeerOffer(None, OfferedHalves.BodyAndClosure(size))
  private def acquiredBody(from: AcquiredFrom) =
    LeiosAcquisition.Eb(point, size, BigInt(txs.map(_.size).sum), from)
  private lazy val fetchedBody = acquiredBody(AcquiredFrom.Fetched(None))
  private lazy val acquiredClosure = LeiosAcquisition.EbTxs(point)

  private val env = LeiosFetchStaticEnv.demo.copy(maxJobTxCount = 1)

  private lazy val slotNow = IO.pure(Some(point.slot))
  private val forecasts = IO.pure(
    LeiosFetchRig.bounded(
      EbBounds(
        BytesSize.wrap(0xffffffffL),
        BytesSize.wrap(0xffffffffL),
        Word64.fromUnsigned(-1L)
      )
    )
  )

  /** The fetch over `store`, the endorser block announced, with a job for each transaction. */
  private final case class Rig(
      arrival: LeiosFetchArrival[IO, Int],
      shared: LeiosFetchShared[IO, Int],
      acquisitions: Queue[IO, LeiosAcquisition],
      late: Queue[IO, LeiosFetchFault],
      store: Scripted
  ):
    def acquired: IO[Vector[LeiosAcquisition]] = acquisitions.tryTakeN(None).map(_.toVector)

    /** `use` while peer `p` is registered, offering the body and the closure. */
    def peer[A](p: Int)(use: Peer => IO[A]): IO[A] =
      shared.bracketPeer(p, IsBigLedgerPeer.NotBigLedgerPeer)((id, vars) =>
        vars.offerings.set(SortedMap(point -> offer)) *> use(Peer(this, id, vars))
      )

    /** The endorser block admitted as the node's forge admits it, for [[supervised]] 's worker. */
    def forge: IO[Unit] =
      shared.outstanding
        .evalModify(o =>
          shared.receipts
            .admitForged(
              LeiosAnnouncementToFocus(announcement, None),
              AnnouncedEb(AnnouncingHeader(LeiosFetchRig.header, announcement), forged),
              pruned = false
            )
            .tupleLeft(o)
        )
        .void

    /** One pass of the decision over the registered peers' offers. */
    def decide: IO[Unit] = LeiosFetchKernel.step(shared, env, slotNow, forecasts)

    /** Whether the decision was woken since this was last asked. */
    def woken: IO[Boolean] = shared.ready.tryTake.map(_.isDefined)

    /** The jobs left at the point, none where its body is not held. */
    def jobsLeft: IO[Option[Int]] =
      shared.outstanding.get.map(_.ebState.get(point).map(_.fetch).flatMap {
        case EbFetchState.BodyAcquired(pool) =>
          Some(txs.indices.count(i => pool.lookup(LeiosJobId(i)).isDefined))
        case EbFetchState.NoBody => None
      })

  /** A registered peer that answers as it is told to. */
  private final case class Peer(rig: Rig, id: Id, vars: LeiosPeerVars[IO]):
    /** The requests the decision queued for the peer, taken. */
    def asked: IO[Vector[LeiosFetchRequest]] =
      Vector
        .empty[LeiosFetchRequest]
        .tailRecM(taken =>
          vars.requestsToSend.tryTake.map {
            case Some(LeiosRequestsToSend.Taken.Request(r))  => Left(taken :+ r)
            case Some(LeiosRequestsToSend.Taken.Stop) | None => Right(taken)
          }
        )

    /** The peer's true answer to `request`, handled. */
    def answer(request: LeiosFetchRequest): IO[Either[NetworkError, Unit]] = request match
      case body: LeiosFetchRequest.Block => typed(rig.arrival.block(id, body, eb.encoded))
      case jobs: LeiosFetchRequest.BlockTxs =>
        typed(rig.arrival.blockTxs(id, jobs, offsetsOf(jobs).map(txs), rig.late.offer))

    /** What the decision asks the peer next, answered. */
    def answers: IO[Vector[Either[NetworkError, Unit]]] =
      rig.decide *> asked.flatMap(_.traverse(answer))

  private def offsetsOf(request: LeiosFetchRequest.BlockTxs): Vector[Int] =
    request.jobs.toSortedMap.values.flatMap(_.offsets.toSortedSet).toVector.sorted

  private def rig(announced: Boolean = true): IO[Rig] =
    val empty = LeiosOutstanding.empty[Id](StdGen.mk(4), slot(0))
    for
      cache <- LeiosTxCache.create[IO]
      acquisitions <- LeiosAcquisitions.create[IO]
      subscription <- acquisitions.subscribed
      shared <- LeiosFetchShared.create[IO, Int](
        if announced then empty.announced(announcement, None)._1 else empty,
        cache,
        acquisitions
      )
      store <- Scripted.create
      late <- Queue.unbounded[IO, LeiosFetchFault]
      arrival = LeiosFetchArrival(
        shared,
        store,
        env,
        LeiosMempoolTxs.none[IO]
      )
    yield Rig(arrival, shared, subscription, late, store)

  /** `action` on a fiber of its own, run as far as it gets: how it ended, if it did. */
  private def begun[A](settle: IO[Unit])(action: IO[A]): IO[Begun[A]] =
    Ref
      .of[IO, Option[A]](None)
      .flatMap(result =>
        action.flatMap(a => result.set(Some(a))).start.map(Begun(_, result.get)) <* settle
      )

  private val taken = Some(Vector(Right(())))

  test("a body's handler returns once its write is accepted, and it is acquired as it lands")(
    Settled(settle =>
      for
        r <- rig()
        seen <- r.peer(1)(p =>
          for
            answered <- begun(settle)(p.answers)
            result <- answered.result
            before <- r.acquired
            _ <- r.woken
            _ <- r.store.land *> settle
            after <- r.acquired
            woken <- r.woken
            left <- r.jobsLeft
          yield
            assertEquals(result, taken, "the handler waits for the store")
            assertEquals(before, Vector.empty, "reported before it is durable")
            assertEquals(after, Vector(fetchedBody))
            assertEquals(left, Some(2))
            assert(woken, "the settlement wakes the decision")
        )
      yield seen
    )
  )

  test("a body being written is asked of no other peer, and its closure is once it is held")(
    Settled(settle =>
      for
        r <- rig()
        _ <- r.peer(1)(first =>
          begun(settle)(first.answers) *> r.peer(2)(second =>
            for
              _ <- r.decide
              during <- (first.asked, second.asked).tupled
              kept <- second.vars.offerings.get
              _ <- r.store.land *> settle *> r.decide
              after <- second.asked
            yield
              assertEquals(during, (Vector.empty, Vector.empty))
              assertEquals(kept, SortedMap(point -> offer), "the offer waits for the closure")
              assert(after.forall(isTxs) && after.nonEmpty, clue(after))
          )
        )
      yield ()
    )
  )

  test("a body whose peer left while it is written is asked of no other peer, and is acquired")(
    Settled(settle =>
      for
        r <- rig()
        // the peer goes once its answer is handled, or is told to go while it waits
        leaving <- r.peer(1)(p => p.answers).start
        _ <- settle
        _ <- r.peer(2)(second =>
          for
            _ <- r.decide
            during <- second.asked
            _ <- r.store.land *> settle
            _ <- leaving.joinWithNever
            after <- r.acquired
          yield
            assertEquals(during, Vector.empty)
            assertEquals(after, Vector(fetchedBody))
        )
      yield ()
    )
  )

  test("jobs whose peer left while they are written are asked of no other peer, and are done")(
    Settled(settle =>
      for
        r <- rig()
        gone <- Deferred[IO, Unit]
        leaving <- r
          .peer(1)(p =>
            begun(settle)(p.answers) *> r.store.land *> settle *> begun(settle)(p.answers)
          )
          .guarantee(gone.complete(()).void)
          .start
        _ <- gone.get
        writes <- r.store.written.get
        _ <- r.peer(2)(second =>
          for
            _ <- r.decide
            during <- second.asked
            _ <- r.store.land *> settle *> leaving.joinWithNever
            after <- r.acquired
            left <- r.jobsLeft
            requested <- r.shared.outstanding.get.map(_.requestedJobsPerPeer)
          yield
            assertEquals(writes, 2)
            assertEquals(during, Vector.empty)
            assertEquals(after, Vector(fetchedBody, acquiredClosure))
            assertEquals(left, Some(0))
            assert(requested.isEmpty)
        )
      yield ()
    )
  )

  test(
    "a job the write left unconfirmed is asked for again once its settlement wakes the decision"
  )(
    Settled(settle =>
      for
        r <- rig()
        _ <- r.peer(1)(p =>
          for
            _ <- begun(settle)(p.answers) *> r.store.land *> settle
            _ <- r.store.unconfirmed.set(Set(1))
            _ <- begun(settle)(p.answers) *> r.woken
            _ <- r.store.land *> settle
            woken <- r.woken
            _ <- r.decide
            again <- p.asked
            acquired <- r.acquired
          yield
            assert(woken)
            assertEquals(
              again.collect { case t: LeiosFetchRequest.BlockTxs => offsetsOf(t) },
              Vector(Vector(1))
            )
            assertEquals(acquired, Vector(fetchedBody))
        )
      yield ()
    )
  )

  test("a body answered again while it is written is not written twice")(
    Settled(settle =>
      for
        r <- rig()
        _ <- (r.peer(1)(first =>
          r.peer(2)(second =>
            for
              // both are asked before either answers
              _ <- r.decide
              asked <- (first.asked, second.asked).tupled
              answers <- begun(settle)(
                (asked._1.traverse(first.answer), asked._2.traverse(second.answer)).tupled
              )
              result <- answers.result
              writes <- r.store.written.get
              _ <- r.store.land *> settle
              acquired <- r.acquired
            yield
              assertEquals(asked._1.size -> asked._2.size, 1 -> 1)
              assertEquals(result, Some((Vector(Right(())), Vector(Right(())))))
              assertEquals(writes, 1)
              assertEquals(acquired, Vector(fetchedBody))
          )
        ))
      yield ()
    )
  )

  test("jobs answered again while they are written are not written twice")(
    Settled(settle =>
      for
        r <- rig()
        _ <- (r.peer(1)(first =>
          r.peer(2)(second =>
            for
              _ <- begun(settle)(first.answers) *> r.store.land *> settle
              _ <- r.decide
              asked <- (first.asked, second.asked).tupled
              _ <- begun(settle)(asked._1.traverse(first.answer))
              late <- begun(settle)(asked._2.traverse(second.answer))
              result <- late.result
              writes <- r.store.written.get
              // what the second had in flight is given back, and not asked for again
              _ <- r.decide
              during <- (first.asked, second.asked).tupled
              _ <- r.store.land *> settle
              acquired <- r.acquired
              requested <- r.shared.outstanding.get.map(_.requestedJobsPerPeer)
            yield
              assert(asked._1.nonEmpty && asked._2.nonEmpty, clue(asked))
              assertEquals(result.map(_.forall(_ == Right(()))), Some(true))
              assertEquals(writes, 2)
              assertEquals(during, (Vector.empty, Vector.empty))
              assertEquals(acquired, Vector(fetchedBody, acquiredClosure))
              assert(requested.isEmpty)
          )
        ))
      yield ()
    )
  )

  test("an answer stopped while it waits for room is asked of another peer")(
    Settled(settle =>
      for
        r <- rig()
        _ <- r.store.full
        waiting <- r.peer(1)(_.answers).start
        _ <- settle
        _ <- r.peer(2)(second =>
          for
            _ <- r.decide
            during <- second.asked
            _ <- r.woken
            _ <- waiting.cancel
            woken <- r.woken
            _ <- r.decide
            after <- second.asked
            writes <- r.store.written.get
          yield
            assertEquals(during, Vector.empty, "it waits for the writer, and is asked of nobody")
            assert(woken)
            assertEquals(after.size, 1)
            assertEquals(writes, 0)
        )
      yield ()
    )
  )

  // `visitSource` reads each source's standing offer at each pass (`Decision.hs:816-854` at
  // ee9649b0): an offer is not spent by a request
  test("a body whose copy was dropped is asked again of its peer once the answer taken is stopped")(
    Settled(settle =>
      for
        r <- rig()
        _ <- r.store.full
        asked <- Deferred[IO, Unit]
        answering <- Deferred[IO, Unit]
        leaving <- r
          .peer(1)(first =>
            for
              _ <- answering.get
              requests <- first.asked
              _ <- asked.complete(())
              _ <- requests.traverse(first.answer)
            yield ()
          )
          .start
        _ <- settle
        _ <- r.peer(2)(second =>
          for
            _ <- r.decide
            both <- second.asked
            _ <- answering.complete(()) *> asked.get *> settle
            inFlight <- r.decide *> second.asked
            dropped <- both.traverse(second.answer)
            waiting <- r.decide *> second.asked
            _ <- leaving.cancel
            again <- r.decide *> second.asked
            twice <- r.decide *> second.asked
            writes <- r.store.written.get
          yield
            assertEquals(both.size, 1)
            assertEquals(inFlight, Vector.empty, "its request is in flight")
            assertEquals(dropped, Vector(Right(())))
            assertEquals(waiting, Vector.empty, "the first peer's copy waits for the writer")
            assertEquals(again, both)
            assertEquals(twice, Vector.empty)
            assertEquals(writes, 0)
        )
      yield ()
    )
  )

  test("a peer that sent a body is not asked for it again once it is held, refused or pruned")(
    Settled(settle =>
      List[(String, (Rig, Peer) => IO[Unit])](
        "held" -> ((r, _) => r.store.land *> settle),
        "pruned" -> ((r, _) =>
          r.shared.outstanding.update(_.prunedToImmTip(slot(point.slot.toBigInt.toLong + 1))) *>
            r.store.land *> settle
        )
      ).traverse_((how, ends) =>
        rig().flatMap(r =>
          r.peer(1)(p =>
            for
              _ <- begun(settle)(p.answers)
              _ <- ends(r, p)
              again <- r.decide *> p.asked
            yield assert(again.forall(isTxs), clue((how, again)))
          )
        )
      ) *> rig().flatMap(r =>
        r.peer(1)(p =>
          for
            _ <- r.decide
            requests <- p.asked
            refused <- requests.traverse {
              case LeiosFetchRequest.Block(at, offered, _) =>
                val none = BytesSize.wrap(0L)
                typed(
                  r.arrival.block(
                    p.id,
                    LeiosFetchRequest
                      .Block(at, offered, EbBounds(none, none, Word64.fromUnsigned(0L))),
                    eb.encoded
                  )
                )
              case other => IO(fail(s"$other"))
            }
            again <- r.decide *> p.asked
          yield
            assert(refused.forall(_.isLeft) && refused.nonEmpty, clue(refused))
            assertEquals(again, Vector.empty)
        )
      )
    )
  )

  test("jobs stopped while they wait for room are asked for again")(
    Settled(settle =>
      for
        r <- rig()
        full <- Deferred[IO, Unit]
        waiting <- r
          .peer(1)(p =>
            begun(settle)(p.answers) *> r.store.land *> settle *> r.store.full *>
              full.complete(()) *> p.answers
          )
          .start
        _ <- full.get *> settle
        _ <- r.peer(2)(second =>
          for
            _ <- r.decide
            during <- second.asked
            _ <- waiting.cancel *> r.decide
            after <- second.asked
          yield
            assertEquals(during, Vector.empty)
            assertEquals(
              after.collect { case t: LeiosFetchRequest.BlockTxs => offsetsOf(t) }.flatten.sorted,
              Vector(0, 1)
            )
        )
      yield ()
    )
  )

  test("an endorser block forged here is asked of no peer while it is written")(
    Settled(settle =>
      for
        r <- rig(announced = false)
        _ <- supervised(r).surround(
          r.peer(1)(p =>
            for
              forging <- begun(settle)(r.forge)
              returned <- forging.result
              _ <- r.decide
              during <- p.asked
              before <- r.acquired
              _ <- r.woken
              _ <- r.store.land *> settle
              after <- r.acquired
              woken <- r.woken
              _ <- r.decide
              later <- p.asked
            yield
              assertEquals(returned, Some(()), "the worker waits for the store")
              assertEquals(during, Vector.empty)
              assertEquals(before, Vector.empty)
              assertEquals(after, Vector(acquiredBody(AcquiredFrom.Forged), acquiredClosure))
              assertEquals(later, Vector.empty)
              assert(woken, "the claim given up wakes the decision")
          )
        )
      yield ()
    )
  )

  test("transactions the store refuses for their size are told to their client once settled")(
    Settled(settle =>
      for
        r <- rig()
        _ <- r.peer(1)(p =>
          for
            _ <- begun(settle)(p.answers) *> r.store.land *> settle
            _ <- r.store.wrongSize.set(Set(1))
            answered <- begun(settle)(p.answers)
            result <- answered.result
            early <- r.late.tryTake
            _ <- r.store.land *> settle
            late <- r.late.tryTake
            failed <- r.shared.receipts.quiescent
            left <- r.jobsLeft
          yield
            assertEquals(result, taken)
            assertEquals(early, None)
            assertEquals(late, Some(LeiosFetchFault.TxsWrongSize(point, NonEmptyVector.one(1))))
            assertEquals(failed, None, "the peer's fault is not the node's")
            assertEquals(left, Some(0))
        )
      yield ()
    )
  )

  test("a fault found after its handler returned ends the client that still runs, and only it")(
    Settled(settle =>
      for
        tell <- Deferred[IO, LeiosFetchFault => IO[Unit]]
        fault = LeiosFetchFault.TxsWrongSize(point, NonEmptyVector.one(0))
        running <- begun(settle)(
          typed(
            LeiosFetchArrival.endedByFault[IO, Unit](late => tell.complete(late) *> IO.never)
          )
        )
        before <- running.result
        _ <- tell.get.flatMap(_(fault)) *> settle
        ended <- running.result
        // told again once the client is over, it ends nothing
        _ <- tell.get.flatMap(_(fault))
        other <- typed(LeiosFetchArrival.endedByFault[IO, Unit](_ => IO.unit))
      yield
        assertEquals(before, None)
        assertEquals(ended, Some(Left(NetworkError.LeiosFetchInvalidReply(fault))))
        assertEquals(other, Right(()))
    )
  )

  /** The receipts' scope of `r`, and what it told the node of, in order. */
  private def supervised(r: Rig): Resource[IO, IO[Vector[LeiosStoreError]]] =
    Resource
      .eval(Ref.of[IO, Vector[LeiosStoreError]](Vector.empty))
      .flatMap(told =>
        r.shared.receipts
          .supervised(
            LeiosFetchKernel.registered(r.shared, _),
            eb => r.arrival.forged(eb.announcing.fields.election, eb.forged),
            r.shared.wake
          )(e => told.update(_ :+ e), IO.raiseError)
          .as(told.get)
      )

  test("a write that fails stops the node as it fails, once, and is not the peer's fault")(
    Settled(settle =>
      rig().flatMap(r =>
        supervised(r).use(told =>
          r.peer(1)(p =>
            for
              answered <- begun(settle)(p.answers)
              result <- answered.result
              early <- told
              _ <- r.store.failure.set(Some(LeiosStoreError.Closed))
              _ <- r.store.land *> settle
              failed <- told
              acquired <- r.acquired
              // nothing is taken in any more
              later <- typed(
                r.arrival.block(
                  p.id,
                  LeiosFetchRequest.Block(
                    point,
                    size,
                    EbBounds(size, BytesSize.wrap(0xffffffffL), Word64.fromUnsigned(-1L))
                  ),
                  eb.encoded
                )
              )
              writes <- r.store.written.get
              after <- told
            yield
              assertEquals(result, taken)
              assertEquals(early, Vector.empty)
              assertEquals(failed, Vector(LeiosStoreError.Closed))
              assertEquals(acquired, Vector.empty)
              assertEquals(later, Right(()))
              assertEquals(writes, 1)
              assertEquals(after, failed)
          )
        )
      )
    )
  )

  test("the node's kernel tells it of a write that fails, while it runs")(
    Settled(settle =>
      for
        store <- Scripted.create
        acquired <- LeiosAcquired.create[IO]
        told <- Ref.of[IO, Vector[LeiosStoreError]](Vector.empty)
        node <- LeiosFetchRig.node(
          store,
          acquired.acquisitions,
          fatal = e => told.update(_ :+ e)
        )
        before <- LeiosFetchRig
          .running(node, None)
          .surround(
            settle *> told.get <* node.shared.receipts.refused(LeiosStoreError.Closed) <* settle
          )
        after <- told.get
      yield
        assertEquals(before, Vector.empty)
        assertEquals(after, Vector(LeiosStoreError.Closed))
    )
  )

  test("a write the store refuses stops the node, and its answer is not the peer's fault")(
    Settled(settle =>
      rig().flatMap(r =>
        supervised(r).use(told =>
          r.peer(1)(p =>
            for
              _ <- r.store.refusal.set(Some(LeiosStoreError.Closed))
              result <- p.answers
              _ <- settle
              failed <- told
              owned <- r.shared.receipts.writes
            yield
              assertEquals(result, Vector(Right(())))
              assertEquals(failed, Vector(LeiosStoreError.Closed))
              assertEquals(owned, LocalWrites.none)
          )
        )
      )
    )
  )

  test("an answer that comes once the node is stopping is refunded, and nothing is written")(
    Settled(settle =>
      for
        r <- rig()
        scope <- supervised(r).allocated
        (_, release) = scope
        _ <- r.peer(1)(p =>
          for
            _ <- r.decide
            requests <- p.asked
            _ <- release
            answered <- requests.traverse(p.answer)
            _ <- settle
            written <- r.store.written.get
            inFlight <- r.shared.outstanding.get.map(_.requestedEbPeers)
            owned <- r.shared.receipts.writes
            // `enqueueRequest` refuses every request then (`Runtime.hs:320-326` at ee9649b0)
            again <- r.decide *> p.asked
          yield
            assertEquals(answered, Vector(Right(())))
            assertEquals(written, 0)
            assert(inFlight.isEmpty, clue(inFlight))
            assertEquals(owned, LocalWrites.none)
            assertEquals(again, Vector.empty, "nothing is asked for any more")
        )
      yield ()
    )
  )

  test("a normal stop waits for the accepted writes to be settled")(
    Settled(settle =>
      for
        r <- rig()
        scope <- supervised(r).allocated
        (told, release) = scope
        _ <- r.peer(1)(p => begun(settle)(p.answers))
        stopping <- begun(settle)(release)
        before <- stopping.result
        _ <- r.store.land *> settle
        after <- stopping.result
        acquired <- r.acquired
        failed <- told
      yield
        assertEquals(before, None)
        assertEquals(after, Some(()))
        assertEquals(acquired, Vector(fetchedBody))
        assertEquals(failed, Vector.empty)
    )
  )

  test("a cancelled node stops without waiting for the accepted writes, and reports none")(
    Settled(settle =>
      for
        r <- rig()
        told <- Deferred[IO, IO[Vector[LeiosStoreError]]]
        node <- supervised(r).use(reported => told.complete(reported) *> IO.never[Unit]).start
        failures <- told.get
        _ <- r.peer(1)(p => begun(settle)(p.answers))
        _ <- node.cancel
        _ <- r.store.land *> settle
        acquired <- r.acquired
        owned <- r.shared.receipts.writes
        failed <- failures
      yield
        assertEquals(acquired, Vector.empty)
        assertEquals(owned, LocalWrites.none)
        assertEquals(failed, Vector.empty)
    )
  )

  // `test_bodyWhileForging` (`Replies.hs:929-945` at ee9649b0), both of its answers, but for the
  // bytes it counts, which are not traced yet (#1573): this one is being written as the forge
  // takes the endorser block for its own
  test("a body whose write lands while the node's own forge writes it is the forge's to report")(
    Settled(settle =>
      for
        r <- rig()
        _ <- supervised(r).surround(
          r.peer(1)(p =>
            for
              _ <- begun(settle)(p.answers)
              _ <- begun(settle)(r.forge)
              _ <- r.store.landFirst *> settle
              during <- (r.acquired, r.jobsLeft).tupled
              _ <- r.store.landFirst *> settle
              after <- (r.acquired, r.jobsLeft).tupled
            yield
              assertEquals(during, (Vector.empty, None))
              assertEquals(
                after,
                (Vector(acquiredBody(AcquiredFrom.Forged), acquiredClosure), Some(0))
              )
          )
        )
      yield ()
    )
  )

  // the jobs of `settleTxs` and `settleTxRequest` under `ReceivingFromForge`
  // (`Client/Replies.hs:1118-1190`, `Decision.hs:629-665` at ee9649b0)
  List(
    "land" -> Set.empty[Int],
    "are refused for their size" -> Set(0)
  ).foreach((how, refused) =>
    test(s"transactions that $how while the node's own forge writes them complete no closure")(
      Settled(settle =>
        for
          r <- rig()
          _ <- supervised(r).surround(
            r.peer(1)(p =>
              for
                _ <- begun(settle)(p.answers) *> r.store.land *> settle *> r.acquired
                _ <- begun(settle)(p.answers)
                _ <- begun(settle)(r.forge)
                jobs <- r.store.written.get.map(_ - 2)
                _ <- r.store.wrongSize.set(refused)
                _ <- r.store.landFirst.replicateA_(jobs) *> settle
                during <- (r.acquired, r.jobsLeft).tupled
                inFlight <- r.shared.outstanding.get.map(_.requestedJobsPerPeer)
                _ <- r.store.landFirst *> settle
                after <- (r.acquired, r.jobsLeft).tupled
              yield
                assertEquals(during, (Vector.empty, Some(2)))
                assert(inFlight.isEmpty, clue(inFlight))
                assertEquals(after, (Vector(acquiredClosure), Some(0)))
            )
          )
        yield ()
      )
    )
  )

  test("what an answer brought is nobody else's until it is settled")(
    Settled(settle =>
      for
        r <- rig()
        _ <- r.peer(1)(p =>
          begun(settle)(p.answers) *> r.store.land *> settle *> begun(settle)(p.answers)
        )
        // the write lands while something else holds the fetch logic's state, which settling needs
        during <- r.shared.outstanding.evalModify(o =>
          (r.store.land *> settle *> r.shared.receipts.writes).tupleLeft(o)
        )
        _ <- settle
        after <- (r.shared.receipts.writes, r.jobsLeft).tupled
      yield
        assertEquals(during.jobsAt(point), SortedSet(0, 1))
        assertEquals(after, (LocalWrites.none, Some(0)))
    )
  )

  // the second answer of `test_bodyWhileForging`
  test("a body sent by a peer while the node's own forge writes it is dropped")(
    Settled(settle =>
      for
        r <- rig()
        _ <- supervised(r).surround(
          r.peer(1)(p =>
            for
              _ <- r.decide
              requests <- p.asked
              _ <- begun(settle)(r.forge)
              late <- requests.traverse(p.answer)
              writes <- r.store.written.get
              _ <- r.store.land *> settle
              acquired <- r.acquired
            yield
              assertEquals(late, Vector(Right(())))
              assertEquals(writes, 1)
              assertEquals(acquired, Vector(acquiredBody(AcquiredFrom.Forged), acquiredClosure))
          )
        )
      yield ()
    )
  )

  // `test_txsWhileForging` (`Replies.hs:947-962` at ee9649b0), without the bytes it counts, and
  // the part of `queuedSuppression` (`Ownership.hs:593-607` there) that concerns the decision: once
  // the forge has claimed its endorser block, what a peer sends of it is not written, and no other
  // peer is asked for it. Not that a request decided before the claim, and not yet sent, is held
  // back, which the reference checks as it sends one: the client here sends it
  test("transactions sent by a peer while the node's own forge writes them are dropped")(
    Settled(settle =>
      for
        r <- rig()
        _ <- supervised(r).surround(
          r.peer(1)(first =>
            r.peer(2)(second =>
              for
                _ <- second.vars.offerings.set(SortedMap.empty)
                _ <- begun(settle)(first.answers) *> r.store.land *> settle
                _ <- r.decide
                requests <- first.asked
                _ <- begun(settle)(r.forge)
                late <- requests.traverse(first.answer)
                writes <- r.store.written.get
                _ <- second.vars.offerings.set(SortedMap(point -> offer))
                _ <- r.decide
                during <- (first.asked, second.asked).tupled
                _ <- r.store.land *> settle
                acquired <- r.acquired
                left <- r.jobsLeft
              yield
                assert(requests.nonEmpty && requests.forall(isTxs), clue(requests))
                assertEquals(late, requests.map(_ => Right(())))
                assertEquals(writes, 2, "the fetched body's and the forge's")
                assertEquals(during, (Vector.empty, Vector.empty))
                assertEquals(acquired, Vector(fetchedBody, acquiredClosure))
                assertEquals(left, Some(0))
            )
          )
        )
      yield ()
    )
  )

  // a point `ReceivingFromForge` has no pending job (`Client/Replies.hs:1012-1048` at ee9649b0):
  // the reply's count and sizes are checked, and none of it is hashed
  test("transactions of other contents are the peer's fault, but not while the forge writes them")(
    Settled(settle =>
      List(false, true).traverse_(forging =>
        rig().flatMap(r =>
          r.peer(1)(p =>
            for
              _ <- begun(settle)(p.answers) *> r.store.land *> settle
              _ <- r.decide
              requests <- p.asked.map(_.collect { case b: LeiosFetchRequest.BlockTxs => b })
              _ <- begun(settle)(r.forge).whenA(forging)
              replies <- requests.traverse(b =>
                typed(
                  r.arrival.blockTxs(p.id, b, offsetsOf(b).map(i => altered(txs(i))), r.late.offer)
                )
              )
              short <- requests.traverse(b =>
                typed(r.arrival.blockTxs(p.id, b, Vector.empty, r.late.offer))
              )
              late <- r.late.tryTake
            yield
              assert(requests.nonEmpty)
              assertEquals(
                replies,
                requests.map(b =>
                  Either.cond(
                    forging,
                    (),
                    NetworkError.LeiosFetchInvalidReply(
                      LeiosFetchFault.JobCommitmentMismatch(point, b.jobs.head._1)
                    )
                  )
                )
              )
              assert(short.forall(_.isLeft), clue(short))
              assertEquals(late, None)
          )
        )
      )
    )
  )

  // `incompleteForgedReceipt` (`Ownership.hs` at ee9649b0)
  test("incomplete forged receipt preserves its supervised cause and releases owners")(
    Settled(settle =>
      rig().flatMap(r =>
        supervised(r).use(told =>
          for
            _ <- r.store.unconfirmed.set(Set(1))
            _ <- begun(settle)(r.forge) *> r.store.land *> settle
            failed <- told
            acquired <- r.acquired
            owned <- r.shared.receipts.writes
          yield
            assertEquals(failed, Vector(LeiosStoreError.ForgedWriteIncomplete(point, 2, 1)))
            assertEquals(acquired, Vector.empty)
            assertEquals(owned, LocalWrites.none)
        )
      )
    )
  )

  test("a client stopped while its answer waits for room ends stopped, and gives the body back")(
    Settled(settle =>
      for
        store <- Scripted.create
        acquired <- LeiosAcquired.create[IO]
        node <- LeiosFetchRig.node(store, acquired.acquisitions)
        _ <- node.shared.outstanding.update(_.announced(announcement, None)._1)
        serving = new LeiosFetchRequestHandler[IO]:
          def block(at: EbPoint)(using Raise[IO, NetworkError]) = IO.pure(eb.encoded)
          def blockTxs(at: EbPoint, bitmaps: TxBitmaps)(using Raise[IO, NetworkError]) =
            IO.pure(txs)
        _ <- store.full
        result <- typed(
          linked(protocols = Set(Protocols.LeiosFetch)).use((c, s) =>
            for
              cc <- c.channel(Protocols.LeiosFetch)
              sc <- s.channel(Protocols.LeiosFetch)
              ended <- LeiosFetchServer
                .run(sc, serving)
                .background
                .surround(
                  node.shared.bracketPeer(1L, IsBigLedgerPeer.NotBigLedgerPeer)((_, vars) =>
                    for
                      _ <- vars.offerings.set(SortedMap(point -> offer))
                      client <- typed(
                        node.initiator(1L).run(cc, _ => Resource.unit[IO])
                      ).start
                      _ <- LeiosFetchKernel.step(
                        node.shared,
                        LeiosFetchStaticEnv.demo,
                        slotNow,
                        forecasts
                      ) *> settle
                      waiting <- node.shared.receipts.writes
                      _ <- client.cancel
                      outcome <- client.join
                      owned <- node.shared.receipts.writes
                      failed <- node.shared.receipts.quiescent
                    yield (waiting.pending.size, outcome.isCanceled, owned, failed)
                  )
                )
            yield ended
          )
        )
        written <- store.written.get
      yield
        assertEquals(result, Right((1, true, LocalWrites.none, None)))
        assertEquals(written, 0)
    )
  )

  test("a connection whose transactions the store refuses for their size ends once that is known")(
    Settled(settle =>
      for
        store <- Scripted.create
        acquired <- LeiosAcquired.create[IO]
        node <- LeiosFetchRig.node(store, acquired.acquisitions)
        _ <- node.shared.outstanding.update(_.announced(announcement, None)._1)
        serving = new LeiosFetchRequestHandler[IO]:
          def block(at: EbPoint)(using Raise[IO, NetworkError]) = IO.pure(eb.encoded)
          def blockTxs(at: EbPoint, bitmaps: TxBitmaps)(using Raise[IO, NetworkError]) =
            IO.pure(txs)
        decide = node.shared.receipts.quiescent *>
          LeiosFetchKernel.step(node.shared, LeiosFetchStaticEnv.demo, slotNow, forecasts)
        result <- typed(
          linked(protocols = Set(Protocols.LeiosFetch)).use((c, s) =>
            for
              cc <- c.channel(Protocols.LeiosFetch)
              sc <- s.channel(Protocols.LeiosFetch)
              ended <- LeiosFetchServer
                .run(sc, serving)
                .background
                .surround(
                  node.shared.bracketPeer(1L, IsBigLedgerPeer.NotBigLedgerPeer)((_, vars) =>
                    for
                      _ <- vars.offerings.set(SortedMap(point -> offer))
                      client <- begun(settle)(
                        typed(node.initiator(1L).run(cc, _ => Resource.unit[IO]))
                      )
                      _ <- decide *> settle *> store.land *> settle
                      _ <- store.wrongSize.set(Set(1))
                      _ <- decide *> settle
                      before <- client.result
                      writes <- store.written.get
                      _ <- store.land *> settle
                      after <- client.result
                    yield (before, writes, after)
                  )
                )
            yield ended
          )
        )
      yield assertEquals(
        result,
        Right(
          (
            None,
            2,
            Some(
              Left(
                NetworkError.LeiosFetchInvalidReply(
                  LeiosFetchFault.TxsWrongSize(point, NonEmptyVector.one(1))
                )
              )
            )
          )
        )
      )
    )
  )

  /** Other bytes of the same size. */
  private def altered(tx: Bytes): Bytes =
    val bytes = tx.toArray
    Bytes.fromArray(bytes.updated(bytes.length - 1, (bytes.last ^ 1).toByte))

  private def isTxs(request: LeiosFetchRequest): Boolean = request match
    case _: LeiosFetchRequest.BlockTxs => true
    case _: LeiosFetchRequest.Block    => false

object LeiosWriteReceiptsSuite:
  /** A fiber begun, and its result if it has one. */
  final case class Begun[A](fiber: cats.effect.FiberIO[Unit], result: IO[Option[A]])

  /** A store that accepts writes while it has room, and lands those accepted when told to, each
    * confirmed but at the offsets [[unconfirmed]], and refused at [[wrongSize]], or failed with
    * [[failure]]; it refuses any while it has a [[refusal]].
    */
  final class Scripted(
      val written: Ref[IO, Int],
      accepted: Ref[IO, Vector[Deferred[IO, Unit]]],
      noRoom: Ref[IO, Option[Deferred[IO, Unit]]],
      val unconfirmed: Ref[IO, Set[Int]],
      val wrongSize: Ref[IO, Set[Int]],
      val failure: Ref[IO, Option[LeiosStoreError]],
      val refusal: Ref[IO, Option[LeiosStoreError]]
  ) extends UnexpectedLeiosStore("not a write"):
    /** Every write accepted so far lands. */
    def land: IO[Unit] = accepted.getAndSet(Vector.empty).flatMap(_.traverse_(_.complete(())))

    /** The write accepted first lands, as the writer takes them in order. */
    def landFirst: IO[Unit] =
      accepted
        .modify(waiting => (waiting.drop(1), waiting.headOption))
        .flatMap(_.traverse_(_.complete(())))

    /** The writer's queue is full from now on. */
    def full: IO[Unit] = Deferred[IO, Unit].flatMap(d => noRoom.set(Some(d)))

    override def scanCompleteEbClosuresNotOlderThanSlot(slot: Word64)(using
        Raise[IO, LeiosStoreError]
    ): IO[Vector[EbPoint]] = IO.pure(Vector.empty)

    override def trySubmit[R](write: LeiosWrite[R])(using
        Raise[IO, LeiosStoreError]
    ): IO[LeiosSubmission[IO, R]] =
      refusal.get.flatMap(_.traverse_(_.raise[IO, Unit])) *> noRoom.get.flatMap(
        _.fold(accept(write).map(LeiosSubmission.Accepted(_)))(_ => IO.pure(LeiosSubmission.Full()))
      )

    override def submit[R](write: LeiosWrite[R], poll: Poll[IO])(using
        Raise[IO, LeiosStoreError]
    ): IO[LeiosPromise[IO, R]] = noRoom.get.flatMap(_.traverse_(d => poll(d.get))) *> accept(write)

    private def accept[R](write: LeiosWrite[R]): IO[LeiosPromise[IO, R]] =
      Deferred[IO, Unit].flatMap(landed =>
        (written.update(_ + 1) *> accepted.update(_ :+ landed)).as(
          LeiosPromise(
            landed.get *> failure.get.flatMap(
              _.fold(receipt(write).map(_.asRight))(e => IO.pure(e.asLeft))
            )
          )
        )
      )

    private def receipt[R](write: LeiosWrite[R]): IO[R] =
      def left(left: Set[Int], refused: Set[Int]): R = write match
        case LeiosWrite.EbBody(_, _, _, txs) =>
          BodyWriteReceipt.BodyPresent(SortedSet.from(txs.keySet -- left))
        case LeiosWrite.Txs(_, txs) =>
          TxWriteReceipt.BodyPresent(
            SortedSet.from(txs.keySet -- left -- refused),
            SortedSet.from(txs.keySet & refused)
          )
      (unconfirmed.get, wrongSize.get).mapN(left)

  object Scripted:
    def create: IO[Scripted] =
      (
        Ref.of[IO, Int](0),
        Ref.of[IO, Vector[Deferred[IO, Unit]]](Vector.empty),
        Ref.of[IO, Option[Deferred[IO, Unit]]](None),
        Ref.of[IO, Set[Int]](Set.empty),
        Ref.of[IO, Set[Int]](Set.empty),
        Ref.of[IO, Option[LeiosStoreError]](None),
        Ref.of[IO, Option[LeiosStoreError]](None)
      ).mapN(new Scripted(_, _, _, _, _, _, _))
