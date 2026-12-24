// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import cats.Applicative
import cats.data.State
import cats.effect.std.Queue
import cats.effect.testkit.TestControl
import cats.effect.{Clock, IO, Ref}
import cats.mtl.Raise
import cats.syntax.all.*
import cats.effect.unsafe.IORuntimeConfig
import org.scalacheck.Gen
import org.scalacheck.rng.Seed
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{PosixClock, StorageError, TxIn, TxOut, Utxo}
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.network.LocalTxMonitorServer.TxMeasure
import xyz.kd5ujc.scarab.node.assertions.Assertions
import xyz.kd5ujc.scarab.node.forge.SnapshotFor.{Limits, Revalidated}
import xyz.kd5ujc.scarab.node.mempool.*
import xyz.kd5ujc.scarab.node.mempool.TimeBoundedLoop.Done
import xyz.kd5ujc.scarab.protocol.{ChainSync, ReferenceBuild}
import xyz.kd5ujc.scarab.storage.{MemoryUtxoStore, UtxoReadView, UtxoStore}

/** The cases of the reference's `Mempool.Query` tests (ouroboros-consensus ee9649b0
  * `ouroboros-consensus/test/consensus-test/Test/Consensus/Mempool/Query.hs:85-347`) and of its
  * preparation's selection (`unit_preparingFillsBlockThenEb`,
  * `ouroboros-consensus-diffusion/test/consensus-test/Test/Consensus/Leios/Forge.hs:309-360`), on
  * Conway payments, with the cases of the two capacities they leave out.
  */
