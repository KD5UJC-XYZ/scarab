// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.data.NonEmptyVector
import cats.effect.{Outcome, Ref, Resource, Temporal}
import cats.effect.std.{Queue, Supervisor}
import cats.mtl.Raise
import cats.syntax.all.*
import fs2.Stream
import fs2.concurrent.{Signal, SignallingRef}
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.consensus.leios.{
  AcceptedVote,
  AddVoteResult,
  CurrentRound,
  EbClosureVerdict,
  Election,
  LeiosAnnounceState,
  LeiosNotVotedReason,
  LeiosVoteRounds,
  LeiosVotingDefect,
  TipCommittee,
  VoteRound,
  VoteTally,
  VoterElection,
  VotingKey,
  WhetherContinue
}
import xyz.kd5ujc.scarab.crypto.bls.{RbHash, Vote, Weight}
import xyz.kd5ujc.scarab.protocol.EbPoint
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.storage.LeiosEbNotification

/** What the voting thread traces (`TraceLeiosKernel`'s voting cases, `LeiosDemoTypes.hs:1661-1700`,
  * ouroboros-consensus 2416493b), `I` and `U` the causes of a closure that does not apply and of
  * one that cannot be read back ([[LeiosNotVotedReason]]).
  */
enum LeiosKernelEvent[+I, +U]:
  /** The node holds no voting key, so it never votes (`runLeiosVoting`'s `[]` case,
    * `LeiosVoting.hs:266-269` at 2416493b).
    */
  case VotingDisabled

  /** A vote round kept for an endorser block whose closure the node acquired, its election seated
    * (`EbTxsAcquired`, ouroboros-consensus a65b396b `Ouroboros/Consensus/Leios/Voting.hs:274-285`,
    * which traces nothing; the line `TraceLeiosVoteScheduled` of rc-2026w47): the time until its
    * window opens and until it shuts, either past when negative.
    */
  case VoteScheduled(point: EbPoint, voteIn: FiniteDuration, deadlineIn: FiniteDuration)

  /** No wall-clock onset for the endorser block's slot (`newVoteTimers`' `Left horizon`,
    * `LeiosVoting.hs:185-190` at 2416493b): no longer told, rc-2026w49 names it `NoLeiosLedgerView`
    * ([[LeiosNotVotedReason.NoLeiosLedgerView]]).
    */
  case NoVoteOnset(point: EbPoint)

  /** A closure checked valid: the transactions reapplied and those applied in full, and how long
    * the check took (`TraceLeiosEbValidated`, `LeiosVoting.hs:360-372`,
    * `LeiosDemoTypes.hs:1691-1702` at 2416493b, without the applied ones' summed measure, #54).
    */
  case EbValidated(point: EbPoint, reapplied: Int, applied: Int, duration: FiniteDuration)

  /** A peer's transactions of an endorser block's closure pre-validated ([[LeiosPrevalidation]], an
    * Improvement, #79): of the `offered` ones, those `independent` of transactions off the chain,
    * and those of them `validated` in full and so newly tagged in the transaction cache (none whose
    * endorser blocks were evicted meanwhile), and how long it took.
    */
  case TxsPrevalidated(
      point: EbPoint,
      offered: Int,
      independent: Int,
      validated: Int,
      duration: FiniteDuration
  )

  /** None of a reply's transactions pre-validated, and why ([[LeiosPrevalidation.Skip]], #79). */
  case PrevalidationSkipped(point: EbPoint, reason: LeiosPrevalidation.Skip)

  /** A vote of ours counted (`TraceLeiosVoted`, `LeiosVoting.hs:397` at 2416493b). */
  case Voted(vote: Vote, weight: Weight)

  /** A vote counted, with the tally after it (`TraceLeiosVoteAcquired`, `LeiosVoting.hs:398-404` at
    * 2416493b).
    */
  case VoteAcquired(vote: Vote, tally: VoteTally)

  /** The tally of the announcing block reached the quorum (`TraceLeiosCertified`,
    * `LeiosVoting.hs:409-411` at 2416493b).
    */
  case Certified(rbHash: RbHash)

  /** No vote was cast for the endorser block, and why (`TraceLeiosNotVoted`, ouroboros-consensus
    * a65b396b `Ouroboros/Consensus/Leios/Voting.hs:408-410, 515-517`); a
    * [[LeiosNotVotedReason.VoteRejected]] is the reference's `VoteNotAdded`, with the answer to the
    * first vote, as none was added.
    */
  case NotVoted(point: EbPoint, reason: LeiosNotVotedReason[I, U])

