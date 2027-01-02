// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.Era
import xyz.kd5ujc.scarab.crypto.vrf.{PraosLeaderThreshold as Leader, PraosVrfCertificate as Vrf}
import xyz.kd5ujc.scarab.ledger.rules.TickFailure
import xyz.kd5ujc.scarab.ledger.state.{BlockNo, EpochNo, SlotNo, VocabError, WithOrigin, Word64}
import xyz.kd5ujc.scarab.protocol.LeiosWireError
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word32

/** Why a header is refused before its block is fetched. Closed: every rule family has its case. */
enum HeaderError:
  case Byron(error: ByronChainError)

  /** The envelope rules (era, protocol version, header and body size). */
  case Envelope(error: EnvelopeError)

  /** The Praos rules: VRF key and proof, leader threshold, operational certificate and KES
    * signature, certificate counter.
    */
  case Praos(error: PraosError)

  /** The TPraos rules (Shelley to Alonzo): overlay schedule, VRF proofs, threshold, certificate. */
  case TPraos(error: TPraosError)

  /** The rules of Praos2, Praos with the Leios overlay (Dijkstra in the Leios build): its envelope
    * and protocol checks as one header validation reports them.
    */
  case Praos2(error: Praos2Error)

  /** The header cannot belong to the chain it claims to extend. */
  case Structure(cause: HeaderStructureProblem)

  /** The header's slot begins further ahead of our clock, at the moment it arrived, than the
    * tolerable clock skew (`FarFutureHeaderException`). Its issuer minted it before its slot, or
    * its clock differs from ours by more than we accept.
    *
    * @param slot
    *   the header's slot
    * @param aheadMillis
    *   how long after its arrival the slot begins
    * @param skewMillis
    *   the tolerable clock skew
    */
  case FarFuture(slot: BigInt, aheadMillis: BigInt, skewMillis: Long)

  def message: String = this match
    case FarFuture(s, ahead, skew) =>
      s"slot $s begins $ahead ms after the header arrived, beyond the tolerable clock skew of $skew ms"
    case Byron(e)     => s"byron: ${e.message}"
    case Envelope(e)  => s"envelope: ${e.message}"
    case Praos(e)     => s"praos: ${e.message}"
    case TPraos(e)    => s"tpraos: ${e.message}"
    case Praos2(e)    => s"praos2: ${e.message}"
    case Structure(r) => s"structure: $r"

/** Why a header fails the envelope checks (ouroboros-consensus `EnvelopeError`, plus the era
  * history and the Conway ledger's header protocol-version rule). A closed set; `message` is the
  * rendering used in validation errors.
  */
enum EnvelopeError:
  case CheckpointMismatch(blockNo: BigInt, expected: Bytes, actual: Bytes)

  /** The ledger (Praos) or the header (TPraos) announces a major version above what this node
    * supports.
    */
  case ObsoleteNode(version: BigInt, maxSupported: BigInt)
  case HeaderSizeTooLarge(size: BigInt, max: BigInt)
  case BlockSizeTooLarge(size: BigInt, max: BigInt)

  /** Conway BBODY on mainnet: the header's major version may exceed the ledger's by at most one. */
  case HeaderProtVerTooHigh(supplied: BigInt, expected: BigInt)

  /** The block's era is not the era the hard-fork combinator is in at its epoch. */
  case WrongEra(header: Era, expected: Era, epoch: BigInt, ledgerMajor: BigInt)

  def message: String = this match
    case CheckpointMismatch(no, expected, actual) =>
      s"checkpoint $no expects ${expected.hex}, got ${actual.hex}"
    case ObsoleteNode(v, max) =>
      s"obsolete node: protocol major version $v exceeds the maximum $max this node supports"
    case HeaderSizeTooLarge(s, max) => s"header size $s exceeds $max"
    case BlockSizeTooLarge(s, max)  => s"body size $s exceeds $max"
    case HeaderProtVerTooHigh(s, e) => s"header protocol major version $s exceeds the allowed $e"
    case WrongEra(h, e, epoch, major) =>
      s"$h block in epoch $epoch at protocol major version $major, the chain is in $e"

