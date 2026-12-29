// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosbudget

import cats.data.NonEmptyMap
import cats.data.NonEmptyVector
import cats.effect.{FiberIO, IO, Resource}
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import fs2.io.file.{Files, Path}
import scala.collection.immutable.{SortedMap, SortedSet}
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.{
  AcquiredFrom,
  AnnouncementFields,
  BytesSize,
  ElId,
  LeiosAcquisition,
  OfferedHalves,
  TxState
}
import xyz.kd5ujc.scarab.consensus.leios.fetch.{
  ArrivalBytes,
  BlockTxSources,
  FetchEvent,
  FetchRequest
}
import xyz.kd5ujc.scarab.consensus.leios.peerbudget.{BudgetOutstanding, EbFetchState}
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.node.leiosfetch.MemoryLeiosWriter
import xyz.kd5ujc.scarab.node.leiosfetch.RepliesFixture.*
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.protocol.{EbPoint, LeiosFetchFault}
import xyz.kd5ujc.scarab.storage.{
  InterruptedLeiosStore,
  LeiosEb,
  LeiosStoreError,
  LeiosStoreSuite,
  LeiosWrite
}

import BudgetReplies.Handled
import BudgetRig.{Context, context, mempoolOf, offsets}

/** What the node of cardano-node 12.0.0 does with a LeiosFetch answer and with an endorser block it
  * forged: the cases of `Test/Consensus/Leios/LeiosFetch/Replies.hs` of ouroboros-consensus
  * ea09ca5b under the names it gives them, over a Leios store on disk, and after them the cases
  * Scarab adds: the budget given back, the pre-validation offered, the store's failure and the
  * bodies whose write the store dropped.
  */
