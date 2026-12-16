// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios

import cats.data.NonEmptyVector
import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.consensus.leios.LeiosOrders.given
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.crypto.bls.{RbHash, SeatId}
import xyz.kd5ujc.scarab.protocol.EbPoint
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** An announcement the node accepted, from a peer or its own forge (`ValidAnnouncement` 's
  * `announcingHeader` and `announcementAge`, ouroboros-consensus a65b396b
  * `Ouroboros/Consensus/MiniProtocol/LeiosNotify/Client/Announcements/Validation.hs`): its
  * election, the hash of its announcing block, and the instant the node accepted it, in picoseconds
  * since the Unix epoch, whose distance from the election slot's onset is its age.
  */
final case class AcceptedAnnouncement(election: ElId, rbHash: RbHash, acceptedAtPicos: BigInt)

/** What the voter reads of the announcements the node accepted (`AnnounceState`,
  * ouroboros-consensus a65b396b `Ouroboros/Consensus/Leios/AnnounceState.hs:71-201`): each one
  * accepted once, the first and the second of an election, never a repeat or a third
  * (`onValidAnnouncement`, `:112-145`), forgotten below the immutable tip's slot
  * (`pruneAnnounceState`, `:193-201`).
  */
final case class LeiosAnnounceState(
    accepted: Map[RbHash, AcceptedAnnouncement],
    prunedTo: Word64
):
  /** The announcement accepted, once: a second acceptance of the same block keeps the first, and
    * one of an election pruned already is not accepted (`onValidAnnouncement`,
    * `AnnounceState.hs:117-120` at a65b396b).
    */
  def accept(a: AcceptedAnnouncement): LeiosAnnounceState =
    if accepted.contains(a.rbHash) || a.election.slot.toBigInt < prunedTo.toBigInt then this
    else copy(accepted = accepted.updated(a.rbHash, a))

  /** Whether the node accepted the announcement of the block `rbHash`. */
  def isAccepted(rbHash: RbHash): Boolean = accepted.contains(rbHash)

  /** `acceptedAnnouncementAge` (`AnnounceState.hs:178-187` at a65b396b): how long after
    * `onsetPicos`, the onset of its election slot, the node accepted the announcement of the block
    * `rbHash`, if it did.
    */
  def acceptedAge(rbHash: RbHash, onsetPicos: BigInt): Option[FiniteDuration] =
    accepted.get(rbHash).map(a => LeiosAnnounceState.picosToNanos(a.acceptedAtPicos - onsetPicos))

  /** `isEquivocated` (`AnnounceState.hs:161-176` at a65b396b): whether the node accepted the
    * announcement of the block `rbHash` and another announcement of the same election.
    */
  def isEquivocated(rbHash: RbHash): Boolean =
    accepted
      .get(rbHash)
      .exists(a =>
        accepted.valuesIterator.exists(o => o.election == a.election && o.rbHash != rbHash)
      )

  /** `pruneAnnounceState` (`AnnounceState.hs:193-201` at a65b396b): without every election before
    * `slot`, the immutable tip's.
    */
  def pruned(slot: Word64): LeiosAnnounceState =
    val to = if slot.toBigInt > prunedTo.toBigInt then slot else prunedTo
    LeiosAnnounceState(accepted.filter((_, a) => a.election.slot.toBigInt >= to.toBigInt), to)

object LeiosAnnounceState:
  val empty: LeiosAnnounceState = LeiosAnnounceState(Map.empty, Word64.fromUnsigned(0L))

  /** A distance in picoseconds to the nanosecond, as `diffRelTime` gives one. */
  def picosToNanos(picos: BigInt): FiniteDuration = (picos / 1000).toLong.nanos

/** What the voter needs of an election, worked out once its endorser block arrives (`Election`,
  * ouroboros-consensus a65b396b `Ouroboros/Consensus/Leios/Voting.hs:604-613`): its view, its vote
  * window, the seats the node's keys hold, L_hdr, and the end of the window to vote, in picoseconds
  * since the Unix epoch.
  */
