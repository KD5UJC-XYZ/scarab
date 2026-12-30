// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios

import cats.Monad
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
  VerificationKey
}
import xyz.kd5ujc.scarab.protocol.{EbPoint, LeiosTxHash}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** A voting key of the node: a `LeiosSigningKey` of `--shelley-bls-key` with the verification key
  * that finds its seat (`deriveVerKeyDSIGN`, `LeiosVoting.hs:342-347`, ouroboros-consensus
  * 2416493b), derived once. Whoever holds one owns its secret: [[forget]] erases it.
  */
final case class VotingKey private (secret: SecretKey, verification: VerificationKey):
  /** Erase the secret: the key signs no vote more. */
  def forget(): Unit = secret.forget()

  /** The same key with a secret of its own, for another owner ([[SecretKey.duplicate]]). */
  def duplicate: Either[BlsError, VotingKey] = secret.duplicate.map(VotingKey(_, verification))

object VotingKey:
  def of(secret: SecretKey): Either[BlsError, VotingKey] =
    VerificationKey.derive(secret).map(VotingKey(secret, _))

/** `NotVotedReason` (ouroboros-consensus ee9649b0 `Ouroboros/Consensus/Leios/Voting.hs:171-201`):
  * why the node did not vote for an endorser block, case for case and in the reference's order; but
  * [[VoteNotAdded]] is of one seat's vote, and the node's other seats may have voted for the block.
  * The ledger's verdict on a block not to vote for stays typed: `E`.
  */
enum LeiosNotVotedReason[+E]:
  /** The node has no ledger view of the election slot, or it has no Leios (`NoLeiosLedgerView`). */
  case NoLeiosLedgerView

  /** None of the node's keys holds a seat in the election (`NotOnCommittee`). */
  case NotOnCommittee

  /** The node accepted no announcement of the block from a peer within L_hdr after the election
    * slot began (`NotAccepted`).
    */
  case NotAccepted

  /** The node accepted the announcement of the block `age` after the election slot began, later
    * than L_hdr (`AnnouncedLate`).
    */
  case AnnouncedLate(age: FiniteDuration)

  /** The tip of the node's selection did not announce the block by the end of the window to vote
    * (`TipDoesNotAnnounce`).
    */
  case TipDoesNotAnnounce

  /** The node holds no body of the block after all (`BodyUnavailable`). */
  case BodyUnavailable

  /** The node does not hold all transactions of the block after all (`TxsUnavailable`). */
  case TxsUnavailable

  /** The block is not one to vote for (`EbInvalid`). */
  case EbInvalid(cause: E)

  /** The node saw another announcement of the election (`Equivocated`). */
  case Equivocated

  /** The window to vote closed before the node was ready to (`TooLate`). */
  case TooLate

  /** The node's vote state did not add one of the node's own votes, with its answer to that seat's
    * vote (`VoteNotAdded`, ouroboros-consensus e77b540d `Voting.hs:403-406`): one for each such
    * seat, each after its vote's `Voted`.
    */
  case VoteNotAdded(result: AddVoteResult)

  /** The node had already moved on to the election of slot `floor` or a later one, or had voted in
    * this block's election (`Superseded`).
    */
  case Superseded(floor: Word64)

/** `ValidationOutcome` (ouroboros-consensus d6856cd1
  * `Ouroboros/Consensus/Leios/Voting.hs:653-658`): how validating the current round's endorser
  * block ended: valid, with how many of its transactions were reapplied, as validated before, and
  * how many validated in full (`ValidationSummary`,
  * `Ouroboros/Consensus/Block/SupportsLeios.hs:91-97`), and how long the check of the block took,
  * from after its body and closure were read (`Valid !ValidationSummary !DiffTime`, `:655`;
  * `start`, `:433`); not valid, and why ([[LeiosNotVotedReason.BodyUnavailable]],
  * [[LeiosNotVotedReason.TxsUnavailable]] or [[LeiosNotVotedReason.EbInvalid]]); or stopped, the
  * round being current no longer.
  */
enum ValidationOutcome[+E]:
  case Valid(reapplied: Int, validated: Int, took: FiniteDuration)
  case NotValid(reason: LeiosNotVotedReason[E])
  case NoLongerCurrent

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

  /** The check stopped after a transaction validated, as its caller asked ([[WhetherContinue]]): no
    * verdict on the block (`ValidationStopped`, ouroboros-consensus ee9649b0
    * `Ouroboros/Consensus/Block/SupportsLeios.hs:174-175`).
    */
  case Stopped

