// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import cats.effect.{IO, Ref}
import cats.mtl.Raise
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.witness.VerificationError
import xyz.kd5ujc.scarab.ledger.{PosixClock, ProviderDefect, StorageError, Verdicts}
import xyz.kd5ujc.scarab.ledger.LedgerFailure.Unverifiable
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.node.assertions.Assertions
import xyz.kd5ujc.scarab.node.mempool.*
import xyz.kd5ujc.scarab.node.mempool.TxKit.withProtocol
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** What a selection prepared ahead of a Conway slot withholds, the transactions the rules have no
  * verdict on, leaves the pool by admission ticket once the attempt counts
  * ([[PreparedForging.Filled.withdrawal]]): a transaction that left the pool and was admitted again
  * after preparation judged it is another admission, never judged, and keeps its place.
  */
class PreparedWithdrawalSuite extends FailsOnUncaught:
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

  /** A witness verifier with a defect: no verdict on any signature. */
  private val defective: Verdicts = new Verdicts:
    export Verdicts.Direct.{keyHash, opCert, praosVrf, takePrepared, tpraosVrf}
    def witness(vkey: Bytes, signature: Bytes, message: Bytes) =
      Left(
        ProviderDefect.Ed25519(
          VerificationError.ImplementationFailure(IllegalStateException("test verifier"))
        )
      )

  private def offer(pool: Mempool[IO], raw: Bytes, id: Bytes): IO[Unit] =
    pool.add(raw, Source.Local).map(added => assertEquals(added, Right(id)))

  test(
    "a Conway preparation's withheld transactions leave by ticket: one admitted again since stays"
  ) {
    val ledger = TxKit.ledger(2)
    val (first, firstId) = TxKit.pay(1)
    val (second, secondId) = TxKit.pay(2)
    for
      pool <- Mempool.create[IO](Right(ledger), 1000, env, None, MempoolEvents.none)
      _ <- offer(pool, first, firstId) *> offer(pool, second, secondId)
      judged <- pool.snapshot
      turns <- Ref.of[IO, Int](0)
      // the slot's ledger is of another protocol version than the admissions': the Leios build
      // validates each transaction in full again, and the verifier has no verdict on a witness
      prepared <- new PreparedForging[IO](pool, None, IO.pure(env.copy(verdicts = defective)))
        .conway(
          1001,
          ledger.withProtocol(11),
          clock,
          turns.getAndUpdate(_ + 1).map(n => Option.when(n > 0)(PreparedTxs.Boundary.Slot)),
          IO.never
        )
      // before the attempt counts, the first leaves the pool and is admitted again
      _ <- pool.removeTxsEvenIfValid(Set(firstId))
      _ <- offer(pool, first, firstId)
      again <- pool.snapshot
      filled = prepared.fold(fail("no selection at the slot's onset"))(_._2)
      _ <- filled.withdrawal.withdrawFrom(pool)
      after <- pool.snapshot
    yield
      val admitted = judged.entries.map(Mempool.Ticket.of)
      val readmitted = again.entries.filter(_.id == firstId).map(Mempool.Ticket.of)
      filled match
        case PreparedForging.Filled.Ahead(_, _, count, withheld) =>
          assertEquals(count, 0, "no transaction kept")
          assertEquals(withheld.keySet, admitted.toSet, "both admissions withheld by ticket")
          withheld.toVector.foreach {
            case (ticket, Rejection.Ledger(Unverifiable(id, ProviderDefect.Ed25519(_)))) =>
              assertEquals(id, ticket.id, "the verifier's defect is the withheld transaction's")
            case other => fail(s"not withheld for the verifier's defect: $other")
          }
        case other => fail(s"not a selection prepared ahead of the slot: $other")
      assertEquals(readmitted.size, 1, "the first admitted again")
      assert(readmitted.forall(!admitted.contains(_)), "the admission made again has a new ticket")
      assertEquals(
        after.entries.map(Mempool.Ticket.of),
        readmitted,
        "only the admission made since preparation is left"
      )
  }
