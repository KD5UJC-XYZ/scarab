// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{Async, Ref, Temporal}
import cats.mtl.{Handle, Raise}
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import fs2.concurrent.Signal
import java.time.Instant
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.consensus.HeaderRules
import xyz.kd5ujc.scarab.consensus.Praos2
import xyz.kd5ujc.scarab.consensus.leios.{
  AcceptedVote,
  AddVoteResult,
  AnnouncementOutcome,
  AnnouncementVerdict,
  AnnouncingHeader,
  BytesSize,
  LeiosNotifyPeerState,
  LeiosVoteCheck,
  OfferedHalves,
  PeerOffer,
  TipCommittee,
  VoteElection,
  VoteInvalid,
  VoteTally,
  VoteWindow
}
import xyz.kd5ujc.scarab.crypto.bls.{RbHash, Vote}
import xyz.kd5ujc.scarab.ledger.{
  AnnouncementInvalidity,
  HeaderDefect,
  HeaderError,
  InvalidOffer,
  InvalidVoteReason,
  LeiosHeader,
  LeiosNotifyFault,
  PeerError,
  VerificationDefect
}
import xyz.kd5ujc.scarab.network.{LeiosNotification, LeiosNotifyPipelined, NetworkError}
import xyz.kd5ujc.scarab.protocol.{EbPoint, HfcHeader}
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word32, Word64}

/** What a LeiosNotify client of the Leios build reads of the node: the immutable tip, read once for
  * each announcement, each offer and each message of votes, as the reference's handler reads the
  * immutable ledger once for each (`ChainDB.getImmutableLedger`, `NodeToNode.hs` 667 and 638 at
  * ouroboros-consensus 2416493b; ouroboros-consensus a65b396b
  * `Ouroboros/Consensus/Network/NodeToNode/LeiosNotify.hs:157-161`); the election of a vote's slot
  * as the immutable tip forecasts it, its committee seated ([[LeiosVoteElections]]); and whether
  * the immutable tip can forecast the current slot, as it changes (`awaitImmTipCanForecastNow`,
  * `LeiosDemoLogic.hs` 2012-2045).
  */
trait LeiosNotifyView[F[_]]:
  def immutable: F[LeiosImmutableTip]
  def election(imm: LeiosImmutableTip, slot: Word64): F[LeiosVoteElections.Read]
  def gate: Signal[F, Boolean]

/** The immutable tip as one read of it: its slot, the onset of an announced slot as its era history
  * places it (`judgeHeaderArrival`), the out-of-context check of an announcing header against it
  * (`validateAnnouncementHeader`, [[NodeHeaderRules.announcementRules]]), whether the chain read
  * with it shows the certificate such a header reuses ([[AnnouncedReuse]]), and for a vote's
  * election slot its onset (`slotToWallclock` of `hardForkSummary`) and the ledger view it
  * forecasts (`forecastFor`, [[LeiosVoteElections.ofView]]; ouroboros-consensus a65b396b
  * `Ouroboros/Consensus/MiniProtocol/LeiosNotify/Client/State.hs:480-498`).
  */
trait LeiosImmutableTip:
  def slot: Option[Word64]
  def onset(header: LeiosHeader): HeaderRules.TimeForecast
  def validate(header: LeiosHeader): AnnouncementCheck
  def reuse(header: LeiosHeader): AnnouncedReuse
  def slotOnset(slot: Word64): HeaderRules.TimeForecast
  def election(slot: Word64): Either[HeaderDefect | HeaderError, VoteElection[Praos2.LedgerView]]

  /** The EB reference bytes allowed at the offered slot, without seating a voting committee
    * (ouroboros-consensus d6856cd1 `Protocol/Praos2.hs:209,255`).
    */
  def bodySizeLimit(slot: Word64): Either[HeaderDefect | HeaderError, Option[Word32]] =
    election(slot).map {
      case VoteElection.OutsideHorizon   => None
      case VoteElection.WithoutLeios     => Some(Word32.wrap(0))
      case VoteElection.Leios(ledger, _) => Some(ledger.maxEbReferencesSize)
    }