/** What the node's voter reads and does (`VotingEnv`, ouroboros-consensus a65b396b
  * `Ouroboros/Consensus/Leios/Voting.hs:137-150`): the wall clock, in picoseconds since the Unix
  * epoch (`systemTimeCurrent`); the election of a slot as the immutable tip forecasts it
  * (`forecastElectionView`, `:531-546`), none where it has no Leios view of it; the endorser block
  * the tip of the selection announces, with the tip's hash (`tipAnnouncement`, `:580-594`), and
  * each change of that tip; the announcements the node accepted (`AnnounceState`); the closure
  * check of an endorser block on the ledger state of the block that announced it, asking whether to
  * go on before each transaction, none where the selection is no longer at that block
  * (`withForkerAt`, `:423-447`); and the vote state's `addVote` (`:490-503`).
  */
trait LeiosVoterEnv[F[_], I, U]:
  def now: F[BigInt]
  def election(slot: Word64): F[Option[VoterElection]]
  def tipAnnouncement: F[Option[(EbPoint, RbHash)]]
  def tipChanges: Stream[F, Unit]
  def announcements: Signal[F, LeiosAnnounceState]
  def validate(
      point: EbPoint,
      announcing: RbHash,
      whetherContinue: F[WhetherContinue]
  ): F[Option[EbClosureVerdict[I, U]]]
  def addVote(vote: AcceptedVote[TipCommittee]): F[AddVoteResult]

/** The node's Leios voting thread (`runLeiosVoting`, ouroboros-consensus a65b396b
  * `Ouroboros/Consensus/Leios/Voting.hs:212-228`, forked by the node kernel once its forging
  * threads hold their keys, `NodeKernel.hs:833-845`): the keeper of the vote rounds and the voter,
  * which share only the current vote round, the round of the block the tip announces.
  */
