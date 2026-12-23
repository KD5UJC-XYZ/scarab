// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.consensus.leios.LeiosView
import xyz.kd5ujc.scarab.consensus.leios.EbBounds
import cats.effect.{Async, Clock}
import cats.effect.std.AtomicCell
import cats.mtl.Raise
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import scala.concurrent.duration.FiniteDuration
import xyz.kd5ujc.scarab.consensus.leios.{
  AnnouncementFields,
  AnnouncingHeader,
  ElState,
  LeiosRollForward
}
import xyz.kd5ujc.scarab.consensus.state.ChainDepState
import xyz.kd5ujc.scarab.ledger.{Header, LeiosHeader, PeerError}
import xyz.kd5ujc.scarab.node.leiosfetch.Admission
import xyz.kd5ujc.scarab.protocol.{ChainSync, Era}

/** What a ChainSync client of the Leios build does with the headers it accepts, for one connection:
  * the roll-forward of a validated header and the headers of an accepted jump.
  */
trait LeiosChainSync[F[_]](using F: cats.Monad[F]):
  /** `leiosMsgRollForwardCallback` (`Ouroboros/Consensus/Network/NodeToNode.hs` 484-510 at
    * ouroboros-consensus 2416493b), with the validated `header` and the header state as of its
    * predecessor, `predecessor`, which carries the Leios ledger view of the predecessor's slot. A
    * peer whose roll-forward claims a second endorser block certified for an election raises
    * [[PeerError.LeiosTwoCertificationClaims]].
    */
  def rolledForward(header: Header, predecessor: NodeHeaderState)(using
      Raise[F, PeerError]
  ): F[Unit] =
    LeiosChainSync.leiosHeader(header).traverse_(rolledForwardLeios(_, predecessor))

  /** [[rolledForward]] of a Dijkstra header, read as the Leios header it is. */
  def rolledForwardLeios(header: LeiosHeader, predecessor: NodeHeaderState)(using
      Raise[F, PeerError]
  ): F[Unit]

  /** `recordLeiosJumpOffers` (`MiniProtocol/LeiosFetch/Kernel.hs:395-413` of ouroboros-consensus
    * d6856cd1): the dynamo's candidate fragment an accepted jump offered, its `anchor` and its
    * headers oldest first, each with the header state as of its predecessor where it is known. The
    * headers this peer's earlier jump did not cover ([[LeiosChainSync.pastJumped]]) are counted as
    * its offers, as their roll-forwards would have been, and announce nothing.
    */
  def jumped(anchor: ChainSync.Point, headers: Vector[(Header, Option[NodeHeaderState])])(using
      Raise[F, PeerError]
  ): F[Unit]

