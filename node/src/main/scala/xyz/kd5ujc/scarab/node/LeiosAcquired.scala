// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{Async, Ref}
import cats.effect.std.Queue
import cats.mtl.Raise
import cats.syntax.all.*
import fs2.Stream
import fs2.concurrent.SignallingRef
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.AcquiredLeiosEbs
import xyz.kd5ujc.scarab.ledger.StorageError
import xyz.kd5ujc.scarab.protocol.{EbPoint, LeiosTxHash}
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word32, Word64}
import xyz.kd5ujc.scarab.storage.{
  BodyWritten,
  LeiosEb,
  LeiosEbNotification,
  LeiosStore,
  LeiosStoreError,
  LocalFill,
  PointWritten
}

/** The endorser blocks whose closure is acquired, which chain selection reads
  * ([[xyz.kd5ujc.scarab.consensus.LeiosCertGate]]): the ChainDB's `cdbAcquiredLeiosEbs`
  * (ouroboros-consensus 2416493b `Storage/ChainDB/Impl/Types.hs:405-445`), held by the block pool,
  * the node's ChainDB. It is
  *
  *   - seeded when the chain database opens, before the volatile chain is replayed, from the
  *     store's complete closures announced no earlier than the immutable tip
  *     ([[LeiosAcquired.scanned]], [[seed]], `ChainDB/Impl.hs:236-247`);
  *   - grown from the store's completions ([[acquired]]), which the selection worker takes one at a
  *     time ([[next]]), as `leiosAcquiredEbsRunner` takes the store's `AcquiredEbTxs` notifications
  *     (`ChainDB/Impl/Background.hs:170-200`);
  *   - pruned when the collection is scheduled ([[pruned]]).
  *
  * The completions are the points each write of the store returns, which are the points the
  * reference's writes notify `AcquiredEbTxs` for (`Storage/LeiosDB/Impl/SQLite/Insert.hs:105-111,
  * 160-163, 318-322`). A writer offers them to an unbounded channel ([[notifying]]) rather than
  * updating the set and queueing a reselection itself, as the reference's store notifies a channel
  * its runner reads: so a write never waits for the chain-selection queue, whose capacity is
  * bounded. The same writer publishes what each write acquired to the store's other subscribers
  * ([[notifications]]), and what it acquired at the point it was written for to the LeiosNotify
  * servers ([[fetched]]).
  */
private[node] final class LeiosAcquired[F[_]] private (
    state: Ref[F, AcquiredLeiosEbs],
    completions: Queue[F, EbPoint],
    immutable: SignallingRef[F, Option[BigInt]],
    val notifications: LeiosEbChannel[F],
    val fetched: LeiosEbChannel[F]
)(using F: Async[F]):
  def snapshot: F[AcquiredLeiosEbs] = state.get

  /** The set the chain database opened with ([[LeiosAcquired.scanned]]). */
  def seed(opened: AcquiredLeiosEbs): F[Unit] = state.set(opened)

  /** The next completion of the store, waiting for one. */
  def next: F[EbPoint] = completions.take

  /** `point` 's endorser block is acquired: true if it was recorded, not older than the pruning
    * (`insertAcquiredEb`, `isAcquiredEb`; the runner reprocesses then, ouroboros-consensus a65b396b
    * `Storage/ChainDB/Impl/Background.hs:186-196`).
    */
  def acquired(point: EbPoint): F[Boolean] =
    state.modify(held => held.inserted(point).fold((held, false))(next => (next, true)))

  /** `pruneAcquiredLeiosEbs` at the immutable tip's slot, which [[immutableSlots]] then reports. */
  def pruned(immutableSlot: BigInt): F[Unit] =
    state.update(held => held.pruned(Some(immutableSlot)).getOrElse(held)) *>
      immutable.set(Some(immutableSlot))

  /** The immutable tip's slot each time the collection is scheduled at another one: what the fetch
    * logic is pruned at (`NodeKernel.leiosImmTipPrune`, a `Watcher` whose fingerprint is the slot,
    * `NodeKernel.hs:711-736` at ouroboros-consensus 2416493b).
    */
  def immutableSlots: Stream[F, BigInt] = immutable.discrete.unNone.changes

  /** `store`, its completions offered to [[next]] and what each write acquired published to
    * [[notifications]] (`notify`, `Storage/LeiosDB/Impl/SQLite/Insert.hs` at ouroboros-consensus
    * 2416493b). Each write, the offer of what it completed and the publication are one uncancelable
    * step, so that no completion or notification is lost to a cancelled writer.
    */
  def notifying(store: LeiosStore[F]): LeiosStore[F] = new LeiosStore[F]:
    private def offered(points: Vector[EbPoint]): F[Unit] = points.traverse_(completions.offer)

    def writeEbPoint(point: EbPoint, announced: Word32)(using
        Raise[F, LeiosStoreError]
    ): F[PointWritten] =
      F.uncancelable(_ =>
        store
          .writeEbPoint(point, announced)
          // a point write fetches nothing: a body or closure it finds held is another point's, so
          // nothing goes to [[fetched]]
          .flatTap(w =>
            offered(w.completed) *> notifications.publish(LeiosEbNotification.of(point, w))
          )
      )

    def writeEbBody(point: EbPoint, body: LeiosEb, fills: Vector[LocalFill])(using
        Raise[F, LeiosStoreError]
    ): F[BodyWritten] =
      F.uncancelable(_ =>
        store
          .writeEbBody(point, body, fills)
          .flatTap { w =>
            // `encodeLeiosEbSize eb` (`Insert.hs:161` at ouroboros-consensus 2416493b): the length
            // of the body's encoding
            val size = Word32.wrap(body.encoded.size.toLong)
            offered(w.completed) *> notifications.publish(LeiosEbNotification.of(size, w)) *>
              fetched.publish(LeiosAcquired.atPoint(point, size, w))
          }
      )

    def writeTxs(point: EbPoint, txs: Vector[(Int, Bytes)])(using
        Raise[F, LeiosStoreError]
    ): F[Vector[EbPoint]] =
      F.uncancelable(_ =>
        store
          .writeTxs(point, txs)
          .flatTap(completed =>
            offered(completed) *>
              notifications.publish(completed.map(LeiosEbNotification.AcquiredEbTxs(_))) *>
              fetched.publish(LeiosAcquired.closedAt(point, completed))
          )
      )

    def lookupEbBody(point: EbPoint)(using Raise[F, LeiosStoreError]): F[Option[Bytes]] =
      store.lookupEbBody(point)

    def lookupEbClosure(point: EbPoint)(using
        Raise[F, LeiosStoreError]
    ): F[Option[Vector[(LeiosTxHash, Bytes)]]] = store.lookupEbClosure(point)

    def lookupDownloadedEbClosure(point: EbPoint)(using
        Raise[F, LeiosStoreError]
    ): F[Option[Vector[(LeiosTxHash, Bytes)]]] = store.lookupDownloadedEbClosure(point)

    def batchRetrieveTxs(point: EbPoint, offsets: Vector[Int])(using
        Raise[F, LeiosStoreError]
    ): F[Vector[(Int, Bytes)]] = store.batchRetrieveTxs(point, offsets)

    def scanEbPoints(using Raise[F, LeiosStoreError]): F[Vector[EbPoint]] = store.scanEbPoints

    def scanCompleteEbClosuresNotOlderThanSlot(slot: Word64)(using
        Raise[F, LeiosStoreError]
    ): F[Vector[EbPoint]] = store.scanCompleteEbClosuresNotOlderThanSlot(slot)

    def garbageCollect(slot: Word64)(using Raise[F, LeiosStoreError]): F[Unit] =
      store.garbageCollect(slot)

    def promoteToImmutable(points: Vector[EbPoint])(using Raise[F, LeiosStoreError]): F[Unit] =
      store.promoteToImmutable(points)

