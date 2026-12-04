// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios

import cats.Monad
import cats.data.NonEmptyVector
import cats.mtl.Raise
import cats.syntax.all.*
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.consensus.state.ChainDepState
import xyz.kd5ujc.scarab.crypto.bls.{
  BlsError,
  Certificate,
  RbHash,
  SeatId,
  SecretKey,
  VerificationKey,
  Vote
}
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** A voting key of the node: a `LeiosSigningKey` of `--shelley-bls-key` with the verification key
  * that finds its seat (`deriveVerKeyDSIGN`, `LeiosVoting.hs:342-347`, ouroboros-consensus
  * 2416493b), derived once.
  */
final case class VotingKey private (secret: SecretKey, verification: VerificationKey)

object VotingKey:
  def of(secret: SecretKey): Either[BlsError, VotingKey] =
    VerificationKey.derive(secret).map(VotingKey(secret, _))

/** `LeiosVoteTiming` (`LeiosDemoTypes.hs:2806-2829`, ouroboros-consensus 2416493b): when the voters
  * of an endorser block may vote, measured from its announcing slot's onset: the window opens after
  * the equivocation wait `3 * L_hdr` and stays open `L_vote`.
  */
final case class LeiosVoteTiming(opens: FiniteDuration, window: FiniteDuration):
  /** The moment the window opens and the moment after which a vote is too late (`newVoteTimers`,
    * `LeiosVoting.hs:191-197`, ouroboros-consensus 2416493b), for an announcing slot that began at
    * `onset`.
    */
  def windowFrom(onset: FiniteDuration): (FiniteDuration, FiniteDuration) =
    val opensAt = onset + opens
    (opensAt, opensAt + window)

object LeiosVoteTiming:
  /** `defaultLeiosVoteTiming`: the timing of eras without the Leios parameters. */
  val default: LeiosVoteTiming = LeiosVoteTiming(3.seconds, 4.seconds)

  /** `leiosVoteTiming`: three announcement periods, then one vote period, each in milliseconds. */
  def of(announcementMillis: Long, voteMillis: Long): LeiosVoteTiming =
    LeiosVoteTiming((3 * announcementMillis).millis, voteMillis.millis)

/** `LeiosNotVotedReason` (`LeiosDemoTypes.hs:1839-1860`, ouroboros-consensus 2416493b): why no vote
  * was cast for an endorser block whose voting window opened. The reference renders the ledger's
  * rejection and the vote state's answers as text; here they stay typed: `I` is the reason a
  * closure does not apply, `U` why it cannot be read back.
  */
enum LeiosNotVotedReason[+I, +U]:
  /** The selection's tip is not the block that announced this endorser block. */
  case ChainTipDoesNotAnnounce

  /** The window had shut when the vote was due or when the closure was validated. */
  case TooLate

  /** The immutable tip has no Leios view of the endorser block's election (`NoLeiosLedgerView`), or
    * no key of ours holds a seat in its committee (`NotOnCommittee`, ouroboros-consensus a65b396b
    * `Ouroboros/Consensus/Leios/Voting.hs:170-173, 556-560`).
    */
  case NotOnCommittee

  /** The closure does not apply to the announcing block's ledger state. */
  case EbTxsInvalid(cause: I)

  /** The vote state accepted none of the votes cast, one answer per seat. */
  case VoteRejected(answers: NonEmptyVector[(Vote, AddVoteResult)])

  /** The closure could not be read back, so nothing was validated: no verdict on the block. */
  case ClosureUnavailable(cause: U)

/** `EbClosureVerdict` (`LeiosVoting.hs:432-444`, ouroboros-consensus 2416493b): the outcome of
  * applying an endorser block's transactions to the announcing block's ledger state. A valid one
  * counts the transactions reapplied, as the transaction cache held them validated, and those
  * validated in full (`EbClosureValid`; the summed measure of the latter, which the reference only
  * traces, is not kept, #54).
  */
enum EbClosureVerdict[+I, +U]:
  case Valid(reapplied: Int, applied: Int)
  case Invalid(cause: I)
  case Unreadable(cause: U)

  /** The check stopped before a transaction, as its caller asked ([[WhetherContinue]]): no verdict
    * on the block (`ValidationStopped`, ouroboros-consensus a65b396b
    * `Ouroboros/Consensus/Block/SupportsLeios.hs:117`).
    */
  case Stopped

