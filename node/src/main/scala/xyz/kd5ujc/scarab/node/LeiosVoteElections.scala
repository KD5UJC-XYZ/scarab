// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.Monad
import cats.effect.{Ref, Sync}
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Rational
import xyz.kd5ujc.scarab.consensus.Praos2
import xyz.kd5ujc.scarab.consensus.leios.{LeiosPeriods, TipCommittee, VoteElection}
import xyz.kd5ujc.scarab.ledger.{HeaderDefect, HeaderError, LeiosCertificationDefect, Praos2Defect}
import xyz.kd5ujc.scarab.ledger.state.LeiosCommittee
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** The elections the node's LeiosNotify clients judge votes by (`checkLeiosVotes`,
  * ouroboros-consensus a65b396b
  * `Ouroboros/Consensus/MiniProtocol/LeiosNotify/Client/State.hs:489-499`): an election slot's
  * ledger view forecast from the immutable tip, its committee seated as the node's other committees
  * are ([[MirrorRules.seated]]), kept for the immutable tip it was read of, so that the votes of
  * one election, of every peer, read the forecast and seat the committee once. The immutable chain
  * only grows, so its tip's slot names it.
  */
final class LeiosVoteElections[F[_]: Monad] private (
    held: Ref[F, LeiosVoteElections.Held],
    seated: (LeiosCommittee, Rational) => F[Either[LeiosCertificationDefect, TipCommittee]]
):
  /** The election of `slot` as `imm` forecasts it, read once for each immutable tip. */
  def of(imm: LeiosImmutableTip, slot: Word64): F[LeiosVoteElections.Read] =
    held.get.flatMap(_.at(imm.slot, slot) match
      case Some(read) => read.pure[F]
      case None =>
        LeiosVoteElections
          .seat(imm.election(slot), seated)
          .flatTap(read => held.update(_.kept(imm.slot, slot, read))))

object LeiosVoteElections:
  /** A defect of the node's own reading an election, never a verdict on a vote. */
  type Defect = HeaderDefect | HeaderError | LeiosCertificationDefect

  /** An election read: its committee seated, or the node's defect. */
  type Read = Either[Defect, VoteElection[TipCommittee]]

  /** How many election slots are kept for one immutable tip; past it they are read again. */
  val Bound: Int = 64

  def create[F[_]: Sync](
      seated: (LeiosCommittee, Rational) => F[Either[LeiosCertificationDefect, TipCommittee]]
  ): F[LeiosVoteElections[F]] =
    Ref.of[F, Held](Held(None, Map.empty)).map(new LeiosVoteElections(_, seated))

  /** What `checkLeiosVotes` makes of the ledger view forecast for an election slot
    * (`Client/State.hs:489-498` at ouroboros-consensus a65b396b): past the forecast's range
    * `OutsideHorizon`; within it, a view of an era without Leios `WithoutLeios`; else Leios, with
    * the view's periods. A view the node could not make, or a ledger it could not read, is its own
    * defect, as the announcement's check takes them ([[Praos2Headers.announcement]]).
    */
  private[node] def ofView(
      read: Either[Praos2Headers.Unforecast, Option[Praos2.LedgerView]]
  ): Either[HeaderDefect | HeaderError, VoteElection[Praos2.LedgerView]] = read match
    case Left(Praos2Headers.Unforecast.Horizon)   => Right(VoteElection.OutsideHorizon)
    case Left(Praos2Headers.Unforecast.View(f))   => Left(HeaderDefect.DijkstraView(f))
    case Left(Praos2Headers.Unforecast.Unread(p)) => Left(HeaderError.Structure(p))
    case Left(Praos2Headers.Unforecast.Vocabulary(e)) =>
      Left(HeaderDefect.Praos2(Praos2Defect.Vocabulary(e)))
    case Right(None) => Right(VoteElection.WithoutLeios)
    case Right(Some(view)) =>
      Right(
        VoteElection.Leios(
          view,
          LeiosPeriods(
            view.announcementPeriodMillis,
            view.votePeriodMillis,
            view.diffusionPeriodMillis
          )
        )
      )

  /** An election's committee seated: `llvCommittee` with `llvQuorumStakeThreshold`, its seats
    * selected where the view selects them from the mark ([[Praos2.CommitteeSeats]]).
    */
  private[node] def seat[F[_]: Monad](
      election: Either[Defect, VoteElection[Praos2.LedgerView]],
      seated: (LeiosCommittee, Rational) => F[Either[LeiosCertificationDefect, TipCommittee]]
  ): F[Read] = election match
    case Left(defect)                       => Left(defect).pure[F]
    case Right(VoteElection.WithoutLeios)   => Right(VoteElection.WithoutLeios).pure[F]
    case Right(VoteElection.OutsideHorizon) => Right(VoteElection.OutsideHorizon).pure[F]
    case Right(VoteElection.Leios(view, periods)) =>
      view.committee.committee.fold(
        e => Left(LeiosCertificationDefect.Seating(e)).pure[F],
        seated(_, view.quorum).map(_.map(VoteElection.Leios(_, periods)))
      )

  /** The elections read of one immutable tip, by election slot. */
  private[node] final case class Held(tip: Option[Word64], bySlot: Map[Word64, Read]):
    def at(imm: Option[Word64], slot: Word64): Option[Read] =
      if sameTip(imm) then bySlot.get(slot) else None

    /** `read` kept for `slot` of the tip `imm`, the others forgotten when the tip moved or the
      * bound is reached.
      */
    def kept(imm: Option[Word64], slot: Word64, read: Read): Held =
      if sameTip(imm) && bySlot.sizeIs < Bound then copy(bySlot = bySlot.updated(slot, read))
      else Held(imm, Map(slot -> read))

    private def sameTip(imm: Option[Word64]): Boolean =
      (tip, imm) match
        case (None, None)       => true
        case (Some(a), Some(b)) => a.toBigInt == b.toBigInt
        case _                  => false
