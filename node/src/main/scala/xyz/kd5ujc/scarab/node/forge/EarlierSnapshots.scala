// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import cats.effect.{Async, Sync}
import cats.mtl.{Handle, Raise}
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{Block, PosixClock, StorageError, TxIn, Utxo}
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
import xyz.kd5ujc.scarab.storage.{UtxoPinnedReadView, UtxoStore}

/** The transactions a block takes before Conway. The hard-fork mempool translates its tickets into
  * the slot's era and reapplies them in order on the ticked ledger. Then snapshotTake selects the
  * prefix that fits the era's block measure (ouroboros-consensus 82ecba32, NodeKernel.hs:697-707
  * and HardFork/Combinator/Mempool.hs:144-239).
  */
final class EarlierSnapshots[F[_]: Sync](
    pool: Mempool[F],
    store: Option[UtxoStore[F]],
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
    store
      .traverse(_.readView)
      .use {
        case Some(Left(error)) => Async[F].pure(Left(error))
        case view =>
          val pinned = view.flatMap(_.toOption)
          if pinned.exists(p => p.stamp < ledger.utxo.flushed || p.stamp > ledger.utxo.stamp) then
            Async[F].pure(Right(None))
          else
            Handle
              .allow[StorageError] {
                collect(ledger, slot, clock, boundary, changed, pinned)
                  .map(_.asRight[StorageError])
              }
              .rescue(error => Async[F].pure(Left(error)))
      }
      .flatMap(_.fold(_.raise[F, Option[EarlierSnapshots.Prepared]], Async[F].pure))

  private def collect(
      ledger: EarlierPoolLedger[?],
      slot: BigInt,
      clock: PosixClock,
      boundary: F[Option[PreparedTxs.Boundary]],
      changed: F[PreparedTxs.Boundary],
      pinned: Option[UtxoPinnedReadView[F]]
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
              .traverse(current => readChunk(pinned, current.utxo, inputs).map(current.withUtxo))
              .flatMap { hydrated =>
                Async[F].blocking {
                  val (next, dropped) = hydrated
                    .fold(_ => state, state.withCurrent)
                    .reapplyTickets(entries, ledger, slot, poolEnv)
                  val rejected =
                    withholding(dropped).map((entry, reason) => Mempool.Ticket.of(entry) -> reason)
                  val accepted = next.entries.drop(state.entries.size)
                  val carried = for
                    previous <- state.current
                    applied <- next.current
                  yield applied.withUtxo(
                    EarlierSnapshots.carryTables(previous.utxo, applied.utxo, accepted)
                  )
                  val kept = carried.fold(_ => next, next.withCurrent)
                  (kept -> (withheld ++ rejected)) -> accepted
                }
              }
        }
        .map(_.map { done =>
          val (state, withheld) = done.state
          EarlierSnapshots.Prepared(parts(state.entries), withheld, done.lastTicket, done.full)
        })
    }

  /** Read a chunk against the stable backing generation held for this preparation. The rows are
    * temporary; only the selected predecessor's rows and admitted writes survive a chunk.
    */
  private def readChunk(
      pinned: Option[UtxoPinnedReadView[F]],
      utxo: Utxo,
      keys: Iterable[TxIn]
  )(using Raise[F, StorageError]): F[Utxo] =
    val missing = utxo.missing(keys)
    pinned.filter(_ => missing.nonEmpty).traverse(_.read(missing)).flatMap {
      case Some(Left(error)) => error.raise[F, Utxo]
      case Some(Right(rows)) => Sync[F].pure(utxo.withResident(rows))
      case None              => Sync[F].pure(utxo)
    }

private[forge] object EarlierSnapshots:
  /** A reapplication produces the target non-table state. Only surviving admission-time writes
    * cross the chunk boundary; the next chunk reads its own inputs from the same predecessor.
    */
  def carryTables(before: Utxo, applied: Utxo, accepted: Vector[Entry]): Utxo =
    val diff = accepted.foldLeft(before.diff) { (changes, entry) =>
      changes ++ entry.held.tableDiff.iterator.map { (key, value) =>
        key -> Utxo.Change(value, before.stamp)
      }
    }
    applied.copy(diff = diff, resident = before.resident)

  final case class Prepared(
      transactions: Vector[Block.Transaction],
      withheld: Map[Mempool.Ticket, Rejection],
      lastTicket: Long,
      full: Boolean
  )
