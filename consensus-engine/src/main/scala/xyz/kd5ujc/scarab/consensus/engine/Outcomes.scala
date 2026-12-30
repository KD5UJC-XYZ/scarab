// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.engine

import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Cbor
import xyz.kd5ujc.scarab.consensus.HeaderRules.Outcome
import xyz.kd5ujc.scarab.crypto.vrf.PraosVrfCertificate as Vrf
import xyz.kd5ujc.scarab.ledger.{
  ChainError,
  HeaderError,
  HeaderStructureProblem,
  LedgerDecodeError,
  OCertError,
  PraosError,
  TPraosError
}
import xyz.kd5ujc.scarab.ledger.state.Word64
import xyz.kd5ujc.scarab.protocol.ProtocolError

/** The shared rules' outcomes sorted into what the reference answers and what it does not. */
private[engine] object Outcomes:
  /** A refusal is the reference's, or no verdict. */
  type Sorted = Either[NoVerdict, HeaderRefusal]

  def of[A](outcome: Outcome[A]): Either[NoVerdict, Either[HeaderRefusal, A]] = outcome match
    case Outcome.Valid(next)          => Right(Right(next))
    case Outcome.Invalid(error)       => refusal(error).map(Left(_))
    case Outcome.Unverifiable(defect) => Left(NoVerdict.Provider(defect))
    case Outcome.Undecided(defect)    => Left(NoVerdict.Defect(RuleDefect.Undecided(defect)))
    case Outcome.Later(_)             => Left(NoVerdict.Defect(RuleDefect.NoForecast))

  def refusal(error: HeaderError): Sorted =
    val own: Sorted = Left(NoVerdict.Defect(RuleDefect.OwnProblem(error)))
    def refusedIf(isHeaders: Boolean)(refused: HeaderRefusal): Sorted =
      if isHeaders then Right(refused) else own
    error match
      case HeaderError.Envelope(e)  => Right(HeaderRefusal.Envelope(e))
      case HeaderError.Praos(e)     => refusedIf(ofHeader(e))(HeaderRefusal.Praos(e))
      case HeaderError.TPraos(e)    => refusedIf(ofHeader(e))(HeaderRefusal.TPraos(e))
      case HeaderError.Structure(e) => structure(e).fold(own)(inWord64)
      // the rules of other eras, and the clock, which the engine has none of
      case HeaderError.Byron(_) | HeaderError.Praos2(_) | HeaderError.FarFuture(_, _, _) => own

  /** The reference has no number or slot after the last of 64 bits (`succ` of a `Word64`), so it
    * compares the header's with none.
    */
  private def inWord64(refused: HeaderRefusal): Sorted = refused match
    case HeaderRefusal.BlockNumber(_, expected) =>
      within64(WideQuantity.NextBlockNumber, expected).as(refused)
    case HeaderRefusal.SlotNumber(_, minimum) =>
      within64(WideQuantity.NextSlot, minimum).as(refused)
    case HeaderRefusal.PreviousHash(_, _) | HeaderRefusal.Envelope(_) | HeaderRefusal.TPraos(_) |
        HeaderRefusal.Praos(_) =>
      Right(refused)

  def within64(quantity: WideQuantity, value: BigInt): Either[NoVerdict, Unit] =
    Either.cond(value <= Word64.max.toBigInt, (), NoVerdict.OutOfRange(quantity, value))

  private def structure(problem: HeaderStructureProblem): Option[HeaderRefusal] =
    import HeaderStructureProblem as P
    problem match
      case P.BlockNumber(actual, expected)  => Some(HeaderRefusal.BlockNumber(actual, expected))
      case P.SlotNumber(actual, minimum)    => Some(HeaderRefusal.SlotNumber(actual, minimum))
      case P.PreviousHash(actual, expected) => Some(HeaderRefusal.PreviousHash(actual, expected))
      case P.UnexpectedBoundarySlot(_, _) | P.Transition(_) | P.MissingByronLedger |
          P.LedgerRead(_) | P.EpochPrecedes(_, _) | P.LeiosHeaderUnread(_) |
          P.HeaderProtocolMismatch(_, _) =>
        None

  /** Whether the reference has the failure and refuses the header for it. */
  private def ofHeader(error: PraosError): Boolean = error match
    case PraosError.IssuerWithoutStake(_) | PraosError.UnregisteredPool(_) |
        PraosError.VrfKeyMismatch(_, _, _) | PraosError.NotElected(_, _) =>
      true
    case PraosError.VrfRejected(result) => ofHeader(result)
    case PraosError.OCert(e)            => ofHeader(e)
    case PraosError.WrongState(_) | PraosError.Vocabulary(_) | PraosError.VrfInput(_) |
        PraosError.LeaderThreshold(_) =>
      false

  private def ofHeader(error: TPraosError): Boolean = error match
    case TPraosError.VrfKeyUnknown(_) | TPraosError.VrfKeyWrong(_) |
        TPraosError.LeaderValueTooBig(_) | TPraosError.NotActiveOverlaySlot(_) |
        TPraosError.UnknownGenesisKey(_) | TPraosError.WrongGenesisColdKey(_, _) |
        TPraosError.WrongGenesisVrfKey(_, _) =>
      true
    case TPraosError.BadNonceVrf(result)  => ofHeader(result)
    case TPraosError.BadLeaderVrf(result) => ofHeader(result)
    case TPraosError.OCert(e)             => ofHeader(e)
    case TPraosError.WrongState(_) | TPraosError.Vocabulary(_) | TPraosError.LeaderThreshold(_) =>
      false

  /** A decoded header's keys, signatures and counters have their widths, so a verifier that names a
    * wrong one, or a missing part, tells of this build.
    */
  private def ofHeader(error: OCertError): Boolean = error match
    case OCertError.KesPeriodOutsideWindow(_, _, _) | OCertError.KesSignatureRejected |
        OCertError.OpCertSignatureRejected | OCertError.NoCounter(_) |
        OCertError.CounterTooSmall(_, _) | OCertError.CounterOutOfRange(_, _) =>
      true
    case OCertError.KesFailure(_) | OCertError.OpCertFailure(_) => false

  /** Below decoder version 12 a header decodes with an output of any length, and a wrong one is a
    * bad proof (`verifyCertified`). Its key and its proof have their widths, and the slot and the
    * nonce of the input are not the header's to get wrong.
    */
  private def ofHeader(result: Vrf.Result): Boolean = result match
    case Vrf.Result.ProofRejected(_) | Vrf.Result.OutputMismatch => true
    case Vrf.Result.Malformed(cause) =>
      cause match
        case Vrf.Failure.ClaimedOutputLength(_) => true
        case Vrf.Failure.Envelope(_) | Vrf.Failure.MissingSlot | Vrf.Failure.MissingNonce |
            Vrf.Failure.MissingInput | Vrf.Failure.MissingNonceHash |
            Vrf.Failure.SlotOutOfRange(_) | Vrf.Failure.NonceHashLength(_) |
            Vrf.Failure.MissingClaimedOutput | Vrf.Failure.InternalFailure(_) =>
          false
    case Vrf.Result.InternalFailure(_) | Vrf.Result.PrimitiveContractViolation(_) |
        Vrf.Result.VerifiedCertificate(_) =>
      false

  /** What bytes that were not read say of the header: the reference's refusal too, unless a limit
    * of this build's reader caused it.
    */
  def unread(error: ChainError): Either[NoVerdict, HeaderVerdict] =
    limit(error).map(NoVerdict.Unreadable(_)).toLeft(HeaderVerdict.Malformed(error))

  /** The limit under `error`, if it is one. A header's reader reads its bytes once, so no other
    * decoding error wraps one.
    */
  private def limit(error: ChainError): Option[Cbor.Error] = error match
    case ChainError.Decode(_, LedgerDecodeError.Syntax(cause)) => Some(cause).filter(isLimit)
    case ChainError.Decode(_, LedgerDecodeError.Protocol(ProtocolError.Codec(cause))) =>
      Some(cause).filter(isLimit)
    case _ => None

  private def isLimit(error: Cbor.Error): Boolean = error match
    case Cbor.Error.StackExhausted | Cbor.Error.DetachedRecord(_) | Cbor.Error.InvalidLimits |
        Cbor.Error.InputLimitExceeded | Cbor.Error.ItemLimitExceeded |
        Cbor.Error.DepthLimitExceeded | Cbor.Error.OutputLimitExceeded |
        Cbor.Error.StringLimitExceeded | Cbor.Error.MapPairLimitExceeded =>
      true
    case Cbor.Error.UnexpectedEnd | Cbor.Error.InvalidAdditionalInformation(_) |
        Cbor.Error.TruncatedString | Cbor.Error.InvalidUtf8 | Cbor.Error.InvalidStringChunk |
        Cbor.Error.UnmatchedMapKey | Cbor.Error.UnsupportedSimpleValue(_) |
        Cbor.Error.InvalidSimpleValue(_) | Cbor.Error.TrailingBytes |
        Cbor.Error.ArgumentOutOfRange(_) | Cbor.Error.NonNegativeNInt(_) |
        Cbor.Error.InvalidUnicode =>
      false
