// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios

import cats.Monad
import cats.data.EitherT
import cats.syntax.all.*
import scala.collection.immutable.{BitSet, SortedMap}
import xyz.kd5ujc.scarab.consensus.leios.LeiosOrders.given
import xyz.kd5ujc.scarab.ledger.{
  AnnouncementError,
  AnnouncementInvalidity,
  InvalidOffer,
  OfferedPart
}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.bls.SeatId
import xyz.kd5ujc.scarab.protocol.EbPoint
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word32, Word64}

/** The verdict of an announcement's validation (`AnnouncementVerdict`,
  * `LeiosDemoLogic/Announcements.hs` 180-199 at ouroboros-consensus 2416493b): too old, invalid,
  * accepted from the peer but neither processed nor relayed, or processed with what the validation
  * found, `V`.
  */
enum AnnouncementVerdict[+V]:
  /** `VerdictTooOld`: raised as [[AnnouncementError.TooOld]]. */
  case TooOld

  /** `VerdictInvalid`: raised as [[AnnouncementError.Invalid]]. */
  case Invalid(invalidity: AnnouncementInvalidity)

  /** `VerdictIgnore`: a stale operational-certificate counter. */
  case Ignore

  /** `VerdictProcess`. */
  case Process(validated: V)

/** A vote's seat that its election's committee holds, with that election's slot, as
  * [[ElectionCommittee]] pairs them. Only [[ResolvedSeat.resolve]] makes one, so the record of a
  * peer's votes, which takes nothing else ([[LeiosPeerVotes#voted]]), holds for each election only
  * seats of its committee, at most as many as it has, whatever the order of the checks before it
  * (`lnpsVotes`, ouroboros-consensus ee9649b0
  * `Ouroboros/Consensus/MiniProtocol/LeiosNotify/Client/State.hs:133-137`). Not a case class, whose
  * product mirror would make one with no committee.
  */
final class ResolvedSeat private (val slot: Word64, val seat: SeatId)

object ResolvedSeat:
  /** `resolveLeiosSeat` (`Client/State.hs:614-615` at ouroboros-consensus ee9649b0): `seat` in
    * `election`, where its committee has it.
    */
  def resolve(election: ElectionCommittee[?], seat: SeatId): Option[ResolvedSeat] =
    election.seats.seat(seat).as(new ResolvedSeat(election.slot, seat))

/** The seats a peer sent votes of in one slot (`LeiosSeatSet`, ouroboros-consensus ee9649b0
  * `Ouroboros/Consensus/MiniProtocol/LeiosNotify/Client/State.hs:158-199`): a bit for each index up
  * to the highest, so the seats of a whole committee take a bit each. Only a resolved seat goes in.
  */
opaque type LeiosSeatSet = BitSet

object LeiosSeatSet:
  val empty: LeiosSeatSet = BitSet.empty

  extension (seats: LeiosSeatSet)
    def has(seat: SeatId): Boolean = seats.contains(seat.index)
    def including(seat: ResolvedSeat): LeiosSeatSet = seats + seat.seat.index
    def count: Int = seats.size

/** The votes received from one peer for one slot (`LeiosNotifySlotVotes`, ouroboros-consensus
  * ee9649b0 `Client/State.hs:146-156`): the seats, and `receiveUntilPicos`, the last time another
  * vote for the slot is taken, [[LeiosVoteCheck.VoteLateGrace]] included, in picoseconds since the
  * Unix epoch.
  */
final case class LeiosSlotVotes(receiveUntilPicos: BigInt, seats: LeiosSeatSet)

/** The votes received from one peer, by election slot (`lnpsVotes`, ouroboros-consensus ee9649b0
  * `Client/State.hs:133-137`). A seat goes in only resolved in its election ([[voted]]) and a slot
  * goes out only by the two prunings, so no slot's votes are filed under another; callers read them
  * by slot or whole. A class of its own, not an opaque map, which erases to a map that the peer
  * state's product mirror would take as one.
  */
