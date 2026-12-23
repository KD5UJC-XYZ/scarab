// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import cats.Monad
import cats.effect.{Clock, Sync}
import cats.mtl.Raise
import cats.syntax.all.*
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{StorageError, TxIn, TxOut, Utxo}
import xyz.kd5ujc.scarab.network.LocalTxMonitorServer.TxMeasure
import xyz.kd5ujc.scarab.node.mempool.{
  Capacity,
  EbMeasure,
  Entry,
  InEra,
  MempoolEvent,
  MempoolEvents,
  MempoolState,
  TimeBoundedLoop
}
import xyz.kd5ujc.scarab.storage.{UtxoReadView, UtxoStore}

/** `implGetSnapshotFor` and `revalidateUntilTimeout` as the Leios build's forging eras share them
  * (ouroboros-consensus ee9649b0
  * `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/Query.hs:38-186`): the
  * pool's transactions reapplied in order on the state of the slot, until none is left, the blocks
  * they are for are filled, or the time is up. The snapshot is always reapplied, also at the pool's
  * own tip and slot, which only spares it the reads.
  */
private[node] object SnapshotFor:
  /** `snapshotTxsPerStep`: the transactions reapplied between two readings of the clock, which
    * bound how far a step can overshoot the time limit.
    */
  val TxsPerStep: Int = 100

  /** The time a block without a prepared one spends on its transactions (`unpreparedTimeLimit`,
    * ouroboros-consensus ee9649b0
    * `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel/Forge.hs:752-753`).
    */
  val UnpreparedTimeLimit: FiniteDuration = 100.millis

  /** What a snapshot is taken for: the room of the block and of its endorser block, past which it
    * reapplies nothing more, and the time it may take. A limit that is not positive leaves no time.
    */
  final case class Limits(block: TxMeasure, eb: EbMeasure, time: FiniteDuration)

  object Limits:
    /** A block without a prepared one: it has no endorser block (`forge`, `NodeKernel/Forge.hs`,
      * whose endorser block capacity is `Measure.zero`).
      */
    def unprepared(block: TxMeasure): Limits = Limits(block, EbMeasure.zero, UnpreparedTimeLimit)

  /** A transaction that still applies, with the measure of its admission. A rematch into another
    * era does not measure it again (`tz` of `revalidateTxsFor'`, ouroboros-consensus ee9649b0
    * `Mempool/Impl/Common.hs:487-551`).
    */
  final case class Survivor[A](tx: A, measure: TxMeasure)

  /** The state the survivors leave, the survivors in order, and how the loop ended. */
  final case class Revalidated[S, A](
      state: S,
      survivors: Vector[Survivor[A]],
      steps: Int,
      done: TimeBoundedLoop.Done
  ):
    /** The time was up first (`transactionsPartial`). */
    def partial: Boolean = done == TimeBoundedLoop.Done.TimeoutReached

  /** How much of the two blocks the survivors take, kept as they are added: `filled` cuts all of
    * them again at each step (`splitAfterTxSize`, then the measure of the rest).
    */
  private enum Fill:
    case InBlock(used: TxMeasure)
    case AfterBlock(used: EbMeasure)

    def add(measure: TxMeasure, limits: Limits): Fill = this match
      case InBlock(used) if Capacity.fits(used + measure)(limits.block) => InBlock(used + measure)
      case InBlock(_)       => AfterBlock(EbMeasure.of(measure))
      case AfterBlock(used) => AfterBlock(used + EbMeasure.of(measure))

    /** What follows the block no longer fits the endorser block, so more would not be taken. */
    def filled(limits: Limits): Boolean = this match
      case InBlock(_)       => false
      case AfterBlock(used) => !used.within(limits.eb)

  private final case class Progress[S, A](
      state: S,
      survivors: Vector[Survivor[A]],
      fill: Fill,
      remaining: Vector[Entry]
  )

  /** `revalidateUntilTimeout`: `reapply` continues the state with the next `perStep` transactions,
    * and gives those of them that still apply, each by the entry it is held as.
    */
  def revalidateUntilTimeout[F[_]: Monad: Clock, S, A](
      perStep: Int,
      limits: Limits,
      initial: S,
      entries: Vector[Entry]
  )(reapply: (S, Vector[Entry]) => F[(S, Vector[(Entry, A)])]): F[Revalidated[S, A]] =
    TimeBoundedLoop
      .iterateUntilOrTimeout[F, Progress[S, A]](
        limits.time,
        p => p.remaining.isEmpty || p.fill.filled(limits),
        p =>
          val (now, later) = p.remaining.splitAt(perStep.max(1))
          val admitted = now.iterator.map(e => e.ticket -> e.measure).toMap
          reapply(p.state, now).map { (state, kept) =>
            val survivors =
              kept.map((entry, tx) => Survivor(tx, admitted.getOrElse(entry.ticket, entry.measure)))
            Progress(
              state,
              p.survivors ++ survivors,
              survivors.foldLeft(p.fill)((fill, s) => fill.add(s.measure, limits)),
              later
            )
          }
      )(Progress(initial, Vector.empty, Fill.InBlock(TxMeasure.zero), entries))
      .map(r => Revalidated(r.value.state, r.value.survivors, r.steps, r.done))

  /** `resolveValues`: the outputs `reads` need of `utxo`. `own` is the pool where it is at the tip
    * of the state: its values were read at admission and are not read again, and the outputs of its
    * transactions are not the store's to give. Only its ledger's resident outputs are the tip's:
    * its changes are those of its transactions.
    */
  def resolved[F[_]: Sync](
      store: Option[UtxoReadView[F]],
      utxo: Utxo,
      reads: Vector[InEra],
      own: Option[MempoolState]
  )(using Raise[F, StorageError]): F[Utxo] =
    val keys = MempoolState.readSet(reads)
    own.fold(UtxoStore.complete(store, utxo, keys)) { pool =>
      val values = pool.current.fold(_ => Map.empty[TxIn, TxOut], _.utxo.resident)
      val known = utxo.missing(keys).iterator.flatMap(k => values.get(k).map(k -> _)).toMap
      UtxoStore.complete(store, utxo.withResident(known), keys.filterNot(k => pool.contains(k.id)))
    }

  /** `pool`, if it is at the tip whose hash is `tip`. */
  def own(pool: MempoolState, tip: Option[Bytes]): Option[MempoolState] =
    Option.when(pool.tipHash == tip)(pool)

  /** `snapshot` with its line, `TraceGetSnapshotFor`: its duration is the whole call's, the pool's
    * read included, where the limit bounds only the reapplication.
    */
  def traced[F[_]: Monad: Clock, S, A](
      limit: FiniteDuration,
      slot: BigInt,
      tip: Option[Bytes],
      events: Option[MempoolEvents[F]]
  )(snapshot: F[Revalidated[S, A]]): F[Revalidated[S, A]] =
    for
      start <- Clock[F].monotonic
      result <- snapshot
      end <- Clock[F].monotonic
      _ <- events.traverse_(
        _.emit(
          MempoolEvent.GetSnapshotFor(limit, slot, tip, end - start, result.steps, result.done)
        )
      )
    yield result
