// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{Async, Clock}
import cats.mtl.Raise
import cats.syntax.all.*
import java.time.{Duration as JDuration, Instant}
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.{HeaderRules, VolatileChain}
import xyz.kd5ujc.scarab.consensus.leios.{
  AcceptedVote,
  EbClosureVerdict,
  LeiosVoteTiming,
  LeiosVoting,
  LeiosVotingDefect,
  LeiosVotingEnv,
  SelectionView,
  TipCommittee,
  VoteElection,
  VoteWindow,
  VoterElection,
  WhetherContinue
}
import xyz.kd5ujc.scarab.consensus.state.{MirrorState, MirrorStep}
import xyz.kd5ujc.scarab.crypto.bls.RbHash
import xyz.kd5ujc.scarab.consensus.leios.AddVoteResult
import xyz.kd5ujc.scarab.ledger.{HeaderError, StorageError}
import xyz.kd5ujc.scarab.ledger.era.rules.LeiosClosureDefect
import xyz.kd5ujc.scarab.ledger.rules.{EraLedger, TickFailure}
import xyz.kd5ujc.scarab.ledger.rules.contramap
import xyz.kd5ujc.scarab.ledger.state.{Dijkstra, NewEpochState, SlotNo}
import xyz.kd5ujc.scarab.node.mempool.{DijkstraPoolEnv, MempoolEnv, Rejection}
import xyz.kd5ujc.scarab.node.read.TxClock
import xyz.kd5ujc.scarab.node.read.ChainRead.given
import xyz.kd5ujc.scarab.protocol.{EbHash, Era, LeiosTxHash, LeiosWireError}
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word32, Word64}
import xyz.kd5ujc.scarab.storage.UtxoReadView

/** A failure of the node's voting, never a verdict on an endorser block or a vote: each ends the
  * voting thread and stops the node, as an exception does the reference's, which the node kernel
  * forks linked to the node (`forkLinkedThread`, `NodeKernel.hs:661-671` at ouroboros-consensus
  * 2416493b).
  */
enum LeiosVotingFault:
  /** Signing a vote failed ([[LeiosVotingDefect]]). */
  case Vote(cause: LeiosVotingDefect)

  /** The vote state reached no answer on a vote of ours ([[LeiosVotesDefect]]). */
  case Votes(cause: LeiosVotesDefect)

  /** The election of the slot could not be read of the immutable tip ([[LeiosVoteElections]]). */
  case Election(slot: Word64, cause: LeiosVoteElections.Defect)

  /** The onset of the election slot could not be read of the immutable tip's era history. */
  case Onset(slot: Word64, cause: HeaderError)

  /** The announcing block's state could not be ticked to the endorser block's slot. */
  case Tick(slot: BigInt, cause: TickFailure)

  /** A Leios period of the selection's parameters is not the `Milliseconds32` it is. */
  case Timing(cause: LeiosWireError)

  /** The store of the closure or of the stored outputs failed. */
  case Storage(cause: StorageError)

  def message: String = this match
    case Vote(cause)           => s"Leios voting: $cause"
    case Votes(cause)          => s"Leios vote state: $cause"
    case Election(slot, cause) => s"Leios voting: the election of slot ${slot.toBigInt}: $cause"
    case Onset(slot, cause) =>
      s"Leios voting: the onset of election slot ${slot.toBigInt}: ${cause.message}"
    case Tick(slot, cause) =>
      s"Leios voting: cannot tick the announcing state to slot $slot: $cause"
    case Timing(cause)  => s"Leios vote timing: $cause"
    case Storage(cause) => s"Leios voting: ${cause.message}"

  /** How the node stops on it. */
  def fatal: Fatal = this match
    case Storage(cause) => Fatal.Storage(cause)
    case other          => Fatal.LeiosVoting(other)

/** The selection a closure is checked against: the selected chain's state at its tip, whose ledger
  * is Dijkstra's (`nes`), the only era a block announces an endorser block in.
  */
final case class VotingTip(state: MirrorState, nes: NewEpochState[Dijkstra])

/** The node's Leios voter: [[LeiosVotingRun]] 's capabilities over the node's selection, its
  * endorser-block store, its stored outputs, its mempool's environment and its vote state.
  */
