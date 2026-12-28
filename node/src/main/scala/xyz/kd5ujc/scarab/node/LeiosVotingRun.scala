// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.data.NonEmptyVector
import cats.effect.{Outcome, Ref, Resource, Sync, Temporal}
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
  Election,
  LeiosAcquisition,
  LeiosAnnounceState,
  LeiosNotVotedReason,
  LeiosVoteRounds,
  LeiosVotingDefect,
  OnTxValidated,
  TipCommittee,
  ValidationInfo,
  VoteRound,
  VoteTally,
  VoterElection,
  ValidationOutcome,
  VotingKey,
  WhetherContinue
}
import xyz.kd5ujc.scarab.crypto.bls.{BlsError, RbHash, SeatId, Vote}
import xyz.kd5ujc.scarab.node.forge.KeyFiles
import xyz.kd5ujc.scarab.protocol.EbPoint
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** What the voting thread traces (`TraceLeiosVoting`, ouroboros-consensus a65b396b
  * `Ouroboros/Consensus/Leios/Voting.hs:152-166`, and the lines Scarab keeps beside it), `E` the
  * ledger's verdict on an endorser block not to vote for ([[LeiosNotVotedReason.EbInvalid]]).
  */
enum LeiosKernelEvent[+E]:
  /** The node holds no voting key, so it never votes (the node kernel starts no voter without keys,
    * ouroboros-consensus a65b396b
    * `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel.hs:842-845`).
    */
  case VotingDisabled

  /** A vote round kept for an endorser block whose closure the node acquired, its election seated
    * (`EbTxsAcquired`, ouroboros-consensus a65b396b `Ouroboros/Consensus/Leios/Voting.hs:274-285`,
    * which traces nothing; the line `TraceLeiosVoteScheduled` of rc-2026w47): the time until its
    * window opens and until it shuts, either past when negative.
    */
  case VoteScheduled(point: EbPoint, voteIn: FiniteDuration, deadlineIn: FiniteDuration)

  /** The node started validating the endorser block of its current vote round
    * (`TraceLeiosEbValidating`, ouroboros-consensus a65b396b
    * `Ouroboros/Consensus/Leios/Voting.hs:154-156, 425`).
    */
  case EbValidating(point: EbPoint)

  /** A transaction of the endorser block the node validates validated, in full or reapplied
    * (`TraceLeiosEbTxValidated`, ouroboros-consensus ee9649b0
    * `Ouroboros/Consensus/Leios/Voting.hs:163-165, 485`).
    */
  case EbTxValidated(point: EbPoint, info: ValidationInfo)

  /** The node applied the transactions of an endorser block, and may vote for it: the transactions
    * reapplied and those validated in full, and how long it took (`TraceLeiosEbValidated`,
    * ouroboros-consensus a65b396b `Ouroboros/Consensus/Leios/Voting.hs:157-159, 395`).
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

  /** A vote of ours decided on, traced before the vote state is asked to add it (`TraceLeiosVoted`,
    * ouroboros-consensus e77b540d `Ouroboros/Consensus/Leios/Voting.hs:166-167, 397-398`): one not
    * added is then also [[NotVoted]] with `VoteNotAdded`.
    */
  case Voted(point: EbPoint, vote: Vote)

  /** A vote counted, with the tally after it (`TraceLeiosVoteAcquired`, `LeiosVoting.hs:398-404` at
    * 2416493b).
    */
  case VoteAcquired(vote: Vote, tally: VoteTally)

  /** The tally of the announcing block reached the quorum (`TraceLeiosCertified`,
    * `LeiosVoting.hs:409-411` at 2416493b).
    */
  case Certified(rbHash: RbHash)

  /** One sample of the adaptive-endorsement controller (`TraceLeiosAdaptiveEb`, ouroboros-consensus
    * d6856cd1 `Ouroboros/Consensus/Leios/AdaptiveEndorsements.hs:93-102`; cardano-node 2d43d1c5
    * `cardano-node/src/Cardano/Node/Tracing/Tracers/LeiosKernel.hs:188-195`,
    * [[LeiosAdaptiveEndorsements]]).
    */
  case AdaptiveEb(sample: LeiosAdaptiveEndorsements.Sample)

  /** The node did not vote for the endorser block, and why (`TraceLeiosNotVoted`,
    * ouroboros-consensus ee9649b0 `Ouroboros/Consensus/Leios/Voting.hs:168, 517-520`). With
    * [[LeiosNotVotedReason.VoteNotAdded]] it is one seat's vote that was refused, after its
    * [[Voted]]: another seat's vote for the same block may have been added.
    */
  case NotVoted(point: EbPoint, reason: LeiosNotVotedReason[E])

  /** The node did not vote for the endorser block: its election's vote window had opened when the
    * node started, `started` ([[LeiosVotingRun.Votable]], an approved Deviation, #1970). Said once
    * the window is open, where the reference casts its votes, in place of them, and only while the
    * round is still current, as the voter concludes it; `now` is the clock's reading then. Both are
    * picoseconds since the Unix epoch, as the voter's clock reads ([[LeiosVoterEnv.now]]): a
    * `started` later than `now` is a start read on a clock that was ahead.
    */
  case WindowOpenAtStart(point: EbPoint, started: BigInt, now: BigInt)