object LeiosImmutableTip:
  /** The immutable tip of `chain`, its anchor, as `rules` read it: its out-of-context check of an
    * announcing header `check` ([[NodeHeaderRules.announcementRules]]) and its Leios ledger views
    * `views` ([[NodeHeaderRules.leiosViews]]), the two of a build with Praos2; and of the blocks
    * after it the state a header's predecessor left, for a reused certificate.
    */
  def of[S](
      rules: NodeHeaderRules[S],
      check: (S, Option[xyz.kd5ujc.scarab.consensus.BlockRef], LeiosHeader) => AnnouncementCheck,
      views: (S, Option[xyz.kd5ujc.scarab.consensus.BlockRef], BigInt) => Either[
        Praos2Headers.Unforecast,
        Option[Praos2.LedgerView]
      ]
  )(chain: xyz.kd5ujc.scarab.consensus.VolatileChain[S]): LeiosImmutableTip =
    val anchor = chain.anchor.state
    val tip = chain.anchor.block
    new LeiosImmutableTip:
      val slot = tip.map(b => Word64.clamped(b.slot))
      def onset(header: LeiosHeader) = rules.slotOnset(anchor, tip, header.slot)
      def validate(header: LeiosHeader) = check(anchor, tip, header)
      def reuse(header: LeiosHeader) =
        rules.announcedReuse(
          header.prevHash.fold(AnnouncedParent.Origin)(
            chain.stateAfter(_).fold(AnnouncedParent.NotHeld)(AnnouncedParent.Held(_))
          ),
          header
        )
      def slotOnset(at: Word64) = rules.slotOnset(anchor, tip, at.toBigInt)
      def election(at: Word64) = LeiosVoteElections.ofView(views(anchor, tip, at.toBigInt))

/** What a LeiosNotify client tells of what it received, as the reference traces it: a peer's
  * announcement new from that peer and processed, the central state may have counted it already,
  * with whether its age lets it be relayed, and each offer (`TraceLeiosPeer`, `NodeToNode.hs`
  * 683-713 at ouroboros-consensus 2416493b), and each vote the vote state counted, with the
  * certificate it completed (`TraceLeiosVoteAcquired`, `TraceLeiosCertified`, `:730-765`), and each
  * vote it accepted that the vote state had only after its deadline
  * (`TraceLeiosNotifyClientVoteArrivedTooLate`, ouroboros-consensus a65b396b
  * `Ouroboros/Consensus/Network/NodeToNode/LeiosNotify.hs:168-169`); and each certificate the vote
  * state could not assemble at the quorum (`TraceLeiosAggregationFailed`, ouroboros-consensus
  * a65b396b `Ouroboros/Consensus/Leios/VoteState.hs:189-191, 273`).
  */
enum LeiosNotifyEvent:
  case Announced(connection: Long, point: EbPoint, relay: ShouldRelay, age: FiniteDuration)
  case AnnouncementDeferred(
      connection: Long,
      point: EbPoint,
      rbHash: xyz.kd5ujc.scarab.codec.Bytes
  )
  case BlockOffered(connection: Long, point: EbPoint, ebSize: BytesSize)
  case BlockTxsOffered(connection: Long, point: EbPoint)
  case VoteAcquired(connection: Long, vote: Vote, tally: VoteTally)
  case Certified(rbHash: RbHash)
  case VoteArrivedTooLate(connection: Long, vote: Vote, slot: Word64)
  case AggregationFailed(rbHash: RbHash, cause: xyz.kd5ujc.scarab.crypto.bls.BlsError)