/** `WhetherContinue` (ouroboros-consensus a65b396b
  * `Ouroboros/Consensus/Block/SupportsLeios.hs:100`): what the closure check asks of its caller
  * before each transaction, whether to go on.
  */
enum WhetherContinue derives CanEqual:
  case StopValidating
  case ContinueValidating

/** One consistent view of the node's selection, as the forker at its volatile tip gives one
  * (`LeiosVoting.hs:330-341`, ouroboros-consensus 2416493b): the chain-dependent state of the tip,
  * the tip's hash (none at genesis), and the ledger state the closure applies to.
  */
final case class SelectionView[L](chainDep: ChainDepState, tip: Option[RbHash], ledger: L)

/** What the voter needs of an endorser block's election (`Election`, ouroboros-consensus a65b396b
  * `Ouroboros/Consensus/Leios/Voting.hs:604-613`), as the immutable tip forecasts it
  * (`seatedElection`, `:548-560`, from `ChainDB.getImmutableLedger`, `:277-279`): its committee
  * seated, with its quorum (`llvCommittee`, `llvQuorumStakeThreshold`), and its vote window
  * (`leiosVoteWindow` of the view and the slot's onset, `:578`).
  */
final case class VoterElection(committee: TipCommittee, window: VoteWindow)

/** What the voting of one endorser block needs of the node: its clock (time since the system
  * start), its selection, the election of an election slot as the immutable tip forecasts it, none
  * where the tip has no Leios view of it (`forecastElectionView`, ouroboros-consensus a65b396b
  * `Ouroboros/Consensus/Leios/Voting.hs:531-546`), the block that announced an endorser block if it
  * is the selection's tip (`announcedBy`, ouroboros-consensus a65b396b
  * `Ouroboros/Consensus/Leios/Voting.hs:519-527`), read alone, without the committee, the
  * validation of the closure against the selection's ledger state (`validateEbClosure`,
  * `LeiosVoting.hs:457-565`, ouroboros-consensus 2416493b), which asks `whetherContinue` before
  * each transaction (`validateEndorserBlock`'s `m WhetherContinue`, `Voting.hs:435-441` at
  * a65b396b), and the vote state, which adds each of the node's votes as it adds a peer's, with its
  * election slot, its election's committee and quorum and its window (`MkAcceptedVote`, `addVote`,
  * `Voting.hs:494-503` at a65b396b).
  */
trait LeiosVotingEnv[F[_], L, I, U]:
  def now: F[FiniteDuration]
  def selection: F[Option[SelectionView[L]]]
  def election(slot: Word64): F[Option[VoterElection]]
  def announcedBy(point: EbPoint): F[Option[RbHash]]
  def validateClosure(
      point: EbPoint,
      ledger: L,
      whetherContinue: F[WhetherContinue]
  ): F[EbClosureVerdict[I, U]]
  def addVote(vote: AcceptedVote[TipCommittee]): F[AddVoteResult]

/** A failure of this node, not a verdict on any block or vote. */
enum LeiosVotingDefect:
  /** Signing a vote failed in the native library. */
  case Signing(seat: SeatId, cause: BlsError)

/** A failure of `decideLeiosCertify`, not a decision. */
enum CertifyDefect derives CanEqual:
  /** A block that certifies would extend genesis: `decideLeiosCertify` 's `error`
    * (`NodeKernel/Forge.hs:366`, ouroboros-consensus 2416493b), unreachable, since a block that
    * announced is the parent.
    */
  case OnGenesis

/** `decideLeiosCertify` 's outcome (`NodeKernel/Forge.hs:324-396`, ouroboros-consensus 2416493b):
  * the certificate this block carries, or why it carries none. The reference returns `Nothing` for
  * every case but the last and traces two of them.
  */
