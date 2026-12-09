// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import cats.effect.Sync
import cats.mtl.Raise
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{Block, PosixClock, StorageError}
import xyz.kd5ujc.scarab.node.mempool.{
  Capacity,
  EarlierPoolLedger,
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
        val parts = prefix.map(_.held).collect { case Held.InEarlier(held) => held.read.parts }
        val withheld = dropped.collect {
          case (
                entry,
                why @ (Rejection.EarlierUnjudged(_, _) | Rejection.RulesDefect(_) |
                Rejection.Ledger(_) | Rejection.InputDefect(_))
              ) =>
            entry.id -> why
        }
        parts -> withheld.toMap
      }
    yield selection
