// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios

import cats.syntax.all.*
import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.consensus.leios.LeiosOrders.rbHashOrdering
import xyz.kd5ujc.scarab.crypto.bls.{
  BlsError,
  Certificate,
  Committee,
  RbHash,
  Seat,
  SeatId,
  Signature,
  Vote,
  Weight
}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** `VoteInvalid` (ouroboros-consensus 2416493b `LeiosDemoTypes.hs:1421-1425`): why a vote does not
  * count against a committee.
  */
enum VoteInvalid derives CanEqual:
  /** The signature does not verify over the announcing block's hash under the seat's key. */
  case InvalidSignature

  /** The seat is past the committee's end. */
  case SignerNotInCommittee

  /** The seat holds no voting key. */
  case SignerHasNoKey

object VoteInvalid:
  /** `validateLeiosVote` (`LeiosDemoTypes.hs:1409-1419`, ouroboros-consensus 2416493b): the seat,
    * its key, then the signature over the announcing block's hash; a valid vote weighs its seat's
    * weight. Every failure of the signature check is `InvalidSignature` (`verifyDSIGN`'s `Left`),
    * but a failure of the native library, which is no verdict on the vote.
    */
  def validate(
      committee: Committee,
      vote: Vote
  ): Either[BlsError.Backend, Either[VoteInvalid, Weight]] =
    committee.seat(vote.voter) match
      case None                => Right(Left(SignerNotInCommittee))
      case Some(Seat(_, None)) => Right(Left(SignerHasNoKey))
      case Some(Seat(weight, Some(_))) =>
        Vote.verify(committee, vote) match
          case Right(_)                       => Right(Right(weight))
          case Left(native: BlsError.Backend) => Left(native)
          case Left(_)                        => Right(Left(InvalidSignature))

/** `VoteTally` (`LeiosVoteState.hs:75-85`, ouroboros-consensus 2416493b): what one accepted vote
  * did to its announcing block's tally, the vote's own weight, the running tally after it and the
  * quorum in force when it was counted.
  */
final case class VoteTally(weight: Weight, tally: Weight, threshold: Weight)

/** `AddVoteResult` (`LeiosVoteState.hs:57-68`, ouroboros-consensus 2416493b). */
enum AddVoteResult derives CanEqual:
  /** The tip's era has no Leios committee. */
  case NoCommittee

  /** The vote does not count against the committee in force. */
  case Invalid(reason: VoteInvalid)

  /** A vote of this seat for this announcing block was counted already. */
  case AlreadyKnown

  /** The vote's announcing block is not one we tally: not among the newest
    * [[LeiosVoteState.VoteWindow]] blocks of our chain. Dropped before validation, neither counted
    * nor relayed (`NotVotable`, `LeiosVoteState.hs` at ouroboros-consensus d91b3557).
    */
  case NotVotable

  /** A vote a client accepted that the node has only after its deadline (`ArrivedTooLate`,
    * ouroboros-consensus a65b396b `Ouroboros/Consensus/Leios/VoteState.hs:201-203, 247`).
    */
  case ArrivedTooLate

  /** A vote a client accepted for an announcement the node did not accept (`NotAnnounced`,
    * `VoteState.hs:206-207, 248` at ouroboros-consensus a65b396b).
    */
  case NotAnnounced

  /** Counted; with the certificate where this vote's was the one recorded. */
  case Added(tally: VoteTally, certificate: Option[Certificate])

  /** This result of a counted vote with the certificate its quorum was recorded with. */
  def certifiedBy(certificate: Certificate): AddVoteResult = this match
    case Added(tally, _) => Added(tally, Some(certificate))
    case NoCommittee | Invalid(_) | AlreadyKnown | NotVotable | ArrivedTooLate | NotAnnounced =>
      this

/** `aggregateLeiosCert` failed on counted votes (`TraceLeiosAggregationFailed`, ouroboros-consensus
  * a65b396b `Ouroboros/Consensus/Leios/VoteState.hs:189-191, 269-278`): the vote that reached the
  * quorum is kept and relayed all the same, and a later vote at or above it tries again. It can
  * fail when the committee changed between two votes of one announcing block and a seat counted
  * under the old one is past the new one's end ([[Certificate.aggregateLeiosCert]]), or when the
  * native library fails. A seat keyless under the new committee is aggregated, as there.
  */