/** A LeiosNotify reply as its handling takes it: votes, each with its signature checked ahead of
  * its turn or not ([[LeiosVotes.Verified]]), or another reply as it came. Votes are never another
  * reply, so every vote is taken through the vote state's [[LeiosVotes.commit]].
  */
enum LeiosNotifyArrival:
  case Votes(votes: Vector[LeiosVotes.Verified])
  case Other(
      notification: LeiosNotification.Announcement | LeiosNotification.BlockOffer |
        LeiosNotification.BlockTxsOffer | LeiosNotification.Canceled.type
  )

object LeiosNotifyArrival:
  /** `notification` with nothing checked ahead. */
  def unread(notification: LeiosNotification): LeiosNotifyArrival = notification match
    case LeiosNotification.Votes(vs) => Votes(vs.map(LeiosVotes.Verified.unread))
    case other @ (_: LeiosNotification.Announcement | _: LeiosNotification.BlockOffer |
        _: LeiosNotification.BlockTxsOffer | LeiosNotification.Canceled) =>
      Other(other)

/** The handling of one connection's LeiosNotify replies (`hLeiosNotifyClient`,
  * `Ouroboros/Consensus/Network/NodeToNode.hs` 615-768 at ouroboros-consensus 2416493b), over the
  * fetch logic's `shared` state, the peer's `vars`, the node's `central` announcements, its vote
  * state, and `peerState`, what the client remembers of the peer ([[LeiosNotifyPeerState]]).
  */
