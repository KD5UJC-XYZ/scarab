// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

import cats.data.{NonEmptyMap, NonEmptyVector}
import cats.effect.IO
import cats.syntax.all.*
import fs2.io.file.Files
import scala.collection.immutable.{SortedMap, SortedSet}
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.{AcquiredFrom, BytesSize, LeiosAcquisition, TxState}
import xyz.kd5ujc.scarab.consensus.leios.fetch.{
  ArrivalBytes,
  ClosureCompletion,
  ClosureSummary,
  EbProgress,
  ElectionFocus,
  FetchEvent,
  FetchRequest
}
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.ledger.era.rules.DijkstraClosure
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.protocol.{LeiosFetchFault, ReferenceBuild, TxLocation}
import xyz.kd5ujc.scarab.storage.{
  BodyWriteReceipt,
  LeiosEb,
  LeiosStore,
  LeiosStoreError,
  LeiosWrite,
  RocksLeiosStore,
  TxWriteReceipt,
  UnexpectedLeiosStore,
  writeEbBody,
  writeTxs
}
import xyz.kd5ujc.scarab.storage.LeiosStoreSuite.ok

import LocalReuse.LocalSource
import RepliesFixture.*

/** `Test/Consensus/Leios/LeiosFetch/Replies.hs` of ouroboros-consensus ee9649b0, each case under
  * its name there. The node has one store, on disk, where the reference runs the forge's cases over
  * two. A forged endorser block's transactions decode here, so a case with a forge in it uses one
  * of the testnet's transactions, not the fixture.
  */
