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
import xyz.kd5ujc.scarab.crypto.bls.{RbHash, SeatId, Vote}
import xyz.kd5ujc.scarab.ledger.{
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
import xyz.kd5ujc.scarab.node.leiosfetch.FetchShared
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
  * (`validateAnnouncementHeader`, [[NodeHeaderRules.announcementRules]]), and for a vote's election
  * slot its onset (`slotToWallclock` of `hardForkSummary`) and the ledger view it forecasts
  * (`forecastFor`, [[LeiosVoteElections.ofView]]; ouroboros-consensus a65b396b
  * `Ouroboros/Consensus/MiniProtocol/LeiosNotify/Client/State.hs:480-498`).
  */
trait LeiosImmutableTip:
  def slot: Option[Word64]
  def onset(header: LeiosHeader): HeaderRules.TimeForecast
  def validate(header: LeiosHeader): AnnouncementCheck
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
  /** The immutable tip `anchor` at its block `tip`, as `rules` read it: its out-of-context check of
    * an announcing header `check` ([[NodeHeaderRules.announcementRules]]) and its Leios ledger
    * views `views` ([[NodeHeaderRules.leiosViews]]), the two of a build with Praos2.
    */
  def of[S](
      rules: NodeHeaderRules[S],
      check: (S, Option[xyz.kd5ujc.scarab.consensus.BlockRef], LeiosHeader) => AnnouncementCheck,
      views: (S, Option[xyz.kd5ujc.scarab.consensus.BlockRef], BigInt) => Either[
        Praos2Headers.Unforecast,
        Option[Praos2.LedgerView]
      ]
  )(anchor: S, tip: Option[xyz.kd5ujc.scarab.consensus.BlockRef]): LeiosImmutableTip =
    new LeiosImmutableTip:
      val slot = tip.map(b => Word64.clamped(b.slot))
      def onset(header: LeiosHeader) = rules.slotOnset(anchor, tip, header.slot)
      def validate(header: LeiosHeader) = check(anchor, tip, header)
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
  * fetch logic's `shared` state, the peer's registration `peer`, the node's `central`
  * announcements, its vote state, and `peerState`, what the client remembers of the peer
  * ([[LeiosNotifyPeerState]]).
  */
private[node] final class LeiosNotifyHandling[F[_]](
    connection: Long,
    shared: FetchShared[F, LeiosPeer],
    peer: LeiosPeerLifetimeId[LeiosPeer],
    central: LeiosChainSync.Central[F],
    votes: LeiosVotes[F],
    view: LeiosNotifyView[F],
    clock: SlotClock[F],
    onset: BigInt => F[Option[FiniteDuration]],
    events: LeiosNotifyEvent => F[Unit],
    peerState: Ref[F, LeiosNotifyPeerState],
    skew: FiniteDuration,
    limits: LeiosAnnouncementAgeLimits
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
      // a reply of one vote checked ahead; a reply of several, as a relay sends votes that follow
      // one another in its log, is taken in its turn, each vote checked as it is counted, so that
      // none waits for another's check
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
    arrival match
      case LeiosNotifyArrival.Votes(vs)    => votesOf(vs)
      case LeiosNotifyArrival.Other(other) => answered(other)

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
          shared.peers.recordOffer(peer, point, PeerOffer(None, OfferedHalves.Body(claimed))) *>
          events(LeiosNotifyEvent.BlockOffered(connection, point, claimed))
      case LeiosNotification.BlockTxsOffer(point) =>
        checkOffer((_, st) => st.closureOffer(point)) *>
          shared.peers.recordOffer(peer, point, PeerOffer(None, OfferedHalves.Closure)) *>
          events(LeiosNotifyEvent.BlockTxsOffered(connection, point))
      case LeiosNotification.Canceled => refused(LeiosNotifyFault.UnexpectedCancel)

  /** `MsgLeiosBlockAnnouncement` (`NodeToNode.hs` 661-706): counted against this peer's
    * announcements and validated ([[LeiosNotifyPeerState.onAnnouncement]], [[validity]]); a new one
    * processed centrally ([[LeiosChainSync.processCentrally]], `ReceivedViaLeiosNotify`); the
    * announcing block recorded as this peer's, a stale counter's too, so that its votes are held to
    * it (`onLeiosNotifyAnnouncement`, ouroboros-consensus ee9649b0
    * `Ouroboros/Consensus/MiniProtocol/LeiosNotify/Client/State.hs:415-457`). The peer's state is
    * read before the immutable tip, which is then never behind what the state was pruned to, as the
    * reference's one transaction reads them
    * (`Ouroboros/Consensus/Network/NodeToNode/LeiosNotify.hs:123-125`): a repeat is then refused as
    * a repeat, or its slot is behind the tip it is validated against.
    */
  private def announced(anc: AnnouncingHeader)(using Raise[F, PeerError]): F[Unit] =
    (peerState.get, view.immutable).flatMapN { (st, imm) =>
      LeiosNotifyPeerState
        .onAnnouncement[F, Validated](
          validity(imm, _),
          (a, v) =>
            LeiosChainSync.processCentrally(shared, central)(
              ShouldRelay.until(limits, v.onsetPicos, v.acceptedAt),
              a,
              v.onset,
              v.acceptedAt
            ) *>
              events(LeiosNotifyEvent.Announced(connection, a.fields.point, v.relay, v.age)),
          st.announcements,
          anc
        )
        .value
        .flatMap {
          case Left(error) =>
            refused[F, Unit](
              LeiosNotifyFault.Announcement(anc.header.slot, anc.headerHash, error)
            )
          case Right(announcements) =>
            // what was pruned while it was validated stays pruned
            val next = st
              .copy(announcements = announcements)
              .announcedBlock(anc.headerHash, anc.fields.election.slot)
            peerState.update(next.prunedAs)
        }
    }

  /** `announcementValidity` (`LeiosDemoLogic.hs` 2048-2093): the arrival recorded, the slot's onset
    * placed by the immutable tip's history; a slot beyond the clock's skew refuses the header, one
    * within it is waited for once; then the age, which past `maxAnnouncementAgeRecv` is too old and
    * up to `maxAnnouncementAgeSend` relayed ([[LeiosNotifyHandling.ageVerdict]]); then the header's
    * check against the immutable tip, a stale counter's announcement ignored.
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
            LeiosNotifyHandling.ageVerdict(limits)(age) match
              case None => F.pure(AnnouncementVerdict.TooOld)
              case Some(relay) =>
                F.pure(imm.validate(header)).flatMap {
                  case AnnouncementCheck.Checked(Left(invalidity)) =>
                    F.pure(AnnouncementVerdict.Invalid(invalidity))
                  case AnnouncementCheck.Checked(Right(Praos2.OcinStaleness.Stale)) =>
                    F.pure(AnnouncementVerdict.Ignore)
                  case AnnouncementCheck.Checked(Right(Praos2.OcinStaleness.Fresh)) =>
                    F.pure(
                      AnnouncementVerdict.Process(
                        Validated(relay, onsetPicos, at, age, LeiosNotifyHandling.picos(now))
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

  /** An offer checked against this peer's state as its prunings left it, committed or refused
    * (`checkAndUpdate_`, ouroboros-consensus ee9649b0
    * `Ouroboros/Consensus/Network/NodeToNode/LeiosNotify.hs:149-156, 187-191`): the pruners alone
    * move its cutoff, so an offer they have not yet made too old is taken.
    */
  private def checkOffer(
      check: (LeiosImmutableTip, LeiosNotifyPeerState) => Either[
        InvalidOffer | PeerError.LeiosOfferUndecided,
        LeiosNotifyPeerState
      ]
  )(using Raise[F, PeerError]): F[Unit] =
    checkAndUpdate((imm, st) => F.pure(check(imm, st).tupleRight(()))).flatMap {
      case Right(())                                   => F.unit
      case Left(offer: InvalidOffer)                   => refused(LeiosNotifyFault.Offer(offer))
      case Left(defect: PeerError.LeiosOfferUndecided) => defect.raise
    }

  /** `checkAndUpdate` (ouroboros-consensus ee9649b0
    * `Ouroboros/Consensus/Network/NodeToNode/LeiosNotify.hs:174-185`), its transaction: `judge` on
    * this peer's state and the immutable tip, each read once, and its refusal, or the state it
    * leaves kept, unless the state was pruned while it was judged, which is then judged again as it
    * is now. Nothing but the prunings changes the state meanwhile, as this client takes one reply
    * at a time. The state is read first, so that the tip is never behind what it was pruned to.
    */
  private def checkAndUpdate[E, A](
      judge: (LeiosImmutableTip, LeiosNotifyPeerState) => F[Either[E, (LeiosNotifyPeerState, A)]]
  ): F[Either[E, A]] =
    F.tailRecM(()) { _ =>
      (peerState.get, view.immutable).flatMapN { (st, imm) =>
        judge(imm, st).flatMap(verdict =>
          peerState.modify(latest =>
            if !latest.prunedLike(st) then (latest, Left(()))
            else
              verdict match
                case Left(e)          => (latest, Right(Left(e)))
                case Right((next, a)) => (next, Right(Right(a)))
          )
        )
      }
    }

  /** `MsgLeiosVotes` (ouroboros-consensus ee9649b0
    * `Ouroboros/Consensus/Network/NodeToNode/LeiosNotify.hs:157-171`): the time read once, then the
    * whole message checked against this peer's state and the immutable tip ([[checkAndUpdate]],
    * [[LeiosVoteCheck.check]], `checkLeiosVotes`), refused, ending the connection, at its first
    * vote that fails, before any of them is counted, the peer's state then as it was; otherwise the
    * state the check left kept, and each vote added to the vote state in its turn ([[counted]]).
    * rc-2026w48 ignored a vote for an announcing block the peer never sent only to stay compatible
    * with the Leios prototype (consensus 966b2c856).
    */
  private def votesOf(vs: Vector[LeiosVotes.Verified])(using Raise[F, PeerError]): F[Unit] =
    clock.now
      .flatMap(now =>
        checkAndUpdate((imm, st) =>
          LeiosVoteCheck
            .check(immutableForVotes(imm), skew, LeiosNotifyHandling.picos(now), vs, st)(_.vote)
        )
      )
      .flatMap {
        case Left(fault)     => refused[F, Unit](fault)
        case Right(accepted) => accepted.traverse_(counted.tupled)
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
      def seated(committee: TipCommittee, seat: SeatId) =
        committee.committee.seat(seat).isDefined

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
  /** What an announcement's validation found: whether its age then lets it be relayed, which is
    * what is told of it, and what the node relays it by as it accepts it, unless what is relayed
    * was pruned past it meanwhile ([[LeiosCentral.announced]]); its slot's onset in picoseconds
    * since the Unix epoch, and since the system start, if known; its age; and the wall-clock time
    * in picoseconds the age was read at, which the node's acceptance of it keeps.
    */
  final case class Validated(
      relay: ShouldRelay,
      onsetPicos: BigInt,
      onset: Option[FiniteDuration],
      age: FiniteDuration,
      acceptedAt: BigInt
  )

  /** The age's part of `announcementValidity` (`LeiosDemoLogic.hs` 2423-2431): too old past the
    * receiving bound, none; relayed up to the sending bound, each inclusive.
    */
  def ageVerdict(limits: LeiosAnnouncementAgeLimits)(age: FiniteDuration): Option[ShouldRelay] =
    Option.when(limits.accepts(age))(ShouldRelay.ofAge(limits)(age))

  /** `diffRelTime now onset`: the time from the onset, in picoseconds since the epoch, to `now`, to
    * the nanosecond; never below zero, as the in-future check has waited until the onset.
    */
  def age(onsetPicos: BigInt, now: Instant): FiniteDuration = ageAt(onsetPicos, picos(now))

  /** [[age]] at `at`, in picoseconds since the epoch too. */
  def ageAt(onsetPicos: BigInt, at: BigInt): FiniteDuration =
    ((at - onsetPicos) / 1000).max(0).toLong.nanos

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