object LeiosVoter:
  type Env[F[_]] = LeiosVotingEnv[F, VotingTip, Rejection | EbRefusal, LeiosClosureDefect]

  /** The time since the system start `systemStart` reads, by `Clock[F]`. */
  def sinceStart[F[_]: Clock: cats.Monad](systemStart: F[Instant]): F[FiniteDuration] =
    (systemStart, Clock[F].realTimeInstant).mapN((start, now) =>
      JDuration.between(start, now).toNanos.nanos
    )

  /** The view of the selected chain `chain` reads (the forker at the volatile tip,
    * `LeiosVoting.hs:324-341` at 2416493b): its tip's chain-dependent state and hash and its ledger
    * state; none where the tip's ledger is not Dijkstra's, whose tip announces no endorser block
    * (`tipAnnouncerFor` on a chain-dependent state with no announcement).
    */
  def selection[F[_]: Async](
      chain: F[VolatileChain[MirrorState]]
  ): F[Option[SelectionView[VotingTip]]] =
    chain.map { c =>
      val state = c.state
      dijkstraOf(state).map(nes =>
        SelectionView(
          state.protocol.dep,
          c.tipRef.flatMap(b => RbHash.fromBytes(b.hash)),
          VotingTip(state, nes)
        )
      )
    }

  /** The election of `slot` as the immutable tip `immutable` forecasts it, its committee seated by
    * `elections` (`seatedElection`, ouroboros-consensus a65b396b
    * `Ouroboros/Consensus/Leios/Voting.hs:548-560`; `forecastElectionView`, `:531-546`): none past
    * the forecast's range, in an era without Leios, or where the era history does not place the
    * slot; else its committee and its vote window from the slot's onset (`mkElection`, `:563-578`).
    * A defect of the node's own reading either stops the voting.
    */
  def election[F[_]: Async](
      immutable: F[LeiosImmutableTip],
      elections: (LeiosImmutableTip, Word64) => F[LeiosVoteElections.Read]
  )(slot: Word64)(using fault: Raise[F, LeiosVotingFault]): F[Option[VoterElection]] =
    immutable.flatMap(imm =>
      elections(imm, slot).flatMap {
        case Left(defect) =>
          fault.raise[LeiosVotingFault, Option[VoterElection]](
            LeiosVotingFault.Election(slot, defect)
          )
        case Right(VoteElection.WithoutLeios | VoteElection.OutsideHorizon) =>
          Async[F].pure(None)
        case Right(VoteElection.Leios(committee, periods)) =>
          imm.slotOnset(slot) match
            case HeaderRules.TimeForecast.Known(onsetPicos) =>
              Async[F].pure(Some(VoterElection(committee, VoteWindow.of(periods, onsetPicos))))
            case HeaderRules.TimeForecast.Unknown(_) => Async[F].pure(None)
            case HeaderRules.TimeForecast.Invalid(error) =>
              fault.raise[LeiosVotingFault, Option[VoterElection]](
                LeiosVotingFault.Onset(slot, error)
              )
      }
    )

  /** `getLeiosVoteTiming` of the selection's ledger state (`Shelley/Ledger/Ledger.hs:975`,
    * `LeiosDemoTypes.hs:1512-1513, 2815-2826`, ouroboros-consensus 2416493b): the Dijkstra
    * parameters' periods, the default in every other era.
    */
  def timing[F[_]: Async](chain: F[VolatileChain[MirrorState]])(using
      Raise[F, LeiosVotingFault]
  ): F[LeiosVoteTiming] =
    chain.flatMap(c =>
      dijkstraOf(c.state) match
        case None => Async[F].pure(LeiosVoteTiming.default)
        case Some(nes) =>
          val pp = EraLedger.curPParams(nes.es.ls.utxo.gov)
          (Word32.from(pp.leiosAnnouncementPeriodLength), Word32.from(pp.leiosVotePeriodLength))
            .mapN((announcement, vote) => LeiosVoteTiming.of(announcement.toLong, vote.toLong))
            .fold(e => Raise[F, LeiosVotingFault].raise(LeiosVotingFault.Timing(e)), Async[F].pure)
    )

  /** The closure check of the endorser block at `point` on the tip `tip` (`validateEbClosure`,
    * [[LeiosClosureCheck]]): the tip's state ticked to the block's slot, then the closure from
    * `lookup` applied to it at that slot, reapplying what `cache` holds validated, with the
    * mempool's environment and the clock of a transaction of that slot on the tip's state, asking
    * `whetherContinue` before each transaction. The witness signatures of the transactions applied
    * in full are verified in parallel by `witnesses` first, which then hands the verdicts to the
    * rules as their verifier ([[VerificationCache.warmWitnesses]]).
    */
  def validateClosure[F[_]: Async](
      references: EbHash => F[Option[Bytes]],
      lookup: EbHash => F[Option[Vector[(LeiosTxHash, Bytes)]]],
      utxoStore: Option[UtxoReadView[F]],
      cache: LeiosTxCache[F],
      witnesses: VerificationCache,
      poolEnv: F[MempoolEnv],
      txClock: TxClock[MirrorState]
  )(
      point: xyz.kd5ujc.scarab.protocol.EbPoint,
      tip: VotingTip,
      whetherContinue: F[WhetherContinue]
  )(using
      fault: Raise[F, LeiosVotingFault]
  ): F[EbClosureVerdict[Rejection | EbRefusal, LeiosClosureDefect]] =
    val slot = point.slot.toBigInt
    given Raise[F, StorageError] = fault.contramap(LeiosVotingFault.Storage(_))
    for
      env <- poolEnv
      at <- SlotNo
        .fromBigInt(slot)
        .leftMap(v => TickFailure.Vocab(v))
        .flatMap(LeiosClosureCheck.ticked(env.rules, tip.nes, _))
        .fold(e => fault.raise(LeiosVotingFault.Tick(slot, e)), Async[F].pure)
      verdict <- LeiosClosureCheck.validateEbClosure(
        references,
        lookup,
        utxoStore,
        cache,
        witnesses.warmWitnesses[F],
        point,
        at,
        DijkstraPoolEnv
          .of(env, slot)
          .copy(clock = txClock.at(tip.state, Era.Dijkstra, slot), verdicts = witnesses),
        whetherContinue
      )
    yield verdict

  /** The block that announced the endorser block at `point` if it is the tip of the selected chain
    * `chain` (`announcedBy`, ouroboros-consensus a65b396b `Ouroboros/Consensus/Leios/Voting.hs:
    * 519-527`): its tip's chain-dependent state and hash alone, as [[selection]] reads them.
    */
  def announcedBy[F[_]: Async](
      chain: F[VolatileChain[MirrorState]]
  )(point: xyz.kd5ujc.scarab.protocol.EbPoint): F[Option[RbHash]] =
    chain.map(c =>
      LeiosVoting.tipAnnouncerFor(
        c.state.protocol.dep,
        c.tipRef.flatMap(b => RbHash.fromBytes(b.hash)),
        point
      )
    )

  /** The voter's capabilities: the clock since `systemStart`, the [[selection]], the [[election]]
    * of a slot as the immutable tip `immutable` forecasts it, the tip's announcement
    * ([[announcedBy]]), the closure check `validate`, and the vote state `votes`, which adds the
    * node's own vote as it adds a peer's (`addVote`, ouroboros-consensus a65b396b
    * `Ouroboros/Consensus/Leios/VoteState.hs:225-279`, from `castVotes`,
    * `Ouroboros/Consensus/Leios/Voting.hs:490-503`): the clock read, a wait for its window, then
    * judged against its election's committee, whether the node `announced` its announcement
    * (`hasAnnouncement`), and once counted relayed by its subscribers, the LeiosNotify servers. A
    * valid closure is traced with what was reapplied and applied and how long the check took, by
    * the monotonic clock from before it began (`TraceLeiosEbValidated`, `LeiosVoting.hs:353-372` at
    * ouroboros-consensus 2416493b).
    */
  def env[F[_]: Async](
      systemStart: F[Instant],
      chain: F[VolatileChain[MirrorState]],
      immutable: F[LeiosImmutableTip],
      elections: (LeiosImmutableTip, Word64) => F[LeiosVoteElections.Read],
      announced: (Word64, RbHash) => F[Boolean],
      validate: (xyz.kd5ujc.scarab.protocol.EbPoint, VotingTip, F[WhetherContinue]) => F[
        EbClosureVerdict[Rejection | EbRefusal, LeiosClosureDefect]
      ],
      votes: LeiosVotes[F],
      trace: LeiosKernelEvent[Rejection | EbRefusal, LeiosClosureDefect] => F[Unit]
  )(using fault: Raise[F, LeiosVotingFault]): Env[F] =
    new LeiosVotingEnv[F, VotingTip, Rejection | EbRefusal, LeiosClosureDefect]:
      def now: F[FiniteDuration] = sinceStart[F](systemStart)
      def selection: F[Option[SelectionView[VotingTip]]] = LeiosVoter.selection(chain)
      def election(slot: Word64): F[Option[VoterElection]] =
        LeiosVoter.election(immutable, elections)(slot)
      def announcedBy(point: xyz.kd5ujc.scarab.protocol.EbPoint): F[Option[RbHash]] =
        LeiosVoter.announcedBy(chain)(point)
      def validateClosure(
          point: xyz.kd5ujc.scarab.protocol.EbPoint,
          ledger: VotingTip,
          whetherContinue: F[WhetherContinue]
      ): F[EbClosureVerdict[Rejection | EbRefusal, LeiosClosureDefect]] =
        Clock[F].monotonic.flatMap(start =>
          validate(point, ledger, whetherContinue).flatTap {
            case EbClosureVerdict.Valid(reapplied, applied) =>
              Clock[F].monotonic.flatMap(end =>
                trace(LeiosKernelEvent.EbValidated(point, reapplied, applied, end - start))
              )
            case EbClosureVerdict.Invalid(_) | EbClosureVerdict.Unreadable(_) |
                EbClosureVerdict.Stopped =>
              Async[F].unit
          }
        )
      def addVote(vote: AcceptedVote[TipCommittee]): F[AddVoteResult] =
        Clock[F].realTimeInstant.flatMap(received =>
          LeiosNotifyHandling.awaitWindow(vote.window, received) *>
            votes.accepted(
              vote,
              LeiosVotes.Verified.unread(vote.vote),
              LeiosNotifyHandling.picos(received),
              announced(vote.slot, vote.vote.announcingRbHash)
            )(using fault.contramap(LeiosVotingFault.Votes(_)))
        )

  /** The Dijkstra ledger state of `state`, none in another era. */
  private def dijkstraOf(state: MirrorState): Option[NewEpochState[Dijkstra]] =
    MirrorStep.nesOf(state).flatMap(MirrorDijkstra.inDijkstra)
