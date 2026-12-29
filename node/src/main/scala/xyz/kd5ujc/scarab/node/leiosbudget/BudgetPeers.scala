// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosbudget

import cats.Order
import cats.effect.kernel.{Async, Ref, Resource}
import cats.mtl.Raise
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.consensus.leios.{
  AnnouncementFields,
  EbBounds,
  ElId,
  IsBigLedgerPeer,
  LeiosRollForward,
  PeerOffer,
  TwoCertificationClaims
}
import xyz.kd5ujc.scarab.consensus.leios.LeiosOrders.given
import xyz.kd5ujc.scarab.consensus.leios.fetch.RuntimeError
import xyz.kd5ujc.scarab.consensus.leios.peerbudget.{BudgetDecision, BudgetOutstanding}
import xyz.kd5ujc.scarab.node.{LeiosPeerLifetimeId, LeiosPeerOffers}
import xyz.kd5ujc.scarab.node.leiosfetch.{MVar, PeerTable, Readiness}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.protocol.{ChainSync, EbHash, EbPoint}

/** What the fetch holds of one upstream peer, for one registration of it (`LeiosFetchPeer`,
  * ouroboros-consensus ea09ca5b `MiniProtocol/LeiosFetch/Kernel.hs:185-203`).
  *
  * @param offerings
  *   its current offers
  * @param requestsToSend
  *   what it was assigned and its client has not sent yet
  * @param certificationClaims
  *   the endorser block its roll-forwards claim certified, per election
  * @param jumpedThrough
  *   the newest header of the latest ChainSync jump it accepted
  */
final case class BudgetPeer[F[_]](
    whetherBigLedgerPeer: IsBigLedgerPeer,
    offerings: SortedMap[EbPoint, PeerOffer],
    requestsToSend: RequestsToSend[F],
    certificationClaims: SortedMap[ElId, EbHash],
    jumpedThrough: ChainSync.Point
):
  /** The peer without what is older than the slot; both keys order by slot first
    * (`Kernel.hs:666-669` at ea09ca5b).
    */
  def prunedTo(slot: Word64): BudgetPeer[F] =
    def old(at: Word64) = at.toBigInt < slot.toBigInt
    copy(
      offerings = offerings.dropWhile((point, _) => old(point.slot)),
      certificationClaims = certificationClaims.dropWhile((el, _) => old(el.slot))
    )

object BudgetPeer:
  /** The `fresh` of `withLeiosFetchPeer` (`Kernel.hs:266-271` at ea09ca5b). */
  def fresh[F[_]: Async](isBig: IsBigLedgerPeer): F[BudgetPeer[F]] =
    RequestsToSend
      .create[F]
      .map(BudgetPeer(isBig, SortedMap.empty, _, SortedMap.empty, ChainSync.Point.Origin))

/** The upstream peers with the slot their offers and claims were last pruned to, `lfkPrunedSlot`,
  * older than which nothing is recorded: what the reference's transactions read and write together
  * (`Kernel.hs:154-163` at ea09ca5b).
  */
final case class BudgetRegistry[F[_], P](
    peers: PeerTable[P, BudgetPeer[F]],
    prunedSlot: Word64
):
  def isPruned(slot: Word64): Boolean = slot.toBigInt < prunedSlot.toBigInt

  /** The part of `pruneLeiosFetchToImmTip` in one transaction (`Kernel.hs:662-669` at ea09ca5b). */
  def prunedTo(slot: Word64): BudgetRegistry[F, P] =
    BudgetRegistry(peers.transformed(_.prunedTo(slot)), slot)

  /** What is held of the peer changed, registered still or not. */
  def changed(id: P)(change: BudgetPeer[F] => BudgetPeer[F]): BudgetRegistry[F, P] =
    peers.get(id).fold(this)(peer => copy(peers = peers.replaced(id, change(peer))))

/** The upstream peers as their mini-protocols see them: registration, offers and certification
  * claims (`Kernel.hs:241-413` at ea09ca5b). Whoever changes what the decision reads wakes it.
  */
