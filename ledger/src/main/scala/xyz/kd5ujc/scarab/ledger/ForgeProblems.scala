// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import xyz.kd5ujc.scarab.codec.{Bytes, Cbor as BinaryCbor, Value}
import xyz.kd5ujc.scarab.crypto.vrf.Draft03Prover
import xyz.kd5ujc.scarab.ledger.json.{JsonKind, NativeJson}
import xyz.kd5ujc.scarab.ledger.state.{MirrorError, VocabError}
import xyz.kd5ujc.scarab.ledger.rules.TickFailure
import xyz.kd5ujc.scarab.protocol.Era

/** Why a key file, or the content of one, is refused.
  *
  * The cases for a file's content (`Json` to `ExpectedByteString`, and `CertificateEnvelope` to
  * `NotUtf8`) can hold none of it, since any part of a key file can be a key's: only categories,
  * fields, positions, lengths and the names of known envelope types. The causes of the JSON, hex
  * and CBOR readers, which quote what they refuse, are therefore turned into [[KeyJsonProblem]],
  * [[KeyHexProblem]] and [[KeyCborProblem]]. `Vrf` and `Bls` keep the crypto's typed cause, which
  * names lengths and checks and no bytes. `Io`, `OtherPermissions` and `InstanceLocked` are about
  * the file and not its content, and `Io` keeps its cause, by which a reload is decided.
  */
enum ForgeKeyProblem:
  case Json(cause: KeyJsonProblem)
  case Field(field: EnvelopeField, cause: KeyFieldProblem)
  case Hex(cause: KeyHexProblem)

  /** The envelope is of another type: `actual`, if that is a type the tools write. */
  case EnvelopeType(expected: KeyEnvelopeType, actual: Option[KeyEnvelopeType])
  case Cbor(cause: KeyCborProblem)
  case ExpectedByteString(actual: KeyShape)
  case Vrf(cause: Draft03Prover.Failure)

  /** A voting key of `--shelley-bls-key` is not a BLS12-381 scalar of the group. */
  case Bls(cause: xyz.kd5ujc.scarab.crypto.bls.BlsError)
  case CertificateEnvelope(actual: KeyShape)
  case CertificateFields(actual: KeyShape)
  case FixedBytes(expected: Int, actual: KeyShape)
  case UnsignedInteger(actual: KeyShape)

  /** The file's bytes are not UTF-8: its content, which no key file has, and not a failure to read
    * it (`Io`).
    */
  case NotUtf8(cause: java.nio.charset.MalformedInputException)
  case Io(cause: Throwable)

  /** The file gives its "other" class some access (`mode & 0o007 != 0`): refused, as
    * `checkVRFFilePermissions` refuses it for the VRF key (cardano-node 11.1.3, `Cardano.Node.Run`,
    * `OtherPermissionsExist`).
    */
  case OtherPermissions(mode: Int)

  /** Another running node holds the single-instance lock of the KES key file. */
  case InstanceLocked(lock: String)

  def message: String = this match
    case Json(cause)         => cause.message
    case Field(field, cause) => s"${field.key}: ${cause.message}"
    case Hex(cause)          => s"${EnvelopeField.CborHex.key}: ${cause.message}"
    case EnvelopeType(expected, actual) =>
      s"expected an envelope of type ${expected.text}, found ${actual.fold("another type")(_.text)}"
    case Cbor(cause) => s"${EnvelopeField.CborHex.key} is not one CBOR item: ${cause.text}"
    case OtherPermissions(mode) =>
      s"has \"other\" file permissions (mode ${ForgeKeyProblem.octal(mode)}); remove all \"other\" file permissions"
    case InstanceLocked(lock) =>
      s"another instance holds the key lock $lock; stop it, or start this node with --key-lock off"
    case other => other.toString

object ForgeKeyProblem:
  /** The permission bits of a mode as three octal digits. */
  def octal(mode: Int): String = "%03o".format(mode & 0x1ff)

/** The members of a text envelope that are read. */
enum EnvelopeField(val key: String):
  case Type extends EnvelopeField("type")
  case CborHex extends EnvelopeField("cborHex")

/** The envelope types a pool's operator meets, as the tools write them (cardano-keys 112953f2
  * `cardano-keys/test/Test/Cardano/Keys/Serialisation.hs:114-163`): the four the node reads, and
  * those most easily given in their place, which a refusal can name because it matched the whole
  * name.
  */