final case class VoteAggregationDefect(rbHash: RbHash, cause: BlsError)

/** `PointState` (`LeiosVoteState.hs:92-107`, ouroboros-consensus 2416493b): the votes counted for
  * one announcing block, by seat, and their summed weight. The reference's `psSeen` is a set of
  * votes ordered by hash and seat only (`Ord LeiosVote`, `LeiosDemoTypes.hs:1362-1365`), so within
  * one block it is the set of seats counted, which `voters` already holds.
  */
final case class PointVotes(
    voters: Map[SeatId, (Weight, Signature)],
    total: Weight,
    election: Option[Word64]
)

object PointVotes:
  val empty: PointVotes = PointVotes(Map.empty, Weight.zero, None)

/** The votes of an announcement at or above its quorum, as the vote that found them there recorded
  * them: what its certificate is assembled from ([[certificate]]), outside the update that recorded
  * the vote, as the reference does (`addVote`, ouroboros-consensus ee9649b0
  * `Ouroboros/Consensus/Leios/VoteState.hs:257-279`).
  */
final case class VoteQuorum(
    rbHash: RbHash,
    election: Option[Word64],
    committee: Committee,
    signatures: Map[SeatId, Signature]
):
  /** `aggregateLeiosCert`, the costly part of a quorum. */
  def certificate: Either[VoteAggregationDefect, Certificate] =
    Certificate.aggregateLeiosCert(committee, signatures).left.map(VoteAggregationDefect(rbHash, _))

/** The pure state of `newLeiosVoteState` (`LeiosVoteState.hs:146-247`, ouroboros-consensus
  * 2416493b): the tallies by announcing block and the order in which their blocks were first seen.
  * Of the blocks voted for with no deadline, only the [[LeiosVoteState.Window]] most recently first
  * seen are kept (`boundPoints`, `LeiosVoteState.hs:128-145` at ouroboros-consensus d91b3557), a
  * memory bound only; the votes with a deadline, which every vote the node takes now has, are kept
  * until the pruning passes it, as rc-2026w49 keeps them, however many blocks are voted for.
  *
  * As rc-2026w49 keeps them (ouroboros-consensus a65b396b
  * `Ouroboros/Consensus/Leios/VoteState.hs:115-137, 402-465`): the deadline of each election slot's
  * votes, until which they are relayed (`slotRelayUntil`, in picoseconds since the Unix epoch), and
  * when the votes were last pruned (`votesPrunedAt`), past which a vote is no longer recorded; and
  * the certificates apart from the tallies, each with its election slot, kept until the immutable
  * tip passes that slot (`Certificates`, `:428-465`), however long after its votes were forgotten
  * or its tally evicted.
  */
