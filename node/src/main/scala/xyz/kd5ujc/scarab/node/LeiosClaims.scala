// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.data.NonEmptyVector
import cats.effect.Concurrent
import cats.syntax.all.*
import fs2.concurrent.SignallingRef
import xyz.kd5ujc.scarab.consensus.leios.{
  AnnouncementFields,
  LeiosClaim,
  LeiosValidClaims,
  NewLeiosValidClaims
}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** The certified claims chain selection holds (`cdbLeiosValidClaims`, ouroboros-consensus ee9649b0
  * `Storage/ChainDB/Impl/Types.hs` 410-415) and the queue of the new ones it passes on, each with
  * the announcement it certifies (`cdbOnNewLeiosValidClaim` into `NewLeiosValidClaims`,
  * `Leios/NewValidClaims.hs` 27-46), in one cell: a claim is inserted and queued in one step, as
  * `checkLeiosCert` does both in one transaction (`Storage/ChainDB/Impl/ChainSel.hs` 1550-1558), so
  * that a claim is queued once, exactly when it is new, and in the order the claims were inserted.
  */
final class LeiosClaims[F[_]] private (cell: SignallingRef[F, LeiosClaims.State])(using
    F: Concurrent[F]
):
  /** The claims established (`readTVarIO cdbLeiosValidClaims`). */
  def held: F[LeiosValidClaims] = cell.get.map(_.valid)

  /** `claim`, which `announcement` made, inserted and queued in one step (`ChainSel.hs` 1552-1557):
    * the claims after it, none where it is established already or older than the slot pruned to, in
    * which case nothing is queued.
    */
  def established(
      claim: LeiosClaim,
      announcement: AnnouncementFields
  ): F[Option[LeiosValidClaims]] =
    cell.modify(state =>
      state.valid
        .inserted(claim)
        .fold(state -> Option.empty[LeiosValidClaims])(valid =>
          LeiosClaims.State(valid, state.fresh.recorded(claim, announcement)) -> Some(valid)
        )
    )

  /** `consumeNewLeiosValidClaims` (`NewValidClaims.hs` 44-46, 56): those queued since this last
    * returned, in the order queued, waiting until there is one. For its one consumer
    * ([[leiosfetch.FetchKernel.focusForever]]): a batch taken is no longer queued, whatever then
    * becomes of its consumer.
    */
  def consume: F[NonEmptyVector[(LeiosClaim, AnnouncementFields)]] =
    F.tailRecM(())(_ =>
      cell.waitUntil(_.fresh.consumed.isDefined) *> cell.modify(state =>
        state.fresh.consumed.fold(state -> Left(()))((batch, rest) =>
          state.copy(fresh = rest) -> Right(batch)
        )
      )
    )

  /** Those queued and not yet consumed, in the order queued, without waiting: for a reader that
    * observes the queue, never for its consumer.
    */
  private[node] def queued: F[Vector[(LeiosClaim, AnnouncementFields)]] =
    cell.get.map(_.fresh.pending)

  /** `pruneLeiosValidClaims` as the immutable tip moves (`Storage/ChainDB/Impl/Background.hs` 384):
    * the queue is left as it is, its consumer ignoring the elections pruned since.
    */
  def pruned(slot: Word64): F[Unit] = cell.update(s => s.copy(valid = s.valid.pruned(slot)))

object LeiosClaims:
  /** The claims and the queue of the new ones. */
  final case class State(valid: LeiosValidClaims, fresh: NewLeiosValidClaims)

  /** None established and none queued (`emptyLeiosValidClaims`, `mkNewLeiosValidClaims`). */
  def empty[F[_]: Concurrent]: F[LeiosClaims[F]] =
    SignallingRef
      .of[F, State](State(LeiosValidClaims.empty, NewLeiosValidClaims.empty))
      .map(new LeiosClaims(_))