class RepliesSuite extends FailsOnUncaught:
  private val dirs = ResourceFunFixture(Files.forAsync[IO].tempDirectory)

  /** A case over a fresh store. */
  private def over(name: String)(body: RocksLeiosStore[IO] => IO[Unit])(using
      munit.Location
  ): Unit = dirs.test(name)(dir => stored(dir / "leios").use(body))

  private val point = fixture.point

  /** The fixture's body received, and its acquisition. */
  private def acquireBody(ctx: Context, block: Block = fixture): IO[Unit] =
    ctx.receive(peer, block) *>
      ctx.awaitNotes(1).map(assertEquals(_, Vector(Note.Body(block.point))))

  private def full(block: Block): Vector[Note] =
    Vector(Note.Body(block.point), Note.Closure(block.point))

  private def bytes(size: BytesSize): Word64 = Word64.fromUnsigned(size.toLong)
  private val zero = bytes(BytesSize.zero)

  // retire everything not promoted below slot 6
  private def retireTarget(store: LeiosStore[IO]): IO[Unit] =
    ok(store.promoteToImmutable(slot(6), Vector.empty) *> store.garbageCollect)

  test("serialized body validation keeps exact bytes and rejects invalid payloads") {
    val request = fixture.request()
    val raw = fixture.eb.encoded
    assertEquals(Replies.validated(request, raw, ReferenceBuild.Leios).map(_.encoded), Right(raw))
    val twice = raw ++ raw
    val malformed = point.copy(hash = hashOf(twice))
    Replies.validated(request.copy(point = malformed), twice, ReferenceBuild.Leios) match
      case Left(LeiosFetchFault.BlockUndecodable(p, _)) => assertEquals(p, malformed)
      case other => fail(s"invalid inner encoding accepted: $other")
    assertEquals(
      Replies
        .validated(
          request.copy(bounds = unbounded.copy(body = fixture.size - one)),
          raw,
          ReferenceBuild.Leios
        )
        .left
        .toOption,
      Some(
        LeiosFetchFault.BlockTooBig(point, word32(fixture.size), word32(fixture.size - one))
      )
    )
    assertEquals(
      Replies
        .validated(
          request.copy(bounds = unbounded.copy(txs = BytesSize.zero)),
          raw,
          ReferenceBuild.Leios
        )
        .left
        .toOption,
      Some(
        LeiosFetchFault.ClosureTooBig(point, fixture.closure.toLong, word32(BytesSize.zero))
      )
    )
  }

  // `checkedEb`'s `deserialiseEndorserBlock` refuses it (`decodeListLikeEnforceNoDuplicates`,
  // `Client/Replies.hs:296-301, 353-354` at ouroboros-consensus e22007791)
  test("a body that lists a transaction twice does not decode") {
    val (x, y) = (fixture.txs(0), fixture.txs(1))
    val raw =
      LeiosEb.encode(Vector(x, y, x).map(t => LeiosEb.hashTx(t) -> word32(sized(t))))
    val twice = point.copy(hash = hashOf(raw))
    Replies.validated(fixture.request().copy(point = twice), raw, ReferenceBuild.Leios) match
      case Left(LeiosFetchFault.BlockUndecodable(p, LeiosEb.Error.Undecodable(_))) =>
        assertEquals(p, twice)
      case other => fail(s"not refused as undecodable: $other")
  }

  // a hash sent in chunks (`Definite` byte strings, `ByteStrings.forBuild`): both builds that run
  // Leios refuse it, and the build given is the one that decides
  test("a body is decoded as the build it is given reads it") {
    val tx = fixture.txs(0)
    val hash = LeiosEb.hashTx(tx).bytes
    val chunked =
      Bytes(Vector(0xa1, 0x5f, 0x58, 0x20).map(_.toByte)) ++ hash ++
        Bytes(Vector(0xff.toByte, tx.size.toByte))
    val request = fixture.request().copy(point = point.copy(hash = hashOf(chunked)))
    def undecodable(build: ReferenceBuild): Boolean =
      Replies.validated(request, chunked, build) match
        case Left(LeiosFetchFault.BlockUndecodable(_, _)) => true
        case Left(other)                                  => fail(s"another refusal: $other")
        case Right(_)                                     => false
    assertEquals(
      ReferenceBuild.values.toVector.filter(undecodable).toSet,
      Set(ReferenceBuild.Leios, ReferenceBuild.Release12_0)
    )
  }

  // `decodeSerialisedEndorserBlock` keeps an indefinite map indefinite, the client hashes those
  // bytes and the store holds them (`Leios/Types.hs:438-479`, `Client/Replies.hs:280-287` at
  // ouroboros-consensus e22007791); block application resolves the endorser block from them
  over("a body sent as an indefinite map is taken: its hash the bytes', stored as they came")(
    store =>
      val canonical = forgedBlock.eb
      val sent =
        Bytes(Vector(0xbf.toByte)) ++ canonical.encoded.drop(1) ++ Bytes(Vector(0xff.toByte))
      val block = blockOf(
        5,
        LeiosEb.decode(sent).fold(e => fail(e.toString), identity),
        forgedBlock.txs
      )
      for
        ctx <- context(store, block)
        _ <- ctx.live(
          for
            _ <- acquireBody(ctx, block)
            request <- ctx.closureRequest(block.point)
            _ <- ctx.receiveTxs(peer, request, block.txs)
          yield ()
        )
        references <- ok(store.lookupEbBody(block.point))
        held <- ok(store.lookupEbClosure(block.point))
      yield
        assertNotEquals(block.point.hash, hashOf(canonical.encoded))
        assertEquals(references, Some(sent))
        DijkstraClosure.resolveEndorserBlock(block.point.hash, references, held) match
          case Right(resolved) =>
            assertEquals(resolved.references.original, sent)
            assertEquals(resolved.references.hash, block.point.hash)
            assertEquals(resolved.transactions.size, block.txs.size)
          case Left(defect) => fail(s"not resolved: $defect")
  )

  over("a transaction whose recorded place holds nothing is fetched, and the closure completed")(
    store =>
      // the cache names a place the store has collected since
      val older = blockOf(4, fixture.txs(1), ascii("another tx"))
      for
        ctx <- context(store)
        _ <- ctx.cache.insertBody(older.point, older.eb)
        _ <- ctx.cache.insertLandedTxs(
          older.point,
          Vector(0 -> LeiosEb.hashTx(fixture.txs(1))),
          TxState.Inserted(())
        )
        _ <- ctx.live(
          for
            _ <- acquireBody(ctx)
            request <- ctx.closureRequest(point)
            _ = assertEquals(
              request.jobs.toSortedMap.values.toVector.flatMap(_.offsets.toSortedSet.toVector),
              Vector(0, 1)
            )
            _ <- ctx.receiveTxs(peer, request, fixture.txs)
          yield ()
        )
        notes <- ctx.notes
        whole <- ok(store.lookupEbClosure(point))
      yield
        assertEquals(notes, full(fixture))
        assertEquals(whole.map(_.map(_._2)), Some(fixture.txs))
  )

  // the jobs of the two points have the same numbers: a settled reply is told by its point
  over("a reply for a pruned point retires none of the jobs of the same hash's newer point")(
    store =>
      val newer = fixture.at(8)
      for
        ctx <- context(store)
        _ <- ctx.live(
          for
            _ <- acquireBody(ctx)
            stale <- ctx.closureRequest(point)
            _ <- ctx.outstanding.update(o => announced(o.prunedToImmTip(slot(6)), newer.point))
            _ <- ctx.receive(peer, newer) *> ctx.awaitNotes(2)
            before <- ctx.progress(newer.point)
            _ <- ctx.receiveTxs(peer, stale, fixture.txs)
            after <- ctx.progress(newer.point)
            _ = assertEquals(after, before)
            fresh <- ctx.closureRequest(newer.point)
            _ <- ctx.receiveTxs(peer, fresh, fixture.txs)
          yield ()
        )
        notes <- ctx.notes
      yield assertEquals(
        notes,
        Vector(Note.Body(point), Note.Body(newer.point), Note.Closure(newer.point))
      )
  )

  private val one = BytesSize.wrap(1L)

  over("absent body receipt retires work without acquisition or locations")(store =>
    for
      _ <- retireTarget(store)
      ctx <- context(store)
      _ <- ctx.live(ctx.receive(peer, fixture))
      notes <- ctx.notes
      _ = assertEquals(notes, Vector.empty)
      _ <- ctx.assertRetired(fixture)
    yield ()
  )

  over("absent tx target retires jobs without closure acquisition")(store =>
    for
      ctx <- context(store)
      _ <- ctx.live(
        for
          _ <- acquireBody(ctx)
          request <- ctx.closureRequest(point)
          _ <- retireTarget(store)
          _ <- ctx.receiveTxs(peer, request, fixture.txs)
        yield ()
      )
      notes <- ctx.notes
      _ = assertEquals(notes, Vector(Note.Body(point)))
      _ <- ctx.assertRetired(fixture)
    yield ()
  )

  // The receipt's own answer is replaced where a case names one.
  Vector(
    "retired forged callbacks cannot recreate coverage" -> None,
    "retired forged partial callbacks are ignored before classification" ->
      Some(BodyWriteReceipt.BodyPresent(SortedSet(0))),
    "retired forged unavailable callbacks cannot recreate state" ->
      Some(BodyWriteReceipt.BodyUnavailable)
  ).foreach((name, replacement) =>
    over(name)(store =>
      for
        gate <- hold
        held = replacingBodies(holdingBodies(store, gate), replacement)
        ctx <- context(held, forgedBlock)
        confirmed <- ctx.live(
          for
            settled <- ctx.forgeMarked(forged)
            _ <- ctx.outstanding.update(_.prunedToImmTip(slot(6)))
            _ <- gate.release
            confirmed <- settled.soon
          yield confirmed
        )
        notes <- ctx.notes
        summaries <- ctx.summaries
        o <- ctx.outstanding.read
        located <- ctx.cache.insertBody(forged.point, forged.body).map(_._2)
      yield
        assert(!confirmed)
        assertEquals(notes, Vector.empty)
        assertEquals(summaries, Vector.empty)
        assert(o.coverage.isEmpty && o.ebState.isEmpty)
        assert(located.isEmpty)
    )
  )

  private def replacingBodies(
      store: LeiosStore[IO],
      replacement: Option[BodyWriteReceipt]
  ): LeiosStore[IO] =
    landing(store)(
      [R] =>
        (write: LeiosWrite[R], land: IO[R]) =>
          write match
            case LeiosWrite.EbBody(_, _, _, _)        => land.map(replacement.getOrElse(_))
            case LeiosWrite.EbBodyOffsets(_, _, _, _) => land
            case LeiosWrite.Txs(_, _) | LeiosWrite.TxsLanded(_, _) => land
    )

  over("incomplete forged confirmation is a supervised local invariant failure")(store =>
    for
      ctx <- context(
        replacingBodies(store, Some(BodyWriteReceipt.BodyPresent(SortedSet(0)))),
        forgedBlock
      )
      ended <- ctx.running(ctx.forgeMarked(forged)).soon
      notes <- ctx.notes
      o <- ctx.outstanding.read
      located <- ctx.cache.insertBody(forged.point, forged.body).map(_._2)
    yield
      assertEquals(
        ended.left.toOption,
        Some(Fault.Storage(LeiosStoreError.ForgedWriteIncomplete(forged.point, 2, 1)))
      )
      assertEquals(notes, Vector.empty)
      assert(o.coverage.isEmpty)
      assert(located.isEmpty)
  )

  /** `test_forgeBackend`: `prepare` before the forge, then what the forge settles. */
  private def forgeBackend(name: String, held: Boolean, before: Vector[Note] = Vector.empty)(
      prepare: (RocksLeiosStore[IO], Context) => IO[Unit]
  ): Unit = over(s"forged backend confirmations: $name")(store =>
    val block = forgedBlock
    for
      ctx <- context(store, block)
      confirmed <- ctx.live(
        prepare(store, ctx) *> ctx.forgeMarked(forged).flatMap(_.soon)
      )
      _ = assertEquals(confirmed, held)
      notes <- ctx.notes
      _ = assertEquals(notes, if held then full(block) else before)
      _ <-
        if !held then ctx.assertRetired(block)
        else
          ctx.assertNoJobLeft(block.point) *> ctx.cache
            .insertBody(block.point, block.eb)
            .map((_, located) =>
              assertEquals(
                located,
                SortedMap(0 -> TxLocation(block.point, 0), 1 -> TxLocation(block.point, 1))
              )
            )
    yield ()
  )

  forgeBackend("complete local write confirms body and closure", held = true)((_, _) => IO.unit)

  forgeBackend("existing immutable copy confirms another full write", held = true)((store, _) =>
    ok(
      store
        .writeEbBody(forged.point, forged.body, Vector.empty, forgedBlock.supplied)
        .map(assertEquals(_, BodyWriteReceipt.BodyPresent(SortedSet(0, 1)))) *>
        store.promoteToImmutable(slot(6), Vector(forged.point)) *> store.garbageCollect
    )
  )

  forgeBackend("unavailable local target leaves the temporary forge state", held = false)(
    (store, _) => retireTarget(store)
  )

  forgeBackend(
    "retirement removes existing body coverage",
    held = false,
    Vector(Note.Body(forgedBlock.point))
  )((store, ctx) =>
    for
      _ <- acquireBody(ctx, forgedBlock)
      _ <- ctx.facts.readiness.await.whileM_(ctx.pending.map(_.nonEmpty)).soon
      covered <- ctx.outstanding.read.map(_.coverage.contains(forged.point))
      _ = assert(covered, "body acquisition established coverage")
      _ <- retireTarget(store)
    yield ()
  )

  forgeBackend("local acquisition survives a different election focus", held = true)((_, ctx) =>
    val other = hashOf(LeiosEb.of(NonEmptyVector.one(ascii("other closure"))).encoded)
    ctx.outstanding.update(o =>
      o.elFocus.keys.foldLeft(o)(_.focusElection(_, ElectionFocus.Announced(other)))
    ) *> ctx.outstanding.read.map(o => assert(!o.isFocused(forged.point)))
  )

  over("closure summaries count confirmed network payload once")(store =>
    for
      ctx <- context(store)
      _ <- ctx.live(
        for
          _ <- acquireBody(ctx)
          request <- ctx.closureRequest(point)
          _ <- ctx.receiveTxs(peer, request, fixture.txs)
          _ <- ctx.awaitNotes(2)
          _ <- ctx.receiveTxs(otherPeer, request, fixture.txs)
        yield ()
      )
      summaries <- ctx.summaries
    yield
      val total = bytes(fixture.closure)
      assertEquals(
        summaries,
        Vector(
          point -> ClosureSummary(total, zero, total, 2, Some(total), ClosureCompletion.Fetched)
        )
      )
  )

  over("mixed local and network receipts produce one exact closure summary")(store =>
    val (local, network) = (fixture.txs(0), fixture.txs(1))
    for
      gate <- hold
      ctx <- context(holdingTxs(store, gate)).map(
        _.copy(reuse = LocalReuse.of(sourceOf(Vector(local))))
      )
      _ <- ctx.live(
        for
          _ <- acquireBody(ctx)
          request <- ctx.closureRequest(point)
          _ = assertEquals(
            request.jobs.toSortedMap.values.toVector
              .map(job => (job.offsets.toSortedSet.toVector, job.bytes)),
            Vector((Vector(1), sized(network)))
          )
          _ <- ctx.receiveTxs(peer, request, Vector(network))
          _ <- gate.awaitHeld(1)
          early <- (ctx.summaries, ctx.notes).tupled
          _ = assertEquals(early, (Vector.empty, Vector(Note.Body(point))))
          _ <- gate.release
          notes <- ctx.awaitNotes(2)
          _ = assertEquals(notes, full(fixture))
          _ <- ctx.receiveTxs(otherPeer, request, Vector(network))
        yield ()
      )
      summaries <- ctx.summaries
    yield assertEquals(
      summaries,
      Vector(
        point -> ClosureSummary(
          bytes(fixture.closure),
          bytes(sized(local)),
          bytes(sized(network)),
          1,
          Some(bytes(sized(network))),
          ClosureCompletion.Fetched
        )
      )
    )
  )

  over("forge summaries keep locally produced bytes local")(store =>
    for
      ctx <- context(store, forgedBlock)
      _ <- ctx.live(ctx.forgeMarked(forged))
      summaries <- ctx.summaries
    yield
      val total = bytes(forgedBlock.closure)
      assertEquals(
        summaries.map(_._2),
        Vector(ClosureSummary(total, total, zero, 0, None, ClosureCompletion.Forged))
      )
  )

  over("the client emits a body's acquisition, then its closure's, once each is durable")(store =>
    for
      ctx <- context(store)
      _ <- ctx.live(
        acquireBody(ctx) *> ctx
          .closureRequest(point)
          .flatMap(ctx.receiveTxs(peer, _, fixture.txs)) *>
          ctx.awaitNotes(2).map(assertEquals(_, full(fixture)))
      )
    yield ()
  )

  // The version is captured once, with the transactions: what the source says later is not told of
  // them, and nothing is before the receipt.
  Vector(
    "mempool facts publish only after a positive body receipt" -> false,
    "cache eviction cannot invalidate a positive body receipt" -> true
  ).foreach((name, evicted) =>
    over(name)(store =>
      for
        gate <- hold
        live <- IO.ref(version(7))
        source = LocalSource[IO, Bytes](
          _ =>
            live.get.map(v => (fixture.txs.map(raw => LeiosEb.hashTx(raw) -> raw).toMap, v.some)),
          raw => IO.pure(raw.some)
        )
        ctx <- context(holdingBodies(store, gate)).map(_.copy(reuse = LocalReuse.of(source)))
        _ <- ctx.live(
          for
            _ <- ctx.receive(peer, fixture)
            _ <- gate.awaitHeld(1)
            early <- (fixture.txs.traverse(ctx.lookup), ctx.notes).tupled
            _ = assertEquals(early, (Vector(None, None), Vector.empty))
            _ <- live.set(version(9))
            _ <- ctx.cache.evictOlderThan(slot(6)).whenA(evicted)
            _ <- gate.release
          yield ()
        )
        notes <- ctx.notes
        held <- fixture.txs.traverse(ctx.lookup)
      yield
        assertEquals(notes, full(fixture))
        val expected = Option.unless(evicted)(TxState.Validated(version(7)))
        assertEquals(held, Vector.fill(2)(expected))
    )
  )

  over(
    "duplicate hashes are classified without mutation and duplicate reply entries are rejected"
  )(store =>
    val tx = fixture.txs(0)
    val twice = blockOf(5, tx, tx)
    val both = sized(tx) + sized(tx)
    for
      ctx <- context(store, twice)
      _ <- ctx.live(
        for
          _ <- acquireBody(ctx, twice)
          request <- ctx.closureRequest(twice.point)
          entry = (LeiosEb.hashTx(tx), sized(tx))
          classified <- ctx.cache.classifyTxs(twice.point, Vector(entry, entry))
          _ = assertEquals(classified, ArrivalBytes.good(both))
          refused <- ctx.transactions(peer, request, Vector(tx, tx))
        yield assertEquals(
          refused,
          Left(LeiosFetchFault.TxsCountMismatch(twice.point, 2, 1))
        )
      )
      notes <- ctx.notes
      held <- ctx.lookup(tx)
      arrivals <- ctx.txsArrivals
    yield
      assertEquals(notes, Vector(Note.Body(twice.point)))
      assertEquals(held, None)
      assertEquals(arrivals, Vector((peer, twice.point, ArrivalBytes.invalid(both))))
  )

  Vector(
    "an evicted point still settles a positive TX receipt" -> false,
    "a younger shared reference cannot redirect an evicted point receipt" -> true
  ).foreach((name, shared) =>
    over(name)(store =>
      val younger = fixture.at(6)
      val (x, y) = (fixture.txs(0), fixture.txs(1))
      val good = Vector((peer, point, ArrivalBytes.good(fixture.closure)))
      val validated = TxState.Validated(version(10))
      for
        gate <- hold
        ctx <- context(holdingTxs(store, gate))
        _ <- ctx.live(
          for
            _ <- acquireBody(ctx)
            request <- ctx.closureRequest(point)
            _ <- ctx.receiveTxs(peer, request, fixture.txs)
            _ <- gate.awaitHeld(1)
            early <- ctx.txsArrivals
            _ = assertEquals(early, good)
            _ <- (ok(
              store.writeEbBody(younger.point, younger.eb, Vector.empty, SortedMap.empty) *>
                store.writeTxs(younger.point, SortedMap(0 -> x))
            ) *> ctx.cache.insertBody(younger.point, younger.eb) *> ctx.cache
              .insertLanded(younger.point, Vector((0, LeiosEb.hashTx(x), validated))))
              .whenA(shared)
            _ <- ctx.cache.evictOlderThan(younger.point.slot)
            _ <- gate.release
          yield ()
        )
        notes <- ctx.notes
        arrivals <- ctx.txsArrivals
        _ <- ctx.assertNoJobLeft(point)
        held <- Vector(x, y).traverse(ctx.lookup)
        again <- ctx.cache.classifyTxs(point, fixture.refs)
      yield
        assertEquals(notes, full(fixture))
        assertEquals(arrivals, good)
        assertEquals(held, Vector(Option.when(shared)(validated), None))
        assertEquals(again, ArrivalBytes.evicted(fixture.closure))
    )
  )

  over("only confirmed TX offsets become held cache entries")(store =>
    val partial = landing(
      store
    )(
      [R] =>
        (write: LeiosWrite[R], land: IO[R]) =>
          write match
            case LeiosWrite.EbBody(_, _, _, _) | LeiosWrite.EbBodyOffsets(_, _, _, _) => land
            case LeiosWrite.TxsLanded(_, _)                                           => land
            case LeiosWrite.Txs(_, _) =>
              land.map {
                case TxWriteReceipt.BodyPresent(held, wrong) =>
                  TxWriteReceipt.BodyPresent(held & SortedSet(0), wrong)
                case TxWriteReceipt.BodyUnavailable => TxWriteReceipt.BodyUnavailable
            }
    )
    for
      ctx <- context(partial)
      _ <- ctx.live(
        acquireBody(ctx) *> ctx
          .closureRequest(point)
          .flatMap(ctx.receiveTxs(peer, _, fixture.txs))
      )
      notes <- ctx.notes
      _ <- ctx.closureRequest(point)
      held <- fixture.txs.traverse(ctx.lookup)
    yield
      assertEquals(notes, Vector(Note.Body(point)))
      assertEquals(held, Vector(Some(TxState.Inserted(())), None))
  )

  /** `sharing`: at a newer point, the fixture's second transaction and one of its own. */
  private val sharing = blockOf(6, ascii("tx one"), ascii("tx two"))

  /** `acquireSharing`: the fixture's closure acquired, then `between`, then `sharing` 's body,
    * whose closure a peer sends as `sent`.
    */
  private def acquireSharing(store: LeiosStore[IO], sent: Vector[Bytes])(
      between: Context => IO[Unit]
  ): IO[Unit] =
    for
      ctx <- context(store)
      _ <- ctx.outstanding.update(announced(_, sharing.point))
      _ <- ctx.live(
        for
          _ <- acquireBody(ctx)
          _ <- ctx.closureRequest(point).flatMap(ctx.receiveTxs(peer, _, fixture.txs))
          _ <- ctx.awaitEvent {
            case FetchEvent.ClosureCompleted(p, _) => p == point
            case _                                 => false
          }
          _ <- between(ctx)
          _ <- ctx.receive(peer, sharing)
          _ <- ctx.awaitNotes(3)
          _ <- ctx.closureRequest(sharing.point).flatMap(ctx.receiveTxs(peer, _, sent))
          notes <- ctx.awaitNotes(4)
        yield assertEquals(notes, full(fixture) ++ full(sharing))
      )
    yield ()

  over("body writes copy confirmed transactions from another point")(store =>
    acquireSharing(store, sharing.txs.drop(1))(_ => IO.unit)
  )

  over("evicted transaction sources cannot fill a later point")(store =>
    acquireSharing(store, sharing.txs)(_.cache.evictOlderThan(sharing.point.slot))
  )

  over("the client disconnects a peer whose body has another hash")(store =>
    val other = blockOf(5, ascii("another tx"))
    for
      ctx <- context(store)
      refused <- ctx.live(ctx.body(peer, fixture.request(other.size), other.eb.encoded))
      notes <- ctx.notes
      kept <- ctx.progress(point)
    yield
      assertEquals(
        refused,
        Left(LeiosFetchFault.BodyHashMismatch(point, other.point.hash))
      )
      assertEquals(notes, Vector.empty)
      assertEquals(kept, Some(EbProgress.NoBody))
  )

  over(
    "the client acquires a body only at its own point, even if the endorser block was announced at a newer point while it was being written"
  )(store =>
    val newer = fixture.at(7)
    for
      gate <- hold
      ctx <- context(holdingBodies(store, gate))
      _ <- ctx.live(
        ctx.receive(peer, fixture) *> gate.awaitHeld(1) *>
          ctx.outstanding.update(announced(_, newer.point)) *> gate.release
      )
      notes <- ctx.notes
      other <- ctx.progress(newer.point)
    yield
      assertEquals(notes, Vector(Note.Body(point)))
      assertEquals(other, Some(EbProgress.NoBody))
  )

  over(
    "the client acquires nothing for a body whose point was pruned while it was being written, and fetches the endorser block again at a newer point"
  )(store =>
    val newer = fixture.at(8)
    for
      gate <- hold
      ctx <- context(holdingBodies(store, gate))
      _ <- ctx.live(
        ctx.receive(peer, fixture) *> gate.awaitHeld(1) *>
          ctx.outstanding
            .update(o => announced(o.prunedToImmTip(slot(6)), newer.point)) *> gate.release
      )
      notes <- ctx.notes
      other <- ctx.progress(newer.point)
      arrivals <- ctx.blockArrivals
    yield
      assertEquals(notes, Vector.empty)
      assertEquals(other, Some(EbProgress.NoBody))
      assertEquals(arrivals, Vector((peer, point, ArrivalBytes.evicted(fixture.size))))
  )

  over(
    "the client disconnects a peer whose transactions are not the sizes the endorser block declares, even if they add up to their job's size, without writing them"
  )(store =>
    val (tx0, tx1) = (fixture.txs(0), fixture.txs(1))
    val tx2 = Bytes(Vector.fill(64 * 1024)('x'.toByte))
    // declared one short and one over
    val listed = NonEmptyVector
      .of((tx0, 6L), (tx1, 7L), (tx2, 64L * 1024))
      .map((raw, size) => LeiosEb.hashTx(raw) -> word32(BytesSize.wrap(size)))
    val eb = LeiosEb.from(listed).fold(e => fail(e.toString), identity)
    val block = blockOf(5, eb, Vector(tx0, tx1, tx2))
    val noTxs = landing(store)(
      [R] =>
        (write: LeiosWrite[R], land: IO[R]) =>
          write match
            case LeiosWrite.EbBody(_, _, _, _) | LeiosWrite.EbBodyOffsets(_, _, _, _) => land
            case LeiosWrite.Txs(_, _) | LeiosWrite.TxsLanded(_, _) =>
              IO.raiseError[R](new AssertionError("wrote invalid transactions"))
    )
    for
      ctx <- context(noTxs, block)
      _ <- ctx.live(
        for
          _ <- acquireBody(ctx, block)
          request <- ctx.closureRequest(block.point)
          _ = assertEquals(request.jobs.length, 2)
          (id, job) = request.jobs.head
          refused <- ctx.transactions(
            peer,
            request.copy(jobs = NonEmptyMap.one(id, job)),
            Vector(tx0, tx1)
          )
          _ = assertEquals(
            refused,
            Left(LeiosFetchFault.JobCommitmentMismatch(block.point, id))
          )
          left <- ctx.closureRequest(block.point)
        yield assertEquals(left.jobs.length, 2)
      )
      notes <- ctx.notes
    yield assertEquals(notes, Vector(Note.Body(block.point)))
  )

  over(
    "the client takes a body of the right hash but not the offered size, emits its acquisition, and then disconnects the peer"
  )(store =>
    val offered = fixture.size + one
    for
      ctx <- context(store)
      refused <- ctx.live(ctx.body(peer, fixture.request(offered), fixture.eb.encoded))
      notes <- ctx.notes
    yield
      assertEquals(
        refused,
        Left(LeiosFetchFault.BlockWrongSize(point, word32(offered), word32(fixture.size)))
      )
      assertEquals(notes, Vector(Note.Body(point)))
  )

  /** A body refused by its bounds: nothing is written, cached or told, and nothing is left to
    * fetch.
    */
  private def refusedBody(name: String, request: FetchRequest.Body, expected: LeiosFetchFault) =
    test(name) {
      for
        ctx <- context(new UnexpectedLeiosStore("wrote an invalid body"))
        refused <- ctx.live(ctx.body(peer, request, fixture.eb.encoded))
        notes <- ctx.notes
        arrivals <- ctx.blockArrivals
        cached <- ctx.cache.classifyTxs(point, fixture.refs)
        _ <- ctx.assertNoJobLeft(point)
      yield
        assertEquals(refused, Left(expected))
        assertEquals(notes, Vector.empty)
        assertEquals(arrivals, Vector((peer, point, ArrivalBytes.invalid(fixture.size))))
        assertEquals(cached, ArrivalBytes.evicted(fixture.closure))
    }

  refusedBody(
    "the client disconnects a peer whose body is bigger than its point allows, without writing it, even if the peer also misreported its size",
    fixture.request(fixture.size + one, unbounded.copy(body = fixture.size - one)),
    LeiosFetchFault.BlockTooBig(point, word32(fixture.size), word32(fixture.size - one))
  )

  refusedBody(
    "the client disconnects a peer whose body references more transaction bytes than its point allows, without writing it",
    fixture.request(bounds = unbounded.copy(txs = fixture.closure - one)),
    LeiosFetchFault.ClosureTooBig(point, fixture.closure.toLong, word32(fixture.closure - one))
  )

  private val largest = fixture.txs.map(sized(_).toLong).max

  refusedBody(
    "the client rejects a body referencing an oversized transaction before writing or caching it",
    fixture.request(bounds = unbounded.copy(referencedTx = Word64.fromUnsigned(largest - 1))),
    LeiosFetchFault.TxDefinitelyTooBig(
      point,
      Word64.fromUnsigned(largest),
      Word64.fromUnsigned(largest - 1)
    )
  )

  over("the client accepts a body referencing a transaction exactly at the size bound")(store =>
    val request =
      fixture.request(bounds = unbounded.copy(referencedTx = Word64.fromUnsigned(largest)))
    for
      ctx <- context(store)
      taken <- ctx.live(ctx.body(peer, request, fixture.eb.encoded))
      _ = assertEquals(taken, Right(()))
      notes <- ctx.notes
      _ = assertEquals(notes, Vector(Note.Body(point)))
      _ <- ctx.closureRequest(point)
    yield ()
  )

  /** `replyToClosure`: these transactions sent for the fixture's closure are refused. */
  private def refusedTxs(name: String, sent: Vector[Bytes], expected: LeiosFetchFault): Unit =
    over(name)(store =>
      for
        ctx <- context(store)
        refused <- ctx.live(
          acquireBody(ctx) *> ctx.closureRequest(point).flatMap(ctx.transactions(peer, _, sent))
        )
        arrivals <- ctx.txsArrivals
      yield
        assertEquals(refused, Left(expected))
        val all = sent.map(sized).foldLeft(BytesSize.zero)(_ + _)
        assertEquals(arrivals, Vector((peer, point, ArrivalBytes.invalid(all))))
    )

  refusedTxs(
    "the client disconnects a peer that sends fewer transactions than requested",
    fixture.txs.take(1),
    LeiosFetchFault.TxsCountMismatch(point, 1, 2)
  )

  refusedTxs(
    "the client disconnects a peer whose transactions for a job do not add up to that job's size",
    Vector(fixture.txs(0), ascii("tx one!")),
    LeiosFetchFault.JobByteSizeMismatch(point, 0)
  )

  refusedTxs(
    "the client disconnects a peer whose transactions for a job do not hash to that job's commitment",
    Vector(fixture.txs(0), ascii("tx onf")),
    LeiosFetchFault.JobCommitmentMismatch(point, 0)
  )

  over(
    "of two replies with a body whose writes overlap, the client counts the bytes as needed only for the one that settles first"
  )(store =>
    for
      gate <- hold
      ctx <- context(holdingBodies(store, gate))
      _ <- ctx.live(
        ctx.receive(peer, fixture) *> ctx.receive(otherPeer, fixture) *> gate.release
      )
      arrivals <- ctx.blockArrivals
      notes <- ctx.notes
    yield
      assertEquals(
        arrivals.toSet,
        Set(
          (peer, point, ArrivalBytes.good(fixture.size)),
          (otherPeer, point, ArrivalBytes.extra(fixture.size))
        )
      )
      assertEquals(arrivals.size, 2)
      assertEquals(notes, Vector(Note.Body(point)))
  )

  over("the client counts a body that arrives once its point holds it as redundant")(store =>
    for
      ctx <- context(store)
      _ <- ctx.live(acquireBody(ctx) *> ctx.receive(otherPeer, fixture))
      arrivals <- ctx.blockArrivals
    yield assertEquals(
      arrivals.sortBy(_._1),
      Vector(
        (peer, point, ArrivalBytes.good(fixture.size)),
        (otherPeer, point, ArrivalBytes.extra(fixture.size))
      )
    )
  )

  over("overlapping TX replies preserve their independently missing arrival snapshots")(store =>
    for
      gate <- hold
      ctx <- context(holdingTxs(store, gate))
      _ <- ctx.live(
        for
          _ <- acquireBody(ctx)
          request <- ctx.closureRequest(point)
          _ <- ctx.receiveTxs(peer, request, fixture.txs)
          _ <- ctx.receiveTxs(otherPeer, request, fixture.txs)
          _ <- gate.awaitHeld(2)
          _ <- gate.release
        yield ()
      )
      arrivals <- ctx.txsArrivals
      notes <- ctx.notes
    yield
      val good = ArrivalBytes.good(fixture.closure)
      assertEquals(arrivals, Vector((peer, point, good), (otherPeer, point, good)))
      assertEquals(notes, full(fixture))
  )

  over("the client counts transactions for a point pruned meanwhile as evicted")(store =>
    for
      ctx <- context(store)
      _ <- ctx.live(
        for
          _ <- acquireBody(ctx)
          request <- ctx.closureRequest(point)
          _ <- ctx.outstanding.update(_.prunedToImmTip(slot(6)))
          _ <- ctx.receiveTxs(peer, request, fixture.txs)
        yield ()
      )
      arrivals <- ctx.txsArrivals
    yield assertEquals(
      arrivals,
      Vector((peer, point, ArrivalBytes.evicted(fixture.closure)))
    )
  )

  over(
    "the client acquires the closure of an endorser block the node forged at a point whose body it already held, without acquiring the body again"
  )(store =>
    for
      ctx <- context(store, forgedBlock)
      _ <- ctx.live(acquireBody(ctx, forgedBlock) *> ctx.forgeMarked(forged))
      notes <- ctx.notes
    yield assertEquals(notes, full(forgedBlock))
  )

  over(
    "the client emits nothing more for an endorser block the node forged again at a point whose closure it already acquired"
  )(store =>
    for
      ctx <- context(store, forgedBlock)
      _ <- ctx.live(
        ctx.forgeMarked(forged).flatMap(_.soon).map(assert(_)) *>
          ctx.notes.map(assertEquals(_, full(forgedBlock))) *>
          ctx.forgeMarked(forged).flatMap(_.soon).map(assert(_))
      )
      notes <- ctx.notes
      _ = assertEquals(notes, full(forgedBlock))
      _ <- ctx.assertNoJobLeft(forged.point)
    yield ()
  )

  over(
    "a fetched body's acquisition carries its closure's size and the onset its announcement recorded"
  )(store =>
    for
      ctx <- context(store).map(_.copy(now = 50.seconds))
      _ <- ctx.outstanding.update(_.recordReferencedPoint(point, Some(42.seconds)))
      _ <- ctx.live(ctx.receive(peer, fixture))
      acquired <- ctx.acquisitions.get
      events <- ctx.events.get
    yield
      assertEquals(
        acquired,
        Vector(
          LeiosAcquisition.Eb(
            point,
            fixture.size,
            BigInt(fixture.closure.toLong),
            AcquiredFrom.Fetched(Some(42.seconds))
          )
        )
      )
      assert(events.contains(FetchEvent.BlockAcquired(point, Some(8.seconds))))
  )

  over(
    "a forged body's acquisition carries its closure's size and that the node forged it"
  )(store =>
    for
      ctx <- context(store, forgedBlock)
      _ <- ctx.live(ctx.forgeMarked(forged))
      acquired <- ctx.acquisitions.get
    yield assertEquals(
      acquired,
      Vector(
        LeiosAcquisition.Eb(
          forged.point,
          forgedBlock.size,
          BigInt(forgedBlock.closure.toLong),
          AcquiredFrom.Forged
        ),
        LeiosAcquisition.EbTxs(forged.point)
      )
    )
  )

  over(
    "the client counts a body sent by a peer while the node's own forge writes it as redundant, whether it arrives or settles meanwhile"
  )(store =>
    for
      gate <- hold
      ctx <- context(holdingBodies(store, gate))
      _ <- ctx.live(
        ctx.receive(peer, fixture) *> gate.awaitHeld(1) *>
          ctx.outstanding.update(_.markReceivingFromForge(point)) *> gate.release *>
          ctx.receive(otherPeer, fixture)
      )
      arrivals <- ctx.blockArrivals
      notes <- ctx.notes
    yield
      val extra = ArrivalBytes.extra(fixture.size)
      assertEquals(
        arrivals.sortBy(_._1),
        Vector((peer, point, extra), (otherPeer, point, extra))
      )
      assertEquals(notes, Vector.empty)
  )

  over(
    "the client counts transactions sent by a peer while the node's own forge writes them as redundant"
  )(store =>
    for
      ctx <- context(store)
      _ <- ctx.live(
        for
          _ <- acquireBody(ctx)
          request <- ctx.closureRequest(point)
          _ <- ctx.outstanding.update(_.markReceivingFromForge(point))
          _ <- ctx.receiveTxs(peer, request, fixture.txs)
        yield ()
      )
      arrivals <- ctx.txsArrivals
    yield assertEquals(arrivals, Vector((peer, point, ArrivalBytes.extra(fixture.closure))))
  )

  // a point `ReceivingFromForge` has no pending job (`Client/Replies.hs:1012-1048` at ouroboros-consensus
  // ee9649b0): the reply's count is checked, and none of it is hashed
  over(
    "transactions of other contents are redundant while the node's own forge writes them, and a wrong count is still the peer's fault"
  )(store =>
    val altered = Vector(fixture.txs(0), ascii("tx onf"))
    for
      ctx <- context(store)
      (refused, extra, short) <- ctx.live(
        for
          _ <- acquireBody(ctx)
          asked <- ctx.closureRequest(point)
          refused <- ctx.transactions(peer, asked, altered)
          _ <- ctx.outstanding.update(_.markReceivingFromForge(point))
          extra <- ctx.transactions(otherPeer, asked, altered)
          short <- ctx.transactions(otherPeer, asked, Vector(fixture.txs(0)))
        yield (refused, extra, short)
      )
      arrivals <- ctx.txsArrivals
    yield
      assertEquals(refused, Left(LeiosFetchFault.JobCommitmentMismatch(point, 0)))
      assertEquals(extra, Right(()))
      assertEquals(short, Left(LeiosFetchFault.TxsCountMismatch(point, 1, 2)))
      assertEquals(
        arrivals,
        Vector(
          (peer, point, ArrivalBytes.invalid(fixture.closure)),
          (otherPeer, point, ArrivalBytes.extra(fixture.closure)),
          (otherPeer, point, ArrivalBytes.invalid(sized(fixture.txs(0))))
        )
      )
  )

  over(
    "the client counts transactions a peer sends after the node's own forge acquired them as redundant, and acquires nothing more"
  )(store =>
    for
      ctx <- context(store, forgedBlock)
      _ <- ctx.live(
        for
          _ <- acquireBody(ctx, forgedBlock)
          request <- ctx.closureRequest(forged.point)
          _ <- ctx.forgeMarked(forged).flatMap(_.soon)
          _ <- ctx.receiveTxs(peer, request, forgedBlock.txs)
        yield ()
      )
      arrivals <- ctx.txsArrivals
      notes <- ctx.notes
    yield
      assertEquals(
        arrivals,
        Vector((peer, forged.point, ArrivalBytes.extra(forgedBlock.closure)))
      )
      assertEquals(notes, full(forgedBlock))
  )
