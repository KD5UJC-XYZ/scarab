// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.Monad
import cats.data.{EitherT, OptionT}
import cats.effect.{Async, Clock}
import cats.mtl.Raise
import cats.syntax.all.*
import fs2.Stream
import fs2.concurrent.Signal
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.{HeaderRules, VolatileChain}
import xyz.kd5ujc.scarab.consensus.leios.{
  AcceptedVote,
  EbClosureVerdict,
  LeiosAnnounceState,
  LeiosCertification,
  LeiosNotVotedReason,
  LeiosVotingDefect,
  TipCommittee,
  ValidationOutcome,
  VoteElection,
  VoterElection,
  WhetherContinue
}
import xyz.kd5ujc.scarab.consensus.state.{MirrorState, MirrorStep}
import xyz.kd5ujc.scarab.crypto.bls.RbHash
import xyz.kd5ujc.scarab.consensus.leios.AddVoteResult
import xyz.kd5ujc.scarab.ledger.{HeaderError, StorageError}
import xyz.kd5ujc.scarab.ledger.era.rules.LeiosClosureDefect
import xyz.kd5ujc.scarab.ledger.rules.contramap
import xyz.kd5ujc.scarab.ledger.state.{Dijkstra, NewEpochState}
import xyz.kd5ujc.scarab.node.mempool.{DijkstraPoolEnv, DijkstraState, MempoolEnv, Rejection}
import xyz.kd5ujc.scarab.node.read.TxClock
import xyz.kd5ujc.scarab.node.read.ChainRead.given
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint, Era, LeiosTxHash}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.storage.UtxoReadView
import scala.concurrent.duration.FiniteDuration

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

  /** The store of the closure or of the stored outputs failed. */
  case Storage(cause: StorageError)

  def message: String = this match
    case Vote(cause)           => s"Leios voting: $cause"
    case Votes(cause)          => s"Leios vote state: $cause"
    case Election(slot, cause) => s"Leios voting: the election of slot ${slot.toBigInt}: $cause"
    case Onset(slot, cause) =>
      s"Leios voting: the onset of election slot ${slot.toBigInt}: ${cause.message}"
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
  /** The node's verdict on an endorser block not to vote for (`ValidateEndorserBlockError`,
    * ouroboros-consensus a65b396b `Ouroboros/Consensus/Block/SupportsLeios.hs:112-117`): a
    * transaction the ledger refuses, a closure the re-builder refuses, or one that cannot be read.
    */
  type Invalid = Rejection | EbRefusal | LeiosClosureDefect

  type Env[F[_]] = LeiosVoterEnv[F, Invalid]

  /** `validate` 's outcome (ouroboros-consensus d6856cd1 `Ouroboros/Consensus/Leios/Voting.hs:
    * 444-447`) of the closure check's verdict, the check having taken `took`: stopped as asked
    * `NoLongerCurrent` (`:445`), a refusal `EbInvalid` (`:446`), and a valid closure `Valid`, with
    * its summary and how long the check took (`:447`).
    */
  def outcome[I](
      verdict: EbClosureVerdict[I, Nothing],
      took: FiniteDuration
  ): ValidationOutcome[I] =
    verdict match
      case EbClosureVerdict.Valid(reapplied, validated) =>
        ValidationOutcome.Valid(reapplied, validated, took)
      case EbClosureVerdict.Stopped => ValidationOutcome.NoLongerCurrent
      case EbClosureVerdict.Invalid(cause) =>
        ValidationOutcome.NotValid(LeiosNotVotedReason.EbInvalid(cause))
      case EbClosureVerdict.Unreadable(cause) => cause

  /** `validate` (ouroboros-consensus d6856cd1 `Ouroboros/Consensus/Leios/Voting.hs:420-447`) of the
    * endorser block at `point`, which the block `announcing` announced: its body read by `body`,
    * else `BodyUnavailable`, then its closure by `closure`, else `TxsUnavailable` (`?>=`,
    * `:427-428`); then the announcing block's state by `at`, none once the selection moved off it,
    * `NoLongerCurrent` (`withForkerAt`, `:429-432`); then the block, its body and closure as read
    * (`MkSerialisedEndorserBlock body txs`, `:441`), checked on that state by `check`, asking
    * `whetherContinue` before each transaction, timed by the monotonic clock from after the reads
    * to its verdict (`getMonotonicTime`, `:433, 443`), as [[outcome]] takes it.
    */
  def validate[F[_]: Monad: Clock, T, I](
      body: EbHash => F[Option[Bytes]],
      closure: EbHash => F[Option[Vector[(LeiosTxHash, Bytes)]]],
      at: RbHash => F[Option[T]],
      check: (EbPoint, Bytes, Vector[(LeiosTxHash, Bytes)], T, F[WhetherContinue]) => F[
        EbClosureVerdict[I, Nothing]
      ]
  )(
      point: EbPoint,
      announcing: RbHash,
      whetherContinue: F[WhetherContinue]
  ): F[ValidationOutcome[I]] =
    val read = for
      endorsement <- EitherT.fromOptionF(body(point.hash), LeiosNotVotedReason.BodyUnavailable)
      txs <- EitherT.fromOptionF(closure(point.hash), LeiosNotVotedReason.TxsUnavailable)
    yield (endorsement, txs)
    read.foldF(
      reason => Monad[F].pure(ValidationOutcome.NotValid(reason)),
      (endorsement, txs) =>
        OptionT(at(announcing))
          .foldF(Monad[F].pure[ValidationOutcome[I]](ValidationOutcome.NoLongerCurrent))(tip =>
            Clock[F]
              .timed(check(point, endorsement, txs, tip, whetherContinue))
              .map((took, verdict) => outcome(verdict, took))
          )
    )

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
              Async[F].pure(Some(VoterElection(committee, periods, onsetPicos)))
            case HeaderRules.TimeForecast.Unknown(_) => Async[F].pure(None)
            case HeaderRules.TimeForecast.Invalid(error) =>
              fault.raise[LeiosVotingFault, Option[VoterElection]](
                LeiosVotingFault.Onset(slot, error)
              )
      }
    )

  /** The check of the endorser block at `point`, its references `endorsement` and its closure
    * `transactions` as the store holds them, on the tip `tip`, the block that announced it
    * ([[LeiosClosureCheck.validateEbClosure]]): on the tip's state as it is, the endorser block's
    * slot being the tip's, reapplying what `cache` holds validated, with the mempool's environment
    * and the clock of a transaction of that slot on the tip's state, asking `whetherContinue`
    * before each transaction. The witness signatures of the transactions applied in full are
    * verified in parallel by `witnesses` first, which then hands the verdicts to the rules as their
    * verifier ([[VerificationCache.warmWitnesses]]).
    */
  def validateClosure[F[_]: Async](
      utxoStore: Option[UtxoReadView[F]],
      cache: LeiosTxCache[F],
      witnesses: VerificationCache,
      poolEnv: F[MempoolEnv],
      txClock: TxClock[MirrorState]
  )(
      point: EbPoint,
      endorsement: Bytes,
      transactions: Vector[(LeiosTxHash, Bytes)],
      tip: VotingTip,
      whetherContinue: F[WhetherContinue]
  )(using
      fault: Raise[F, LeiosVotingFault]
  ): F[EbClosureVerdict[Rejection | EbRefusal, Nothing]] =
    val slot = point.slot.toBigInt
    given Raise[F, StorageError] = fault.contramap(LeiosVotingFault.Storage(_))
    poolEnv.flatMap(env =>
      LeiosClosureCheck.validateEbClosure(
        endorsement,
        transactions,
        utxoStore,
        cache,
        witnesses.warmWitnesses[F],
        point,
        DijkstraState.of(tip.nes),
        DijkstraPoolEnv
          .of(env, slot)
          .copy(clock = txClock.at(tip.state, Era.Dijkstra, slot), verdicts = witnesses),
        whetherContinue
      )
    )

  /** `tipAnnouncement` (ouroboros-consensus a65b396b
    * `Ouroboros/Consensus/Leios/Voting.hs:580-594`): the endorser block the tip of the selected
    * chain `c` announces, at the tip's slot ([[LeiosCertification.announcement]] of its
    * chain-dependent state), with the tip's hash.
    */
  def tipAnnouncement(c: VolatileChain[MirrorState]): Option[(EbPoint, RbHash)] =
    (
      LeiosCertification.announcement(c.state.protocol.dep),
      c.tipRef.flatMap(b => RbHash.fromBytes(b.hash))
    ).tupled

  /** The voter's capabilities over the selected chain as it is committed `chains`, read for the
    * tip, its changes and the ledger state a closure is checked on, so that what wakes the voter
    * and what it reads are one chain: the wall clock, the [[election]] of a slot as the immutable
    * tip `immutable` forecasts it, the tip's announcement ([[tipAnnouncement]]), the announcements
    * the node accepted `announcementsAccepted`, the endorser block's [[validate]]: its body and
    * closure read from the store by `body` and `closure`, then the closure check `check` on the tip
    * where the tip is the block that announced it (the forker at that block, `withForkerAt`,
    * ouroboros-consensus d6856cd1 `Ouroboros/Consensus/Leios/Voting.hs:466-470`, none once the
    * selection moved off it), and the vote state `votes`, which adds the node's own vote as it adds
    * a peer's (`addVote`, `Ouroboros/Consensus/Leios/VoteState.hs:225-279`, from `castVotes`,
    * `Voting.hs:490-503`): the clock read, a wait for its window, then judged against its
    * election's committee, whether the node `announced` its announcement (`hasAnnouncement`), and
    * once counted relayed by its subscribers, the LeiosNotify servers.
    */
  def env[F[_]: Async](
      chains: Signal[F, VolatileChain[MirrorState]],
      immutable: F[LeiosImmutableTip],
      elections: (LeiosImmutableTip, Word64) => F[LeiosVoteElections.Read],
      announced: (Word64, RbHash) => F[Boolean],
      announcementsAccepted: Signal[F, LeiosAnnounceState],
      body: EbHash => F[Option[Bytes]],
      closure: EbHash => F[Option[Vector[(LeiosTxHash, Bytes)]]],
      check: (EbPoint, Bytes, Vector[(LeiosTxHash, Bytes)], VotingTip, F[WhetherContinue]) => F[
        EbClosureVerdict[Rejection | EbRefusal, Nothing]
      ],
      votes: LeiosVotes[F]
  )(using fault: Raise[F, LeiosVotingFault]): Env[F] =
    new LeiosVoterEnv[F, Invalid]:
      def now: F[BigInt] = Clock[F].realTimeInstant.map(LeiosNotifyHandling.picos)
      def election(slot: Word64): F[Option[VoterElection]] =
        LeiosVoter.election(immutable, elections)(slot)
      def tipAnnouncement: F[Option[(EbPoint, RbHash)]] = chains.get.map(LeiosVoter.tipAnnouncement)
      // every committed change wakes the keeper, which reads the tip itself: a change away and back
      // that the signal coalesces still wakes it
      def tipChanges: Stream[F, Unit] = chains.discrete.void
      def announcements: Signal[F, LeiosAnnounceState] = announcementsAccepted
      def validate(
          point: EbPoint,
          announcing: RbHash,
          whetherContinue: F[WhetherContinue]
      ): F[ValidationOutcome[Invalid]] =
        LeiosVoter
          .validate(body, closure, atTip, check)(point, announcing, whetherContinue)
          .widen[ValidationOutcome[Invalid]]
      // the selection's state where its tip is the block `announcing`
      private def atTip(announcing: RbHash): F[Option[VotingTip]] =
        chains.get.map(c =>
          (c.tipRef.filter(_.hash == announcing.bytes), dijkstraOf(c.state)).mapN((_, nes) =>
            VotingTip(c.state, nes)
          )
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