enum KeyEnvelopeType(val text: String):
  case VrfSigningKey extends KeyEnvelopeType("VrfSigningKey_PraosVRF")
  case KesSigningKey extends KeyEnvelopeType("KesSigningKey_ed25519_kes_2^6")
  case OperationalCertificate extends KeyEnvelopeType("NodeOperationalCertificate")
  case BlsSigningKey
      extends KeyEnvelopeType("BlsSigningKey_bls12-381-BLS-Signature-Minimal-Signature-Size")

  /** The BLS signing key's type as the releases before the Leios testnet's spell it (cardano-base
    * 060819b5 and c42ce806
    * `cardano-crypto-class/src/Cardano/Crypto/DSIGN/BLS12381/Internal.hs:138`): not read, as the
    * Leios testnet's node does not read it.
    */
  case BlsSigningKeyMisspelt
      extends KeyEnvelopeType("BlsSigningKey_bls12-381-BLS-Signature-Mininimal-Signature-Size")
  case VrfVerificationKey extends KeyEnvelopeType("VrfVerificationKey_PraosVRF")
  case KesVerificationKey extends KeyEnvelopeType("KesVerificationKey_ed25519_kes_2^6")
  case BlsVerificationKey
      extends KeyEnvelopeType("BlsVerificationKey_bls12-381-BLS-Signature-Minimal-Signature-Size")
  case StakePoolSigningKey extends KeyEnvelopeType("StakePoolSigningKey_ed25519")
  case StakePoolVerificationKey extends KeyEnvelopeType("StakePoolVerificationKey_ed25519")
  case IssueCounter extends KeyEnvelopeType("NodeOperationalCertificateIssueCounter")

/** Why a key file is not the JSON of an envelope, without any of its text. */
enum KeyJsonProblem:
  /** Not JSON from the offset `at` on, in bytes. */
  case Syntax(fault: KeyJsonFault, at: Int)

  /** Input other than white space after the value. */
  case TrailingInput

  /** JSON, but no object where an envelope is. */
  case NotAnEnvelope(found: JsonKind)

  /** JSON, but neither an envelope nor an array of them, the two forms of a BLS key file. */
  case NotEnvelopes(found: JsonKind)

  def message: String = this match
    case Syntax(fault, at)    => s"not JSON: ${fault.message}, at byte $at"
    case TrailingInput        => "not JSON: input after the value"
    case NotAnEnvelope(found) => s"expected a text envelope, a JSON object, found $found"
    case NotEnvelopes(found) =>
      s"expected a text envelope, a JSON object, or an array of them, found $found"

/** The faults of [[NativeJson.Error]] without the bytes that error shows. */
enum KeyJsonFault:
  case EndOfInput(expected: NativeJson.Expected)
  case Unexpected(expected: NativeJson.Expected)
  case StringEnd, StringControl, InvalidUtf8, NumberEnd, NumberCharacter, LeadingZero

  def message: String = this match
    case EndOfInput(expected) => s"the input ends, expecting ${expected.text}"
    case Unexpected(expected) => s"expecting ${expected.text}"
    case StringEnd            => "the input ends in a string"
    case StringControl        => "a control character in a string"
    case InvalidUtf8          => "invalid UTF-8 in a string"
    case NumberEnd            => "the input ends in a number"
    case NumberCharacter      => "an unexpected character in a number"
    case LeadingZero          => "a number with a leading zero"

object KeyJsonFault:
  def of(error: NativeJson.Error): KeyJsonFault = error match
    case NativeJson.Error.EndOfInput(expected)    => EndOfInput(expected)
    case NativeJson.Error.Unexpected(_, expected) => Unexpected(expected)
    case NativeJson.Error.StringEnd               => StringEnd
    case NativeJson.Error.StringControl           => StringControl
    case NativeJson.Error.InvalidUtf8Stream       => InvalidUtf8
    case NativeJson.Error.NumberEnd               => NumberEnd
    case NativeJson.Error.NumberByte(_)           => NumberCharacter
    case NativeJson.Error.NumberChar(_)           => NumberCharacter
    case NativeJson.Error.LeadingZero             => LeadingZero

/** Why a member of an envelope is not read. */
enum KeyFieldProblem:
  case Missing
  case NotString(found: JsonKind)

  def message: String = this match
    case Missing          => "missing"
    case NotString(found) => s"expected a string, found $found"

