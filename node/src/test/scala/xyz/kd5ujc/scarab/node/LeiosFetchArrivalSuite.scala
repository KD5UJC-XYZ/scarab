// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.consensus.leios.EbBounds
import cats.data.{NonEmptyMap, NonEmptyVector}
import cats.effect.{Deferred, IO, Ref, Resource}
import cats.effect.std.{Queue, Semaphore}
import cats.effect.testkit.TestControl
import cats.mtl.Raise
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import fs2.io.file.{Files, Path}
import scala.collection.immutable.{SortedMap, SortedSet}
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.{
  AcquiredFrom,
  AnnouncementFields,
  BytesSize,
  EbFetchState,
  ElId,
  IsBigLedgerPeer,
  LeiosAcquisition,
  LeiosFetchLogic,
  LeiosFetchRequest,
  LeiosFetchStaticEnv,
  LeiosOutstanding,
  LeiosVotingHorizon,
  OfferedHalves,
  PeerOffer,
  StdGen,
  TxState,
  VersionWord16
}
import xyz.kd5ujc.scarab.consensus.leios.LeiosOrders.given
import xyz.kd5ujc.scarab.network.{
  FailsOnUncaught,
  Fibers,
  LeiosFetchJob,
  LeiosFetchPipelined,
  LeiosFetchRequestHandler,
  LeiosFetchServer,
  NetworkError,
  Peers,
  Protocols
}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.era.rules.DijkstraClosure
import xyz.kd5ujc.scarab.node.forge.ForgedLeiosEb
import xyz.kd5ujc.scarab.protocol.{
  EbHash,
  EbPoint,
  LeiosFetch,
  LeiosFetchFault,
  LeiosTxHash,
  TxBitmaps,
  TxLocation
}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word32
import xyz.kd5ujc.scarab.storage.{
  BodyWriteReceipt,
  ForwardingLeiosStore,
  LeiosEb,
  LeiosStore,
  LeiosStoreError,
  LeiosStoreLocks,
  LeiosStoreSuite,
  LocalFill,
  RocksLeiosStore,
  TxWriteReceipt
}

import Peers.*

/** What the node does with a peer's LeiosFetch answers and with an endorser block it forged
  * (`processLeiosBlock`, `processLeiosBlockTxs` and `acquireForgedEb`,
  * `MiniProtocol/LeiosFetch/Client/Replies.hs` of ouroboros-consensus d6856cd1): a body checked,
  * accounted for, written and held with its closure's jobs; the closure's transactions checked
  * against their jobs, written and retired; what is acquired, reported at its point; each refusal
  * of the peer in the reference's order, with what the state and the store hold after it; and the
  * store's failure as the node's own.
  *
  * The cases of the reference's own suite
  * (`ouroboros-consensus-diffusion/test/consensus-test/Test/Consensus/Leios/LeiosFetch/Replies.hs`)
  * are here under the names it gives them. Where one counts an arrival's bytes by what became of
  * them, which the node does not trace yet (#54), what became of them is checked instead.
  */
