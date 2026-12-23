// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

import cats.Order
import cats.effect.kernel.{Clock, Temporal}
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
import xyz.kd5ujc.scarab.consensus.leios.fetch.{
  FetchDecision,
  FetchOutstanding,
  MonotonicTime,
  OfferTimes,
  RuntimeError
}
import xyz.kd5ujc.scarab.consensus.leios.LeiosOrders.given
import xyz.kd5ujc.scarab.node.LeiosPeerLifetimeId
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.protocol.{ChainSync, EbHash, EbPoint}

/** What the fetch knows of one upstream peer, for one registration of it (`LeiosFetchPeer`,
  * ouroboros-consensus ee9649b0 `MiniProtocol/LeiosFetch/Kernel.hs:207-227`). The requests assigned
  * to it and not sent yet are its session's, in the runtime's state.
  *
  * @param offerings
  *   its current offers
  * @param offerTimes
  *   when each half of a point was first offered, pruned with the offers
  * @param certificationClaims
  *   the endorser block its roll-forwards claim certified, per election
  * @param jumpedThrough
  *   the newest header of the latest ChainSync jump it accepted
  */
final case class FetchPeer(
    whetherBigLedgerPeer: IsBigLedgerPeer,
    offerings: SortedMap[EbPoint, PeerOffer],
    offerTimes: SortedMap[EbPoint, OfferTimes],
    certificationClaims: SortedMap[ElId, EbHash],
    jumpedThrough: ChainSync.Point
):
  /** The peer with an offer merged with its earlier ones of the point, and when each half was first
    * seen; this very peer where neither changes (`recordLeiosOffer`, `Kernel.hs:378-403` at
    * ee9649b0).
    */
  def offered(now: MonotonicTime, point: EbPoint, offer: PeerOffer): FetchPeer =
    val offers = LeiosRollForward.recordOffer(offerings, point, offer)
    val time = offerTimes.getOrElse(point, OfferTimes.none).noted(now, offer.offered)
    if offers.get(point) == offerings.get(point) && offerTimes.get(point).contains(time) then this
    else copy(offerings = offers, offerTimes = offerTimes.updated(point, time))

  /** The peer without what is older than the slot; both keys order by slot first (`Kernel.hs:
    * 818-823` at ee9649b0).
    */
  def prunedTo(slot: Word64): FetchPeer =
    def old(at: Word64) = at.toBigInt < slot.toBigInt
    copy(
      offerings = offerings.dropWhile((point, _) => old(point.slot)),
      offerTimes = offerTimes.dropWhile((point, _) => old(point.slot)),
      certificationClaims = certificationClaims.dropWhile((el, _) => old(el.slot))
    )

object FetchPeer:
  /** The `fresh` of `withLeiosFetchPeer` (`Kernel.hs:332-338` at ee9649b0). */
  def fresh(isBig: IsBigLedgerPeer): FetchPeer =
    FetchPeer(isBig, SortedMap.empty, SortedMap.empty, SortedMap.empty, ChainSync.Point.Origin)

/** The upstream peers, held with the runtime's facts (`lfkPeers` and `lfkNextLifetimeId`,
  * `Kernel.hs:173-178` at ee9649b0).
  *
  * A peer is `registered` until the first of its mini-protocols ends. Those still running keep what
  * the fetch holds of it, as the reference's keep its variables, which nothing but they read: it is
  * `retired` until the last of them ends.
  *
  * @param users
  *   how many mini-protocols of each run; the reference counts none, as its collector frees what
  *   the last one leaves
  */
final case class FetchPeerTable[P] private (
    registered: SortedMap[P, FetchPeer],
    retired: Map[P, FetchPeer],
    users: Map[P, Int],
    next: Long
):
  /** The registration `existing` finds, or a new one, under the key `key` makes of its number; one
    * more user of it either way (`register`, `Kernel.hs:331-352` at ee9649b0).
    */
  def register(
      existing: SortedMap[P, FetchPeer] => Option[P],
      key: Long => P,
      isBig: IsBigLedgerPeer
  ): Either[RuntimeError, (FetchPeerTable[P], P)] =
    existing(registered)
      .fold(
        Either.cond(
          next < Long.MaxValue,
          (
            copy(
              registered = registered.updated(key(next), FetchPeer.fresh(isBig)),
              next = next + 1
            ),
            key(next)
          ),
          RuntimeError.OrdinalExhausted
        )
      )(id => Right((this, id)))
      .map((table, id) =>
        (table.copy(users = table.users.updatedWith(id)(_.fold(1)(_ + 1).some)), id)
      )

  /** One user of the peer ended: it is not registered from now on, and forgotten with its last
    * user.
    */
  def unregister(id: P): FetchPeerTable[P] =
    val left = users.get(id).map(_ - 1).filter(_ > 0)
    copy(
      registered = registered - id,
      retired = left.fold(retired - id)(_ =>
        registered.get(id).fold(retired)(peer => retired.updated(id, peer))
      ),
      users = left.fold(users - id)(users.updated(id, _))
    )

  /** What is held of the peer, registered still or not. */
  def get(id: P): Option[FetchPeer] = registered.get(id).orElse(retired.get(id))

  /** The peer's record replaced, wherever it is; this very table where it is the same one. */
  def replaced(id: P, peer: FetchPeer): FetchPeerTable[P] =
    if get(id).exists(_ eq peer) then this
    else if registered.contains(id) then copy(registered = registered.updated(id, peer))
    else if retired.contains(id) then copy(retired = retired.updated(id, peer))
    else this

  /** The registered peers pruned to the slot. */
  def prunedTo(slot: Word64): FetchPeerTable[P] =
    copy(registered = registered.transform((_, peer) => peer.prunedTo(slot)))

  /** What the registered peers offer (`Kernel.hs:704` at ee9649b0). */
  def offers: Map[P, Map[EbPoint, PeerOffer]] =
    registered.view.mapValues(peer => peer.offerings: Map[EbPoint, PeerOffer]).toMap

  /** When each of them first offered each closure (`closureOfferTime`, `Kernel.hs:705` at
    * ee9649b0).
    */
  def closureTimes: FetchDecision.ClosureOfferTimes[P] =
    registered.view
      .mapValues(
        _.offerTimes.unsorted.collect { case (point, OfferTimes(_, Some(at))) => point -> at }.toMap
      )
      .toMap

