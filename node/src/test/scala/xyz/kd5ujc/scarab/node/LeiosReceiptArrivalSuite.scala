// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.data.{NonEmptyMap, NonEmptyVector}
import cats.effect.{Deferred, IO, Resource}
import cats.effect.std.Queue
import cats.mtl.Raise
import cats.syntax.all.*
import fs2.io.file.{Files, Path}
import scala.collection.immutable.{SortedMap, SortedSet}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.LeiosOrders.given
import xyz.kd5ujc.scarab.consensus.leios.fetch.{ElectionFocus, LeiosVotingHorizon}
import xyz.kd5ujc.scarab.consensus.leios.{
  AcquiredFrom,
  AnnouncementFields,
  BytesSize,
  EbBounds,
  EbFetchState,
  ElId,
  IsBigLedgerPeer,
  LeiosAcquisition,
  LeiosFetchRequest,
  LeiosFetchStaticEnv,
  LeiosJobId,
  LeiosJobPool,
  LeiosOutstanding,
  OfferedHalves,
  PeerOffer,
  StdGen,
  TxState,
  VersionWord16
}
import xyz.kd5ujc.scarab.ledger.era.Version
import xyz.kd5ujc.scarab.ledger.era.rules.DijkstraClosure
import xyz.kd5ujc.scarab.network.{FailsOnUncaught, NetworkError, Peers}
import xyz.kd5ujc.scarab.node.forge.ForgedLeiosEb
import xyz.kd5ujc.scarab.node.leiosfetch.{FetchKernel, WriteReceipts}
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint, LeiosFetchFault, LeiosTxHash}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.storage.{
  BodyWriteReceipt,
  LandingLeiosStore,
  LeiosEb,
  LeiosStore,
  LeiosStoreError,
  LeiosStoreLocks,
  LeiosStoreSuite,
  LeiosWrite,
  RocksLeiosStore,
  TxWriteReceipt,
  writeEbBody
}

import Peers.typed

/** What an answer, and an endorser block of the node's own forge, become by what the store confirms
  * of their write: the cases of
  * `ouroboros-consensus-diffusion/test/consensus-test/Test/Consensus/Leios/LeiosFetch/Replies.hs`
  * (ouroboros-consensus ee9649b0) that turn on a receipt, under the names it gives them, and one of
  * transactions refused for their size, which has none there. [[LeiosFetchArrivalSuite]] has the
  * others.
  *
  * A store that says something else than what it wrote stands in where the reference replaces the
  * writer's receipt; the unavailable points are real ones, which a promotion passed. Where the
  * reference has a point `ReceivingFromForge` while the forge writes, which the fetch logic here
  * does not know yet (#1809), the point is tracked as an announcement or a peer left it.
  */