final class LeiosPeerVotes private (private val bySlot: Map[Word64, LeiosSlotVotes]):
  /** The votes of election slot `slot`, if they are remembered. */
  def get(slot: Word64): Option[LeiosSlotVotes] = bySlot.get(slot)

  /** The votes of every slot remembered, to read. */
  def toMap: Map[Word64, LeiosSlotVotes] = bySlot

  /** `seat` recorded in its election slot, another vote for which is taken until
    * `receiveUntilPicos` (`Client/State.hs:616-623` at ouroboros-consensus ee9649b0).
    */
  def voted(seat: ResolvedSeat, receiveUntilPicos: BigInt): LeiosPeerVotes =
    val seats = bySlot.get(seat.slot).fold(LeiosSeatSet.empty)(_.seats)
    new LeiosPeerVotes(
      bySlot.updated(seat.slot, LeiosSlotVotes(receiveUntilPicos, seats.including(seat)))
    )

  /** The votes of the slots from `tip` on (`pruneLeiosNotifyPeerState`'s `lnpsVotes`,
    * `Client/State.hs:237` at ouroboros-consensus ee9649b0).
    */
  def prunedTo(tip: Word64): LeiosPeerVotes =
    new LeiosPeerVotes(bySlot.filter((slot, _) => slot.toBigInt >= tip.toBigInt))

  /** The votes of the slots another vote for which is still taken at `now`
    * (`pruneLeiosNotifyPeerVotes`, `Client/State.hs:244-268` at ouroboros-consensus ee9649b0).
    */
  def prunedAt(now: BigInt): LeiosPeerVotes =
    new LeiosPeerVotes(bySlot.filter((_, v) => now <= v.receiveUntilPicos))

  override def equals(other: Any): Boolean = other match
    case that: LeiosPeerVotes => (this eq that) || bySlot == that.bySlot
    case _                    => false

  override def hashCode: Int = bySlot.##

  override def toString: String = s"LeiosPeerVotes($bySlot)"

object LeiosPeerVotes:
  val empty: LeiosPeerVotes = new LeiosPeerVotes(Map.empty)

/** What one LeiosNotify client remembers of its upstream peer (`LeiosNotifyPeerState`,
  * `LeiosDemoLogic.hs` 2140-2164 at ouroboros-consensus 2416493b): the slot its announcements and
  * offers were pruned to, what it announced, for the dedup and the equivocation count, and which
  * parts it offered of each point, so that repeating either costs it the connection. The offers are
  * kept here, not read back from the fetch logic's offerings, which it evicts from as it acts. The
  * announcing blocks it sent, by hash with their election slots, and the seats it voted with in
  * each election slot hold its votes to them (`lnpsAnnouncedRbHashes`, `lnpsVotes`,
  * ouroboros-consensus ee9649b0
  * `Ouroboros/Consensus/MiniProtocol/LeiosNotify/Client/State.hs:128-141`). The votes of a slot are
  * forgotten once every other vote for it is too late, last at `votesPrunedAt`, in picoseconds
  * since the Unix epoch, before which no vote is judged any more.
  */
