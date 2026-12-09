// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import cats.effect.Sync
import cats.mtl.Raise
import cats.syntax.all.*
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{StorageError, Utxo}
import xyz.kd5ujc.scarab.node.mempool.{
  Entry,
  InEra,
  MempoolEvent,
  MempoolEvents,
  MempoolState,
  MempoolTimeouts,
  PoolLedger,
  TimeBoundedLoop
}
import xyz.kd5ujc.scarab.storage.{UtxoReadView, UtxoStore}

/** `implGetSnapshotFor` and `revalidateUntilTimeout` shared by the Leios build's forging eras
  * (ouroboros-consensus d6856cd1, `Mempool/Query.hs:38-177`).
  */
private[node] object ForgingSnapshot:
  /** `snapshotTxsPerStep` (`Mempool/Query.hs:123-124`, ouroboros-consensus d6856cd1): the
    * transactions reapplied in each step between two readings of the clock, which bound how far a
    * step can overshoot the time limit.
    */
  val snapshotTxsPerStep: Int = 100

  /** `snapshotTimeLimitDefault` (`Mempool/Query.hs:128-129`, ouroboros-consensus d6856cd1): the
    * floor of the time limit.
    */
  val snapshotTimeLimitDefault: FiniteDuration = 100.millis

  /** `snapshotTimeLimit` (`Mempool/Query.hs:105-107`, ouroboros-consensus d6856cd1): the floor, or
    * a tenth of the pool's capacity of time when the mempool has its timeouts, which the node
    * always passes (cardano-node 2d43d1c5 `cardano-node/src/Cardano/Node/Run.hs:413-416`),
    * whichever is longer.
    */
  def snapshotTimeLimit(timeouts: Option[MempoolTimeouts]): FiniteDuration =
    timeouts.fold(snapshotTimeLimitDefault)(t =>
      (t.capacity.dividedBy(10).toPicoseconds / 1000)
        .max(BigInt(snapshotTimeLimitDefault.toNanos))
        .min(BigInt(Long.MaxValue))
        .toLong
        .nanos
    )

  type Measured[A] = (A, Option[(Int, TimeBoundedLoop.Done)])

  def cached[A](snapshot: A): Measured[A] = (snapshot, None)

  /** Use the underlying outputs read for admission on this tip, restricting them to the chunk. Only
    * resident entries are base values: the pool's diff includes its held transactions.
    */
  def complete[F[_]: Sync](
      store: Option[UtxoReadView[F]],
      utxo: Utxo,
      reads: Vector[InEra],
      cache: Option[PoolLedger]
  )(using
      Raise[F, StorageError]
  ): F[Utxo] =
    val keys = MempoolState.readSet(reads)
    val on = cache.fold(utxo) { ledger =>
      val fetched =
        utxo.missing(keys).iterator.flatMap(k => ledger.utxo.resident.get(k).map(k -> _)).toMap
      utxo.withResident(fetched)
    }
    UtxoStore.complete(store, on, keys)

  def compute[F[_]: Sync, S, A](limit: FiniteDuration, initial: S, entries: Vector[Entry])(
      step: (S, Vector[Entry]) => F[S]
  )(snapshot: S => A): F[Measured[A]] =
    TimeBoundedLoop
      .foldChunksOrTimeout(limit, snapshotTxsPerStep, step)(initial, entries)
      .map(r => snapshot(r.value._1) -> Some((r.steps, r.done)))

  /** The trace measures the whole snapshot, including the pool read and cache lookup. The budget
    * only controls reapplication, including each chunk's reads. Emitting the trace is outside both.
    */
  def traced[F[_]: Sync, A](
      start: FiniteDuration,
      limit: FiniteDuration,
      slot: BigInt,
      tip: Option[Bytes],
      events: Option[MempoolEvents[F]]
  )(
      snapshot: F[Measured[A]]
  ): F[A] =
    for
      result <- snapshot
      end <- Sync[F].monotonic
      _ <- events.traverse_(
        _.emit(MempoolEvent.GetSnapshotFor(limit, slot, tip, end - start, result._2))
      )
    yield result._1