final case class LeiosVoteState private (
    points: SortedMap[RbHash, PointVotes],
    order: Vector[RbHash],
    deadlines: Map[Word64, BigInt],
    votesPrunedAt: BigInt,
    certificates: Map[RbHash, (Option[Word64], Certificate)],
    certificatesPrunedAt: BigInt
):

  /** `seenIn` (`LeiosVoteState.hs:113-115`, ouroboros-consensus 2416493b): this seat's vote for
    * this block was counted.
    */
  def seen(vote: Vote): Boolean =
    points.get(vote.announcingRbHash).exists(_.voters.contains(vote.voter))

  /** `hasSeenVote` (ouroboros-consensus a65b396b `Ouroboros/Consensus/Leios/VoteState.hs:152-167`):
    * a vote of this seat counted in the election of slot `election`, for any of its announcing
    * blocks; or for this vote's block where no vote counted for it named its election.
    */
  def seenIn(election: Word64, vote: Vote): Boolean =
    points.valuesIterator.exists(p =>
      p.election.exists(_.toBigInt == election.toBigInt) && p.voters.contains(vote.voter)
    ) || points
      .get(vote.announcingRbHash)
      .exists(p => p.election.isEmpty && p.voters.contains(vote.voter))

  /** `getCertificate` (ouroboros-consensus a65b396b `Ouroboros/Consensus/Leios/VoteState.hs:
    * 446-452`): the certificate of the announcement, kept apart from its tally.
    */
  def certificate(rbHash: RbHash): Option[Certificate] = certificates.get(rbHash).map(_._2)

  /** `pruneVotes` (`VoteState.hs:402-424` at a65b396b): the votes of every election slot whose
    * deadline passed at `now`, in picoseconds since the Unix epoch, forgotten, and `now` the time
    * the votes were last pruned; nothing at or before the last pruning. The tallies of those slots
    * go with them; their certificates stay. A vote with no election slot is never pruned so.
    */
  def prunedVotes(now: BigInt): LeiosVoteState =
    if now <= votesPrunedAt then this
    else
      val expired = deadlines.collect { case (slot, until) if until < now => slot }.toSet
      val gone = points.collect {
        case (rb, p) if p.election.exists(e => expired.exists(_.toBigInt == e.toBigInt)) => rb
      }.toSet
      copy(
        points = points -- gone,
        order = order.filterNot(gone.contains),
        deadlines = deadlines -- expired,
        votesPrunedAt = now
      )

  /** `pruneCertificates` (`VoteState.hs:454-465` at a65b396b): the certificates of every election
    * slot before `immutableTip` 's slot forgotten; one of no election slot is kept.
    */
  def prunedCertificates(immutableTip: Word64): LeiosVoteState =
    val at = immutableTip.toBigInt.max(certificatesPrunedAt)
    copy(
      certificates = certificates.filter((_, c) => c._1.forall(_.toBigInt >= at)),
      certificatesPrunedAt = at
    )

  /** `queryVoters` (`LeiosVoteState.hs:244-246`, ouroboros-consensus 2416493b): the weight of each
    * seat counted for the block.
    */
  def voters(rbHash: RbHash): Map[SeatId, Weight] =
    points.get(rbHash).fold(Map.empty[SeatId, Weight])(_.voters.view.mapValues(_._1).toMap)

  /** `recordVote` (`LeiosVoteState.hs:172-234`, ouroboros-consensus 2416493b;
    * `VoteState.hs:351-402` at ee9649b0), the transaction of `addVote` once the vote is validated:
    * a vote counted already is `AlreadyKnown` and changes nothing; otherwise room is made for its
    * block first and its weight is counted. Where the tally is at or above `threshold` and the
    * announcement has no certificate yet, its votes are given for one to be assembled
    * ([[VoteQuorum]]) and recorded ([[certified]]): by a later vote again where that did not come
    * to pass. A vote a client accepted names its `election` slot, recorded with its block, and
    * counted already is a vote of its seat in that election (`recordVote`'s check again,
    * ouroboros-consensus a65b396b `Ouroboros/Consensus/Leios/VoteState.hs:221-224`).
    */
  def record(
      vote: Vote,
      weight: Weight,
      committee: Committee,
      threshold: Weight,
      election: Option[Word64] = None,
      validUntil: Option[BigInt] = None
  ): (LeiosVoteState, AddVoteResult, Option[VoteQuorum]) =
    // `recordVote`'s checks (ouroboros-consensus a65b396b `Ouroboros/Consensus/Leios/VoteState.hs:
    // 346-361`): a vote whose deadline the votes were pruned past is too late, then one known
    if validUntil.exists(_ < votesPrunedAt) then (this, AddVoteResult.ArrivedTooLate, None)
    else if election.fold(seen(vote))(seenIn(_, vote)) then (this, AddVoteResult.AlreadyKnown, None)
    else
      val rbHash = vote.announcingRbHash
      // a vote with a deadline is kept until the pruning passes it, however many other
      // announcements are voted for meanwhile (`recordVote`, `pruneVotes`, `VoteState.hs:346-424`
      // at a65b396b), and takes its block's tally out of the window, as does any later vote for a
      // block a vote with a deadline counted for; only a tally of votes without one, which no
      // pruning forgets, counts against the window
      val (bounded, nextOrder) =
        if validUntil.isDefined then (points, order.filterNot(_ == rbHash))
        // a block out of the window with a tally: a vote with a deadline took it out
        else if points.contains(rbHash) && !order.contains(rbHash) then (points, order)
        else LeiosVoteState.boundPoints(rbHash, points, order)
      val point = bounded.getOrElse(rbHash, PointVotes.empty)
      // `insertLookupWithKey` replaces the seat's earlier entry, so its weight leaves the total;
      // with `seen` above no seat is counted twice, as there
      val replaced = point.voters.get(vote.voter).fold(Weight.zero)(_._1)
      val voters = point.voters.updated(vote.voter, (weight, vote.signature))
      val total = Weight(point.total.value + weight.value - replaced.value)
      val slot = point.election.orElse(election)
      val next = copy(
        points = bounded.updated(rbHash, PointVotes(voters, total, slot)),
        order = nextOrder,
        deadlines = (election, validUntil).tupled.fold(deadlines)((e, until) =>
          deadlines.updatedWith(e)(_.orElse(Some(until)))
        )
      )
      val quorum = Option.when(
        Ordering[Weight].gteq(total, threshold) && !certificates.contains(rbHash)
      )(VoteQuorum(rbHash, slot, committee, voters.view.mapValues(_._2).toMap))
      (next, AddVoteResult.Added(VoteTally(weight, total, threshold), None), quorum)

  /** `recordCertificate` (`VoteState.hs:283-295` at a65b396b): the certificate assembled from
    * `quorum` kept, and whether it was, once: not where the announcement has one already, nor where
    * its election slot is below the immutable tip the certificates were pruned at.
    */
  def certified(quorum: VoteQuorum, certificate: Certificate): (LeiosVoteState, Boolean) =
    val fresh = !certificates.contains(quorum.rbHash) &&
      quorum.election.forall(_.toBigInt >= certificatesPrunedAt)
    if fresh then
      (
        copy(certificates = certificates.updated(quorum.rbHash, (quorum.election, certificate))),
        true
      )
    else (this, false)

  /** `addVote` once the vote is validated, with no other change between its steps: [[record]], then
    * the certificate of a quorum assembled and recorded ([[certified]]), told only when it is
    * recorded (`TraceLeiosCertified`, `VoteState.hs:269-278` at a65b396b).
    */
  def add(
      vote: Vote,
      weight: Weight,
      committee: Committee,
      threshold: Weight,
      election: Option[Word64] = None,
      validUntil: Option[BigInt] = None
  ): (LeiosVoteState, AddVoteResult, Option[VoteAggregationDefect]) =
    val (next, result, quorum) = record(vote, weight, committee, threshold, election, validUntil)
    quorum.fold((next, result, None))(q =>
      q.certificate match
        case Left(failed) => (next, result, Some(failed))
        case Right(cert) =>
          val (kept, fresh) = next.certified(q, cert)
          (kept, if fresh then result.certifiedBy(cert) else result, None)
    )

