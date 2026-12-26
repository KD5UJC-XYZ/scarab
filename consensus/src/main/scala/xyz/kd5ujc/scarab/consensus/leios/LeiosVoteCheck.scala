// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios

import cats.{Functor, Monad}
import cats.data.EitherT
import cats.syntax.all.*
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.crypto.bls.{Committee, Vote}
import xyz.kd5ujc.scarab.ledger.{InvalidVoteReason, LeiosNotifyFault}
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word32, Word64}

/** The Leios periods of an election's ledger view, in milliseconds: `L_hdr`, `L_vote` and `L_diff`
  * (`llvAnnouncementPeriod`, `llvVotePeriod`, `llvDiffusionPeriod`).
  */
final case class LeiosPeriods(
    announcementMillis: Word32,
    voteMillis: Word32,
    diffusionMillis: Word32
)

/** When a vote is worth relaying (`VoteWindow`, ouroboros-consensus ee9649b0
  * `Ouroboros/Consensus/MiniProtocol/LeiosNotify/Client/State.hs:520-531`): from `fromPicos`,
  * before which a downstream peer whose clock is behind could refuse it, until its deadline
  * `untilPicos`, each in picoseconds since the Unix epoch, as the node places a slot's onset
  * ([[xyz.kd5ujc.scarab.consensus.HeaderRules.TimeForecast.Known]]). The reference counts from the
  * system start; every comparison here is between two such instants, which the shift leaves as they
  * are.
  */
final case class VoteWindow(fromPicos: BigInt, untilPicos: BigInt)

object VoteWindow:
  /** `leiosVoteWindow` (`Client/State.hs:533-546` at ouroboros-consensus ee9649b0): from `3 L_hdr`
    * after the election slot's onset until `3 L_hdr + L_vote + L_diff` after it, exactly.
    */
  def of(periods: LeiosPeriods, onsetPicos: BigInt): VoteWindow =
    val hdr = 3 * millis(periods.announcementMillis)
    VoteWindow(
      onsetPicos + hdr,
      onsetPicos + hdr + millis(periods.voteMillis) + millis(periods.diffusionMillis)
    )

  private def millis(ms: Word32): BigInt = BigInt(ms.toLong) * LeiosVoteCheck.PicosPerMilli

/** What the immutable tip makes of an election slot for a vote: Leios with its election's committee
  * `C` and periods; a view of an era without Leios, where nothing is announced
  * (`getLeiosLedgerView` 's `Nothing`); or no view, past the forecast's range (`forecastFor` 's
  * `Left`).
  */
enum VoteElection[+C]:
  case Leios(committee: C, periods: LeiosPeriods)
  case WithoutLeios
  case OutsideHorizon

/** A vote a client accepted from its peer, with what the vote state needs to judge and relay it
  * (`AcceptedVote`, `Client/State.hs:505-518` at ouroboros-consensus ee9649b0): its election slot,
  * that election's committee and quorum, `C`, and its window.
  */
final case class AcceptedVote[+C](vote: Vote, slot: Word64, committee: C, window: VoteWindow)

/** An election's committee `C`, with its seats, as the immutable tip forecast it for the election's
  * `slot`. Only [[ElectionCommittee.forecast]] makes one, from the forecast of that very slot, so a
  * seat resolved in it ([[ResolvedSeat.resolve]]) is resolved in its own election.
  */
final class ElectionCommittee[+C] private (val slot: Word64, val committee: C, val seats: Committee)

object ElectionCommittee:
  /** The election of `slot` as `tip` forecasts it (`forecastFor` and `getLeiosLedgerView`,
    * `Client/State.hs:598-607` at ouroboros-consensus ee9649b0), its committee paired with `slot`.
    */
  def forecast[G[_]: Functor, C](
      tip: LeiosVoteCheck.ImmutableTip[G, C],
      slot: Word64
  ): G[VoteElection[ElectionCommittee[C]]] =
    tip.election(slot).map {
      case VoteElection.Leios(committee, periods) =>
        VoteElection.Leios(new ElectionCommittee(slot, committee, tip.seats(committee)), periods)
      case VoteElection.WithoutLeios   => VoteElection.WithoutLeios
      case VoteElection.OutsideHorizon => VoteElection.OutsideHorizon
    }