final case class Election(
    view: VoterElection,
    window: VoteWindow,
    seats: NonEmptyVector[(VotingKey, SeatId)],
    lHdr: FiniteDuration,
    endsPicos: BigInt
)

object Election:
  /** `seatedElection` (`Voting.hs:548-560` at a65b396b): the election of the slot, if the immutable
    * tip has a Leios view of it and one of the keys holds a seat in it.
    */
  def seated(
      keys: Vector[VotingKey],
      view: Option[VoterElection]
  ): Either[LeiosNotVotedReason[Nothing], Election] =
    view match
      case None => Left(LeiosNotVotedReason.NoLeiosLedgerView)
      case Some(v) =>
        NonEmptyVector
          .fromVector(LeiosVoting.seats(keys, v.committee))
          .map(make(v, _))
          .toRight(LeiosNotVotedReason.NotOnCommittee)

  /** `mkElection` (`Voting.hs:563-578` at a65b396b) of the seats held: the window
    * `leiosVoteWindow view onset`, L_hdr `llvAnnouncementPeriod`, and the end `L_vote` after the
    * window opens.
    */
  def make(view: VoterElection, seats: NonEmptyVector[(VotingKey, SeatId)]): Election =
    val window = VoteWindow.of(view.periods, view.onsetPicos)
    Election(
      view,
      window,
      seats,
      view.periods.announcementMillis.toLong.millis,
      window.fromPicos + BigInt(view.periods.voteMillis.toLong) * LeiosVoteCheck.PicosPerMilli
    )

/** A vote round for an endorser block whose closure the node acquired, as the keeper keeps it
  * (`VoteRound`, `Voting.hs:617-623` at a65b396b): its election, whether its window closed
  * (`voteRoundClosing` turned true), and whether the voter concluded it.
  */
final case class VoteRound(election: Election, closed: Boolean, concluded: Boolean)

/** The vote round of the block the tip announces, which the keeper and the voter share
  * (`CurrentRound`, `Voting.hs:627-634` at a65b396b): the endorser block, the block that announced
  * it, its election, and, once the voter concluded it, whether it voted.
  */
final case class CurrentRound(
    point: EbPoint,
    announcing: RbHash,
    election: Election,
    voted: Option[Boolean]
):
  /** `currentKey` (`Voting.hs:637-638` at a65b396b): what tells one current round from another. */
  def key: (EbPoint, RbHash) = (point, announcing)

/** The keeper's vote rounds (`keepVoteRounds`' `go rounds slotFloor`, ouroboros-consensus a65b396b
  * `Ouroboros/Consensus/Leios/Voting.hs:246-330`): a round per acquired endorser block until its
  * window closes, and the slot below which no round becomes current, which never decreases, so the
  * node votes at most once in an election and never for competing blocks.
  */
