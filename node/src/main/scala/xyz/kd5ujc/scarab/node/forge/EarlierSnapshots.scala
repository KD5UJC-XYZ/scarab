// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import cats.effect.{Async, Sync}
import cats.mtl.Raise
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{Block, PosixClock, StorageError}
import xyz.kd5ujc.scarab.node.mempool.{
  Capacity,
  EarlierPoolLedger,
  EbMeasure,
  Entry,
  Held,
  Mempool,
  MempoolEnv,
  MempoolState,
  Rejection
}
import xyz.kd5ujc.scarab.storage.{UtxoReadView, UtxoStore}

/** The transactions a block takes before Conway. The hard-fork mempool translates its tickets into
  * the slot's era and reapplies them in order on the ticked ledger. Then snapshotTake selects the
  * prefix that fits the era's block measure (ouroboros-consensus 82ecba32, NodeKernel.hs:697-707
  * and HardFork/Combinator/Mempool.hs:144-239).
  */
final class EarlierSnapshots[F[_]: Sync](
    pool: Mempool[F],
    store: Option[UtxoReadView[F]],
    environment: F[MempoolEnv]
):
  def forSlot(
      ledger: EarlierPoolLedger[?],
      slot: BigInt,
      clock: PosixClock
  )(using Raise[F, StorageError]): F[(Vector[Block.Transaction], Map[Bytes, Rejection])] =
    for
      snapshot <- pool.snapshot
      env <- environment
      inputs = MempoolState.readSet(snapshot.entries.map(_.held.in))
      utxo <- UtxoStore.complete(store, ledger.utxo, inputs)
      selection <- Sync[F].blocking {
        val (kept, dropped) =
          snapshot.snapshotAt(ledger.withUtxo(utxo), slot, env.copy(clock = Some(_ => clock)))
        val capacity = Capacity.Shape.of(ledger.era).project(Capacity.blockUnit(ledger.params))
        val (prefix, _, _) = BlockBuilder.splitAfterSize(kept.entries, capacity)(_.measure)
        parts(prefix) -> withholding(dropped).map((entry, reason) => entry.id -> reason).toMap
      }
    yield selection

  private def parts(entries: Vector[Entry]): Vector[Block.Transaction] =
    entries.collect { case Entry(Held.InEarlier(held), _, _, _) => held.read.parts }

  private def withholding(dropped: Vector[(Entry, Rejection)]): Vector[(Entry, Rejection)] =
    dropped.collect {
      case (
            entry,
            why @ (Rejection.EarlierUnjudged(_, _) | Rejection.RulesDefect(_) |
            Rejection.Ledger(_) | Rejection.InputDefect(_))
          ) =>
        entry -> why
    }

  /** Before Conway the EB capacity is zero. The block keeps the fitting tickets in order, reapplied
    * on the selected predecessor and target slot (consensus d6856cd1 NodeKernel/Forge.hs:401-453
    * and Mempool/PreparedTxs.hs:99-168).
    */
  private[forge] def prepare(
      ledger: EarlierPoolLedger[?],
      slot: BigInt,
      clock: PosixClock,
      boundary: F[Option[PreparedTxs.Boundary]],
      changed: F[PreparedTxs.Boundary]
  )(using Async[F], Raise[F, StorageError]): F[Option[EarlierSnapshots.Prepared]] =
    environment.flatMap { env =>
      val poolEnv = env.copy(clock = Some(_ => clock))
      val capacity = Capacity.Shape.of(ledger.era).project(Capacity.blockUnit(ledger.params))
      val initial =
        MempoolState.empty(Right(ledger), slot, None) -> Map.empty[Mempool.Ticket, Rejection]
      PreparedTxs
        .collect(PreparedTxs(initial, capacity, EbMeasure.zero), pool, boundary, changed) {
          case ((state, withheld), entries) =>
            val inputs = MempoolState.readSet(entries.map(_.held.in))
            state.current
              .traverse(current =>
                UtxoStore.complete(store, current.utxo, inputs).map(current.withUtxo)
              )
              .flatMap { hydrated =>
                Async[F].blocking {
                  val (next, dropped) = hydrated
                    .fold(_ => state, state.withCurrent)
                    .reapplyTickets(entries, ledger, slot, poolEnv)
                  val rejected =
                    withholding(dropped).map((entry, reason) => Mempool.Ticket.of(entry) -> reason)
                  (next -> (withheld ++ rejected)) -> next.entries.drop(state.entries.size)
                }
              }
        }
        .map(_.map { done =>
          val (state, withheld) = done.state
          EarlierSnapshots.Prepared(parts(state.entries), withheld, done.lastTicket, done.full)
        })
    }

private[forge] object EarlierSnapshots:
  final case class Prepared(
      transactions: Vector[Block.Transaction],
      withheld: Map[Mempool.Ticket, Rejection],
      lastTicket: Long,
      full: Boolean
  )