final case class LeiosNotifyPeerState(
    pruneSlot: Word64,
    announcements: LeiosAnnouncements[AnnouncingHeader],
    offers: SortedMap[EbPoint, PeerOffer],
    announcedRbHashes: Map[Bytes, Word64],
    votes: LeiosPeerVotes,
    votesPrunedAt: BigInt
):
  /** `pruneLeiosNotifyPeerStateToImmTip` (`LeiosDemoLogic.hs` 2166-2187): to the immutable tip's
    * slot, where it is above the slot pruned to; at the origin, or a tip not above it, unchanged.
    * The announcing blocks go with their elections (`pruneLeiosNotifyPeerState`'s
    * `lnpsAnnouncedRbHashes`, ouroboros-consensus a65b396b
    * `Ouroboros/Consensus/MiniProtocol/LeiosNotify/Client/State.hs:142-170`).
    */
  def prunedToImmTip(immTip: Option[Word64]): LeiosNotifyPeerState =
    immTip match
      case Some(tip) if pruneSlot.toBigInt < tip.toBigInt =>
        LeiosNotifyPeerState(
          tip,
          announcements.prunedToImmTip(tip),
          offers.dropWhile((point, _) => point.slot.toBigInt < tip.toBigInt),
          announcedRbHashes.filter((_, slot) => slot.toBigInt >= tip.toBigInt),
          votes.prunedTo(tip),
          votesPrunedAt
        )
      case Some(_) | None => this

  /** `pruneLeiosNotifyPeerVotes` (ouroboros-consensus ee9649b0 `Client/State.hs:244-268`): the
    * votes of each slot whose last time to be received is before `now` forgotten, whether or not
    * the immutable tip moves; at a time not after the last pruning, unchanged. Each slot is asked,
    * as a change of the voting periods can give a later slot an earlier deadline.
    */
  def prunedVotes(now: BigInt): LeiosNotifyPeerState =
    if now <= votesPrunedAt then this
    else copy(votes = votes.prunedAt(now), votesPrunedAt = now)

  /** This state, reached from an earlier one, with what was pruned of the peer's state meanwhile
    * pruned of it too, `latest` being that state now: the client handles one reply at a time, so
    * nothing but the prunings changes its peer's state while it does (`leiosNotifyClient`,
    * ouroboros-consensus ee9649b0 `Network/NodeToNode/LeiosNotify.hs:141-148`).
    */
  def prunedAs(latest: LeiosNotifyPeerState): LeiosNotifyPeerState =
    prunedToImmTip(Some(latest.pruneSlot)).prunedVotes(latest.votesPrunedAt)

  /** Whether this state and `that` were pruned to the same slot and the same time. */
  def prunedLike(that: LeiosNotifyPeerState): Boolean =
    pruneSlot == that.pruneSlot && votesPrunedAt == that.votesPrunedAt

  /** The announcing block of `rbHash`, of slot `slot`, sent by this peer and accepted from it
    * (`onLeiosNotifyAnnouncement`'s `lnpsAnnouncedRbHashes`, ouroboros-consensus a65b396b
    * `Client/State.hs:336-341`), so that its votes can be held to it.
    */
  def announcedBlock(rbHash: Bytes, slot: Word64): LeiosNotifyPeerState =
    copy(announcedRbHashes = announcedRbHashes.updated(rbHash, slot))

  /** Whether this peer sent the announcing block of `rbHash`: a vote for any other costs it the
    * connection (`ExnLeiosVoteWithoutAnnouncement`, ouroboros-consensus a65b396b
    * `Client/State.hs:474-477`).
    */
  def sentAnnouncingBlock(rbHash: Bytes): Boolean = announcedRbHashes.contains(rbHash)

  /** The election slot of the announcing block of `rbHash` this peer sent, if it sent it. */
  def announcingSlot(rbHash: Bytes): Option[Word64] = announcedRbHashes.get(rbHash)

  /** Whether this peer sent a vote of seat `seat` in election slot `slot`, and it is not forgotten
    * (`lnpsVotes`, ouroboros-consensus ee9649b0 `Client/State.hs:586-588`).
    */
  def votedIn(slot: Word64, seat: SeatId): Boolean = votes.get(slot).exists(_.seats.has(seat))

  /** This peer's vote of `seat` recorded in its election slot, another being taken until
    * `receiveUntilPicos` (ouroboros-consensus ee9649b0 `Client/State.hs:616-623`).
    */
  def voted(seat: ResolvedSeat, receiveUntilPicos: BigInt): LeiosNotifyPeerState =
    copy(votes = votes.voted(seat, receiveUntilPicos))

  /** Whether this peer announced the point's EB in its election slot (ouroboros-consensus d6856cd1,
    * LeiosNotify client `State.announcedIt`).
    */
  def announcedIt(point: EbPoint): Boolean =
    announcements.inSlot(point.slot).exists(_.fields.ebHash == point.hash)

  /** `checkLeiosBlockOffer` (ouroboros-consensus d6856cd1
    * `MiniProtocol/LeiosNotify/Client/State.hs:225-249`). Only an announced, fresh, first offer
    * needs a forecast from the immutable ledger for its own slot. An absent bound means outside the
    * forecast horizon; an era without Leios has bound zero.
    */
  def blockOffer[E](point: EbPoint, claimed: BytesSize)(
      forecast: => Either[E, Option[Word32]]
  ): Either[InvalidOffer | E, LeiosNotifyPeerState] =
    if point.slot.toBigInt < pruneSlot.toBigInt then
      Left(InvalidOffer.OfferTooOld(point, pruneSlot))
    else if offers.get(point).exists(_.offered.offersBody) then
      Left(InvalidOffer.RepeatedOffer(point, OfferedPart.Body))
    else if !announcedIt(point) then
      Left(InvalidOffer.BlockOfferWithoutAnnouncement(point, Word32.wrap(claimed.toLong)))
    else
      forecast.flatMap[InvalidOffer | E, LeiosNotifyPeerState] {
        case None => Left(InvalidOffer.BlockOfferOutsideHorizon(point))
        case Some(bound) if claimed == BytesSize.zero || claimed.toLong > bound.toLong =>
          Left(InvalidOffer.BlockOfferTooBig(point, Word32.wrap(claimed.toLong), bound))
        case Some(_) =>
          Right(offered(point, OfferedHalves.Body(claimed)))
      }

  /** `checkLeiosClosureOffer` (`LeiosDemoLogic.hs` 2256-2278): held to the same announcement as the
    * body offer and otherwise independent of it.
    */
  def closureOffer(point: EbPoint): Either[InvalidOffer, LeiosNotifyPeerState] =
    if point.slot.toBigInt < pruneSlot.toBigInt then
      Left(InvalidOffer.OfferTooOld(point, pruneSlot))
    else if offers.get(point).exists(_.offered.offersClosure) then
      Left(InvalidOffer.RepeatedOffer(point, OfferedPart.Closure))
    else if !announcedIt(point) then Left(InvalidOffer.ClosureOfferWithoutAnnouncement(point))
    else Right(offered(point, OfferedHalves.Closure))

  private def offered(point: EbPoint, halves: OfferedHalves): LeiosNotifyPeerState =
    val offer = PeerOffer(None, halves)
    copy(offers = offers.updated(point, offers.get(point).fold(offer)(offer.combine)))