object LeiosVoteState:
  /** `leiosVoteWindow` (`LeiosVoteState.hs:152-153`, ouroboros-consensus d91b3557): how many of the
    * newest blocks of our chain we take votes for.
    */
  val VoteWindow: Int = 8

  /** `withinVoteWindow` (`LeiosVoteState.hs:155-158`, ouroboros-consensus d91b3557): whether a
    * block is among the newest [[VoteWindow]] of our chain's, given newest first.
    */
  def withinVoteWindow(newestFirst: Vector[RbHash])(rbHash: RbHash): Boolean =
    newestFirst.take(VoteWindow).contains(rbHash)

  /** `maxAnnouncementCount` (`LeiosTxCache/API.hs:154-155`, ouroboros-consensus 2416493b). */
  val Window: Int = 128

  val empty: LeiosVoteState =
    LeiosVoteState(SortedMap.empty, Vector.empty, Map.empty, BigInt(0), Map.empty, BigInt(0))

  /** `boundPoints` (`LeiosVoteState.hs:131-143`, ouroboros-consensus 2416493b): a block already
    * tallied keeps its place; a new one goes last, and the first seen is dropped once more than
    * [[Window]] are held.
    */
  private def boundPoints(
      rbHash: RbHash,
      points: SortedMap[RbHash, PointVotes],
      order: Vector[RbHash]
  ): (SortedMap[RbHash, PointVotes], Vector[RbHash]) =
    if points.contains(rbHash) then (points, order)
    else
      val grown = order :+ rbHash
      grown.headOption match
        case Some(oldest) if grown.sizeIs > Window => (points - oldest, grown.drop(1))
        case _                                     => (points, grown)