private[node] final class LeiosNotifyHandling[F[_]](
    connection: Long,
    shared: LeiosFetchShared[F, Long],
    vars: LeiosPeerVars[F],
    central: LeiosChainSync.Central[F],
    votes: LeiosVotes[F],
    view: LeiosNotifyView[F],
    clock: SlotClock[F],
    onset: BigInt => F[Option[FiniteDuration]],
    events: LeiosNotifyEvent => F[Unit],
    peerState: Ref[F, LeiosNotifyPeerState],
    skew: FiniteDuration
)(using F: Async[F]):
  import LeiosNotifyHandling.{Validated, refused}

  /** What is read of a reply ahead of its turn: the signature of a reply's one vote, checked
    * against the committee in force ([[LeiosVotes.verify]]), which the vote's turn uses only if
    * that committee is still in force, the vote unread where the check is lost; nothing of another
    * reply.
    */
  def prepare(
      notification: LeiosNotification
  ): LeiosNotifyPipelined.Prepared[F, LeiosNotifyArrival] =
    notification match
      // a reply of one vote, as the relays send them, checked ahead; a reply of several is taken
      // in its turn, each vote checked as it is counted, so that none waits for another's check
      case LeiosNotification.Votes(vs) if vs.sizeIs == 1 =>
        LeiosNotifyPipelined.Prepared.Ahead(
          vs.traverse(votes.verify).map(LeiosNotifyArrival.Votes(_)),
          LeiosNotifyArrival.unread(notification)
        )
      case other => LeiosNotifyPipelined.Prepared.Ready(LeiosNotifyArrival.unread(other))

  /** One reply, refused through `Raise[F, PeerError]`; the caller ends the connection with it. */
  def handle(notification: LeiosNotification)(using Raise[F, PeerError]): F[Unit] =
    arrived(LeiosNotifyArrival.unread(notification))

  /** One reply in its turn, with what was read of it ahead ([[prepare]]); refused as [[handle]]. */
  def arrived(arrival: LeiosNotifyArrival)(using Raise[F, PeerError]): F[Unit] =
    rejudged *> (arrival match
      case LeiosNotifyArrival.Votes(vs)    => votesOf(vs)
      case LeiosNotifyArrival.Other(other) => answered(other))

  private def answered(
      notification: LeiosNotification.Announcement | LeiosNotification.BlockOffer |
        LeiosNotification.BlockTxsOffer | LeiosNotification.Canceled.type
  )(using Raise[F, PeerError]): F[Unit] =
    notification match
      case LeiosNotification.Announcement(bytes) =>
        // a header relayed as an announcement must carry one; another era's header carries none
        val announcing = HfcHeader.decode(bytes).toOption.flatMap {
          case HfcHeader.Dijkstra(raw) =>
            LeiosHeader.decode(raw).toOption.flatMap(AnnouncingHeader.of)
          case _: HfcHeader.Supported | _: HfcHeader.Unrecognised => None
        }
        announcing.fold(refused[F, Unit](LeiosNotifyFault.AnnouncementMissing))(announced)
      case LeiosNotification.BlockOffer(point, size) =>
        val claimed = BytesSize.wrap(size.toLong)
        checkOffer { (imm, st) =>
          st.blockOffer(point, claimed)(
            imm.bodySizeLimit(point.slot).leftMap(PeerError.LeiosOfferUndecided(point, _))
          )
        } *>
          shared.recordOffer(vars, point, PeerOffer(None, OfferedHalves.Body(claimed))) *>
          events(LeiosNotifyEvent.BlockOffered(connection, point, claimed))
      case LeiosNotification.BlockTxsOffer(point) =>
        checkOffer((_, st) => st.closureOffer(point)) *>
          shared.recordOffer(vars, point, PeerOffer(None, OfferedHalves.Closure)) *>
          events(LeiosNotifyEvent.BlockTxsOffered(connection, point))
      case LeiosNotification.Canceled => refused(LeiosNotifyFault.UnexpectedCancel)

  /** `MsgLeiosBlockAnnouncement` (`NodeToNode.hs` 661-706): counted against this peer's
    * announcements and validated ([[LeiosNotifyPeerState.onAnnouncement]], [[validity]]); a new one
    * processed centrally ([[LeiosChainSync.processCentrally]], `ReceivedViaLeiosNotify`); the
    * announcing block recorded as this peer's, a stale counter's too, so that its votes are held to
    * it (`onLeiosNotifyAnnouncement`, ouroboros-consensus a65b396b
    * `Ouroboros/Consensus/MiniProtocol/LeiosNotify/Client/State.hs:320-341`); the peer's state then
    * pruned to the immutable tip read before, as there.
    */
  private def announced(anc: AnnouncingHeader)(using Raise[F, PeerError]): F[Unit] =
    (view.immutable, peerState.get).flatMapN { (imm, st) =>
      def counted(outcome: AnnouncementOutcome): LeiosNotifyPeerState =
        st.copy(announcements = outcome.announcements)
          .announcedBlock(anc.headerHash, anc.fields.election.slot)
      LeiosNotifyPeerState
        .onAnnouncement[F, Validated](validity(imm, _), processed, st.announcements, anc)
        .value
        .flatMap {
          case Left(error) =>
            refused[F, Unit](
              LeiosNotifyFault.Announcement(anc.header.slot, anc.headerHash, error)
            )
          case Right(outcome: AnnouncementOutcome.Recorded) =>
            peerState.set(counted(outcome).prunedToImmTip(imm.slot))
          case Right(outcome: AnnouncementOutcome.Deferred) =>
            peerState.set(counted(outcome).deferring(anc).prunedToImmTip(imm.slot)) *>
              events(
                LeiosNotifyEvent.AnnouncementDeferred(connection, anc.fields.point, anc.headerHash)
              )
        }
    }

  /** A validated announcement processed centrally and told ([[LeiosChainSync.processCentrally]]).
    */
  private def processed(anc: AnnouncingHeader, v: Validated): F[Unit] =
    LeiosChainSync.processCentrally(shared, central)(v.relay, anc, v.onset, v.acceptedAt) *>
      events(LeiosNotifyEvent.Announced(connection, anc.fields.point, v.relay, v.age))

  /** The peer's deferred announcements judged again before its next reply is taken
    * ([[LeiosNotifyPeerState.rejudged]]), those below the immutable tip dropped first: the block
    * one extends may have arrived since. Dingo's prototype judges them again after ledger activity
    * (`retryDeferredLeiosAnnouncements`, dingo 26b3e8653 `ouroboros/leiosnotify.go:3680-3687`);
    * this client has its peer's replies for its clock, and a peer that sends no more leaves the
    * announcement to the block's arrival over ChainSync.
    */
  private def rejudged(using Raise[F, PeerError]): F[Unit] =
    peerState.get.flatMap { st =>
      if st.deferred.isEmpty then F.unit
      else
        view.immutable.flatMap { imm =>
          LeiosNotifyPeerState
            .rejudged[F, Validated](validity(imm, _), processed, st.prunedToImmTip(imm.slot))
            .value
            .flatMap {
              case Left((anc, error)) =>
                refused[F, Unit](
                  LeiosNotifyFault.Announcement(anc.header.slot, anc.headerHash, error)
                )
              case Right(next) => peerState.set(next)
            }
        }
    }

  /** `announcementValidity` (`LeiosDemoLogic.hs` 2048-2093): the arrival recorded, the slot's onset
    * placed by the immutable tip's history; a slot beyond the clock's skew refuses the header, one
    * within it is waited for once; then the age, which past `maxAnnouncementAgeRecv` is too old and
    * up to `maxAnnouncementAgeSend` relayed ([[LeiosNotifyHandling.ageVerdict]]); then the header's
    * check against the immutable tip, a stale counter's announcement ignored. A header that passed
    * it and reuses an operational certificate is then held to the chain's showing that certificate
    * ([[AnnouncedReuse]]), as Dingo's prototype holds it within its header checks
    * (`ValidateLeiosAnnouncementHeader`, dingo 615343434b `ledger/verify_opcert.go:183-190`):
    * refused where the chain does not, and put off where this node cannot say.
    */
  private def validity(imm: LeiosImmutableTip, anc: AnnouncingHeader)(using
      Raise[F, PeerError]
  ): F[AnnouncementVerdict[Validated]] =
    val header = anc.header
    clock.now.flatMap { arrival =>
      F.pure(imm.onset(header)).flatMap {
        case HeaderRules.TimeForecast.Invalid(error) =>
          PeerError.InvalidHeader(header.point, error).raise
        case HeaderRules.TimeForecast.Unknown(_) =>
          refused(LeiosNotifyFault.OnsetUnknown(header.slot, anc.headerHash))
        case HeaderRules.TimeForecast.Known(onsetPicos) =>
          val eligible = HeaderEligibility.forecast(header.slot, onsetPicos, arrival, skew) match
            case HeaderEligibility.Eligible => F.unit
            case HeaderEligibility.FarFuture(error) =>
              PeerError.InvalidHeader(header.point, error).raise[F, Unit]
            case HeaderEligibility.WaitUntil(until) => HeaderClock.delayOnce(clock, until)
          (eligible *> clock.now, onset(header.slot)).flatMapN { (now, at) =>
            val age = LeiosNotifyHandling.age(onsetPicos, now)
            LeiosNotifyHandling.ageVerdict(age) match
              case None => F.pure(AnnouncementVerdict.TooOld)
              case Some(relay) =>
                F.pure(imm.validate(header)).flatMap {
                  case AnnouncementCheck.Checked(Left(invalidity)) =>
                    F.pure(AnnouncementVerdict.Invalid(invalidity))
                  case AnnouncementCheck.Checked(Right(staleness)) =>
                    imm.reuse(header) match
                      case AnnouncedReuse.NotShown(error) =>
                        F.pure(
                          AnnouncementVerdict.Invalid(AnnouncementInvalidity.HeaderInvalid(error))
                        )
                      case AnnouncedReuse.ParentNotHeld => F.pure(AnnouncementVerdict.Defer)
                      case AnnouncedReuse.Unreadable(error) =>
                        PeerError.LeiosAnnouncementUndecided(header.point, error).raise
                      case AnnouncedReuse.Undecided(defect) =>
                        PeerError.HeaderUndecided(header.point, defect).raise
                      case AnnouncedReuse.Shown =>
                        staleness match
                          case Praos2.OcinStaleness.Stale => F.pure(AnnouncementVerdict.Ignore)
                          case Praos2.OcinStaleness.Fresh =>
                            F.pure(
                              AnnouncementVerdict.Process(
                                Validated(relay, at, age, LeiosNotifyHandling.picos(now))
                              )
                            )
                  // our own immutable tip unread: no verdict, and nothing against the peer
                  case AnnouncementCheck.Unreadable(error) =>
                    PeerError.LeiosAnnouncementUndecided(header.point, error).raise
                  case AnnouncementCheck.Undecided(defect) =>
                    PeerError.HeaderUndecided(header.point, defect).raise
                  case AnnouncementCheck.Unverifiable(defect) =>
                    PeerError
                      .Unverifiable(
                        VerificationDefect(header.point, VerificationDefect.Site.Header, defect)
                      )
                      .raise
                }
          }
      }
    }

  /** `checkOffer` (`NodeToNode.hs` 624-643): the peer's state pruned to the immutable tip first,
    * which keeps the too-old bound on the tip itself, then the check, committed or refused.
    */
  private def checkOffer(
      check: (LeiosImmutableTip, LeiosNotifyPeerState) => Either[
        InvalidOffer | PeerError.LeiosOfferUndecided,
        LeiosNotifyPeerState
      ]
  )(using Raise[F, PeerError]): F[Unit] =
    (view.immutable, peerState.get).flatMapN { (imm, st) =>
      check(imm, st.prunedToImmTip(imm.slot)).fold(
        {
          case offer: InvalidOffer => refused[F, Unit](LeiosNotifyFault.Offer(offer))
          case defect: PeerError.LeiosOfferUndecided => defect.raise[F, Unit]
        },
        peerState.set
      )
    }

  /** `MsgLeiosVotes` (ouroboros-consensus a65b396b
    * `Ouroboros/Consensus/Network/NodeToNode/LeiosNotify.hs:157-171`): the time read once, then the
    * whole message checked against this peer's state and the immutable tip read once
    * ([[LeiosVoteCheck.check]], `checkLeiosVotes`), refused, ending the connection, at its first
    * vote that fails, before any of them is counted, the peer's state then as it was; otherwise the
    * state the check left kept, and each vote added to the vote state in its turn ([[counted]]).
    * rc-2026w48 ignored a vote for an announcing block the peer never sent only to stay compatible
    * with the Leios prototype (consensus 966b2c856).
    */
  private def votesOf(vs: Vector[LeiosVotes.Verified])(using Raise[F, PeerError]): F[Unit] =
    (clock.now, view.immutable, peerState.get).flatMapN { (now, imm, st) =>
      LeiosVoteCheck
        .check(immutableForVotes(imm), skew, LeiosNotifyHandling.picos(now), vs, st)(_.vote)
        .flatMap {
          case Left(fault) => refused[F, Unit](fault)
          case Right((next, accepted)) =>
            peerState.set(next) *> accepted.traverse_(counted.tupled)
        }
    }

  /** What `checkLeiosVotes` reads of the immutable tip `imm`: a slot's onset, none past the era
    * history's horizon, and its election ([[LeiosNotifyView.election]]); a defect of the node's own
    * reading either ends the connection without charging the peer
    * ([[PeerError.LeiosVoteElectionUndecided]]).
    */
  private def immutableForVotes(imm: LeiosImmutableTip)(using
      Raise[F, PeerError]
  ): LeiosVoteCheck.ImmutableTip[F, TipCommittee] =
    new LeiosVoteCheck.ImmutableTip[F, TipCommittee]:
      val slot = imm.slot
      def onset(at: Word64) = imm.slotOnset(at) match
        case HeaderRules.TimeForecast.Known(onsetPicos) => F.pure(Some(onsetPicos))
        case HeaderRules.TimeForecast.Unknown(_)        => F.pure(None)
        case HeaderRules.TimeForecast.Invalid(error) =>
          PeerError.LeiosVoteElectionUndecided(at, error).raise[F, Option[BigInt]]
      def election(at: Word64) = view.election(imm, at).flatMap {
        case Right(election) => F.pure(election)
        case Left(defect) =>
          PeerError.LeiosVoteElectionUndecided(at, defect).raise[F, VoteElection[TipCommittee]]
      }

  /** One vote `MsgLeiosVotes` accepted, added to the vote state in its turn (`addVote`,
    * ouroboros-consensus a65b396b `Ouroboros/Consensus/Leios/VoteState.hs:225-237`, from
    * `Network/NodeToNode/LeiosNotify.hs:162-171`): the clock read, then, for a vote accepted before
    * its window opened, a wait until it opens, at most the clock's skew; then the vote state's
    * answer ([[LeiosVotes.accepted]]). A vote invalid against its election's committee ends the
    * connection (`ExnLeiosInvalidVote`); one that does not count otherwise is dropped, as there; a
    * vote counted is told, and its block's certificate where the block has one. The vote state's
    * defect is the node's, never a verdict on the vote.
    */
  private def counted(verified: LeiosVotes.Verified, vote: AcceptedVote[TipCommittee])(using
      Raise[F, PeerError]
  ): F[Unit] =
    val v = verified.vote
    val announced = central.get.map(
      _.selfPeer.hasAnnouncement(vote.slot, v.announcingRbHash.bytes)
    )
    clock.now
      .flatTap(received => LeiosNotifyHandling.awaitWindow(vote.window, received))
      .flatMap(received =>
        Handle
          .allow[LeiosVotesDefect](
            votes
              .accepted(vote, verified, LeiosNotifyHandling.picos(received), announced)
              .map(_.asRight[LeiosVotesDefect])
          )
          .rescue(d => F.pure(d.asLeft[AddVoteResult]))
      )
      .flatMap {
        case Left(LeiosVotesDefect.Verification(native)) =>
          PeerError.LeiosVoteUndecided(v.announcingRbHash, native).raise
        case Left(LeiosVotesDefect.Committee(failed)) =>
          PeerError.LeiosVoteUndecided(v.announcingRbHash, failed).raise
        case Right(AddVoteResult.Added(tally, certificate)) =>
          events(LeiosNotifyEvent.VoteAcquired(connection, v, tally)) *>
            certificate.traverse_(_ => events(LeiosNotifyEvent.Certified(v.announcingRbHash)))
        case Right(AddVoteResult.Invalid(reason)) =>
          refused[F, Unit](
            LeiosNotifyFault.InvalidVote(
              v.announcingRbHash,
              v.voter,
              vote.slot,
              LeiosNotifyHandling.invalidity(reason)
            )
          )
        case Right(AddVoteResult.ArrivedTooLate) =>
          events(LeiosNotifyEvent.VoteArrivedTooLate(connection, v, vote.slot))
        case Right(
              AddVoteResult.NoCommittee | AddVoteResult.AlreadyKnown | AddVoteResult.NotVotable |
              AddVoteResult.NotAnnounced
            ) =>
          F.unit
      }

