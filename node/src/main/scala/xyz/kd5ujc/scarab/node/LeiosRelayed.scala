// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.Temporal
import cats.syntax.all.*
import xyz.kd5ujc.scarab.consensus.leios.{
  AddVoteResult,
  LeiosNotice,
  LeiosNotifyLog,
  LeiosVoteState,
  TipCommittee,
  VoteQuorum
}
import xyz.kd5ujc.scarab.crypto.bls.{Vote, Weight}
import xyz.kd5ujc.scarab.node.leiosfetch.{Readiness, Shared}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** What the node relays and the votes it counted, which one transaction of the reference changes
  * together (`recordVote`, ouroboros-consensus ee9649b0
  * `Ouroboros/Consensus/Leios/VoteState.hs:351-372`), and so one state here: a vote is counted only
  * as it is appended to the log.
  */
final case class LeiosRelayed(log: LeiosNotifyLog, votes: LeiosVoteState):
  /** The log changed by `change`; this very value where that leaves the very log, so that no reader
    * is woken.
    */
  def logging(change: LeiosNotifyLog => LeiosNotifyLog): LeiosRelayed =
    val next = change(log)
    if next eq log then this else copy(log = next)

  /** `recordVote`: `vote`, validated at `weight` against `tip`, counted in the election slot
    * `election` and appended to the log until its deadline `validUntil`, as one step, or neither:
    * where the votes were pruned past that deadline, or it is counted already. As the votes are
    * pruned before the log ([[LeiosNotifyRelay.deadlinePruner]]), the log takes every vote counted
    * so. The votes of a quorum are given, for the certificate to be assembled outside this step.
    */
  def recorded(
      vote: Vote,
      weight: Weight,
      tip: TipCommittee,
      election: Word64,
      validUntil: BigInt
  ): (LeiosRelayed, AddVoteResult, Option[VoteQuorum]) =
    val (next, result, quorum) =
      votes.record(vote, weight, tip.committee, tip.threshold, Some(election), Some(validUntil))
    result match
      case AddVoteResult.Added(_, _) =>
        (LeiosRelayed(log.append(LeiosNotice.Voted(vote), validUntil), next), result, quorum)
      case AddVoteResult.NoCommittee | AddVoteResult.Invalid(_) | AddVoteResult.AlreadyKnown |
          AddVoteResult.NotVotable | AddVoteResult.ArrivedTooLate | AddVoteResult.NotAnnounced =>
        (this, result, quorum)

object LeiosRelayed:
  val empty: LeiosRelayed = LeiosRelayed(LeiosNotifyLog.empty, LeiosVoteState.empty)

  /** The state, which the LeiosNotify servers wait on. */
  type Cell[F[_]] = Shared[F, LeiosRelayed]

  /** A state nothing was relayed or counted in yet. The fetch coordinator waits for nothing here,
    * so the signal its changes could give is the cell's own and stays unread.
    */
  def create[F[_]: Temporal]: F[Cell[F]] = Readiness.create[F].flatMap(Shared.create(empty, _))