object FetchPeerTable:
  def empty[P: Order]: FetchPeerTable[P] =
    given Ordering[P] = Order[P].toOrdering
    FetchPeerTable(SortedMap.empty, Map.empty, Map.empty, 0L)

/** The upstream peers as their mini-protocols see them: registration, offers and certification
  * claims (`Kernel.hs:320-505` at ee9649b0), each one step of the facts, published with the
  * coordinator's signal. Nothing in the node uses it until the fetch is switched (#1809).
  */
final class FetchPeers[F[_], Q, A, G, E](
    facts: FetchFacts[F, LeiosPeerLifetimeId[Q], A, G, E],
    outstanding: MVar[F, FetchOutstanding[LeiosPeerLifetimeId[Q]]]
)(using F: Temporal[F], order: Order[Q]):
  private type Id = LeiosPeerLifetimeId[Q]

  /** `withLeiosFetchPeer` (`Kernel.hs:320-373` at ee9649b0): `use` with the key of the peer's
    * registration, which the first of its mini-protocols makes and the others share. The first to
    * end unregisters the peer and gives back what it had in flight, so that other peers are asked;
    * the decision assigns those still running nothing more.
    *
    * The peer goes, with its session, under `outstanding`, where the decision reads the peers: a
    * request is never assigned to a peer whose requests were given back already.
    */
  def registered[X](peer: Q, isBig: IsBigLedgerPeer)(use: Id => F[X])(using
      Raise[F, RuntimeError]
  ): F[X] =
    F.bracket(facts.register(existing(peer), LeiosPeerLifetimeId(peer, _), isBig))(use)(id =>
      outstanding.evalUpdate(o => facts.unregister(id).as(o.removePeer(id)))
    )

  /** The peer's registration, if it has one: they order by their peer first (`Map.lookupGE`,
    * `Kernel.hs:341-345` at ee9649b0).
    */
  private def existing(peer: Q)(peers: SortedMap[Id, FetchPeer]): Option[Id] =
    peers.minAfter(LeiosPeerLifetimeId(peer, 0L)).map(_._1).filter(id => order.eqv(id.peer, peer))

  /** `recordLeiosOffer` (`Kernel.hs:378-403` at ee9649b0): the peer's offer, unless its point is
    * older than what was pruned. The coordinator is woken in the same step, and only if the offer
    * or the time it was first seen is new.
    */
  def recordOffer(id: Id, point: EbPoint, offer: PeerOffer): F[Unit] =
    Clock[F].monotonic.flatMap(now =>
      facts
        .changePeer(id)((peer, pruned) =>
          val next =
            if point.slot.toBigInt < pruned.toBigInt then peer
            else peer.offered(MonotonicTime.of(now), point, offer)
          (next, (), if next eq peer then Readiness.Notice.Quiet else Readiness.Notice.Notify)
        )
        .void
    )

  /** `noteCertificationClaim` (`Kernel.hs:465-477` at ee9649b0): the peer's claim that `eb` is
    * certified for `el`, or the claim it contradicts. One older than what was pruned is not
    * counted.
    */
  def noteClaim(id: Id, el: ElId, eb: EbHash)(using Raise[F, TwoCertificationClaims]): F[Unit] =
    facts
      .changePeer(id)((peer, pruned) =>
        val counted =
          if el.slot.toBigInt < pruned.toBigInt then peer.asRight
          else
            LeiosRollForward
              .noteCertificationClaim(peer.certificationClaims, el, eb)
              .map(claims => peer.copy(certificationClaims = claims))
        (counted.getOrElse(peer), counted.void, Readiness.Notice.Quiet)
      )
      .flatMap(_.sequence_.fold(_.raise[F, Unit], F.pure(_)))

  /** `recordLeiosCertOffer` (`Kernel.hs:414-449` at ee9649b0) for the endorser block that the
    * predecessor of a certifying header announced: the claim counted, then the block offered whole,
    * within the bounds of the predecessor's ledger view.
    */
  def recordCertOffer(id: Id, announced: AnnouncementFields, bounds: EbBounds)(using
      Raise[F, TwoCertificationClaims]
  ): F[Unit] =
    noteClaim(id, announced.election, announced.ebHash) *>
      recordOffer(id, announced.point, LeiosRollForward.certRbOffer(announced, bounds))

  /** `recordLeiosJumpOffers` (`Kernel.hs:493-505` at ee9649b0): `record` given the newest header
    * the previous jump covered, to record the offers of those after it; then this jump's `newest`.
    */
  def recordJump(id: Id, newest: ChainSync.Point)(record: ChainSync.Point => F[Unit]): F[Unit] =
    facts
      .changePeer(id)((peer, _) => (peer, peer.jumpedThrough, Readiness.Notice.Quiet))
      .flatMap(_.traverse_(record)) *>
      facts
        .changePeer(id)((peer, _) =>
          (peer.copy(jumpedThrough = newest), (), Readiness.Notice.Quiet)
        )
        .void