/** Why an envelope's `cborHex` is not hex, without the character at fault. */
enum KeyHexProblem:
  case OddLength(length: Int)
  case InvalidCharacter(index: Int)

  def message: String = this match
    case OddLength(length)       => s"hex of an odd number of characters ($length)"
    case InvalidCharacter(index) => s"not hex at character $index"

object KeyHexProblem:
  def of(error: Bytes.HexError): KeyHexProblem = error match
    case Bytes.HexError.OddLength(length)          => OddLength(length)
    case Bytes.HexError.InvalidCharacter(index, _) => InvalidCharacter(index)

/** The failures of the CBOR codec ([[BinaryCbor.Error]]) without the values some of them carry. */
enum KeyCborProblem(val text: String):
  case Truncated extends KeyCborProblem("unexpected end of input")
  case TrailingBytes extends KeyCborProblem("trailing bytes after the item")
  case ReservedInformation
      extends KeyCborProblem("reserved additional information or invalid indefinite item")
  case StringChunk
      extends KeyCborProblem("indefinite strings require definite chunks of the same type")

  /** A string of indefinite length where the key's reader takes a definite one only. */
  case IndefiniteString
      extends KeyCborProblem("an indefinite-length string where a definite one is required")
  case InvalidText extends KeyCborProblem("invalid text")
  case UnmatchedMapKey extends KeyCborProblem("a map has an unmatched key")
  case SimpleValue extends KeyCborProblem("invalid or unsupported simple value")
  case ArgumentRange extends KeyCborProblem("an argument out of its range")
  case LimitExceeded extends KeyCborProblem("larger or deeper than the codec's limits")
  case DetachedRecord extends KeyCborProblem("a detached record out of place")

object KeyCborProblem:
  def of(error: BinaryCbor.Error): KeyCborProblem = error match
    case BinaryCbor.Error.UnexpectedEnd | BinaryCbor.Error.TruncatedString => Truncated
    case BinaryCbor.Error.TrailingBytes                                    => TrailingBytes
    case BinaryCbor.Error.InvalidAdditionalInformation(_)                  => ReservedInformation
    case BinaryCbor.Error.InvalidStringChunk                               => StringChunk
    case BinaryCbor.Error.InvalidUtf8 | BinaryCbor.Error.InvalidUnicode    => InvalidText
    case BinaryCbor.Error.UnmatchedMapKey                                  => UnmatchedMapKey
    case BinaryCbor.Error.UnsupportedSimpleValue(_) | BinaryCbor.Error.InvalidSimpleValue(_) =>
      SimpleValue
    case BinaryCbor.Error.ArgumentOutOfRange(_) | BinaryCbor.Error.NonNegativeNInt(_) =>
      ArgumentRange
    case BinaryCbor.Error.InvalidLimits | BinaryCbor.Error.InputLimitExceeded |
        BinaryCbor.Error.ItemLimitExceeded | BinaryCbor.Error.DepthLimitExceeded |
        BinaryCbor.Error.OutputLimitExceeded | BinaryCbor.Error.StringLimitExceeded |
        BinaryCbor.Error.MapPairLimitExceeded | BinaryCbor.Error.StackExhausted =>
      LimitExceeded
    case BinaryCbor.Error.DetachedRecord(_) => DetachedRecord

enum ForgeAssemblyProblem:
  case Cbor(cause: BinaryCbor.Error)

  /** A held transaction whose parts are not read again. */
  case Envelope(id: Bytes, cause: LedgerDecodeError)

/** A check of the block just built that only a bug of ours can fail. The slot ends without a block,
  * the block's transactions leave the mempool, and the node goes on (owner decision of 2026-11-14,
  * #987). The released reference has no such check: its selection bounds the body, and a block its
  * own rules refuse is traced and its transactions evicted (`TraceForgedInvalidBlock`,
  * ouroboros-consensus 82ecba329 `NodeKernel.hs` 757-787).
  */
enum ForgeDefect:
  /** The body is larger than the maximum, though the transaction selection bounds it. */
  case BodySize(actual: Long, maximum: BigInt)

  /** The block just built does not decode. */
  case BlockDecode(cause: ChainError)

