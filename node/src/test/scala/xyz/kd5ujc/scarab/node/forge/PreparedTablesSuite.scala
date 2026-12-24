// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import cats.Id
import cats.effect.{Deferred, IO, Ref, Resource}
import cats.mtl.{Handle, Raise}
import io.circe.Decoder
import io.circe.parser.parse
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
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

  private def ahead(
      selection: Option[EarlierSnapshots.Selection]
  ): EarlierSnapshots.Selection.Prepared =
    selection match
      case Some(prepared: EarlierSnapshots.Selection.Prepared) => prepared
      case other => fail(s"expected the selection prepared ahead of the slot, got $other")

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
    "each chunk reads its pinned predecessor and carries the admission-time collateral spend across an Alonzo to Babbage rematch"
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
      turns <- Ref.of[IO, Int](0)
      selected <- new EarlierSnapshots(
        pool,
        Some(backing),
        IO.pure(env.copy(evaluator = passScripts))
      ).prepare(
        target,
        1002,
        clock,
        turns.getAndUpdate(_ + 1).flatMap {
          case 0 => IO.pure(None)
          case 1 =>
            backing.write(Vector(normal -> None), 1) *>
              pool.add(EraInjection.envelope(child, Era.Alonzo), Source.Remote).map { result =>
                assertEquals(result, Right(child.id), result.toString)
                None
              }
          case 2 => IO.pure(None)
          case _ => IO.pure(Some(PreparedTxs.Boundary.Slot))
        },
        IO.never
      )
      onset <- Ref.of[IO, Boolean](false)
      together <- new EarlierSnapshots(pool, None, IO.pure(env.copy(evaluator = passScripts)))
        .prepare(
          babbage,
          1002,
          clock,
          onset.getAndSet(true).map(done => Option.when(done)(PreparedTxs.Boundary.Slot)),
          IO.never
        )
    yield
      assertEquals(ahead(together).transactions.map(_.id), Vector(parent.id))
      assertEquals(ahead(together).lastTicket, 2L)
      assertEquals(
        ahead(together).transactions.exists(_.id == child.id),
        verdict[Boolean]("childWithRematch")
      )
      assert(target.utxo.diff.isEmpty && target.utxo.resident.isEmpty)
      assertEquals(
        ahead(selected).transactions.map(t => t.id -> t.isValid),
        Vector(parent.id -> true, child.id -> true)
      )
      assertEquals(
        ahead(selected).transactions.exists(_.id == child.id),
        verdict[Boolean]("childWithAdmission")
      )
      assertEquals(ahead(selected).lastTicket, 2L)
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
      failure: Option[StorageError] = None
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
                .update(_ :+ keys.toSet) *> failure.fold(pinned.read(keys))(e => IO.pure(Left(e)))
        })
        .onFinalize(released.update(_ + 1))

  private val spendKey = TestLedger.txIn(1)
  private val funding = TestLedger.out(TxKit.alice.address(), 10 * TxKit.ada)
  private val source = EarlierPools.ledger(
    LedgerMempoolEra.SShelley,
    xyz.kd5ujc.scarab.ledger.rules.NativeRules.stateIn[Shelley](2, Vector(spendKey -> funding))
  )
  private val target = source.withUtxo(source.utxo.settled(0, force = true))

  private def payment(expiry: BigInt): Bytes =
    val (raw, _) = TxKit.tx(
      Vector(spendKey),
      Vector(TxKit.bob.address() -> (9 * TxKit.ada)),
      TxKit.ada,
      Vector(TxKit.alice),
      expires = Some(expiry)
    )
    val tx = TxEnvelope.parts(Cbor.decode(raw).toOption.get, Era.Conway).toOption.get
    EraInjection.envelope(tx, Era.Shelley)

  test(
    "an entirely refused chunk releases the fetched row and the next ticket reads it again through the same pinned view"
  ) {
    for
      backing <- MemoryUtxoStore[IO]
      _ <- backing.write(Vector(spendKey -> Some(funding)), 0)
      reads <- Ref.of[IO, Vector[Set[TxIn]]](Vector.empty)
      released <- Ref.of[IO, Int](0)
      pool <- Mempool.create[IO](Right(source), 1000, env, None, MempoolEvents.none)
      old <- pool.add(payment(1001), Source.Local).map(_.fold(e => fail(e.message), identity))
      turns <- Ref.of[IO, Int](0)
      selected <- new EarlierSnapshots(
        pool,
        Some(trackReads(backing, reads, released)),
        IO.pure(env)
      ).prepare(
        target,
        1002,
        clock,
        turns.getAndUpdate(_ + 1).flatMap {
          case 0 => IO.pure(None)
          case 1 =>
            pool.removeTxsEvenIfValid(Set(old)) *> pool
              .add(payment(1005), Source.Local)
              .map(r => { assert(r.isRight, r.toString); None })
          case 2 => IO.pure(None)
          case _ => IO.pure(Some(PreparedTxs.Boundary.Slot))
        },
        IO.never
      )
      requests <- reads.get
      closed <- released.get
    yield
      assertEquals(ahead(selected).transactions.size, 1)
      assertNotEquals(ahead(selected).transactions.head.id, old)
      assertEquals(ahead(selected).lastTicket, 2L)
      assertEquals(requests, Vector(Set(spendKey), Set(spendKey)))
      assertEquals(closed, 1)
  }

  test(
    "a typed read error and cancellation of an empty preparation each release the acquired backing view"
  ) {
    val error = StorageError.Io("UTxO read", new java.io.IOException("test read failure"))
    for
      backing <- MemoryUtxoStore[IO]
      _ <- backing.write(Vector(spendKey -> Some(funding)), 0)
      reads <- Ref.of[IO, Vector[Set[TxIn]]](Vector.empty)
      releases <- Ref.of[IO, Int](0)
      pool <- Mempool.create[IO](Right(source), 1000, env, None, MempoolEvents.none)
      tx <- pool.add(payment(1005), Source.Local).map(_.fold(e => fail(e.message), identity))
      snapshots = new EarlierSnapshots(
        pool,
        Some(trackReads(backing, reads, releases, Some(error))),
        IO.pure(env)
      )
      result <- Handle
        .allow[StorageError] {
          snapshots
            .prepare(target, 1002, clock, IO.pure(None), IO.never)
            .map(_ => Option.empty[StorageError])
        }
        .rescue(e => IO.pure(Some(e)))
      closedAfterError <- releases.get
      _ <- pool.removeTxsEvenIfValid(Set(tx))
      waiting <- Deferred[IO, Unit]
      worker <- snapshots
        .prepare(target, 1002, clock, IO.pure(None), waiting.complete(()) *> IO.never)
        .start
      _ <- waiting.get.guarantee(worker.cancel)
      closedAfterCancel <- releases.get
    yield
      assertEquals(result, Some(error))
      assertEquals(closedAfterError, 1)
      assertEquals(closedAfterCancel, 2)
  }

  test(
    "release profiles select ordinary snapshots while W49 records admission tables in its own pool"
  ) {
    import cats.syntax.all.*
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
          assertEquals(selected._1.map(_.id), Vector(id))
          assertEquals(selected._2, Map.empty[Bytes, Rejection])
      })
  }

  // The payment of transactions.hex line 2: native W49 admits it in Alonzo and in Babbage with the
  // same output row, and the pinned era-index helper carries that row forward but not back
  // (scripts/oracle/prepared-table-diffs/direction.json).
  private val payment = EraInjection.envelope(child, Era.Alonzo)

  private def onceThenSlot: IO[IO[Option[PreparedTxs.Boundary]]] =
    Ref
      .of[IO, Boolean](false)
      .map(_.getAndSet(true).map(polled => Option.when(polled)(PreparedTxs.Boundary.Slot)))

  test(
    "a Babbage admission's output abandons an Alonzo preparation, releases the pinned view first and keeps the ticket for the slot's ordinary selection at onset"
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
      polls <- Ref.of[IO, Vector[Int]](Vector.empty)
      snapshots = new EarlierSnapshots(
        pool,
        Some(trackReads(backing, reads, released)),
        IO.pure(env)
      )
      selected <- snapshots.prepare(
        target,
        1002,
        clock,
        released.get
          .flatMap(closed => polls.getAndUpdate(_ :+ closed))
          .map(earlier => Option.when(earlier.nonEmpty)(PreparedTxs.Boundary.Slot)),
        IO.never
      )
      closedAtPolls <- polls.get
      requests <- reads.get
      live <- pool.snapshot
      ordinary <- snapshots.forSlot(target, 1002, clock)
    yield
      val ticket = Mempool.Ticket.of(admitted.entries.head)
      assertEquals(offered, Right(child.id))
      assertEquals(admitted.entries.map(_.era), Vector(Era.Babbage))
      assert(!admitted.entries.head.held.canProjectTablesTo(Era.Alonzo))
      assertEquals(
        selected,
        Some(
          EarlierSnapshots.Selection.AtOnset(
            EarlierSnapshots.Anachrony(ticket),
            ordinary._1,
            ordinary._2
          )
        )
      )
      assertEquals(ordinary._1.map(_.id), Vector(child.id))
      assertEquals(ordinary._2, Map.empty[Bytes, Rejection])
      assertEquals(live.entries.map(Mempool.Ticket.of), Vector(ticket))
      assertEquals(requests, Vector(Set(normal)))
      assertEquals(closedAtPolls, Vector(0, 1), "the pinned view closes before onset is awaited")
  }

  test(
    "the Babbage admission era survives the pool's rematch into Alonzo, and a tip change before onset discards the abandoned preparation"
  ) {
    for
      pool <- Mempool.create[IO](Right(babbage), 1000, env, None, MempoolEvents.none)
      offered <- pool.add(payment, Source.Local)
      dropped <- pool.sync(Right(alonzo), 1001)
      synced <- pool.snapshot
      snapshots = new EarlierSnapshots(pool, None, IO.pure(env))
      discarded <- snapshots.prepare(
        alonzo,
        1002,
        clock,
        IO.pure(None),
        IO.pure(PreparedTxs.Boundary.Replaced)
      )
      atOnset <- snapshots.prepare(
        alonzo,
        1002,
        clock,
        IO.pure(None),
        IO.pure(PreparedTxs.Boundary.Slot)
      )
      ordinary <- snapshots.forSlot(alonzo, 1002, clock)
      live <- pool.snapshot
    yield
      val ticket = Mempool.Ticket.of(synced.entries.head)
      assertEquals(offered, Right(child.id))
      assertEquals(dropped, Vector.empty)
      assertEquals(synced.entries.map(_.era), Vector(Era.Alonzo))
      assertEquals(discarded, None)
      assertEquals(
        atOnset,
        Some(
          EarlierSnapshots.Selection.AtOnset(
            EarlierSnapshots.Anachrony(ticket),
            ordinary._1,
            ordinary._2
          )
        )
      )
      assertEquals(ordinary._1.map(_.id), Vector(child.id))
      assertEquals(live.entries.map(Mempool.Ticket.of), Vector(ticket))
  }

  test(
    "same-era and forward insertions and a backward deletion-only admission keep the selection prepared ahead of the slot"
  ) {
    for
      same <- Mempool.create[IO](Right(babbage), 1000, env, None, MempoolEvents.none)
      _ <- same.add(payment, Source.Local).map(r => assertEquals(r, Right(child.id)))
      sameRows <- same.snapshot.map(_.entries.head.held.tableDiff)
      sameBoundary <- onceThenSlot
      sameEra <- new EarlierSnapshots(same, None, IO.pure(env))
        .prepare(babbage, 1002, clock, sameBoundary, IO.never)
      older <- Mempool.create[IO](Right(alonzo), 1000, env, None, MempoolEvents.none)
      _ <- older.add(payment, Source.Local).map(r => assertEquals(r, Right(child.id)))
      olderRows <- older.snapshot.map(_.entries.head.held.tableDiff)
      forwardBoundary <- onceThenSlot
      forward <- new EarlierSnapshots(older, None, IO.pure(env))
        .prepare(babbage, 1002, clock, forwardBoundary, IO.never)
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
      backwardBoundary <- onceThenSlot
      backward <- new EarlierSnapshots(deleting, None, IO.pure(env.copy(evaluator = passScripts)))
        .prepare(alonzo, 1002, clock, backwardBoundary, IO.never)
    yield
      assertEquals(sameRows.values.count(_.isDefined), 1)
      assertEquals(ahead(sameEra).transactions.map(_.id), Vector(child.id))
      assertEquals(olderRows.values.count(_.isDefined), 1)
      assertEquals(ahead(forward).transactions.map(_.id), Vector(child.id))
      assertEquals(deletions, Map(collateral -> Option.empty[TxOut]))
      assertEquals(
        ahead(backward).transactions.map(t => t.id -> t.isValid),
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
    "a later chunk's backward output abandons a preparation whose first chunk carried a deletion, and a refused later-era ticket does not"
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
      refusedBoundary <- onceThenSlot
      kept <- new EarlierSnapshots(refusedOnly, None, IO.pure(env))
        .prepare(alonzo, 1002, clock, refusedBoundary, IO.never)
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
      polls <- Ref.of[IO, Int](0)
      snapshots = new EarlierSnapshots(pool, None, IO.pure(env.copy(evaluator = passScripts)))
      selected <- snapshots.prepare(
        alonzo,
        1002,
        clock,
        polls.getAndUpdate(_ + 1).flatMap {
          case 0 => IO.pure(None)
          case 1 =>
            pool.add(payment, Source.Local).map { r =>
              assertEquals(r, Right(child.id))
              None
            }
          case 2 => IO.pure(None)
          case _ => IO.pure(Some(PreparedTxs.Boundary.Slot))
        },
        IO.never
      )
      polled <- polls.get
      live <- pool.snapshot
      ordinary <- snapshots.forSlot(alonzo, 1002, clock)
    yield
      assertEquals(ahead(kept).transactions, Vector.empty)
      assertEquals(ahead(kept).lastTicket, 1L)
      assertEquals(polled, 4, "two chunks ran before the abandonment, then onset was polled")
      assertEquals(
        selected,
        Some(
          EarlierSnapshots.Selection.AtOnset(
            EarlierSnapshots.Anachrony(Mempool.Ticket.of(live.entries(1))),
            ordinary._1,
            ordinary._2
          )
        )
      )
      assertEquals(live.entries.map(_.id), Vector(parent.id, child.id))
  }