/** `WhetherContinue` (ouroboros-consensus ee9649b0
  * `Ouroboros/Consensus/Block/SupportsLeios.hs:157-158`): what the closure check's caller answers
  * once told of a transaction that validated, whether to go on.
  */
enum WhetherContinue derives CanEqual:
  case StopValidating
  case ContinueValidating

/** `ValidationInfo` (ouroboros-consensus ee9649b0
  * `Ouroboros/Consensus/Block/SupportsLeios.hs:149-154`): how a transaction of an endorser block
  * validated.
  */
enum ValidationInfo derives CanEqual:
  /** In full, as not validated before. */
  case Applied(tx: LeiosTxHash)

  /** Only reapplied, as validated before. */
  case Reapplied(tx: LeiosTxHash)

/** `OnTxValidated` (ouroboros-consensus ee9649b0
  * `Ouroboros/Consensus/Block/SupportsLeios.hs:145-147`): told of each transaction of an endorser
  * block once it validated, it says whether to go on validating.
  */
type OnTxValidated[F[_]] = ValidationInfo => F[WhetherContinue]

/** The Leios ledger view of an election slot as the immutable tip forecasts it, and when the slot
  * begins (`forecastElectionView`'s `(LeiosLedgerView, RelativeTime)`, ouroboros-consensus a65b396b
  * `Ouroboros/Consensus/Leios/Voting.hs:529-546`): its committee seated, with its quorum
  * (`llvCommittee`, `llvQuorumStakeThreshold`), its Leios periods, and the onset of its slot, in
  * picoseconds since the Unix epoch, as the node places a slot's onset
  * ([[xyz.kd5ujc.scarab.consensus.HeaderRules.TimeForecast.Known]]).
  */
final case class VoterElection(committee: TipCommittee, periods: LeiosPeriods, onsetPicos: BigInt)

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

/** What the forger decides from the announcement and the vote state (`prepareBlock`,
  * ouroboros-consensus ee9649b0
  * `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel/Forge.hs:637-646`):
  * the certificate a block can carry, or why there is none. Whether the block carries it depends on
  * the certified closure, which the forger looks for next.
  */
enum CertifyDecision derives CanEqual:
  /** The parent announced nothing this block may still certify, or the era has no Leios. */
  case NothingAnnounced

  /** The slot is before `earliest`, the first a block may certify the announcement in (`TooYoung`,
    * ouroboros-consensus e22007791 `Protocol/PolyPraos.hs:923`).
    */
  case TooEarly(announced: EbPoint, earliest: Word64)

  /** No certificate has been assembled for the block `announcing` that announced the endorser block
    * at `announced` (`TraceForgeNoLeiosCert`, `getLeiosCertToForge`, ouroboros-consensus a65b396b
    * `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel.hs:1061-1084`).
    */
  case NoCertificate(announced: EbPoint, announcing: RbHash)

  /** The vote state holds `certificate` of the endorser block announced at `announced` (`Just
    * cert`, `NodeKernel/Forge.hs:646`, ouroboros-consensus ee9649b0).
    */
  case Certify(certificate: Certificate, announced: EbPoint)

object CertifyDecision:
  /** The decisions without a certificate: the block is an ordinary one. */
  type Declined = NothingAnnounced.type | TooEarly | NoCertificate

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

  /** `prepareBlock` 's first two steps (`NodeKernel/Forge.hs:637-646`, ouroboros-consensus
    * ee9649b0; `decideLeiosCertify` before rc-2026w49): whether the vote state has a certificate
    * for the block forged for `slot` on top of the selection's tip, in the reference's order:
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
    *   1. the certificate the vote state assembled for the parent, the parent being the announcing
    *      block (`getLeiosCert tip`, `NodeKernel/Forge.hs:642` at ee9649b0). The closure is the
    *      forger's next question.
    */
  def decideLeiosCertify[F[_]: Monad](
      slot: Word64,
      announced: Option[EbPoint],
      minGap: Option[BigInt],
      tip: Option[RbHash],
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
          tip match
            case None =>
              defect.raise[CertifyDefect, CertifyDecision](CertifyDefect.OnGenesis)
            case Some(rbHash) =>
              queryCert(rbHash).map(
                _.fold(CertifyDecision.NoCertificate(point, rbHash))(
                  CertifyDecision.Certify(_, point)
                )
              )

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