/** Why the forger cannot carry out the certification it decided on: a defect of the node's own,
  * never a verdict on a block. All but [[ClosureRefused]] stop the node, as the reference's `error`
  * does (ouroboros-consensus 2416493b `NodeKernel/Forge.hs`).
  */
enum ForgeCertifyProblem:
  /** A block that certifies would extend genesis (`decideLeiosCertify` 's `error`,
    * `NodeKernel/Forge.hs:366`, ouroboros-consensus 2416493b), unreachable, since the announcing
    * block is the parent.
    */
  case OnGenesis

  /** The parent's hash is not the width of a ranking block's (`toRawHash`,
    * `NodeKernel/Forge.hs:368-370`, ouroboros-consensus 2416493b).
    */
  case TipHashWidth(size: Int)

  /** The certification gap of the parent's parameters (`getMinCertificationGap`,
    * `Shelley/Ledger/Ledger.hs:969-973`, ouroboros-consensus 2416493b) cannot be computed: a slot
    * length of no millisecond.
    */
  case Gap(cause: Praos2Defect)

  /** The certified endorser block's closure does not apply to the parent (`applyEndorserBlock`,
    * `NodeKernel/Forge.hs:661`, ouroboros-consensus ee9649b0): the forger makes an ordinary block,
    * which certifies nothing. The reference's application gives no such refusal: it validates no
    * transaction, and throws `InvalidEndorserBlockReferences` where the references are not the ones
    * announced (cardano-ledger 8261c3ff
    * `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Block.hs:139-171`).
    */
  case ClosureRefused(eb: xyz.kd5ujc.scarab.protocol.EbHash, failure: BlockFailure)

/** Why validating the header of a block just forged came to no verdict on it. The slot ends without
  * the block: a peer that meets a header it cannot accept disconnects. In the reference the
  * validation gives a verdict or throws (`validateHeader`, `NodeKernel/Forge.hs:405-412`,
  * ouroboros-consensus ee9649b0), on a view it has in hand.
  */
enum ForgeHeaderProblem:
  /** A crypto provider failed while it verified the header. */
  case Unverifiable(cause: ProviderDefect)

  /** The ledger view of the block's slot cannot be forecast from its predecessor. */
  case Unforecast(slot: BigInt)

  /** A defect of the node's own state or configuration. */
  case Undecided(cause: HeaderDefect)

  /** The rules threw: a defect of theirs. */
  case Defect(cause: Throwable)

enum ForgeLedgerProblem:
  case Vocabulary(cause: VocabError)
  case Tick(cause: TickFailure)
  case EpochPrecedes(epoch: BigInt, ledgerEpoch: BigInt)

enum ForgeProtocolProblem:
  case ForecastEraMismatch(forecast: Era, ticked: Era)
  case Version(actual: BigInt)
  case LeftConway

  /** A Dijkstra state ticked out of Dijkstra, the last era of the Leios build: a defect. */
  case LeftDijkstra
  case InByron
  case Earlier(era: Era)
  case Mirror(cause: MirrorError)

  /** The parameters in force of a Conway state do not read into Conway's types, which only a
    * damaged state gives.
    */
  case EarlierParams(era: Era, cause: xyz.kd5ujc.scarab.ledger.era.PParamsError)
  case ConwayParams(cause: xyz.kd5ujc.scarab.ledger.era.PParamsError)

/** Describe malformed key fields without retaining their contents: a simple value's number and a
  * tag's are content too.
  */
enum KeyShape:
  case Unsigned, Negative, Text, Boolean, Float, Null, Simple, Tag
  case Bytes(length: Int)
  case Array(length: Int)
  case Map(length: Int)

object KeyShape:
  def of(value: Value): KeyShape = value match
    case Value.UInt(_)           => KeyShape.Unsigned
    case Value.NInt(_)           => KeyShape.Negative
    case Value.ByteString(bytes) => KeyShape.Bytes(bytes.size)
    case Value.Text(_)           => KeyShape.Text
    case Value.Bool(_)           => KeyShape.Boolean
    case Value.Float(_, _)       => KeyShape.Float
    case Value.Null              => KeyShape.Null
    case Value.Simple(_)         => KeyShape.Simple
    case Value.Arr(items)        => KeyShape.Array(items.size)
    case Value.Map(items)        => KeyShape.Map(items.size)
    case Value.Tag(_, _)         => KeyShape.Tag
