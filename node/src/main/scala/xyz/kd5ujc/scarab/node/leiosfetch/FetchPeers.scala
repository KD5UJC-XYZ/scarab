// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

import cats.Order
import cats.effect.kernel.{Clock, Resource, Temporal}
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
import xyz.kd5ujc.scarab.node.{LeiosPeerLifetimeId, LeiosPeerOffers}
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

/** The upstream peers, held with the runtime's facts ([[PeerTable]]). */
type FetchPeerTable[P] = PeerTable[P, FetchPeer]

extension [P](table: FetchPeerTable[P])
  /** The registered peers pruned to the slot. */
  def prunedTo(slot: Word64): FetchPeerTable[P] = table.transformed(_.prunedTo(slot))

  /** What the registered peers offer (`Kernel.hs:704` at ee9649b0). */
  def offers: Map[P, Map[EbPoint, PeerOffer]] =
    table.registered.view.mapValues(peer => peer.offerings: Map[EbPoint, PeerOffer]).toMap

  /** When each of them first offered each closure (`closureOfferTime`, `Kernel.hs:705` at
    * ee9649b0).
    */
  def closureTimes: FetchDecision.ClosureOfferTimes[P] =
    table.registered.view
      .mapValues(
        _.offerTimes.unsorted.collect { case (point, OfferTimes(_, Some(at))) => point -> at }.toMap
      )
      .toMap

/** The upstream peers as their mini-protocols see them: registration, offers and certification
  * claims (`Kernel.hs:320-505` at ee9649b0), each one step of the facts, published with the
  * coordinator's signal.
  */
final class FetchPeers[F[_], Q, A, G, E](
    facts: FetchFacts[F, LeiosPeerLifetimeId[Q], A, G, E],
    outstanding: MVar[F, FetchOutstanding[LeiosPeerLifetimeId[Q]]]
)(using F: Temporal[F], order: Order[Q])
    extends LeiosPeerOffers[F, Q]:
  private type Id = LeiosPeerLifetimeId[Q]

  /** `withLeiosFetchPeer` (`Kernel.hs:320-373` at ee9649b0): the key of the peer's registration,
    * which the first of its mini-protocols makes and the others share. The first to end unregisters
    * the peer and gives back what it had in flight, so that other peers are asked; the decision
    * assigns those still running nothing more.
    *
    * The peer goes, with its session, under `outstanding`, where the decision reads the peers: a
    * request is never assigned to a peer whose requests were given back already.
    */
  def registered(peer: Q, isBig: IsBigLedgerPeer)(using
      Raise[F, RuntimeError]
  ): Resource[F, Id] =
    Resource.make(facts.register(PeerTable.existing(peer), LeiosPeerLifetimeId(peer, _), isBig))(
      id => outstanding.evalUpdate(o => facts.unregister(id).as(o.removePeer(id)))
    )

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
