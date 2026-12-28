// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

import cats.effect.IO
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import fs2.io.file.Files
import org.scalacheck.Gen
import org.scalacheck.rng.Seed
import scala.collection.immutable.{SortedMap, SortedSet}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.{BytesSize, TxState}
import xyz.kd5ujc.scarab.consensus.leios.fetch.{
  ArrivalBytes,
  BlockTxSources,
  EbProgress,
  FetchEvent,
  Work
}
import xyz.kd5ujc.scarab.network.{FailsOnUncaught, Settled}
import xyz.kd5ujc.scarab.protocol.{EbPoint, LeiosFetchFault, LeiosTxHash, TxLocation}
import xyz.kd5ujc.scarab.storage.{
  BodyWriteReceipt,
  LeiosEb,
  LeiosWrite,
  LocalFill,
  RocksLeiosStore,
  UnexpectedLeiosStore,
  writeEbBody
}
import xyz.kd5ujc.scarab.storage.LeiosStoreSuite.ok

import LocalReuse.{Closing, LocalSource, PreparedTxs}
import OwnershipSuite.{EveryStep, seedOf}
import RepliesFixture.*

/** `Test/Consensus/Leios/LeiosFetch/Preparation.hs` and, but for the receipts' own cases, which
  * [[ReceiptTasksSuite]] has, `LocalReuse.hs` of ouroboros-consensus ee9649b0. What the reference
  * explores over every interleaving runs here under many seeds, a fiber yielding at every step.
  */
