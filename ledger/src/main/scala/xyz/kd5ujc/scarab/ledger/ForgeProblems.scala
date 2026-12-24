// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import io.circe.DecodingFailure
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor as BinaryCbor, Value}
import xyz.kd5ujc.scarab.crypto.vrf.Draft03Prover
import xyz.kd5ujc.scarab.ledger.json.NativeJson
import xyz.kd5ujc.scarab.ledger.state.{MirrorError, VocabError}
import xyz.kd5ujc.scarab.ledger.rules.TickFailure
import xyz.kd5ujc.scarab.protocol.Era

enum ForgeKeyProblem:
  /** The file is not JSON, or something follows its value. A key file's reader leaves out of
    * `cause` the text it quotes, which can be a key's.
    */
  case Json(cause: NativeJson.DecodeError)
  case Field(name: String, cause: DecodingFailure)
  case Hex(cause: Bytes.HexError)
  case EnvelopeType(expected: String, actual: String)
  case Cbor(cause: BinaryCbor.Error)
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
    case Json(cause)        => s"not JSON: ${cause.message}"
    case Field(name, cause) => s"$name: ${cause.message}"
    case OtherPermissions(mode) =>
      s"has \"other\" file permissions (mode ${ForgeKeyProblem.octal(mode)}); remove all \"other\" file permissions"
    case InstanceLocked(lock) =>
      s"another instance holds the key lock $lock; stop it, or start this node with --key-lock off"
    case other => other.toString

object ForgeKeyProblem:
  /** The permission bits of a mode as three octal digits. */
  def octal(mode: Int): String = "%03o".format(mode & 0x1ff)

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

/** Describe malformed key fields without retaining their contents. */
enum KeyShape:
  case Unsigned, Negative, Text, Boolean, Float, Null
  case Simple(value: Int)
  case Bytes(length: Int)
  case Array(length: Int)
  case Map(length: Int)
  case Tag(number: BigInt)

object KeyShape:
  def of(value: Value): KeyShape = value match
    case Value.UInt(_)           => KeyShape.Unsigned
    case Value.NInt(_)           => KeyShape.Negative
    case Value.ByteString(bytes) => KeyShape.Bytes(bytes.size)
    case Value.Text(_)           => KeyShape.Text
    case Value.Bool(_)           => KeyShape.Boolean
    case Value.Float(_, _)       => KeyShape.Float
    case Value.Null              => KeyShape.Null
    case Value.Simple(n)         => KeyShape.Simple(n)
    case Value.Arr(items)        => KeyShape.Array(items.size)
    case Value.Map(items)        => KeyShape.Map(items.size)
    case Value.Tag(number, _)    => KeyShape.Tag(number)