/** Praos rule failures, preserving the crypto, vocabulary and certificate causes. */
enum PraosError:
  case WrongState(era: Era)
  case Vocabulary(cause: VocabError)
  case IssuerWithoutStake(pool: Bytes)
  case UnregisteredPool(pool: Bytes)
  case VrfKeyMismatch(pool: Bytes, actual: Bytes, registered: Set[Bytes])
  case VrfInput(cause: Vrf.Failure)
  case VrfRejected(cause: Vrf.Result)
  case LeaderThreshold(cause: Leader.Error)
  case NotElected(slot: BigInt, decision: Leader.Decision)
  case OCert(cause: OCertError)

  def message: String = this match
    case WrongState(e) =>
      s"$e headers use Praos, but the chain-dependent state is not Praos's"
    case Vocabulary(e)           => e.toString
    case IssuerWithoutStake(p)   => s"issuer ${p.hex} has no stake in the pool distribution"
    case UnregisteredPool(p)     => s"issuer ${p.hex} is not a registered pool"
    case VrfKeyMismatch(_, _, _) => "VRF key is not the pool's registered key"
    case VrfInput(e)             => e.toString
    case VrfRejected(e)          => s"VRF proof rejected: $e"
    case LeaderThreshold(e)      => e.message
    case NotElected(s, d)        => s"issuer not elected for slot $s: $d"
    case OCert(e)                => e.message

/** Why a TPraos (Shelley..Alonzo) header is rejected. Closed: every rule has its own case. */
enum TPraosError:
  case WrongState(era: Era)
  case Vocabulary(cause: VocabError)
  case LeaderThreshold(cause: Leader.Error)
  case VrfKeyUnknown(pool: Bytes)
  case VrfKeyWrong(pool: Bytes)
  case BadNonceVrf(cause: Vrf.Result)
  case BadLeaderVrf(cause: Vrf.Result)
  case LeaderValueTooBig(slot: BigInt)
  case NotActiveOverlaySlot(slot: BigInt)
  case UnknownGenesisKey(key: Bytes)
  case WrongGenesisColdKey(issuer: Bytes, expected: Bytes)
  case WrongGenesisVrfKey(got: Bytes, expected: Bytes)
  case OCert(error: OCertError)

  def message: String = this match
    case WrongState(e) =>
      s"$e (the chain-dependent state is not TPraos's) headers are not TPraos headers"
    case Vocabulary(e)           => e.toString
    case LeaderThreshold(e)      => e.message
    case VrfKeyUnknown(p)        => s"issuer ${p.hex} is not a registered pool"
    case VrfKeyWrong(p)          => s"VRF key is not the registered key of pool ${p.hex}"
    case BadNonceVrf(r)          => s"nonce VRF proof rejected: $r"
    case BadLeaderVrf(r)         => s"leader VRF proof rejected: $r"
    case LeaderValueTooBig(s)    => s"issuer not elected for slot $s: leader value above threshold"
    case NotActiveOverlaySlot(s) => s"slot $s is a non-active overlay slot: no block allowed"
    case UnknownGenesisKey(k)    => s"genesis key ${k.hex} has no delegation"
    case WrongGenesisColdKey(i, e) =>
      s"issuer ${i.hex} is not the genesis delegate ${e.hex} for this overlay slot"
    case WrongGenesisVrfKey(g, e) =>
      s"VRF key hash ${g.hex} is not the genesis delegate's ${e.hex}"
    case OCert(e) => e.message

/** `WhyNotCertifiable` (`Leios/Protocol.hs:80-111`, ouroboros-consensus e22007791db8): why the next
  * header may certify no announcement. Combining two reasons keeps the more specific one: nothing
  * announced, then announced in the previous era, then announced in the previous epoch, since an
  * era boundary is also an epoch boundary and either may be crossed first.
  */
