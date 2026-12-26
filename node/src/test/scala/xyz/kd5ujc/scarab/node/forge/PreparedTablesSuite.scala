// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import cats.Id
import cats.effect.{Deferred, IO, Ref, Resource}
import cats.effect.std.Queue
import cats.effect.testkit.TestControl
import cats.effect.unsafe.IORuntimeConfig
import cats.mtl.{Handle, Raise}
import cats.syntax.all.*
import io.circe.Decoder
import io.circe.parser.parse
import java.nio.file.{Files, Path}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Rational}
import xyz.kd5ujc.scarab.ledger.*
import xyz.kd5ujc.scarab.ledger.era.babbage.BabbageScriptBlocks
import xyz.kd5ujc.scarab.ledger.era.rules.LedgerMempoolEra
import xyz.kd5ujc.scarab.ledger.state.{Alonzo, Babbage, Build, Shelley}
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.node.assertions.Assertions
import xyz.kd5ujc.scarab.node.mempool.*
import xyz.kd5ujc.scarab.plutus.{EvalFailure, EvalResult, ExUnits, ScriptEvaluator}
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild}
import xyz.kd5ujc.scarab.storage.{MemoryUtxoStore, UtxoPinnedReadView, UtxoStore}

class PreparedTablesSuite extends FailsOnUncaught:
  private given Assertions[IO] = Assertions.noop[IO]
  private given Raise[IO, StorageError] with
    def functor = cats.Functor[IO]
    def raise[E <: StorageError, A](e: E): IO[A] = IO(fail(e.message))

  private val env =
    TxKit.env.copy(
      globals = TxKit.env.globals.copy(referenceBuild = ReferenceBuild.Leios),
      leiosPreparation = LeiosPreparation.W49
    )
  private val clock = PosixClock.total(env.globals.systemStart, env.geometry)

  // The W49 ledger UTXO rules and consensus diff run on these exact signed bytes in
  // scripts/oracle/prepared-table-diffs/Main.hs. Each implementation is given the two phase-two
  // results; both execute the table updates. The native comparison isolates the next chunk's reads.
  private val reference = Path.of("scripts/oracle/prepared-table-diffs")
  private val native = parse(Files.readString(reference.resolve("result.json"))).toOption.get
  private def verdict[A: Decoder](field: String): A = native.hcursor.get[A](field).toOption.get

  /** The snapshot of slot 1002 on `at` with all the time it needs, `perStep` tickets a step; none
    * where the slot is left to the ordinary selection.
    */
  private def within(
      snapshots: EarlierSnapshots[IO],
      at: EarlierPoolLedger[?],
      perStep: Int = 1
  )(using Raise[IO, StorageError]): IO[Option[EarlierSnapshots.Selection]] =
    snapshots.within(at, None, 1002, clock, 1.hour, perStep)

  private def taken(selection: Option[EarlierSnapshots.Selection]): Vector[Block.Transaction] =
    selection.fold(fail("no snapshot of the slot"))(_.transactions)

  private lazy val recorded = parse(
    Files.readString(Path.of("fixtures/reference/script-results/aggregation.json"))
  ).toOption.get.asArray.get
    .map(ContextReferenceCases.Recorded(_))
    .find(_.name == "api-v1-passpasspass")
    .get
  private lazy val params = recorded.params.copy(
    protocolMajor = 8,
    minFeeA = 0,
    minFeeB = 0,
    coinsPerUTxOByte = 0,
    priceMem = Rational.zero,
    priceSteps = Rational.zero
  )
  private lazy val parent =
    val minted = BabbageScriptBlocks.minting(recorded.original, recorded.tx, params, valid = true)
    Block.decode(minted.raw, 21600).toOption.get match
      case b: Block.Shelley => b.transactions.head
      case other            => fail(s"unexpected block: ${other.era}")
  private val normal = TxIn(Bytes(Vector.fill(32)(11.toByte)), 0)
  private val collateral = TxIn(Bytes(Vector.fill(32)(12.toByte)), 0)
  private val payer = TestLedger.key(0x3b.toByte)
  private val funds =
    Map(
      normal -> TestLedger.out(payer.address(), 10 * TxKit.ada),
      collateral -> TestLedger.out(payer.address(), 10 * TxKit.ada)
    )
  private lazy val alonzo = EarlierPools.ledger(
    LedgerMempoolEra.SAlonzo,
    Build.funded(Build.nes[Alonzo](0, params.copy(protocolMajor = 6)), funds)
  )
  private lazy val babbage = EarlierPools.ledger(
    LedgerMempoolEra.SBabbage,
    Build.funded(Build.nes[Babbage](0, params), funds)
  )
  private val child =
    val (raw, _) = TxKit.tx(
      Vector(normal),
      Vector(TxKit.bob.address() -> (9 * TxKit.ada)),
      TxKit.ada,
      Vector(payer)
    )
    TxEnvelope.parts(Cbor.decode(raw).toOption.get, Era.Conway).toOption.get
  private val failScripts: ScriptEvaluator[Id] =
    _ => EvalResult.Failure(EvalFailure.OutOfBudget, ExUnits(0, 0), Vector.empty)
  private val passScripts: ScriptEvaluator[Id] = _ =>
    EvalResult.Success(ExUnits(0, 0), Vector.empty)

  test(
    "each step reads its pinned predecessor and carries the admission-time collateral spend across an Alonzo to Babbage rematch"
  ) {
    val target = babbage.withUtxo(babbage.utxo.settled(0, force = true))
    assertEquals(
      Files.readAllLines(reference.resolve("transactions.hex")).asScala.toVector,
      Vector(parent, child).map(tx => EraInjection.envelope(tx, Era.Alonzo).hex)
    )
    for
      backing <- MemoryUtxoStore[IO]
      _ <- backing.write(funds.map((k, v) => k -> Some(v)), 0)
      pool <- Mempool.create[IO](
        Right(alonzo),
        1000,
        env.copy(evaluator = failScripts),
        None,
        MempoolEvents.none
      )
      offered <- pool.add(EraInjection.envelope(parent, Era.Alonzo), Source.Remote)
      _ = assertEquals(offered, Right(parent.id), offered.toString)
      source <- pool.snapshot
      admission = source.entries.head.held.tableDiff
      _ = assertEquals(admission, Map(collateral -> Option.empty[TxOut]))
      _ = assertEquals(admission.values.count(_.isEmpty), verdict[Int]("admissionDeletes"))
      _ = assertEquals(admission.values.count(_.isDefined), verdict[Int]("admissionInserts"))
      rematched = MempoolState
        .empty(Right(babbage), 1001, None)
        .add(
          EraInjection.envelope(parent, Era.Babbage),
          env.copy(evaluator = passScripts),
          Source.Remote
        )
        .fold(r => fail(r.message), identity)
      reapplied = rematched._2.held.tableDiff
      _ = assertEquals(reapplied.values.count(_.isEmpty), verdict[Int]("rematchDeletes"))
      _ = assertEquals(reapplied.values.count(_.isDefined), verdict[Int]("rematchInserts"))
      _ = assertEquals(
        rematched._1.current.toOption.get.utxo.contains(normal),
        verdict[Boolean]("childWithRematch")
      )
      added <- pool.add(EraInjection.envelope(child, Era.Alonzo), Source.Remote)
      _ = assertEquals(added, Right(child.id), added.toString)
      reads <- Ref.of[IO, Vector[Set[TxIn]]](Vector.empty)
      released <- Ref.of[IO, Int](0)
      // the store moves on once the first step has read
      moving = trackReads(
        backing,
        reads,
        released,
        after =
          reads.get.flatMap(r => IO.whenA(r.size == 1)(backing.write(Vector(normal -> None), 1)))
      )
      passing = IO.pure(env.copy(evaluator = passScripts))
      selected <- within(new EarlierSnapshots(pool, Some(moving), passing), target)
      together <- within(new EarlierSnapshots(pool, None, passing), babbage, perStep = 2)
      requests <- reads.get
    yield
      assertEquals(taken(together).map(_.id), Vector(parent.id))
      assertEquals(taken(together).exists(_.id == child.id), verdict[Boolean]("childWithRematch"))
      assert(target.utxo.diff.isEmpty && target.utxo.resident.isEmpty)
      assertEquals(requests.size, 2, "the second step reads through the view of the first")
      assertEquals(
        taken(selected).map(t => t.id -> t.isValid),
        Vector(parent.id -> true, child.id -> true)
      )
      assertEquals(taken(selected).exists(_.id == child.id), verdict[Boolean]("childWithAdmission"))
  }

  test("a rejected chunk releases its fetched rows and preserves the predecessor's resident rows") {
    val key = TestLedger.txIn(1)
    val original = TestLedger.txIn(2)
    val out = TestLedger.out(TxKit.alice.address(), TxKit.ada)
    val before = Utxo.empty.withResident(Map(original -> out))
    for
      backing <- MemoryUtxoStore[IO]
      _ <- backing.write(Vector(key -> Some(out)), 0)
      after <- backing.readView.use {
        case Left(e) => IO(fail(e.message))
        case Right(view) =>
          view
            .read(before.missing(Vector(key)))
            .map(_.fold(e => fail(e.message), before.withResident))
      }
      carried = EarlierSnapshots.carryTables(before, after, Vector.empty, Era.Shelley).toOption.get
      following <- backing.read(carried.missing(Vector(key)))
    yield
      assert(after.resident.contains(key))
      assertEquals(carried, before)
      assertEquals(
        carried.withResident(following).contains(key),
        verdict[Boolean]("childWithRejectedChunk")
      )
  }

  private def trackReads(
      store: UtxoStore[IO],
      reads: Ref[IO, Vector[Set[TxIn]]],
      released: Ref[IO, Int],
      failure: Option[StorageError] = None,
      after: IO[Unit] = IO.unit
  ): UtxoStore[IO] = new UtxoStore[IO]:
    export store.{
      write,
      flushed,
      stamp,
      read,
      all,
      select,
      selectAddresses,
      scan,
      entries,
      size,
      checkpoint,
      verifyCheckpoint,
      restore,
      reset,
      memory
    }
    def readView: Resource[IO, Either[StorageError, UtxoPinnedReadView[IO]]] =
      store.readView
        .map(_.map { pinned =>
          new UtxoPinnedReadView[IO]:
            export pinned.{stamp, all, select, selectAddresses}
            def read(keys: Iterable[TxIn]): IO[Either[StorageError, Map[TxIn, TxOut]]] =
              reads
                .update(_ :+ keys.toSet) *> failure
                .fold(pinned.read(keys))(e => IO.pure(Left(e)))
                .flatTap(_ => after)
        })
        .onFinalize(released.update(_ + 1))

  private val spendKey = TestLedger.txIn(1)
  private val funding = TestLedger.out(TxKit.alice.address(), 10 * TxKit.ada)
  private val source = EarlierPools.ledger(
    LedgerMempoolEra.SShelley,
    xyz.kd5ujc.scarab.ledger.rules.NativeRules.stateIn[Shelley](2, Vector(spendKey -> funding))
  )
  private val target = source.withUtxo(source.utxo.settled(0, force = true))

  // `revalidateUntilTimeout` reads the clock after each step, ouroboros-consensus ee9649b0
  // `Mempool/Query.hs:133-186`
  test("an unprepared block takes what the 0.1 s allowed, not the whole pool") {
    val inputs = Vector.range(1, SnapshotFor.TxsPerStep + 2).map(TestLedger.txIn)
    val funded = EarlierPools.ledger(
      LedgerMempoolEra.SShelley,
      xyz.kd5ujc.scarab.ledger.rules.NativeRules
        .stateIn[Shelley](2, inputs.map(_ -> funding))
    )
    val bare = funded.withUtxo(funded.utxo.settled(0, force = true))
    val taken = for
      slow <- Queue.unbounded[IO, Unit]
      control <- TestControl.execute(
        for
          backing <- MemoryUtxoStore[IO]
          _ <- backing.write(inputs.map(_ -> Some(funding)), 0)
          reads <- Ref.of[IO, Vector[Set[TxIn]]](Vector.empty)
          released <- Ref.of[IO, Int](0)
          pool <- Mempool.create[IO](Right(funded), 1000, env, None, MempoolEvents.none)
          _ <- inputs.traverse_(in => pool.add(payment(100000, in), Source.Local))
          held <- pool.snapshot
          block <- new EarlierSnapshots(
            pool,
            Some(trackReads(backing, reads, released, after = slow.take)),
            IO.pure(env)
          ).unprepared(ReferenceBuild.Leios, bare, None, 1002, clock)
        yield held.entries.map(_.id) -> block,
        IORuntimeConfig(),
        None
      )
      // the first step's read takes longer than the block has
      _ <- control.tick *> control.advance(120.millis) *> slow.offer(())
      _ <- control.tick
      result <- control.results
    yield result
    taken.map {
      case Some(cats.effect.Outcome.Succeeded((held, block))) =>
        assertEquals(held.size, inputs.size)
        assertEquals(block.transactions.map(_.id), held.take(SnapshotFor.TxsPerStep))
        assert(block.partial)
      case other => fail(s"no block: $other")
    }
  }

  private def payment(expiry: BigInt, from: TxIn = spendKey): Bytes =
    val (raw, _) = TxKit.tx(
      Vector(from),
      Vector(TxKit.bob.address() -> (9 * TxKit.ada)),
      TxKit.ada,
      Vector(TxKit.alice),
      expires = Some(expiry)
    )
    val tx = TxEnvelope.parts(Cbor.decode(raw).toOption.get, Era.Conway).toOption.get
    EraInjection.envelope(tx, Era.Shelley)

  test("each step reads its own inputs, past an entirely refused step, through one pinned view") {
    val second = TestLedger.txIn(2)
    val both = EarlierPools.ledger(
      LedgerMempoolEra.SShelley,
      xyz.kd5ujc.scarab.ledger.rules.NativeRules
        .stateIn[Shelley](2, Vector(spendKey -> funding, second -> funding))
    )
    for
      backing <- MemoryUtxoStore[IO]
      _ <- backing.write(Vector(spendKey -> Some(funding), second -> Some(funding)), 0)
      reads <- Ref.of[IO, Vector[Set[TxIn]]](Vector.empty)
      released <- Ref.of[IO, Int](0)
      pool <- Mempool.create[IO](Right(both), 1000, env, None, MempoolEvents.none)
      _ <- pool.add(payment(1001), Source.Local).map(_.fold(e => fail(e.message), identity))
      lasting <- pool
        .add(payment(1005, second), Source.Local)
        .map(_.fold(e => fail(e.message), identity))
      selected <- within(
        new EarlierSnapshots(pool, Some(trackReads(backing, reads, released)), IO.pure(env)),
        both.withUtxo(both.utxo.settled(0, force = true))
      )
      requests <- reads.get
      closed <- released.get
    yield
      assertEquals(taken(selected).map(_.id), Vector(lasting))
      assertEquals(requests, Vector(Set(spendKey), Set(second)))
      assertEquals(closed, 1)
  }

  test("a typed read error and a cancellation each release the acquired backing view") {
    val error = StorageError.Io("UTxO read", new java.io.IOException("test read failure"))
    for
      backing <- MemoryUtxoStore[IO]
      _ <- backing.write(Vector(spendKey -> Some(funding)), 0)
      reads <- Ref.of[IO, Vector[Set[TxIn]]](Vector.empty)
      releases <- Ref.of[IO, Int](0)
      pool <- Mempool.create[IO](Right(source), 1000, env, None, MempoolEvents.none)
      _ <- pool.add(payment(1005), Source.Local).map(_.fold(e => fail(e.message), identity))
      result <- Handle
        .allow[StorageError] {
          within(
            new EarlierSnapshots(
              pool,
              Some(trackReads(backing, reads, releases, Some(error))),
              IO.pure(env)
            ),
            target
          ).map(_ => Option.empty[StorageError])
        }
        .rescue(e => IO.pure(Some(e)))
      closedAfterError <- releases.get
      reading <- Deferred[IO, Unit]
      waiting = trackReads(
        backing,
        reads,
        releases,
        after = reading.complete(()) *> IO.never
      )
      worker <- within(new EarlierSnapshots(pool, Some(waiting), IO.pure(env)), target).start
      _ <- reading.get.guarantee(worker.cancel)
      closedAfterCancel <- releases.get
    yield
      assertEquals(result, Some(error))
      assertEquals(closedAfterError, 1)
      assertEquals(closedAfterCancel, 2)
  }

  test(
    "release profiles select ordinary snapshots while W49 records admission tables in its own pool"
  ) {
    val ordinary = TxKit.env
    val release11_1 =
      env.copy(globals = env.globals.copy(referenceBuild = ReferenceBuild.Release11_1))
    val release11_2 =
      env.copy(globals = env.globals.copy(referenceBuild = ReferenceBuild.Release11_2))
    val leiosOrdinary = ordinary.copy(
      globals = ordinary.globals.copy(referenceBuild = ReferenceBuild.Leios),
      leiosPreparation = LeiosPreparation.Ordinary
    )
    val cases =
      Vector(release11_1 -> false, release11_2 -> false, leiosOrdinary -> false, env -> true)
    cases
      .traverse { (profile, recordsTables) =>
        for
          pool <- Mempool.create[IO](Right(source), 1000, profile, None, MempoolEvents.none)
          id <- pool.add(payment(1005), Source.Local).map(_.fold(e => fail(e.message), identity))
        yield (profile, recordsTables, pool, id)
      }
      .flatMap(_.traverse_ { (profile, recordsTables, pool, id) =>
        for
          state <- pool.snapshot
          selected <- new EarlierSnapshots(pool, None, IO.pure(profile))
            .forSlot(source, 1002, clock)
        yield
          assertEquals(
            state.entries.head.held.tableDiff.nonEmpty,
            recordsTables,
            profile.globals.referenceBuild.toString
          )
          assertEquals(selected.transactions.map(_.id), Vector(id))
          assertEquals(selected.withheld, Map.empty[Mempool.Ticket, Rejection])
      })
  }

  // The payment of transactions.hex line 2: native W49 admits it in Alonzo and in Babbage with the
  // same output row, and the pinned era-index helper carries that row forward but not back
  // (scripts/oracle/prepared-table-diffs/direction.json).
  private val payment = EraInjection.envelope(child, Era.Alonzo)

  test(
    "a Babbage admission's output leaves an Alonzo slot no snapshot, releases the pinned view and keeps the ticket for the slot's ordinary selection"
  ) {
    val target = alonzo.withUtxo(alonzo.utxo.settled(0, force = true))
    for
      backing <- MemoryUtxoStore[IO]
      _ <- backing.write(funds.map((k, v) => k -> Some(v)), 0)
      reads <- Ref.of[IO, Vector[Set[TxIn]]](Vector.empty)
      released <- Ref.of[IO, Int](0)
      pool <- Mempool.create[IO](Right(babbage), 1000, env, None, MempoolEvents.none)
      offered <- pool.add(payment, Source.Local)
      admitted <- pool.snapshot
      snapshots = new EarlierSnapshots(
        pool,
        Some(trackReads(backing, reads, released)),
        IO.pure(env)
      )
      selected <- within(snapshots, target)
      closed <- released.get
      requests <- reads.get
      live <- pool.snapshot
      ordinary <- snapshots.forSlot(target, 1002, clock)
      unprepared <- snapshots.unprepared(ReferenceBuild.Leios, target, None, 1002, clock)
    yield
      val ticket = Mempool.Ticket.of(admitted.entries.head)
      assertEquals(unprepared, ordinary)
      assertEquals(offered, Right(child.id))
      assertEquals(admitted.entries.map(_.era), Vector(Era.Babbage))
      assert(!admitted.entries.head.held.canProjectTablesTo(Era.Alonzo))
      assertEquals(selected, None)
      assertEquals(ordinary.transactions.map(_.id), Vector(child.id))
      assertEquals(ordinary.withheld, Map.empty[Mempool.Ticket, Rejection])
      assertEquals(live.entries.map(Mempool.Ticket.of), Vector(ticket))
      assertEquals(requests, Vector(Set(normal)))
      assertEquals(closed, 1)
  }

  test("the Babbage admission era survives the pool's rematch into Alonzo") {
    for
      pool <- Mempool.create[IO](Right(babbage), 1000, env, None, MempoolEvents.none)
      offered <- pool.add(payment, Source.Local)
      dropped <- pool.sync(Right(alonzo), 1001)
      synced <- pool.snapshot
      snapshots = new EarlierSnapshots(pool, None, IO.pure(env))
      selected <- within(snapshots, alonzo)
      ordinary <- snapshots.forSlot(alonzo, 1002, clock)
      live <- pool.snapshot
    yield
      assertEquals(offered, Right(child.id))
      assertEquals(dropped, Vector.empty)
      assertEquals(synced.entries.map(_.era), Vector(Era.Alonzo))
      assertEquals(selected, None)
      assertEquals(ordinary.transactions.map(_.id), Vector(child.id))
      assertEquals(live.entries.map(Mempool.Ticket.of), synced.entries.map(Mempool.Ticket.of))
  }

  test(
    "same-era and forward insertions and a backward deletion-only admission keep the selection prepared ahead of the slot"
  ) {
    for
      same <- Mempool.create[IO](Right(babbage), 1000, env, None, MempoolEvents.none)
      _ <- same.add(payment, Source.Local).map(r => assertEquals(r, Right(child.id)))
      sameRows <- same.snapshot.map(_.entries.head.held.tableDiff)
      sameEra <- within(new EarlierSnapshots(same, None, IO.pure(env)), babbage)
      older <- Mempool.create[IO](Right(alonzo), 1000, env, None, MempoolEvents.none)
      _ <- older.add(payment, Source.Local).map(r => assertEquals(r, Right(child.id)))
      olderRows <- older.snapshot.map(_.entries.head.held.tableDiff)
      forward <- within(new EarlierSnapshots(older, None, IO.pure(env)), babbage)
      deleting <- Mempool.create[IO](
        Right(babbage),
        1000,
        env.copy(evaluator = failScripts),
        None,
        MempoolEvents.none
      )
      _ <- deleting
        .add(EraInjection.envelope(parent, Era.Babbage), Source.Remote)
        .map(r => assertEquals(r, Right(parent.id)))
      deletions <- deleting.snapshot.map(_.entries.head.held.tableDiff)
      backward <- within(
        new EarlierSnapshots(deleting, None, IO.pure(env.copy(evaluator = passScripts))),
        alonzo
      )
    yield
      assertEquals(sameRows.values.count(_.isDefined), 1)
      assertEquals(taken(sameEra).map(_.id), Vector(child.id))
      assertEquals(olderRows.values.count(_.isDefined), 1)
      assertEquals(taken(forward).map(_.id), Vector(child.id))
      assertEquals(deletions, Map(collateral -> Option.empty[TxOut]))
      assertEquals(
        taken(backward).map(t => t.id -> t.isValid),
        Vector(parent.id -> true)
      )
  }

  test(
    "carryTables names the first surviving ticket, in FIFO order, whose output cannot be carried back"
  ) {
    val (seconded, _) = TxKit.tx(
      Vector(collateral),
      Vector(TxKit.bob.address() -> (9 * TxKit.ada)),
      TxKit.ada,
      Vector(payer)
    )
    val second = TxEnvelope.parts(Cbor.decode(seconded).toOption.get, Era.Conway).toOption.get
    val (pool, first) = MempoolState
      .empty(Right(babbage), 1000, None)
      .add(payment, env, Source.Local)
      .fold(r => fail(r.message), identity)
    val (_, later) = pool
      .add(EraInjection.envelope(second, Era.Alonzo), env, Source.Local)
      .fold(r => fail(r.message), identity)
    val (_, older) = MempoolState
      .empty(Right(alonzo), 1000, None)
      .add(payment, env, Source.Local)
      .fold(r => fail(r.message), identity)
    def refused(entries: Vector[Entry]) =
      EarlierSnapshots.carryTables(alonzo.utxo, alonzo.utxo, entries, Era.Alonzo).left.map(_.ticket)
    assertEquals(refused(Vector(first, later)), Left(Mempool.Ticket.of(first)))
    assertEquals(refused(Vector(later, first)), Left(Mempool.Ticket.of(later)))
    assertEquals(refused(Vector(older, later)), Left(Mempool.Ticket.of(later)))
    assert(refused(Vector(older)).isRight)
  }

  test(
    "a later step's backward output leaves no snapshot though the first step carried a deletion, and a refused later-era ticket does not"
  ) {
    val orphanInput = TestLedger.txIn(7)
    val orphanFunds = funds + (orphanInput -> TestLedger.out(payer.address(), 10 * TxKit.ada))
    val branch = EarlierPools.ledger(
      LedgerMempoolEra.SBabbage,
      Build.funded(Build.nes[Babbage](0, params), orphanFunds)
    )
    val (orphanRaw, _) = TxKit.tx(
      Vector(orphanInput),
      Vector(TxKit.bob.address() -> (9 * TxKit.ada)),
      TxKit.ada,
      Vector(payer)
    )
    val orphan = TxEnvelope.parts(Cbor.decode(orphanRaw).toOption.get, Era.Conway).toOption.get
    for
      refusedOnly <- Mempool.create[IO](Right(branch), 1000, env, None, MempoolEvents.none)
      _ <- refusedOnly
        .add(EraInjection.envelope(orphan, Era.Alonzo), Source.Local)
        .map(r => assertEquals(r, Right(orphan.id)))
      kept <- within(new EarlierSnapshots(refusedOnly, None, IO.pure(env)), alonzo)
      pool <- Mempool.create[IO](
        Right(babbage),
        1000,
        env.copy(evaluator = failScripts),
        None,
        MempoolEvents.none
      )
      _ <- pool
        .add(EraInjection.envelope(parent, Era.Babbage), Source.Remote)
        .map(r => assertEquals(r, Right(parent.id)))
      before <- within(
        new EarlierSnapshots(pool, None, IO.pure(env.copy(evaluator = passScripts))),
        alonzo
      )
      _ <- pool.add(payment, Source.Local).map(r => assertEquals(r, Right(child.id)))
      snapshots = new EarlierSnapshots(pool, None, IO.pure(env.copy(evaluator = passScripts)))
      selected <- within(snapshots, alonzo)
      live <- pool.snapshot
    yield
      assertEquals(taken(kept), Vector.empty)
      assertEquals(taken(before).map(_.id), Vector(parent.id))
      assertEquals(selected, None)
      assertEquals(live.entries.map(_.id), Vector(parent.id, child.id))
  }
