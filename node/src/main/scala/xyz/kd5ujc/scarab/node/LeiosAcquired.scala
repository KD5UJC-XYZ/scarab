// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{Async, Ref}
import cats.effect.std.Queue
import cats.mtl.Raise
import cats.syntax.all.*
import fs2.Stream
import fs2.concurrent.SignallingRef
import xyz.kd5ujc.scarab.consensus.AcquiredLeiosEbs
import xyz.kd5ujc.scarab.consensus.leios.LeiosAcquisition
import xyz.kd5ujc.scarab.ledger.StorageError
import xyz.kd5ujc.scarab.protocol.EbPoint
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.storage.LeiosStore

/** The endorser blocks whose closure is acquired, which chain selection reads
  * ([[xyz.kd5ujc.scarab.consensus.LeiosCertGate]]): the ChainDB's `cdbAcquiredLeiosEbs`
  * (ouroboros-consensus 2416493b `Storage/ChainDB/Impl/Types.hs:405-445`), held by the block pool,
  * the node's ChainDB. It is
  *
  *   - seeded when the chain database opens, before the volatile chain is replayed, from the
  *     store's complete closures announced no earlier than the immutable tip
  *     ([[LeiosAcquired.scanned]], [[seed]], `ChainDB/Impl.hs:236-247`);
  *   - grown from the closures the fetch logic acquires ([[acquired]]), which the selection worker
  *     takes one at a time ([[next]]), as `acquiredEbsRunner` takes them from its subscription to
  *     `acquisitions` (`Storage/ChainDB/Impl/Background.hs:182-196` at ouroboros-consensus
  *     a65b396b);
  *   - pruned when the collection is scheduled ([[pruned]]).
  *
  * The subscription is made with the pool, so before anything can acquire: no closure acquired
  * after the store was scanned is missed.
  */
private[node] final class LeiosAcquired[F[_]] private (
    state: Ref[F, AcquiredLeiosEbs],
    val acquisitions: LeiosAcquisitions[F],
    subscription: Queue[F, LeiosAcquisition],
    immutable: SignallingRef[F, Option[BigInt]]
)(using F: Async[F]):
  def snapshot: F[AcquiredLeiosEbs] = state.get

  /** The set the chain database opened with ([[LeiosAcquired.scanned]]). */
  def seed(opened: AcquiredLeiosEbs): F[Unit] = state.set(opened)

  /** The next closure the node acquired, waiting for one. */
  def next: F[EbPoint] = LeiosAcquired.nextClosure(subscription)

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

  /** The immutable tip's slot each time the collection is scheduled at another one, which what the
    * ChainDB itself keeps is pruned at.
    */
  def immutableSlots: Stream[F, BigInt] = immutable.discrete.unNone.changes

private[node] object LeiosAcquired:
  /** The next closure acquired on `subscription`, a body passed over (`subscribeAcquiredEbTxs`,
    * `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel.hs:976-985`
    * at ouroboros-consensus d6856cd1).
    */
  def nextClosure[F[_]](subscription: Queue[F, LeiosAcquisition])(using F: Async[F]): F[EbPoint] =
    F.tailRecM(())(_ =>
      subscription.take.map {
        case LeiosAcquisition.EbTxs(point)   => Right(point)
        case LeiosAcquisition.Eb(_, _, _, _) => Left(())
      }
    )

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
    for
      state <- Ref.of[F, AcquiredLeiosEbs](AcquiredLeiosEbs.empty)
      acquisitions <- LeiosAcquisitions.create[F]
      subscription <- acquisitions.subscribed
      immutable <- SignallingRef.of[F, Option[BigInt]](None)
    yield new LeiosAcquired(state, acquisitions, subscription, immutable)
