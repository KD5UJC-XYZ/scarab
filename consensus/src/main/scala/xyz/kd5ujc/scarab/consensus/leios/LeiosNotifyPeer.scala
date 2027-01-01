// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios

import cats.Monad
import cats.data.EitherT
import cats.syntax.all.*
import scala.collection.immutable.SortedMap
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

  /** No verdict yet, and none of the reference's: the header reuses an operational certificate and
    * this node does not hold the block it extends, so it cannot say whether the chain shows the
    * certificate. The reference judges an announcement by the immutable tip's state alone, never by
    * the block it extends, and counts every announcement it does not refuse, so that the offers and
    * votes that follow are held to it (ouroboros-consensus e77b540d
    * `MiniProtocol/LeiosNotify/Client/Announcements/Validation.hs:11-18, 246-283`,
    * `Client/State.hs:325-342`). So here the announcement is counted as the peer's, nothing is run
    * for it, and it is kept among the peer's deferred announcements to be judged again
    * ([[LeiosNotifyPeerState.rejudged]]), as Dingo's prototype keeps it (`deferLeiosAnnouncement`,
    * dingo 26b3e8653 `ouroboros/leiosnotify.go:3438-3452, 3562-3596`).
    */
  case Defer

/** What an announcement left of the peer's announcements: recorded among them, or recorded and put
  * off with nothing run for it yet ([[AnnouncementVerdict.Defer]]).
  */
enum AnnouncementOutcome:
  /** The peer's announcements with this one counted. */
  def announcements: LeiosAnnouncements[AnnouncingHeader]

  case Recorded(announcements: LeiosAnnouncements[AnnouncingHeader])
  case Deferred(announcements: LeiosAnnouncements[AnnouncingHeader])

/** What one LeiosNotify client remembers of its upstream peer (`LeiosNotifyPeerState`,
  * `LeiosDemoLogic.hs` 2140-2164 at ouroboros-consensus 2416493b): the slot its announcements and
  * offers were pruned to, what it announced, for the dedup and the equivocation count, and which
  * parts it offered of each point, so that repeating either costs it the connection. The offers are
  * kept here, not read back from the fetch logic's offerings, which it evicts from as it acts. The
  * announcing blocks it sent, by hash with their election slots, and the election slots and seats
  * it voted in hold its votes to them (`lnpsAnnouncedRbHashes`, `lnpsVotes`, ouroboros-consensus
  * a65b396b `Ouroboros/Consensus/MiniProtocol/LeiosNotify/Client/State.hs:119-123`).
  */