object LeiosNotifyPeerState:
  /** `emptyLeiosNotifyPeerState` (`LeiosDemoLogic.hs` 2158-2164): pruned to slot 0. */
  val empty: LeiosNotifyPeerState =
    LeiosNotifyPeerState(
      Word64.fromUnsigned(0L),
      LeiosAnnouncements.empty,
      SortedMap.empty,
      Map.empty,
      LeiosPeerVotes.empty,
      BigInt(0)
    )

  /** `onAnnouncement` (`LeiosDemoLogic/Announcements.hs` 201-232 at ouroboros-consensus 2416493b):
    * the announcement counted against this peer's first ([[LeiosAnnouncements.extendLive]]: a
    * repeat or a third is refused), and only then validated, the costly part; a verdict that
    * accepts updates the peer's dedup state, one that processes runs `process` first, and one that
    * rejects refuses the announcement.
    */
  def onAnnouncement[F[_]: Monad, V](
      validate: AnnouncingHeader => F[AnnouncementVerdict[V]],
      process: (AnnouncingHeader, V) => F[Unit],
      st: LeiosAnnouncements[AnnouncingHeader],
      anc: AnnouncingHeader
  ): EitherT[F, AnnouncementError, LeiosAnnouncements[AnnouncingHeader]] =
    for
      counted <- EitherT.fromEither[F](
        st.extendLive(anc.fields.election, anc).leftMap {
          case AnnouncementRefused.Repeat => AnnouncementError.Repeat
          case AnnouncementRefused.Third  => AnnouncementError.Third
        }
      )
      (_, next) = counted
      verdict <- EitherT.liftF(validate(anc))
      kept <- verdict match
        case AnnouncementVerdict.TooOld =>
          EitherT.leftT[F, LeiosAnnouncements[AnnouncingHeader]](
            AnnouncementError.TooOld
          )
        case AnnouncementVerdict.Invalid(invalidity) =>
          EitherT.leftT[F, LeiosAnnouncements[AnnouncingHeader]](
            AnnouncementError.Invalid(invalidity)
          )
        case AnnouncementVerdict.Ignore => EitherT.rightT[F, AnnouncementError](next)
        case AnnouncementVerdict.Process(validated) =>
          EitherT.liftF(process(anc, validated).as(next))
    yield kept