enum WhyNotCertifiable derives CanEqual:
  /** The most recently applied header carried none. */
  case NothingAnnounced

  /** It was announced in the previous era; an endorser block is not certified across eras. */
  case AnnouncedInPreviousEra

  /** It was announced in the previous epoch; an endorser block is not certified across epochs. */
  case AnnouncedInPreviousEpoch

  /** `(<>)`, `minBy specificityRank` (`Leios/Protocol.hs:102-111`, e22007791db8). */
  def combine(other: WhyNotCertifiable): WhyNotCertifiable =
    if specificity > other.specificity then other else this

  private def specificity: Int = this match
    case NothingAnnounced         => 0
    case AnnouncedInPreviousEra   => 1
    case AnnouncedInPreviousEpoch => 2

/** `PolyPraosValidationErr (Praos2 c) c` with the envelope errors of `validateEnvelope`, as one
  * Praos2 header validation reports them (ouroboros-consensus 2416493b
  * `Protocol/PolyPraos.hs:427-483`, `HeaderValidation.hs:374-386`); the VRF, leader and certificate
  * failures that Praos2 shares with Praos keep their [[PraosError]].
  */
enum Praos2Error:
  case UnexpectedBlockNo(expected: BlockNo, actual: BigInt)
  case UnexpectedSlotNo(expected: SlotNo, actual: BigInt)
  case UnexpectedPrevHash(expected: Option[Bytes], actual: Option[Bytes])
  case Envelope(cause: EnvelopeError)
  case LeiosEbTooBig(size: Long, maximum: Word32)
  case LeiosCertWithoutAnnouncement(
      why: WhyNotCertifiable,
      predecessor: WithOrigin[SlotNo],
      slot: SlotNo
  )
  case LeiosCertTooYoung(announcingSlot: SlotNo, slot: SlotNo, earliest: SlotNo)
  case KesBeforeStart(start: BigInt, current: BigInt)
  case KesAfterEnd(current: BigInt, start: BigInt, maxEvolutions: BigInt)
  case Certificate(cause: OCertError)
  case CounterTooSmall(current: Word64, actual: Word64)
  case CounterOverIncremented(current: Word64, actual: Word64)
  case Praos(cause: PraosError)

  def message: String = this match
    case UnexpectedBlockNo(e, a) => s"block number $a, expected ${e.toBigInt}"
    case UnexpectedSlotNo(e, a)  => s"slot $a, expected at least ${e.toBigInt}"
    case UnexpectedPrevHash(e, a) =>
      s"previous hash ${a.fold("genesis")(_.hex)}, expected ${e.fold("genesis")(_.hex)}"
    case Envelope(e)           => e.message
    case LeiosEbTooBig(s, max) => s"announced endorser block of $s bytes exceeds ${max.toLong}"
    case LeiosCertWithoutAnnouncement(why, predecessor, slot) =>
      val at = predecessor match
        case WithOrigin.Origin => "origin"
        case WithOrigin.At(p)  => s"slot ${p.toBigInt}"
      s"the body of the header at slot ${slot.toBigInt} holds a Leios certificate, and its predecessor at $at leaves no certifiable announcement ($why)"
    case LeiosCertTooYoung(a, s, e) =>
      s"Leios certificate at slot ${s.toBigInt} of an announcement at slot ${a.toBigInt}, earliest ${e.toBigInt}"
    case KesBeforeStart(start, current) =>
      s"KES period $current is before the certificate's start $start"
    case KesAfterEnd(current, start, max) =>
      s"KES period $current is past the certificate's start $start plus $max evolutions"
    case Certificate(e) => e.message
    case CounterTooSmall(c, a) =>
      s"operational certificate counter ${a.toBigInt} is below the last seen ${c.toBigInt}"
    case CounterOverIncremented(c, a) =>
      s"operational certificate counter ${a.toBigInt} is more than one above the last seen ${c.toBigInt}"
    case Praos(e) => e.message

