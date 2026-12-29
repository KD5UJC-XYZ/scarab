// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import cats.Show
import cats.syntax.show.*
import xyz.kd5ujc.scarab.codec.DomainError
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Value}
import xyz.kd5ujc.scarab.ledger.byron.{ByronVersion, DelegationError}
import xyz.kd5ujc.scarab.protocol.{DijkstraNotYet, ReferenceBuild}

/** Failures while reading ledger values. A [[DecodeSite]] identifies the place; cases identify
  * failures.
  */
enum LedgerDecodeError extends DomainError:
  case Protocol(cause: xyz.kd5ujc.scarab.protocol.ProtocolError)
  case Transaction(id: xyz.kd5ujc.scarab.codec.Bytes, cause: LedgerDecodeError)
  case Syntax(cause: Cbor.Error)
  case Expected(site: DecodeSite, expected: LedgerDecodeError.Shape, actual: Value)
  case ExpectedTag(site: DecodeSite, expected: BigInt, actual: Value)
  case ByteLength(site: DecodeSite, expected: Int, actual: Int)
  case ArrayLength(site: DecodeSite, expected: Int, actual: Int)

  /** A transaction output in none of the forms the era reads ([[TxOut.Forms]]). */
  case OutputForm(forms: TxOut.Forms, actual: Value)
  case Empty(site: DecodeSite)
  case MissingField(site: DecodeSite, field: DecodeSite)
  case UnknownFields(site: DecodeSite, fields: Set[Int])

  /** Required keys of a sparse record that are absent (`decodeSparseKeyed`, `Decoder.hs:1243-1254`,
    * cardano-ledger 9df9f98c).
    */
  case MissingKeys(site: DecodeSite, keys: Set[Int])

  /** A key of a sparse record that names no field of it (`invalidKey`, `Coders.hs`). */
  case UnknownKey(site: DecodeSite, key: BigInt)
  case DuplicateKey(site: DecodeSite)

  /** A refusal of the era types' parameter codecs ([[xyz.kd5ujc.scarab.ledger.era.PParams]]) that
    * names more than these cases do.
    */
  case PParamsCodec(cause: xyz.kd5ujc.scarab.ledger.era.PParamsDecodeError)
  case UnsupportedCostModelLanguage(language: Int)

  /** A Plutus script of a language newer than the era's (`eraUnsupportedLanguage`, cardano-ledger
    * f649f975 `Alonzo/Scripts.hs:738-741`): `newest` is the era's `eraMaxLanguage`.
    */
  case UnsupportedLanguage(language: ScriptKind, newest: ScriptKind)
  case CostModelLength(language: Int, expected: Int, actual: Int)
  case DuplicateElement(site: DecodeSite)
  case Zero(site: DecodeSite)
  case IndefiniteLength(site: DecodeSite)

  /** A detached record ([[xyz.kd5ujc.scarab.codec.Node.isDetached]]) where a list that is not a
    * `RecD` record is read ([[CborRead.array]]).
    */
  case DetachedList(site: DecodeSite)

  /** The relays of a pool registration, read with the body (`PoolRelays.fromBody`). */
  case PoolRelay(cause: PoolRelayError)

  /** Text longer than its field takes, in bytes of UTF-8 (`textSizeN`, `BaseTypes.hs:644-656`,
    * cardano-ledger f649f975).
    */
  case TextTooLong(site: DecodeSite, limit: Int, actual: Int)
  case ZeroDenominator(site: DecodeSite)

  /** A tag 30 a `BoundedRatio` field refuses (`boundRational`: `fromRationalBoundedRatio` and
    * `fromRatioBoundedRatio`, `BaseTypes.hs:349-379`, cardano-ledger 29a7d656), with what is known
    * of its value ([[LedgerDecodeError.OutOfBounds]]).
    */
  case RationalOutOfBounds(site: DecodeSite, value: LedgerDecodeError.OutOfBounds)

  case UnknownTag(site: DecodeSite, tag: BigInt)
  case TaggedArity(site: DecodeSite, tag: BigInt, actual: Int)
  case AtMostOne(site: DecodeSite, actual: Int)
  case NumberOutOfRange(site: DecodeSite, value: BigInt, minimum: BigInt, maximum: BigInt)
  case AddressLength(site: DecodeSite, expected: Int, actual: Int)
  case AddressHeader(actual: Int)
  case RewardAccountHeader(actual: Int)
  case Pointer(cause: Ptr.Failure)

  /** An asset name over 32 bytes (`DecCBOR AssetName`,
    * `eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs`): under `Leios` (`8261c3ff`, rc-2026w51),
    * `mkAssetName` fails with `"AssetName exceeds 32 bytes: "` and the name in lowercase hex; under
    * `Release11_1` (`f649f975`) and `Release11_2` (`29a7d656`), `DecCBOR AssetName` raises
    * `DecoderErrorCustom "asset name exceeds 32 bytes:"` and the name in lowercase hex.
    */
  case AssetNameLength(site: DecodeSite, name: Bytes, build: ReferenceBuild)
  case ZeroQuantity(site: DecodeSite)
  case MultiAssetNotAllowed(site: DecodeSite)
  case MultiAssetTooBig(site: DecodeSite, assets: Int, policies: Int)
  case NativeScript(cause: xyz.kd5ujc.scarab.ledger.NativeScript.DecodeError)
  case Voting(cause: VotingProcedures.DecodeError)
  case Version(cause: ByronVersion.Error)
  case Delegation(cause: DelegationError)
  case CrcMismatch(expected: BigInt, actual: BigInt)
  case EmptyInputsOrOutputs
  case DuplicateGenesisAddress

  case ByronLayout
  case ByronBlockUnexpected
  case BodyWitnessCount(bodies: Int, witnesses: Int)
  case TransactionIndex(actual: Value, bound: Int)

  /** More transactions than a `TxIx` numbers, in a Dijkstra block body or an endorser block's
    * references (`guardMaxTxsPerBlock`, cardano-ledger 89d02d31 `eras/dijkstra/impl/src/Cardano/
    * Ledger/Dijkstra/BlockBody/Internal.hs:221-230`).
    */
  case TransactionCount(actual: Int, limit: Int)

  /** An index of a block body's invalid transactions that is not greater than the one before it.
    * The reference has no decoder failure for this list: `alignedValidFlags`
    * (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/BlockBody/Internal.hs:278-286`, cardano-ledger
    * f649f975) calls `Seq.replicate` with the count `index - previous - 1`, and `Data.Sequence`
    * (containers 0.7) calls `error` for a negative count, so an `ErrorCall` is thrown while the
    * block body is decoded. Scarab refuses the block body here, as a decoder failure.
    */
  case InvalidTransactionOrder(previous: Int, index: Int)

  /** A certificate tag Conway's decoder reads only to fail it: genesis delegation (5) and moving
    * instantaneous rewards (6) "are no longer supported" (`decCBOR` of `ConwayTxCert`,
    * `eras/conway/impl/src/Cardano/Ledger/Conway/TxCert.hs:674-681`, cardano-ledger f649f975).
    */
  case RetiredCertificate(certificate: LedgerDecodeError.Retired)

  case LeiosCertificate(cause: xyz.kd5ujc.scarab.crypto.bls.BlsError)

  /** A part of the Dijkstra era this build does not decode yet. */
  case NotYet(part: DijkstraNotYet)

  /** A submitted Dijkstra transaction whose validity flag is `false`: the flag may only be supplied
    * as `true` outside a block (`decodeDijkstraTopTx`,
    * `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Tx.hs:152-169`, cardano-ledger 9df9f98c).
    */
  case InvalidFlagSubmitted

  /** A datum, a redeemer's data or an inline datum that is not Plutus `Data` as Plutus's
    * `decodeData` reads it (#721).
    */
  case PlutusData(site: DecodeSite, cause: xyz.kd5ujc.scarab.plutus.PlutusData.DecodeError)

  def message: String = this match
    case Syntax(cause)               => cause.message
    case Protocol(cause)             => cause.message
    case Transaction(id, cause)      => s"tx ${id.hex.take(16)}: ${cause.message}"
    case Expected(site, expected, _) => s"${site.show}: expected $expected"
    case ExpectedTag(site, tag, _)   => s"${site.show}: expected tag $tag"
    case NativeScript(cause)         => cause.message
    case PlutusData(site, cause)     => s"${site.show}: not Plutus Data ($cause)"
    case Voting(cause)               => cause.message
    case Version(cause)              => cause.message
    case Delegation(cause)           => cause.message
    case _                           => this.show

  /** The rendering of [[Show]], so that a cause wrapped by another error, or logged, shows the
    * sites by their labels and not by the name of the Scala value.
    */
  override def toString: String = this.show