final case class LeiosNotifyPeerState(
    pruneSlot: Word64,
    announcements: LeiosAnnouncements[AnnouncingHeader],
    offers: SortedMap[EbPoint, PeerOffer],
    announcedRbHashes: Map[Bytes, Word64],
    votes: Set[(Word64, SeatId)],
    deferred: Map[Bytes, AnnouncingHeader]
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
          votes.filter((slot, _) => slot.toBigInt >= tip.toBigInt),
          deferred.filter((_, anc) => anc.fields.election.slot.toBigInt >= tip.toBigInt)
        )
      case Some(_) | None => this

  /** The announcing block of `rbHash`, of slot `slot`, sent by this peer and accepted from it
    * (`onLeiosNotifyAnnouncement`'s `lnpsAnnouncedRbHashes`, ouroboros-consensus a65b396b
    * `Client/State.hs:336-341`), so that its votes can be held to it.
    */
  def announcedBlock(rbHash: Bytes, slot: Word64): LeiosNotifyPeerState =
    copy(announcedRbHashes = announcedRbHashes.updated(rbHash, slot))

  /** `anc`, counted as this peer's and put off ([[AnnouncementVerdict.Defer]]), kept to be judged
    * again by its announcing block's hash; not kept where the peer already has
    * [[LeiosNotifyPeerState.maxDeferred]] put off, and then only the block's arrival over ChainSync
    * processes it.
    */
  def deferring(anc: AnnouncingHeader): LeiosNotifyPeerState =
    if deferred.sizeIs < LeiosNotifyPeerState.maxDeferred then
      copy(deferred = deferred.updated(anc.headerHash, anc))
    else this

  /** Whether this peer sent the announcing block of `rbHash`: a vote for any other costs it the
    * connection (`ExnLeiosVoteWithoutAnnouncement`, ouroboros-consensus a65b396b
    * `Client/State.hs:474-477`).
    */
  def sentAnnouncingBlock(rbHash: Bytes): Boolean = announcedRbHashes.contains(rbHash)

  /** The election slot of the announcing block of `rbHash` this peer sent, if it sent it. */
  def announcingSlot(rbHash: Bytes): Option[Word64] = announcedRbHashes.get(rbHash)

  /** Whether this peer sent a vote of seat `seat` in election slot `slot` (`lnpsVotes`,
    * ouroboros-consensus a65b396b `MiniProtocol/LeiosNotify/Client/State.hs:122-123`).
    */
  def votedIn(slot: Word64, seat: SeatId): Boolean = votes.contains((slot, seat))

  /** This peer's vote of seat `seat` in election slot `slot` recorded. */
  def voted(slot: Word64, seat: SeatId): LeiosNotifyPeerState =
    copy(votes = votes + ((slot, seat)))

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
      Set.empty,
      Map.empty
    )

  /** How many announcements of one peer are kept to be judged again: what Dingo's prototype keeps
    * of one connection (`leiosMaxDeferredAnnouncementsPerSource`, dingo 26b3e8653
    * `ouroboros/leiosnotify.go:148-151`).
    */
  val maxDeferred: Int = 16

  /** The peer's deferred announcements judged again, in the order of their slots: one still put off
    * is kept; one to process is run and kept no longer; one ignored, or too old by now, is kept no
    * longer and nothing is run, its arrival having been in time; one now invalid refuses the peer
    * with it, as it would have on arrival. The announcements stay counted whatever the verdict.
    */
  def rejudged[F[_]: Monad, V](
      validate: AnnouncingHeader => F[AnnouncementVerdict[V]],
      process: (AnnouncingHeader, V) => F[Unit],
      st: LeiosNotifyPeerState
  ): EitherT[F, (AnnouncingHeader, AnnouncementError), LeiosNotifyPeerState] =
    type Refusal = (AnnouncingHeader, AnnouncementError)
    type Step[A] = EitherT[F, Refusal, A]
    st.deferred.values.toVector
      .sortBy(anc => (anc.fields.election.slot.toBigInt, anc.headerHash.hex))
      .foldM[Step, LeiosNotifyPeerState](st) { (acc, anc) =>
        val settled = acc.copy(deferred = acc.deferred - anc.headerHash)
        EitherT[F, Refusal, LeiosNotifyPeerState](validate(anc).flatMap {
          case AnnouncementVerdict.Defer => Monad[F].pure(acc.asRight[Refusal])
          case AnnouncementVerdict.Process(validated) =>
            process(anc, validated).as(settled.asRight[Refusal])
          case AnnouncementVerdict.Ignore | AnnouncementVerdict.TooOld =>
            Monad[F].pure(settled.asRight[Refusal])
          case AnnouncementVerdict.Invalid(invalidity) =>
            val refusal: Refusal = (anc, AnnouncementError.Invalid(invalidity))
            Monad[F].pure(refusal.asLeft[LeiosNotifyPeerState])
        })
      }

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
  ): EitherT[F, AnnouncementError, AnnouncementOutcome] =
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
          EitherT.leftT[F, AnnouncementOutcome](AnnouncementError.TooOld)
        case AnnouncementVerdict.Invalid(invalidity) =>
          EitherT.leftT[F, AnnouncementOutcome](AnnouncementError.Invalid(invalidity))
        case AnnouncementVerdict.Ignore =>
          EitherT.rightT[F, AnnouncementError](AnnouncementOutcome.Recorded(next))
        case AnnouncementVerdict.Defer =>
          EitherT.rightT[F, AnnouncementError](AnnouncementOutcome.Deferred(next))
        case AnnouncementVerdict.Process(validated) =>
          EitherT.liftF(process(anc, validated).as(AnnouncementOutcome.Recorded(next)))
    yield kept
