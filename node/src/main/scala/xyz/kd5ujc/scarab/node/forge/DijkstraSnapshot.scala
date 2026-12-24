// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import cats.Applicative
import cats.effect.{Ref, Sync}
import cats.effect.syntax.all.*
import cats.mtl.Raise
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{PosixClock, StorageError}
import xyz.kd5ujc.scarab.ledger.era.{Tx, TxLevel}
import xyz.kd5ujc.scarab.ledger.state.{Dijkstra, NewEpochState}
import xyz.kd5ujc.scarab.network.LocalTxMonitorServer.TxMeasure
import xyz.kd5ujc.scarab.node.mempool.{
  CertifyingView,
  DijkstraAdmitted,
  DijkstraPoolEnv,
  DijkstraRevalidation,
  DijkstraState,
  Entry,
  Held,
  Mempool,
  MempoolEnv,
  MempoolState,
  MempoolEvents,
  Rejection
}
import xyz.kd5ujc.scarab.protocol.EbHash
import xyz.kd5ujc.scarab.storage.UtxoReadView

/** A transaction of a Dijkstra forging snapshot: held by the pool, applied again on the ledger of
  * the slot being forged, and the measure it was admitted with, which the pool keeps through
  * revalidation as the reference keeps a ticket's (`snapshotTxs`, ouroboros-consensus 2416493b
  * `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/API.hs:447-450`). The
  * transaction is the era's (`Tx TopTx DijkstraEra`) as it was validated, with the flag of its
  * verdict (`extractTx` of the snapshot's `Validated` transaction,
  * `Shelley/Ledger/Forge.hs:162-163` of ouroboros-consensus-cardano at 2416493b), which the ranking
  * block and the endorser block write in its block form
  * ([[xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraTx.forBlockInclusion]]). Unlike [[ConwayHeld]]
  * it keeps the transaction, not what it was admitted with: the era's transaction holds the bytes
  * of its parts, which both blocks are made of, and the forger reads nothing else of it.
  */
final case class DijkstraHeld(tx: Tx[TxLevel.Top, Dijkstra], measure: TxMeasure)

/** `getSnapshotFor` of the pool under Dijkstra ([[SnapshotFor]]): the held transactions, oldest
  * first, that still apply on the ticked ledger of the slot, each with its measure, and the held
  * ones the rules have no verdict on, by ticket with the reason, which the forger withdraws from
  * the pool. Only a snapshot is partitioned into a ranking block ([[BlockBuilder.ranking]]), so a
  * block is built only of transactions the pool revalidated. The constructor is the pool's: the
  * snapshot is made where the transactions were revalidated.
  *
  * @param partial
  *   The time was up before the snapshot was whole or its blocks full.
  */
final case class DijkstraSnapshot private[node] (
    held: Vector[DijkstraHeld],
    withheld: Map[Mempool.Ticket, Rejection],
    partial: Boolean = false
)

object DijkstraSnapshot:
  /** A snapshot that holds no transaction. */
  val empty: DijkstraSnapshot = DijkstraSnapshot(Vector.empty, Map.empty)

  /** A snapshot of `held`, with none withheld. */
  private[node] def apply(held: Vector[DijkstraHeld]): DijkstraSnapshot =
    DijkstraSnapshot(held, Map.empty)

/** Where the forger takes its Dijkstra snapshot from: the pool's `getSnapshotFor` of the slot, on
  * the state ticked into it, with the clock of a transaction in a block of that slot, within
  * `limits`. `tip` is the hash of the state's tip, also where a certified closure is applied to it.
  */
trait DijkstraSnapshots[F[_]]:
  def forSlot(
      ticked: NewEpochState[Dijkstra],
      tip: Option[Bytes],
      slot: BigInt,
      clock: PosixClock,
      limits: SnapshotFor.Limits
  )(using Raise[F, StorageError]): F[DijkstraSnapshot]

  /** The pool's certifying view ([[CertifyingView]]) of the endorser block `eb` the tip whose hash
    * is `tip` announces, kept: built on `base`, the tip's state with the closure of `eb` applied,
    * ticked to the slot after the tip, once the pool is at that tip (`syncCertifyingView`,
    * `Mempool/Update.hs:647-667` at ouroboros-consensus d91b3557), then brought up to date with
    * each change of the pool (`certifyingViewCatchUp`, `Mempool/CertifyingView.hs:101-136`), until
    * it is cancelled.
    */
  def certifying(eb: EbHash, tip: Option[Bytes], base: NewEpochState[Dijkstra])(using
      Raise[F, StorageError]
  ): F[Unit]

  /** `getCertifyingSnapshotFor` (`Mempool/API.hs`, `CertifyingView.hs:217-236` at
    * ouroboros-consensus d91b3557) of the block forged in `slot` that certifies `eb` on the chain
    * whose tip's hash is `tip`: the certifying view's transactions, when it is of that endorser
    * block on that tip and holds for the slot ([[CertifyingView.snapshotFor]]); none otherwise.
    */
  def certifyingFor(eb: EbHash, tip: Option[Bytes], slot: BigInt): F[Option[DijkstraSnapshot]]

