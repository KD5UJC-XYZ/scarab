// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.Concurrent
import cats.effect.std.Semaphore
import cats.mtl.Raise
import cats.syntax.all.*
import xyz.kd5ujc.scarab.consensus.leios.{
  AcceptedVote,
  AddVoteResult,
  LeiosVoteState,
  TipCommittee,
  VoteAggregationDefect,
  VoteInvalid,
  VoteQuorum
}
import xyz.kd5ujc.scarab.crypto.bls.{BlsError, Certificate, Committee, RbHash, SeatId, Vote, Weight}
import xyz.kd5ujc.scarab.ledger.LeiosCertificationDefect
import xyz.kd5ujc.scarab.node.leiosfetch.Readiness

/** Why the vote state reached no answer on a vote: a failure of this node, never a verdict on the
  * vote.
  */
enum LeiosVotesDefect:
  /** The native BLS library failed while the vote's signature was checked. */
  case Verification(cause: BlsError.Backend)

  /** The committee of the selection's tip could not be read from its ledger
    * ([[LeiosCertificationDefect]]): a state the reference cannot hold.
    */
  case Committee(cause: LeiosCertificationDefect)

/** The node's Leios vote state, `LeiosVoteState m` (`LeiosVoteState.hs:42-55, 146-247`,
  * ouroboros-consensus 2416493b): the votes of this node and of its peers, tallied by announcing
  * block against the committee of the selection's tip, and a certificate assembled once a tally
  * reaches the quorum. It is held in memory only, as the reference's `TVar` s are, in one state
  * with the log the votes are relayed from ([[LeiosRelayed]]).
  */