final class BudgetPeers[F[_], Q: Order](
    registry: Ref[F, BudgetRegistry[F, LeiosPeerLifetimeId[Q]]],
    outstanding: MVar[F, BudgetOutstanding[LeiosPeerLifetimeId[Q]]],
    readiness: Readiness[F]
)(using F: Async[F])
    extends LeiosPeerOffers[F, Q]:
  private type Id = LeiosPeerLifetimeId[Q]

  def registered(peer: Q, isBig: IsBigLedgerPeer)(using
      Raise[F, RuntimeError]
  ): Resource[F, Id] = withRequests(peer, isBig).map(_._1)

  /** `withLeiosFetchPeer` (`Kernel.hs:254-294` at ea09ca5b): the key of the peer's registration,
    * which the first of its mini-protocols makes and the others share, with the requests it is
    * assigned. The first to end unregisters the peer and gives back what it had in flight, so that
    * other peers are asked; the decision assigns those still running nothing more.
    *
    * The peer goes under `outstanding`, where the decision reads the peers: a request is never
    * assigned to a peer whose requests were given back already.
    */
  def withRequests(peer: Q, isBig: IsBigLedgerPeer)(using
      Raise[F, RuntimeError]
  ): Resource[F, (Id, RequestsToSend[F])] =
    Resource.make(
      BudgetPeer
        .fresh[F](isBig)
        .flatMap(fresh =>
          registry.modify(held =>
            held.peers
              .register(PeerTable.existing(peer), LeiosPeerLifetimeId(peer, _), fresh)
              .fold(
                error => (held, error.asLeft),
                (table, id) =>
                  (
                    held.copy(peers = table),
                    (id, table.get(id).fold(fresh.requestsToSend)(_.requestsToSend)).asRight
                  )
              )
          )
        )
        .flatMap(_.fold(_.raise[F, (Id, RequestsToSend[F])], F.pure))
    )((id, _) =>
      outstanding.evalUpdate(o =>
        registry
          .update(held => held.copy(peers = held.peers.unregister(id)))
          .as(BudgetDecision.removePeer(id, o))
      ) *> readiness.signal
    )

  /** `recordLeiosOffer` (`Kernel.hs:296-311` at ea09ca5b): the peer's offer, merged with an earlier
    * one of the same point, unless the point is older than what was pruned; then the decision
    * woken, whether or not the offer is new.
    */
  def recordOffer(id: Id, point: EbPoint, offer: PeerOffer): F[Unit] =
    registry.update(held =>
      if held.isPruned(point.slot) then held
      else
        held.changed(id)(peer =>
          peer.copy(offerings = LeiosRollForward.recordOffer(peer.offerings, point, offer))
        )
    ) *> readiness.signal

  /** `noteCertificationClaim` (`Kernel.hs:373-385` at ea09ca5b): the peer's claim that `eb` is
    * certified for `el`, or the claim it contradicts. One older than what was pruned is not
    * counted.
    */
  def noteClaim(id: Id, el: ElId, eb: EbHash)(using Raise[F, TwoCertificationClaims]): F[Unit] =
    registry
      .modify(held =>
        held.peers.get(id).filterNot(_ => held.isPruned(el.slot)).fold((held, ().asRight)) { peer =>
          LeiosRollForward
            .noteCertificationClaim(peer.certificationClaims, el, eb)
            .fold(
              two => (held, two.asLeft),
              claims => (held.changed(id)(_.copy(certificationClaims = claims)), ().asRight)
            )
        }
      )
      .flatMap(_.fold(_.raise[F, Unit], F.pure))

  /** `recordLeiosCertOffer` (`Kernel.hs:322-354` at ea09ca5b) for the endorser block that the
    * predecessor of a certifying header announced.
    */
  def recordCertOffer(id: Id, announced: AnnouncementFields, bounds: EbBounds)(using
      Raise[F, TwoCertificationClaims]
  ): F[Unit] =
    noteClaim(id, announced.election, announced.ebHash) *>
      recordOffer(id, announced.point, LeiosRollForward.certRbOffer(announced, bounds))

  /** `recordLeiosJumpOffers` (`Kernel.hs:401-413` at ea09ca5b). */
  def recordJump(id: Id, newest: ChainSync.Point)(record: ChainSync.Point => F[Unit]): F[Unit] =
    registry.get.flatMap(_.peers.get(id).traverse_(peer => record(peer.jumpedThrough))) *>
      registry.update(_.changed(id)(_.copy(jumpedThrough = newest)))
