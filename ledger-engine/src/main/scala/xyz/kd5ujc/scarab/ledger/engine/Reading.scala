// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.engine

import scala.annotation.tailrec
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor}
import xyz.kd5ujc.scarab.crypto.bls.BlsError
import xyz.kd5ujc.scarab.ledger.{
  LedgerDecodeError,
  NativeScript,
  PoolRelayError,
  TransactionDecodeProblem,
  VotingProcedures
}
import xyz.kd5ujc.scarab.ledger.era.{EraTxError, SubmittedTx}
import xyz.kd5ujc.scarab.plutus.PlutusData
import xyz.kd5ujc.scarab.protocol.{DijkstraNotYet, ProtocolError}

/** What bytes that were not read say of the transaction. */
private[engine] object Reading:
  /** A refusal of the reader: the reference's too ([[TxVerdict.Malformed]]), unless a limit of this
    * build's reader caused it, or the bytes decode and only the era's types do not hold them.
    */
  def unread(cause: SubmittedTx.Unread): Either[NoVerdict, TxVerdict] = cause match
    case SubmittedTx.Unread.Syntax(e) =>
      limited(limitOf(e))(TransactionDecodeProblem.Syntax(e))
    case SubmittedTx.Unread.InEra(_, EraTxError.Decode(e)) =>
      undecoded(e)
    case SubmittedTx.Unread.InEra(id, other) => inEra(id, other)

  /** The same of an error of the era's types, with the id of the body where it was read. */
  def inEra(id: Option[Bytes], cause: EraTxError): Either[NoVerdict, TxVerdict] = cause match
    case EraTxError.Decode(e) => undecoded(e)
    case other @ (EraTxError.NotInEra(_) | EraTxError.NoDelegatee | EraTxError.Vocab(_) |
        EraTxError.PParams(_) | EraTxError.ScriptsReadAgain | EraTxError.OtherLevel |
        EraTxError.WitnessDataReadAgain | EraTxError.StoredOutputDiffers |
        EraTxError.TranslationReadBack(_)) =>
      Left(NoVerdict.Projection(id, other))

  private def undecoded(e: LedgerDecodeError): Either[NoVerdict, TxVerdict] =
    votingKeyDefect(e)
      .map(cause => NoVerdict.Defect(RuleDefect.VotingKey(cause)))
      .toLeft(())
      .flatMap(_ => limited(limitOf(e))(TransactionDecodeProblem.Ledger(e)))

  /** What is under `error` of a pool's voting key or its proof and is not that the bytes are none,
    * which the reference's decoder says too.
    */
  @tailrec private def votingKeyDefect(error: LedgerDecodeError): Option[BlsError] = error match
    case LedgerDecodeError.Transaction(_, cause) => votingKeyDefect(cause)
    case LedgerDecodeError.LeiosCertificate(cause) =>
      cause match
        case BlsError.WrongLength(_, _, _) | BlsError.NotCompressed(_) |
            BlsError.MalformedPoint(_) | BlsError.NotInSubgroup(_) | BlsError.Infinity(_) =>
          None
        case BlsError.InvalidScalar | BlsError.KeyForgotten | BlsError.EmptyAggregate |
            BlsError.AggregateIsInfinity(_) | BlsError.SignatureInvalid |
            BlsError.ProofOfPossessionInvalid | BlsError.Backend(_) | BlsError.SeatOutOfRange(_) |
            BlsError.CommitteeTooLarge(_) | BlsError.NoSigners | BlsError.SignerNotInCommittee(_) |
            BlsError.SeatHasNoKey(_) | BlsError.MalformedCbor(_) =>
          Some(cause)
    case _ => None

  private def limited(limit: Option[ReaderLimit])(
      problem: TransactionDecodeProblem
  ): Either[NoVerdict, TxVerdict] =
    limit
      .map(NoVerdict.Unreadable(_))
      .toLeft(TxVerdict.Malformed(MalformedTx.Undecodable(problem)))

  /** The limit of the CBOR reader that `error` is, if it is one: the reference's decoder counts no
    * items, bytes or nesting ([[Cbor.Limits.Unbounded]]). A count or a length past the reader's is
    * none, as the reader has no bound here but the greatest size of an input: the bytes cannot hold
    * what they declare, and the reference's decoder comes to their end.
    */
  def limitOf(error: Cbor.Error): Option[ReaderLimit] = error match
    case Cbor.Error.StackExhausted         => Some(ReaderLimit.Stack)
    case Cbor.Error.DetachedRecord(offset) => Some(ReaderLimit.DetachedRecord(offset))
    case budget @ (Cbor.Error.InvalidLimits | Cbor.Error.InputLimitExceeded |
        Cbor.Error.DepthLimitExceeded | Cbor.Error.OutputLimitExceeded) =>
      Some(ReaderLimit.Budget(budget))
    case Cbor.Error.ItemLimitExceeded | Cbor.Error.MapPairLimitExceeded |
        Cbor.Error.StringLimitExceeded =>
      None
    case Cbor.Error.UnexpectedEnd | Cbor.Error.InvalidAdditionalInformation(_) |
        Cbor.Error.TruncatedString | Cbor.Error.InvalidUtf8 | Cbor.Error.InvalidStringChunk |
        Cbor.Error.UnmatchedMapKey | Cbor.Error.UnsupportedSimpleValue(_) |
        Cbor.Error.InvalidSimpleValue(_) | Cbor.Error.TrailingBytes |
        Cbor.Error.ArgumentOutOfRange(_) | Cbor.Error.NonNegativeNInt(_) |
        Cbor.Error.InvalidUnicode =>
      None

  /** The limit of this build's reader under `error`, if there is one: a refusal of the ledger's
    * decoders wraps that of the bytes it read again.
    */
  @tailrec def limitOf(error: LedgerDecodeError): Option[ReaderLimit] =
    import LedgerDecodeError as D
    error match
      case D.Syntax(cause)                                                => limitOf(cause)
      case D.Protocol(ProtocolError.Codec(cause))                         => limitOf(cause)
      case D.PlutusData(_, PlutusData.DecodeError.Syntax(cause))          => limitOf(cause)
      case D.Transaction(_, cause)                                        => limitOf(cause)
      case D.NativeScript(NativeScript.DecodeError.Malformed(cause))      => limitOf(cause)
      case D.Voting(VotingProcedures.DecodeError.InvalidStructure(cause)) => limitOf(cause)
      case D.PoolRelay(PoolRelayError.NotCbor(cause))                     => limitOf(cause)
      case D.NotYet(part: DijkstraNotYet) => Some(ReaderLimit.NotYet(part))
      case D.Protocol(_) | D.PlutusData(_, _) | D.NativeScript(_) | D.Voting(_) | D.PoolRelay(_) |
          D.Expected(_, _, _) | D.ExpectedTag(_, _, _) | D.ByteLength(_, _, _) |
          D.ArrayLength(_, _, _) | D.OutputForm(_, _) | D.Empty(_) | D.MissingField(_, _) |
          D.UnknownFields(_, _) | D.MissingKeys(_, _) | D.UnknownKey(_, _) | D.DuplicateKey(_) |
          D.PParamsCodec(_) | D.UnsupportedCostModelLanguage(_) | D.UnsupportedLanguage(_, _) |
          D.CostModelLength(_, _, _) | D.DuplicateElement(_) | D.Zero(_) | D.IndefiniteLength(_) |
          D.DetachedList(_) | D.TextTooLong(_, _, _) | D.ZeroDenominator(_) |
          D.RationalOutOfBounds(_, _) | D.UnknownTag(_, _) | D.TaggedArity(_, _, _) |
          D.AtMostOne(_, _) | D.NumberOutOfRange(_, _, _, _) | D.AddressLength(_, _, _) |
          D.AddressHeader(_) | D.RewardAccountHeader(_) | D.Pointer(_) |
          D.AssetNameLength(_, _, _) | D.ZeroQuantity(_) | D.MultiAssetNotAllowed(_) |
          D.MultiAssetTooBig(_, _, _) | D.Version(_) | D.Delegation(_) | D.CrcMismatch(_, _) |
          D.EmptyInputsOrOutputs | D.DuplicateGenesisAddress | D.ByronLayout |
          D.ByronBlockUnexpected | D.BodyWitnessCount(_, _) | D.TransactionIndex(_, _) |
          D.TransactionCount(_, _) | D.InvalidTransactionOrder(_, _) | D.RetiredCertificate(_) |
          D.LeiosCertificate(_) | D.InvalidFlagSubmitted =>
        None