final case class LeiosVoteRounds(rounds: SortedMap[EbPoint, VoteRound], floor: Word64):
  def has(point: EbPoint): Boolean = rounds.contains(point)

  /** The round concluded, and the floor past its slot if the node `voted` in it: no other vote in
    * this election. At ouroboros-consensus e77b540d the node votes once it decides on its votes,
    * whatever its vote state answers (`RoundConcluded point`, `Voting.hs:274, 297-305, 475-482`); a
    * round it declined is concluded with the floor where it was (`Decline`, `:392-394`, an empty
    * put that `roundConcluded` passes over and `currentRoundChanged` ends).
    */
  def concluded(point: EbPoint, voted: Boolean): LeiosVoteRounds =
    LeiosVoteRounds(
      rounds.updatedWith(point)(_.map(_.copy(concluded = true))),
      if voted then LeiosVoteRounds.max(floor, Word64.clamped(point.slot.toBigInt + 1)) else floor
    )

  /** The round's window closed (`voteRoundClosing` turned true, `Voting.hs:284, 597-602` at
    * a65b396b).
    */
  def closing(point: EbPoint): LeiosVoteRounds =
    copy(rounds = rounds.updatedWith(point)(_.map(_.copy(closed = true))))

  /** `windowEnded` (`Voting.hs:299-306` at a65b396b): a round whose window closed, and whether the
    * voter concluded it, the first such in the rounds' order.
    */
  def ended: Option[(EbPoint, VoteRound)] = rounds.find((_, r) => r.closed)

  /** `WindowEnded point` (`Voting.hs:271-273` at a65b396b): the round gone. */
  def removed(point: EbPoint): LeiosVoteRounds = copy(rounds = rounds - point)

  /** `endedReason` (`Voting.hs:308-315` at a65b396b): why the node did not vote in the round of
    * `point`, whose window closed unconcluded: below the floor `Superseded`; else, with
    * `announcing` the block that announced it if it is the tip, none `TipDoesNotAnnounce`; else
    * `NotAccepted` where the node did not accept that announcement (`accepted`), and `TooLate`
    * where it did.
    */
  def endedReason(
      point: EbPoint,
      announcing: Option[RbHash],
      accepted: RbHash => Boolean
  ): LeiosNotVotedReason[Nothing] =
    if point.slot.toBigInt < floor.toBigInt then LeiosNotVotedReason.Superseded(floor)
    else
      announcing match
        case None => LeiosNotVotedReason.TipDoesNotAnnounce
        case Some(rb) =>
          if accepted(rb) then LeiosNotVotedReason.TooLate else LeiosNotVotedReason.NotAccepted

  /** `EbTxsAcquired point` (`Voting.hs:274-285` at a65b396b): a round of `election` for the
    * endorser block whose closure the node acquired, its window closed already where `closed`.
    */
  def acquired(point: EbPoint, election: Election, closed: Boolean): LeiosVoteRounds =
    copy(rounds = rounds.updated(point, VoteRound(election, closed, concluded = false)))

  /** `currentRoundChanged` 's `wanted` (`Voting.hs:318-324` at a65b396b): the round of the block
    * `tip` announces, with the block that announced it, if there is one for it, its slot is not
    * below the floor and the voter has not concluded it.
    */
  def wanted(tip: Option[(EbPoint, RbHash)]): Option[CurrentRound] =
    tip.flatMap((point, announcing) =>
      rounds
        .get(point)
        // a closed round is ended before any becomes current (`windowEnded` before
        // `currentRoundChanged`, `Voting.hs:259-264` at a65b396b)
        .filter(r => point.slot.toBigInt >= floor.toBigInt && !r.concluded && !r.closed)
        .map(r => CurrentRound(point, announcing, r.election, None))
    )

  /** `CurrentRoundChanged wanted` (`Voting.hs:286-287` at a65b396b): the floor raised to the slot
    * of the round now current, if one is.
    */
  def changedTo(wanted: Option[CurrentRound]): LeiosVoteRounds =
    wanted.fold(this)(w => copy(floor = LeiosVoteRounds.max(floor, w.point.slot)))

object LeiosVoteRounds:
  /** `go Map.empty 0` (`Voting.hs:247` at a65b396b). */
  val empty: LeiosVoteRounds = LeiosVoteRounds(SortedMap.empty, Word64.fromUnsigned(0L))

  private def max(a: Word64, b: Word64): Word64 = if a.toBigInt >= b.toBigInt then a else b

  /** Whether the voter may go on to validate the round's block once the node accepted its
    * announcement `age` after the election slot began (`voteIn`, `Voting.hs:381-389` at a65b396b):
    * not past `L_hdr` (`AnnouncedLate`), and not with another announcement of the election
    * (`Equivocated`).
    */
  def announcementCheck(
      age: FiniteDuration,
      lHdr: FiniteDuration,
      equivocated: Boolean
  ): Option[LeiosNotVotedReason[Nothing]] =
    if age > lHdr then Some(LeiosNotVotedReason.AnnouncedLate(age))
    else Option.when(equivocated)(LeiosNotVotedReason.Equivocated)