class LeiosFetchArrivalSuite extends FailsOnUncaught:
  import LeiosStoreSuite.{ok, allowing, word32, slot, tx}

  private type Id = LeiosPeerLifetimeId[Int]

  private val dirs = ResourceFunFixture(Files.forAsync[IO].tempDirectory)
  private val env = LeiosFetchStaticEnv.demo
  private val peer = LeiosPeerLifetimeId(1, 0L)
  private val otherPeer = LeiosPeerLifetimeId(2, 1L)
  private val issuer = Bytes(Vector.fill(28)(5.toByte))

  private def body(txs: Vector[Bytes]): LeiosEb =
    LeiosStoreSuite.eb(
      NonEmptyVector.fromVectorUnsafe(txs.map(t => LeiosEb.hashTx(t) -> word32(t.size.toLong)))
    )
  private def size(eb: LeiosEb): BytesSize = BytesSize.wrap(eb.encoded.size.toLong)

  // transactions of the public testnet's chain (`fixtures/reference/leios-testnet-chain-contexts`),
  // each one that block application decodes as a closure's
  private lazy val closureTxs: Vector[Bytes] =
    import xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraCorpus
    DijkstraCorpus.chainContextCases
      .map(j => DijkstraCorpus.hex(DijkstraCorpus.str(j, "bytes")))
      .filter(raw => DijkstraClosure.deserializeTxForLeios(raw).isRight)
      .distinct
      .take(3)
  private def closure(eb: LeiosEb): BytesSize =
    BytesSize.wrap(eb.transactions.toVector.map(_._2.toLong).sum)
  // the endorser block's hash: its bytes' own (`hashSerialisedEndorserBlock`)
  private def pointOf(raw: Bytes, at: Long): EbPoint =
    EbPoint(slot(at), EbHash.fromBytes(Blake2b.hash256.hash(raw)))

  /** At the slot of `p`, with ten slots to vote in. */
  private def horizon(p: EbPoint): Option[LeiosVotingHorizon] =
    Some(LeiosVotingHorizon(p.slot, slot(10)))

  private val closureOffer = PeerOffer(None, OfferedHalves.Closure)

  /** The state, from `from`, that has asked the peer for the body `raw` announced at slot `at`,
    * offered at `offered` and bounded by `bound`, as the decision asks: an announcement focuses it
    * and the peer offers it.
    */
  private def asked(
      raw: Bytes,
      offered: BytesSize,
      bound: BytesSize,
      from: LeiosOutstanding[Id] = LeiosOutstanding.empty[Id](StdGen.mk(4), slot(0)),
      at: Long = 10,
      bodyBound: BytesSize = BytesSize.wrap(0xffffffffL),
      referencedTx: xyz.kd5ujc.scarab.protocol.LeiosWord.Word64 =
        xyz.kd5ujc.scarab.protocol.LeiosWord.Word64.fromUnsigned(-1L),
      onset: Option[FiniteDuration] = None
  ): (LeiosOutstanding[Id], LeiosFetchRequest.Block) =
    val p = pointOf(raw, at)
    val (announced, _) =
      from.announced(AnnouncementFields(ElId(p.slot, issuer), p.hash, offered), onset)
    val decision = LeiosFetchLogic.iteration[Id, Unit](
      env,
      _ => Left(()),
      horizon(p),
      Map(
        peer -> Map(
          p -> PeerOffer(
            Some(EbBounds(bodyBound, bound, referencedTx)),
            OfferedHalves.BodyAndClosure(offered)
          )
        )
      ),
      Map.empty,
      announced
    )
    decision.requests.get(peer).map(_.toVector) match
      case Some(Vector(block: LeiosFetchRequest.Block)) => (decision.outstanding, block)
      case other                                        => fail(s"not one body request: $other")

  /** The next decision's transactions requests to the peer, and the state after it. */
  private def closureRequests(
      o: LeiosOutstanding[Id],
      p: EbPoint,
      limits: LeiosFetchStaticEnv = env
  ): (LeiosOutstanding[Id], Vector[LeiosFetchRequest.BlockTxs]) =
    val decision = LeiosFetchLogic.iteration[Id, Unit](
      limits,
      _ => Left(()),
      horizon(p),
      Map(peer -> Map(p -> closureOffer)),
      Map.empty,
      o
    )
    (
      decision.outstanding,
      decision.requests.get(peer).fold(Vector.empty)(_.toVector).collect {
        case r: LeiosFetchRequest.BlockTxs => r
      }
    )

  private def stored(dir: Path): Resource[IO, RocksLeiosStore[IO]] =
    LeiosStoreLocks
      .resource[IO]
      .flatMap(locks => allowing(RocksLeiosStore.resource[IO](dir, locks)))

  /** The arrival over `store`, from `initial`, with what it acquired in order, and what reached the
    * node's fatal sink, once `logging` is done.
    */
  private final case class Rig(
      arrival: LeiosFetchArrival[IO, Int],
      shared: LeiosFetchShared[IO, Int],
      acquisitions: Queue[IO, LeiosAcquisition],
      fatal: Deferred[IO, LeiosStoreError]
  ):
    /** What was acquired since the last reading, oldest first. */
    def acquired: IO[Vector[LeiosAcquisition]] = acquisitions.tryTakeN(None).map(_.toVector)

  private def rig(
      store: LeiosStore[IO],
      initial: LeiosOutstanding[Id],
      depth: Long = LeiosFetchArrival.WriterQueueDepth,
      mempool: LeiosMempoolTxs[IO] = LeiosMempoolTxs.none[IO],
      limits: LeiosFetchStaticEnv = env,
      prevalidate: Option[(EbPoint, Vector[(Int, LeiosTxHash, Bytes)]) => IO[Unit]] = None,
      logging: IO[Unit] = IO.unit
  ): IO[Rig] =
    for
      cache <- LeiosTxCache.create[IO]
      acquisitions <- LeiosAcquisitions.create[IO]
      subscription <- acquisitions.subscribed
      shared <- LeiosFetchShared.create[IO, Int](initial, cache, acquisitions)
      slots <- Semaphore[IO](depth)
      fatal <- Deferred[IO, LeiosStoreError]
    yield Rig(
      LeiosFetchArrival(
        shared,
        store,
        limits,
        e => logging *> fatal.complete(e).void,
        slots,
        mempool,
        prevalidate
      ),
      shared,
      subscription,
      fatal
    )

  /** The acquisition of `eb` 's body at `p`, sent by a peer. */
  private def bodyOf(
      p: EbPoint,
      eb: LeiosEb,
      from: AcquiredFrom = AcquiredFrom.Fetched(None)
  ): LeiosAcquisition = LeiosAcquisition.Eb(p, size(eb), BigInt(closure(eb).toLong), from)

  private def fault(f: LeiosFetchFault): Either[NetworkError, Unit] =
    Left(NetworkError.LeiosFetchInvalidReply(f))

  /** The body held at `p` with no job left. */
  private def assertNoJobLeft(o: LeiosOutstanding[Id], p: EbPoint): Unit = held(o, p) match
    case Some(EbFetchState.BodyAcquired(pool)) => assert(pool.isEmpty, "the point has jobs left")
    case other                                 => fail(s"not acquired: $other")

  private def assertJobsLeft(o: LeiosOutstanding[Id], p: EbPoint): Unit = held(o, p) match
    case Some(EbFetchState.BodyAcquired(pool)) => assert(!pool.isEmpty, "the point has no job left")
    case other                                 => fail(s"not acquired: $other")

  private def held(o: LeiosOutstanding[Id], p: EbPoint): Option[EbFetchState] =
    o.ebState.get(p).map(_.fetch)

  dirs.test("a body held fills the egress credit once, before its transactions arrive") { dir =>
    val eb = body(Vector.tabulate(5)(tx))
    val (asking, req) = asked(eb.encoded, size(eb), closure(eb), onset = Some(0.seconds))
    stored(dir / "leios").use { store =>
      for
        start <- IO.realTimeInstant
        on <- W49FreshBytes.create[IO](
          xyz.kd5ujc.scarab.protocol.ReferenceBuild.Egress.W49,
          None,
          start,
          IO.pure(90112)
        )
        meter = on.getOrElse(fail("missing W49 meter"))
        r <- rig(store, asking)
        result <- typed(r.arrival.block(peer, req, eb.encoded))
        duplicate <- typed(r.arrival.block(otherPeer, req, eb.encoded))
        acquired <- r.acquired
        _ <- acquired.traverse_(meter.acquired)
        credit <- meter.read
        closureOnDisk <- ok(store.lookupEbClosure(req.point))
      yield
        assertEquals(result, Right(()))
        assertEquals(duplicate, Right(()))
        assertEquals(
          acquired,
          Vector(bodyOf(req.point, eb, AcquiredFrom.Fetched(Some(0.seconds))))
        )
        assertEquals(credit.fresh, BigInt(closure(eb).toLong))
        assertEquals(closureOnDisk, None)
    }
  }

  dirs.test("a body is written and held with its closure's jobs, then its closure completes") {
    dir =>
      val txs = Vector.tabulate(70)(tx)
      val eb = body(txs)
      val (asking, request) = asked(eb.encoded, size(eb), closure(eb))
      val p = request.point
      stored(dir / "leios").use { store =>
        for
          r <- rig(store, asking)
          bodyResult <- typed(r.arrival.block(peer, request, eb.encoded))
          afterBody <- r.shared.outstanding.get
          body <- ok(store.lookupEbBody(p))
          (deciding, requests) = closureRequests(afterBody, p)
          _ <- r.shared.outstanding.set(deciding)
          txsResults <- requests.traverse(req =>
            typed(r.arrival.blockTxs(peer, req, offsetsOf(req).map(txs)))
          )
          after <- r.shared.outstanding.get
          completed <- r.acquired
          whole <- ok(store.lookupEbClosure(p))
          woken <- r.shared.ready.tryTake
        yield
          assertEquals(bodyResult, Right(()))
          assertEquals(body, Some(eb.encoded))
          // the peer's bytes for the body are released, the body held with jobs over every offset
          assert(!afterBody.requestedBytesSizePerPeer.contains(peer))
          assertJobsLeft(afterBody, p)
          assert(requests.nonEmpty)
          assertEquals(txsResults, requests.map(_ => Right(())))
          assertNoJobLeft(after, p)
          assert(after.requestedJobsPerPeer.isEmpty)
          assert(!after.requestedBytesSizePerPeer.contains(peer))
          assertEquals(completed, Vector(bodyOf(p, eb), LeiosAcquisition.EbTxs(p)))
          assertEquals(whole.map(_.map(_._2)), Some(txs))
          assertEquals(woken, Some(()))
      }
  }

  dirs.test(
    "each reply's transactions are offered for pre-validation once their write landed"
  ) { dir =>
    val txs = Vector.tabulate(70)(tx)
    val eb = body(txs)
    val (asking, request) = asked(eb.encoded, size(eb), closure(eb))
    val p = request.point
    stored(dir / "leios").use { store =>
      for
        offers <- Ref.of[IO, Vector[
          (
              EbPoint,
              (Int, LeiosTxHash),
              Option[LeiosTxCache.State],
              Option[Bytes]
          )
        ]](Vector.empty)
        cacheOf <- Deferred[IO, LeiosTxCache[IO]]
        r <- rig(
          store,
          asking,
          prevalidate = Some((point, offered) =>
            (
              cacheOf.get.flatMap(_.lookup),
              ok(store.batchRetrieveTxs(point, SortedSet.from(offered.map(_._1))))
            ).flatMapN((look, held) =>
              offers.update(
                _ ++ offered.map((off, h, _) => (point, off -> h, look(h), held.get(off)))
              )
            )
          )
        )
        _ <- cacheOf.complete(r.shared.txCache)
        _ <- typed(r.arrival.block(peer, request, eb.encoded))
        afterBody <- r.shared.outstanding.get
        (deciding, requests) = closureRequests(afterBody, p)
        _ <- r.shared.outstanding.set(deciding)
        _ <- requests.traverse(req => typed(r.arrival.blockTxs(peer, req, offsetsOf(req).map(txs))))
        seen <- offers.get
        tagged <- r.shared.txCache.lookup.map(look => txs.map(t => look(LeiosEb.hashTx(t))))
      yield
        // every fetched transaction offered once, with its endorser block's point and its offset
        // there, once the store holds it and the cache has it as landed
        assertEquals(
          seen.map(_._2).sortBy(_._1),
          txs.zipWithIndex.map((t, off) => off -> LeiosEb.hashTx(t))
        )
        assert(seen.forall(_._1 == p), s"$seen")
        assert(seen.forall(_._3 == Some(TxState.Inserted(()))), s"$seen")
        assertEquals(seen.sortBy(_._2._1).flatMap(_._4), txs)
        assertEquals(tagged, txs.map(_ => Some(TxState.Inserted(()))))
    }
  }

  /** The mempool's index of `txs`: each by the hash an endorser block lists it by. */
  private def indexOf(txs: Vector[Bytes]): Map[LeiosTxHash, Bytes] =
    txs.map(t => LeiosEb.hashTx(t) -> t).toMap

  /** A mempool's index of `txs`, validated under major version 12. */
  private def indexed(txs: Map[LeiosTxHash, Bytes]): xyz.kd5ujc.scarab.node.mempool.LeiosTxIndex =
    xyz.kd5ujc.scarab.node.mempool.LeiosTxIndex(
      txs,
      Some(
        VersionWord16
          .toVersionWord16(xyz.kd5ujc.scarab.ledger.era.Version.lit(12))
      )
    )

  private def mempoolOf(txs: Vector[Bytes]): LeiosMempoolTxs[IO] =
    LeiosMempoolTxs.of(IO.pure(indexed(indexOf(txs))))

  dirs.test("a body whose closure the mempool holds is acquired with it, and nothing is fetched") {
    dir =>
      val txs = Vector.tabulate(70)(tx)
      val eb = body(txs)
      val (asking, request) = asked(eb.encoded, size(eb), closure(eb))
      val p = request.point
      stored(dir / "leios").use { rocks =>
        for
          log <- Ref.of[IO, Vector[Written]](Vector.empty)
          r <- rig(new Recording(rocks, log), asking, mempool = mempoolOf(txs))
          result <- typed(r.arrival.block(peer, request, eb.encoded))
          after <- r.shared.outstanding.get
          acquired <- r.acquired
          whole <- ok(rocks.lookupEbClosure(p))
          writes <- log.get
        yield
          assertEquals(result, Right(()))
          // held with nothing to fetch: the next decision asks the peer for no transaction
          assertNoJobLeft(after, p)
          assertEquals(closureRequests(after, p)._2, Vector.empty)
          assertEquals(acquired, Vector(bodyOf(p, eb), LeiosAcquisition.EbTxs(p)))
          assertEquals(whole.map(_.map(_._2)), Some(txs))
          assertEquals(writes, Vector(Written.Body(txs.indices.toVector)))
      }
  }

  dirs.test(
    "the mempool's transactions are in the transaction cache, applied under its major version, when the write that completes the closure is published"
  ) { dir =>
    val txs = Vector.tabulate(5)(tx)
    val eb = body(txs)
    val (asking, request) = asked(eb.encoded, size(eb), closure(eb))
    val p = request.point
    stored(dir / "leios").use { rocks =>
      for
        log <- Ref.of[IO, Vector[Written]](Vector.empty)
        r <- rig(new Recording(rocks, log), asking, mempool = mempoolOf(txs))
        // read as the completion is published: a vote that the completion wakes finds them tagged
        found <- typed(r.arrival.block(peer, request, eb.encoded)).background.use(ended =>
          r.acquisitions.take.iterateUntil(_ == LeiosAcquisition.EbTxs(p)) *>
            r.shared.txCache.lookup <* ended
        )
        index <- r.shared.txCache.snapshot
      yield
        assertEquals(
          eb.transactions.toVector.map(e => found(e._1)),
          Vector.fill(5)(
            Some(
              TxState.Validated(
                VersionWord16
                  .toVersionWord16(xyz.kd5ujc.scarab.ledger.era.Version.lit(12))
              )
            )
          )
        )
        assertEquals(index.pointState.get(p), Some(eb.transactions.toVector.map(_._1)))
    }
  }

  dirs.test(
    "only the transactions the mempool misses become jobs, and are fetched to complete it"
  ) { dir =>
    val txs = Vector.tabulate(70)(tx)
    val eb = body(txs)
    val (asking, request) = asked(eb.encoded, size(eb), closure(eb))
    val p = request.point
    val (inPool, missed) = txs.indices.toVector.partition(_ % 3 != 0)
    stored(dir / "leios").use { rocks =>
      for
        log <- Ref.of[IO, Vector[Written]](Vector.empty)
        r <- rig(new Recording(rocks, log), asking, mempool = mempoolOf(inPool.map(txs)))
        bodyResult <- typed(r.arrival.block(peer, request, eb.encoded))
        afterBody <- r.shared.outstanding.get
        (deciding, requests) = closureRequests(afterBody, p)
        _ <- r.shared.outstanding.set(deciding)
        txsResults <- requests.traverse(req =>
          typed(r.arrival.blockTxs(peer, req, offsetsOf(req).map(txs)))
        )
        completed <- r.acquired
        whole <- ok(rocks.lookupEbClosure(p))
        writes <- log.get
      yield
        assertEquals(bodyResult, Right(()))
        // the jobs cover the misses, and nothing the mempool gave
        assertEquals(requests.flatMap(offsetsOf).sorted, missed)
        assertEquals(txsResults, requests.map(_ => Right(())))
        assertEquals(completed, Vector(bodyOf(p, eb), LeiosAcquisition.EbTxs(p)))
        assertEquals(whole.map(_.map(_._2)), Some(txs))
        assertEquals(
          writes.headOption,
          Some(Written.Body(inPool))
        )
    }
  }

  dirs.test("a body that is not the one asked for is refused before anything is accounted") { dir =>
    val eb = body(Vector.tabulate(3)(tx))
    val other = body(Vector.tabulate(4)(tx))
    val (asking, request) = asked(eb.encoded, size(eb), closure(eb), bodyBound = BytesSize.zero)
    stored(dir / "leios").use { store =>
      for
        r <- rig(store, asking)
        result <- typed(r.arrival.block(peer, request, other.encoded))
        after <- r.shared.outstanding.get
        body <- ok(store.lookupEbBody(request.point))
      yield
        assertEquals(
          result,
          fault(
            LeiosFetchFault.BodyHashMismatch(
              request.point,
              LeiosEb.hashOf(other.transactions.toVector)
            )
          )
        )
        assertEquals(after, asking)
        assertEquals(body, None)
    }
  }

  dirs.test("a body that lists a transaction twice does not decode: held with nothing to fetch") {
    dir =>
      // `checkedEb`'s `deserialiseEndorserBlock` refuses it (`decodeListLikeEnforceNoDuplicates`),
      // and a refused body is held with nothing to fetch, never written (ouroboros-consensus
      // e22007791 `Client/Replies.hs:296-301, 353-354`)
      val inputs = Vector(tx(0), tx(1), tx(0), tx(2), tx(1))
      val raw = LeiosEb.encode(inputs.map(t => LeiosEb.hashTx(t) -> word32(t.size.toLong)))
      val (asking, request) =
        asked(raw, BytesSize.wrap(raw.size.toLong), BytesSize.wrap(inputs.map(_.size.toLong).sum))
      stored(dir / "leios").use { store =>
        for
          r <- rig(store, asking)
          result <- typed(r.arrival.block(peer, request, raw))
          after <- r.shared.outstanding.get
          body <- ok(store.lookupEbBody(request.point))
        yield
          result match
            case Left(
                  NetworkError.LeiosFetchInvalidReply(LeiosFetchFault.BlockUndecodable(p, cause))
                ) =>
              assertEquals(p, request.point)
              assert(
                cause match
                  case LeiosEb.Error.Undecodable(_) => true
                  case _                            => false
                ,
                cause.toString
              )
            case other => fail(s"not refused as undecodable: $other")
          assertEquals(body, None)
          assert(!after.requestedBytesSizePerPeer.contains(peer))
          assertNoJobLeft(after, request.point)
      }
  }

  dirs.test(
    "a body sent as an indefinite map is taken: its hash the bytes', stored as they came (#1573)"
  ) { dir =>
    // `decodeSerialisedEndorserBlock` keeps an indefinite map indefinite, the client hashes those
    // bytes and the store holds them (ouroboros-consensus e22007791 `Leios/Types.hs:438-479`,
    // `Client/Replies.hs:280-287`); block application resolves the endorser block from them
    // (`ResolveEndorserBlock`, `Shelley/Leios.hs:86-98`), its closure the transactions written
    val txs = closureTxs
    val canonical = body(txs)
    val sent = Bytes(Vector(0xbf.toByte)) ++ canonical.encoded.drop(1) ++ Bytes(Vector(0xff.toByte))
    val eb = LeiosEb.decode(sent).fold(e => fail(e.toString), identity)
    val (asking, request) = asked(eb.encoded, size(eb), closure(eb))
    val p = request.point
    stored(dir / "leios").use { store =>
      for
        r <- rig(store, asking)
        result <- typed(r.arrival.block(peer, request, sent))
        afterBody <- r.shared.outstanding.get
        (deciding, requests) = closureRequests(afterBody, p)
        _ <- r.shared.outstanding.set(deciding)
        _ <- requests.traverse(req => typed(r.arrival.blockTxs(peer, req, offsetsOf(req).map(txs))))
        references <- ok(store.lookupEbBody(p))
        held <- ok(store.lookupEbClosure(p))
      yield
        assertEquals(result, Right(()))
        assertEquals(p.hash, EbHash.fromBytes(Blake2b.hash256.hash(sent)))
        assertNotEquals(p.hash, LeiosEb.hashOf(canonical.transactions.toVector))
        assertEquals(references, Some(sent))
        DijkstraClosure.resolveEndorserBlock(p.hash, references, held) match
          case Right(resolved) =>
            assertEquals(resolved.references.original, sent)
            assertEquals(resolved.references.hash, p.hash)
            assertEquals(
              resolved.references.txRefs.toVector.map((h, n) => h -> n.value.toLong),
              canonical.transactions.toVector.map((h, n) => h -> n.toLong)
            )
            assertEquals(resolved.transactions.size, txs.size)
          case Left(defect) => fail(s"not resolved: $defect")
    }
  }

  test("hashes a producer chose with one hashCode, one of them twice, are refused by the decoder") {
    // `Bytes.hashCode` is the polynomial of base 31 over the signed bytes, so a pair of adjacent bytes
    // `(k, 124 - 31 k)` contributes the same for every `k` in `0..7`; sixteen pairs give `8^16`
    // hashes. The ledger's decoder finds a repeat by sorting (`Unique.repeats`), whatever the
    // hashes' codes, so such a body is refused as `decodeListLikeEnforceNoDuplicates` refuses it
    val n = 17142
    val distinct = Vector.tabulate(n) { i =>
      val digits = Vector.tabulate(16)(p => (i >> (3 * p)) & 7)
      LeiosTxHash.fromBytes(Bytes(digits.flatMap(k => Vector(k.toByte, (124 - 31 * k).toByte))))
    }
    assertEquals(distinct.map(_.bytes.hashCode).distinct.size, 1)
    val listed = (distinct :+ distinct(n / 2)).map(_ -> Word32.wrap(1L))
    val encoded = LeiosEb.encode(listed)
    assertEquals(LeiosEb.decode(encoded), Left(LeiosEb.Error.TooLarge(encoded.size)))
    assert(xyz.kd5ujc.scarab.ledger.era.dijkstra.EbReferences.decode(encoded).left.exists {
      case _: xyz.kd5ujc.scarab.ledger.LedgerDecodeError.DuplicateKey => true
      case _                                                          => false
    })
    assert(LeiosEb.decode(LeiosEb.encode(listed.dropRight(1))).isRight)
  }

  dirs.test("a body of another size than offered is written and held, and then refused") { dir =>
    val eb = body(Vector.tabulate(3)(tx))
    val offered = size(eb) + BytesSize.wrap(1)
    val (asking, request) = asked(eb.encoded, offered, closure(eb))
    stored(dir / "leios").use { store =>
      for
        r <- rig(store, asking)
        result <- typed(r.arrival.block(peer, request, eb.encoded))
        after <- r.shared.outstanding.get
        body <- ok(store.lookupEbBody(request.point))
      yield
        assertEquals(
          result,
          fault(
            LeiosFetchFault.BlockWrongSize(
              request.point,
              Word32.wrap(offered.toLong),
              Word32.wrap(size(eb).toLong)
            )
          )
        )
        assertEquals(body, Some(eb.encoded))
        assert(held(after, request.point).exists(_ != EbFetchState.NoBody))
        assert(!after.requestedBytesSizePerPeer.contains(peer))
    }
  }

  dirs.test("a serialized EB fits exactly at the request's ledger body bound") { dir =>
    val eb = body(Vector.tabulate(3)(tx))
    val (asking, request) = asked(eb.encoded, size(eb), closure(eb), bodyBound = size(eb))
    stored(dir / "leios").use { store =>
      for
        r <- rig(store, asking)
        result <- typed(r.arrival.block(peer, request, eb.encoded))
        body <- ok(store.lookupEbBody(request.point))
      yield
        assertEquals(result, Right(()))
        assertEquals(body, Some(eb.encoded))
    }
  }

  dirs.test("an EB one byte over its body bound is refused before its closure is checked") { dir =>
    val eb = body(Vector.tabulate(3)(tx))
    val maximum = size(eb) - BytesSize.wrap(1)
    // W49 test_bodyTooBig uses a body one byte above its limit and an incorrect offered size
    // (ouroboros-consensus d6856cd1, LeiosFetch/Replies.hs:575-589).
    val (asking, request) =
      asked(eb.encoded, size(eb) + BytesSize.wrap(1), BytesSize.zero, bodyBound = maximum)
    stored(dir / "leios").use { store =>
      for
        r <- rig(store, asking)
        result <- typed(r.arrival.block(peer, request, eb.encoded))
        after <- r.shared.outstanding.get
        body <- ok(store.lookupEbBody(request.point))
      yield
        assertEquals(
          result,
          fault(
            LeiosFetchFault.BlockTooBig(
              request.point,
              Word32.wrap(size(eb).toLong),
              Word32.wrap(maximum.toLong)
            )
          )
        )
        assertEquals(body, None)
        assert(!after.requestedBytesSizePerPeer.contains(peer))
        assertNoJobLeft(after, request.point)
    }
  }

  dirs.test("a body over its closure's bound is held with nothing to fetch, never written") { dir =>
    val eb = body(Vector.tabulate(3)(tx))
    val bound = closure(eb) - BytesSize.wrap(1)
    val (asking, request) = asked(eb.encoded, size(eb), bound)
    stored(dir / "leios").use { store =>
      for
        r <- rig(store, asking)
        result <- typed(r.arrival.block(peer, request, eb.encoded))
        after <- r.shared.outstanding.get
        body <- ok(store.lookupEbBody(request.point))
      yield
        assertEquals(
          result,
          fault(
            LeiosFetchFault.ClosureTooBig(
              request.point,
              closure(eb).toLong,
              Word32.wrap(bound.toLong)
            )
          )
        )
        assertEquals(body, None)
        assertNoJobLeft(after, request.point)
    }
  }

  // ouroboros-consensus e77b540d `Test/Consensus/Leios/LeiosFetch/Replies.hs` (dc3fe614): the
  // closure fits, and only the size of one reference is out of bounds
  private def largestReference(eb: LeiosEb): Long = eb.transactions.toVector.map(_._2.toLong).max

  private def word64(n: Long) = xyz.kd5ujc.scarab.protocol.LeiosWord.Word64.fromUnsigned(n)

  dirs.test(
    "the client rejects a body referencing an oversized transaction before writing or caching it"
  ) { dir =>
    val eb = body(Vector.tabulate(3)(tx))
    val largest = largestReference(eb)
    val (asking, request) =
      asked(eb.encoded, size(eb), closure(eb), referencedTx = word64(largest - 1))
    stored(dir / "leios").use { store =>
      for
        r <- rig(store, asking)
        cacheBefore <- r.shared.txCache.snapshot
        result <- typed(r.arrival.block(peer, request, eb.encoded))
        after <- r.shared.outstanding.get
        body <- ok(store.lookupEbBody(request.point))
        acquired <- r.acquired
        cacheAfter <- r.shared.txCache.snapshot
      yield
        assertEquals(
          result,
          fault(
            LeiosFetchFault.TxDefinitelyTooBig(
              request.point,
              word64(largest),
              word64(largest - 1)
            )
          )
        )
        assertEquals(body, None)
        assertEquals(cacheAfter, cacheBefore)
        assertEquals(acquired, Vector.empty)
        assertNoJobLeft(after, request.point)
    }
  }

  dirs.test("the client accepts a body referencing a transaction exactly at the size bound") {
    dir =>
      val eb = body(Vector.tabulate(3)(tx))
      val (asking, request) =
        asked(eb.encoded, size(eb), closure(eb), referencedTx = word64(largestReference(eb)))
      stored(dir / "leios").use { store =>
        for
          r <- rig(store, asking)
          result <- typed(r.arrival.block(peer, request, eb.encoded))
          after <- r.shared.outstanding.get
          body <- ok(store.lookupEbBody(request.point))
          acquired <- r.acquired
        yield
          assertEquals(result, Right(()))
          assertEquals(body, Some(eb.encoded))
          // the body's acquisition at its point, and its closure still to fetch
          assertEquals(acquired, Vector(bodyOf(request.point, eb)))
          assertJobsLeft(after, request.point)
      }
  }

  dirs.test("the bound is refused before the wrong size, even for a body already held") { dir =>
    // the verdict is thrown before the size the peer offered is checked, which comes last, and
    // only for a body taken (ouroboros-consensus e22007791 `Client/Replies.hs:318-333`)
    val eb = body(Vector.tabulate(3)(tx))
    val offered = size(eb) + BytesSize.wrap(2)
    val bound = closure(eb) - BytesSize.wrap(1)
    val (asking, request) = asked(eb.encoded, offered, bound)
    stored(dir / "leios").use { store =>
      for
        r <- rig(store, asking)
        first <- typed(r.arrival.block(peer, request, eb.encoded))
        again <- typed(r.arrival.block(peer, request, eb.encoded))
      yield
        val tooBig = fault(
          LeiosFetchFault.ClosureTooBig(
            request.point,
            closure(eb).toLong,
            Word32.wrap(bound.toLong)
          )
        )
        assertEquals(first, tooBig)
        assertEquals(again, tooBig)
    }
  }

  /** A body held with its jobs, and the decision's transactions requests for them. */
  private def acquired(
      r: Rig,
      eb: LeiosEb,
      request: LeiosFetchRequest.Block
  ): IO[Vector[LeiosFetchRequest.BlockTxs]] =
    (typed(r.arrival.block(peer, request, eb.encoded))).flatMap { result =>
      assertEquals(result, Right(()))
      r.shared.outstanding.get.flatMap { o =>
        val (deciding, requests) = closureRequests(o, request.point)
        r.shared.outstanding.set(deciding).as(requests)
      }
    }

  /** Other bytes of the same size. */
  private def sameSize(t: Bytes): Bytes =
    val bytes = t.toArray
    Bytes.fromArray(bytes.updated(bytes.length - 1, (bytes.last ^ 1).toByte))

  private def offsetsOf(req: LeiosFetchRequest.BlockTxs): Vector[Int] =
    req.jobs.toSortedMap.values.flatMap(_.offsets.toSortedSet).toVector.sorted

  dirs.test("transactions that are not what the jobs commit to are refused, in the checks' order") {
    dir =>
      val txs = Vector.tabulate(5)(tx)
      val eb = body(txs)
      val (asking, request) = asked(eb.encoded, size(eb), closure(eb))
      stored(dir / "leios").use { store =>
        for
          r <- rig(store, asking)
          requests <- acquired(r, eb, request)
          req = requests.head
          sent = offsetsOf(req).map(txs)
          before <- r.shared.outstanding.get
          short <- typed(r.arrival.blockTxs(peer, req, sent.dropRight(1)))
          resized <- typed(r.arrival.blockTxs(peer, req, sent.updated(0, tx(7))))
          unsettled <- r.shared.outstanding.get
          tampered <- typed(
            r.arrival.blockTxs(peer, req, sent.updated(0, sameSize(sent(0))))
          )
          after <- r.shared.outstanding.get
          closure <- ok(store.batchRetrieveTxs(req.point, SortedSet.from(offsetsOf(req))))
        yield
          val job = req.jobs.toSortedMap.keys.head
          assertEquals(
            short,
            fault(LeiosFetchFault.TxsCountMismatch(req.point, sent.size - 1, sent.size))
          )
          assertEquals(resized, fault(LeiosFetchFault.JobByteSizeMismatch(req.point, job)))
          assertEquals(tampered, fault(LeiosFetchFault.JobCommitmentMismatch(req.point, job)))
          assertEquals(unsettled, before)
          // the reply of the declared sizes is read whole, so its bytes are refunded before it is
          // hashed; its jobs stay the peer's until its disconnection releases them
          assertEquals(
            after,
            LeiosFetchLogic
              .refundTxRequest(peer, BytesSize.wrap(sent.foldLeft(0L)(_ + _.size)), before)
          )
          assertEquals(after.requestedJobsPerPeer, before.requestedJobsPerPeer)
          assertEquals(closure, SortedMap.empty[Int, Bytes])
      }
  }

  dirs.test("transactions of jobs another peer fetched are taken without a write, and refunded") {
    dir =>
      val txs = Vector.tabulate(5)(tx)
      val eb = body(txs)
      val (asking, request) = asked(eb.encoded, size(eb), closure(eb))
      stored(dir / "leios").use { store =>
        for
          r <- rig(store, asking)
          _ <- typed(r.arrival.block(peer, request, eb.encoded))
          o <- r.shared.outstanding.get
          // both peers offer the closure: each is asked for the same jobs
          decision = LeiosFetchLogic.iteration[Id, Unit](
            env,
            _ => Left(()),
            horizon(request.point),
            Map(
              peer -> Map(request.point -> closureOffer),
              otherPeer -> Map(
                request.point -> closureOffer
              )
            ),
            Map.empty,
            o
          )
          _ <- r.shared.outstanding.set(decision.outstanding)
          reqs = (peerId: Id) =>
            decision.requests.get(peerId).fold(Vector.empty)(_.toVector).collect {
              case t: LeiosFetchRequest.BlockTxs => t
            }
          first <- reqs(peer).traverse(t =>
            typed(r.arrival.blockTxs(peer, t, offsetsOf(t).map(txs)))
          )
          between <- r.shared.outstanding.get
          again <- reqs(otherPeer).traverse(t =>
            typed(r.arrival.blockTxs(otherPeer, t, offsetsOf(t).map(txs)))
          )
          after <- r.shared.outstanding.get
          acquired <- r.acquired
        yield
          assert(reqs(otherPeer).nonEmpty)
          assertEquals(first, reqs(peer).map(_ => Right(())))
          assert(between.requestedJobsPerPeer.contains(otherPeer))
          assert(between.requestedBytesSizePerPeer.contains(otherPeer))
          assertEquals(again, reqs(otherPeer).map(_ => Right(())))
          assertEquals(
            acquired,
            Vector(bodyOf(request.point, eb), LeiosAcquisition.EbTxs(request.point))
          )
          assert(after.requestedJobsPerPeer.isEmpty)
          assert(after.requestedBytesSizePerPeer.isEmpty)
      }
  }

  /** Jobs of at most two transactions: a closure of four is two jobs, which one request covers. */
  private val pairs = env.copy(maxJobTxCount = 2)

  /** `eb` 's body, held by `r` from its announcement at slot 10, pruned with the immutable tip at
    * slot 11 and announced again at slot 20; `stock` fills the mempool, and the body arrives again.
    * Its new request is returned.
    */
  private def reacquired(r: Rig, eb: LeiosEb, stock: IO[Unit]): IO[LeiosFetchRequest.Block] =
    for
      _ <- r.shared.outstanding.update(_.prunedToImmTip(slot(11)))
      pruned <- r.shared.outstanding.get
      (reasking, again) = asked(eb.encoded, size(eb), closure(eb), pruned, 20)
      _ <- r.shared.outstanding.set(reasking)
      _ <- stock
      result <- typed(r.arrival.block(peer, again, eb.encoded))
    yield
      assertEquals(result, Right(()))
      again

  dirs.test("a reply for a pruned point retires none of the jobs of the same hash's newer point") {
    dir =>
      // the request for both jobs is in flight while its point is pruned and the endorser block is
      // announced at a newer one; the mempool now holds the first job's transactions, so the newer
      // point's job 0 is the old one's job 1
      val txs = Vector.tabulate(4)(tx)
      val eb = body(txs)
      val (asking, request) = asked(eb.encoded, size(eb), closure(eb))
      stored(dir / "leios").use { rocks =>
        TestControl.executeEmbed(
          for
            log <- Ref.of[IO, Vector[Written]](Vector.empty)
            index <- Ref.of[IO, Map[LeiosTxHash, Bytes]](Map.empty)
            r <- rig(
              new Recording(rocks, log),
              asking,
              mempool = LeiosMempoolTxs.of(index.get.map(indexed)),
              limits = pairs
            )
            stale <- acquired(r, eb, request)
            again <- reacquired(r, eb, index.set(indexOf(txs.take(2))))
            replaced <- r.shared.outstanding.get
            _ <- log.set(Vector.empty)
            late <- stale.traverse(req =>
              typed(r.arrival.blockTxs(peer, req, offsetsOf(req).map(txs)))
            )
            afterLate <- r.shared.outstanding.get
            lateWrites <- log.get
            (deciding, fresh) = closureRequests(afterLate, again.point)
            _ <- r.shared.outstanding.set(deciding)
            fetched <- fresh.traverse(req =>
              typed(r.arrival.blockTxs(peer, req, offsetsOf(req).map(txs)))
            )
            after <- r.shared.outstanding.get
            whole <- ok(rocks.lookupEbClosure(again.point))
          yield
            assertEquals(stale.map(_.jobs.length), Vector(2), "one request covers both jobs")
            assertEquals(late, Vector(Right(())), "the peer answered what it was asked")
            assertEquals(lateWrites, Vector.empty, "nothing of it is written")
            assertJobsLeft(replaced, again.point)
            assertEquals(held(afterLate, again.point), held(replaced, again.point))
            assert(afterLate.requestedJobsPerPeer.isEmpty, "its jobs are no longer in flight")
            assert(!afterLate.requestedBytesSizePerPeer.contains(peer), "its bytes are refunded")
            assertEquals(fresh.flatMap(offsetsOf), Vector(2, 3))
            assertEquals(fetched, fresh.map(_ => Right(())))
            assertNoJobLeft(after, again.point)
            assertEquals(whole.map(_.map(_._2)), Some(txs))
        )
      }
  }

  /** The requests the kernel queued for `vars`, taken. */
  private def queued(vars: LeiosPeerVars[IO]): IO[Vector[LeiosFetchRequest]] =
    Vector
      .empty[LeiosFetchRequest]
      .tailRecM(taken =>
        vars.requestsToSend.tryTake.map {
          case Some(LeiosRequestsToSend.Taken.Request(r))  => Left(taken :+ r)
          case Some(LeiosRequestsToSend.Taken.Stop) | None => Right(taken)
        }
      )

  dirs.test(
    "a peer that owes a pruned point's jobs is asked at once for the newer point's same-numbered job"
  ) { dir =>
    // the peer still owes the old point's jobs 0 and 1 and is the only one to offer the closure at
    // the newer one, whose job 0 is another job: the kernel's decision asks the peer for it before
    // the late reply comes, and keeps the offer while jobs remain there, as rc-2026w51 does
    val txs = Vector.tabulate(4)(tx)
    val eb = body(txs)
    val (asking, request) = asked(eb.encoded, size(eb), closure(eb))
    stored(dir / "leios").use { rocks =>
      TestControl.executeEmbed(
        for
          index <- Ref.of[IO, Map[LeiosTxHash, Bytes]](Map.empty)
          r <- rig(
            rocks,
            asking,
            mempool = LeiosMempoolTxs.of(index.get.map(indexed)),
            limits = pairs
          )
          stale <- acquired(r, eb, request)
          again <- reacquired(r, eb, index.set(indexOf(txs.take(2))))
          replies <- r.shared.bracketPeer(1, IsBigLedgerPeer.NotBigLedgerPeer)((id, vars) =>
            for
              _ <- vars.offerings.set(SortedMap(again.point -> closureOffer))
              _ <- LeiosFetchKernel.step(
                r.shared,
                pairs,
                IO.pure(Some(again.point.slot)),
                IO.pure(
                  LeiosFetchKernel.Forecasts[Unit](
                    _ => Left(()),
                    current => Some(LeiosVotingHorizon(current, slot(10)))
                  )
                )
              )
              fresh <- queued(vars).map(_.collect { case t: LeiosFetchRequest.BlockTxs => t })
              offersLeft <- vars.offerings.get
              late <- stale.traverse(req =>
                typed(r.arrival.blockTxs(id, req, offsetsOf(req).map(txs)))
              )
              fetched <- fresh.traverse(req =>
                typed(r.arrival.blockTxs(id, req, offsetsOf(req).map(txs)))
              )
              after <- r.shared.outstanding.get
            yield (fresh, offersLeft, late, fetched, after)
          )
          (fresh, offersLeft, late, fetched, after) = replies
          whole <- ok(rocks.lookupEbClosure(again.point))
        yield
          assertEquals(fresh.flatMap(offsetsOf), Vector(2, 3), "the newer point's job is asked for")
          assertEquals(offersLeft, SortedMap(again.point -> closureOffer), "its offer is kept")
          assertEquals(late, stale.map(_ => Right(())))
          assertEquals(fetched, fresh.map(_ => Right(())))
          assertNoJobLeft(after, again.point)
          assert(after.requestedJobsPerPeer.isEmpty, "nothing is in flight")
          assertEquals(whole.map(_.map(_._2)), Some(txs), "the closure completes")
      )
    }
  }

  dirs.test("a reply whose write lands after its point is pruned retires nothing of the newer's") {
    dir =>
      // the reply is taken while its point is tracked, both jobs pending; its write waits at the
      // gate while the point is pruned and the endorser block is held at a newer one
      val txs = Vector.tabulate(4)(tx)
      val eb = body(txs)
      val (asking, request) = asked(eb.encoded, size(eb), closure(eb))
      stored(dir / "leios").use { rocks =>
        TestControl.executeEmbed(
          for
            gate <- (Deferred[IO, Unit], Deferred[IO, Unit]).mapN(TxsGate.apply)
            first <- Ref.of[IO, List[TxsGate]](List(gate))
            index <- Ref.of[IO, Map[LeiosTxHash, Bytes]](Map.empty)
            r <- rig(
              new GatedTxs(rocks, first),
              asking,
              mempool = LeiosMempoolTxs.of(index.get.map(indexed)),
              limits = pairs
            )
            stale <- acquired(r, eb, request)
            replying <- stale
              .traverse(req => typed(r.arrival.blockTxs(peer, req, offsetsOf(req).map(txs))))
              .start
            _ <- gate.reached.get
            again <- reacquired(r, eb, index.set(indexOf(txs.take(2))))
            replaced <- r.shared.outstanding.get
            _ <- gate.open.complete(())
            replies <- replying.joinWithNever
            landed <- r.shared.outstanding.get
            (deciding, fresh) = closureRequests(landed, again.point)
            _ <- r.shared.outstanding.set(deciding)
            fetched <- fresh.traverse(req =>
              typed(r.arrival.blockTxs(peer, req, offsetsOf(req).map(txs)))
            )
            after <- r.shared.outstanding.get
            whole <- ok(rocks.lookupEbClosure(again.point))
          yield
            assertEquals(stale.map(_.jobs.length), Vector(2), "one request covers both jobs")
            assertEquals(replies, Vector(Right(())))
            assertJobsLeft(replaced, again.point)
            assertEquals(held(landed, again.point), held(replaced, again.point))
            assert(landed.requestedJobsPerPeer.isEmpty, "its jobs are no longer in flight")
            assert(!landed.requestedBytesSizePerPeer.contains(peer), "its bytes are refunded")
            assertEquals(fresh.flatMap(offsetsOf), Vector(2, 3))
            assertEquals(fetched, fresh.map(_ => Right(())))
            assertNoJobLeft(after, again.point)
            assertEquals(whole.map(_.map(_._2)), Some(txs))
        )
      }
  }

  dirs.test(
    "the client disconnects a peer whose transactions are not the sizes the endorser block declares, even if they add up to their job's size, without writing them"
  ) { dir =>
    // the body declares the first two sizes swapped, so their job's count and total size check out;
    // the third transaction is in a job of its own
    val txs = Vector.tabulate(3)(tx)
    val declared = Vector(txs(1).size, txs(0).size, txs(2).size)
    val eb = LeiosStoreSuite.eb(
      NonEmptyVector.fromVectorUnsafe(
        txs.zip(declared).map((t, n) => LeiosEb.hashTx(t) -> word32(n.toLong))
      )
    )
    val (asking, request) = asked(eb.encoded, size(eb), closure(eb))
    stored(dir / "leios").use { store =>
      for
        r <- rig(store, asking, limits = pairs)
        requests <- acquired(r, eb, request)
        first = requests.head.copy(jobs =
          NonEmptyMap.one(requests.head.jobs.head._1, requests.head.jobs.head._2)
        )
        result <- typed(r.arrival.blockTxs(peer, first, txs.take(2)))
        notes <- r.acquired
        held <- ok(store.batchRetrieveTxs(request.point, SortedSet.from(txs.indices)))
      yield
        assertEquals(requests.flatMap(_.jobs.keys.toSortedSet.toVector), Vector(0, 1))
        assertEquals(
          result,
          fault(LeiosFetchFault.JobCommitmentMismatch(request.point, first.jobs.head._1))
        )
        assertEquals(notes, Vector(bodyOf(request.point, eb)))
        assertEquals(held, SortedMap.empty[Int, Bytes], "nothing written")
    }
  }

  dirs.test(
    "the client acquires a body only at its own point, even if the endorser block was announced at a newer point while it was being written"
  ) { dir =>
    val eb = body(Vector.tabulate(2)(tx))
    val (asking, request) = asked(eb.encoded, size(eb), closure(eb))
    val newer = EbPoint(slot(12), request.point.hash)
    writing(dir, asking, request, eb)(
      _.announced(AnnouncementFields(ElId(newer.slot, issuer), newer.hash, size(eb)), None)._1
    ).map { (notes, after) =>
      assertEquals(notes, Vector(bodyOf(request.point, eb)))
      assertEquals(held(after, newer), Some(EbFetchState.NoBody))
    }
  }

  dirs.test(
    "the client acquires nothing for a body whose point was pruned while it was being written, and fetches the endorser block again at a newer point"
  ) { dir =>
    val eb = body(Vector.tabulate(2)(tx))
    val (asking, request) = asked(eb.encoded, size(eb), closure(eb))
    val newer = EbPoint(slot(12), request.point.hash)
    writing(dir, asking, request, eb)(
      _.prunedToImmTip(slot(11))
        .announced(AnnouncementFields(ElId(newer.slot, issuer), newer.hash, size(eb)), None)
        ._1
    ).map { (notes, after) =>
      assertEquals(notes, Vector.empty)
      assertEquals(held(after, request.point), None)
      assertEquals(held(after, newer), Some(EbFetchState.NoBody))
    }
  }

  /** The answer with `eb` 's body, whose write waits while `meanwhile` changes the state: what was
    * acquired, and the state after. The body's settlement wakes the decision again, whatever it
    * finds (`test_prunedWhileWriting`, which takes the arrival's own signal first).
    */
  private def writing(
      dir: Path,
      asking: LeiosOutstanding[Id],
      request: LeiosFetchRequest.Block,
      eb: LeiosEb
  )(
      meanwhile: LeiosOutstanding[Id] => LeiosOutstanding[Id]
  ): IO[(Vector[LeiosAcquisition], LeiosOutstanding[Id])] =
    stored(dir / "leios").use { store =>
      for
        gate <- (Queue.unbounded[IO, Unit], Deferred[IO, Unit]).mapN(BodyGate.apply)
        r <- rig(new Gated(store, gate), asking)
        client <- typed(r.arrival.block(peer, request, eb.encoded)).start
        _ <- gate.reached.take
        arrived <- r.shared.ready.tryTake
        _ <- r.shared.outstanding.update(meanwhile)
        _ <- gate.open.complete(())
        result <- client.joinWithNever
        woken <- r.shared.ready.tryTake
        notes <- r.acquired
        after <- r.shared.outstanding.get
      yield
        assertEquals(result, Right(()))
        assert(arrived.nonEmpty, "the arrival wakes the decision")
        assert(woken.nonEmpty, "the settlement wakes the decision")
        (notes, after)
    }

  dirs.test("of two replies with a body whose writes overlap, one settles and nothing is lost") {
    dir =>
      val eb = body(Vector.tabulate(2)(tx))
      val (asking, request) = asked(eb.encoded, size(eb), closure(eb))
      stored(dir / "leios").use { store =>
        for
          gate <- (Queue.unbounded[IO, Unit], Deferred[IO, Unit]).mapN(BodyGate.apply)
          r <- rig(new Gated(store, gate), asking)
          clients <- Vector(peer, otherPeer).traverse(id =>
            typed(r.arrival.block(id, request, eb.encoded)).start
          )
          // both are writing before either settles
          _ <- gate.reached.take.replicateA_(2)
          _ <- gate.open.complete(())
          results <- clients.traverse(_.joinWithNever)
          notes <- r.acquired
          after <- r.shared.outstanding.get
        yield
          assertEquals(results, Vector(Right(()), Right(())))
          assertEquals(notes, Vector(bodyOf(request.point, eb)))
          assertJobsLeft(after, request.point)
      }
  }

  dirs.test("a body that arrives once its point holds it is dropped, not written again") { dir =>
    val eb = body(Vector.tabulate(2)(tx))
    val (asking, request) = asked(eb.encoded, size(eb), closure(eb))
    stored(dir / "leios").use { rocks =>
      for
        log <- Ref.of[IO, Vector[Written]](Vector.empty)
        r <- rig(new Recording(rocks, log), asking)
        first <- typed(r.arrival.block(peer, request, eb.encoded))
        held <- r.shared.outstanding.get
        again <- typed(r.arrival.block(otherPeer, request, eb.encoded))
        after <- r.shared.outstanding.get
        notes <- r.acquired
        writes <- log.get
      yield
        assertEquals((first, again), (Right(()), Right(())))
        assertEquals(notes, Vector(bodyOf(request.point, eb)))
        assertEquals(writes, Vector(Written.Body(Vector.empty)))
        assertEquals(after, held)
    }
  }

  dirs.test(
    "of two replies with a closure's transactions whose writes overlap, the closure is acquired once"
  ) { dir =>
    val txs = Vector.tabulate(2)(tx)
    val eb = body(txs)
    val (asking, request) = asked(eb.encoded, size(eb), closure(eb))
    stored(dir / "leios").use { store =>
      for
        gates <- (Deferred[IO, Unit], Deferred[IO, Unit]).mapN(TxsGate.apply).replicateA(2)
        waiting <- Ref.of[IO, List[TxsGate]](gates)
        r <- rig(new GatedTxs(store, waiting), asking)
        requests <- acquired(r, eb, request)
        clients <- Vector(peer, otherPeer).traverse(id =>
          typed(r.arrival.blockTxs(id, requests.head, txs)).start
        )
        _ <- gates.traverse_(_.reached.get)
        _ <- gates.traverse_(_.open.complete(()))
        results <- clients.traverse(_.joinWithNever)
        notes <- r.acquired
      yield
        assertEquals(requests.size, 1)
        assertEquals(results, Vector(Right(()), Right(())))
        assertEquals(
          notes,
          Vector(bodyOf(request.point, eb), LeiosAcquisition.EbTxs(request.point))
        )
    }
  }

  /** Acquire an endorser block and then, after `between`, one at a newer point that lists a
    * transaction of the first's and one of its own, a peer sending whatever is asked for
    * (`acquireSharing`, `Test/Consensus/Leios/LeiosFetch/Replies.hs` of `ouroboros-consensus-
    * diffusion/test/consensus-test` at ouroboros-consensus d6856cd1): the offsets asked for of the
    * second's closure, with what the store then holds of it and what the transaction cache says of
    * where the shared one is.
    */
  private def acquireSharing(store: LeiosStore[IO])(between: (Rig, EbPoint) => IO[Unit]) =
    val (firstTxs, secondTxs) = (Vector(tx(0), tx(1)), Vector(tx(1), tx(2)))
    val (first, second) = (body(firstTxs), body(secondTxs))
    val (asking, request) = asked(first.encoded, size(first), closure(first))
    for
      r <- rig(store, asking)
      requests <- acquired(r, first, request)
      _ <- requests.traverse_(req =>
        typed(r.arrival.blockTxs(peer, req, offsetsOf(req).map(firstTxs)))
          .map(assertEquals(_, Right(())))
      )
      held <- r.shared.outstanding.get
      (reasking, next) = asked(second.encoded, size(second), closure(second), held, 12)
      _ <- r.shared.outstanding.set(reasking)
      _ <- between(r, next.point)
      nextRequests <- acquired(r, second, next)
      // the one request the decision logic makes of a peer that offers the closure
      _ = assertEquals(nextRequests.size, 1)
      _ <- nextRequests.traverse_(req =>
        typed(r.arrival.blockTxs(peer, req, offsetsOf(req).map(secondTxs)))
          .map(assertEquals(_, Right(())))
      )
      notes <- r.acquired
      whole <- ok(store.lookupEbClosure(next.point))
      index <- r.shared.txCache.snapshot
    yield
      assertEquals(
        notes,
        Vector(
          bodyOf(request.point, first),
          LeiosAcquisition.EbTxs(request.point),
          bodyOf(next.point, second),
          LeiosAcquisition.EbTxs(next.point)
        )
      )
      assertEquals(whole.map(_.map(_._2)), Some(secondTxs))
      // a fill lands like a transaction fetched, so the next body fills from here
      assertEquals(
        index.lookupTxLocation(LeiosEb.hashTx(tx(1))),
        Some(TxLocation(next.point, 0))
      )
      nextRequests.flatMap(offsetsOf)

  dirs.test(
    "the client fills a transaction another endorser block landed, and fetches the rest"
  )(dir =>
    stored(dir / "leios").use(
      acquireSharing(_)((_, _) => IO.unit).map(assertEquals(_, Vector(1)))
    )
  )

  dirs.test(
    "the client fetches all of a body's transactions once the point holding some of them leaves the LeiosTxCache"
  )(dir =>
    stored(dir / "leios").use(
      acquireSharing(_)((r, next) => r.shared.txCache.evictOlderThan(next.slot))
        .map(assertEquals(_, Vector(0, 1)))
    )
  )

  dirs.test(
    "a transaction whose recorded place holds nothing is fetched, and the closure completed with it"
  ) { dir =>
    // as where the store collected the place since it was recorded
    val (olderEb, txs) = (body(Vector(tx(1), tx(2))), Vector(tx(0), tx(1)))
    val older = pointOf(olderEb.encoded, 5)
    val eb = body(txs)
    val (asking, request) = asked(eb.encoded, size(eb), closure(eb))
    stored(dir / "leios").use { rocks =>
      for
        log <- Ref.of[IO, Vector[Written]](Vector.empty)
        r <- rig(new Recording(rocks, log), asking)
        _ <- r.shared.txCache.insertBody(older, olderEb)
        _ <- r.shared.txCache.insertValidatedCounted(
          older,
          Vector(0 -> LeiosEb.hashTx(tx(1))),
          VersionWord16.toVersionWord16(xyz.kd5ujc.scarab.ledger.era.Version.lit(12))
        )
        requests <- acquired(r, eb, request)
        writes <- log.get
        _ <- requests.traverse_(req =>
          typed(r.arrival.blockTxs(peer, req, offsetsOf(req).map(txs)))
        )
        notes <- r.acquired
        whole <- ok(rocks.lookupEbClosure(request.point))
      yield
        // the fill was tried, and found nothing
        assertEquals(
          writes,
          Vector(Written.Body(Vector.empty, Vector(LocalFill(1, TxLocation(older, 0)))))
        )
        assertEquals(requests.flatMap(offsetsOf), Vector(0, 1))
        assertEquals(
          notes,
          Vector(bodyOf(request.point, eb), LeiosAcquisition.EbTxs(request.point))
        )
        assertEquals(whole.map(_.map(_._2)), Some(txs))
    }
  }

  dirs.test("a transaction the mempool holds is given to the write rather than filled") { dir =>
    val txs = Vector(tx(0), tx(1), tx(2))
    val eb = body(txs)
    val (asking, request) = asked(eb.encoded, size(eb), closure(eb))
    val olderEb = body(Vector(tx(1), tx(2)))
    val older = pointOf(olderEb.encoded, 5)
    stored(dir / "leios").use { rocks =>
      for
        _ <- ok(
          rocks.writeEbBody(
            older,
            olderEb,
            Vector.empty,
            SortedMap(0 -> tx(1), 1 -> tx(2))
          )
        )
        log <- Ref.of[IO, Vector[Written]](Vector.empty)
        r <- rig(new Recording(rocks, log), asking, mempool = mempoolOf(Vector(tx(1))))
        _ <- r.shared.txCache.insertBody(older, olderEb)
        _ <- r.shared.txCache.insertLandedTxs(
          older,
          Vector(0, 1).map(o => o -> LeiosEb.hashTx(tx(o + 1))),
          TxState.Inserted(())
        )
        requests <- acquired(r, eb, request)
        writes <- log.get
        look <- r.shared.txCache.lookup
      yield
        assertEquals(
          writes,
          Vector(Written.Body(Vector(1), Vector(LocalFill(2, TxLocation(older, 1)))))
        )
        assertEquals(requests.flatMap(offsetsOf), Vector(0))
        // the mempool's is recorded as it validated it, the fill as the cache held it
        assert(look(LeiosEb.hashTx(tx(1))).exists(_ != TxState.Inserted(())))
        assertEquals(look(LeiosEb.hashTx(tx(2))), Some(TxState.Inserted(())))
    }
  }

  dirs.test("a closure completed at one point completes it at no other point of the same hash") {
    dir =>
      // an endorser block announced in two slots, its body held at both and its closure asked for at
      // each: what is acquired is named at the point it was fetched for, and the other is still asked
      // for
      val txs = Vector.tabulate(2)(tx)
      val eb = body(txs)
      val (asking, request) = asked(eb.encoded, size(eb), closure(eb))
      stored(dir / "leios").use { store =>
        for
          r <- rig(store, asking)
          requests <- acquired(r, eb, request)
          held <- r.shared.outstanding.get
          (reasking, later) = asked(eb.encoded, size(eb), closure(eb), held, 12)
          _ <- r.shared.outstanding.set(reasking)
          laterRequests <- acquired(r, eb, later)
          bodies <- r.acquired
          _ <- requests.traverse_(req => typed(r.arrival.blockTxs(peer, req, txs)))
          one <- r.acquired
          between <- r.shared.outstanding.get
          _ <- laterRequests.traverse_(req => typed(r.arrival.blockTxs(peer, req, txs)))
          other <- r.acquired
        yield
          assertEquals(request.point.hash, later.point.hash)
          assertEquals(bodies, Vector(bodyOf(request.point, eb), bodyOf(later.point, eb)))
          assertEquals(one, Vector(LeiosAcquisition.EbTxs(request.point)))
          assertNoJobLeft(between, request.point)
          assertJobsLeft(between, later.point)
          assertEquals(other, Vector(LeiosAcquisition.EbTxs(later.point)))
      }
  }

  dirs.test(
    "an endorser block held whole and announced again is acquired there only once it is fetched there"
  ) { dir =>
    // the announcement alone acquires nothing, so the voter does not vote again on it; once its
    // body is fetched for the newer slot, the store already holds its transactions
    val txs = Vector.tabulate(2)(tx)
    val eb = body(txs)
    val (asking, request) = asked(eb.encoded, size(eb), closure(eb))
    val (again, newest) = (pointOf(eb.encoded, 12), pointOf(eb.encoded, 14))
    def announcedAt(p: EbPoint) =
      LeiosAnnouncementToFocus(AnnouncementFields(ElId(p.slot, issuer), p.hash, size(eb)), None)
    stored(dir / "leios").use { store =>
      for
        r <- rig(store, asking)
        requests <- acquired(r, eb, request)
        _ <- requests.traverse_(req => typed(r.arrival.blockTxs(peer, req, txs)))
        first <- r.acquired
        _ <- Vector(again, newest).traverse_(p =>
          r.shared.toFocus.offer(announcedAt(p)) *> LeiosFetchKernel.focusAnnounced(r.shared)
        )
        onAnnouncement <- r.acquired
        tracked <- r.shared.outstanding.get
        (reasking, later) = asked(eb.encoded, size(eb), closure(eb), tracked, 12)
        _ <- r.shared.outstanding.set(reasking)
        laterRequests <- acquired(r, eb, later)
        offered <- r.acquired
        after <- r.shared.outstanding.get
        points <- ok(store.scanEbPoints)
      yield
        assertEquals(
          first,
          Vector(bodyOf(request.point, eb), LeiosAcquisition.EbTxs(request.point))
        )
        assertEquals(onAnnouncement, Vector.empty, "an announcement acquires nothing")
        assertEquals(held(tracked, again), Some(EbFetchState.NoBody))
        assertEquals(held(tracked, newest), Some(EbFetchState.NoBody))
        assertEquals(later.point, again)
        assertEquals(laterRequests, Vector.empty, "nothing of the closure is left to fetch")
        assertEquals(offered, Vector(bodyOf(again, eb), LeiosAcquisition.EbTxs(again)))
        assertEquals(held(after, newest), Some(EbFetchState.NoBody))
        assertEquals(points, Vector(request.point, again))
    }
  }

  dirs.test("a closure is asked for at the slot it is offered at, not its hash's newest") { dir =>
    // a server that does not hold the endorser block at the slot asked for ends the connection
    val txs = Vector.tabulate(2)(tx)
    val eb = body(txs)
    val (asking, request) = asked(eb.encoded, size(eb), closure(eb))
    stored(dir / "leios").use { store =>
      for
        r <- rig(store, asking)
        _ <- typed(r.arrival.block(peer, request, eb.encoded))
        held <- r.shared.outstanding.get
        (reasking, newer) = asked(eb.encoded, size(eb), closure(eb), held, 12)
        _ <- r.shared.outstanding.set(reasking)
        _ <- typed(r.arrival.block(peer, newer, eb.encoded))
        both <- r.shared.outstanding.get
      yield
        assertJobsLeft(both, request.point)
        assertJobsLeft(both, newer.point)
        Vector(request.point, newer.point).foreach { p =>
          val requests = closureRequests(both, p)._2
          assert(requests.nonEmpty)
          assertEquals(requests.map(_.point).distinct, Vector(p))
        }
    }
  }

  /** The announcement of `forged` in the issuer's election of slot `at`, its onset unknown. */
  private def announcing(
      at: xyz.kd5ujc.scarab.protocol.LeiosWord.Word64,
      forged: ForgedLeiosEb
  ): LeiosAnnouncementToFocus =
    LeiosAnnouncementToFocus(
      AnnouncementFields(ElId(at, issuer), forged.point.hash, size(forged.body)),
      None
    )

  /** The endorser block of [[closureTxs]], as the node's own forge produces it in slot `at`. */
  private def forgedAt(at: Long): ForgedLeiosEb =
    ForgedLeiosEb.forge(
      BigInt(at),
      VersionWord16.toVersionWord16(xyz.kd5ujc.scarab.ledger.era.Version.lit(12)),
      NonEmptyVector.fromVectorUnsafe(
        closureTxs.map(
          DijkstraClosure.deserializeTxForLeios(_).fold(e => fail(e.toString), identity)
        )
      )
    )

  dirs.test(
    "the client acquires the closure of an endorser block the node forged at a point whose body it already held, without acquiring the body again"
  ) { dir =>
    val forged = forgedAt(10)
    val (txs, eb) = (forged.closure.toVector.map(_._2), forged.body)
    val (asking, request) = asked(eb.encoded, size(eb), closure(eb))
    val p = request.point
    stored(dir / "leios").use { store =>
      for
        r <- rig(store, asking)
        requests <- acquired(r, eb, request)
        _ <- r.arrival.forged(announcing(p.slot, forged), forged)
        notes <- r.acquired
        // the peer's transactions then come for nothing
        late <- requests.traverse(req => typed(r.arrival.blockTxs(peer, req, txs)))
        after <- r.shared.outstanding.get
        later <- r.acquired
      yield
        assertEquals(notes, Vector(bodyOf(p, eb), LeiosAcquisition.EbTxs(p)))
        assertEquals(late, Vector(Right(())))
        assertEquals(later, Vector.empty, "nothing more is acquired")
        assertNoJobLeft(after, p)
        assert(after.requestedJobsPerPeer.isEmpty)
        assert(after.requestedBytesSizePerPeer.isEmpty)
    }
  }

  dirs.test(
    "the client emits nothing more for an endorser block the node forged again at a point whose closure it already acquired, and acquires it at a newer one"
  ) { dir =>
    val eb = forgedAt(10).body
    def at(n: Long): EbPoint = EbPoint(slot(n), LeiosEb.hashOf(eb.transactions.toVector))
    def forge(r: Rig, n: Long): IO[Vector[LeiosAcquisition]] =
      r.arrival.forged(announcing(slot(n), forgedAt(n)), forgedAt(n)) *> r.acquired
    stored(dir / "leios").use { store =>
      for
        r <- rig(store, LeiosOutstanding.empty[Id](StdGen.mk(4), slot(0)))
        first <- forge(r, 10)
        again <- forge(r, 10)
        newer <- forge(r, 12)
        after <- r.shared.outstanding.get
        points <- ok(store.scanEbPoints)
      yield
        def both(n: Long) =
          Vector(bodyOf(at(n), eb, AcquiredFrom.Forged), LeiosAcquisition.EbTxs(at(n)))
        assertEquals(first, both(10))
        assertEquals(again, Vector.empty)
        assertEquals(newer, both(12))
        assertNoJobLeft(after, at(10))
        assertNoJobLeft(after, at(12))
        assertEquals(points, Vector(at(10), at(12)))
    }
  }

  dirs.test("a client stopped while its answer is written loses neither the write nor its report") {
    dir =>
      val eb = body(Vector.tabulate(2)(tx))
      val (asking, request) = asked(eb.encoded, size(eb), closure(eb))
      stored(dir / "leios").use { store =>
        for
          gate <- (Queue.unbounded[IO, Unit], Deferred[IO, Unit]).mapN(BodyGate.apply)
          r <- rig(new Gated(store, gate), asking)
          client <- typed(r.arrival.block(peer, request, eb.encoded)).start
          _ <- gate.reached.take
          stopping <- client.cancel.start
          _ <- gate.open.complete(())
          _ <- stopping.joinWithNever
          notes <- r.acquired
          after <- r.shared.outstanding.get
        yield
          assertEquals(notes, Vector(bodyOf(request.point, eb)))
          assertJobsLeft(after, request.point)
      }
  }

  dirs.test("the store's failure stops the node and is never the peer's fault") { dir =>
    val eb = body(Vector.tabulate(3)(tx))
    val (asking, request) = asked(eb.encoded, size(eb), closure(eb))
    stored(dir / "leios").use { store =>
      val failing = new Failing(store, LeiosStoreError.Closed)
      for
        r <- rig(failing, asking)
        // the answer is the peer's to give and it gave it: what reaches the node's sink is the
        // store's error, and nothing is settled or reported
        result <- typed(r.arrival.block(peer, request, eb.encoded))
        error <- r.fatal.get
        after <- r.shared.outstanding.get
        notes <- r.acquired
      yield
        assertEquals(result, Right(()))
        assertEquals(error, LeiosStoreError.Closed)
        assertEquals(notes, Vector.empty)
        assertEquals(held(after, request.point), Some(EbFetchState.NoBody))
    }
  }

  dirs.test("the store's failure stops the node also where the client was stopped meanwhile") {
    dir =>
      val eb = body(Vector.tabulate(3)(tx))
      val (asking, request) = asked(eb.encoded, size(eb), closure(eb))
      stored(dir / "leios").use { store =>
        for
          gate <- (Queue.unbounded[IO, Unit], Deferred[IO, Unit]).mapN(BodyGate.apply)
          log <- Deferred[IO, Unit]
          r <- rig(
            new Gated(new Failing(store, LeiosStoreError.Closed), gate),
            asking,
            logging = log.get
          )
          control <- TestControl.execute(
            typed(r.arrival.block(peer, request, eb.encoded)).start
              .flatMap(client => gate.reached.take *> client.cancel)
          )
          // the stop waits for the write, which is at the gate
          _ <- control.tick
          waiting <- control.results
          // it does not wait for the failure's report, whose log is held
          _ <- gate.open.complete(()) *> control.tick
          stopped <- control.results
          _ <- log.complete(()) *> control.tick
          error <- r.fatal.tryGet
        yield
          assertEquals(waiting, None)
          assert(stopped.exists(_.isSuccess), s"$stopped")
          assertEquals(error, Some(LeiosStoreError.Closed))
      }
  }

  dirs.test("an answer waits for a slot of the writers' queue, and can be stopped waiting") { dir =>
    // one slot: the first answer's write holds it at the gate; the second waits for it and writes
    // nothing, until its client is stopped or the first write lands
    val eb = body(Vector.tabulate(3)(tx))
    val (asking, request) = asked(eb.encoded, size(eb), closure(eb))
    stored(dir / "leios").use { store =>
      for
        gate <- (Queue.unbounded[IO, Unit], Deferred[IO, Unit]).mapN(BodyGate.apply)
        r <- rig(new Gated(store, gate), asking, depth = 1)
        answer = (id: Id) => typed(r.arrival.block(id, request, eb.encoded))
        (others, stop) <- (Deferred[IO, Unit], Deferred[IO, Unit]).tupled
        control <- TestControl.execute(
          (
            answer(peer),
            others.get *> answer(otherPeer),
            others.get *> answer(peer).race(stop.get)
          ).parTupled
        )
        // the first holds the slot before the others come
        _ <- control.tick
        _ <- others.complete(())
        _ <- control.tick
        writing <- gate.reached.tryTakeN(None)
        _ <- stop.complete(())
        _ <- control.tick
        waiting <- control.results
        _ <- gate.open.complete(())
        _ <- control.tick
        ended <- control.results
        admitted <- gate.reached.tryTakeN(None)
        notes <- r.acquired
      yield
        assertEquals(writing.size, 1, "the others wait for the slot")
        assertEquals(waiting, None)
        assert(ended.exists(_.isSuccess), s"the answers are taken: $ended")
        assertEquals(admitted.size, 1, "one of them was stopped, the other admitted")
        assertEquals(notes, Vector(bodyOf(request.point, eb)))
    }
  }

  test("a transaction's bytes are the ones inside its tag 24, as the reference hashes them") {
    val inner = tx(3)
    val wire = LeiosFetch.encode(LeiosFetch.Message.BlockTxs(Vector(inner)))
    val decoded = wire.flatMap(LeiosFetch.decodePrefix(LeiosFetch.State.BlockTxs, _))
    // `[4, [24(bytes)]]`: the tag's content is the transaction's encoding
    val tagged = Vector(0xd8.toByte, 0x18.toByte, (0x40 + inner.size).toByte) ++ inner.toArray
    assert(wire.exists(_.toArray.toSeq.endsWith(tagged)))
    assertEquals(decoded.map(_._1), Right(LeiosFetch.Message.BlockTxs(Vector(inner))))
    // and its job's commitment is over the hash of those bytes (`hashLeiosTx = hashTxBytes . cbor`)
    decoded.map(_._1) match
      case Right(LeiosFetch.Message.BlockTxs(Vector(got))) =>
        assertEquals(LeiosEb.hashTx(got), LeiosEb.hashTx(inner))
      case other => fail(s"not decoded: $other")
  }

  dirs.test("a body refused in the client's receiver ends the client with the peer's fault") {
    dir =>
      val eb = body(Vector.tabulate(3)(tx))
      val other = body(Vector.tabulate(2)(tx))
      val (asking, request) = asked(eb.encoded, size(eb), closure(eb))
      val lying = new LeiosFetchRequestHandler[IO]:
        def block(point: EbPoint)(using Raise[IO, NetworkError]) =
          IO.pure(other.encoded)
        def blockTxs(point: EbPoint, bitmaps: TxBitmaps)(using Raise[IO, NetworkError]) =
          IO.pure(Vector.empty[Bytes])
      stored(dir / "leios").use { store =>
        rig(store, asking).flatMap { r =>
          typed(
            linked(protocols = Set(Protocols.LeiosFetch)).use { (c, s) =>
              for
                cc <- c.channel(Protocols.LeiosFetch)
                sc <- s.channel(Protocols.LeiosFetch)
                job = LeiosFetchJob
                  .Block[IO](request.point, txs => r.arrival.block(peer, request, txs))
                jobs <- Queue.unbounded[IO, LeiosFetchJob[IO]]
                _ <- jobs.offer(job)
                result <- Fibers
                  .scoped[IO, NetworkError, Unit](NetworkError.Defect(_))(
                    LeiosFetchServer.run(sc, lying)
                  )
                  .background
                  .surround(
                    typed(
                      LeiosFetchPipelined.run[IO, Unit](
                        cc,
                        jobs.take.map(Right(_))
                      )
                    )
                  )
              yield result
            }
          ).map(result =>
            assertEquals(
              result,
              Right(
                fault(
                  LeiosFetchFault.BodyHashMismatch(
                    request.point,
                    LeiosEb.hashOf(other.transactions.toVector)
                  )
                )
              )
            )
          )
        }
      }
  }

  /** A store whose writes of a body fail with `error`. */
  private final class Failing(underlying: LeiosStore[IO], error: LeiosStoreError)
      extends ForwardingLeiosStore(underlying):
    override def writeEbBody(
        point: EbPoint,
        body: LeiosEb,
        fills: Vector[LocalFill],
        txs: SortedMap[Int, Bytes]
    )(using Raise[IO, LeiosStoreError]): IO[BodyWriteReceipt] = error.raise[IO, BodyWriteReceipt]

  /** A gate of [[Gated]]: told each write that reaches it, and what they wait for. */
  private final case class BodyGate(reached: Queue[IO, Unit], open: Deferred[IO, Unit])

  /** A store whose writes of a body wait at `gate`. */
  private final class Gated(underlying: LeiosStore[IO], gate: BodyGate)
      extends ForwardingLeiosStore(underlying):
    override def writeEbBody(
        point: EbPoint,
        body: LeiosEb,
        fills: Vector[LocalFill],
        txs: SortedMap[Int, Bytes]
    )(using Raise[IO, LeiosStoreError]): IO[BodyWriteReceipt] =
      gate.reached.offer(()) *> gate.open.get *> underlying.writeEbBody(point, body, fills, txs)

  /** A gate of [[GatedTxs]]: completed when a write reaches it, and the write's wait. */
  private final case class TxsGate(reached: Deferred[IO, Unit], open: Deferred[IO, Unit])

  /** A store whose first writes of transactions each say they have reached the gate `gates` holds
    * for them, and wait there until it opens.
    */
  private final class GatedTxs(underlying: LeiosStore[IO], gates: Ref[IO, List[TxsGate]])
      extends ForwardingLeiosStore(underlying):
    override def writeTxs(point: EbPoint, txs: SortedMap[Int, Bytes])(using
        Raise[IO, LeiosStoreError]
    ): IO[TxWriteReceipt] =
      gates
        .modify(left => (left.drop(1), left.headOption))
        .flatMap(_.traverse_(g => g.reached.complete(()) *> g.open.get)) *>
        underlying.writeTxs(point, txs)

  /** A write of [[Recording]], with the offsets of the transactions given and the fills. */
  private enum Written derives CanEqual:
    case Body(offsets: Vector[Int], fills: Vector[LocalFill] = Vector.empty)
    case Txs(offsets: Vector[Int])

  /** A store that records its writes in the order they land. */
  private final class Recording(underlying: LeiosStore[IO], log: Ref[IO, Vector[Written]])
      extends ForwardingLeiosStore(underlying):
    override def writeEbBody(
        point: EbPoint,
        body: LeiosEb,
        fills: Vector[LocalFill],
        txs: SortedMap[Int, Bytes]
    )(using Raise[IO, LeiosStoreError]): IO[BodyWriteReceipt] =
      underlying.writeEbBody(point, body, fills, txs) <*
        log.update(_ :+ Written.Body(txs.keys.toVector, fills))
    override def writeTxs(point: EbPoint, txs: SortedMap[Int, Bytes])(using
        Raise[IO, LeiosStoreError]
    ): IO[TxWriteReceipt] =
      underlying.writeTxs(point, txs) <* log.update(_ :+ Written.Txs(txs.keys.toVector))