class BudgetRepliesSuite extends FailsOnUncaught:
  import BudgetRig.{otherPeer, peer}

  private val dirs = ResourceFunFixture(Files.forAsync[IO].tempDirectory)
  private val point = fixture.point

  private def over[A](dir: Path)(use: Context => IO[A]): IO[A] =
    stored(dir / "leios").use(context(_, point).flatMap(use))

  /** `answers`, each on a fiber of its own while `use` runs. However the case ends, what they wait
    * for at `gate` is let go and they are ended, before the store they write to is closed.
    */
  private def answering[A](gate: Hold)(answers: Vector[IO[Unit]])(
      use: Vector[FiberIO[Unit]] => IO[A]
  ): IO[A] =
    answers
      .traverse(answer => Resource.make(answer.start)(gate.release *> _.cancel))
      .use(use)

  dirs.test("the client emits a body's acquisition, then its closure's, once each is durable")(
    over(_)(ctx =>
      for
        _ <- ctx.receive(peer, fixture)
        body <- LeiosStoreSuite.ok(ctx.store.lookupEbBody(point))
        first <- ctx.notes
        request <- ctx.closureRequest(point)
        _ <- ctx.receiveTxs(peer, request, fixture.txs)
        both <- ctx.notes
        closure <- LeiosStoreSuite.ok(ctx.store.lookupEbClosure(point))
        after <- ctx.outstanding.read
        _ <- ctx.assertNoJobLeft(point)
      yield
        assertEquals(body, Some(fixture.eb.encoded))
        assertEquals(first, Vector(Note.Body(point)))
        assertEquals(both, Vector(Note.Body(point), Note.Closure(point)))
        assertEquals(closure.map(_.map(_._2)), Some(fixture.txs))
        assert(after.requestedBytesSizePerPeer.isEmpty)
        assert(after.requestedJobsPerPeer.isEmpty)
    )
  )

  dirs.test(
    "the client writes a body with the transactions the mempool holds, records them as validated, and acquires the closure if it holds them all"
  )(
    over(_) { initial =>
      val ctx = initial.copy(mempool = mempoolOf(fixture.txs, version(12)))
      for
        _ <- ctx.receive(peer, fixture)
        notes <- ctx.notes
        _ <- ctx.assertNoJobLeft(point)
        states <- fixture.txs.traverse(ctx.lookup)
        closure <- LeiosStoreSuite.ok(ctx.store.lookupEbClosure(point))
        events <- ctx.events.get
      yield
        assertEquals(notes, Vector(Note.Body(point), Note.Closure(point)))
        assertEquals(states, fixture.txs.map(_ => Some(TxState.Validated(version(12)))))
        assertEquals(closure.map(_.map(_._2)), Some(fixture.txs))
        assertEquals(
          events.collect { case FetchEvent.TxSources(_, sources, _) => sources },
          Vector(BlockTxSources(0, 2, 0))
        )
    }
  )

  dirs.test("the client fetches only the transactions of a body that the mempool does not hold")(
    over(_) { initial =>
      val ctx = initial.copy(mempool = mempoolOf(fixture.txs.drop(1), version(12)))
      for
        _ <- ctx.receive(peer, fixture)
        first <- ctx.notes
        request <- ctx.closureRequest(point)
        _ <- ctx.receiveTxs(peer, request, fixture.txs.take(1))
        both <- ctx.notes
      yield
        assertEquals(first, Vector(Note.Body(point)))
        assertEquals(offsets(request), Vector(0))
        assertEquals(both, Vector(Note.Body(point), Note.Closure(point)))
    }
  )

  dirs.test("the client disconnects a peer whose body has another hash")(
    over(_) { ctx =>
      val other = blockOf(5, ascii("another tx"))
      for
        asked <- ctx.requests(peer, OfferedHalves.Body(fixture.size), point)
        before <- ctx.outstanding.read
        result <- ctx.body(peer, fixture.request(other.size), other.eb.encoded)
        after <- ctx.outstanding.read
        notes <- ctx.notes
        arrivals <- ctx.blockArrivals
        woken <- ctx.woken
      yield
        assertEquals(asked.size, 1)
        assertEquals(result, Left(LeiosFetchFault.BodyHashMismatch(point, other.point.hash)))
        assertEquals(notes, Vector.empty)
        // refused before anything is accounted: the peer's end gives its request back
        assertEquals(after, before)
        assert(after.requestedBytesSizePerPeer.nonEmpty)
        assertEquals(arrivals, Vector((peer, point, ArrivalBytes.invalid(other.size))))
        assert(!woken, "nothing changed for the decision")
    }
  )

  dirs.test(
    "the client acquires a body only at its own point, even if the endorser block was announced at a newer point while it was being written"
  ) { dir =>
    val newer = point.copy(slot = slot(7))
    writing(dir)(BudgetRig.announced(_, newer)).flatMap(ctx =>
      (ctx.notes, ctx.fetching(newer)).mapN { (notes, fetching) =>
        assertEquals(notes, Vector(Note.Body(point)))
        assertEquals(fetching, Some(EbFetchState.NoBody))
      }
    )
  }

  dirs.test(
    "the client acquires nothing for a body whose point was pruned while it was being written, and fetches the endorser block again at a newer point"
  ) { dir =>
    val newer = point.copy(slot = slot(8))
    writing(dir)(o => BudgetRig.announced(o.prunedToImmTip(slot(6)), newer)).flatMap(ctx =>
      (ctx.notes, ctx.fetching(newer), ctx.fetching(point), ctx.blockArrivals).mapN {
        (notes, fetching, pruned, arrivals) =>
          assertEquals(notes, Vector.empty)
          assertEquals(fetching, Some(EbFetchState.NoBody))
          assertEquals(pruned, None)
          assertEquals(arrivals, Vector((peer, point, ArrivalBytes.evicted(fixture.size))))
      }
    )
  }

  /** The body answered, whose write waits while `meanwhile` changes the state. The arrival wakes
    * the decision, and so does the settlement, whatever it finds.
    */
  private def writing(dir: Path)(
      meanwhile: BudgetOutstanding[Int] => BudgetOutstanding[Int]
  ): IO[Context] =
    stored(dir / "leios").use(store =>
      for
        held <- hold
        ctx <- context(holdingBodies(store, held), point)
        arrived <- answering(held)(Vector(ctx.receive(peer, fixture)))(clients =>
          for
            _ <- held.awaitHeld(1)
            arrived <- ctx.woken
            _ <- ctx.outstanding.update(meanwhile)
            _ <- held.release
            _ <- clients.traverse_(_.joinWithNever).soon
          yield arrived
        )
        settled <- ctx.woken
      yield
        assert(arrived, "the arrival wakes the decision")
        assert(settled, "the settlement wakes the decision")
        ctx
    )

  dirs.test(
    "the client disconnects a peer whose transactions are not the sizes the endorser block declares, even if they add up to their job's size, without writing them"
  ) { dir =>
    val txs = Vector(ascii("tx zero"), ascii("tx one"), Bytes(Vector.fill(64 * 1024)('x'.toByte)))
    val declared = Vector(6L, 7L, 64L * 1024)
    val eb = LeiosStoreSuite.eb(
      NonEmptyVector.fromVectorUnsafe(
        txs.zip(declared).map((t, n) => LeiosEb.hashTx(t) -> word32(BytesSize.wrap(n)))
      )
    )
    val lying = blockOf(5, eb, txs)
    stored(dir / "leios").use(store =>
      for
        ctx <- context(store, lying.point)
        _ <- ctx.receive(peer, lying)
        request <- ctx.closureRequest(lying.point)
        (id, job) = request.jobs.head
        result <- ctx.transactions(
          peer,
          request.copy(jobs = NonEmptyMap.one(id, job)),
          txs.take(2)
        )
        notes <- ctx.notes
        held <- LeiosStoreSuite.ok(
          store.batchRetrieveTxs(lying.point, scala.collection.immutable.SortedSet(0, 1, 2))
        )
      yield
        assertEquals(request.jobs.length, 2)
        assertEquals(result, Left(LeiosFetchFault.JobCommitmentMismatch(lying.point, id)))
        assertEquals(notes, Vector(Note.Body(lying.point)))
        assert(held.isEmpty, "nothing is written")
    )
  }

  dirs.test(
    "the client takes a body of the right hash but not the offered size, emits its acquisition, and then disconnects the peer"
  )(
    over(_) { ctx =>
      val offered = fixture.size + BytesSize.wrap(1)
      for
        first <- ctx.body(peer, fixture.request(offered), fixture.eb.encoded)
        notes <- ctx.notes
        // checked last also of a body that is not wanted any more
        again <- ctx.body(otherPeer, fixture.request(offered), fixture.eb.encoded)
        body <- LeiosStoreSuite.ok(ctx.store.lookupEbBody(point))
      yield
        val fault =
          Left(LeiosFetchFault.BlockWrongSize(point, word32(offered), word32(fixture.size)))
        assertEquals(first, fault)
        assertEquals(again, fault)
        assertEquals(notes, Vector(Note.Body(point)))
        assertEquals(body, Some(fixture.eb.encoded))
    }
  )

  /** A body refused with `fault`: held with nothing to fetch, not cached, written or told of, its
    * request given back; the same bytes sent again are refused again.
    */
  private def refused(ctx: Context, block: Block, request: FetchRequest.Body)(
      fault: LeiosFetchFault => Boolean
  ): IO[Unit] =
    for
      asked <- ctx.requests(
        peer,
        OfferedHalves.Body(request.offeredSize),
        block.point
      )
      first <- ctx.body(peer, request, block.eb.encoded)
      _ <- ctx.assertNoJobLeft(block.point)
      again <- ctx.body(otherPeer, request, block.eb.encoded)
      notes <- ctx.notes
      body <- LeiosStoreSuite.ok(ctx.store.lookupEbBody(block.point))
      cached <- ctx.cache.snapshot
      after <- ctx.outstanding.read
      arrivals <- ctx.blockArrivals
    yield
      assertEquals(asked.size, 1)
      assert(first.left.exists(fault), s"$first")
      assert(again.left.exists(fault), s"$again")
      assertEquals(notes, Vector.empty)
      assertEquals(body, None)
      assert(cached.pointState.isEmpty)
      assert(after.requestedBytesSizePerPeer.isEmpty)
      assertEquals(
        arrivals,
        Vector(peer, otherPeer).map((_, block.point, ArrivalBytes.invalid(block.size)))
      )

  dirs.test(
    "the client disconnects a peer whose body is bigger than its point allows, without writing it, even if the peer also misreported its size"
  )(
    over(_) { ctx =>
      val most = fixture.size - BytesSize.wrap(1)
      refused(
        ctx,
        fixture,
        fixture.request(fixture.size + BytesSize.wrap(1), unbounded.copy(body = most))
      )(_ == LeiosFetchFault.BlockTooBig(point, word32(fixture.size), word32(most)))
    }
  )

  dirs.test(
    "the client disconnects a peer whose body references more transaction bytes than its point allows, without writing it"
  )(
    over(_) { ctx =>
      val most = fixture.closure - BytesSize.wrap(1)
      refused(
        ctx,
        fixture,
        fixture.request(bounds = unbounded.copy(txs = most))
      )(_ == LeiosFetchFault.ClosureTooBig(point, fixture.closure.toLong, word32(most)))
    }
  )

  private val largest: Long = fixture.txs.map(_.size.toLong).max

  dirs.test(
    "the client rejects a body referencing an oversized transaction before writing or caching it"
  )(
    over(_) { ctx =>
      val most = Word64.fromUnsigned(largest - 1)
      refused(
        ctx,
        fixture,
        fixture.request(bounds = unbounded.copy(referencedTx = most))
      )(_ == LeiosFetchFault.TxDefinitelyTooBig(point, Word64.fromUnsigned(largest), most))
    }
  )

  dirs.test("the client accepts a body referencing a transaction exactly at the size bound")(
    over(_) { ctx =>
      val bounds = unbounded.copy(referencedTx = Word64.fromUnsigned(largest))
      for
        result <- ctx.body(peer, fixture.request(bounds = bounds), fixture.eb.encoded)
        notes <- ctx.notes
        request <- ctx.closureRequest(point)
      yield
        assertEquals(result, Right(Handled.Done))
        assertEquals(notes, Vector(Note.Body(point)))
        assertEquals(offsets(request), Vector(0, 1))
    }
  )

  dirs.test(
    "the client disconnects a peer whose body has the requested hash but does not decode, without writing it"
  ) { dir =>
    val raw = ascii("not an endorser block")
    val at = EbPoint(slot(5), hashOf(raw))
    stored(dir / "leios").use(store =>
      for
        ctx <- context(store, at)
        result <- ctx.body(peer, FetchRequest.Body(at, sized(raw), unbounded), raw)
        notes <- ctx.notes
        _ <- ctx.assertNoJobLeft(at)
        body <- LeiosStoreSuite.ok(store.lookupEbBody(at))
      yield
        result match
          case Left(LeiosFetchFault.BlockUndecodable(p, _)) => assertEquals(p, at)
          case other => fail(s"not refused as undecodable: $other")
        assertEquals(notes, Vector.empty)
        assertEquals(body, None)
    )
  }

  /** What the client makes of these transactions as the reply to its request for the fixture's
    * closure (`replyToClosure`), and whether it gave the peer its bytes back.
    */
  private def replyToClosure(dir: Path, txs: Vector[Bytes])(
      expected: Int => LeiosFetchFault,
      refunded: Boolean
  ): IO[Unit] =
    over(dir)(ctx =>
      for
        _ <- ctx.receive(peer, fixture)
        request <- ctx.closureRequest(point)
        before <- ctx.outstanding.read
        result <- ctx.transactions(peer, request, txs)
        after <- ctx.outstanding.read
        arrivals <- ctx.txsArrivals
        closure <- LeiosStoreSuite.ok(ctx.store.lookupEbClosure(point))
      yield
        assertEquals(result, Left(expected(request.jobs.head._1)))
        assertEquals(after.requestedBytesSizePerPeer.isEmpty, refunded)
        // its jobs stay the peer's until its end releases them
        assertEquals(after.requestedJobsPerPeer, before.requestedJobsPerPeer)
        assertEquals(
          arrivals,
          Vector(
            (peer, point, ArrivalBytes.invalid(txs.map(sized).foldLeft(BytesSize.zero)(_ + _)))
          )
        )
        assertEquals(closure, None)
    )

  dirs.test("the client disconnects a peer that sends fewer transactions than requested")(
    replyToClosure(_, fixture.txs.take(1))(
      _ => LeiosFetchFault.TxsCountMismatch(point, 1, 2),
      refunded = false
    )
  )

  dirs.test(
    "the client disconnects a peer whose transactions for a job do not add up to that job's size"
  )(
    replyToClosure(_, fixture.txs.take(1) :+ ascii("tx one!"))(
      LeiosFetchFault.JobByteSizeMismatch(point, _),
      refunded = false
    )
  )

  dirs.test(
    "the client disconnects a peer whose transactions for a job do not hash to that job's commitment"
  )(
    replyToClosure(_, fixture.txs.take(1) :+ ascii("tx onf"))(
      LeiosFetchFault.JobCommitmentMismatch(point, _),
      refunded = true
    )
  )

  dirs.test(
    "of two replies with a body whose writes overlap, the client counts the bytes as needed only for the one that settles first"
  ) { dir =>
    stored(dir / "leios").use(store =>
      for
        held <- hold
        ctx <- context(holdingBodies(store, held), point)
        _ <- answering(held)(Vector(peer, otherPeer).map(ctx.receive(_, fixture)))(clients =>
          held.awaitHeld(2) *> held.release *> clients.traverse_(_.joinWithNever).soon
        )
        arrivals <- ctx.blockArrivals
        notes <- ctx.notes
      yield
        assertEquals(arrivals.map(_._1).toSet, Set(peer, otherPeer))
        assertEquals(
          arrivals.map(_._3).toSet,
          Set(ArrivalBytes.good(fixture.size), ArrivalBytes.extra(fixture.size))
        )
        assertEquals(notes, Vector(Note.Body(point)))
    )
  }

  dirs.test("the client counts a body that arrives once its point holds it as redundant")(
    over(_)(ctx =>
      for
        _ <- ctx.receive(peer, fixture)
        settled <- ctx.outstanding.read
        _ <- ctx.receive(otherPeer, fixture)
        after <- ctx.outstanding.read
        arrivals <- ctx.blockArrivals
        notes <- ctx.notes
      yield
        assertEquals(
          arrivals,
          Vector(
            (peer, point, ArrivalBytes.good(fixture.size)),
            (otherPeer, point, ArrivalBytes.extra(fixture.size))
          )
        )
        assertEquals(after, settled)
        assertEquals(notes, Vector(Note.Body(point)))
    )
  )

  /** `cancelThenAcquireAgain`: the settling thread cancelled as it tells of the closure, before the
    * state is changed, and the same acquired again. Neither the state nor what was told of it is
    * lost or repeated.
    */
  private def cancelled(dir: Path, block: Block)(
      acquire: Context => IO[Int => IO[Unit]]
  ): IO[Unit] =
    stored(dir / "leios").use(store =>
      for
        untold <- IO.ref(true)
        base <- context(store, block.point)
        ctx = base.copy(emitting = _.traverse_ {
          case LeiosAcquisition.EbTxs(_)       => untold.getAndSet(false).ifM(IO.canceled, IO.unit)
          case LeiosAcquisition.Eb(_, _, _, _) => IO.unit
        })
        again <- acquire(ctx)
        // cancelled with the test too, before the store it writes to is closed
        settled <- Resource.make(again(peer).start)(_.cancel).use(_.join.soon)
        between <- ctx.notes
        _ <- ctx.assertNoJobLeft(block.point)
        _ <- again(otherPeer)
        after <- ctx.notes
        _ <- ctx.assertNoJobLeft(block.point)
      yield
        assert(settled.isCanceled, s"$settled")
        assertEquals(between, Vector(Note.Body(block.point), Note.Closure(block.point)))
        assertEquals(after, between)
    )

  dirs.test(
    "the client emits a body's and its closure's acquisitions once, even if the settling thread is cancelled and another peer replies"
  )(
    cancelled(_, fixture)(ctx =>
      IO.pure(ctx.copy(mempool = mempoolOf(fixture.txs, version(12))).receive(_, fixture))
    )
  )

  dirs.test(
    "the client emits a closure's acquisition once, even if the transaction settling thread is cancelled and another peer replies"
  )(
    cancelled(_, fixture)(ctx =>
      ctx.receive(peer, fixture) *> ctx
        .closureRequest(point)
        .map(request => ctx.receiveTxs(_, request, fixture.txs))
    )
  )

  dirs.test(
    "the client emits a forged block's acquisitions once, even if the settling thread is cancelled and the block is acquired again"
  )(cancelled(_, forgedBlock)(ctx => IO.pure(_ => ctx.forge(forged))))

  dirs.test(
    "of two replies with a closure's transactions whose writes overlap, the client counts the bytes as needed only for the one that settles first"
  ) { dir =>
    stored(dir / "leios").use(store =>
      for
        held <- hold
        ctx <- context(holdingTxs(store, held), point)
        _ <- ctx.receive(peer, fixture)
        request <- ctx.closureRequest(point)
        _ <- answering(held)(
          Vector(peer, otherPeer).map(ctx.receiveTxs(_, request, fixture.txs))
        )(clients => held.awaitHeld(2) *> held.release *> clients.traverse_(_.joinWithNever).soon)
        arrivals <- ctx.txsArrivals
        notes <- ctx.notes
      yield
        assertEquals(arrivals.map(_._1).toSet, Set(peer, otherPeer))
        assertEquals(notes, Vector(Note.Body(point), Note.Closure(point)))
        // each transaction is needed once and redundant once, whichever answer recorded it first
        assertEquals(
          arrivals
            .map(_._3)
            .foldLeft(cats.Monoid[ArrivalBytes].empty)(cats.Monoid[ArrivalBytes].combine),
          cats
            .Monoid[ArrivalBytes]
            .combine(ArrivalBytes.good(fixture.closure), ArrivalBytes.extra(fixture.closure))
        )
    )
  }

  dirs.test("the client counts transactions for a point pruned meanwhile as evicted")(
    over(_)(ctx =>
      for
        _ <- ctx.receive(peer, fixture)
        request <- ctx.closureRequest(point)
        _ <- ctx.outstanding.update(_.prunedToImmTip(slot(6)))
        _ <- ctx.receiveTxs(peer, request, fixture.txs)
        arrivals <- ctx.txsArrivals
        notes <- ctx.notes
        after <- ctx.outstanding.read
      yield
        assertEquals(arrivals, Vector((peer, point, ArrivalBytes.evicted(fixture.closure))))
        assertEquals(notes, Vector(Note.Body(point)))
        assert(after.requestedBytesSizePerPeer.isEmpty)
        assert(after.requestedJobsPerPeer.isEmpty)
    )
  )

  /** `acquireSharing`: the fixture's closure acquired, then `between`, then an endorser block at a
    * newer point that references the fixture's second transaction and one of its own, whose closure
    * a peer serves: the offsets asked for.
    */
  private def acquireSharing(dir: Path)(between: (Context, EbPoint) => IO[Unit]): IO[Vector[Int]] =
    val sharing = blockOf(6, ascii("tx one"), ascii("tx two"))
    over(dir)(ctx =>
      for
        _ <- ctx.outstanding.update(BudgetRig.announced(_, sharing.point))
        _ <- ctx.receive(peer, fixture)
        request <- ctx.closureRequest(point)
        _ <- ctx.receiveTxs(peer, request, fixture.txs)
        _ <- between(ctx, sharing.point)
        _ <- ctx.receive(peer, sharing)
        next <- ctx.closureRequest(sharing.point)
        _ <- ctx.receiveTxs(peer, next, offsets(next).map(sharing.txs))
        notes <- ctx.notes
        closure <- LeiosStoreSuite.ok(ctx.store.lookupEbClosure(sharing.point))
      yield
        assertEquals(
          notes,
          Vector(point, sharing.point).flatMap(p => Vector(Note.Body(p), Note.Closure(p)))
        )
        assertEquals(closure.map(_.map(_._2)), Some(sharing.txs))
        offsets(next)
    )

  dirs.test(
    "the client copies into a body's write the transactions another point holds, and fetches only the rest"
  )(acquireSharing(_)((_, _) => IO.unit).map(assertEquals(_, Vector(1))))

  dirs.test(
    "the client fetches all of a body's transactions once the point holding some of them leaves the LeiosTxCache"
  )(
    acquireSharing(_)((ctx, next) => ctx.cache.evictOlderThan(next.slot))
      .map(assertEquals(_, Vector(0, 1)))
  )

  private def overForged[A](dir: Path)(use: Context => IO[A]): IO[A] =
    stored(dir / "leios").use(context(_, forgedBlock.point).flatMap(use))
  private val both: Vector[Note] =
    Vector(Note.Body(forgedBlock.point), Note.Closure(forgedBlock.point))

  dirs.test(
    "the client acquires the closure of an endorser block the node forged at a point whose body it already held, without acquiring the body again"
  )(
    overForged(_)(ctx =>
      for
        _ <- ctx.receive(peer, forgedBlock)
        first <- ctx.notes
        _ <- ctx.forge(forged)
        after <- ctx.notes
      yield
        assertEquals(first, both.take(1))
        assertEquals(after, both)
    )
  )

  dirs.test(
    "the client emits nothing more for an endorser block the node forged again at a point whose closure it already acquired"
  )(
    overForged(_)(ctx =>
      for
        _ <- ctx.forge(forged)
        first <- ctx.notes
        acquired <- ctx.acquisitions.get
        states <- forgedBlock.txs.traverse(ctx.lookup)
        _ <- ctx.forge(forged)
        again <- ctx.notes
        _ <- ctx.assertNoJobLeft(forgedBlock.point)
        closure <- LeiosStoreSuite.ok(ctx.store.lookupEbClosure(forgedBlock.point))
      yield
        assertEquals(first, both)
        assertEquals(again, both)
        assertEquals(
          acquired.collect { case LeiosAcquisition.Eb(_, size, bytes, from) =>
            (size, bytes, from)
          },
          Vector(
            (forgedBlock.size, BigInt(forgedBlock.closure.toLong), AcquiredFrom.Forged)
          )
        )
        assertEquals(states, forgedBlock.txs.map(_ => Some(TxState.Validated(version(12)))))
        assertEquals(closure.map(_.map(_._2)), Some(forgedBlock.txs))
    )
  )

  dirs.test(
    "the client counts transactions a peer sends after the node's own forge acquired them as redundant, and acquires nothing more"
  )(
    overForged(_)(ctx =>
      for
        _ <- ctx.receive(peer, forgedBlock)
        request <- ctx.closureRequest(forgedBlock.point)
        _ <- ctx.forge(forged)
        _ <- ctx.receiveTxs(peer, request, forgedBlock.txs)
        arrivals <- ctx.txsArrivals
        notes <- ctx.notes
      yield
        assertEquals(
          arrivals,
          Vector((peer, forgedBlock.point, ArrivalBytes.extra(forgedBlock.closure)))
        )
        assertEquals(notes, both)
    )
  )

  // Scarab's own cases

  dirs.test("a request late for a pruned point retires none of the jobs of the newer point")(
    over(_) { ctx =>
      val newer = fixture.at(8)
      for
        _ <- ctx.receive(peer, fixture)
        stale <- ctx.closureRequest(point)
        _ <- ctx.outstanding.update(o =>
          BudgetRig.announced(o.prunedToImmTip(slot(6)), newer.point)
        )
        asked <- ctx.requests(peer, OfferedHalves.Body(newer.size), newer.point)
        _ <- ctx.receive(peer, newer)
        // the newer point's one job has the id of the one still owed at the pruned point
        _ <- ctx.receiveTxs(peer, stale, fixture.txs)
        _ <- ctx.assertJobsLeft(newer.point)
        fresh <- ctx.closureRequest(newer.point)
        _ <- ctx.receiveTxs(peer, fresh, fixture.txs)
        notes <- ctx.notes
        after <- ctx.outstanding.read
      yield
        assertEquals(asked.size, 1)
        assertEquals(fresh.jobs.keys, stale.jobs.keys)
        assertEquals(
          notes,
          Vector(Note.Body(point), Note.Body(newer.point), Note.Closure(newer.point))
        )
        assert(after.requestedBytesSizePerPeer.isEmpty)
        assert(after.requestedJobsPerPeer.isEmpty)
    }
  )

  dirs.test("a body's age runs from its announcement's onset until it is told")(
    over(_) { base =>
      val ctx = base.copy(now = 9.seconds)
      val at = point.copy(slot = slot(7))
      for
        _ <- ctx.outstanding.update(
          _.announced(
            AnnouncementFields(ElId(at.slot, electee), at.hash, fixture.size),
            Some(7.seconds)
          )._1
        )
        _ <- ctx.receive(peer, fixture.at(7))
        request <- ctx.closureRequest(at)
        _ <- ctx.receiveTxs(peer, request, fixture.txs)
        events <- ctx.events.get
      yield assertEquals(
        events.collect {
          case FetchEvent.BlockAcquired(p, age)    => (Note.Body(p), age)
          case FetchEvent.BlockTxsAcquired(p, age) => (Note.Closure(p), age)
        },
        Vector((Note.Body(at), Some(2.seconds)), (Note.Closure(at), Some(2.seconds)))
      )
    }
  )

  dirs.test("a reply's transactions are offered for pre-validation once their write landed")(
    over(_)(base =>
      for
        seen <- IO.ref(Vector.empty[(EbPoint, Vector[Int], Boolean, Boolean)])
        ctx = base.copy(prevalidate =
          Some((at, offered) =>
            (
              LeiosStoreSuite.ok(base.store.lookupEbClosure(at)),
              offered.traverse((_, _, raw) => base.lookup(raw))
            ).flatMapN((closure, states) =>
              seen.update(
                _ :+ (
                  at,
                  offered.map(_._1),
                  closure.isDefined,
                  states.forall(_ == Some(TxState.Inserted(())))
                )
              )
            )
          )
        )
        _ <- ctx.receive(peer, fixture)
        request <- ctx.closureRequest(point)
        _ <- ctx.receiveTxs(peer, request, fixture.txs)
        offered <- seen.get
      yield assertEquals(offered, Vector((point, Vector(0, 1), true, true)))
    )
  )

  dirs.test("transactions are settled as their write commits, with no receipt read")(dir =>
    stored(dir / "leios").use(store =>
      for
        ctx <- context(
          landing(
            store
          )(
            [R] =>
              (write: LeiosWrite[R], land: IO[R]) =>
                write match
                  // the reference's `writeTxs` resolves with nothing once the insert is done
                  case LeiosWrite.EbBody(_, _, _, _) | LeiosWrite.Txs(_, _) =>
                    IO.raiseError[R](new AssertionError("a receipt was asked for"))
                  case LeiosWrite.EbBodyOffsets(_, _, _, _) | LeiosWrite.TxsLanded(_, _) => land
          ),
          point
        )
        _ <- ctx.receive(peer, fixture)
        request <- ctx.closureRequest(point)
        _ <- ctx.receiveTxs(peer, request, fixture.txs)
        whole <- LeiosStoreSuite.ok(store.lookupEbClosure(point))
        notes <- ctx.notes
      yield
        assertEquals(whole.map(_.map(_._2)), Some(fixture.txs))
        assertEquals(notes, Vector(Note.Body(point), Note.Closure(point)))
    )
  )

  test("the store's failure is the node's: the handling stops and settles nothing") {
    for
      ctx <- context(BudgetFailingStore(LeiosStoreError.Closed), point)
      result <- ctx.body(peer, fixture)
      failures <- ctx.failures.get
      notes <- ctx.notes
      fetching <- ctx.fetching(point)
    yield
      assertEquals(result, Right(Handled.Stopped(LeiosStoreError.Closed)))
      assertEquals(failures, Vector(LeiosStoreError.Closed))
      assertEquals(notes, Vector.empty)
      assertEquals(fetching, Some(EbFetchState.NoBody))
  }

  test("a body whose write the store dropped is acquired with every transaction to fetch") {
    // the reference's store answers such a write with no offset, and its client settles on that
    TestControl.executeEmbed(
      for
        store <- MemoryLeiosWriter.create(passed = _ => true)
        base <- context(store, point)
        ctx = base.copy(mempool = mempoolOf(fixture.txs, version(12)))
        _ <- ctx.receive(peer, fixture)
        notes <- ctx.notes
        request <- ctx.closureRequest(point)
        _ <- ctx.receiveTxs(peer, request, fixture.txs)
        after <- ctx.notes
      yield
        assertEquals(notes, Vector(Note.Body(point)))
        assertEquals(offsets(request), Vector(0, 1))
        assertEquals(after, Vector(Note.Body(point), Note.Closure(point)))
    )
  }

  dirs.test(
    "a client cancelled while its write is under way settles nothing, and the write lands"
  )(dir =>
    // the gate opens before the store closes, however the case ends: closing waits for the writer
    val held = Resource.make(IO.deferred[Unit])(_.complete(()).void)
    (stored(dir / "leios"), held).tupled.use((store, gate) =>
      for
        accepted <- IO.deferred[Unit]
        // the store's writer is held at another write, behind which the client's is queued
        busy = InterruptedLeiosStore(store, committed = gate.get)
        ahead = blockOf(3, ascii("ahead of it"))
        _ <- LeiosStoreSuite.ok(
          IO.uncancelable(
            busy.submit(LeiosWrite.EbBody(ahead.point, ahead.eb, Vector.empty, SortedMap.empty), _)
          )
        )
        ctx <- context(
          InterruptedLeiosStore(store, accepted = accepted.complete(()).void),
          point
        )
        // ended with the case too, before the store it writes to is closed
        (ended, before) <- Resource
          .make(ctx.receive(peer, fixture).start)(gate.complete(()) *> _.cancel)
          .use(client =>
            // the cancellation waits for the client, which a timeout of it would wait for too
            accepted.get.soon *> Resource
              .make(client.cancel.start)(gate.complete(()) *> _.joinWithNever)
              .surround(
                client.join.soon.product(LeiosStoreSuite.ok(store.lookupEbBody(point)))
              )
          )
        _ <- gate.complete(())
        _ <- LeiosStoreSuite.ok(store.flush).soon
        after <- LeiosStoreSuite.ok(store.lookupEbBody(point))
        notes <- ctx.notes
        fetching <- ctx.fetching(point)
        asked <- ctx.requests(otherPeer, OfferedHalves.Body(fixture.size), point)
      yield
        assert(ended.isCanceled, s"$ended")
        assertEquals(before, None)
        assertEquals(after, Some(fixture.eb.encoded))
        assertEquals(notes, Vector.empty)
        assertEquals(fetching, Some(EbFetchState.NoBody))
        assertEquals(asked.map(_.point), Vector(point), "it is fetched again")
    )
  )

  dirs.test(
    "a promotion that passes the point once a body's write has committed leaves nothing to fetch of what the write stored"
  )(dir =>
    // the reference's writer answers with the offsets of the write itself (`WriteEbBody`,
    // `Storage/LeiosDB/Impl/SQLite.hs:272-275` at ea09ca5b)
    stored(dir / "leios").use(store =>
      for
        base <- context(
          InterruptedLeiosStore(store, committed = store.promoteToImmutable(slot(6), Vector.empty)),
          point
        )
        ctx = base.copy(mempool = mempoolOf(fixture.txs, version(12)))
        _ <- ctx.receive(peer, fixture)
        notes <- ctx.notes
        _ <- ctx.assertNoJobLeft(point)
        states <- fixture.txs.traverse(ctx.lookup)
      yield
        assertEquals(notes, Vector(Note.Body(point), Note.Closure(point)))
        assertEquals(states, fixture.txs.map(_ => Some(TxState.Validated(version(12)))))
    )
  )

  test(
    "of the peers that sent one body, only the answer settled first divides its misses in jobs"
  ) {
    TestControl.executeEmbed(
      for
        walks <- IO(new java.util.concurrent.atomic.AtomicInteger(0))
        held <- hold
        store <- MemoryLeiosWriter.create(
          landing = _ => held.pass,
          confirming = BudgetRepliesSuite.Walked(_, () => walks.incrementAndGet(): Unit)
        )
        ctx <- context(store, point)
        _ <- answering(held)(Vector(peer, otherPeer, 2, 3).map(ctx.receive(_, fixture)))(clients =>
          held.awaitHeld(clients.size) *> held.release *> clients.traverse_(_.joinWithNever)
        )
        notes <- ctx.notes
        walked <- IO(walks.get)
      yield
        assertEquals(notes, Vector(Note.Body(point)))
        assertEquals(walked, 1)
    )
  }

object BudgetRepliesSuite:
  /** The offsets `held`, telling `walk` of each walk over them, which taking them from a body's
    * references makes.
    */
  private final class Walked(held: SortedSet[Int], walk: () => Unit) extends SortedSet[Int]:
    def iterator: Iterator[Int] =
      walk()
      held.iterator
    def ordering: Ordering[Int] = held.ordering
    def contains(offset: Int): Boolean = held.contains(offset)
    def iteratorFrom(start: Int): Iterator[Int] = held.iteratorFrom(start)
    def incl(offset: Int): SortedSet[Int] = held.incl(offset)
    def excl(offset: Int): SortedSet[Int] = held.excl(offset)
    def rangeImpl(from: Option[Int], until: Option[Int]): SortedSet[Int] =
      held.rangeImpl(from, until)