object DijkstraSnapshots:
  /** The forger's snapshot of the transactions `kept`, each with its measure, and of those
    * `withheld`, by id.
    */
  private[node] def snapshotOf(
      kept: Vector[(Entry, DijkstraAdmitted)],
      withheld: Vector[(Entry, Rejection)]
  ): DijkstraSnapshot =
    DijkstraSnapshot(
      kept.map((entry, admitted) => DijkstraHeld(admitted.read.tx, entry.measure)),
      Mempool.Ticket.reasons(withheld)
    )

  /** A source of empty snapshots, for forgers of tests that take no transactions: it keeps no
    * certifying view.
    */
  def unadmitted[F[_]: Applicative]: DijkstraSnapshots[F] = new DijkstraSnapshots[F]:
    def forSlot(
        ticked: NewEpochState[Dijkstra],
        tip: Option[Bytes],
        slot: BigInt,
        clock: PosixClock,
        limits: SnapshotFor.Limits
    )(using Raise[F, StorageError]) = Applicative[F].pure(DijkstraSnapshot.empty)
    def certifying(eb: EbHash, tip: Option[Bytes], base: NewEpochState[Dijkstra])(using
        Raise[F, StorageError]
    ) = Applicative[F].unit
    def certifyingFor(eb: EbHash, tip: Option[Bytes], slot: BigInt) =
      Applicative[F].pure(None)

  /** The node's: the pool's Dijkstra transactions reapplied on `ticked` ([[SnapshotFor]]), their
    * stored outputs read from `utxoStore`. The certifying view is the one retained from
    * ouroboros-consensus d91b3557.
    */
  def ofPool[F[_]: Sync](
      mempool: Mempool[F],
      utxoStore: Option[UtxoReadView[F]],
      environment: F[MempoolEnv],
      events: Option[MempoolEvents[F]] = None
  ): F[DijkstraSnapshots[F]] = Ref.of[F, Option[CertifyingView]](None).map { views =>
    new DijkstraSnapshots[F]:
      /** `state` with the outputs the Dijkstra transactions of `entries` read. */
      private def completed(
          state: DijkstraState,
          entries: Vector[Entry],
          own: Option[MempoolState] = None
      )(using Raise[F, StorageError]): F[DijkstraState] =
        val reads = entries.map(_.held).collect { case h @ Held.InDijkstra(_) => h.in }
        SnapshotFor.resolved(utxoStore, state.utxo, reads, own).map(state.withUtxo)

      def forSlot(
          ticked: NewEpochState[Dijkstra],
          tip: Option[Bytes],
          slot: BigInt,
          clock: PosixClock,
          limits: SnapshotFor.Limits
      )(using Raise[F, StorageError]) =
        environment.flatMap { env =>
          val poolEnv = DijkstraPoolEnv.of(env, slot).copy(clock = clock)
          SnapshotFor
            .traced(limits.time, slot, tip, events)(mempool.snapshot.flatMap { pool =>
              val own = SnapshotFor.own(pool, tip)
              SnapshotFor.revalidateUntilTimeout(
                SnapshotFor.TxsPerStep,
                limits,
                DijkstraRevalidation.from(DijkstraState.of(ticked)),
                pool.entries
              )((done, step) =>
                completed(done.state, step, own)
                  .flatMap(state =>
                    Sync[F].blocking(
                      MempoolState.dijkstraRevalidated(step, done.copy(state = state), poolEnv)
                    )
                  )
                  .map(next => next -> next.kept.drop(done.kept.size))
              )
            })
            .map(r =>
              DijkstraSnapshot(
                r.survivors.map(s => DijkstraHeld(s.tx.read.tx, s.measure)),
                Mempool.Ticket.reasons(r.state.withheld),
                r.partial
              )
            )
        }

      def certifying(eb: EbHash, tip: Option[Bytes], base: NewEpochState[Dijkstra])(using
          Raise[F, StorageError]
      ): F[Unit] =
        val start = DijkstraState.of(base)
        val epoch = base.epoch.toBigInt
        // the view of `pool`, built on the base with the stored outputs the pool reads
        def built(pool: MempoolState): F[Option[CertifyingView]] =
          for
            env <- environment
            on <- completed(start, pool.entries)
            view <- Sync[F].blocking(CertifyingView.build(eb, tip, epoch, on, pool, env))
          yield view
        // `view` brought up to date with `pool`: built again after a removal of a transaction it
        // kept, else the pool's new transactions applied on its state
        def updated(view: CertifyingView, pool: MempoolState): F[CertifyingView] =
          if pool.tipHash != tip then Sync[F].pure(view)
          else if view.removedFrom(pool) then built(pool).map(_.getOrElse(view))
          else
            val pending = view.pending(pool)
            if pending.isEmpty then Sync[F].pure(view)
            else
              for
                env <- environment
                state <- completed(view.revalidation.state, pending)
                next <- Sync[F].blocking(view.caughtUp(pending, state, env))
              yield next
        def kept(view: CertifyingView, seen: MempoolState): F[Unit] =
          mempool
            .awaitChange(_ eq seen)
            .flatMap(pool => updated(view, pool).flatTap(v => views.set(Some(v))).tupleRight(pool))
            .flatMap((next, pool) => kept(next, pool))
        // the view is built once the pool is at the tip, waiting for its sync to it otherwise
        def building(pool: MempoolState): F[Unit] =
          built(pool).flatMap {
            case Some(view) => views.set(Some(view)) *> kept(view, pool)
            case None       => mempool.awaitChange(_ eq pool).flatMap(building)
          }
        // a worker that ends, failed or cancelled, takes its view with it: a view it no longer
        // brings up to date would miss what the pool holds since, so the forger revalidates
        mempool.snapshot
          .flatMap(building)
          .guarantee(views.update(_.filter(v => v.eb != eb || v.tip != tip)))

      def certifyingFor(eb: EbHash, tip: Option[Bytes], slot: BigInt) =
        (views.get, mempool.snapshot, environment).mapN { (view, pool, env) =>
          view
            .flatMap(_.snapshotFor(eb, tip, slot, pool, env.geometry))
            .map(r => snapshotOf(r.kept, r.withheld))
        }
  }
