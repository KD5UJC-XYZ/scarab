// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.{AnnouncingHeader, ElId}
import xyz.kd5ujc.scarab.network.LeiosNotifyServer.Reply
import xyz.kd5ujc.scarab.protocol.{EbPoint, HfcHeader}

/** What an rc-2026w49 LeiosNotify client holds its upstream peer to, written down from the
  * reference itself rather than from Scarab's client: the per-peer state and every check whose
  * failure ends the connection (ouroboros-consensus a65b396b
  * `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/LeiosNotify/Client/State.hs`,
  * `Client/Announcements.hs` and `Client/Announcements/Validation.hs`, and the client's dispatch,
  * `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Network/NodeToNode/LeiosNotify.hs:127-172`).
  * A downstream reference peer of Scarab's runs these checks on every reply Scarab's LeiosNotify
  * server sends; one that fails disconnects Scarab. The model judges a reply as the peer would at
  * the moment it arrives ([[LeiosNotifyClientOracle.Arrival]]), with the peer's state pruned to the
  * peer's own immutable tip, the strictest the reference's pruner can leave it
  * (`leiosImmutableTipPruner`,
  * `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel.hs:1104-1128`
  * at a65b396b).
  *
  * Left out, as no relay decision of Scarab's reaches them: a header's signature, election proof
  * and envelope (`validateAnnouncementHeader`'s `HeaderInvalid` and `RbHeaderEnvelopeInvalid`), a
  * stale operational-certificate counter (which is accepted from the peer, never refused), and a
  * vote's seat and signature (`ExnLeiosInvalidVote`, judged by the vote state after the checks
  * here). Scarab relays only headers it validated and votes its vote state counted.
  */
