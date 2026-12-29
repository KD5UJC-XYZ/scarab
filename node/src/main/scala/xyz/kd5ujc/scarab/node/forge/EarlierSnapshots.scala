// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import cats.effect.Sync
import cats.mtl.{Handle, Raise}
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import scala.concurrent.duration.FiniteDuration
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
  MempoolEvents,
  MempoolState,
  Rejection
}
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild}
import xyz.kd5ujc.scarab.storage.{UtxoPinnedReadView, UtxoStore}

/** The transactions a block takes before Conway. The hard-fork mempool translates its tickets into
  * the slot's era and reapplies them in order on the ticked ledger. Then snapshotTake selects the
  * prefix that fits the era's block measure (ouroboros-consensus 82ecba32, NodeKernel.hs:697-707
  * and HardFork/Combinator/Mempool.hs:144-239).
  */
final class EarlierSnapshots[F[_]: Sync](
    pool: Mempool[F],
    store: Option[UtxoStore[F]],
    environment: F[MempoolEnv],
    events: Option[MempoolEvents[F]] = None
):
  /** The transactions of a block of `slot` that was not prepared: under the Leios build those of
    * [[within]] in the short time such a block has ([[SnapshotFor.UnpreparedTimeLimit]]), and the
    * whole pool's where that gives none; under the releases the whole pool's ([[forSlot]]).
    */
  def unprepared(
      build: ReferenceBuild,
      ledger: EarlierPoolLedger[?],
      tip: Option[Bytes],
      slot: BigInt,
      clock: PosixClock
  )(using Raise[F, StorageError]): F[EarlierSnapshots.Selection] = build match
    case ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
      within(ledger, tip, slot, clock, SnapshotFor.UnpreparedTimeLimit)
        .flatMap(_.fold(forSlot(ledger, slot, clock))(Sync[F].pure))
    case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 => forSlot(ledger, slot, clock)

  /** The whole pool reapplied, however long it takes: the releases' snapshot, and the Leios build's
    * where [[within]] gives none.
    */
  def forSlot(
      ledger: EarlierPoolLedger[?],
      slot: BigInt,
      clock: PosixClock
  )(using Raise[F, StorageError]): F[EarlierSnapshots.Selection] =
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
        EarlierSnapshots.Selection(
          parts(prefix),
          Mempool.Ticket.reasons(withholding(dropped))
        )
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

  /** The Leios build's snapshot of `slot`, in steps until none is left, the block is full or `time`
    * is up ([[SnapshotFor]]). Before Conway the endorser block's capacity is zero. None where the
    * store no longer holds the predecessor's generation, or for a surviving ticket whose admission
    * inserted an output of a later era than the target's ([[EarlierSnapshots.carryTables]]).
    *
    * The last is an approved Deviation (#1735): the reference has no backward step for that output,
    * and forcing the row ends in `error "anachrony"` (ouroboros-consensus ee9649b0
    * `Cardano/Ledger.hs:150-162`). Scarab refuses at every carry, the last step's included; whether
    * the live reference forces the row is not established. The ticket stays in the pool, and the
    * slot's block takes the ordinary selection ([[forSlot]]) on the same predecessor.
    *
    * @param tip
    *   The hash of the predecessor.
    * @param perStep
    *   The transactions of a step, another number only in tests.
    */
  private[forge] def within(
      ledger: EarlierPoolLedger[?],
      tip: Option[Bytes],
      slot: BigInt,
      clock: PosixClock,
      time: FiniteDuration,
      perStep: Int = SnapshotFor.TxsPerStep
  )(using Raise[F, StorageError]): F[Option[EarlierSnapshots.Selection]] =
    type Chosen = Option[EarlierSnapshots.Selection]
    store
      .traverse(_.readView)
      .use[Either[StorageError, Chosen]] {
        case Some(Left(error)) => Sync[F].pure(Left(error))
        case view =>
          val pinned = view.flatMap(_.toOption)
          if pinned.exists(p => p.stamp < ledger.utxo.flushed || p.stamp > ledger.utxo.stamp) then
            Sync[F].pure(Right(None))
          else
            Handle
              .allow[StorageError] {
                Handle
                  .allow[EarlierSnapshots.Anachrony] {
                    reapplied(ledger, tip, slot, clock, time, perStep, pinned).map[Chosen](Some(_))
                  }
                  .rescue(_ => Sync[F].pure[Chosen](None))
                  .map(_.asRight[StorageError])
              }
              .rescue(error => Sync[F].pure(Left(error)))
      }
      .flatMap(_.fold(_.raise[F, Chosen], Sync[F].pure))

  private def reapplied(
      ledger: EarlierPoolLedger[?],
      tip: Option[Bytes],
      slot: BigInt,
      clock: PosixClock,
      time: FiniteDuration,
      perStep: Int,
      pinned: Option[UtxoPinnedReadView[F]]
  )(using
      Raise[F, StorageError],
      Raise[F, EarlierSnapshots.Anachrony]
  ): F[EarlierSnapshots.Selection] =
    type State = (MempoolState, Vector[(Entry, Rejection)])
    type Step = (State, Vector[(Entry, Block.Transaction)])
    environment.flatMap { env =>
      val poolEnv = env.copy(clock = Some(_ => clock))
      val capacity = Capacity.Shape.of(ledger.era).project(Capacity.blockUnit(ledger.params))
      val initial: State = MempoolState.empty(Right(ledger), slot, None) -> Vector.empty
      SnapshotFor
        .traced(time, slot, tip, events)(pool.snapshot.flatMap { held =>
          SnapshotFor.revalidateUntilTimeout[F, State, Block.Transaction](
            perStep,
            SnapshotFor.Limits(capacity, EbMeasure.zero, time),
            initial,
            held.entries
          ) { case ((state, withheld), entries) =>
            val inputs = MempoolState.readSet(entries.map(_.held.in))
            state.current
              .traverse(current => readChunk(pinned, current.utxo, inputs).map(current.withUtxo))
              .flatMap { hydrated =>
                Sync[F].blocking {
                  val (next, dropped) = hydrated
                    .fold(_ => state, state.withCurrent)
                    .reapplyTickets(entries, ledger, slot, poolEnv)
                  val accepted = next.entries.drop(state.entries.size)
                  (state.current, next.current).tupled.toOption
                    .traverse { (previous, applied) =>
                      EarlierSnapshots
                        .carryTables(previous.utxo, applied.utxo, accepted, ledger.era)
                        .map(applied.withUtxo)
                    }
                    .map(carried =>
                      (carried
                        .fold(next)(next.withCurrent) -> (withheld ++ withholding(dropped))) ->
                        accepted.collect { case e @ Entry(Held.InEarlier(tx), _, _, _) =>
                          e -> tx.read.parts
                        }
                    )
                }
              }
              .flatMap(_.fold(_.raise[F, Step], Sync[F].pure))
          }
        })
        .map(r =>
          EarlierSnapshots.Selection(
            BlockBuilder.splitAfterSize(r.survivors, capacity)(_.measure)._1.map(_.tx),
            Mempool.Ticket.reasons(r.state._2),
            r.partial
          )
        )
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
    * translates it (consensus ee9649b0 Cardano/Ledger.hs:150-162); a surviving ticket with an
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

  /** The transactions a block takes, and those the rules had no verdict on.
    *
    * @param partial
    *   The time was up before the snapshot was whole or its block full.
    */
  final case class Selection(
      transactions: Vector[Block.Transaction],
      withheld: Map[Mempool.Ticket, Rejection],
      partial: Boolean = false
  )