/** Why Praos2's rules reached no verdict on a header: its epoch queries (`EpochInfo`) had no
  * answer, a parameter of the node's configuration cannot hold, or a machine word of the header has
  * no successor. None is a verdict on the header (`PastHorizonException` and the reference's other
  * exceptions are none).
  */
enum Praos2Defect:
  case SlotOutsideForecast(slot: SlotNo)
  case EpochOutsideForecast(epoch: EpochNo)
  case ZeroEpochSize(epoch: EpochNo)
  case NonPositiveSlotLength(milliseconds: BigInt)
  case NonPositiveKesPeriod(slots: BigInt)
  case SuccessorOverflow(kind: VocabError.Kind)
  case Vocabulary(cause: VocabError)

/** Why no Dijkstra ledger view is forecast from a Conway or Dijkstra ledger state. */
enum CrossingForecastFailure:
  /** `OutsideForecastRange` (`Ouroboros/Consensus/Forecast.hs`, ouroboros-consensus 2416493b): the
    * slot is not before the exclusive bound `maxFor` of a forecast from the tip `at`.
    */
  case OutsideForecastRange(at: WithOrigin[SlotNo], maxFor: SlotNo, forecastFor: SlotNo)

  /** The state does not translate into Dijkstra (`Translate.conwayToDijkstra`). */
  case Translation(cause: TickFailure)

  /** A parameter of the view does not fit the word the reference's view holds it in. */
  case Parameter(cause: LeiosWireError)

  case Vocabulary(cause: VocabError)

  /** A Dijkstra state whose snapshots are of the 11.1 layout, which holds no committee. */
  case CommitteeOfNode11_1

  /** The set snapshot's committee does not seat its pools' voting keys
    * ([[xyz.kd5ujc.scarab.ledger.state.LeiosVoteKeys.setSeating]]).
    */
  case Seating(cause: xyz.kd5ujc.scarab.ledger.state.LeiosCommitteeError)

/** A header check that reached no verdict for a defect of the node's own state, configuration or
  * code, which waiting for the chain to advance does not resolve: no verdict on the header and
  * nothing charged to the peer that sent it (`PeerError.HeaderUndecided`), as the reference's
  * exception in a ChainSync client ends that peer (`ourBug`, `ShutdownPeer`).
  */
enum HeaderDefect:
  /** Praos2's rules on a Dijkstra header. */
  case Praos2(defect: Praos2Defect)

  /** The Dijkstra ledger view of the header's slot ([[CrossingForecastFailure]], its range aside).
    */
  case DijkstraView(cause: CrossingForecastFailure)

  def message: String = this match
    case Praos2(d)       => s"Praos2 reached no verdict: $d"
    case DijkstraView(c) => s"no Dijkstra ledger view: $c"

/** Consensus protocol family expected when unpacking a wire header at the validation boundary. */
enum HeaderProtocolKind:
  case PBft
  case TPraos
  case Praos
  case Praos2

/** Structural header failures with their original ledger-read cause. */
enum HeaderStructureProblem:
  case BlockNumber(actual: BigInt, expected: BigInt)
  case SlotNumber(actual: BigInt, minimum: BigInt)
  case PreviousHash(actual: Option[Bytes], expected: Option[Bytes])
  case UnexpectedBoundarySlot(slot: BigInt, epochSlots: BigInt)
  case Transition(cause: BlockFailure)
  case MissingByronLedger
  case LedgerRead(cause: xyz.kd5ujc.scarab.ledger.state.MirrorError)
  case EpochPrecedes(epoch: BigInt, ledgerEpoch: BigInt)

  /** A header of Dijkstra whose bytes do not read as the Leios header of the build that runs Praos2
    * for Dijkstra ([[LeiosHeader.decode]]).
    */
  case LeiosHeaderUnread(cause: ChainError)

  /** A wire header whose era and VRF / payload family disagree when unpacking its protocol header.
    */
  case HeaderProtocolMismatch(era: Era, expected: HeaderProtocolKind)
