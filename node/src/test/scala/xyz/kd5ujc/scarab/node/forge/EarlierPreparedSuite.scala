// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import cats.effect.{IO, Ref}
import cats.mtl.Raise
import xyz.kd5ujc.scarab.codec.Cbor
import xyz.kd5ujc.scarab.ledger.{Block, PosixClock, StorageError, TestLedger, TxEnvelope, TxIn}
import xyz.kd5ujc.scarab.ledger.era.rules.LedgerMempoolEra
import xyz.kd5ujc.scarab.ledger.rules.NativeRules
import xyz.kd5ujc.scarab.ledger.state.{EraTag, ShelleyBasedEra}
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.node.assertions.Assertions
import xyz.kd5ujc.scarab.node.mempool.*
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild}

class EarlierPreparedSuite extends FailsOnUncaught with munit.ScalaCheckSuite:
  import TxKit.{ada, alice, bob}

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

  private def ahead(
      selection: Option[EarlierSnapshots.Selection]
  ): EarlierSnapshots.Selection.Prepared =
    selection match
      case Some(prepared: EarlierSnapshots.Selection.Prepared) => prepared
      case other => fail(s"expected the selection prepared ahead of the slot, got $other")
  private val input = TestLedger.txIn(1)
  private val other = TestLedger.txIn(2)

  private def ledger[E <: EraTag](era: LedgerMempoolEra[E], major: Int, funds: Vector[TxIn])(using
      ShelleyBasedEra[E]
  ): EarlierPoolLedger[E] =
    EarlierPools.ledger(
      era,
      NativeRules.stateIn[E](major, funds.map(_ -> TestLedger.out(alice.address(), 100 * ada)))
    )

  private def spend(in: TxIn, child: Boolean = false, expires: BigInt = 100000): Block.Transaction =
    val (key, target, coin) = if child then (bob, alice, 98 * ada) else (alice, bob, 99 * ada)
    val (raw, _) = TxKit.tx(
      Vector(in),
      Vector(target.address() -> coin),
      ada,
      Vector(key),
      expires = Some(expires)
    )
    TxEnvelope.parts(Cbor.decode(raw).toOption.get, Era.Conway).toOption.get

  private val parent = spend(input)
  private val missing = spend(other)
  private val child = spend(TxIn(parent.id, 0), child = true)
  private def offer(pool: Mempool[IO], tx: Block.Transaction): IO[Unit] =
    pool
      .add(EraInjection.envelope(tx, Era.Shelley), Source.Local)
      .map(r => assertEquals(r, Right(tx.id)))

  private val shelley = ledger(LedgerMempoolEra.SShelley, 2, Vector(input, other))
  private val targets: Vector[EarlierPoolLedger[?]] = Vector(
    ledger(LedgerMempoolEra.SShelley, 2, Vector(input)),
    ledger(LedgerMempoolEra.SAllegra, 3, Vector(input)),
    ledger(LedgerMempoolEra.SMary, 4, Vector(input)),
    ledger(LedgerMempoolEra.SAlonzo, 5, Vector(input)),
    ledger(LedgerMempoolEra.SBabbage, 7, Vector(input))
  )

  targets.foreach { target =>
    test(
      s"${target.era}: prepare on the selected predecessor, advance past a rejection and preserve a later ticket's dependency"
    ) {
      for
        pool <- Mempool.create[IO](Right(shelley), 1000, env, None, MempoolEvents.none)
        _ <- offer(pool, parent) *> offer(pool, missing)
        turns <- Ref.of[IO, Int](0)
        snapshots = new EarlierSnapshots(pool, None, IO.pure(env))
        selected <- snapshots.prepare(
          target,
          1002,
          clock,
          turns.getAndUpdate(_ + 1).flatMap {
            case 0 => IO.pure(None)
            case 1 => offer(pool, child).as(None)
            case 2 => IO.pure(None)
            case _ => IO.pure(Some(PreparedTxs.Boundary.Slot))
          },
          IO.never
        )
        atSlot <- snapshots.forSlot(target, 1002, clock)
      yield
        val done = ahead(selected)
        assertEquals(done.transactions.map(_.id), Vector(parent.id, child.id))
        assertEquals(done.transactions, atSlot._1)
        assertEquals(done.withheld, Map.empty[Mempool.Ticket, Rejection])
        assertEquals(done.withheld.map((t, r) => t.id -> r), atSlot._2)
        assertEquals(done.lastTicket, 3L)
        assertEquals(done.full, false)
    }
  }

  test("a changed predecessor drops every previously prepared ticket") {
    for
      pool <- Mempool.create[IO](Right(shelley), 1000, env, None, MempoolEvents.none)
      _ <- offer(pool, parent)
      turns <- Ref.of[IO, Int](0)
      snapshots = new EarlierSnapshots(pool, None, IO.pure(env))
      prepared <- snapshots.prepare(
        shelley,
        1002,
        clock,
        turns.getAndUpdate(_ + 1).map(n => Option.when(n > 0)(PreparedTxs.Boundary.Replaced)),
        IO.never
      )
    yield assertEquals(prepared, None)
  }

  test("a ticket admitted after the sampled open boundary cannot enter a new chunk at slot onset") {
    for
      pool <- Mempool.create[IO](Right(shelley), 1000, env, None, MempoolEvents.none)
      onset <- Ref.of[IO, Boolean](false)
      snapshots = new EarlierSnapshots(pool, None, IO.pure(env))
      ready <- snapshots.prepare(
        shelley,
        1002,
        clock,
        onset.get.flatMap {
          case true  => IO.pure(Some(PreparedTxs.Boundary.Slot))
          case false => onset.set(true) *> offer(pool, parent).as(None)
        },
        IO.pure(PreparedTxs.Boundary.Slot)
      )
      live <- pool.snapshot
    yield
      assertEquals(live.entries.map(_.id), Vector(parent.id))
      assertEquals(ahead(ready).transactions, Vector.empty)
      assertEquals(ahead(ready).lastTicket, 0L)
  }

  test(
    "a chunk acquired before onset finishes, and its trailing refused ticket advances the cursor"
  ) {
    for
      pool <- Mempool.create[IO](Right(shelley), 1000, env, None, MempoolEvents.none)
      _ <- offer(pool, parent) *> offer(pool, missing)
      source <- pool.snapshot
      onset <- Ref.of[IO, Boolean](false)
      result <- PreparedTxs.collect(
        PreparedTxs(Vector.empty[Long], source.used, EbMeasure.zero),
        pool,
        onset.get.map(on => Option.when(on)(PreparedTxs.Boundary.Slot)),
        IO.never
      ) { (done, chunk) =>
        val kept = chunk.take(1)
        onset.set(true).as((done ++ kept.map(_.ticket)) -> kept)
      }
    yield
      assertEquals(result.get.state, Vector(1L))
      assertEquals(result.get.lastTicket, 2L)
  }

  property(
    "chunk boundaries and gaps in the ticket sequence preserve a capacity-limited prefix after refusals"
  ) {
    org.scalacheck.Prop.forAll {
      (admitted: List[Boolean], accepted: List[Boolean], width: Byte, size: Byte) =>
        val source = MempoolState
          .empty(Right(shelley), 1000, None)
          .add(EraInjection.envelope(parent, Era.Shelley), env, Source.Local)
          .toOption
          .get
          ._2
        val count = math.abs(size.toInt) % 12
        val capacity = Vector
          .fill(count)(source.measure)
          .foldLeft(xyz.kd5ujc.scarab.network.LocalTxMonitorServer.TxMeasure.zero)(_ + _)
        val entries = admitted
          .zip(accepted)
          .zipWithIndex
          .collect { case ((true, kept), i) =>
            source.copy(ticket = i.toLong + 1L) -> kept
          }
          .toVector
        val raw = entries.map(_._1)
        val eligible = entries.collect { case (e, true) => e.ticket }.toSet
        val initial = PreparedTxs(Vector.empty[Long], capacity, EbMeasure.zero)
        val chunkSize = 1 + math.abs(width.toInt) % 8
        val result = Iterator
          .iterate(initial) { pt =>
            pt.extend[cats.Id](raw.dropWhile(_.ticket <= pt.lastTicket).take(chunkSize)) {
              (done, batch) =>
                val kept = batch.filter(e => eligible(e.ticket))
                (done ++ kept.map(_.ticket)) -> kept
            }
          }
          .dropWhile(p => !p.full && raw.lastOption.exists(_.ticket > p.lastTicket))
          .next()
        assertEquals(result.state, raw.filter(e => eligible(e.ticket)).take(count).map(_.ticket))
    }
  }

  test(
    "withdrawal of a refused prepared ticket preserves a new admission of its body and its dependent"
  ) {
    for
      pool <- Mempool.create[IO](Right(shelley), 1000, env, None, MempoolEvents.none)
      _ <- offer(pool, parent)
      initial <- pool.snapshot
      old = Mempool.Ticket.of(initial.entries.head)
      _ <- pool.removeTxsEvenIfValid(Set(parent.id))
      _ <- offer(pool, parent) *> offer(pool, child)
      _ <- pool.withdrawTickets(
        Map(old -> Rejection.RulesDefect(new IllegalStateException("test verifier")))
      )
      live <- pool.snapshot
      current = Mempool.Ticket.of(live.entries.head)
      _ <- pool.withdrawTickets(
        Map(current -> Rejection.RulesDefect(new IllegalStateException("test verifier")))
      )
      after <- pool.snapshot
    yield
      assertEquals(live.entries.map(_.id), Vector(parent.id, child.id))
      assertNotEquals(old.number, current.number)
      assertEquals(after.entries, Vector.empty)
  }

  test(
    "a target-era reapplication with a different measure still consumes its admission ticket's budget"
  ) {
    val pool = MempoolState.empty(Right(shelley), 1000, None)
    val tx = pool.add(EraInjection.envelope(parent, Era.Shelley), env, Source.Local).toOption.get._2
    val entries = Vector(tx.copy(ticket = 1L), tx.copy(ticket = 2L), tx.copy(ticket = 3L))
    val initial = PreparedTxs(Vector.empty[Long], tx.measure + tx.measure, EbMeasure.zero)
    def rematched(done: Vector[Long], batch: Vector[Entry]) =
      (done ++ batch.map(_.ticket)) -> batch.map(_.copy(refScriptBytes = 1L))
    val first = initial.extend[cats.Id](entries.take(1))(rematched)
    val second = first.extend[cats.Id](entries)(rematched)
    val full = second.extend[cats.Id](entries)(rematched)
    assertEquals(full.state, Vector(1L, 2L))
    assertEquals(full.lastTicket, 2L)
    assert(full.full)
  }

  test("a pool replacement during the boundary observation retries acquisition before reapplying") {
    for
      pool <- Mempool.create[IO](Right(shelley), 1000, env, None, MempoolEvents.none)
      _ <- offer(pool, parent)
      polls <- Ref.of[IO, Int](0)
      snapshots = new EarlierSnapshots(pool, None, IO.pure(env))
      ready <- snapshots.prepare(
        shelley,
        1002,
        clock,
        polls.getAndUpdate(_ + 1).flatMap {
          case 0 => pool.removeTxsEvenIfValid(Set(parent.id)).as(None)
          case _ => IO.pure(Some(PreparedTxs.Boundary.Slot))
        },
        IO.never
      )
    yield
      assertEquals(ahead(ready).transactions, Vector.empty)
      assertEquals(ahead(ready).lastTicket, 0L)
  }

  test(
    "preparation reapplies the admission at the forging slot under its target era's expiry rule"
  ) {
    val expiry = BigInt(1002)
    val payment = spend(input, expires = expiry)
    for
      pool <- Mempool.create[IO](Right(shelley), 1000, env, None, MempoolEvents.none)
      _ <- offer(pool, payment)
      snapshots = new EarlierSnapshots(pool, None, IO.pure(env))
      prepareAt = (at: EarlierPoolLedger[?], slot: BigInt) =>
        Ref
          .of[IO, Boolean](false)
          .flatMap(polls =>
            snapshots
              .prepare(
                at,
                slot,
                clock,
                polls.getAndSet(true).map(ended => Option.when(ended)(PreparedTxs.Boundary.Slot)),
                IO.never
              )
              .map(ahead(_).transactions.map(_.id))
          )
      lastShelley <- prepareAt(shelley, expiry)
      pastShelley <- prepareAt(shelley, expiry + 1)
      allegra = ledger(LedgerMempoolEra.SAllegra, 3, Vector(input))
      lastAllegra <- prepareAt(allegra, expiry - 1)
      pastAllegra <- prepareAt(allegra, expiry)
    yield
      assertEquals(lastShelley, Vector(payment.id))
      assertEquals(pastShelley, Vector.empty)
      assertEquals(lastAllegra, Vector(payment.id))
      assertEquals(pastAllegra, Vector.empty)
  }