class PreparationSuite extends FailsOnUncaught:
  private val dirs = ResourceFunFixture(Files.forAsync[IO].tempDirectory)
  private def over(name: String)(body: RocksLeiosStore[IO] => IO[Unit])(using
      munit.Location
  ): Unit = dirs.test(name)(dir => stored(dir / "leios").use(body))

  private val point = fixture.point
  private val second = fixture.at(6)
  private val open: Closing[IO] = Closing(IO.pure(false), IO.never)
  private val noStore = new UnexpectedLeiosStore("nothing is written")

  private def refsOf(block: Block): SortedMap[Int, (LeiosTxHash, BytesSize)] =
    Replies.references(block.eb)

  /** What a transaction of a generated body is to the source. */
  private enum Held derives CanEqual:
    case Exact, Missing, WrongHash, WrongSize, NoBytes

  test("exact selected bytes and validation version under generated source cases") {
    val generated = Gen.listOfN(200, Gen.oneOf(Held.values.toSeq)).map(_.toVector)
    def selected(cases: Vector[Held]): IO[Unit] =
      val entries = cases.zipWithIndex.map((held, off) =>
        (off, held, Bytes(Vector(off.toByte, (off / 256).toByte, held.ordinal.toByte)))
      )
      val refs = SortedMap.from(
        entries.map((off, held, raw) =>
          off -> (LeiosEb.hashTx(raw), BytesSize.wrap(if held == Held.WrongSize then 4L else 3L))
        )
      )
      val table: Map[LeiosTxHash, Option[Bytes]] = entries.collect {
        case (_, Held.NoBytes, raw) => LeiosEb.hashTx(raw) -> None
        case (_, Held.WrongHash, raw) =>
          LeiosEb.hashTx(raw) -> Some(Bytes(raw.value.map(b => (b ^ 128).toByte)))
        case (_, Held.Exact | Held.WrongSize, raw) => LeiosEb.hashTx(raw) -> Some(raw)
      }.toMap
      val expected =
        SortedMap.from(entries.collect { case (off, Held.Exact, raw) => off -> raw })
      for
        calls <- IO.ref(0)
        source = LocalSource[IO, Option[Bytes]](
          _ => calls.update(_ + 1).as((table, Some(version(1)))),
          IO.pure
        )
        prepared <- LocalReuse.of(source).prepare(open, refs)
        asked <- calls.get
      yield
        assertEquals(asked, 1)
        assertEquals(
          prepared,
          PreparedTxs(expected, expected.values.map(LeiosEb.hashTx(_) -> version(1)).toMap)
        )
    (0L until 100L).toVector.traverse_(seed =>
      selected(generated.pureApply(Gen.Parameters.default, Seed(seed)))
    )
  }

  test("selected TXs and validation version survive later source changes") {
    for
      live <- IO.ref((fixture.txs.map(raw => LeiosEb.hashTx(raw) -> raw).toMap, version(3)))
      source = LocalSource[IO, Bytes](
        _ => live.get.map((held, under) => (held, under.some)),
        raw => live.set((Map.empty, version(4))).as(raw.some)
      )
      prepared <- LocalReuse.of(source).prepare(open, refsOf(fixture))
    yield assertEquals(
      prepared,
      PreparedTxs(fixture.supplied, fixture.hashes.map(_ -> version(3)).toMap)
    )
  }

  // Every projection is read and checked first: a good one before a bad one is not written.
  test("all projections are verified before writer invocation") {
    val broken = new Exception("invalid projection")
    val source = sourceOf(fixture.txs).copy(bytes =
      (raw: Bytes) => if raw == fixture.txs(1) then IO.raiseError(broken) else IO.pure(raw.some)
    )
    for
      ctx <- context(noStore).map(_.copy(reuse = LocalReuse.of(source)))
      ended <- ctx.running(ctx.receive(peer, fixture) *> IO.never[Unit]).soon
      claims <- ctx.pending
    yield
      assertEquals(ended, Left(Fault.Defect(broken)))
      assertEquals(claims, Set.empty[Work[EbPoint]])
  }

  private def twoBodies(reuse: LocalReuse[IO]): IO[Context] =
    context(noStore)
      .map(_.copy(reuse = reuse))
      .flatTap(
        _.outstanding.update(announced(_, second.point))
      )

  test("simultaneous preparation failures quiesce across interleavings") {
    val broken = new Exception("preparation failed")
    val pair = for
      entered <- fs2.concurrent.SignallingRef[IO].of(0)
      ended <- IO.ref(0)
      gate <- IO.deferred[Unit]
      source = sourceOf(fixture.txs).copy(bytes =
        (_: Bytes) =>
          (entered.update(_ + 1) *> gate.get *> IO.raiseError[Option[Bytes]](broken))
            .guarantee(ended.update(_ + 1))
      )
      ctx <- twoBodies(LocalReuse.of(source))
      result <- ctx.running(
        ctx.receive(peer, fixture) *> ctx.receive(otherPeer, second) *>
          entered.waitUntil(_ == 2) *> gate.complete(()) *> IO.never[Unit]
      )
      left <- (ended.get, ctx.pending).tupled
    yield (result, left)
    (0L until 200L).toVector.traverse_(seed =>
      TestControl
        .executeEmbed(pair, EveryStep, Some(seedOf(seed)))
        .map(assertEquals(_, (Left(Fault.Defect(broken)), (2, Set.empty)), s"seed $seed"))
    )
  }

  /** `queuedAbort`: bodies admitted before the workers start, which then never settle them. */
  private val queuedAbort: IO[(Either[Throwable, Either[Fault, Unit]], Set[Work[EbPoint]])] =
    val waiting = LocalSource[IO, Bytes](_ => IO.never, _ => IO.none)
    for
      ctx <- twoBodies(LocalReuse.of(waiting))
      _ <- ctx.receive(peer, fixture) *> ctx.receive(otherPeer, second)
      before <- ctx.pending
      _ = assertEquals(before, Set[Work[EbPoint]](Work.Body(point), Work.Body(second.point)))
      result <- ctx.running(IO.raiseError[Unit](OwnershipSuite.Startup)).attempt
      after <- ctx.pending
    yield (result, after)

  test("abort before worker startup abandons queued body claims") {
    TestControl
      .executeEmbed(queuedAbort)
      .map(assertEquals(_, (Left(OwnershipSuite.Startup), Set.empty)))
  }

  test("received body transfer installs cleanup before cancellation") {
    (0L until 200L).toVector.traverse_(seed =>
      TestControl
        .executeEmbed(queuedAbort, EveryStep, Some(seedOf(seed)))
        .map(assertEquals(_, (Left(OwnershipSuite.Startup), Set.empty), s"seed $seed"))
    )
  }

  over("understated offer preserves useful body before disconnect")(store =>
    val offered = fixture.size - BytesSize.wrap(1L)
    for
      ctx <- context(store).map(_.copy(reuse = LocalReuse.of(sourceOf(fixture.txs))))
      _ <- ctx.live(
        for
          refused <- ctx.body(peer, fixture.request(offered), fixture.eb.encoded)
          _ = assertEquals(
            refused,
            Left(LeiosFetchFault.BlockWrongSize(point, word32(offered), word32(fixture.size)))
          )
          _ <- ctx.facts.closePeer(peer)
          notes <- ctx.awaitNotes(2)
        yield assertEquals(notes, Vector(Note.Body(point), Note.Closure(point)))
      )
    yield ()
  )

  // The transactions the cache locates are those of the same block at an earlier point. Where that
  // point is `stale`, the store no longer has it.
  private def fillPriority(name: String, stale: Boolean, badProjection: Boolean): Unit =
    over(name)(store =>
      val prior = fixture.at(4)
      val under = version(3)
      val source = sourceOf(fixture.txs.take(1), Some(under)).copy(bytes =
        (raw: Bytes) => IO.pure(Some(if badProjection then Bytes(Vector(0.toByte)) else raw))
      )
      for
        writes <- IO.ref(Vector.empty[(Vector[Int], Vector[Int])])
        recording = landing(store)(
          [R] =>
            (write: LeiosWrite[R], land: IO[R]) =>
              write match
                case LeiosWrite.EbBody(_, _, fills, given_) =>
                  writes.update(_ :+ (fills.map(_.offset), given_.keys.toVector)) *> land
                case LeiosWrite.EbBodyOffsets(_, _, _, _)              => land
                case LeiosWrite.Txs(_, _) | LeiosWrite.TxsLanded(_, _) => land
        )
        ctx <- context(recording).map(_.copy(reuse = LocalReuse.of(source)))
        _ <- ctx.cache.insertBody(prior.point, prior.eb) *> ctx.cache.insertLandedTxs(
          prior.point,
          prior.hashes.zipWithIndex.map(_.swap),
          TxState.Inserted(())
        )
        _ <- ok(
          store.writeEbBody(prior.point, prior.eb, Vector.empty, prior.supplied)
        ).unlessA(stale)
        _ <- ctx.live(ctx.receive(peer, fixture))
        written <- writes.get
        sources <- ctx.events.get.map(_.collect { case FetchEvent.TxSources(_, s, _) => s })
        progress <- ctx.progress(point)
        held <- ctx.lookup(fixture.txs(0))
      yield
        assertEquals(
          written,
          Vector(
            if badProjection then (Vector(0, 1), Vector.empty) else (Vector(1), Vector(0))
          )
        )
        assertEquals(
          sources,
          Vector(if badProjection then BlockTxSources(2, 0, 0) else BlockTxSources(1, 1, 0))
        )
        progress match
          case Some(EbProgress.BodyAcquired(jobs)) => assertEquals(jobs.isEmpty, !stale)
          case other                               => fail(s"body acquisition was lost: $other")
        assertEquals(
          held,
          Some(if badProjection then TxState.Inserted(()) else TxState.Validated(under))
        )
    )

  fillPriority("verified mempool hit replaces its DB fill", stale = false, badProjection = false)
  fillPriority("unverified hit preserves a usable DB fill", stale = false, badProjection = true)
  fillPriority(
    "stale fill is a miss, distinct from chosen-source counts",
    stale = true,
    badProjection = false
  )

  Vector("live source" -> false, "collected source" -> true).foreach((name, retired) =>
    over(s"captured fills after capacity eviction: $name")(store =>
      val source = fixture.at(4)
      val filler = blockOf(5, Bytes(Vector(99.toByte)))
      for
        cache <- xyz.kd5ujc.scarab.node.LeiosTxCache.create[IO]
        evicting = landing(
          store
        )(
          [R] =>
            (write: LeiosWrite[R], land: IO[R]) =>
              write match
                case LeiosWrite.EbBody(_, _, fills, _) =>
                  IO(
                    assertEquals(
                      fills,
                      Vector(
                        LocalFill(0, TxLocation(source.point, 0)),
                        LocalFill(1, TxLocation(source.point, 1))
                      )
                    )
                  ) *> (1L to 129L).toVector.traverse_(n =>
                    cache.insertBody(filler.at(5 + n).point, filler.eb)
                  ) *> cache
                    .classifyTxs(point, fixture.refs)
                    .map(assertEquals(_, ArrivalBytes.evicted(fixture.closure))) *>
                    ok(
                      store.promoteToImmutable(point.slot, Vector.empty) *> store.garbageCollect
                    ).whenA(retired) *> land
                case LeiosWrite.EbBodyOffsets(_, _, _, _)              => land
                case LeiosWrite.Txs(_, _) | LeiosWrite.TxsLanded(_, _) => land
        )
        ctx <- context(evicting).map(_.copy(cache = cache))
        written <- ok(
          store.writeEbBody(source.point, source.eb, Vector.empty, source.supplied)
        )
        _ = assertEquals(written, BodyWriteReceipt.BodyPresent(SortedSet(0, 1)))
        _ <- cache.insertBody(source.point, source.eb) *> cache.insertLandedTxs(
          source.point,
          source.hashes.zipWithIndex.map(_.swap),
          TxState.Inserted(())
        )
        _ <- ctx.live(ctx.receive(peer, fixture))
        progress <- ctx.progress(point)
        held <- ok(store.batchRetrieveTxs(point, SortedSet(0, 1)))
      yield
        progress match
          case Some(EbProgress.BodyAcquired(jobs)) => assertEquals(jobs.isEmpty, !retired)
          case other => fail(s"body acquisition was lost after cache eviction: $other")
        assertEquals(held.keys.toVector, if retired then Vector.empty else Vector(0, 1))
    )
  )

  // `LocalReuse.hs`

  // The body's worker, not the peer's handler, waits for the source, and closing ends the wait.
  test("node-owned source wait closes before receipt supervision") {
    val waiting = LocalSource[IO, Bytes](_ => IO.never, _ => IO.none)
    val body = Set[Work[EbPoint]](Work.Body(point))
    Files
      .forAsync[IO]
      .tempDirectory
      .flatMap(dir => stored(dir / "leios"))
      .use(store =>
        for
          ctx <- context(store).map(_.copy(reuse = LocalReuse.of(waiting)))
          _ <- ctx.live(
            (for
              _ <- ctx.receive(peer, fixture).soon
              held <- ctx.pending
              _ <- ctx.facts.closePeer(peer)
              after <- ctx.pending
            yield assertEquals((held, after), (body, body))).guarantee(ctx.facts.close)
          )
          notes <- ctx.notes
          claims <- ctx.pending
        yield
          assertEquals(notes, Vector(Note.Body(point)))
          assertEquals(claims, Set.empty[Work[EbPoint]])
      )
  }

  // Two accepted writes not settled hold both entries. A third body waits outside the lock, and
  // its point's retirement ends the wait.
  test("receipt waits retain capacity and retirement wakes a third peer") {
    val third = fixture.at(4)
    Settled(settle =>
      for
        gate <- hold
        written <- IO.ref(0)
        store = new UnexpectedLeiosStore("only bodies are written"):
          override def submit[R](write: LeiosWrite[R], poll: cats.effect.Poll[IO])(using
              cats.mtl.Raise[IO, xyz.kd5ujc.scarab.storage.LeiosStoreError]
          ): IO[xyz.kd5ujc.scarab.storage.LeiosPromise[IO, R]] = write match
            case LeiosWrite.EbBody(_, _, _, _) =>
              written
                .update(_ + 1)
                .as(
                  xyz.kd5ujc.scarab.storage.LeiosPromise(
                    gate.pass.as(BodyWriteReceipt.BodyPresent(SortedSet.empty).asRight)
                  )
                )
            case LeiosWrite.EbBodyOffsets(_, _, _, _) | LeiosWrite.Txs(_, _) |
                LeiosWrite.TxsLanded(_, _) =>
              super.submit(write, poll)
        ctx <- context(store)
        _ <- ctx.outstanding.update(o => Vector(second.point, third.point).foldLeft(o)(announced))
        _ <- ctx.live(
          for
            _ <- ctx.receive(peer, fixture) *> ctx.receive(otherPeer, second)
            _ <- gate.awaitHeld(2)
            waiting <- ctx.receive(2, third).start
            _ <- settle
            _ <- ctx.blockArrivals.map(assertEquals(_, Vector.empty))
            _ <- ctx.pending.map(claims => assertEquals(claims.size, 2))
            _ <- ctx.outstanding.update(_.prunedToImmTip(slot(5)))
            _ <- ctx.facts.pruneTo(slot(5))
            _ <- waiting.joinWithNever
            arrivals <- ctx.blockArrivals
            _ = assertEquals(
              arrivals,
              Vector((2, third.point, ArrivalBytes.evicted(fixture.size)))
            )
            submitted <- written.get
            _ = assertEquals(submitted, 2)
            _ <- gate.release
          yield ()
        )
        notes <- ctx.notes
      yield assertEquals(notes.toSet, Set(Note.Body(point), Note.Body(second.point)))
    )
  }

  over("node-owned body handler returns while writer admission is held")(store =>
    for
      gate <- hold
      full = new xyz.kd5ujc.scarab.storage.ForwardingLeiosStore(store):
        override def submit[R](write: LeiosWrite[R], poll: cats.effect.Poll[IO])(using
            cats.mtl.Raise[IO, xyz.kd5ujc.scarab.storage.LeiosStoreError]
        ): IO[xyz.kd5ujc.scarab.storage.LeiosPromise[IO, R]] =
          poll(gate.pass) *> store.submit(write, poll)
      ctx <- context(full)
      _ <- ctx.live(ctx.receive(peer, fixture).soon *> gate.awaitHeld(1) *> gate.release)
      notes <- ctx.notes
    yield assertEquals(notes, Vector(Note.Body(point)))
  )

  Vector(0, 100, 200).foreach(overlap =>
    over(s"a whole body is one lookup and one write, $overlap of its transactions at hand")(store =>
      val txs = Vector.tabulate(200)(i => Bytes(Vector.fill(3000)(i.toByte)))
      val block = blockOf(5, txs.head, txs.tail*)
      val held = sourceOf(txs.take(overlap))
      for
        counts <- IO.ref((0, 0, 0))
        counting = landing(store)(
          [R] =>
            (write: LeiosWrite[R], land: IO[R]) =>
              write match
                case LeiosWrite.EbBody(_, _, _, _) =>
                  counts.update((b, t, l) => (b + 1, t, l)) *> land
                case LeiosWrite.EbBodyOffsets(_, _, _, _) => land
                case LeiosWrite.Txs(_, _) | LeiosWrite.TxsLanded(_, _) =>
                  counts.update((b, t, l) => (b, t + 1, l)) *> land
        )
        source = held.copy(lookup =
          (asked: Vector[(LeiosTxHash, BytesSize)]) =>
            counts.update((b, t, l) => (b, t, l + 1)) *> held.lookup(asked)
        )
        ctx <- context(counting, block).map(_.copy(reuse = LocalReuse.of(source)))
        _ <- ctx.live(ctx.receive(peer, block))
        notes <- ctx.notes
        done <- counts.get
      yield
        assertEquals(notes.size, if overlap == 200 then 2 else 1)
        assertEquals(done, (1, 0, 1))
    )
  )

  Vector(0, 1, 2).foreach(held =>
    over(s"body settlement omits locally held transactions: $held held")(store =>
      for
        ctx <- context(store).map(
          _.copy(reuse = LocalReuse.of(sourceOf(fixture.txs.take(held))))
        )
        _ <- ctx.live(ctx.receive(peer, fixture))
        progress <- ctx.progress(point)
      yield progress match
        case Some(EbProgress.BodyAcquired(pool)) =>
          assertEquals(
            pool.jobs.values.toVector.flatMap(_.job.offsets.toSortedSet.toVector),
            (held until 2).toVector
          )
        case other => fail(s"body settlement did not finish: $other")
    )
  )

  over("accepted TX survives later tracing failure")(store =>
    val broken = new Exception("injected post-acceptance trace failure")
    for
      ctx <- context(store)
      failing = ctx.copy(tracing = {
        case FetchEvent.TxsArrived(_, _, _) => IO.raiseError(broken)
        case _                              => IO.unit
      })
      _ <- ctx.live(
        for
          _ <- ctx.receive(peer, fixture) *> ctx.awaitNotes(1)
          request <- ctx.closureRequest(point)
          result <- failing.transactions(peer, request, fixture.txs).attempt
          _ = assertEquals(result, Left(broken))
          notes <- ctx.awaitNotes(2)
        yield assertEquals(notes, Vector(Note.Body(point), Note.Closure(point)))
      )
    yield ()
  )

  over("interrupted forge caller retains combined receipt owner")(store =>
    for
      gate <- hold
      ctx <- context(holdingBodies(store, gate), forgedBlock)
      handed <- IO.deferred[Unit]
      scope <- ctx
        .live(
          (ctx.forgeMarked(forged) *> handed.complete(()) *> IO.never[Unit]).start
            .flatMap(caller => handed.get.soon *> caller.cancel)
        )
        .start
      _ <- ctx.facts.awaitClosing.soon
      _ <- gate.awaitHeld(1)
      early <- ctx.notes
      _ = assertEquals(early, Vector.empty)
      _ <- gate.release
      _ <- scope.joinWithNever.soon
      notes <- ctx.notes
    yield assertEquals(notes, Vector(Note.Body(forged.point), Note.Closure(forged.point)))
  )
