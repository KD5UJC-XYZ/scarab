// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import cats.effect.{IO, Ref}
import cats.mtl.Raise
import cats.syntax.all.*
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.Cbor
import xyz.kd5ujc.scarab.ledger.{Block, PosixClock, StorageError, TestLedger, TxEnvelope, TxIn}
import xyz.kd5ujc.scarab.ledger.era.rules.LedgerMempoolEra
import xyz.kd5ujc.scarab.ledger.rules.NativeRules
import xyz.kd5ujc.scarab.ledger.state.{EraTag, Shelley, ShelleyBasedEra}
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.node.assertions.Assertions
import xyz.kd5ujc.scarab.node.mempool.*
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild}
import xyz.kd5ujc.scarab.storage.MemoryUtxoStore

class EarlierPreparedSuite extends FailsOnUncaught:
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

  /** The snapshot of `slot` on `at`, taken with all the time it needs, `perStep` tickets a step. */
  private def within(
      snapshots: EarlierSnapshots[IO],
      at: EarlierPoolLedger[?],
      slot: BigInt,
      perStep: Int = SnapshotFor.TxsPerStep,
      time: FiniteDuration = 1.hour
  ): IO[EarlierSnapshots.Selection] =
    snapshots
      .within(at, None, slot, clock, time, perStep)
      .map(_.getOrElse(fail("no snapshot of the slot")))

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

  private val past = Duration.Zero - 1.second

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
      s"${target.era}: the snapshot on the selected predecessor passes a refusal and keeps a later step's dependency"
    ) {
      for
        pool <- Mempool.create[IO](Right(shelley), 1000, env, None, MempoolEvents.none)
        _ <- offer(pool, parent) *> offer(pool, missing) *> offer(pool, child)
        snapshots = new EarlierSnapshots(pool, None, IO.pure(env))
        together <- within(snapshots, target, 1002)
        each <- within(snapshots, target, 1002, perStep = 1)
        whole <- snapshots.forSlot(target, 1002, clock)
      yield
        assertEquals(together.transactions.map(_.id), Vector(parent.id, child.id))
        assertEquals(together.withheld, Map.empty[Mempool.Ticket, Rejection])
        assertEquals(together, whole)
        assertEquals(each, whole)
    }
  }

  test("a snapshot without time for a step is partial and holds nothing, and its line says so") {
    for
      lines <- Ref.of[IO, Vector[MempoolEvent]](Vector.empty)
      pool <- Mempool.create[IO](Right(shelley), 1000, env, None, MempoolEvents.none)
      _ <- offer(pool, parent)
      snapshots = new EarlierSnapshots(
        pool,
        None,
        IO.pure(env),
        Some(e => lines.update(_ :+ e))
      )
      passed <- List(Duration.Zero, past).traverse(t => within(snapshots, shelley, 1002, time = t))
      ended <- lines.get
    yield
      assertEquals(
        passed.distinct,
        List(EarlierSnapshots.Selection(Vector.empty, Map.empty, partial = true))
      )
      assertEquals(
        ended.collect { case MempoolEvent.GetSnapshotFor(limit, slot, _, _, steps, done) =>
          (limit, slot, steps, done)
        },
        Vector[(FiniteDuration, BigInt, Int, TimeBoundedLoop.Done)](
          (Duration.Zero, 1002, 0, TimeBoundedLoop.Done.TimeoutReached),
          (past, 1002, 0, TimeBoundedLoop.Done.TimeoutReached)
        )
      )
  }

  // `unpreparedTimeLimit`, ouroboros-consensus ee9649b0 `NodeKernel/Forge.hs:752-753`; the
  // releases reapply the whole pool (82ecba32 `Mempool/Query.hs:14-55`)
  targets.foreach { target =>
    test(s"${target.era}: an unprepared block has 0.1 s under the Leios build, no limit in 11.x") {
      ReferenceBuild.values.toList.traverse_ { build =>
        val profile = env.copy(globals = env.globals.copy(referenceBuild = build))
        for
          lines <- Ref.of[IO, Vector[MempoolEvent]](Vector.empty)
          pool <- Mempool.create[IO](Right(shelley), 1000, profile, None, MempoolEvents.none)
          _ <- offer(pool, parent) *> offer(pool, child)
          snapshots = new EarlierSnapshots(
            pool,
            None,
            IO.pure(profile),
            Some(e => lines.update(_ :+ e))
          )
          whole <- snapshots.forSlot(target, 1002, clock)
          silent <- lines.get
          block <- snapshots.unprepared(build, target, None, 1002, clock)
          limits <- lines.get.map(_.collect { case e: MempoolEvent.GetSnapshotFor => e.limit })
        yield
          assertEquals(silent, Vector.empty)
          assertEquals(whole.transactions.map(_.id), Vector(parent.id, child.id))
          build match
            case ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
              assertEquals(limits, Vector(100.millis))
            case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 =>
              assertEquals(limits, Vector.empty)
              assertEquals(block, whole)
      }
    }
  }

  test(
    "a snapshot takes what fits the block and ends once it is full: there is no endorser block"
  ) {
    val inputs = Vector.range(1, 4).map(TestLedger.txIn)
    val payments = inputs.map(spend(_))
    val roomy = ledger(LedgerMempoolEra.SShelley, 2, inputs)
    for
      lines <- Ref.of[IO, Vector[MempoolEvent]](Vector.empty)
      pool <- Mempool.create[IO](Right(roomy), 1000, env, None, MempoolEvents.none)
      _ <- payments.traverse_(offer(pool, _))
      one <- pool.snapshot.map(_.entries.head.measure.bytes)
      full = EarlierPools.ledger(
        LedgerMempoolEra.SShelley,
        NativeRules.stateUnder[Shelley](
          TestLedger.params(2).copy(maxBlockBodySize = Capacity.FixedBlockBodyOverhead + one),
          inputs.map(_ -> TestLedger.out(alice.address(), 100 * ada))
        )
      )
      snapshots = new EarlierSnapshots(
        pool,
        None,
        IO.pure(env),
        Some(e => lines.update(_ :+ e))
      )
      each <- within(snapshots, full, 1002, perStep = 1)
      together <- within(snapshots, full, 1002)
      whole <- snapshots.forSlot(full, 1002, clock)
      steps <- lines.get.map(_.collect { case e: MempoolEvent.GetSnapshotFor => e.steps })
    yield
      assertEquals(each.transactions.map(_.id), payments.take(1).map(_.id))
      assertEquals(each.partial, false)
      assertEquals(together, each)
      assertEquals(whole, each)
      // the second does not fit, and nothing takes it, so the third is not reapplied
      assertEquals(steps, Vector(2, 1))
  }

  test(
    "a store past the predecessor gives no snapshot, and the unprepared block the whole pool's"
  ) {
    val out = TestLedger.out(alice.address(), 100 * ada)
    for
      lines <- Ref.of[IO, Vector[MempoolEvent]](Vector.empty)
      backing <- MemoryUtxoStore[IO]
      _ <- backing.write(Vector(input -> Some(out)), shelley.utxo.stamp + 1)
      pool <- Mempool.create[IO](Right(shelley), 1000, env, None, MempoolEvents.none)
      _ <- offer(pool, parent)
      snapshots = new EarlierSnapshots(
        pool,
        Some(backing),
        IO.pure(env),
        Some(e => lines.update(_ :+ e))
      )
      none <- snapshots.within(shelley, None, 1002, clock, 1.hour)
      block <- snapshots.unprepared(ReferenceBuild.Leios, shelley, None, 1002, clock)
      whole <- snapshots.forSlot(shelley, 1002, clock)
      said <- lines.get
    yield
      assertEquals(none, None)
      assertEquals(block, whole)
      assertEquals(block.transactions.map(_.id), Vector(parent.id))
      assertEquals(said, Vector.empty)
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
    "preparation reapplies the admission at the forging slot under its target era's expiry rule"
  ) {
    val expiry = BigInt(1002)
    val payment = spend(input, expires = expiry)
    for
      pool <- Mempool.create[IO](Right(shelley), 1000, env, None, MempoolEvents.none)
      _ <- offer(pool, payment)
      snapshots = new EarlierSnapshots(pool, None, IO.pure(env))
      prepareAt = (at: EarlierPoolLedger[?], slot: BigInt) =>
        within(snapshots, at, slot).map(_.transactions.map(_.id))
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