object LeiosVotingRun:
  /** How the keeper's look at the current round went (`currentRoundChanged`, `Voting.hs:318-330` at
    * a65b396b): the voter concluded the round meanwhile, which the keeper takes first; no change;
    * or the current round is now `wanted`.
    */
  private enum Swap:
    case Concluding
    case Unchanged
    case Changed(wanted: Option[CurrentRound])

  /** `runLeiosVoting` with the voting keys `keys`: none traces [[LeiosKernelEvent.VotingDisabled]]
    * and ends, as the node kernel starts no voting thread without keys (`NodeKernel.hs:842-845` at
    * a65b396b). Otherwise the keeper and the voter run for as long as the thread does, with the
    * store's `notifications` of acquired closures (`votingSubscribeAcquiredEbTxs`, an `AcquiredEb`
    * arming nothing); a defect of the vote raises `defect`, which ends the thread.
    *
    * The keeper ([[keeper]]) waits for an acquired closure on the store's subscription, or for a
    * wake on a queue from anything that may change which round is current or end one (the tip, the
    * voter's conclusion, a round's window); it takes the acquisitions from the subscription itself,
    * so that every one published is seen before the current round changes, as the reference's
    * transaction reads the subscription. Each round's closing timer is a fiber of the thread's own
    * supervisor, which marks the round closed before it wakes the keeper, so that a closed round is
    * ended before it can become current, as the reference's keeper tries `windowEnded` before
    * `currentRoundChanged`. The voter ([[voter]]) works on the current round.
    */
  def run[F[_], I, U](
      env: LeiosVoterEnv[F, I, U],
      keys: Vector[VotingKey],
      notifications: Resource[F, Queue[F, LeiosEbNotification]],
      trace: LeiosKernelEvent[I, U] => F[Unit]
  )(using F: Temporal[F], defect: Raise[F, LeiosVotingDefect]): F[Unit] =
    NonEmptyVector.fromVector(keys) match
      case None => trace(LeiosKernelEvent.VotingDisabled)
      case Some(_) =>
        (
          notifications,
          Supervisor[F],
          Resource.eval(Queue.unbounded[F, Unit]),
          Resource.eval(SignallingRef[F, Option[CurrentRound]](None)),
          Resource.eval(Ref.of[F, LeiosVoteRounds](LeiosVoteRounds.empty))
        ).tupled.use { (acquired, timers, wakes, current, rounds) =>
          // the tip and the voter's conclusions wake the keeper, as their variables retry its
          // transaction
          val tips: F[Unit] = env.tipChanges.evalMap(_ => wakes.offer(())).compile.drain
          val concluded: F[Unit] =
            current.discrete
              .filter(_.exists(_.voted.isDefined))
              .evalMap(_ => wakes.offer(()))
              .compile
              .drain
          val keeping = keeper(env, keys, trace, acquired, timers, wakes, current, rounds)
          val voting = voter(env, trace, current)
          // every loop is joined here, and none ends but by the thread's end or a defect
          F.both(tips, F.both(concluded, F.both(keeping, voting))).void
        }

  /** `keepVoteRounds` (`Voting.hs:233-330` at a65b396b): woken, the keeper does what is ready in
    * the order the reference's transaction tries it (`go`, `:257-264`) until nothing is left: the
    * round the voter concluded (`RoundConcluded`, `:266-270`), whose current round becomes none;
    * then a round whose window closed (`WindowEnded`, `:271-273`), with why the node did not vote
    * in it unless the voter concluded it (`endedReason`, `:308-315`); then an acquired closure
    * (`EbTxsAcquired`, `:274-285`), the one that woke the keeper or the next the subscription
    * holds; then the round of the block the tip announces made current (`CurrentRoundChanged`,
    * `:286-287, 318-330`). A round the voter concluded meanwhile is never written over: it is taken
    * first; and a round whose window closed never becomes current.
    */
  private def keeper[F[_], I, U](
      env: LeiosVoterEnv[F, I, U],
      keys: Vector[VotingKey],
      trace: LeiosKernelEvent[I, U] => F[Unit],
      acquired: Queue[F, LeiosEbNotification],
      timers: Supervisor[F],
      wakes: Queue[F, Unit],
      current: SignallingRef[F, Option[CurrentRound]],
      rounds: Ref[F, LeiosVoteRounds]
  )(using F: Temporal[F]): F[Unit] =
    // `EbTxsAcquired point` (`:274-285`): a round for a block not kept yet, its election seated as
    // the immutable tip forecasts it, its window's end armed on the monotonic clock from the moment
    // the wall clock is read (`delayUntil`, `:596-602`), closed at once where it passed
    def acquire(point: EbPoint): F[Unit] =
      rounds.get
        .map(_.has(point))
        .ifM(
          F.unit,
          env.election(point.slot).map(Election.seated(keys, _)).flatMap {
            case Left(reason) => trace(LeiosKernelEvent.NotVoted(point, reason))
            case Right(election) =>
              (env.now, F.monotonic).flatMapN { (now, armedAt) =>
                val closesIn = LeiosAnnounceState.picosToNanos(election.view.endsPicos - now)
                val closed = closesIn <= Duration.Zero
                trace(
                  LeiosKernelEvent.VoteScheduled(
                    point,
                    LeiosAnnounceState.picosToNanos(election.view.window.fromPicos - now),
                    closesIn
                  )
                ) *> rounds.update(_.acquired(point, election, closed)) *> timers
                  .supervise(
                    F.monotonic.flatMap(at =>
                      F.sleep((armedAt + closesIn - at).max(Duration.Zero))
                    ) *> rounds.update(_.closing(point)) *> wakes.offer(())
                  )
                  .void
                  .unlessA(closed)
              }
          }
        )
    def ended(point: EbPoint, round: VoteRound): F[Unit] =
      val why =
        if round.concluded then F.unit
        else
          (env.tipAnnouncement, env.announcements.get, rounds.get).flatMapN { (tip, ann, r) =>
            val announcing = tip.collect { case (p, rb) if p == point => rb }
            trace(
              LeiosKernelEvent.NotVoted(point, r.endedReason(point, announcing, ann.isAccepted))
            )
          }
      why *> rounds.update(_.removed(point))
    def swap: F[Swap] =
      (env.tipAnnouncement, rounds.get).flatMapN { (tip, r) =>
        val wanted = r.wanted(tip)
        current.modify {
          case concluding @ Some(CurrentRound(_, _, _, Some(_))) => (concluding, Swap.Concluding)
          case same if same.map(_.key) == wanted.map(_.key)      => (same, Swap.Unchanged)
          case _                                                 => (wanted, Swap.Changed(wanted))
        }
      }
    // the closure acquired next, if the subscription holds one (`acquired`, `:262`), an `AcquiredEb`
    // passed over
    val nextAcquired: F[Option[EbPoint]] =
      F.tailRecM(()) { _ =>
        acquired.tryTake.map {
          case None                                           => Right(None)
          case Some(LeiosEbNotification.AcquiredEbTxs(point)) => Right(Some(point))
          case Some(LeiosEbNotification.AcquiredEb(_, _))     => Left(())
        }
      }
    // the keeper's transaction, with the acquisition it was woken for, if it was; the wakes queued
    // by then are taken first, as what they woke it for is looked at now
    def settle(woken: Option[EbPoint]): F[Unit] =
      wakes.tryTakeN(None) *> F.tailRecM(woken) { pending =>
        current
          .modify {
            case Some(CurrentRound(point, _, _, Some(voted))) => (None, Some((point, voted)))
            case other                                        => (other, None)
          }
          .flatMap {
            case Some((point, voted)) =>
              rounds.update(_.concluded(point, voted)).as(Left(pending))
            case None =>
              rounds.get.map(_.ended).flatMap {
                case Some((point, round)) => ended(point, round).as(Left(pending))
                case None =>
                  pending.fold(nextAcquired)(p => F.pure(Some(p))).flatMap {
                    case Some(point) => acquire(point).as(Left(None))
                    case None =>
                      swap.flatMap {
                        case Swap.Concluding => F.pure(Left(None))
                        case Swap.Unchanged  => F.pure(Right(()))
                        case Swap.Changed(wanted) =>
                          rounds.update(_.changedTo(wanted)).as(Left(None))
                      }
                  }
              }
          }
      }
    // what woke the keeper: a notification of the store, or a wake; a notification the losing take
    // got before it was cancelled is kept, not lost
    val woken: F[Option[LeiosEbNotification]] =
      F.racePair(acquired.take, wakes.take).flatMap {
        case Left((won, other)) => other.cancel *> settled(won)
        case Right((other, _))  => other.cancel *> other.join.flatMap(settled)
      }
    woken
      .flatMap {
        case Some(LeiosEbNotification.AcquiredEbTxs(point))    => settle(Some(point))
        case Some(LeiosEbNotification.AcquiredEb(_, _)) | None => settle(None)
      }
      .foreverM[Unit]

  private def settled[F[_], A](outcome: Outcome[F, Throwable, A])(using
      F: Temporal[F]
  ): F[Option[A]] = outcome match
    case Outcome.Succeeded(fa) => fa.map(Some(_))
    case Outcome.Canceled()    => F.pure(None)
    case Outcome.Errored(e)    => F.raiseError(e)

  /** `voteInCurrentRounds` (`Voting.hs:335-512` at a65b396b): the current round worked on, one
    * after the other: once the node accepted its announcement, not later than `L_hdr` and with no
    * other of its election, its endorser block validated, and once its window opens the votes cast,
    * unless the round is current no longer before. Each wait that the round's end races is looked
    * at again once it is over, as the reference's alternatives prefer the round's end.
    */
  private def voter[F[_], I, U](
      env: LeiosVoterEnv[F, I, U],
      trace: LeiosKernelEvent[I, U] => F[Unit],
      current: SignallingRef[F, Option[CurrentRound]]
  )(using F: Temporal[F], defect: Raise[F, LeiosVotingDefect]): F[Unit] =
    // `awaitCurrent` (`:361-365`)
    val awaitCurrent: F[Option[CurrentRound]] =
      current.discrete.collect { case Some(c @ CurrentRound(_, _, _, None)) => c }.head.compile.last
    // `isCurrent`, `currentNoLonger` (`:367-370`)
    def isCurrent(c: CurrentRound): F[Boolean] = current.get.map(_.map(_.key).contains(c.key))
    def noLonger(c: CurrentRound): F[Unit] =
      current.discrete.filter(x => !x.map(_.key).contains(c.key)).head.compile.drain
    // `conclude` (`:414-417`): written whatever the variable holds by now
    def conclude(c: CurrentRound, voted: Boolean): F[Unit] =
      current.set(Some(c.copy(voted = Some(voted))))
    def notVoted(c: CurrentRound, reason: LeiosNotVotedReason[I, U]): F[Unit] =
      trace(LeiosKernelEvent.NotVoted(c.point, reason)) *> conclude(c, false)
    val onset = (c: CurrentRound) => c.election.view.onsetPicos
    // the age the node accepted the announcement at, once it does
    def awaitAccepted(c: CurrentRound): F[Option[FiniteDuration]] =
      env.announcements.discrete
        .map(_.acceptedAge(c.announcing, onset(c)))
        .unNone
        .head
        .compile
        .last
    // `whetherContinue` (`:450-454`)
    def whetherContinue(c: CurrentRound): F[WhetherContinue] =
      isCurrent(c).map(
        if _ then WhetherContinue.ContinueValidating else WhetherContinue.StopValidating
      )
    // `castVotes` (`:477-508`)
    def castVotes(c: CurrentRound): F[Unit] =
      (env.tipAnnouncement, env.announcements.get).flatMapN { (tip, ann) =>
        if !tip.contains(c.key) then notVoted(c, LeiosNotVotedReason.ChainTipDoesNotAnnounce)
        else if ann.isEquivocated(c.announcing) then notVoted(c, LeiosNotVotedReason.Equivocated)
        else
          // the votes added traced; none added, a `VoteNotAdded` with the first answer (`:504-508`)
          cast(env, c).flatMap { answers =>
            if answers.exists((_, a) => added(a)) then
              answers.traverse_(answered(trace).tupled) *> conclude(c, true)
            else notVoted(c, LeiosNotVotedReason.VoteRejected(answers.head._2))
          }
      }
    // `voteIn` (`:372-406`)
    def voteIn(c: CurrentRound): F[Unit] =
      F.race(noLonger(c), awaitAccepted(c)).flatMap {
        case Left(_) | Right(None) => F.unit
        case Right(Some(age)) =>
          isCurrent(c).ifM(
            env.announcements.get.flatMap(ann =>
              LeiosVoteRounds.announcementCheck(
                age,
                c.election.view.lHdr,
                ann.isEquivocated(c.announcing)
              ) match
                case Some(reason) => notVoted(c, reason)
                case None         => validated(c)
            ),
            F.unit
          )
      }
    // `validate` (`:423-447`), then the window (`:396-406`)
    def validated(c: CurrentRound): F[Unit] =
      F.monotonic.flatMap { start =>
        env.validate(c.point, c.announcing, whetherContinue(c)).flatMap {
          case None | Some(EbClosureVerdict.Stopped) => F.unit
          case Some(EbClosureVerdict.Unreadable(cause)) =>
            notVoted(c, LeiosNotVotedReason.ClosureUnavailable(cause))
          case Some(EbClosureVerdict.Invalid(cause)) =>
            notVoted(c, LeiosNotVotedReason.EbTxsInvalid(cause))
          case Some(EbClosureVerdict.Valid(reapplied, applied)) =>
            F.monotonic.flatMap(end =>
              trace(LeiosKernelEvent.EbValidated(c.point, reapplied, applied, end - start))
            ) *> env.now.flatMap { now =>
              val opensIn = LeiosAnnounceState.picosToNanos(c.election.view.window.fromPicos - now)
              F.race(noLonger(c), F.sleep(opensIn.max(Duration.Zero))).flatMap {
                case Left(_)  => F.unit
                case Right(_) => isCurrent(c).ifM(castVotes(c), F.unit)
              }
            }
        }
      }
    awaitCurrent.flatMap(_.traverse_(voteIn)).foreverM[Unit]

  /** One vote per seat the node's keys hold in the round's election, each signed and added with its
    * election slot, committee and window (`castVotes`' `results`, `Voting.hs:490-503` at a65b396b).
    */
  private def cast[F[_], I, U](env: LeiosVoterEnv[F, I, U], c: CurrentRound)(using
      F: Temporal[F],
      defect: Raise[F, LeiosVotingDefect]
  ): F[NonEmptyVector[(Vote, AddVoteResult)]] =
    val view = c.election.view
    c.election.seats.traverse { (key, seat) =>
      Vote.sign(key.secret, seat, c.announcing) match
        case Left(cause) =>
          defect.raise[LeiosVotingDefect, (Vote, AddVoteResult)](
            LeiosVotingDefect.Signing(seat, cause)
          )
        case Right(vote) =>
          env
            .addVote(AcceptedVote(vote, c.point.slot, view.committee, view.window))
            .map(vote -> _)
    }

  /** Whether the vote state added the vote (`isAdded`, `Voting.hs:510-512` at a65b396b). */
  private def added(answer: AddVoteResult): Boolean = answer match
    case AddVoteResult.Added(_, _) => true
    case AddVoteResult.NoCommittee | AddVoteResult.Invalid(_) | AddVoteResult.AlreadyKnown |
        AddVoteResult.NotVotable | AddVoteResult.ArrivedTooLate | AddVoteResult.NotAnnounced =>
      false

  /** What is traced of one seat's vote the vote state added: voted and acquired, and certified when
    * it brought the certificate (`TraceLeiosVoted`, `Voting.hs:405` at a65b396b); a vote not added
    * is not traced on its own (`:504-508`).
    */
  private def answered[F[_], I, U](trace: LeiosKernelEvent[I, U] => F[Unit])(
      vote: Vote,
      answer: AddVoteResult
  )(using F: Temporal[F]): F[Unit] = answer match
    case AddVoteResult.Added(tally, certificate) =>
      trace(LeiosKernelEvent.Voted(vote, tally.weight)) *>
        trace(LeiosKernelEvent.VoteAcquired(vote, tally)) *>
        certificate.traverse_(_ => trace(LeiosKernelEvent.Certified(vote.announcingRbHash)))
    case AddVoteResult.NoCommittee | AddVoteResult.Invalid(_) | AddVoteResult.AlreadyKnown |
        AddVoteResult.NotVotable | AddVoteResult.ArrivedTooLate | AddVoteResult.NotAnnounced =>
      F.unit
