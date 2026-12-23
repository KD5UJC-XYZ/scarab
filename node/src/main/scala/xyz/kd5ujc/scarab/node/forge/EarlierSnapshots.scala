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
import xyz.kd5ujc.scarab.protocol.Era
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
    * and Mempool/PreparedTxs.hs:99-168). None when the selection is discarded: the predecessor
    * changed first, or the backing store no longer holds its generation.
    *
    * A surviving ticket whose admission inserted an output of a later era than the target's
    * abandons the selection ahead of the slot ([[EarlierSnapshots.carryTables]]), an approved
    * Deviation (#1735): W49's projection has no backward step for that output, and forcing the row
    * ends in `error "anachrony"` (consensus d6856cd1 Cardano/Ledger.hs:150-162). Scarab refuses at
    * every carry, the last chunk's included; whether the live W49 worker forces the row is not
    * established. The pinned view is released and the ticket stays in the pool; at slot onset the
    * slot's ordinary selection ([[forSlot]]) is made on the same predecessor instead.
    *
    * `boundary` reports a boundary already reached; `changed` completes once one is reached, at
    * once if one already has, as [[PreparedTxs.collect]] also requires.
    */
  private[forge] def prepare(
      ledger: EarlierPoolLedger[?],
      slot: BigInt,
      clock: PosixClock,
      boundary: F[Option[PreparedTxs.Boundary]],
      changed: F[PreparedTxs.Boundary]
  )(using Async[F], Raise[F, StorageError]): F[Option[EarlierSnapshots.Selection]] =
    type Ahead = Either[EarlierSnapshots.Anachrony, Option[EarlierSnapshots.Selection]]
    store
      .traverse(_.readView)
      .use[Either[StorageError, Ahead]] {
        case Some(Left(error)) => Async[F].pure(Left(error))
        case view =>
          val pinned = view.flatMap(_.toOption)
          if pinned.exists(p => p.stamp < ledger.utxo.flushed || p.stamp > ledger.utxo.stamp) then
            Async[F].pure(Right(Right(None)))
          else
            Handle
              .allow[StorageError] {
                Handle
                  .allow[EarlierSnapshots.Anachrony] {
                    collect(ledger, slot, clock, boundary, changed, pinned).map[Ahead](Right(_))
                  }
                  .rescue(abandoned => Async[F].pure[Ahead](Left(abandoned)))
                  .map(_.asRight[StorageError])
              }
              .rescue(error => Async[F].pure(Left(error)))
      }
      .flatMap(_.fold(_.raise[F, Ahead], Async[F].pure))
      .flatMap {
        case Right(selection) => Async[F].pure(selection)
        case Left(abandoned) =>
          boundary.flatMap(_.fold(changed)(Async[F].pure)).flatMap {
            case PreparedTxs.Boundary.Replaced => Async[F].pure(None)
            case PreparedTxs.Boundary.Slot =>
              forSlot(ledger, slot, clock).map((transactions, withheld) =>
                Some(EarlierSnapshots.Selection.AtOnset(abandoned, transactions, withheld))
              )
          }
      }

  private def collect(
      ledger: EarlierPoolLedger[?],
      slot: BigInt,
      clock: PosixClock,
      boundary: F[Option[PreparedTxs.Boundary]],
      changed: F[PreparedTxs.Boundary],
      pinned: Option[UtxoPinnedReadView[F]]
  )(using
      Async[F],
      Raise[F, StorageError],
      Raise[F, EarlierSnapshots.Anachrony]
  ): F[Option[EarlierSnapshots.Selection]] =
    type Step = ((MempoolState, Map[Mempool.Ticket, Rejection]), Vector[Entry])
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
                  (state.current, next.current).tupled.toOption
                    .traverse { (previous, applied) =>
                      EarlierSnapshots
                        .carryTables(previous.utxo, applied.utxo, accepted, ledger.era)
                        .map(applied.withUtxo)
                    }
                    .map(carried =>
                      (carried.fold(next)(next.withCurrent) -> (withheld ++ rejected)) -> accepted
                    )
                }
              }
              .flatMap(_.fold(_.raise[F, Step], Async[F].pure))
        }
        .map(_.map { done =>
          val (state, withheld) = done.state
          EarlierSnapshots.Selection
            .Prepared(parts(state.entries), withheld, done.lastTicket, done.full)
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
    * cross the chunk boundary; the next chunk reads its own inputs from the same predecessor. An
    * inserted output is carried only into its admission era or a later one, the directions W49
    * translates it (consensus d6856cd1 Cardano/Ledger.hs:150-162); a surviving ticket with an
    * insertion of a later era than `target` is the [[Anachrony]] that abandons the selection.
    * Deletions carry no output and cross into any era.
    */
  def carryTables(
      before: Utxo,
      applied: Utxo,
      accepted: Vector[Entry],
      target: Era
  ): Either[Anachrony, Utxo] =
    accepted
      .find(entry => !entry.held.canProjectTablesTo(target))
      .map(entry => Anachrony(Mempool.Ticket.of(entry)))
      .toLeft {
        val diff = accepted.foldLeft(before.diff) { (changes, entry) =>
          changes ++ entry.held.tableDiff.iterator.map { (key, value) =>
            key -> Utxo.Change(value, before.stamp)
          }
        }
        applied.copy(diff = diff, resident = before.resident)
      }

  /** The first surviving ticket, in FIFO order, whose admission-time output cannot be carried back
    * into the selection's target era.
    */
  final case class Anachrony(ticket: Mempool.Ticket)

  /** What preparation leaves for the slot at onset. */
  enum Selection:
    /** The tickets prepared ahead of the slot. */
    case Prepared(
        transactions: Vector[Block.Transaction],
        withheld: Map[Mempool.Ticket, Rejection],
        lastTicket: Long,
        full: Boolean
    )

    /** The selection ahead of the slot was abandoned at `abandoned`; this is the slot's ordinary
      * selection at onset ([[EarlierSnapshots#forSlot]]).
      */
    case AtOnset(
        abandoned: Anachrony,
        transactions: Vector[Block.Transaction],
        withheld: Map[Bytes, Rejection]
    )