object LedgerDecodeError:
  /** The case and its fields as a case class renders them, except that a site is shown by its label
    * ([[DecodeSite]]) and a Byron genesis key by its key. The errors that carry a
    * [[LedgerDecodeError]] ([[LedgerDecodeError.NativeScript]], [[LedgerDecodeError.Voting]]) are
    * rendered the same way.
    */
  given Show[LedgerDecodeError] = Show.show(repr)

  /** The era-typed transaction decoders of Shelley to Conway ([[era.shelley.ShelleyTx]],
    * [[era.conway.ConwayTx]], [[era.EraTx]]) are what the ledger rules consume, and no rule of
    * Dijkstra reads them: a Dijkstra transaction is decoded by Dijkstra's era decoder
    * ([[era.dijkstra.DijkstraTx]]), and read into those types it is refused ([[NotYet]] of the
    * rules). One of any other era is read on.
    */
  def implemented(era: xyz.kd5ujc.scarab.protocol.Era): Either[LedgerDecodeError, Unit] =
    Either.cond(
      era != xyz.kd5ujc.scarab.protocol.Era.Dijkstra,
      (),
      NotYet(DijkstraNotYet.Rules)
    )

  // `mkAssetName` (`cardano-ledger` 8261c3ff `Mary/Value.hs:134`) formats `"AssetName exceeds 32 bytes: "`
  // followed by `show (BS16.encode ...)` (double-quoted lowercase hex). Releases 11.1 (`f649f975`
  // `Mary/Value.hs:132`) and 11.2 (`29a7d656` `Mary/Value.hs:137`) raise
  // `DecoderErrorCustom "asset name exceeds 32 bytes:" (assetNameToTextAsHex ...)`, rendered by
  // `cardano-binary` (`cardano-base` 060819b5 `FromCBOR.hs:135-144`) as
  // `"An error occured while decoding asset name exceeds 32 bytes:.\nError: <hex>"`.
  private def assetNameDiagnostic(name: Bytes, build: ReferenceBuild): String = build match
    case ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
      s"""AssetName exceeds 32 bytes: "${name.hex}""""
    case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 =>
      s"An error occured while decoding asset name exceeds 32 bytes:.\nError: ${name.hex}"

  private def repr(x: Any): String = x match
    case site: DecodeSite            => site.show
    case AssetNameLength(_, name, b) => assetNameDiagnostic(name, b)
    // `guardMaxTxsPerBlock` (`Dijkstra/BlockBody/Internal.hs:221-230`, cardano-ledger 89d02d31)
    case TransactionCount(n, limit) => s"Number of transactions $n exceeded $limit"
    case e: (LedgerDecodeError | xyz.kd5ujc.scarab.ledger.NativeScript.DecodeError |
          VotingProcedures.DecodeError | xyz.kd5ujc.scarab.ledger.era.PParamsDecodeError) =>
      fields(e)
    case other => other.toString

  private def fields(e: Product): String =
    if e.productArity == 0 then e.productPrefix
    else e.productIterator.map(repr).mkString(s"${e.productPrefix}(", ",", ")")

  enum Shape:
    case Unsigned, Integer, Bytes, Text, Boolean, Null, Array, Map, ArrayOrMap, Metadatum

  /** The value of a refused rational ([[RationalOutOfBounds]]). The reference's refusal shows the
    * reduced value (`DecoderErrorCustom "BoundedRatio" (show r)`, `BaseTypes.hs:398-402`,
    * cardano-ledger 29a7d656). Scarab keeps it when its numerator's magnitude and its denominator
    * are below 2^64. Of any other, only the lengths of its components as written are kept: it is
    * refused once a bounded reduction shows that it does not fit ([[CborRead.ratio]]), which may be
    * before its reduced value is known.
    */
  enum OutOfBounds:
    /** The reduced value: negative, or outside the field's interval. */
    case Reduced(value: xyz.kd5ujc.scarab.codec.Rational)

    /** A value whose reduced numerator's magnitude or denominator is 2^64 or more: the bit lengths
      * of its numerator's magnitude and of its denominator's, as written.
      */
    case Wide(numeratorBits: Int, denominatorBits: Int)

  /** The certificates of Shelley to Babbage that Conway's decoder refuses ([[RetiredCertificate]]),
    * by tag.
    */
  enum Retired(val tag: Int):
    case GenesisDelegation extends Retired(5)
    case MoveInstantaneousRewards extends Retired(6)