private[node] object LeiosAcquired:
  /** What a body write acquired at the point it was written for, `point`: its body where the write
    * stored it there, then its closure where the write completed it there. The store keeps one body
    * and one closure per hash, so a write also gives them to the other points of that hash
    * (`bodied`, `completed`), and a point write finds them held; but rc-2026w49 fetches each point
    * on its own, even when another point names the same endorser block, so that a point's ledger
    * bounds are those of its own slot (`LeiosOutstanding`'s `ebState`, ouroboros-consensus a65b396b
    * `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/LeiosFetch/Decision.hs:238-251`),
    * and emits an acquisition at the point it fetched (`LeiosAcquisition`,
    * `Ouroboros/Consensus/Leios/Acquisitions.hs:29-52`), which is what it offers
    * (`leiosOfferRelay`, `Ouroboros/Consensus/Leios/NotifyLog.hs:200-217`). So only these go to the
    * LeiosNotify servers ([[fetched]]): offering a body at another point of its hash would hold it
    * to that slot's bound unchecked, which a peer refuses where the bound fell
    * (`ExnLeiosBlockOfferBadSize`).
    */
  def atPoint(point: EbPoint, size: Word32, written: BodyWritten): Vector[LeiosEbNotification] =
    Vector(
      Option.when(written.bodied.contains(point))(LeiosEbNotification.AcquiredEb(point, size)),
      closed(point, written.completed)
    ).flatten

  /** What a transaction write acquired at the point it was written for: its closure, where the
    * write completed it there ([[atPoint]]).
    */
  def closedAt(point: EbPoint, completed: Vector[EbPoint]): Vector[LeiosEbNotification] =
    closed(point, completed).toVector

  private def closed(point: EbPoint, completed: Vector[EbPoint]): Option[LeiosEbNotification] =
    Option.when(completed.contains(point))(LeiosEbNotification.AcquiredEbTxs(point))

  /** The set at the open of the chain database: the store's complete closures announced at or after
    * the immutable tip's slot (the origin's is 0), `scanCompleteEbClosuresNotOlderThanSlot`
    * (`ChainDB/Impl.hs:236-247` at ouroboros-consensus 2416493b).
    */
  def scanned[F[_]: Async](store: LeiosStore[F], immutableTip: Option[BigInt])(using
      Raise[F, StorageError]
  ): F[AcquiredLeiosEbs] =
    // a slot past every Word64 has no point at or after it
    Word64
      .from(immutableTip.getOrElse(BigInt(0)))
      .fold(
        _ => Async[F].pure(Vector.empty[EbPoint]),
        slot => store.scanCompleteEbClosuresNotOlderThanSlot(slot)(using LeiosStorage.lifted[F])
      )
      .map(AcquiredLeiosEbs.of)

  def create[F[_]: Async]: F[LeiosAcquired[F]] =
    (
      Ref.of[F, AcquiredLeiosEbs](AcquiredLeiosEbs.empty),
      Queue.unbounded[F, EbPoint],
      SignallingRef.of[F, Option[BigInt]](None),
      LeiosEbChannel.create[F],
      LeiosEbChannel.create[F]
    ).mapN(new LeiosAcquired(_, _, _, _, _))