final class LeiosVotes[F[_]] private (
    relayed: LeiosRelayed.Cell[F],
    committee: F[Either[LeiosCertificationDefect, Option[TipCommittee]]],
    votable: F[RbHash => Boolean],
    checks: Semaphore[F],
    val checksAtOnce: Int,
    aggregationFailed: VoteAggregationDefect => F[Unit]
)(using F: Concurrent[F]):
  import LeiosVotes.Verified

  /** `addVote` (`LeiosVoteState.hs:168-247`, ouroboros-consensus d91b3557): a vote whose block is
    * not `votable` is `NotVotable`, and one counted already `AlreadyKnown`, before any check, read
    * together as the reference reads them in one transaction; then the committee in force, read
    * once (`NoCommittee` without one); then the vote is validated against it outside the update,
    * the pairing being the costly part; then, in one update, counted unless a concurrent add
    * counted it first. A vote added so has no deadline, and is not relayed: the node relays the
    * votes [[accepted]] takes, its own among them.
    */
  def add(vote: Vote, election: Option[xyz.kd5ujc.scarab.protocol.LeiosWord.Word64] = None)(using
      Raise[F, LeiosVotesDefect]
  ): F[AddVoteResult] =
    commit(Verified.unread(vote), election)

  /** [[add]] of a vote whose signature may have been checked ahead of its turn ([[verify]]): every
    * step of `addVote` is taken here, at the vote's turn, in its order: whether its block is one we
    * take votes for and whether it counted already, then the committee in force now, then the
    * check, which is the one made ahead only where it was made against this same committee, and
    * otherwise made here; then the update. So a vote checked ahead counts exactly as [[add]] would
    * count it now, whatever changed since its check.
    */
  def commit(
      verified: Verified,
      election: Option[xyz.kd5ujc.scarab.protocol.LeiosWord.Word64] = None
  )(using defect: Raise[F, LeiosVotesDefect]): F[AddVoteResult] =
    val vote = verified.vote
    (votable.map(_(vote.announcingRbHash)), relayed.get.map(_.votes.seen(vote))).tupled.flatMap {
      case (false, _)   => F.pure(AddVoteResult.NotVotable)
      case (true, true) => F.pure(AddVoteResult.AlreadyKnown)
      case (true, false) =>
        committee.flatMap {
          case Left(failed) =>
            defect.raise[LeiosVotesDefect, AddVoteResult](LeiosVotesDefect.Committee(failed))
          case Right(None) => F.pure(AddVoteResult.NoCommittee)
          case Right(Some(tip)) =>
            validated(verified, tip).flatMap {
              case Left(reason) => F.pure(AddVoteResult.Invalid(reason))
              case Right(weight) =>
                counted { held =>
                  val (next, result, quorum) =
                    held.votes.record(vote, weight, tip.committee, tip.threshold, election)
                  (held.copy(votes = next), result, quorum)
                }
            }
        }
    }

  /** `addVote` of a vote a LeiosNotify client accepted (ouroboros-consensus a65b396b
    * `Ouroboros/Consensus/Leios/VoteState.hs:225-279`), once the client waited for its window,
    * `received` the instant the client read before it waited, in picoseconds since the Unix epoch,
    * and `announced` whether the node accepted the announcement it is for (`hasAnnouncement`): in
    * the reference's order, received after its deadline `ArrivedTooLate`; for an announcement the
    * node did not accept `NotAnnounced`; a vote of its seat in its election counted already
    * `AlreadyKnown`; then, last as the costliest, validated against its election's committee
    * (`validateVote`, `:318-335`), `Invalid` for the client to end the peer with; then counted with
    * its election's quorum, whether or not its block is on the selection, and appended to the log
    * the LeiosNotify servers read, until its deadline, as one step ([[LeiosRelayed.recorded]]),
    * which refuses it where the votes were pruned past its deadline meanwhile. The signature
    * checked ahead ([[verify]]) is used where it was checked against this same committee.
    */
  def accepted(
      vote: AcceptedVote[TipCommittee],
      verified: Verified,
      received: BigInt,
      announced: F[Boolean]
  )(using Raise[F, LeiosVotesDefect]): F[AddVoteResult] =
    val v = verified.vote
    (relayed.get.map(_.votes.seenIn(vote.slot, v)), announced).tupled.flatMap { (seen, ann) =>
      if received > vote.window.untilPicos then F.pure(AddVoteResult.ArrivedTooLate)
      else if !ann then F.pure(AddVoteResult.NotAnnounced)
      else if seen then F.pure(AddVoteResult.AlreadyKnown)
      else
        validated(verified, vote.committee).flatMap {
          case Left(reason) => F.pure(AddVoteResult.Invalid(reason))
          case Right(weight) =>
            counted(_.recorded(v, weight, vote.committee, vote.slot, vote.window.untilPicos))
        }
    }

  /** `validateLeiosVote` of `verified` against `tip` 's committee, made ahead where it was made
    * against this same committee; a failure of the native library is the node's defect.
    */
  private def validated(verified: Verified, tip: TipCommittee)(using
      defect: Raise[F, LeiosVotesDefect]
  ): F[Either[VoteInvalid, Weight]] =
    verified.verdict(tip).fold(VoteInvalid.validate(tip.committee, verified.vote))(Right(_)) match
      case Left(native) =>
        defect.raise[LeiosVotesDefect, Either[VoteInvalid, Weight]](
          LeiosVotesDefect.Verification(native)
        )
      case Right(verdict) => F.pure(verdict)

  /** A validated vote counted by `count`, in one update that wakes the servers where it was
    * appended to the log; then, where it is of a quorum with no certificate yet, the certificate
    * assembled from the votes it was counted with, outside any update, as that is costly, and
    * recorded unless another vote's was meanwhile (`addVote`, ouroboros-consensus ee9649b0
    * `Ouroboros/Consensus/Leios/VoteState.hs:257-295`). One that could not be assembled is told,
    * the vote counted all the same (`TraceLeiosAggregationFailed`).
    */
  private def counted(
      count: LeiosRelayed => (LeiosRelayed, AddVoteResult, Option[VoteQuorum])
  ): F[AddVoteResult] =
    F.uncancelable(_ =>
      relayed
        .commit { held =>
          val (next, result, quorum) = count(held)
          (next, (result, quorum), Readiness.Notice.Quiet)
        }
        .flatMap((result, quorum) =>
          quorum.fold(F.pure(result))(q =>
            // another vote's certificate may be there by now: nothing is assembled for it again
            certificate(q.rbHash)
              .map(_.isDefined)
              .ifM(
                F.pure(result),
                F.unit.flatMap(_ =>
                  q.certificate match
                    case Left(failed) => aggregationFailed(failed).as(result)
                    case Right(cert) =>
                      certified(q, cert).map(if _ then result.certifiedBy(cert) else result)
                )
              )
          )
        )
    )

  /** The certificate of `quorum` recorded, and whether it was; no server is woken for it. */
  private def certified(quorum: VoteQuorum, certificate: Certificate): F[Boolean] =
    relayed.write { held =>
      val (next, fresh) = held.votes.certified(quorum, certificate)
      (held.copy(votes = next), fresh)
    }

  /** `vote` 's signature checked ahead of its turn against the committee in force now, at most as
    * many at once as the node allows, the committee read included, as its first read in an epoch
    * decodes every seat's key: the costly part of [[add]], made where it changes nothing a turn
    * relies on, since [[commit]] and [[accepted]] read everything again at the vote's turn, and use
    * the check only against this same committee. A vote that counted already, a committee that
    * cannot be read or none, a failure of the native library, or a failure of this reading leaves
    * the vote unread, for its turn to check.
    */
  def verify(vote: Vote): F[Verified] =
    relayed.get
      .map(_.votes.seen(vote))
      .flatMap {
        case false =>
          checks.permit.surround(committee.map {
            case Right(Some(tip))      => Verified.against(tip, vote)
            case Left(_) | Right(None) => Verified.unread(vote)
          })
        case true => F.pure(Verified.unread(vote))
      }
      .handleError(_ => Verified.unread(vote))

  /** The votes of one `MsgLeiosVotes` from a peer, each added in turn (`NodeToNode.hs:717-766`,
    * ouroboros-consensus 2416493b); a vote that does not count is dropped, as there, and the
    * answers say which.
    */
  def received(votes: Vector[Vote])(using Raise[F, LeiosVotesDefect]): F[Vector[AddVoteResult]] =
    votes.traverse(add(_))

  /** `queryCert` (`LeiosVoteState.hs:241-243`, ouroboros-consensus 2416493b). */
  def certificate(rbHash: RbHash): F[Option[Certificate]] =
    relayed.get.map(_.votes.certificate(rbHash))

  /** `pruneVotes` (ouroboros-consensus a65b396b `Ouroboros/Consensus/Leios/VoteState.hs:402-424`)
    * at `now`, in picoseconds since the Unix epoch ([[LeiosVoteState.prunedVotes]]).
    */
  def pruneVotes(now: BigInt): F[Unit] = pruned(_.prunedVotes(now))

  /** `pruneCertificates` (`VoteState.hs:454-465` at a65b396b) at the immutable tip's slot. */
  def pruneCertificates(immutableTip: xyz.kd5ujc.scarab.protocol.LeiosWord.Word64): F[Unit] =
    pruned(_.prunedCertificates(immutableTip))

  /** A pruning of the votes, which appends nothing, so that no server is woken. */
  private def pruned(change: LeiosVoteState => LeiosVoteState): F[Unit] =
    relayed.write(held => (held.copy(votes = change(held.votes)), ()))

  /** `queryVoters` (`LeiosVoteState.hs:244-246`, ouroboros-consensus 2416493b). */
  def voters(rbHash: RbHash): F[Map[SeatId, Weight]] = relayed.get.map(_.votes.voters(rbHash))