enum CertifyDecision derives CanEqual:
  /** The parent announced nothing this block may still certify, or the era has no Leios. */
  case NothingAnnounced

  /** The slot is before `earliest`, the first a block may certify the announcement in (`TooYoung`,
    * ouroboros-consensus e22007791 `Protocol/PolyPraos.hs:923`).
    */
  case TooEarly(announced: EbPoint, earliest: Word64)

  /** The closure of the announced endorser block is not in the store (traced there). */
  case ClosureNotDownloaded(announced: EbPoint)

  /** No certificate has been assembled for the announcing block (traced there). */
  case NoCertificate(announced: EbPoint)

  /** This block carries `certificate` and certifies the endorser block announced at `announced`
    * (the reference returns the point's hash, and traces the point, `TraceLeiosBlockCertified`).
    */
  case Certify(certificate: Certificate, announced: EbPoint)

/** The decisions of Leios voting and certifying (`LeiosVoting.hs`, `NodeKernel/Forge.hs`,
  * ouroboros-consensus 2416493b), over the node's capabilities.
  */
object LeiosVoting:

  /** `tipAnnouncerFor` (`LeiosVoting.hs:571-590`, ouroboros-consensus 2416493b): the hash of the
    * selection's tip when the last header applied announced `point` and is itself the tip; the
    * announcement's point is that header's slot and the endorser block's hash
    * ([[LeiosCertification.announcement]]).
    */
  def tipAnnouncerFor(
      chainDep: ChainDepState,
      tip: Option[RbHash],
      point: EbPoint
  ): Option[RbHash] =
    LeiosCertification.announcement(chainDep).filter(_ == point).flatMap(_ => tip)

  /** The seats our keys hold in an election's committee (`electionSeats`, ouroboros-consensus
    * a65b396b `Ouroboros/Consensus/Leios/Voting.hs:568-572`): each key its own seat
    * ([[xyz.kd5ujc.scarab.crypto.bls.Committee.seatOf]]), a key without one none, in the keys'
    * order.
    */
  def seats(keys: Vector[VotingKey], committee: TipCommittee): Vector[(VotingKey, SeatId)] =
    keys.flatMap(k => committee.committee.seatOf(k.verification).map(k -> _))

  /** `goVote` (`LeiosVoting.hs:309-419`, ouroboros-consensus 2416493b): the vote of every seat our
    * keys hold for the endorser block at `point`, whose window shuts after `deadline`, or why none
    * was cast. The checks run in the reference's order, the cheap ones first so that a block we
    * would not vote for is never validated: the deadline, the selection's tip announcing the block,
    * the block's election as the immutable tip forecasts it and our seats in its committee
    * (`seatedElection`, ouroboros-consensus a65b396b
    * `Ouroboros/Consensus/Leios/Voting.hs:548-560`), then the closure. Each seat's vote is signed
    * and added as the vote state adds a peer's, with its election's committee, quorum and window
    * (`castVotes`, `:477-508`); a seat's refusal is in the answers, and only when every seat's vote
    * was refused is there no vote.
    *
    * The block's vote round stays current while the tip is the block `rbHash` that announced it and
    * its window is open ([[noLonger]]), as rc-2026w49's voter works on a round only while it is
    * current. Before each transaction the closure check asks whether to go on, and stops once the
    * round is current no longer (`whetherContinue`, ouroboros-consensus a65b396b
    * `Ouroboros/Consensus/Leios/Voting.hs:449-454`; `ValidationStopped`, `NoLongerCurrent`,
    * `:444-445`), what it validated recorded in the transaction cache as there; and once it is
    * valid, the round is checked again before any vote is cast (`windowOpened`, `:396-402`;
    * `castVotes`, `:484-486`). A round that the tip made current again meanwhile, whose block
    * announced it again, is validated again, as the reference's voter takes up the round again
    * (`voteInCurrentRounds`, `:346-348`; `currentRoundChanged`, `:318-330`).
    */
  def vote[F[_]: Monad, L, I, U](
      env: LeiosVotingEnv[F, L, I, U],
      keys: Vector[VotingKey],
      point: EbPoint,
      deadline: FiniteDuration
  )(using
      defect: Raise[F, LeiosVotingDefect]
  ): F[Either[LeiosNotVotedReason[I, U], NonEmptyVector[(Vote, AddVoteResult)]]] =
    type Out = Either[LeiosNotVotedReason[I, U], NonEmptyVector[(Vote, AddVoteResult)]]
    def no(reason: LeiosNotVotedReason[I, U]): F[Out] = Monad[F].pure(Left(reason))
    env.now.flatMap { started =>
      if started > deadline then no(LeiosNotVotedReason.TooLate)
      else
        env.selection.flatMap {
          case None => no(LeiosNotVotedReason.ChainTipDoesNotAnnounce)
          case Some(view) =>
            tipAnnouncerFor(view.chainDep, view.tip, point) match
              case None => no(LeiosNotVotedReason.ChainTipDoesNotAnnounce)
              case Some(rbHash) =>
                env
                  .election(point.slot)
                  .map(
                    _.flatMap(e => NonEmptyVector.fromVector(seats(keys, e.committee)).map(e -> _))
                  )
                  .flatMap {
                    case None => no(LeiosNotVotedReason.NotOnCommittee)
                    case Some((election, held)) =>
                      val current = noLonger(env, point, rbHash, deadline)
                      val whetherContinue = current.map(
                        _.fold(WhetherContinue.ContinueValidating)(_ =>
                          WhetherContinue.StopValidating
                        )
                      )
                      Monad[F].tailRecM(()) { _ =>
                        env.validateClosure(point, view.ledger, whetherContinue).flatMap {
                          case EbClosureVerdict.Unreadable(cause) =>
                            no(LeiosNotVotedReason.ClosureUnavailable(cause)).map(Right(_))
                          case EbClosureVerdict.Invalid(cause) =>
                            no(LeiosNotVotedReason.EbTxsInvalid(cause)).map(Right(_))
                          case EbClosureVerdict.Stopped =>
                            current.map {
                              case Some(reason) => Right(Left(reason))
                              case None         => Left(())
                            }
                          case EbClosureVerdict.Valid(_, _) =>
                            current.flatMap {
                              case Some(reason) => no(reason).map(Right(_))
                              case None =>
                                cast(env, held, rbHash, point.slot, election)
                                  .map(a => Right(answered(a)))
                            }
                        }
                      }
                  }
        }
    }

  /** Why the vote round of the endorser block at `point`, announced by the block `rbHash`, is
    * current no longer, none while it is (`isCurrent`, ouroboros-consensus a65b396b
    * `Ouroboros/Consensus/Leios/Voting.hs:367-370`): the selection's tip is not that block
    * (`currentRoundChanged`, `:318-330`, whose current round is the tip's announcement), or the
    * clock is past `deadline`, where the keeper ends the round (`WindowEnded`, `:271-273, 284`).
    * The tip is read first, as the keeper names why a round ended (`endedReason`, `:308-315`).
    */
  def noLonger[F[_]: Monad, L, I, U](
      env: LeiosVotingEnv[F, L, I, U],
      point: EbPoint,
      rbHash: RbHash,
      deadline: FiniteDuration
  ): F[Option[LeiosNotVotedReason[Nothing, Nothing]]] =
    env.announcedBy(point).flatMap {
      case Some(announcing) if announcing == rbHash =>
        env.now.map(now => Option.when(now > deadline)(LeiosNotVotedReason.TooLate))
      case Some(_) | None =>
        Monad[F].pure(Some(LeiosNotVotedReason.ChainTipDoesNotAnnounce))
    }

  private def cast[F[_]: Monad, L, I, U](
      env: LeiosVotingEnv[F, L, I, U],
      held: NonEmptyVector[(VotingKey, SeatId)],
      rbHash: RbHash,
      slot: Word64,
      election: VoterElection
  )(using defect: Raise[F, LeiosVotingDefect]): F[NonEmptyVector[(Vote, AddVoteResult)]] =
    held.traverse { (key, seat) =>
      Vote.sign(key.secret, seat, rbHash) match
        case Left(cause) =>
          defect.raise[LeiosVotingDefect, (Vote, AddVoteResult)](
            LeiosVotingDefect.Signing(seat, cause)
          )
        case Right(vote) =>
          env
            .addVote(AcceptedVote(vote, slot, election.committee, election.window))
            .map(vote -> _)
    }

  private def answered[I, U](
      answers: NonEmptyVector[(Vote, AddVoteResult)]
  ): Either[LeiosNotVotedReason[I, U], NonEmptyVector[(Vote, AddVoteResult)]] =
    val accepted = answers.exists {
      case (_, AddVoteResult.Added(_, _)) => true
      case (
            _,
            AddVoteResult.NoCommittee | AddVoteResult.Invalid(_) | AddVoteResult.AlreadyKnown |
            AddVoteResult.NotVotable | AddVoteResult.ArrivedTooLate | AddVoteResult.NotAnnounced
          ) =>
        false
    }
    Either.cond(accepted, answers, LeiosNotVotedReason.VoteRejected(answers))

  /** `decideLeiosCertify` (`NodeKernel/Forge.hs:324-396`, ouroboros-consensus 2416493b): whether
    * the block forged for `slot` on top of the selection's tip carries a certificate, in the
    * reference's order:
    *
    *   1. what the parent announced, read from its chain-dependent state ticked to `slot`
    *      (`tickedProtocolStateLeiosAnnouncement`, `Shelley/Ledger/Leios.hs:341-343`; the tick
    *      clears it across an epoch boundary), and the era's minimum certification gap
    *      (`getMinCertificationGap`, `Shelley/Ledger/Ledger.hs:969-973`, [[minCertificationGap]]);
    *      either missing, nothing;
    *   1. the slot at or after the earliest a block may certify the announcement in: its slot and
    *      the gap, added as `SlotNo` s, which wrap (`minCertificationSlot`, ouroboros-consensus
    *      e22007791 `Leios/Types.hs:591-609`), the rule header validation applies
    *      (`certifiablePolyPraos`, `PolyPraos.hs:901-935`, [[xyz.kd5ujc.scarab.consensus.Praos2]])
    *      and LEIOSCERT too (`LeiosCertTooEarly`, cardano-ledger 2db03976 `LeiosCert.hs:111-117`),
    *      so the forger never certifies where they refuse, as rc-2026w48's forger asks header
    *      validation's rule (`certifiableTip`, `NodeKernel/Forge.hs:504-518`). The other rule they
    *      share, the announcement's epoch, is the tick's: the state ticked to `slot` across an
    *      epoch boundary holds no announcement to certify;
    *   1. the closure in the store (`lookupEbClosure`);
    *   1. the certificate the vote state assembled for the parent (`queryCert`), the parent being
    *      the announcing block.
    */
  def decideLeiosCertify[F[_]: Monad](
      slot: Word64,
      announced: Option[EbPoint],
      minGap: Option[BigInt],
      tip: Option[RbHash],
      closureHeld: EbHash => F[Boolean],
      queryCert: RbHash => F[Option[Certificate]]
  )(using defect: Raise[F, CertifyDefect]): F[CertifyDecision] =
    (announced, minGap).tupled match
      case None               => Monad[F].pure(CertifyDecision.NothingAnnounced)
      case Some((point, gap)) =>
        // `announcingSlot + SlotNo n` keeps the low 64 bits
        val earliest = Word64.fromUnsigned((point.slot.toBigInt + gap).toLong)
        if slot.toBigInt < earliest.toBigInt then
          Monad[F].pure(CertifyDecision.TooEarly(point, earliest))
        else
          closureHeld(point.hash).flatMap {
            case false => Monad[F].pure(CertifyDecision.ClosureNotDownloaded(point))
            case true =>
              tip match
                case None =>
                  defect.raise[CertifyDefect, CertifyDecision](CertifyDefect.OnGenesis)
                case Some(rbHash) =>
                  queryCert(rbHash).map(
                    _.fold(CertifyDecision.NoCertificate(point))(CertifyDecision.Certify(_, point))
                  )
          }

  /** `minCertificationGap` (`LeiosDemoTypes.hs:2834-2841`, ouroboros-consensus 2416493b): the
    * certification gap of the era's slot length and the parameters' three periods
    * ([[xyz.kd5ujc.scarab.consensus.Praos2.certificationGap]]).
    */
  def minCertificationGap(
      slotMillis: BigInt,
      announcementMillis: BigInt,
      voteMillis: BigInt,
      diffusionMillis: BigInt
  ): Either[xyz.kd5ujc.scarab.ledger.Praos2Defect, BigInt] =
    xyz.kd5ujc.scarab.consensus.Praos2
      .certificationGap(slotMillis, announcementMillis, voteMillis, diffusionMillis)