/** `checkLeiosVotes` (ouroboros-consensus ee9649b0
  * `Ouroboros/Consensus/MiniProtocol/LeiosNotify/Client/State.hs:548-634`): a peer's
  * `MsgLeiosVotes` accepted, or the reason the peer must go. A vote's seat must be one of its
  * election's committee before it is remembered, so that what a peer sends for a slot is bounded
  * even where the vote state ignores it. Whether the seat holds a key and the signature verifies is
  * the vote state's to check, once per vote.
  */
object LeiosVoteCheck:
  /** Picoseconds in a millisecond, a second and a nanosecond. */
  val PicosPerMilli: BigInt = BigInt(1000000000L)
  val PicosPerSecond: BigInt = BigInt(1000000000000L)
  val PicosPerNano: BigInt = BigInt(1000)

  /** `voteLateGrace` (`Client/State.hs:636-643` at ouroboros-consensus ee9649b0): how much later
    * than its deadline a vote may arrive before its peer is disconnected.
    */
  val VoteLateGrace: FiniteDuration = 60.seconds

  /** What the immutable tip says to the check, read in `G`: its slot, none at the origin
    * (`getTipSlot`); the onset of a slot by its era history, none past its horizon
    * (`slotToWallclock` of `hardForkSummary`); and the election of a slot by the ledger view it
    * forecasts (`forecastFor` of `ledgerViewForecastAt`). The two reads are asked only of a slot
    * the check reaches, in its order. `seats` are the seats of an election's committee, which
    * [[ElectionCommittee.forecast]] pairs with its slot for a vote's seat to be resolved in
    * (`llvCommittee`).
    */
  trait ImmutableTip[G[_], C]:
    def slot: Option[Word64]
    def onset(slot: Word64): G[Option[BigInt]]
    def election(slot: Word64): G[VoteElection[C]]
    def seats(committee: C): Committee

  /** The votes of one message checked in order, each against the peer's state as the votes before
    * it left it, at `nowPicos`, when the message was received, with the clock's `skew`, but never
    * earlier than the state's votes were last pruned, so that a vote forgotten since is too late
    * and no repeat is let back in (`Client/State.hs:578-580`, ouroboros-consensus ee9649b0): the
    * first that fails refuses the whole message, and the state is the caller's to keep only where
    * all pass; then every vote is accepted, in the message's order, each beside what the caller
    * gave of it, `V`, whose vote `voteOf` reads.
    */
  def check[G[_]: Monad, C, V](
      tip: ImmutableTip[G, C],
      skew: FiniteDuration,
      nowPicos: BigInt,
      votes: Vector[V],
      state: LeiosNotifyPeerState
  )(
      voteOf: V => Vote
  ): G[Either[LeiosNotifyFault, (LeiosNotifyPeerState, Vector[(V, AcceptedVote[C])])]] =
    votes
      .foldLeftM[
        [A] =>> EitherT[G, LeiosNotifyFault, A],
        (
            LeiosNotifyPeerState,
            Vector[(V, AcceptedVote[C])]
        )
      ]((state, Vector.empty)) { case ((st, accepted), received) =>
        checkOne(tip, skew, nowPicos.max(state.votesPrunedAt), st, voteOf(received))
          .map((next, one) => (next, accepted :+ (received -> one)))
      }
      .value

  /** `checkOne` (`Client/State.hs:582-634` at ouroboros-consensus ee9649b0), in its order: the
    * announcing block this peer sent, else `WithoutAnnouncement`; not a second vote of its seat in
    * that election, else `RepeatedVote`; the slot placed on the clock, else `OutsideHorizon`; the
    * slot not behind the immutable tip, which cannot forecast behind itself, else `TooLate`; the
    * election forecast, else `OutsideHorizon`, and with Leios, else `WithoutAnnouncement`; not
    * before the window opened by more than the skew, else `TooEarly`; not after its deadline by
    * more than [[VoteLateGrace]], else `TooLate`; its seat resolved in the committee, the only seat
    * the peer's record takes ([[ResolvedSeat]]), else `InvalidVote`. Each comparison is strict, as
    * there.
    */
  private def checkOne[G[_]: Monad, C](
      tip: ImmutableTip[G, C],
      skew: FiniteDuration,
      nowPicos: BigInt,
      st: LeiosNotifyPeerState,
      vote: Vote
  ): EitherT[G, LeiosNotifyFault, (LeiosNotifyPeerState, AcceptedVote[C])] =
    val rb = vote.announcingRbHash
    val seat = vote.voter
    type Checked[A] = EitherT[G, LeiosNotifyFault, A]
    def refuse[A](fault: LeiosNotifyFault): Checked[A] = EitherT.leftT[G, A](fault)
    for
      slot <- EitherT.fromOption[G](
        st.announcingSlot(rb.bytes),
        LeiosNotifyFault.VoteWithoutAnnouncement(rb)
      )
      _ <-
        if st.votedIn(slot, seat) then refuse[Unit](LeiosNotifyFault.RepeatedVote(slot, seat))
        else EitherT.rightT[G, LeiosNotifyFault](())
      onset <- EitherT.fromOptionF(tip.onset(slot), LeiosNotifyFault.VoteOutsideHorizon(rb, slot))
      age = ageOf(nowPicos, onset)
      _ <-
        // `NotOrigin slot < getTipSlot`: never behind a tip at the origin
        if tip.slot.exists(immutable => slot.toBigInt < immutable.toBigInt) then
          refuse[Unit](LeiosNotifyFault.VoteTooLate(rb, slot, age))
        else EitherT.rightT[G, LeiosNotifyFault](())
      election <- EitherT.liftF[G, LeiosNotifyFault, VoteElection[ElectionCommittee[C]]](
        ElectionCommittee.forecast(tip, slot)
      )
      leios <- election match
        case VoteElection.Leios(committee, periods) =>
          EitherT.rightT[G, LeiosNotifyFault]((committee, periods))
        case VoteElection.WithoutLeios =>
          refuse[(ElectionCommittee[C], LeiosPeriods)](LeiosNotifyFault.VoteWithoutAnnouncement(rb))
        case VoteElection.OutsideHorizon =>
          refuse[(ElectionCommittee[C], LeiosPeriods)](
            LeiosNotifyFault.VoteOutsideHorizon(rb, slot)
          )
      (committee, periods) = leios
      window = VoteWindow.of(periods, onset)
      _ <-
        if tooEarly(window, nowPicos, skew) then
          refuse[Unit](LeiosNotifyFault.VoteTooEarly(rb, slot, age))
        else if tooLate(window, nowPicos) then
          refuse[Unit](LeiosNotifyFault.VoteTooLate(rb, slot, age))
        else EitherT.rightT[G, LeiosNotifyFault](())
      resolved <- EitherT.fromOption[G](
        ResolvedSeat.resolve(committee, seat),
        LeiosNotifyFault.InvalidVote(rb, seat, slot, InvalidVoteReason.SeatNotResolvable)
      )
    yield (
      st.voted(resolved, receiveUntil(window)),
      AcceptedVote(vote, slot, committee.committee, window)
    )

  /** `at < voteFrom - skew` (`Client/State.hs:610` at ouroboros-consensus ee9649b0). */
  def tooEarly(window: VoteWindow, nowPicos: BigInt, skew: FiniteDuration): Boolean =
    nowPicos < window.fromPicos - BigInt(skew.toNanos) * PicosPerNano

  /** `at > receiveUntil` (`Client/State.hs:612` at ouroboros-consensus ee9649b0). */
  def tooLate(window: VoteWindow, nowPicos: BigInt): Boolean =
    nowPicos > receiveUntil(window)

  /** `receiveUntil` (`Client/State.hs:609` at ouroboros-consensus ee9649b0): the last time a vote
    * of `window` may be received.
    */
  def receiveUntil(window: VoteWindow): BigInt =
    window.untilPicos + BigInt(VoteLateGrace.toNanos) * PicosPerNano

  /** `diffRelTime now onset`, to the nanosecond toward zero: negative before the onset. */
  def ageOf(nowPicos: BigInt, onsetPicos: BigInt): FiniteDuration =
    ((nowPicos - onsetPicos) / PicosPerNano).toLong.nanos