class SnapshotForSuite extends FailsOnUncaught:
  import TxKit.{ada, alice}

  private given Assertions[IO] = Assertions.noop[IO]
  private given Raise[IO, StorageError] with
    def functor = cats.Functor[IO]
    def raise[E <: StorageError, A](e: E): IO[A] = IO(fail(e.message))

  /** `n` values of `gen`, the same on every run. */
  private def samples[A](n: Int, gen: Gen[A]): Vector[A] =
    Vector.range(0, n).map(i => gen.pureApply(Gen.Parameters.default, Seed(i.toLong)))

  private val env =
    TxKit.env.copy(globals = TxKit.env.globals.copy(referenceBuild = ReferenceBuild.Leios))
  private val clock = PosixClock.total(env.globals.systemStart, env.geometry)
  private val poolEnv = ConwayPoolEnv.of(env, 1001, clock)

  /** Room for every pool here, in one block. */
  private val roomy = TxMeasure(Long.MaxValue, 0, 0, Long.MaxValue)
  private val unbounded = Limits(roomy, EbMeasure.zero, 1.day)

  private def ledgerOf(n: Int): ConwayPoolLedger =
    import TxKit.withParams
    TxKit
      .ledger(n, 1000000 * ada)
      .withParams(_.copy(maxBlockBodySize = 10000000))

  private type Tx = (Bytes, Bytes)

  /** A connected lattice of payments, the seed first, `depth` layers of one to `width` after it:
    * each spends outputs of the layers before it, every parent before its descendants
    * (`genConnectedTxLattice`).
    */
  private def lattice(depth: Gen[Int], width: Int): Gen[Vector[Tx]] =
    type Output = (TxIn, BigInt)
    def spend(from: Vector[Output], outputs: Int): (Tx, Vector[Output]) =
      val left = from.map(_._2).sum - ada
      val each = left / outputs
      val values = Vector.fill(outputs - 1)(each) :+ (left - each * (outputs - 1))
      val tx = TxKit.tx(from.map(_._1), values.map(alice.address() -> _), ada, Vector(alice))
      tx -> values.zipWithIndex.map((value, i) => TxIn(tx._2, i) -> value)
    def layer(from: Vector[Output]): Gen[(Vector[Tx], Vector[Output])] =
      for
        size <- Gen.choose(1, width.min(from.size))
        shares = from.zipWithIndex.groupMap(_._2 % size)(_._1).toVector.sortBy(_._1).map(_._2)
        counts <- Gen.listOfN(size, Gen.choose(1, 3))
      yield
        val spent = shares.zip(counts).map(spend(_, _))
        spent.map(_._1) -> spent.flatMap(_._2)
    def layers(n: Int, txs: Vector[Tx], from: Vector[Output]): Gen[Vector[Tx]] =
      if n == 0 then Gen.const(txs)
      else layer(from).flatMap((more, next) => layers(n - 1, txs ++ more, next))
    val (seed, outputs) =
      spend(Vector(xyz.kd5ujc.scarab.ledger.TestLedger.txIn(1) -> 1000000 * ada), 5)
    depth.flatMap(layers(_, Vector(seed), outputs))

  private def held(ledger: ConwayPoolLedger, txs: Vector[Tx]): MempoolState =
    txs.foldLeft(MempoolState.empty(Right(ledger), 1000, None)) { case (pool, (raw, _)) =>
      pool.add(raw, env, Source.Local).fold(r => fail(r.message), _._1)
    }

  private def conwayOf(pool: MempoolState): ConwayPoolLedger = pool.current match
    case Right(l: ConwayPoolLedger) => l
    case other                      => fail(s"not a Conway ledger: $other")

  private def outputs(utxo: Utxo): Map[TxIn, Bytes] = utxo.toMap.view.mapValues(_.raw).toMap

  /** `revalidateUntilTimeout` of `entries` on `ledger`, whose outputs are all in memory. */
  private def revalidated(
      perStep: Int,
      ledger: ConwayPoolLedger,
      entries: Vector[Entry],
      limits: Limits = unbounded
  ): IO[Revalidated[ConwayRevalidation, ConwayAdmitted]] =
    SnapshotFor.revalidateUntilTimeout[IO, ConwayRevalidation, ConwayAdmitted](
      perStep,
      limits,
      ConwayRevalidation(ledger),
      entries
    ) { (done, step) =>
      IO {
        val next = MempoolState.conwayRevalidated(step, done, poolEnv)
        next -> next.kept.drop(done.kept.size)
      }
    }

  private def ids(r: Revalidated[?, ConwayAdmitted]): Vector[Bytes] = r.survivors.map(_.tx.read.id)

  test("a dependent tx lattice reapplies fully, in order, for any step size") {
    val cases = for
      txs <- lattice(Gen.choose(1, 5), 5)
      perStep <- Gen.choose(1, txs.size + 1)
    yield (txs, perStep)
    samples(20, cases).traverse_ { (txs, perStep) =>
      val ledger = ledgerOf(1)
      val pool = held(ledger, txs)
      revalidated(perStep, ledger, pool.entries).map { r =>
        assertEquals(ids(r), txs.map(_._2))
        assertEquals(r.done, Done.EndReached)
        assertEquals(r.steps, (txs.size + perStep - 1) / perStep)
        assertEquals(outputs(r.state.ledger.utxo), outputs(conwayOf(pool).utxo))
      }
    }
  }

  test("txs not included by the new tip survive reapplication, for any step size") {
    val cases = for
      txs <- lattice(Gen.choose(1, 5), 5)
      onChain <- Gen.choose(1, txs.size)
      perStep <- Gen.choose(1, txs.size + 1)
    yield (txs, onChain, perStep)
    samples(20, cases).traverse_ { (txs, onChain, perStep) =>
      val ledger = ledgerOf(1)
      val newTip = conwayOf(held(ledger, txs.take(onChain)))
      revalidated(perStep, newTip, held(ledger, txs).entries).map { r =>
        assertEquals(ids(r), txs.drop(onChain).map(_._2))
        assertEquals(r.done, Done.EndReached)
      }
    }
  }

  /** The stored outputs `rows`, each read of them seen by `onRead` before it answers. */
  private def stored(rows: Map[TxIn, TxOut], onRead: Set[TxIn] => IO[Unit]): UtxoReadView[IO] =
    new UtxoReadView[IO]:
      def read(keys: Iterable[TxIn])(using Raise[IO, StorageError]) =
        val wanted = keys.toSet
        onRead(wanted).as(rows.filter((key, _) => wanted(key)))
      def stamp(using Raise[IO, StorageError]) = IO.pure(0L)
      def all(using Raise[IO, StorageError]) = IO.pure(rows)
      def select(keep: TxOut => Boolean)(using Raise[IO, StorageError]) =
        IO.pure(rows.filter((_, out) => keep(out)))
      def selectAddresses(addresses: Set[Bytes])(using Raise[IO, StorageError]) =
        IO.pure(rows.filter((_, out) => addresses(out.address.raw)))

  private val poolTip = Bytes.wrap(Array.fill(32)(1.toByte))
  private val newTipHash = Bytes.wrap(Array.fill(32)(2.toByte))
  private def pointOf(hash: Bytes) =
    ChainSync.Point.Block(ChainSync.UInt64.saturating(1000), hash)

  /** A pool at `poolTip` on `ledger`, holding `txs`. */
  private def poolOf(ledger: ConwayPoolLedger, txs: Vector[Tx], store: Option[UtxoStore[IO]]) =
    Mempool
      .create[IO](
        Right(ledger),
        1000,
        env,
        None,
        MempoolEvents.none[IO],
        utxoStore = store,
        tipHash = Some(poolTip)
      )
      .flatTap(pool =>
        txs.traverse_((raw, id) => pool.add(raw, Source.Local).map(r => assertEquals(r, Right(id))))
      )

  private def outcomes(lines: Vector[MempoolEvent]): Vector[(Int, Done)] = lines.collect {
    case MempoolEvent.GetSnapshotFor(_, _, _, _, steps, done) => steps -> done
  }

  test("getSnapshotFor on the mempool's tip reads nothing and returns everything") {
    samples(10, lattice(Gen.choose(1, 5), 5)).traverse_ { txs =>
      val full = ledgerOf(1)
      val bare = full.withUtxo(Utxo.empty)
      for
        reads <- Ref.of[IO, Vector[Set[TxIn]]](Vector.empty)
        lines <- Ref.of[IO, Vector[MempoolEvent]](Vector.empty)
        store = stored(full.utxo.toMap, keys => reads.update(_ :+ keys))
        backing <- MemoryUtxoStore[IO]
        _ <- backing.write(full.utxo.toVector.map((key, out) => key -> Some(out)), 0L)
        pool <- poolOf(bare, txs, Some(backing))
        source = ConwaySnapshots.ofPool[IO](
          pool,
          Some(store),
          IO.pure(env),
          Some(e => lines.update(_ :+ e))
        )
        own <- List[BigInt](1001, 1002).traverse(
          source.forSlot(bare, pointOf(poolTip), _, clock, 1.day)
        )
        atOwn <- reads.getAndSet(Vector.empty)
        other <- source.forSlot(bare, pointOf(newTipHash), 1001, clock, 1.day)
        atOther <- reads.get
        ended <- lines.get
      yield
        own.foreach(s => assertEquals(s.held.map(_.admitted.read.id), txs.map(_._2)))
        assertEquals(atOwn, Vector.empty)
        assertEquals(ended.size, 3)
        assert(outcomes(ended).forall(_._2 == Done.EndReached), ended.toString)
        // the same outputs read from the store where the state's tip is not the pool's
        assertEquals(other, own.head)
        assert(full.utxo.toMap.keySet.subsetOf(atOther.flatten.toSet))
    }
  }

  test(
    "a state at the mempool's tip keeps what it has spent: the pool's values do not restore it"
  ) {
    val full = ledgerOf(2)
    val payments = Vector(TxKit.pay(1, value = 1000000 * ada), TxKit.pay(2, value = 1000000 * ada))
    for
      store <- MemoryUtxoStore[IO]
      _ <- store.write(full.utxo.toVector.map((key, out) => key -> Some(out)), 0L)
      pool <- poolOf(full.withUtxo(Utxo.empty), payments, Some(store))
      // the tip's state after a closure that spends the first payment's input, as a certifying
      // block's is
      closed = full.withUtxo(full.utxo -- Vector(xyz.kd5ujc.scarab.ledger.TestLedger.txIn(1)))
      snapshot <- ConwaySnapshots
        .ofPool[IO](pool, Some(store), IO.pure(env))
        .forSlot(closed, pointOf(poolTip), 1001, clock, 1.day)
    yield assertEquals(snapshot.held.map(_.admitted.read.id), Vector(payments(1)._2))
  }

  test("getSnapshotFor at a new tip containing some mempool txs drops exactly those txs") {
    val cases = for
      txs <- lattice(Gen.choose(1, 5), 5)
      onChain <- Gen.choose(1, txs.size)
    yield (txs, onChain)
    samples(10, cases)
      .traverse_ { (txs, onChain) =>
        val ledger = ledgerOf(1)
        val newTip = conwayOf(held(ledger, txs.take(onChain)))
        for
          lines <- Ref.of[IO, Vector[MempoolEvent]](Vector.empty)
          pool <- poolOf(ledger, txs, None)
          snapshot <- ConwaySnapshots
            .ofPool[IO](pool, None, IO.pure(env), Some(e => lines.update(_ :+ e)))
            .forSlot(newTip, pointOf(newTipHash), 1001, clock, 1.day)
          ended <- lines.get
        yield
          assertEquals(snapshot.held.map(_.admitted.read.id), txs.drop(onChain).map(_._2))
          assertEquals(snapshot.partial, false)
          assertEquals(outcomes(ended), Vector((txs.size + 99) / 100 -> Done.EndReached))
      }
  }

  test("a Conway snapshot ends once its block is full: there is no endorser block to fill") {
    import TxKit.withParams
    val full = ledgerOf(150)
    val payments = Vector.range(1, 151).map(TxKit.pay(_, value = 1000000 * ada))
    for
      lines <- Ref.of[IO, Vector[MempoolEvent]](Vector.empty)
      pool <- poolOf(full, payments, None)
      sizes <- pool.snapshot.map(_.entries.map(_.measure.bytes))
      // room for all but the last of a step
      small = full.withParams(
        _.copy(maxBlockBodySize =
          Capacity.FixedBlockBodyOverhead + sizes.take(SnapshotFor.TxsPerStep - 1).sum
        )
      )
      taken <- ConwaySnapshots
        .ofPool[IO](pool, None, IO.pure(env), Some(e => lines.update(_ :+ e)))
        .forSlot(small, pointOf(newTipHash), 1001, clock, 1.hour)
      ended <- lines.get
    yield
      assertEquals(taken.held.size, SnapshotFor.TxsPerStep)
      assertEquals(taken.partial, false)
      assertEquals(outcomes(ended), Vector(1 -> Done.EndReached))
  }

  test("getSnapshotFor stops at the time limit, snapshotting a prefix") {
    val full = ledgerOf(250)
    val payments = Vector.range(1, 251).map(TxKit.pay(_, value = 1000000 * ada))
    val snapshot = for
      slow <- Queue.unbounded[IO, Unit]
      lines <- Ref.of[IO, Vector[MempoolEvent]](Vector.empty)
      control <- TestControl.execute(
        for
          pool <- poolOf(full, payments, None)
          taken <- ConwaySnapshots
            .ofPool[IO](
              pool,
              Some(stored(full.utxo.toMap, _ => slow.take)),
              IO.pure(env),
              Some(e => lines.update(_ :+ e))
            )
            .forSlot(
              full.withUtxo(Utxo.empty),
              pointOf(newTipHash),
              1001,
              clock,
              SnapshotFor.UnpreparedTimeLimit
            )
        yield taken,
        IORuntimeConfig(),
        None
      )
      // each read of the store takes 0.06 s
      _ <- (control.tick *> control.advance(60.millis) *> slow.offer(())).replicateA_(4)
      _ <- control.tick
      result <- control.results
      ended <- lines.get
    yield result match
      case Some(cats.effect.Outcome.Succeeded(taken)) =>
        assertEquals(taken.held.map(_.admitted.read.id), payments.take(200).map(_._2))
        assert(taken.partial)
        assertEquals(outcomes(ended), Vector(2 -> Done.TimeoutReached))
        assertEquals(
          ended.collect { case e: MempoolEvent.GetSnapshotFor => (e.limit, e.duration) },
          Vector[(FiniteDuration, FiniteDuration)](100.millis -> 120.millis)
        )
      case other => fail(s"no snapshot: $other")
    snapshot
  }

  // the capacities, with a clock that only the work moves

  private type Timed[A] = State[FiniteDuration, A]
  private given Clock[Timed] with
    def applicative: Applicative[Timed] = summon[Applicative[Timed]]
    def monotonic: Timed[FiniteDuration] = State.get
    def realTime: Timed[FiniteDuration] = State.get

  private lazy val payment: Entry = ConwayEntries.held(TxKit.pay(1)._1)
  private def tickets(n: Int): Vector[Entry] =
    Vector.range(1, n + 1).map(i => payment.copy(ticket = i.toLong))
  private def room(n: Int): TxMeasure =
    Vector.fill(n)(payment.measure).foldLeft(TxMeasure.zero)(_ + _)
  private def endorsable(n: Int): EbMeasure =
    Vector.fill(n)(EbMeasure.of(payment.measure)).foldLeft(EbMeasure.zero)(_ + _)

  /** The tickets of `entries` that `applies` holds of, each step taking 10 ms, and what the block
    * and its endorser block take of them.
    */
  private def selected(
      limits: Limits,
      entries: Vector[Entry],
      perStep: Int = SnapshotFor.TxsPerStep
  )(applies: Long => Boolean): (Revalidated[Vector[Long], Long], Vector[Long], Vector[Long]) =
    val r = SnapshotFor
      .revalidateUntilTimeout[Timed, Vector[Long], Long](perStep, limits, Vector.empty, entries) {
        (done, step) =>
          val kept = step.filter(e => applies(e.ticket)).map(e => e -> e.ticket)
          State(t => (t + 10.millis, (done ++ kept.map(_._2)) -> kept))
      }
      .runA(Duration.Zero)
      .value
    val (block, after, _) = BlockBuilder.splitAfterSize(r.survivors, limits.block)(_.measure)
    val (eb, _, _) =
      BlockBuilder.splitAfterSize(after, limits.eb)(s => EbMeasure.of(s.measure))
    (r, block.map(_.tx), eb.map(_.tx))

  test("preparing fills the block, then its endorser block (unit_preparingFillsBlockThenEb)") {
    val (r, block, eb) = selected(Limits(room(100), endorsable(80), 1.day), tickets(180))(_ => true)
    assertEquals(block, Vector.range(1L, 101L))
    assertEquals(eb, Vector.range(101L, 181L))
    assertEquals((r.steps, r.done), (2, Done.EndReached))
  }

  test("reapplication ends once the block and its endorser block are filled, not before") {
    val all = tickets(550)
    def ended(block: Int, eb: Int) =
      val (r, inBlock, inEb) =
        selected(Limits(room(block), endorsable(eb), 1.day), all)(_ => true)
      (r.steps, r.done, r.survivors.size, inBlock.size, inEb.size)
    val end = Done.EndReached
    // the block full, and one more than the endorser block takes
    assertEquals(ended(120, 79), (2, end, 200, 120, 79))
    // both exactly full: whether the next would fit is not known yet
    assertEquals(ended(120, 80), (3, end, 300, 120, 80))
    // no endorser block: one transaction past the block
    assertEquals(ended(99, 0), (1, end, 100, 99, 0))
    assertEquals(ended(100, 0), (2, end, 200, 100, 0))
    // a certifying block has no room of its own
    assertEquals(ended(0, 250), (3, end, 300, 0, 250))
    assertEquals(ended(0, 0), (1, end, 100, 0, 0))
    // neither fills
    assertEquals(ended(550, 0), (6, end, 550, 550, 0))
  }

  test("a transaction that no longer applies takes no room") {
    val (r, block, eb) =
      selected(Limits(room(50), endorsable(30), 1.day), tickets(400))(_ % 2 == 0)
    assertEquals(block, Vector.range(1L, 51L).map(_ * 2))
    assertEquals(eb, Vector.range(51L, 81L).map(_ * 2))
    assertEquals(r.steps, 2)
  }

  test("a survivor counts what its admission measured, whatever its rematch would measure") {
    val limits = Limits(room(2), EbMeasure.zero, 1.day)
    val r = SnapshotFor
      .revalidateUntilTimeout[Timed, Unit, Long](1, limits, (), tickets(5))((_, step) =>
        State.pure(() -> step.map(e => e.copy(refScriptBytes = 1L) -> e.ticket))
      )
      .runA(Duration.Zero)
      .value
    assertNotEquals(payment.copy(refScriptBytes = 1L).measure, payment.measure)
    assertEquals(r.survivors.map(_.measure), Vector.fill(3)(payment.measure))
    assertEquals(r.survivors.map(_.tx), Vector(1L, 2L, 3L))
  }

  test("the time limit is compared before each step, and one that is not positive leaves none") {
    def steps(time: FiniteDuration, entries: Vector[Entry] = tickets(350)) =
      val (r, _, _) = selected(Limits(roomy, EbMeasure.zero, time), entries)(_ => true)
      (r.steps, r.partial)
    assertEquals(steps(20.millis), (2, true))
    assertEquals(steps(20.millis + 1.nano), (3, true))
    assertEquals(steps(30.millis + 1.nano), (4, false))
    assertEquals(steps(Duration.Zero), (0, true))
    assertEquals(steps(Duration.Zero - 1.second), (0, true))
    // an empty pool is a whole snapshot, whatever the time
    assertEquals(steps(Duration.Zero - 1.second, Vector.empty), (0, false))
  }

  test("a block without a prepared one has a tenth of a second and no endorser block") {
    assertEquals(Limits.unprepared(roomy), Limits(roomy, EbMeasure.zero, 100.millis))
    assertEquals(SnapshotFor.TxsPerStep, 100)
  }
