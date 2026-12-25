// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{Async, Ref, Resource, Unique}
import cats.effect.std.Queue
import cats.syntax.all.*
import xyz.kd5ujc.scarab.consensus.leios.LeiosAcquisition

/** The broadcast of what the node's fetch logic acquires (`LeiosAcquisitions`,
  * `Ouroboros/Consensus/Leios/Acquisitions.hs:66-97` at ouroboros-consensus d6856cd1). Chain
  * selection, the voting thread, the relay of offers and the egress credit each read it through a
  * subscription of their own.
  *
  * A subscriber has the acquisitions emitted after it subscribed, once and in order, on an
  * unbounded queue of its own, so emitting never waits. The fetch logic emits while it holds its
  * state, which is what orders the emissions. At most two are emitted for a point, and only the
  * points the elections focus are acquired, so a queue grows no faster than elections come,
  * whatever the peers do.
  */
private[node] final class LeiosAcquisitions[F[_]] private (
    subscribers: Ref[F, Map[Unique.Token, Queue[F, LeiosAcquisition]]]
)(using F: Async[F]):
  /** `emitLeiosAcquisition` of each of `acquired`, in order, to every subscriber. */
  def emit(acquired: Vector[LeiosAcquisition]): F[Unit] =
    subscribers.get.flatMap(_.values.toVector.traverse_(q => acquired.traverse_(q.offer)))

  /** A subscription for as long as the broadcast lives (`subscribeLeiosAcquisitions`), for a reader
    * that must miss no acquisition and so subscribes before anything can acquire.
    */
  def subscribed: F[Queue[F, LeiosAcquisition]] = added.map(_._2)

  /** A subscription for the life of the resource. */
  def subscribe: Resource[F, Queue[F, LeiosAcquisition]] =
    Resource.make(added)((token, _) => subscribers.update(_ - token)).map(_._2)

  /** How many subscriptions there are. */
  private[node] def subscriptions: F[Int] = subscribers.get.map(_.size)

  private def added: F[(Unique.Token, Queue[F, LeiosAcquisition])] =
    (F.unique, Queue.unbounded[F, LeiosAcquisition]).flatMapN((token, queue) =>
      subscribers.update(_.updated(token, queue)).as(token -> queue)
    )

private[node] object LeiosAcquisitions:
  /** `newLeiosAcquisitions`: no subscriber yet. */
  def create[F[_]: Async]: F[LeiosAcquisitions[F]] =
    Ref
      .of[F, Map[Unique.Token, Queue[F, LeiosAcquisition]]](Map.empty)
      .map(new LeiosAcquisitions(_))
