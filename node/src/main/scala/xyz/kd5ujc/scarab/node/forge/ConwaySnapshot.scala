// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import cats.Applicative
import cats.effect.Sync
import cats.mtl.Raise
import cats.syntax.all.*
import scala.concurrent.duration.FiniteDuration
import xyz.kd5ujc.scarab.ledger.{PosixClock, StorageError}
import xyz.kd5ujc.scarab.network.LocalTxMonitorServer.TxMeasure
import xyz.kd5ujc.scarab.node.mempool.{
  ConwayAdmitted,
  ConwayPoolEnv,
  ConwayPoolLedger,
  ConwayRevalidation,
  EbMeasure,
  Entry,
  Mempool,
  MempoolEnv,
  MempoolEvents,
  MempoolState,
  Rejection
}
import xyz.kd5ujc.scarab.protocol.{ChainSync, ReferenceBuild}
import xyz.kd5ujc.scarab.storage.UtxoReadView

/** A transaction of a Conway forging snapshot: held by the pool as validated (`Validated (GenTx
  * (ShelleyBlock proto ConwayEra))`, [[ConwayAdmitted]]), applied again on the ledger of the slot
  * being forged, and the measure it was admitted with, which the pool keeps through revalidation as
  * the reference keeps a ticket's (`TxTicket`, ouroboros-consensus 82ecba32
  * `Mempool/Impl/Common.hs:459-484`). The block takes the transaction as it was validated
  * (`extractTx`, `Shelley/Ledger/Forge.hs:85-92`), its parts as they were received with the flag of
  * its verdict ([[BlockBuilder.piece]]).
  */
final case class ConwayHeld(admitted: ConwayAdmitted, measure: TxMeasure)

/** `getSnapshotFor` of the pool under Conway (`implGetSnapshotFor`, as the forge loop takes it; the
  * Leios build's is [[SnapshotFor]], the releases' ouroboros-consensus 82ecba32
  * `Mempool/Query.hs:14-55`, `NodeKernel.hs:697-707`): the held transactions, oldest first, that
  * still apply on the ticked ledger of the slot, each with its measure, and the held ones the rules
  * have no verdict on, by ticket with the reason, which the forger withdraws from the pool. Only a
  * snapshot is cut into a block ([[BlockBuilder.take]]), so a block is built only of transactions
  * revalidated on the state it is forged on. The constructor is the pool's: the snapshot is made
  * where the transactions were revalidated.
  *
  * @param partial
  *   The time was up before the snapshot was whole or its block full.
  */
final case class ConwaySnapshot private[node] (
    held: Vector[ConwayHeld],
    withheld: Map[Mempool.Ticket, Rejection],
    partial: Boolean = false
)

object ConwaySnapshot:
  /** A snapshot that holds no transaction. */
  val empty: ConwaySnapshot = ConwaySnapshot(Vector.empty, Map.empty)

/** Where the forger takes its Conway snapshot from: the pool's `getSnapshotFor` of the slot, on the
  * ledger state ticked into it, whose tip `tip` is the block's parent (`getTipHash ticked`), with
  * the clock of a transaction in a block of that slot, the era history of the chain the block is
  * forged on ([[ConwayPoolEnv.of]]). It takes at most `time`, on the Leios build.
  */
trait ConwaySnapshots[F[_]]:
  def forSlot(
      ticked: ConwayPoolLedger,
      tip: ChainSync.Point,
      slot: BigInt,
      clock: PosixClock,
      time: FiniteDuration
  )(using Raise[F, StorageError]): F[ConwaySnapshot]

object ConwaySnapshots:
  /** A source of empty snapshots, for forgers of tests that take no transactions. */
  def unadmitted[F[_]: Applicative]: ConwaySnapshots[F] = new ConwaySnapshots[F]:
    def forSlot(
        ticked: ConwayPoolLedger,
        tip: ChainSync.Point,
        slot: BigInt,
        clock: PosixClock,
        time: FiniteDuration
    )(using Raise[F, StorageError]) = Applicative[F].pure(ConwaySnapshot.empty)

  /** The node's: the snapshot of `mempool` 's tickets on the Conway ledger `ticked`, the stored
    * outputs their rules read fetched from `utxoStore` first, as the reference reads them from the
    * forker of the unticked state (`roforkerReadTables`, `NodeKernel.hs:697-703` at
    * ouroboros-consensus 82ecba32), revalidated at `slot` in the environment `environment` gives,
    * with `clock` ([[MempoolState.conwayRevalidated]]). The Leios build ends once the time is up or
    * the block is full ([[SnapshotFor]]); a Conway block has no endorser block, its capacity being
    * zero (`ebCapacityTxMeasure`, ouroboros-consensus ee9649b0 `Shelley/Ledger/Mempool.hs:976`).
    * The releases reapply the whole pool, whatever the time.
    */
  def ofPool[F[_]: Sync](
      mempool: Mempool[F],
      utxoStore: Option[UtxoReadView[F]],
      environment: F[MempoolEnv],
      events: Option[MempoolEvents[F]] = None
  ): ConwaySnapshots[F] = new ConwaySnapshots[F]:
    def forSlot(
        ticked: ConwayPoolLedger,
        tip: ChainSync.Point,
        slot: BigInt,
        clock: PosixClock,
        time: FiniteDuration
    )(using Raise[F, StorageError]) =
      environment.flatMap { env =>
        val poolEnv = ConwayPoolEnv.of(env, slot, clock)
        def reapplied(
            done: ConwayRevalidation,
            entries: Vector[Entry],
            own: Option[MempoolState]
        ): F[ConwayRevalidation] =
          SnapshotFor
            .resolved(utxoStore, done.ledger.utxo, entries.map(_.held.in), own)
            .flatMap(utxo =>
              Sync[F].blocking(
                MempoolState.conwayRevalidated(
                  entries,
                  done.copy(ledger = done.ledger.withUtxo(utxo)),
                  poolEnv
                )
              )
            )
        env.globals.referenceBuild match
          case ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
            val hash = tip match
              case ChainSync.Point.Origin      => None
              case ChainSync.Point.Block(_, h) => Some(h)
            val capacity = BlockBuilder.Limits.of(ticked.params).capacity
            SnapshotFor
              .traced(time, slot, hash, events)(mempool.snapshot.flatMap { pool =>
                val own = SnapshotFor.own(pool, hash)
                SnapshotFor.revalidateUntilTimeout(
                  SnapshotFor.TxsPerStep,
                  SnapshotFor.Limits(capacity, EbMeasure.zero, time),
                  ConwayRevalidation(ticked),
                  pool.entries
                )((done, step) =>
                  reapplied(done, step, own).map(next => next -> next.kept.drop(done.kept.size))
                )
              })
              .map(r =>
                ConwaySnapshot(
                  r.survivors.map(s => ConwayHeld(s.tx, s.measure)),
                  Mempool.Ticket.reasons(r.state.withheld),
                  r.partial
                )
              )
          case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 =>
            mempool.snapshot
              .flatMap(pool => reapplied(ConwayRevalidation(ticked), pool.entries, None))
              .map(done =>
                ConwaySnapshot(
                  done.kept.map((entry, admitted) => ConwayHeld(admitted, entry.measure)),
                  Mempool.Ticket.reasons(done.withheld)
                )
              )
      }
