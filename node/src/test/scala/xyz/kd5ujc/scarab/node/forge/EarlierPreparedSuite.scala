// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import cats.effect.{IO, Ref}
import cats.mtl.Raise
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Cbor
import xyz.kd5ujc.scarab.ledger.{Block, PosixClock, StorageError, TestLedger, TxEnvelope, TxIn}
import xyz.kd5ujc.scarab.ledger.era.rules.LedgerMempoolEra
import xyz.kd5ujc.scarab.ledger.rules.NativeRules
import xyz.kd5ujc.scarab.ledger.state.{EraTag, ShelleyBasedEra}
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.node.assertions.Assertions
import xyz.kd5ujc.scarab.node.mempool.*
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild}

class EarlierPreparedSuite extends FailsOnUncaught:
  import TxKit.{ada, alice, bob}

  private given Assertions[IO] = Assertions.noop[IO]
  private given Raise[IO, StorageError] with
    def functor = cats.Functor[IO]
    def raise[E <: StorageError, A](e: E): IO[A] = IO(fail(e.message))

  private val env =
    TxKit.env.copy(globals = TxKit.env.globals.copy(referenceBuild = ReferenceBuild.Leios))
  private val clock = PosixClock.total(env.globals.systemStart, env.geometry)
  private val input = TestLedger.txIn(1)
  private val other = TestLedger.txIn(2)

  private def ledger[E <: EraTag](era: LedgerMempoolEra[E], major: Int, funds: Vector[TxIn])(using
      ShelleyBasedEra[E]
  ): EarlierPoolLedger[E] =
    EarlierPools.ledger(
      era,
      NativeRules.stateIn[E](major, funds.map(_ -> TestLedger.out(alice.address(), 100 * ada)))
    )

  private def spend(in: TxIn, child: Boolean = false): Block.Transaction =
    val (key, target, coin) = if child then (bob, alice, 98 * ada) else (alice, bob, 99 * ada)
    val (raw, _) = TxKit.tx(
      Vector(in),
      Vector(target.address() -> coin),
      ada,
      Vector(key),
      expires = Some(100000)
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
            case _ => IO.pure(Some(PreparedTxs.Boundary.Slot))
          },
          IO.never
        )
        atSlot <- snapshots.forSlot(target, 1002, clock)
      yield
        val done = selected.get
        assertEquals(done.transactions.map(_.id), Vector(parent.id, child.id))
        assertEquals(done.transactions, atSlot._1)
        assertEquals(done.withheld, atSlot._2)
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
        turns.getAndUpdate(_ + 1).map(n => Option.when(n > 0)(PreparedTxs.Boundary.Tip)),
        IO.never
      )
    yield assertEquals(prepared, None)
  }