private[node] object LeiosNotifyHandling:
  /** What an announcement's validation found: whether to relay it, its slot's onset since the
    * system start, if known, its age, and the wall-clock time in picoseconds the age was read at,
    * which the node's acceptance of it keeps.
    */
  final case class Validated(
      relay: ShouldRelay,
      onset: Option[FiniteDuration],
      age: FiniteDuration,
      acceptedAt: BigInt
  )

  /** `maxAnnouncementAgeSend` (`LeiosDemoLogic.hs` 2318-2328 at ouroboros-consensus 2416493b): an
    * announcement older than this is not relayed.
    */
  val MaxAnnouncementAgeSend: FiniteDuration = 300.seconds

  /** `maxAnnouncementAgeRecv` (`LeiosDemoLogic.hs` 2330-2340): a peer that relays an announcement
    * older than this is disconnected (`ErrTooOld`).
    */
  val MaxAnnouncementAgeRecv: FiniteDuration = 600.seconds

  /** The age's part of `announcementValidity` (`LeiosDemoLogic.hs` 2423-2431): too old past the
    * receiving bound, none; relayed up to the sending bound, each inclusive.
    */
  def ageVerdict(age: FiniteDuration): Option[ShouldRelay] =
    if age > MaxAnnouncementAgeRecv then None
    else if age <= MaxAnnouncementAgeSend then Some(ShouldRelay.DoRelay)
    else Some(ShouldRelay.DoNotRelay)

  /** `diffRelTime now onset`: the time from the onset, in picoseconds since the epoch, to `now`, to
    * the nanosecond; never below zero, as the in-future check has waited until the onset.
    */
  def age(onsetPicos: BigInt, now: Instant): FiniteDuration =
    ((picos(now) - onsetPicos) / 1000).max(0).toLong.nanos

  /** The wait of `addVote` for the window of a vote `checkLeiosVotes` accepted early
    * (ouroboros-consensus a65b396b `Ouroboros/Consensus/Leios/VoteState.hs:231-237`): from
    * `received` until the window opens, to the nanosecond up, once; none for a vote within it. The
    * check refused every vote earlier than the clock's skew, so this waits at most the skew.
    */
  def awaitWindow[F[_]](window: VoteWindow, received: Instant)(using F: Temporal[F]): F[Unit] =
    val early = window.fromPicos - picos(received)
    F.whenA(early > 0)(F.sleep(((early + 999) / 1000).toLong.nanos))

  /** Why a vote is invalid as `ExnLeiosInvalidVote` names it (`InvalidVoteReason`,
    * ouroboros-consensus a65b396b
    * `Ouroboros/Consensus/MiniProtocol/LeiosNotify/Client/State.hs:397-404`), of `validateVote` 's
    * verdict (`Ouroboros/Consensus/Leios/VoteState.hs:318-327`).
    */
  def invalidity(reason: VoteInvalid): InvalidVoteReason = reason match
    case VoteInvalid.SignerNotInCommittee => InvalidVoteReason.SeatNotResolvable
    case VoteInvalid.SignerHasNoKey       => InvalidVoteReason.SeatHasNoKey
    case VoteInvalid.InvalidSignature     => InvalidVoteReason.BadSignature

  /** `now` in picoseconds since the Unix epoch, exactly, as a slot's onset is placed. */
  def picos(now: Instant): BigInt =
    BigInt(now.getEpochSecond) * BigInt(10).pow(12) + BigInt(now.getNano) * 1000

  def refused[F[_], A](fault: LeiosNotifyFault)(using Raise[F, PeerError]): F[A] =
    PeerError.LeiosNotify(fault).raise[F, A]

  /** A refusal of the handler's, `PeerError`, as the connection's end: the reference's exception in
    * the client thread ends the connection (`AbortedBy`, which the peer's classification reads).
    */
  def ending[F[_]: Async, A](body: Raise[F, PeerError] ?=> F[A])(using
      Raise[F, NetworkError]
  ): F[A] =
    Handle
      .allow[PeerError](body.map(_.asRight[PeerError]))
      .rescue(e => Async[F].pure(e.asLeft[A]))
      .flatMap(
        _.fold(
          e => NetworkError.BearerClosed(NetworkError.Closure.AbortedBy(e)).raise[F, A],
          Async[F].pure
        )
      )