object LeiosChainSync:
  /** The central state of the announcements the node has counted and relays, shared by every
    * connection (`getLeiosCentralState`, `LeiosDemoLogic/Announcements.hs` 238-268 at 2416493b).
    */
  type Central[F[_]] = AtomicCell[F, LeiosCentral[F]]

  /** The handling of `vars` ' connection, over the fetch logic's `shared` state, the node's
    * `central` announcements; `onset` places a slot on the wall clock since the system start, for
    * the age of the endorser blocks it announces, and `slotOnset` in picoseconds since the Unix
    * epoch, for the age of an announcement, which decides under `limits` whether it is relayed.
    */
  def apply[F[_], P](
      shared: LeiosFetchShared[F, P],
      vars: LeiosPeerVars[F],
      central: Central[F],
      onset: BigInt => F[Option[FiniteDuration]],
      slotOnset: BigInt => F[BigInt],
      limits: LeiosAnnouncementAgeLimits
  )(using F: Async[F]): LeiosChainSync[F] = new LeiosChainSync[F]:
    def rolledForwardLeios(header: LeiosHeader, predecessor: NodeHeaderState)(using
        Raise[F, PeerError]
    ): F[Unit] =
      offers(header, predecessor) *> AnnouncingHeader.of(header).traverse_(announced(header, _))

    def jumped(anchor: ChainSync.Point, headers: Vector[(Header, Option[NodeHeaderState])])(using
        Raise[F, PeerError]
    ): F[Unit] =
      vars.jumpedThrough.get.flatMap { jumpedThrough =>
        pastJumped(jumpedThrough, anchor, headers)
          .collect { case (h, Some(predecessor)) => h -> predecessor }
          .traverse_((h, predecessor) => leiosHeader(h).traverse_(offers(_, predecessor))) *>
          // `AF.headPoint (jTheirFragment jumpInfo)`
          vars.jumpedThrough.set(headers.lastOption.fold(anchor)((h, _) => h.point))
      }

    /** `recordLeiosCertOffer` (`MiniProtocol/LeiosFetch/Kernel.hs:313-357` of ouroboros-consensus
      * d6856cd1): a certifying header's claim is counted, then the endorser block its predecessor
      * announced is recorded as offered, body and closure, at the bound of the predecessor's view.
      */
    private def offers(header: LeiosHeader, predecessor: NodeHeaderState)(using
        Raise[F, PeerError]
    ): F[Unit] =
      val (state, bound) = predecessor match
        case NodeHeaderState.Shelley(protocol, _, _, _, leiosView, _) =>
          (
            protocol.dep match
              case ChainDepState.Praos2(p) => Some(p)
              case ChainDepState.Praos(_) | ChainDepState.TPraos(_) | ChainDepState.PBft(_) =>
                None
            ,
            ebBounds(leiosView)
          )
        case _: NodeHeaderState.Byron => (None, Some(EbBounds.zero))
      state.flatMap(LeiosRollForward.certifiedAnnouncement(header, _)).traverse_ { fields =>
        // without the predecessor's view neither is recorded (`SJust llv`, `Kernel.hs:337-354` at
        // d6856cd1)
        bound.traverse_(b =>
          claim(fields) *>
            shared.recordOffer(vars, fields.point, LeiosRollForward.certRbOffer(fields, b))
        )
      }

    /** `noteCertificationClaim` ([[LeiosFetchShared.noteClaim]]): a second endorser block claimed
      * certified for one election ends the connection.
      */
    private def claim(fields: AnnouncementFields)(using Raise[F, PeerError]): F[Unit] =
      shared
        .noteClaim(vars, fields.election, fields.ebHash)
        .flatMap(
          _.fold(
            two =>
              PeerError
                .LeiosTwoCertificationClaims(
                  two.election.slot,
                  two.election.pool,
                  two.alreadyClaimed,
                  two.claimed
                )
                .raise,
            F.pure
          )
        )

    /** `processAnnouncementCentrally` for an announcement received over ChainSync
      * (`LeiosDemoLogic.hs` 1777-1853 at 2416493b): counted once per election, at most twice, and
      * relayed to the peers the node's LeiosNotify servers run for (`onAnnouncementCentral`,
      * `Announcements.hs` 338-414; [[LeiosCentral.announced]]) where it is at most
      * `maxAnnouncementAgeSend` old by the clock once the header is validated, as rc-2026w49
      * accepts the announcement of a header ChainSync validated as one from a LeiosNotify peer
      * (`leiosMsgRollForwardCallback`'s `validHeaderAnnouncement` and `onValidAnnouncement`,
      * ouroboros-consensus a65b396b
      * `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Network/NodeToNode.hs:479-490`;
      * [[ShouldRelay.asOf]]): a downstream peer disconnects one that relays an announcement older
      * than its `maxAnnouncementAgeRecv`, or of a slot before its immutable tip, as a catching-up
      * node's roll-forwards are ([[processCentrally]]).
      */
    private def announced(header: LeiosHeader, anc: AnnouncingHeader)(using
        Raise[F, PeerError]
    ): F[Unit] =
      // its age read once the header is validated (`validHeaderAnnouncement`, ouroboros-consensus
      // a65b396b `Ouroboros/Consensus/MiniProtocol/LeiosNotify/Client/Announcements/
      // Validation.hs:355-377`), which is the time it is accepted at; whether it is relayed is
      // judged as it is accepted
      (onset(header.slot), slotOnset(header.slot), Clock[F].realTimeInstant).flatMapN(
        (at, slotAt, now) =>
          processCentrally(shared, central)(
            ShouldRelay.asOf(limits, slotAt)(Clock[F].realTimeInstant),
            anc,
            at,
            LeiosNotifyHandling.picos(now)
          )
      )

  /** An announcement a peer relayed, over ChainSync or LeiosNotify, once validated
    * (`onValidAnnouncement`, `Ouroboros/Consensus/Leios/AnnounceState.hs` of ouroboros-consensus
    * d6856cd1): counted once per election, at most twice, unless it is pruned already, and relayed
    * where `relay` says so as it is counted to the peers the node's LeiosNotify servers run for
    * ([[LeiosCentral.announced]]). A new one is accepted and, if it is its election's first, queued
    * for the fetch logic's focuser with the onset `at` of its slot (`enqueueLeiosAnnouncement`,
    * `MiniProtocol/LeiosFetch/Kernel.hs:553-567` of ouroboros-consensus ee9649b0), all in the step
    * that counts it, so this waits, with nothing accepted, while 128 are queued
    * (`NodeToNode.hs:486-492` and `LeiosNotify/Client/State.hs:426-435` there). Where the node's
    * fetch takes nothing more the client ends, as `WorkClosed` ends it there
    * ([[PeerError.LeiosAnnouncementUnadmitted]]).
    */
  def processCentrally[F[_], P](
      shared: LeiosFetchShared[F, P],
      central: Central[F]
  )(
      relay: F[ShouldRelay],
      anc: AnnouncingHeader,
      at: Option[FiniteDuration],
      acceptedAt: BigInt
  )(using
      F: Async[F],
      raise: Raise[F, PeerError]
  ): F[Unit] =
    val admit: Option[ElState[AnnouncingHeader]] => F[Admission[F]] =
      case Some(ElState.OneAnnouncement(_)) =>
        shared.receipts.admitAnnouncement(
          anc.headerHash,
          LeiosAnnouncementToFocus(anc.fields, at)
        )
      case Some(ElState.TwoAnnouncements(_, _)) | None => F.pure(Admission.Admitted())
    // accepted at `acceptedAt`, the time its age was read at (`announcementAge`, ouroboros-consensus
    // a65b396b `Ouroboros/Consensus/MiniProtocol/LeiosNotify/Client/Announcements/Validation.hs:
    // 335-346, 355-377`): a LeiosNotify announcement's before its header is validated, one over
    // ChainSync once it is
    LeiosCentral
      .announced(central, relay, anc, admit, shared.accepted(anc, acceptedAt))
      .flatMap(
        _.fold(
          _ => PeerError.LeiosAnnouncementUnadmitted(anc.header.point).raise[F, Unit],
          F.pure
        )
      )

  /** `past` of `headersWithPredecessorStates` (`MiniProtocol/LeiosFetch/Kernel.hs:415-448` at
    * d6856cd1): the headers of a fragment from `anchor` after the point `jumpedThrough`. Successive
    * jumps along one chain overlap in all but their newest headers, so if this fragment holds the
    * newest header of the previous jump, the headers up to it were covered then. If it does not
    * hold that point, all of the fragment is walked.
    */
  def pastJumped[A](
      jumpedThrough: ChainSync.Point,
      anchor: ChainSync.Point,
      headers: Vector[(Header, A)]
  ): Vector[(Header, A)] =
    if anchor == jumpedThrough then headers
    else headers.drop(headers.lastIndexWhere((h, _) => h.point == jumpedThrough) + 1)

  /** The Leios header of a Dijkstra header the gate validated, which decoded it as this does; none
    * for a header of another era, which neither offers nor announces.
    */
  def leiosHeader(header: Header): Option[LeiosHeader] = header match
    case h: Header.Shelley if h.era == Era.Dijkstra => LeiosHeader.decode(h.raw).toOption
    case _: Header.Shelley | _: Header.Byron        => None

  /** The predecessor's body and closure limits (ouroboros-consensus d6856cd1,
    * `MiniProtocol/LeiosFetch/Kernel.hs:351`). Earlier eras use zero limits. An unknown view
    * supplies neither.
    */
  def ebBounds(bound: LeiosView): Option[EbBounds] = bound match
    case LeiosView.Of(bound, _, _) => Some(bound)
    case LeiosView.WithoutLeios    => Some(EbBounds.zero)
    case LeiosView.Unknown         => None