/** What the node's voter reads and does (`VotingEnv`, ouroboros-consensus a65b396b
  * `Ouroboros/Consensus/Leios/Voting.hs:137-150`): the wall clock, in picoseconds since the Unix
  * epoch (`systemTimeCurrent`); the election of a slot as the immutable tip forecasts it
  * (`forecastElectionView`, `:531-546`), none where it has no Leios view of it; the endorser block
  * the tip of the selection announces, with the tip's hash (`tipAnnouncement`, `:580-594`), and
  * each change of that tip; the announcements the node accepted (`AnnounceState`); the closure
  * check of an endorser block on the ledger state of the block that announced it, telling
  * `onTxValidated` of each transaction that validated and going on only if told so, none where the
  * selection is no longer at that block (`attemptToVote`, `withForkerOnCurrent`,
  * ouroboros-consensus ee9649b0 `Voting.hs:437-463, 499-511`), a valid one with how long the check
  * took from after the block was read; and the vote state's `addVote` (`:490-503`).
  */
trait LeiosVoterEnv[F[_], E]:
  def now: F[BigInt]
  def election(slot: Word64): F[Option[VoterElection]]
  def tipAnnouncement: F[Option[(EbPoint, RbHash)]]
  def tipChanges: Stream[F, Unit]
  def announcements: Signal[F, LeiosAnnounceState]
  def validate(
      point: EbPoint,
      announcing: RbHash,
      onTxValidated: OnTxValidated[F]
  ): F[ValidationOutcome[E]]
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

  /** A vote round whose election's vote window opened after the node started ([[StartFloor]]), the
    * only rounds the node signs votes in (an approved Deviation, #1970): a process started again
    * within a window it had voted in does not vote there again, whatever the age of the
    * announcement it accepts again, since nothing the node persists says whether it voted. The
    * reference's voter starts with the slot floor 0 and votes in a window already open
    * (ouroboros-consensus ee9649b0 `Leios/Voting.hs:253-254, 465-478`); after a restart it is held
    * back only by the announcement's age, which is then past L_hdr (`AnnouncedLate`, `:418-426`;
    * the window opens 3 L_hdr after the onset, `LeiosNotify/Client/State.hs:536-546`). Made only by
    * [[Votable.of]]; a vote is signed only over its round's announcing block ([[signed]]).
    */
  final class Votable private (val round: CurrentRound)

  object Votable:
    /** `round`, if its window opened after `started`. */
    def of(started: StartFloor, round: CurrentRound): Option[Votable] =
      Option.when(started.precedes(round.election.window.fromPicos))(new Votable(round))

  /** What a node that votes runs the thread with: its voting keys, and its subscription to the
    * node's acquisitions (`votingSubscribeAcquiredEbTxs`, a body acquired arming nothing). Only an
    * acquisition opens a round, and none is emitted twice, so the subscription is made before
    * anything can be acquired and handed to the thread, which may start later.
    */
  final case class Voting[F[_]](
      keys: NonEmptyVector[VotingKey],
      acquired: Queue[F, LeiosAcquisition]
  )

  /** The thread's copies of the voting keys ([[ownKeys]]): none for a node that has no voting key,
    * and why a key could not be copied.
    */
  type OwnKeys = Either[BlsError, Option[NonEmptyVector[VotingKey]]]

  /** Copies of `keys` for the voting thread, whose keys are those of the node's start whatever the
    * forger's owner does with its own; erased when the scope ends, by an error and a cancellation
    * too. When one key cannot be copied, the copies made before it are erased at once.
    *
    * This is a gap: the reference seats each new round with the keys its forging threads hold by
    * then, none once forging is disabled (`keepVoteRounds`, ouroboros-consensus ee9649b0
    * `Ouroboros/Consensus/Leios/Voting.hs:275-287`, and `blockForgingController`,
    * `NodeKernel.hs:833-844, 1023-1027`), and its thread waits for the first keys
    * (`Voting.hs:223-225`).
    */
  def ownKeys[F[_]: Sync](keys: Vector[VotingKey]): Resource[F, OwnKeys] =
    ownKeysWith(keys)(_.duplicate)

  /** [[ownKeys]] with each key copied by `copy`, a seam for the suites. */
  private[node] def ownKeysWith[F[_]](keys: Vector[VotingKey])(
      copy: VotingKey => Either[BlsError, VotingKey]
  )(using F: Sync[F]): Resource[F, OwnKeys] =
    Resource
      .make(
        F.delay(KeyFiles.madeInTurn(keys, (made: VotingKey) => made.forget())(copy))
      )(copies => F.delay(copies.foreach(_.foreach(_.forget()))))
      .map(_.map(NonEmptyVector.fromVector))

  /** `runLeiosVoting` with the node's `voting`: none traces [[LeiosKernelEvent.VotingDisabled]] and
    * ends, as the node kernel starts no voting thread without keys (`NodeKernel.hs:842-845` at
    * a65b396b). Otherwise the keeper and the voter run for as long as the thread does; a defect of
    * the vote raises `defect`, which ends the thread.
    *
    * The keeper ([[keeper]]) waits for an acquired closure on its subscription, or for a wake on a
    * queue from anything that may change which round is current or end one (the tip, the voter's
    * conclusion, a round's window); it takes the acquisitions from the subscription itself, so that
    * every one published is seen before the current round changes, as the reference's transaction
    * reads the subscription. Each round's closing timer is a fiber of the thread's own supervisor,
    * which marks the round closed before it wakes the keeper, so that a closed round is ended
    * before it can become current, as the reference's keeper tries `windowEnded` before
    * `currentRoundChanged`. The voter ([[voter]]) works on the current round, and signs votes only
    * in an election whose window opened after `started`, the node's start, the value the forger
    * takes too ([[Votable]]).
    */
  def run[F[_], E](
      env: LeiosVoterEnv[F, E],
      voting: Option[Voting[F]],
      trace: LeiosKernelEvent[E] => F[Unit],
      started: StartFloor
  )(using F: Temporal[F], defect: Raise[F, LeiosVotingDefect]): F[Unit] =
    voting match
      case None => trace(LeiosKernelEvent.VotingDisabled)
      case Some(Voting(keys, acquired)) =>
        (
          Supervisor[F],
          Resource.eval(Queue.unbounded[F, Unit]),
          Resource.eval(SignallingRef[F, Option[CurrentRound]](None)),
          Resource.eval(Ref.of[F, LeiosVoteRounds](LeiosVoteRounds.empty))
        ).tupled.use { (timers, wakes, current, rounds) =>
          // the tip and the voter's conclusions wake the keeper, as their variables retry its
          // transaction
          val tips: F[Unit] = env.tipChanges.evalMap(_ => wakes.offer(())).compile.drain
          val concluded: F[Unit] =
            current.discrete
              .filter(_.exists(_.voted.isDefined))
              .evalMap(_ => wakes.offer(()))
              .compile
              .drain
          val keeping = keeper(env, keys.toVector, trace, acquired, timers, wakes, current, rounds)
          val deciding = voter(env, trace, current, started)
          // every loop is joined here, and none ends but by the thread's end or a defect
          F.both(tips, F.both(concluded, F.both(keeping, deciding))).void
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
  private def keeper[F[_], E](
      env: LeiosVoterEnv[F, E],
      keys: Vector[VotingKey],
      trace: LeiosKernelEvent[E] => F[Unit],
      acquired: Queue[F, LeiosAcquisition],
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
                val closesIn = LeiosAnnounceState.picosToNanos(election.endsPicos - now)
                val closed = closesIn <= Duration.Zero
                trace(
                  LeiosKernelEvent.VoteScheduled(
                    point,
                    LeiosAnnounceState.picosToNanos(election.window.fromPicos - now),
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
    // the closure acquired next, if the subscription holds one (`acquired`, `:262`), a body
    // passed over
    val nextAcquired: F[Option[EbPoint]] =
      F.tailRecM(()) { _ =>
        acquired.tryTake.map {
          case None                                  => Right(None)
          case Some(LeiosAcquisition.EbTxs(point))   => Right(Some(point))
          case Some(LeiosAcquisition.Eb(_, _, _, _)) => Left(())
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
    // what woke the keeper: an acquisition, or a wake; an acquisition the losing take got before it
    // was cancelled is kept, not lost
    val woken: F[Option[LeiosAcquisition]] =
      F.racePair(acquired.take, wakes.take).flatMap {
        case Left((won, other)) => other.cancel *> settled(won)
        case Right((other, _))  => other.cancel *> other.join.flatMap(settled)
      }
    woken
      .flatMap {
        case Some(LeiosAcquisition.EbTxs(point))          => settle(Some(point))
        case Some(LeiosAcquisition.Eb(_, _, _, _)) | None => settle(None)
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
    * at again once it is over, as the reference's alternatives prefer the round's end. The votes
    * are cast as ouroboros-consensus e77b540d casts them (`attemptToVote`, `castVote`,
    * `Voting.hs:389-406, 471-482`), and the block validated as ee9649b0 validates it
    * (`attemptToVote`, `onTxValidated`, `Voting.hs:432-463, 483-487`).
    */
  private def voter[F[_], E](
      env: LeiosVoterEnv[F, E],
      trace: LeiosKernelEvent[E] => F[Unit],
      current: SignallingRef[F, Option[CurrentRound]],
      started: StartFloor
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
    // the round concluded as `voted` says only while it is still the current round and no
    // conclusion was written for it: whether it was
    def claimed(c: CurrentRound, voted: Boolean): F[Boolean] =
      current.modify {
        case Some(now) if now.key == c.key && now.voted.isEmpty =>
          (Some(now.copy(voted = Some(voted))), true)
        case other => (other, false)
      }
    def notVoted(c: CurrentRound, reason: LeiosNotVotedReason[E]): F[Unit] =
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
    // `onTxValidated` (ouroboros-consensus ee9649b0 `Voting.hs:483-487`): the transaction traced,
    // whether or not the round is still current
    def onTxValidated(c: CurrentRound): OnTxValidated[F] = info =>
      trace(LeiosKernelEvent.EbTxValidated(c.point, info)) *>
        isCurrent(c).map(
          if _ then WhetherContinue.ContinueValidating else WhetherContinue.StopValidating
        )
    // once the window opened (ouroboros-consensus e77b540d `Voting.hs:471-482`): a last look for an
    // equivocation; then, in a window that opened after the node started (#1970, otherwise the
    // round is concluded without a vote, and that said once, while it is still current), the votes
    // of every seat decided on while the round is still current, which concludes it, so the keeper
    // raises the floor past its slot whatever the vote state answers; no longer current, nothing is
    // traced, and the round's end says why (`endedReason`). Each vote is then traced and added
    // (`castVote`, `:397-406`).
    def castVotes(c: CurrentRound): F[Unit] =
      env.announcements.get.flatMap { ann =>
        if ann.isEquivocated(c.announcing) then notVoted(c, LeiosNotVotedReason.Equivocated)
        else
          Votable
            .of(started, c)
            .fold(
              claimed(c, false).ifM(
                env.now.flatMap(now =>
                  trace(LeiosKernelEvent.WindowOpenAtStart(c.point, started.picos, now))
                ),
                F.unit
              )
            )(votable =>
              claimed(c, true).ifM(
                c.election.seats.traverse_((key, seat) =>
                  signed(votable, key, seat).flatMap(castVote(env, trace, c, _))
                ),
                F.unit
              )
            )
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
                c.election.lHdr,
                ann.isEquivocated(c.announcing)
              ) match
                case Some(reason) => notVoted(c, reason)
                case None         => validated(c)
            ),
            F.unit
          )
      }
    // the endorser block validated, timed by itself, then the window (ouroboros-consensus ee9649b0
    // `Voting.hs:432-469`)
    def validated(c: CurrentRound): F[Unit] =
      trace(LeiosKernelEvent.EbValidating(c.point)) *>
        env.validate(c.point, c.announcing, onTxValidated(c)).flatMap {
          case ValidationOutcome.NoLongerCurrent  => F.unit
          case ValidationOutcome.NotValid(reason) => notVoted(c, reason)
          case ValidationOutcome.Valid(reapplied, applied, took) =>
            trace(LeiosKernelEvent.EbValidated(c.point, reapplied, applied, took)) *>
              env.now.flatMap { now =>
                val opensIn = LeiosAnnounceState.picosToNanos(c.election.window.fromPicos - now)
                F.race(noLonger(c), F.sleep(opensIn.max(Duration.Zero))).flatMap {
                  case Left(_)  => F.unit
                  case Right(_) => isCurrent(c).ifM(castVotes(c), F.unit)
                }
              }
        }
    awaitCurrent.flatMap(_.traverse_(voteIn)).foreverM[Unit]

  /** The vote of one seat the node's keys hold in the round's election, signed over the hash of the
    * block that announced it (`votes`, ouroboros-consensus e77b540d `Voting.hs:477-478`), a round
    * whose window opened after the node started ([[Votable]]). The reference decides on the list
    * while the round is current and signs each vote as it is cast, the list being lazy; so the
    * round is claimed first and each vote signed just before its `castVote`. A key that cannot sign
    * is a defect of this node.
    */
  private def signed[F[_]](v: Votable, key: VotingKey, seat: SeatId)(using
      F: Temporal[F],
      defect: Raise[F, LeiosVotingDefect]
  ): F[Vote] =
    Vote.sign(key.secret, seat, v.round.announcing) match
      case Left(cause) =>
        defect.raise[LeiosVotingDefect, Vote](LeiosVotingDefect.Signing(seat, cause))
      case Right(vote) => F.pure(vote)

  /** `castVote` (ouroboros-consensus e77b540d `Voting.hs:397-406`): the vote traced, then added
    * with its election slot, committee and window (`acceptVote`, `:668-677`); added, it is
    * acquired, and certified when it brought the certificate; not added,
    * [[LeiosNotVotedReason.VoteNotAdded]] with the vote state's answer.
    */
  private def castVote[F[_], E](
      env: LeiosVoterEnv[F, E],
      trace: LeiosKernelEvent[E] => F[Unit],
      c: CurrentRound,
      vote: Vote
  )(using F: Temporal[F]): F[Unit] =
    trace(LeiosKernelEvent.Voted(c.point, vote)) *>
      env
        .addVote(AcceptedVote(vote, c.point.slot, c.election.view.committee, c.election.window))
        .flatMap {
          case AddVoteResult.Added(tally, certificate) =>
            trace(LeiosKernelEvent.VoteAcquired(vote, tally)) *>
              certificate.traverse_(_ => trace(LeiosKernelEvent.Certified(vote.announcingRbHash)))
          case answer @ (AddVoteResult.NoCommittee | AddVoteResult.Invalid(_) |
              AddVoteResult.AlreadyKnown | AddVoteResult.NotVotable | AddVoteResult.ArrivedTooLate |
              AddVoteResult.NotAnnounced) =>
            trace(LeiosKernelEvent.NotVoted(c.point, LeiosNotVotedReason.VoteNotAdded(answer)))
        }