object LeiosVotes:
  /** `newLeiosVoteState` (`LeiosVoteState.hs:146-156`, ouroboros-consensus 2416493b) of the
    * committee in force, read for each vote: `leiosCommitteeOfTip` of the selection's ledger state
    * (`NodeKernel.hs:988-991`), or the defect that left it unread.
    */
  /** @param relayed
    *   The state the votes are counted in, with the log they are relayed from: the node's
    *   ([[LeiosFetchNode.relayed]]).
    * @param votable
    *   Whether a block is one the node's own votes are taken for ([[LeiosVotes.add]]): among the
    *   newest [[LeiosVoteState.VoteWindow]] of the selection (`withinVoteWindow`,
    *   `NodeKernel.hs:986-998` at ouroboros-consensus d91b3557). A peer's vote is taken for any
    *   announcement the node accepted ([[LeiosVotes.accepted]]).
    * @param checks
    *   How many votes' signatures may be checked ahead of their turn at once, node-wide; at least
    *   one ([[LeiosVotes.verify]]).
    * @param aggregationFailed
    *   Told each certificate the vote state could not assemble at the quorum
    *   (`TraceLeiosAggregationFailed`); none tells nothing.
    */
  def create[F[_]: Concurrent](
      relayed: LeiosRelayed.Cell[F],
      committee: F[Either[LeiosCertificationDefect, Option[TipCommittee]]],
      votable: F[RbHash => Boolean],
      checks: Int = 1,
      aggregationFailed: Option[VoteAggregationDefect => F[Unit]] = None
  ): F[LeiosVotes[F]] =
    val atOnce = math.max(1, checks)
    Semaphore[F](atOnce.toLong).map(
      new LeiosVotes(
        relayed,
        committee,
        votable,
        _,
        atOnce,
        aggregationFailed.getOrElse(_ => Concurrent[F].unit)
      )
    )

  /** A vote with its signature checked ahead of its turn against a committee, or with nothing
    * checked ([[Verified.unread]]). The check is `validateLeiosVote` ([[VoteInvalid.validate]])
    * itself, made where the value is made, so a verdict is always that committee's on the vote; a
    * vote's turn uses it only against that same committee ([[verdict]]).
    */
  final class Verified private (
      val vote: Vote,
      checked: Option[(Committee, Either[VoteInvalid, Weight])]
  ):
    /** The verdict of the check where it was made against `tip` 's own committee, the value whose
      * seats the check read, which `validate` would give again.
      */
    def verdict(tip: TipCommittee): Option[Either[VoteInvalid, Weight]] =
      checked.collect { case (members, verdict) if members eq tip.committee => verdict }

  object Verified:
    /** A vote with nothing checked: its turn checks it, as [[LeiosVotes.add]] does. */
    def unread(vote: Vote): Verified = new Verified(vote, None)

    /** `vote` checked against `tip` 's committee; a failure of the native library is no verdict on
      * the vote, and leaves it unread.
      */
    def against(tip: TipCommittee, vote: Vote): Verified =
      VoteInvalid
        .validate(tip.committee, vote)
        .fold(_ => unread(vote), verdict => new Verified(vote, Some((tip.committee, verdict))))