object LeiosNotifyClientOracle:
  private val PicosPerSecond: BigInt = BigInt(10).pow(12)

  /** `maxAnnouncementAgeRecv` of `defaultLeiosAnnouncementAgeLimits` (`Validation.hs:478-480` at
    * a65b396b): ten minutes, in picoseconds.
    */
  val MaxAnnouncementAgeRecv: BigInt = PicosPerSecond * 600

  /** `voteLateGrace` (`State.hs:518-525` at a65b396b): 60 seconds, in picoseconds. */
  val VoteLateGrace: BigInt = PicosPerSecond * 60

  /** What the receiving peer knows when a reply arrives: the clock `now`, the slot of its immutable
    * tip `immTip`, the first slot that tip cannot forecast to `horizon` (`forecastFor` 's
    * `OutsideForecastRange`), the onset of a slot, the most bytes an endorser block of a slot may
    * have (`llvMaxEbBodySize`, none where the slot has no Leios), the vote window of a slot
    * (`leiosVoteWindow`, `State.hs:434-447` at a65b396b), and the clock skew it allows
    * (`ClockSkew`), every time in picoseconds since the Unix epoch.
    */
  final case class Arrival(
      now: BigInt,
      immTip: BigInt,
      horizon: BigInt,
      onset: BigInt => BigInt,
      maxEbBodySize: BigInt => Option[BigInt],
      voteWindow: BigInt => (BigInt, BigInt),
      skew: BigInt
  )

  /** Why the receiving peer ends the connection: each of the reference's exceptions, by the
    * constructor it throws.
    */
  enum Violation derives CanEqual:
    /** `ExnLeiosNotifyAnnouncementMissing` (`State.hs:282-284` at a65b396b). */
    case AnnouncementMissing

    /** `ErrRepeat` (`Announcements.hs:109-110` at a65b396b). */
    case AnnouncementRepeat(election: ElId)

    /** `ErrThird` (`Announcements.hs:111-112` at a65b396b). */
    case AnnouncementThird(election: ElId)

    /** `HeaderArrivalException` of the in-future check (`Validation.hs:296-301` at a65b396b): a
      * slot that begins later than the allowed skew.
      */
    case AnnouncementFarFuture(election: ElId)

    /** `ErrTooOld` (`Announcements.hs:115-118`, `Validation.hs:335-338` at a65b396b). */
    case AnnouncementTooOld(election: ElId, age: BigInt)

    /** `SlotBeforeImmutableTip` (`Validation.hs:137-150, 254-258` at a65b396b). */
    case AnnouncementSlotBeforeImmutableTip(election: ElId)

    /** `OutsideHorizon` (`Validation.hs:130-136, 259-263` at a65b396b). */
    case AnnouncementOutsideHorizon(election: ElId)

    /** `ExnLeiosOfferTooOld` (`State.hs:195-205` at a65b396b). */
    case OfferTooOld(point: EbPoint, prunedTo: BigInt)

    /** `ExnLeiosRepeatedBlockOffer` (`State.hs:189-190` at a65b396b). */
    case RepeatedBlockOffer(point: EbPoint)

    /** `ExnLeiosBlockOfferWithoutAnnouncement` (`State.hs:176-180` at a65b396b). */
    case BlockOfferWithoutAnnouncement(point: EbPoint)

    /** `ExnLeiosBlockOfferOutsideHorizon` (`State.hs:206-209` at a65b396b). */
    case BlockOfferOutsideHorizon(point: EbPoint)

    /** `ExnLeiosBlockOfferBadSize` (`State.hs:181-188` at a65b396b). */
    case BlockOfferBadSize(point: EbPoint, claimed: BigInt, bound: BigInt)

    /** `ExnLeiosClosureOfferWithoutAnnouncement` (`State.hs:191-192` at a65b396b). */
    case ClosureOfferWithoutAnnouncement(point: EbPoint)

    /** `ExnLeiosRepeatedClosureOffer` (`State.hs:193-194` at a65b396b). */
    case RepeatedClosureOffer(point: EbPoint)

    /** `ExnLeiosVoteWithoutAnnouncement` (`State.hs:346-348` at a65b396b). */
    case VoteWithoutAnnouncement(rbHash: Bytes)

    /** `ExnLeiosRepeatedVote` (`State.hs:349-353` at a65b396b). */
    case RepeatedVote(slot: BigInt, seat: Int)

    /** `ExnLeiosVoteTooEarly` (`State.hs:355-364` at a65b396b). */
    case VoteTooEarly(rbHash: Bytes, slot: BigInt)

    /** `ExnLeiosVoteTooLate` (`State.hs:365-376` at a65b396b). */
    case VoteTooLate(rbHash: Bytes, slot: BigInt)

    /** `ExnLeiosVoteOutsideHorizon` (`State.hs:377-384` at a65b396b). */
    case VoteOutsideHorizon(rbHash: Bytes, slot: BigInt)

  /** `LeiosNotifyPeerState` (`State.hs:109-124` at a65b396b): the slot it was pruned to, what the
    * peer announced per election, which points it offered the body and the closure of, the
    * announcing blocks it sent with their election slots, and the slots and seats it voted in.
    */
  final case class PeerState(
      prunedTo: BigInt,
      announcements: Map[ElId, Vector[AnnouncingHeader]],
      bodyOffers: Set[EbPoint],
      closureOffers: Set[EbPoint],
      announcedRbHashes: Map[Bytes, BigInt],
      votes: Set[(BigInt, Int)]
  ):
    /** `pruneLeiosNotifyPeerState` (`State.hs:142-168` at a65b396b): everything of an election
      * before the immutable tip's slot forgotten, where the state was pruned to a lower one.
      */
    def prunedToImmTip(immTip: BigInt): PeerState =
      if prunedTo >= immTip then this
      else
        val (gone, kept) = announcements.partition((el, _) => el.slot.toBigInt < immTip)
        PeerState(
          immTip,
          kept,
          bodyOffers.filter(_.slot.toBigInt >= immTip),
          closureOffers.filter(_.slot.toBigInt >= immTip),
          announcedRbHashes -- gone.valuesIterator.flatten.map(_.headerHash),
          votes.filter((slot, _) => slot >= immTip)
        )

    /** `announcedIt` (`State.hs:272-277` at a65b396b): an announcement of the endorser block among
      * the peer's announcements of elections in the point's slot.
      */
    def announcedIt(point: EbPoint): Boolean =
      announcements.exists((el, ancs) =>
        el.slot.toBigInt == point.slot.toBigInt && ancs.exists(_.fields.ebHash == point.hash)
      )

  object PeerState:
    /** `emptyLeiosNotifyPeerState` (`State.hs:129-138` at a65b396b). */
    val empty: PeerState =
      PeerState(BigInt(0), Map.empty, Set.empty, Set.empty, Map.empty, Set.empty)

  /** One reply judged at `at`, with the announcement each header carries read by `announcement`;
    * the peer's state after it, or why the peer ends the connection.
    */
  def judge(
      announcement: Bytes => Option[AnnouncingHeader]
  )(state: PeerState, reply: Reply, at: Arrival): Either[Violation, PeerState] =
    val st = state.prunedToImmTip(at.immTip)
    reply match
      case Reply.Announcement(HfcHeader.Dijkstra(raw)) =>
        announcement(raw).toRight(Violation.AnnouncementMissing).flatMap(announced(st, _, at))
      case Reply.Announcement(_)       => Left(Violation.AnnouncementMissing)
      case Reply.BlockOffer(point, sz) => blockOffer(st, point, BigInt(sz.toLong), at)
      case Reply.BlockTxsOffer(point)  => closureOffer(st, point)
      // `checkLeiosVotes` holds each vote of a message to the state the ones before it left
      case Reply.Votes(votes) =>
        votes.toVector.foldLeftM(st)((s, vote) =>
          voted(s, vote.announcingRbHash.bytes, vote.voter.index, at)
        )

  /** `onLeiosNotifyAnnouncement` (`State.hs:321-341` at a65b396b): counted first
    * (`Announcements.insert`, `Announcements.hs:123-144`), then validated (`announcementValidity`,
    * `Validation.hs:305-349`): the in-future check, the age against `maxAnnouncementAgeRecv`, the
    * slot against the immutable tip and its forecast horizon; then the announcing block recorded by
    * its hash.
    */
  private def announced(
      st: PeerState,
      anc: AnnouncingHeader,
      at: Arrival
  ): Either[Violation, PeerState] =
    val el = anc.fields.election
    val slot = el.slot.toBigInt
    for
      counted <- st.announcements.get(el) match
        case None => Right(Vector(anc))
        case Some(Vector(first)) =>
          Either.cond(
            first.headerHash != anc.headerHash,
            Vector(first, anc),
            Violation.AnnouncementRepeat(el)
          )
        case Some(_) => Left(Violation.AnnouncementThird(el))
      onset = at.onset(slot)
      _ <- Either.cond(onset - at.now <= at.skew, (), Violation.AnnouncementFarFuture(el))
      // the in-future check waits until the onset of a near-future slot, so the age is never below 0
      age = (at.now - onset).max(0)
      _ <- Either.cond(age <= MaxAnnouncementAgeRecv, (), Violation.AnnouncementTooOld(el, age))
      _ <- Either.cond(slot >= at.immTip, (), Violation.AnnouncementSlotBeforeImmutableTip(el))
      _ <- Either.cond(slot < at.horizon, (), Violation.AnnouncementOutsideHorizon(el))
    yield st.copy(
      announcements = st.announcements.updated(el, counted),
      announcedRbHashes = st.announcedRbHashes.updated(anc.headerHash, slot)
    )

  /** `checkLeiosBlockOffer` (`State.hs:224-250` at a65b396b): not below the slot pruned to, not
    * offered before, announced by this peer, within the forecast horizon, and at a size above zero
    * and at most the ledger's bound for the slot (zero without Leios).
    */
  private def blockOffer(
      st: PeerState,
      point: EbPoint,
      claimed: BigInt,
      at: Arrival
  ): Either[Violation, PeerState] =
    val slot = point.slot.toBigInt
    val bound = at.maxEbBodySize(slot).getOrElse(BigInt(0))
    for
      _ <- Either.cond(slot >= st.prunedTo, (), Violation.OfferTooOld(point, st.prunedTo))
      _ <- Either.cond(!st.bodyOffers.contains(point), (), Violation.RepeatedBlockOffer(point))
      _ <- Either.cond(st.announcedIt(point), (), Violation.BlockOfferWithoutAnnouncement(point))
      _ <- Either.cond(slot < at.horizon, (), Violation.BlockOfferOutsideHorizon(point))
      _ <- Either.cond(
        claimed != 0 && claimed <= bound,
        (),
        Violation.BlockOfferBadSize(point, claimed, bound)
      )
    yield st.copy(bodyOffers = st.bodyOffers + point)

  /** `checkLeiosClosureOffer` (`State.hs:258-270` at a65b396b). */
  private def closureOffer(st: PeerState, point: EbPoint): Either[Violation, PeerState] =
    for
      _ <- Either.cond(
        point.slot.toBigInt >= st.prunedTo,
        (),
        Violation.OfferTooOld(point, st.prunedTo)
      )
      _ <- Either.cond(!st.closureOffers.contains(point), (), Violation.RepeatedClosureOffer(point))
      _ <- Either.cond(st.announcedIt(point), (), Violation.ClosureOfferWithoutAnnouncement(point))
    yield st.copy(closureOffers = st.closureOffers + point)

  /** One vote of `checkLeiosVotes` (`State.hs:471-516` at a65b396b): for an announcing block this
    * peer sent, the first from its seat in its election's slot, not behind the immutable tip,
    * within the forecast horizon, and within its window, widened by the skew before and
    * `voteLateGrace` after.
    */
  private def voted(
      st: PeerState,
      rbHash: Bytes,
      seat: Int,
      at: Arrival
  ): Either[Violation, PeerState] =
    for
      slot <- st.announcedRbHashes.get(rbHash).toRight(Violation.VoteWithoutAnnouncement(rbHash))
      _ <- Either.cond(!st.votes.contains(slot -> seat), (), Violation.RepeatedVote(slot, seat))
      _ <- Either.cond(slot >= at.immTip, (), Violation.VoteTooLate(rbHash, slot))
      _ <- Either.cond(slot < at.horizon, (), Violation.VoteOutsideHorizon(rbHash, slot))
      _ <- at.maxEbBodySize(slot).toRight(Violation.VoteWithoutAnnouncement(rbHash))
      (from, until) = at.voteWindow(slot)
      _ <- Either.cond(at.now >= from - at.skew, (), Violation.VoteTooEarly(rbHash, slot))
      _ <- Either.cond(at.now <= until + VoteLateGrace, (), Violation.VoteTooLate(rbHash, slot))
    yield st.copy(votes = st.votes + (slot -> seat))