class LeiosReceiptArrivalSuite extends FailsOnUncaught:
  import LeiosStoreSuite.{allowing, ok, slot}

  private type Id = LeiosPeerLifetimeId[Int]

  private val dirs = ResourceFunFixture(Files.forAsync[IO].tempDirectory)
  private val peer: Id = LeiosPeerLifetimeId(1, 0L)
  private val issuer = Bytes(Vector.fill(28)(5.toByte))
  private val protVer = VersionWord16.toVersionWord16(Version.lit(12))

  // the `fixture`: two transactions, here of the public testnet's chain, as the forge takes whole
  // ones, at slot 5
  private lazy val forged: ForgedLeiosEb =
    import xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraCorpus
    val closure = DijkstraCorpus.chainContextCases
      .map(j => DijkstraCorpus.hex(DijkstraCorpus.str(j, "bytes")))
      .flatMap(DijkstraClosure.deserializeTxForLeios(_).toOption)
      .distinct
      .take(2)
    ForgedLeiosEb.forge(
      BigInt(5),
      protVer,
      NonEmptyVector.fromVector(closure.toVector).getOrElse(fail("no transaction"))
    )
  private lazy val eb = forged.body
  private lazy val txs = forged.closure.toVector.map(_._2)
  private lazy val hashes = forged.closure.toVector.map(_._1)
  private def at(n: Long): EbPoint = EbPoint(slot(n), forged.point.hash)
  private lazy val point = forged.point
  private lazy val election = ElId(point.slot, issuer)

  private def size(of: LeiosEb): BytesSize = BytesSize.wrap(of.encodedSize)
  private def acquiredBody(from: AcquiredFrom): LeiosAcquisition =
    LeiosAcquisition.Eb(point, size(eb), BigInt(txs.map(_.size).sum), from)
  private lazy val fetchedBody = acquiredBody(AcquiredFrom.Fetched(None))
  private lazy val acquiredClosure = LeiosAcquisition.EbTxs(point)

  /** The state that tracks the point and fetches its endorser block, or that of `focus`. */
  private def tracking(focus: EbHash = point.hash): LeiosOutstanding[Id] =
    LeiosOutstanding
      .empty[Id](StdGen.mk(0), slot(0))
      .recordReferencedPoint(point, None)
      .focusElectionIfUnfocused(election, focus)

  private lazy val bodyRequest = new LeiosFetchRequest.Block(
    point,
    size(eb),
    EbBounds(BytesSize.wrap(0xffffffffL), BytesSize.wrap(0xffffffffL), Word64.fromUnsigned(-1L))
  )

  private final case class Rig(
      arrival: LeiosFetchArrival[IO, Int],
      shared: LeiosFetchShared[IO, Int],
      acquisitions: Queue[IO, LeiosAcquisition]
  ):
    /** What was acquired since the last reading, oldest first. */
    def acquired: IO[Vector[LeiosAcquisition]] = acquisitions.tryTakeN(None).map(_.toVector)

    /** The answer handled, and its write settled or failed: what the handler said, else the fault
      * its receipt found.
      */
    def block(
        id: Id,
        request: LeiosFetchRequest.Block,
        bytes: Bytes
    ): IO[Either[NetworkError, Unit]] = typed(arrival.block(id, request, bytes)) <* fatal

    def blockTxs(
        id: Id,
        request: LeiosFetchRequest.BlockTxs,
        sent: Vector[Bytes]
    ): IO[Either[NetworkError, Unit]] =
      typed(
        LeiosFetchArrival.endedByFault[IO, Unit](late =>
          arrival.blockTxs(id, request, sent, late) <* fatal
        )
      )

    /** Once nothing is left to settle or the node's receipts failed, their failure. */
    def fatal: IO[Option[LeiosStoreError]] = shared.receipts.quiescent.flatMap(_.traverse {
      case WriteReceipts.Fault.Storage(cause) => IO.pure(cause)
      case WriteReceipts.Fault.Defect(cause)  => IO.raiseError(cause)
    })

    def sendBody: IO[Either[NetworkError, Unit]] =
      block(peer, bodyRequest, eb.encoded)

    def sendTxs(
        request: LeiosFetchRequest.BlockTxs,
        sent: Vector[Bytes] = txs
    ): IO[Either[NetworkError, Unit]] = blockTxs(peer, request, sent)

    def forge: IO[Unit] =
      LeiosFetchKernel.registered(
        shared,
        LeiosAnnouncementToFocus(AnnouncementFields(election, point.hash, size(eb)), None)
      ) *> arrival.forged(election, forged) *> fatal.void

    /** One request for every job left at the point (`closureRequest`). */
    def closureRequest: IO[LeiosFetchRequest.BlockTxs] =
      shared.outstanding.get.map { o =>
        val pool = jobs(o).getOrElse(fail("fixture body not acquired"))
        NonEmptyMap
          .fromMap(
            SortedMap.from(txs.indices.flatMap(i => pool.lookup(LeiosJobId(i)).map(i -> _)))
          )
          .fold(fail("no pending fixture jobs"))(new LeiosFetchRequest.BlockTxs(point, _))
      }

    def prune(to: Long): IO[Unit] = shared.outstanding.update(_.prunedToImmTip(slot(to)))

    /** Where the cache knows the endorser block's transactions to be held, and as what. */
    def cached: IO[(SortedSet[Int], Vector[Option[LeiosTxCache.State]])] =
      (
        shared.txCache.insertBody(at(9), eb).map((_, located) => located.keySet.to(SortedSet)),
        shared.txCache.lookup.map(look => hashes.map(look))
      ).tupled

  private val uncached = (SortedSet.empty[Int], Vector(None, None))

  private def jobs(o: LeiosOutstanding[Id]): Option[LeiosJobPool] =
    o.ebState.get(point).map(_.fetch).flatMap {
      case EbFetchState.BodyAcquired(pool) => Some(pool)
      case EbFetchState.NoBody             => None
    }

  /** The fetch of one peer over `store`, with a job for each transaction. */
  private def rig(
      store: LeiosStore[IO],
      initial: LeiosOutstanding[Id] = tracking(),
      mempool: LeiosMempoolTxs[IO] = LeiosMempoolTxs.none[IO],
      prevalidate: Option[(EbPoint, Vector[(Int, LeiosTxHash, Bytes)]) => IO[Unit]] = None
  ): IO[Rig] =
    for
      cache <- LeiosTxCache.create[IO]
      acquisitions <- LeiosAcquisitions.create[IO]
      subscription <- acquisitions.subscribed
      shared <- LeiosFetchShared.create[IO, Int](initial, cache, acquisitions)
    yield Rig(
      LeiosFetchArrival(
        shared,
        store,
        LeiosFetchStaticEnv.demo.copy(maxJobTxCount = 1),
        mempool,
        prevalidate
      ),
      shared,
      subscription
    )

  private def stored(dir: Path): Resource[IO, RocksLeiosStore[IO]] =
    LeiosStoreLocks
      .resource[IO]
      .flatMap(locks => allowing(RocksLeiosStore.resource[IO](dir / "leios", locks)))

  /** Promotion passes the point and leaves it out, and a collection takes it. */
  private def retire(store: LeiosStore[IO]): IO[Unit] =
    ok(store.promoteToImmutable(slot(6), Vector.empty) *> store.garbageCollect)

  /** The point tracked with nothing left to fetch, and no transaction of it cached
    * (`assertRetired`).
    */
  private def assertRetired(r: Rig): IO[Unit] =
    (r.shared.outstanding.get, r.cached, r.fatal).mapN { (o, cached, fatal) =>
      assertEquals(jobs(o).map(_.isEmpty), Some(true), "no repeated obsolete fetches")
      assertEquals(cached, uncached)
      assertEquals(fatal, None)
    }

  /** A store that does its writes and then tells `body` and `txs` of them. */
  private final class Telling(
      underlying: LeiosStore[IO],
      body: BodyWriteReceipt => IO[BodyWriteReceipt] = IO.pure,
      txs: TxWriteReceipt => IO[TxWriteReceipt] = IO.pure
  ) extends LandingLeiosStore(underlying):
    def landing[R](write: LeiosWrite[R])(land: IO[R])(using Raise[IO, LeiosStoreError]): IO[R] =
      write match
        case LeiosWrite.EbBody(_, _, _, _) => land.flatMap(body)
        case LeiosWrite.Txs(_, _)          => land.flatMap(txs)

  dirs.test("absent body receipt retires work without acquisition or locations") { dir =>
    stored(dir).use(store =>
      for
        _ <- retire(store)
        r <- rig(store)
        result <- r.sendBody
        acquired <- r.acquired
        _ <- assertRetired(r)
      yield
        assertEquals(result, Right(()), "the peer is not at fault")
        assertEquals(acquired, Vector.empty)
    )
  }

  dirs.test("absent tx target retires jobs without closure acquisition") { dir =>
    stored(dir).use(store =>
      for
        r <- rig(store)
        _ <- r.sendBody
        request <- r.closureRequest
        _ <- retire(store)
        result <- r.sendTxs(request)
        acquired <- r.acquired
        _ <- assertRetired(r)
      yield
        assertEquals(result, Right(()), "the peer is not at fault")
        assertEquals(acquired, Vector(fetchedBody))
    )
  }

  // the point is pruned while the forge's write is under way, whatever the store then says of it
  Vector(
    "retired forged callbacks cannot recreate coverage" -> None,
    "retired forged partial callbacks are ignored before classification" ->
      Some(BodyWriteReceipt.BodyPresent(SortedSet(0))),
    "retired forged unavailable callbacks cannot recreate state" ->
      Some(BodyWriteReceipt.BodyUnavailable)
  ).foreach((name, replacement) =>
    dirs.test(name) { dir =>
      stored(dir).use(store =>
        for
          written <- Deferred[IO, IO[Unit]]
          r <- rig(
            Telling(store, body = receipt => written.get.flatten.as(replacement.getOrElse(receipt)))
          )
          _ <- written.complete(r.prune(6))
          _ <- r.forge
          acquired <- r.acquired
          after <- r.shared.outstanding.get
          fatal <- r.fatal
          cached <- r.cached
        yield
          assertEquals(acquired, Vector.empty)
          assert(after.ebState.isEmpty)
          assertEquals(fatal, None)
          assertEquals(cached, uncached, "no transaction of it is published")
      )
    }
  )

  dirs.test("a forge at a point already pruned is neither cached nor written") { dir =>
    // the worker reads the pruned slot before it submits the write (`submitForge`,
    // `Kernel.hs:660-673` at ee9649b0)
    stored(dir).use(store =>
      for
        r <- rig(store)
        _ <- r.prune(6)
        before <- r.shared.txCache.snapshot
        _ <- r.forge
        after <- r.shared.txCache.snapshot
        body <- ok(store.lookupEbBody(point))
        acquired <- r.acquired
        state <- r.shared.outstanding.get
        fatal <- r.fatal
      yield
        assertEquals(after, before, "nothing is cached")
        assertEquals(body, None, "nothing is written")
        assertEquals(acquired, Vector.empty)
        assert(state.ebState.isEmpty)
        assertEquals(fatal, None)
    )
  }

  dirs.test("incomplete forged confirmation is a supervised local invariant failure") { dir =>
    stored(dir).use(store =>
      for
        r <- rig(
          Telling(store, body = _ => IO.pure(BodyWriteReceipt.BodyPresent(SortedSet(0))))
        )
        _ <- r.forge
        fatal <- r.fatal
        acquired <- r.acquired
        cached <- r.cached
      yield
        assertEquals(fatal.toVector, Vector(LeiosStoreError.ForgedWriteIncomplete(point, 2, 1)))
        assertEquals(acquired, Vector.empty)
        assertEquals(cached, uncached)
    )
  }

  // --- forged backend confirmations ---

  private val validated = Vector.fill(2)(Some(TxState.Validated(protVer)))
  private lazy val acquiredForged = Vector(acquiredBody(AcquiredFrom.Forged), acquiredClosure)

  /** The forge's endorser block is held at its point, its transactions cached as validated. */
  private def assertHeld(r: Rig): IO[Unit] =
    (r.shared.outstanding.get, r.cached).mapN { (o, cached) =>
      assertEquals(jobs(o).map(_.isEmpty), Some(true))
      assertEquals(cached, (SortedSet(0, 1), validated))
    }

  dirs.test("complete local write confirms body and closure")(dir =>
    stored(dir).use(store =>
      for
        r <- rig(store)
        _ <- r.forge
        acquired <- r.acquired
        _ <- assertHeld(r)
      yield assertEquals(acquired, acquiredForged)
    )
  )

  dirs.test("existing immutable copy confirms another full write")(dir =>
    stored(dir).use(store =>
      for
        receipt <- ok(
          store.writeEbBody(point, eb, Vector.empty, SortedMap.from(txs.indices.zip(txs)))
        )
        _ <- ok(store.promoteToImmutable(slot(6), Vector(point)) *> store.garbageCollect)
        r <- rig(store)
        _ <- r.forge
        acquired <- r.acquired
        _ <- assertHeld(r)
      yield
        assertEquals(receipt, LeiosStoreSuite.present(0, 1))
        assertEquals(acquired, acquiredForged)
    )
  )

  dirs.test("unavailable local target leaves the temporary forge state")(dir =>
    stored(dir).use(store =>
      for
        _ <- retire(store)
        // no announcement has named the point yet
        r <- rig(store, LeiosOutstanding.empty[Id](StdGen.mk(0), slot(0)))
        _ <- r.forge
        acquired <- r.acquired
        _ <- assertRetired(r)
      yield assertEquals(acquired, Vector.empty)
    )
  )

  dirs.test("retirement removes existing body coverage")(dir =>
    stored(dir).use(store =>
      for
        r <- rig(store)
        _ <- r.sendBody
        _ <- retire(store)
        _ <- r.forge
        acquired <- r.acquired
        _ <- assertRetired(r)
      yield assertEquals(acquired, Vector(fetchedBody))
    )
  )

  dirs.test("local acquisition survives a different election focus")(dir =>
    stored(dir).use(store =>
      for
        r <- rig(store, tracking(focus = LeiosStoreSuite.hash(7)))
        _ <- r.forge
        acquired <- r.acquired
        after <- r.shared.outstanding.get
        _ <- assertHeld(r)
      yield
        assertEquals(acquired, acquiredForged)
        assert(!after.isFocused(point), "fixture selects another EB for network fetch")
    )
  )

  // the forge's announcement takes its election's focus before the write is submitted
  // (`registerAnnouncement` then `submitForge`, `Kernel.hs:569-591, 660-673` at ee9649b0), whatever
  // the write then reports
  dirs.test("an unavailable local forge focuses its election as its announcement does")(dir =>
    stored(dir).use(store =>
      for
        _ <- retire(store)
        r <- rig(store, LeiosOutstanding.empty[Id](StdGen.mk(0), slot(0)))
        _ <- r.forge
        after <- r.shared.outstanding.get
        _ <- assertRetired(r)
      yield assertEquals(after.pointFocus(point), Some(ElectionFocus.Announced(point.hash)))
    )
  )

  dirs.test("an unavailable local forge leaves a certified focus of its election as it is")(dir =>
    val other = EbPoint(point.slot, LeiosStoreSuite.hash(7))
    stored(dir).use(store =>
      for
        _ <- retire(store)
        r <- rig(
          store,
          LeiosOutstanding.empty[Id](StdGen.mk(0), slot(0)).focusCertifiedEb(election, other.hash)
        )
        _ <- r.forge
        after <- r.shared.outstanding.get
      yield
        assertEquals(after.elFocus.get(election), Some(ElectionFocus.Certified(other.hash)))
        assert(!after.isFocused(point))
    )
  )

  dirs.test("the forge's focus is taken before an announcement that arrives during its write")(
    dir =>
      val other = LeiosStoreSuite.hash(7)
      stored(dir).use(store =>
        for
          during <- Deferred[IO, IO[Unit]]
          r <- rig(
            Telling(store, body = receipt => during.get.flatten.as(receipt)),
            LeiosOutstanding.empty[Id](StdGen.mk(0), slot(0))
          )
          // a peer's announcement of another endorser block of the election, which the focuser
          // takes in while the forge's write runs
          _ <- during.complete(
            r.shared.outstanding.update(_.focusElectionIfUnfocused(election, other))
          )
          _ <- r.forge
          after <- r.shared.outstanding.get
          _ <- assertHeld(r)
        yield assertEquals(after.elFocus.get(election), Some(ElectionFocus.Announced(point.hash)))
      )
  )

  // --- what is recorded, and when ---

  /** A mempool that holds both transactions, under the version `version` reads when it is asked. */
  private def mempoolOfBoth(version: IO[VersionWord16]): LeiosMempoolTxs[IO] =
    _ => version.map(v => LeiosMempoolTxs.Held(SortedMap.from(hashes.zip(txs)), Some(v)))

  private val (seven, nine) =
    (VersionWord16.toVersionWord16(Version.lit(7)), VersionWord16.toVersionWord16(Version.lit(9)))

  // the mempool's version is read once, as the source is selected: it moves from 7 to 9 while the
  // receipt is held, and the transactions are recorded as validated under 7
  // (`test_bodyReceiptPublication`, `Replies.hs:1386-1409` at ee9649b0)
  Vector(
    "mempool facts publish only after a positive body receipt" -> false,
    "cache eviction cannot invalidate a positive body receipt" -> true
  ).foreach((name, evicted) =>
    dirs.test(name) { dir =>
      stored(dir).use(store =>
        for
          during <- Deferred[IO, IO[Unit]]
          seen <- Deferred[IO, (Vector[Option[LeiosTxCache.State]], Vector[LeiosAcquisition])]
          version <- IO.ref(seven)
          r <- rig(
            Telling(store, body = receipt => during.get.flatten.as(receipt)),
            mempool = mempoolOfBoth(version.get)
          )
          _ <- during.complete(
            (r.shared.txCache.lookup.map(look => hashes.map(look)), r.acquired).tupled
              .flatMap(seen.complete(_).void) *> version.set(nine) *>
              r.shared.txCache.evictOlderThan(slot(6)).whenA(evicted)
          )
          _ <- r.sendBody
          before <- seen.get
          acquired <- r.acquired
          look <- r.shared.txCache.lookup
        yield
          assertEquals(before, (Vector(None, None), Vector.empty))
          assertEquals(acquired, Vector(fetchedBody, acquiredClosure))
          assertEquals(
            hashes.map(look),
            Vector.fill(2)(Option.unless(evicted)(TxState.Validated(seven)))
          )
      )
    }
  )

  Vector(
    "an evicted point still settles a positive TX receipt" -> false,
    "a younger shared reference cannot redirect an evicted point receipt" -> true
  ).foreach((name, shared) =>
    dirs.test(name) { dir =>
      val younger = at(6)
      stored(dir).use(store =>
        for
          during <- Deferred[IO, IO[Unit]]
          r <- rig(Telling(store, txs = receipt => during.get.flatten.as(receipt)))
          cache = r.shared.txCache
          // the younger endorser block holds the first transaction, validated
          sharing = cache.insertBody(younger, eb) *>
            cache.insertLandedTxs(younger, Vector(0 -> hashes(0)), TxState.Validated(protVer))
          _ <- during.complete(sharing.whenA(shared) *> cache.evictOlderThan(slot(6)))
          _ <- r.sendBody
          request <- r.closureRequest
          _ <- r.sendTxs(request)
          acquired <- r.acquired
          after <- r.shared.outstanding.get
          (_, located) <- cache.insertBody(at(9), eb)
          look <- cache.lookup
        yield
          assertEquals(acquired, Vector(fetchedBody, acquiredClosure))
          assertEquals(jobs(after).map(_.isEmpty), Some(true))
          assertEquals(
            hashes.map(look),
            Vector(Option.when(shared)(TxState.Validated(protVer)), None)
          )
          assertEquals(
            located.view.mapValues(_.point).toMap,
            if shared then Map(0 -> younger) else Map.empty
          )
      )
    }
  )

  dirs.test("only confirmed TX offsets become held cache entries") { dir =>
    stored(dir).use(store =>
      for
        offered <- IO.ref(Vector.empty[Int])
        r <- rig(
          Telling(
            store,
            txs = {
              case TxWriteReceipt.BodyPresent(confirmed, wrongSize) =>
                IO.pure(TxWriteReceipt.BodyPresent(confirmed & SortedSet(0), wrongSize))
              case unavailable => IO.pure(unavailable)
            }
          ),
          prevalidate = Some((_, txs) => offered.update(_ ++ txs.map(_._1)))
        )
        _ <- r.sendBody
        request <- r.closureRequest
        result <- r.sendTxs(request)
        acquired <- r.acquired
        prevalidated <- offered.get
        // the other is asked for again
        left <- r.closureRequest
        cached <- r.cached
      yield
        assertEquals(result, Right(()))
        assertEquals(acquired, Vector(fetchedBody))
        assertEquals(
          left.jobs.toSortedMap.values.toVector.map(_.offsets.toSortedSet),
          Vector(SortedSet(1))
        )
        assertEquals(cached, (SortedSet(0), Vector(Some(TxState.Inserted(())), None)))
        assertEquals(prevalidated, Vector(0))
    )
  }

  /** The requests the decision queued for a peer, oldest first. */
  private def queued(vars: LeiosPeerVars[IO]): IO[Vector[LeiosFetchRequest.BlockTxs]] =
    Vector
      .empty[LeiosFetchRequest]
      .tailRecM(taken =>
        vars.requestsToSend.tryTake.map {
          case Some(LeiosRequestsToSend.Taken.Request(r))  => Left(taken :+ r)
          case Some(LeiosRequestsToSend.Taken.Stop) | None => Right(taken)
        }
      )
      .map(_.collect { case t: LeiosFetchRequest.BlockTxs => t })

  /** One pass of the kernel's decision over the registered peers' offers. */
  private def decide(r: Rig): IO[Unit] =
    LeiosFetchKernel.step(
      r.shared,
      LeiosFetchStaticEnv.demo.copy(maxJobTxCount = 1),
      IO.pure(Some(point.slot)),
      IO.pure(
        FetchKernel.Forecasts[Unit](
          _ => Left(()),
          current => Some(LeiosVotingHorizon(current, slot(10)))
        )
      )
    )

  private def offsetsOf(request: LeiosFetchRequest.BlockTxs): Vector[Int] =
    request.jobs.toSortedMap.values.flatMap(_.offsets.toSortedSet).toVector.sorted

  dirs.test("a job a write left unconfirmed is asked of its only source again, unannounced") {
    dir =>
      // the peer offers the closure once, and is given every job of it; the store confirms only the
      // first transaction, so the other job goes back to the pool, and the next decision asks the
      // same peer for it, as rc-2026w51 reads each source's offer at every pass
      // (`assignRequestsObserved`, `Decision.hs:816-854` at ee9649b0)
      stored(dir).use(store =>
        for
          partly <- IO.ref(true)
          r <- rig(
            Telling(
              store,
              txs = {
                case TxWriteReceipt.BodyPresent(confirmed, wrongSize) =>
                  partly
                    .getAndSet(false)
                    .map(once =>
                      TxWriteReceipt
                        .BodyPresent(
                          if once then confirmed & SortedSet(0) else confirmed,
                          wrongSize
                        )
                    )
                case unavailable => IO.pure(unavailable)
              }
            )
          )
          _ <- r.sendBody
          asked <- r.shared.bracketPeer(1, IsBigLedgerPeer.NotBigLedgerPeer)((id, vars) =>
            def answered(requests: Vector[LeiosFetchRequest.BlockTxs]) =
              requests.traverse(req => r.blockTxs(id, req, offsetsOf(req).map(txs)))
            for
              _ <- vars.offerings.set(SortedMap(point -> PeerOffer(None, OfferedHalves.Closure)))
              _ <- decide(r)
              first <- queued(vars)
              firstReplies <- answered(first)
              _ <- decide(r)
              second <- queued(vars)
              secondReplies <- answered(second)
            yield (
              first.flatMap(offsetsOf),
              second.flatMap(offsetsOf),
              firstReplies ++ secondReplies
            )
          )
          (first, second, replies) = asked
          acquired <- r.acquired
          after <- r.shared.outstanding.get
        yield
          assertEquals(first, Vector(0, 1), "every job is asked for at once")
          assertEquals(second, Vector(1), "the unconfirmed job is asked of the same peer again")
          assert(replies.forall(_ == Right(())), clue(replies))
          assertEquals(acquired, Vector(fetchedBody, acquiredClosure))
          assertEquals(jobs(after).map(_.isEmpty), Some(true))
      )
  }

  dirs.test(
    "transactions the store refuses for their size end the closure and are the peer's fault"
  ) { dir =>
    stored(dir).use(store =>
      for
        r <- rig(
          Telling(
            store,
            txs = _ => IO.pure(TxWriteReceipt.BodyPresent(SortedSet(0), SortedSet(1)))
          )
        )
        _ <- r.sendBody
        request <- r.closureRequest
        result <- r.sendTxs(request)
        acquired <- r.acquired
        after <- r.shared.outstanding.get
        cached <- r.cached
      yield
        assertEquals(
          result,
          Left(
            NetworkError.LeiosFetchInvalidReply(
              LeiosFetchFault.TxsWrongSize(point, NonEmptyVector.one(1))
            )
          )
        )
        assertEquals(acquired, Vector(fetchedBody))
        assertEquals(jobs(after).map(_.isEmpty), Some(true))
        assertEquals(cached, (SortedSet(0), Vector(Some(TxState.Inserted(())), None)))
    )
  }
