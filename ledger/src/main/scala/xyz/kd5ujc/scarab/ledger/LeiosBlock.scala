// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.crypto.pq.PqObject
import xyz.kd5ujc.scarab.crypto.bls.{
  BlsError,
  CborFault,
  Certificate,
  CertificateSignature,
  Signature,
  Signers
}
import xyz.kd5ujc.scarab.ledger.era.{EraField, EraTxError, PParamsError, Tx, TxLevel}
import xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraTx as EraDijkstraTx
import xyz.kd5ujc.scarab.ledger.state.{Dijkstra, VocabError}
import xyz.kd5ujc.scarab.protocol.{ChainSync, EbHash, Era, HfcHeader, ReferenceBuild}

import Header.{array, bytes, bytesOrObject, fail, headerLimits, optHash, uint}

/** `header_version_info = [highest_supported_major_version, self_reported_software_tag]`: what the
  * Leios header carries where the earlier eras have `protocol_version`. The wire shape of a
  * `ProtVer`, read as `BlockHeaderVersionInfo`: two `Word32`, neither validated
  * (cardano-ledger-core `Block.hs:147-166`, cardano-ledger 9df9f98c; issue 5763 there).
  */
final case class HeaderVersionInfo(highestSupportedMajor: BigInt, softwareTag: BigInt)

/** `eb_references_announcement = [eb_hash, eb_size]`: the ranking block announces the endorser
  * block whose references it commits to (`dijkstra.cddl` 105-108).
  */
final case class EbAnnouncement(hash: EbHash, size: Long)

/** The reference's name of [[EbAnnouncement]]: `EbReferencesAnnouncement`
  * (`libs/cardano-ledger-core/src/Cardano/Ledger/Block.hs:181-189`, cardano-ledger 2db03976), the
  * hash and the size of the endorser block's references a header announces. The ledger state's
  * record of the last one, with the slot and header that made it, is
  * [[xyz.kd5ujc.scarab.ledger.state.EbAnnouncement]] (`State/Leios.hs`).
  */
type EbReferencesAnnouncement = EbAnnouncement

/** The two header fields Leios adds to the Praos header body, after the version info
  * (`cardano-protocol` `Cardano/Protocol/Leios/BlockHeader.hs`, `HeaderBodyRaw`).
  */
final case class LeiosHeaderFields(versionInfo: HeaderVersionInfo, extension: LeiosExtension):
  /** `block_body_contains_leios_cert`; a header without the two fields certifies nothing
    * (`LeiosCertified`, gouroboros 21e6ecb575 `ledger/dijkstra/dijkstra.go:764-778`).
    */
  def blockBodyContainsLeiosCert: Boolean = extension match
    case LeiosExtension.Present(certified, _) => certified
    case LeiosExtension.Absent                => false

  /** `eb_announcement`; a header without the two fields announces nothing (`LeiosAnnouncement`,
    * gouroboros 21e6ecb575 `ledger/dijkstra/dijkstra.go:780-812`).
    */
  def announcement: Option[EbAnnouncement] = extension match
    case LeiosExtension.Present(_, announced) => announced
    case LeiosExtension.Absent                => None

object LeiosHeaderFields:
  /** The fields of a header with the two Leios fields, the form of every reference build. */
  def apply(
      versionInfo: HeaderVersionInfo,
      blockBodyContainsLeiosCert: Boolean,
      announcement: Option[EbAnnouncement]
  ): LeiosHeaderFields =
    LeiosHeaderFields(versionInfo, LeiosExtension.Present(blockBodyContainsLeiosCert, announcement))

/** The two fields Leios appends to a Dijkstra header body, or their absence. The header of every
  * reference build has them, twelve fields ([[LeiosHeader.decode]]). Dingo's post-quantum prototype
  * also reads, and outside its Leios run mode forges, a Dijkstra header with the ten fields of
  * Praos (`decodeDijkstraHeaderBody`, gouroboros 21e6ecb575
  * `ledger/dijkstra/header_body.go:129-163`, from `DijkstraBlockHeader.UnmarshalCBOR`,
  * `ledger/dijkstra/dijkstra.go:648`; `LeiosHeaderExtension`, dingo 615343434b
  * `ledger/forging/builder.go:413-420`, `node_forging.go:713`). Such a header certifies and
  * announces nothing; its hash is the digest of the whole header as it came and its size the length
  * of those bytes, where a header with the fields has the hash and size of
  * [[LeiosHeader.hashedBytes]] (`Hash`, `HeaderSize`, `dijkstra.go:557-585`). The two forms may
  * follow each other on one chain. The ten fields read only under a post-quantum KES signature,
  * which no other network takes (`LeiosHeader.headerBody`).
  */
enum LeiosExtension:
  case Present(blockBodyContainsLeiosCert: Boolean, announcement: Option[EbAnnouncement])
  case Absent

/** The twelve fields of a Leios header body, decoded or to be signed: `HeaderBodyRaw`
  * (`libs/cardano-protocol/src/Cardano/Protocol/Leios/BlockHeader.hs`, cardano-ledger 9df9f98c).
  * [[encode]] is the encoding the reference forges and signs ([[HeaderBodyEncoding.leios]]): the
  * bytes a forger gives the KES key. It is not the signed bytes of a header that was read, whose
  * body may have been written otherwise ([[LeiosHeader.signable]], [[LeiosHeader.signed]]).
  */
final case class LeiosHeaderBody(
    blockNo: BigInt,
    slot: BigInt,
    prevHash: Option[Bytes],
    issuerVkey: Bytes,
    vrfVkey: Bytes,
    vrf: VrfCert,
    bodySize: BigInt,
    bodyHash: Bytes,
    opCert: Header.OpCert,
    leios: LeiosHeaderFields
):
  def encode: Bytes = HeaderBodyEncoding.leios(this)

/** A Leios block header: the Praos header body with `protocol_version` replaced by
  * `header_version_info` and the two Leios fields appended, 12 elements (`dijkstra.cddl` 56-71).
  * The reference is the build of the public Leios testnet (cardano-node b004fe0c, cardano-ledger
  * 9df9f98c, `docs/leios.md` section 1), whose Dijkstra block holds it (`ShelleyProtocolHeader
  * (Praos2 c) = Leios.Header c`, ouroboros-consensus 2416493b
  * `Ouroboros/Consensus/Protocol/Praos2.hs:57`). `raw` is the exact encoding as it came; the block
  * hash is the Blake2b-256 digest of the header body's original bytes and the raw KES signature
  * ([[LeiosHeader.hashed]]), whatever the heads of the outer list and the signature. The KES
  * signature is over `signable`, the header body's original bytes: the body is memoized and
  * `getSignableRepresentation = originalBytes`
  * (`libs/cardano-protocol/src/Cardano/Protocol/Leios/BlockHeader.hs:164-165`).
  */
final case class LeiosHeader(
    raw: Bytes,
    signable: Bytes,
    hash: Bytes,
    blockNo: BigInt,
    slot: BigInt,
    prevHash: Option[Bytes],
    issuerVkey: Bytes,
    vrfVkey: Bytes,
    vrf: VrfCert,
    bodySize: BigInt,
    bodyHash: Bytes,
    opCert: Header.OpCert,
    leios: LeiosHeaderFields,
    kesSignature: Bytes
):
  /** The header as the Praos rules read it: the first ten fields mean what they mean in Babbage and
    * Conway (VRF input, leader value, operational certificate, KES signature over `signable`), so
    * `consensus.Praos` validates it unchanged. Tagged `Era.Conway` because the node has no Dijkstra
    * era (docs/leios.md section 11); the "protocol version" is the version info, which the Praos
    * rules do not read. Not a claim that the block is a Conway block.
    */
  /** The pool that issued the header ([[Header.OpCert.poolOf]]). */
  def issuerHash: Bytes = opCert.poolOf(issuerVkey)

  def praosView: Header.Shelley = viewAs(Era.Conway)

  /** [[dijkstraView]] typed as a [[PraosHeader]] for the shared Praos election and VRF rules. */
  def asPraosHeader: PraosHeader[xyz.kd5ujc.scarab.ledger.state.Dijkstra] =
    PraosHeader.fromValidatedView(this)

  /** The header as the node's readers of a Dijkstra block or ChainSync header hold it
    * ([[Header.fromRaw]], [[Block.Dijkstra]]): the [[praosView]] tagged with its own era, so that
    * the hard-fork combinator's checks see a header of Dijkstra. `signable` stays the body's
    * original bytes and `protocolVersion` holds the version info.
    */
  def dijkstraView: Header.Shelley = viewAs(Era.Dijkstra)

  private def viewAs(era: Era): Header.Shelley =
    Header.Shelley(
      era,
      raw,
      signable,
      hash,
      blockNo,
      slot,
      prevHash,
      issuerVkey,
      vrfVkey,
      HeaderVrf.Praos(vrf),
      bodySize,
      bodyHash,
      opCert,
      (leios.versionInfo.highestSupportedMajor, leios.versionInfo.softwareTag),
      kesSignature
    )

  def point: ChainSync.Point =
    ChainSync.Point.Block(ChainSync.UInt64.saturating(slot), hash)

  /** `headerSize = originalBytesSize` (`libs/cardano-protocol/src/Cardano/Protocol/Leios/
    * BlockHeader.hs:245-246`, cardano-ledger cf400247): the length of the bytes whose digest is
    * [[hash]] ([[LeiosHeader.hashedBytes]]), not of `raw`.
    */
  def size: Int = leios.extension match
    case LeiosExtension.Present(_, _) => LeiosHeader.hashedBytes(signable, kesSignature).size
    case LeiosExtension.Absent        => raw.size

  /** The fields of the header body, without its bytes. */
  def body: LeiosHeaderBody =
    LeiosHeaderBody(
      blockNo,
      slot,
      prevHash,
      issuerVkey,
      vrfVkey,
      vrf,
      bodySize,
      bodyHash,
      opCert,
      leios
    )

object LeiosHeader:
  /** `encCBOR (HeaderRaw body sig)` (`libs/cardano-protocol/src/Cardano/Protocol/Leios/
    * BlockHeader.hs:335-337`, cardano-ledger 9df9f98c): `[header_body, body_signature]`, the header
    * body written as the bytes `kesSignature` signs, and the signature whole (`encodeFixedSized`, a
    * byte string of its 448 bytes). The body is memoized, its encoding its bytes
    * (`encodePreEncoded`), and the KES signature is over them (`getSignableRepresentation =
    * originalBytes`, `:164-165`): `signable` is the bytes the KES key was given, never a body
    * encoded again. For a header that was read, they are its [[LeiosHeader.signable]], which a
    * header body with a non-minimal head or an indefinite list holds as it came and an encoding of
    * its fields would not; for a block being forged, the [[LeiosHeaderBody.encode]] that was
    * signed. The block hash is not of these bytes but of [[hashedBytes]].
    */
  def signed(signable: Bytes, kesSignature: Bytes): Bytes =
    import HeaderBodyEncoding.{bytes as bstr, join, list}
    join(Vector(list(2), signable.toArray, bstr(kesSignature)))

  /** The bytes a header's hash is the digest of, and whose length is its size: the header body's
    * original bytes `signable` and the raw KES signature `kesSignature`, its 448 bytes without a
    * CBOR head (`instance SafeToHash (Header crypto) where originalBytes h = originalBytes
    * (headerBody h) <> rawEncodeFixedSized (KES.getSig $ headerSig h)`, `headerSize =
    * originalBytesSize`, `libs/cardano-protocol/src/Cardano/Protocol/Leios/BlockHeader.hs:235-246`,
    * cardano-ledger 7e72138b, from 40ab7c158 and 07ee8e98a), so neither depends on how the
    * enclosing list or the signature's byte string was written.
    *
    * The one place of this format. The build of rc-2026w48 hashed the whole header encoded again,
    * `[body, signature]` ([[signed]]), only to stay compatible with the Leios prototype
    * (cardano-ledger 2db039761, "Hash the whole encoded Leios header, as the prototype does",
    * `originalBytes = Plain.serialize'`, `BlockHeader.hs:234-242` at 2db03976); rc-2026w47 hashed
    * the bytes the header came as (`hashAnnotated = getMemoSafeHash`, `BlockHeader.hs:239-249`,
    * cardano-ledger 9df9f98c).
    */
  def hashedBytes(signable: Bytes, kesSignature: Bytes): Bytes = signable ++ kesSignature

  /** The block hash of a header whose body's original bytes are `signable` and whose KES signature
    * is `kesSignature`: the Blake2b-256 digest of [[hashedBytes]] (`headerHash = extractHash .
    * hashAnnotated`, `libs/cardano-protocol/src/Cardano/Protocol/Leios/BlockHeader.hs:248-252`,
    * cardano-ledger 7e72138b), which consensus takes as the block's hash (`pHeaderHash`,
    * ouroboros-consensus d6856cd1 `Ouroboros/Consensus/Shelley/Protocol/Praos.hs:221`).
    */
  def hashed(signable: Bytes, kesSignature: Bytes): Bytes =
    Blake2b.hash256.hash(hashedBytes(signable, kesSignature))

  /** Decode `[header_body, body_signature]` with the 12-element body, as the Leios header of the
    * testnet's build reads it at decoder version 12 (`libs/cardano-protocol/src/Cardano/Protocol/
    * Leios/BlockHeader.hs:308-344`, cardano-ledger 9df9f98c): the header and its body are read by
    * `decodeRecordNamed`, and so are the version info and the endorser block announcement
    * (`libs/cardano-ledger-core/src/Cardano/Ledger/Block.hs:163-166, 184-189`), each a definite
    * list of its fields or an indefinite one with its fields before the break, as is the VRF
    * certificate at that version ([[vrfCert]]). None is a `RecD` record, so an empty indefinite
    * list with the fields after it is refused. The other fields are read as in a Praos header
    * ([[Header.fromRaw]]) at version 12, where a byte string may be chunked.
    */
  def decode(raw: Bytes): Either[ChainError, LeiosHeader] =
    CborRead.decode(raw, headerLimits).leftMap(fail).flatMap(read(raw, _))

  /** A ChainSync header of the Leios testnet's chain read by its era, as the testnet's build reads
    * it (`CardanoShelleyEras`, ouroboros-consensus 2416493b
    * `ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Block.hs:269-278`):
    * index 7 is Dijkstra's Leios header, read by [[decode]], and an earlier era's index that era's
    * header, read by [[Header.fromRaw]] (Babbage and Conway a 10-field Praos header). The Praos
    * rules read either as a [[Header.Shelley]], a Leios header through [[LeiosHeader.praosView]].
    */
  def byEra(header: HfcHeader): Either[ChainError, Header.Shelley] =
    header match
      case HfcHeader.Dijkstra(raw) => decode(raw).map(_.praosView)
      case HfcHeader.Supported(h)  => Header.fromRaw(h.era, h.raw)
      case HfcHeader.Unrecognised(index, _) =>
        Left(fail(LedgerDecodeError.UnknownTag(DecodeField.BlockEra, index)))

  /** The byte strings of a header that this reader takes chunked and Dingo's prototype takes from a
    * definite string only: the previous hash and the body hash (`common.Blake2b256`, gouroboros
    * 21e6ecb575 `ledger/common/strict_decode.go:605-614, 325-339, 374-391`, the fields at
    * `ledger/babbage/babbage.go:476, 481, 637-642`), the certificate's hot key (`babbage.go:574`,
    * `:432-442`), and the strings that are objects on such a network: the issuer key, the VRF key,
    * the proof and the certificate's signature (`babbage.go:539-584`, the proof at `:561`) and the
    * KES signature (`ledger/dijkstra/dijkstra.go:653-659`). Of the last five [[read]] takes an
    * object from a definite string only, but a string of the classical size it takes chunked too
    * (`CborRead.bytesNOrObject`), where that decoder looks at the head before the size
    * (`validateFixedOrObjectByteString`, `babbage.go:353-379`). The VRF output and the
    * announcement's hash that decoder takes chunked as well (`[]byte` through the default decoder,
    * `ledger/common/vrf.go:21-25`, `ledger/dijkstra/header_body.go:63-66`, `cbor/decode.go:82-97`).
    */
  enum DefiniteString:
    case PrevHash, BodyHash, HotKey, IssuerKey, VrfKey, VrfProof, OpCertSignature, KesSignature

  /** The [[DefiniteString]]s that the header `raw`, one [[decode]] has read, holds chunked. */
  def chunkedStrings(raw: Bytes): Vector[DefiniteString] =
    def items(n: Node): Vector[Node] = n.value match
      case Value.Arr(xs) => xs
      case _             => Vector.empty
    val outer = CborRead.decode(raw, headerLimits).toOption.toVector.flatMap(items)
    val body = outer.take(1).flatMap(items)
    def within(index: Int, item: Int): Option[Node] = body.lift(index).flatMap(items(_).lift(item))
    // the certificate's items as [[read]] takes them under a post-quantum KES signature, the only
    // one whose header this is asked of: under tags too ([[certificate]])
    def certified(item: Int): Option[Node] =
      body.lift(8).flatMap(n => items(untagged(n).getOrElse(n)).lift(item))
    // the cold key and signature of operational certificate reuse, `[[issuer_vkey, sigma]]`
    def coldAuth(item: Int): Option[Node] =
      certified(3).flatMap(items(_).headOption).flatMap(untagged).flatMap(items(_).lift(item))
    Vector(
      body.lift(2).map(_ -> DefiniteString.PrevHash),
      body.lift(7).map(_ -> DefiniteString.BodyHash),
      certified(0).map(_ -> DefiniteString.HotKey),
      body.lift(3).map(_ -> DefiniteString.IssuerKey),
      body.lift(4).map(_ -> DefiniteString.VrfKey),
      within(5, 1).map(_ -> DefiniteString.VrfProof),
      certified(3).map(_ -> DefiniteString.OpCertSignature),
      coldAuth(0).map(_ -> DefiniteString.IssuerKey),
      coldAuth(1).map(_ -> DefiniteString.OpCertSignature),
      outer.lift(1).map(_ -> DefiniteString.KesSignature)
    ).flatten.collect { case (node, field) if isChunked(node) => field }

  /** A byte string written in chunks, of the fields that are byte strings. A list of indefinite
    * length is none: the prototype's decoder reads every list and map of a header body in either
    * form (`definiteLengthForm`, gouroboros 21e6ecb575 `ledger/dijkstra/indefinite.go:95-116`, at
    * `ledger/dijkstra/header_body.go:134`).
    */
  private def isChunked(n: Node): Boolean = n.value match
    case Value.ByteString(_) => n.isIndefinite
    case _                   => false

  /** The item under the tags around it, as the prototype's decoder reads a list into a slice: it
    * skips the tags (fxamacker/cbor 2.10.0 into `[]cbor.RawMessage`, gouroboros 21e6ecb575
    * `ledger/babbage/babbage.go:763`), but its check of well-formedness refuses the tags 0 to 3 in
    * front of anything but the item each is defined for (`validBuiltinTag`, `common.go:140-175` of
    * that library), which a list or another tag never is. None for those.
    */
  @scala.annotation.tailrec
  private def untagged(n: Node): Option[Node] = n.value match
    case Value.Tag(tag, _) if tag <= 3 => None
    case Value.Tag(_, inner)           => untagged(inner)
    case _                             => Some(n)

  private def read(raw: Bytes, root: Node): Either[ChainError, LeiosHeader] =
    for
      outer <- array(root, 2)
      kes <- bytesOrObject(outer(1), ClassicalKesSignature)(PqObject.kesSignature)
      body <- headerBody(outer(0), kes)
      blockNo <- uint(body(0))
      slot <- uint(body(1))
      prev <- optHash(body(2))
      oc <- certificate(body(8), kes)
      auth <- opCertAuth(oc(3))
      issuer <- auth match
        case Header.OpCert.Auth.Signed(_) =>
          bytesOrObject(body(3), 32)(PqObject.signaturePublicKey)
        case Header.OpCert.Auth.Introduced(_, _) | Header.OpCert.Auth.Reused =>
          bytes(body(3), 28)
      vrfVkey <- bytesOrObject(body(4), 32)(PqObject.vrfPublicKey)
      vrf <- vrfCert(body(5))
      size <- uint32(body(6))
      bodyHash <- bytes(body(7), 32)
      hot <- bytes(oc(0), 32)
      seq <- uint(oc(1))
      period <- uint(oc(2))
      info <- versionInfo(body(9))
      extension <- body.lift(10).zip(body.lift(11)) match
        case Some((certified, announced)) =>
          (bool(certified), announcement(announced)).mapN(LeiosExtension.Present(_, _))
        case None => Right(LeiosExtension.Absent)
    yield LeiosHeader(
      raw,
      outer(0).original,
      extension match
        case LeiosExtension.Present(_, _) => hashed(outer(0).original, kes)
        case LeiosExtension.Absent        => Blake2b.hash256.hash(raw)
      ,
      blockNo,
      slot,
      prev,
      issuer,
      vrfVkey,
      vrf,
      size,
      bodyHash,
      Header.OpCert(hot, seq, period, auth),
      LeiosHeaderFields(info, extension),
      kes
    )

  /** The fields of a header body: the twelve of a Leios header, or the ten of a Praos header
    * ([[LeiosExtension.Absent]]) under a KES signature that is a post-quantum object, which only a
    * network of Dingo's prototype takes ([[Verdicts.PostQuantum]]; on any other the signature is
    * refused as one of the wrong size, [[Verdicts.Direct]]). A body of ten fields under a signature
    * of 448 bytes, a Praos header of the reference, is refused as every other number of fields is:
    * as one that is not twelve.
    */
  private def headerBody(n: Node, kesSignature: Bytes): Either[ChainError, Vector[Node]] =
    n.value match
      case Value.Arr(fields) if fields.sizeIs == 10 && kesSignature.size != ClassicalKesSignature =>
        array(n, 10)
      case _ => array(n, 12)

  /** A certificate's four items. Under a KES signature that is a post-quantum object
    * ([[headerBody]] says why that decides) the list may stand under tags, as the prototype's
    * decoder reads it into a slice (`BabbageOpCert.UnmarshalCBOR`, gouroboros 21e6ecb575
    * `ledger/babbage/babbage.go:726-729`; [[untagged]]); under a signature of 448 bytes it is the
    * reference's certificate, which takes no tag.
    */
  private def certificate(n: Node, kesSignature: Bytes): Either[ChainError, Vector[Node]] =
    if kesSignature.size == ClassicalKesSignature then array(n, 4)
    else array(untagged(n).getOrElse(n), 4)

  /** The bytes of a Sum6KES signature over Ed25519; a KES signature that read with another size is
    * an object ([[bytesOrObject]]).
    */
  private val ClassicalKesSignature = 448

  /** A certificate's fourth item: the signature, or where the item is a list the auth of
    * operational certificate reuse, `[]` or `[[cold key object, signature object]]`
    * (`BabbageOpCert.UnmarshalCBOR` and `isCompactOpCertAuth`, gouroboros 21e6ecb575
    * `ledger/babbage/babbage.go:724-783`). The header's issuer position then holds the pool's key
    * hash, 28 bytes, and with a signature the key (`:536-541, 575-580`), which [[read]] asks. The
    * lists are read in either form, of definite length or not, and the pair under any tags
    * ([[untagged]]); the two objects are definite strings with no tag (`validateObjectByteString`,
    * `:383-400`).
    */
  private def opCertAuth(n: Node): Either[ChainError, Header.OpCert.Auth] =
    def objectOf(item: Node, asObject: Bytes => Option[PqObject]): Either[ChainError, Bytes] =
      item.value match
        case Value.ByteString(b) if !item.isIndefinite && asObject(b).isDefined => Right(b)
        case _ => Left(fail(LedgerDecodeError.HeaderOpCertAuth))
    n.value match
      case Value.Arr(Vector()) => Right(Header.OpCert.Auth.Reused)
      case Value.Arr(Vector(coldAuth)) =>
        untagged(coldAuth).map(_.value) match
          case Some(Value.Arr(Vector(key, sigma))) =>
            (objectOf(key, PqObject.signaturePublicKey), objectOf(sigma, PqObject.signature))
              .mapN(Header.OpCert.Auth.Introduced(_, _))
          case _ => Left(fail(LedgerDecodeError.HeaderOpCertAuth))
      case Value.Arr(_) => Left(fail(LedgerDecodeError.HeaderOpCertAuth))
      case _ => bytesOrObject(n, 64)(PqObject.signature).map(Header.OpCert.Auth.Signed(_))

  private val Max32 = (BigInt(1) << 32) - 1

  /** `VRFOutputSize` (gouroboros 21e6ecb575 `pqcrypto/vrf.go:26-27`, `internal/lav`). */
  private val LaVOutputSize = 128

  private def uint32(n: Node): Either[ChainError, BigInt] =
    uint(n).flatMap(v =>
      Either.cond(
        v <= Max32,
        v,
        fail(LedgerDecodeError.NumberOutOfRange(DecodeField.LeiosUint32, v, 0, Max32))
      )
    )

  private def bool(n: Node): Either[ChainError, Boolean] = n.value match
    case Value.Bool(b) => Right(b)
    case _ =>
      Left(
        fail(
          LedgerDecodeError.Expected(
            DecodeField.LeiosFlag,
            LedgerDecodeError.Shape.Boolean,
            n.value
          )
        )
      )

  /** `DecCBOR (CertifiedVRF v a)` at decoder version 12 (cardano-ledger-binary
    * `Decoding/DecCBOR.hs:627-652`, cardano-ledger 9df9f98c): `decodeRecordNamed` of the output and
    * the proof, a definite or an indefinite list; the output must be the 64 bytes of a Praos VRF
    * output (`:630-636`), the proof is the 80 bytes of `decodeFixedSized`.
    *
    * As Dingo's prototype reads it, the output may also be the 128 bytes of a LaV output and the
    * proof a LaV proof object (gouroboros 21e6ecb575 `ledger/dijkstra/header_body.go:200-214`,
    * `ledger/babbage/babbage.go:561`), and likewise the issuer key a signature key object, the VRF
    * key a LaV key object, the certificate's signature a signature object (`babbage.go:536-584`)
    * and the KES signature a KES signature object (`ledger/dijkstra/dijkstra.go:654-669`); the hot
    * key stays 32 bytes (`babbage.go:573`). A header without a VRF certificate, which that decoder
    * also takes, is not read.
    */
  private def vrfCert(n: Node): Either[ChainError, VrfCert] =
    for
      xs <- array(n, 2)
      output <- bytes(xs(0), 64).orElse(bytes(xs(0), LaVOutputSize))
      proof <- bytesOrObject(xs(1), 80)(PqObject.vrfProof)
    yield VrfCert(output, proof)

  /** `BlockHeaderVersionInfo` (`Block.hs:163-166`, cardano-ledger 9df9f98c): two `Word32`, neither
    * validated.
    */
  private def versionInfo(n: Node): Either[ChainError, HeaderVersionInfo] =
    for
      xs <- array(n, 2)
      major <- Header.word32(xs(0), DecodeField.Major)
      tag <- Header.word32(xs(1), DecodeField.Minor)
    yield HeaderVersionInfo(major, tag)

  /** Null, or `EbReferencesAnnouncement` (`Block.hs:184-189`, cardano-ledger 9df9f98c): the hash
    * and a `Word32` size.
    */
  private def announcement(n: Node): Either[ChainError, Option[EbAnnouncement]] = n.value match
    case Value.Null => Right(None)
    case _ =>
      for
        xs <- array(n, 2)
        hash <- bytes(xs(0), 32)
        eb = EbHash.fromBytes(hash)
        size <- uint32(xs(1))
      yield Some(EbAnnouncement(eb, size.toLong))
end LeiosHeader

/** A Dijkstra block of the Leios testnet, block tag 8: `[header, block_body]` with `block_body =
  * [transactions, leios_certificate / nil, peras_certificate / nil]`. Each transaction is whole,
  * `[body, witnesses, auxiliary_data / nil, is_valid]`, read as the build decodes it straight into
  * Dijkstra's types ([[era.dijkstra.DijkstraTx.inBlock]]), and the block body hash is the
  * Blake2b-256 digest of the whole encoded body (cardano-ledger 9df9f98c
  * `Dijkstra/BlockBody/Internal.hs:120`: `hashBlockBody = extractHash . getMemoBytesHash`), not a
  * merkle of component hashes (the CDDL comment "merkle triple root" is stale).
  *
  * Every part keeps its original bytes. A transaction the block decoder accepted and Dijkstra's
  * types do not hold is not among `transactions`, but kept apart by its index among the block's
  * items, by whose the failure is: a value the decoder's own bounds rule out is the node's defect
  * (`unread`), for which the block is withheld and no peer charged; a field Dijkstra does not have
  * (`outsideEra`) is the bytes' fault, for which the application of the block refuses it as
  * invalid. Both are where the flat decoder and its projection into the era's types put them before
  * the one pass (#85): the block decoder accepted the bytes, and the application in the era's types
  * met them ([[era.dijkstra.DijkstraBlock.decode]]: `DijkstraBlockError.Projection` and `Era`).
  */
final case class LeiosBlock(
    header: LeiosHeader,
    transactions: Vector[EraDijkstraTx[TxLevel.Top]],
    leiosCertificate: Option[LeiosBlock.CertificateBytes],
    perasCertificate: Option[Bytes],
    bodySize: Long,
    bodyHash: Bytes,
    unread: Vector[LeiosBlock.Unread] = Vector.empty,
    outsideEra: Vector[LeiosBlock.OutsideEra] = Vector.empty
):
  /** How many transactions the body holds: those read, and those kept apart. */
  def transactionCount: Int = transactions.size + unread.size + outsideEra.size

  /** The first transaction, in the order of the items, that Dijkstra's types do not hold: the
    * failure of the block's application in them.
    */
  def firstUnheld: Option[EraTxError] =
    (unread.map(u => u.index -> u.cause.error) ++
      outsideEra.map(o => o.index -> EraTxError.NotInEra(o.field))).minByOption(_._1).map(_._2)

  /** Does the block belong to its header, and is it well formed as a ranking block? The checks of
    * consensus `blockMatchesHeader` (`Shelley/Ledger/Block.hs` 224-231) and the size of the
    * ledger's BBODY rule, each reported as its own case.
    */
  def faults: Vector[LeiosBlock.Fault] =
    Vector(
      Option.when(bodyHash != header.bodyHash)(LeiosBlock.Fault.BodyHashDiffers),
      Option.when(BigInt(bodySize) != header.bodySize)(
        LeiosBlock.Fault.BodySizeDiffers(bodySize, header.bodySize)
      ),
      Option.when(leiosCertificate.isDefined != header.leios.blockBodyContainsLeiosCert)(
        LeiosBlock.Fault.CertificateFlagDiffers(
          header.leios.blockBodyContainsLeiosCert,
          leiosCertificate.isDefined
        )
      ),
      Option.when(leiosCertificate.isDefined && transactionCount > 0)(
        LeiosBlock.Fault.CertificateWithTransactions(transactionCount)
      )
    ).flatten

object LeiosBlock:
  /** `[8, [header, block_body]]`, the block in the hard-fork envelope as BlockFetch carries it and
    * [[decode]] reads it: `encCBOR (Block h body)` of Dijkstra, `encodeListLen 2` of the header and
    * the body (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Block.hs:27-29`, cardano-ledger
    * 9df9f98c), each written as the bytes it memoizes, after Dijkstra's tag (`prependTag 8`,
    * `encodeDiskHfcBlock`, ouroboros-consensus 2416493b
    * `ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Node.hs:173`).
    * `header` is [[LeiosHeader.signed]]'s, `body` [[LeiosBlockBody.encode]]'s.
    */
  def encode(header: Bytes, body: Bytes): Bytes =
    import HeaderBodyEncoding.{join, list as listOf, uint as word}
    join(
      Vector(
        listOf(2),
        word(BigInt(HfcHeader.DijkstraBlockTag)),
        listOf(2),
        header.toArray,
        body.toArray
      )
    )

  /** A transaction of the body, at `index` among its items, whose reading met a value the decoder's
    * own bounds rule out: the node's defect, of which `cause` is the kind.
    */
  final case class Unread(index: Int, cause: Defect)

  /** A transaction of the body, at `index` among its items, that holds `field`, which Dijkstra does
    * not have: the bytes' fault.
    */
  final case class OutsideEra(index: Int, field: EraField)

  /** The errors of the era's types that are the node's own defects, not a fault of the bytes: a
    * value the decoder's own bounds rule out, or the node's readings of the same bytes that
    * disagree ([[EraTxError]]'s cases but `Decode` and `NotInEra`). A closed set.
    */
  enum Defect:
    case Vocab(cause: VocabError)
    case PParams(cause: PParamsError)
    case NoDelegatee
    case ScriptsReadAgain
    case WitnessDataReadAgain
    case OtherLevel
    case StoredOutputDiffers
    case TranslationReadBack(cause: LedgerDecodeError)

    /** The defect as the era's error. */
    def error: EraTxError = this match
      case Vocab(c)               => EraTxError.Vocab(c)
      case PParams(c)             => EraTxError.PParams(c)
      case NoDelegatee            => EraTxError.NoDelegatee
      case ScriptsReadAgain       => EraTxError.ScriptsReadAgain
      case WitnessDataReadAgain   => EraTxError.WitnessDataReadAgain
      case OtherLevel             => EraTxError.OtherLevel
      case StoredOutputDiffers    => EraTxError.StoredOutputDiffers
      case TranslationReadBack(c) => EraTxError.TranslationReadBack(c)

  /** How the block decoder takes a transaction's reading by the era's decoder. */
  private enum Reading:
    case Read(tx: EraDijkstraTx[TxLevel.Top])
    case Kept(unread: Unread)
    case Outside(outside: OutsideEra)

  /** Classify a transaction-level `EraTxError` at `index`: a CBOR decode failure stops the block
    * (`Left`), while an outside-era field or node projection defect is retained at `index`.
    */
  private[ledger] def classifyTxError(
      index: Int,
      err: EraTxError,
      onDecode: LedgerDecodeError => ChainError = fail
  ): Either[ChainError, Either[OutsideEra, Unread]] = err match
    case EraTxError.Decode(e)       => Left(onDecode(e))
    case EraTxError.NotInEra(field) => Right(Left(OutsideEra(index, field)))
    case EraTxError.Vocab(c)        => Right(Right(Unread(index, Defect.Vocab(c))))
    case EraTxError.PParams(c)      => Right(Right(Unread(index, Defect.PParams(c))))
    case EraTxError.NoDelegatee     => Right(Right(Unread(index, Defect.NoDelegatee)))
    case EraTxError.ScriptsReadAgain =>
      Right(Right(Unread(index, Defect.ScriptsReadAgain)))
    case EraTxError.WitnessDataReadAgain =>
      Right(Right(Unread(index, Defect.WitnessDataReadAgain)))
    case EraTxError.OtherLevel => Right(Right(Unread(index, Defect.OtherLevel)))
    case EraTxError.StoredOutputDiffers =>
      Right(Right(Unread(index, Defect.StoredOutputDiffers)))
    case EraTxError.TranslationReadBack(c) =>
      Right(Right(Unread(index, Defect.TranslationReadBack(c))))

  /** The reading of the item at `index`: the transaction, or what is kept apart; the decoder's
    * refusal is the block's (`Left`), which stops the block's reading.
    */
  private def reading(
      index: Int,
      r: Either[EraTxError, EraDijkstraTx[TxLevel.Top]]
  ): Either[ChainError, Reading] = r match
    case Right(t) => Right(Reading.Read(t))
    case Left(err) =>
      classifyTxError(index, err).map {
        case Left(outside) => Reading.Outside(outside)
        case Right(unread) => Reading.Kept(unread)
      }

  /** The certificate of a block body, decoded, with the bytes it arrived as. */
  final case class CertificateBytes(certificate: Certificate, raw: Bytes)

  /** Why a block does not match its header or is not a valid ranking block. A closed set. */
  enum Fault:
    /** The digest of the body is not the header's `block_body_hash`. */
    case BodyHashDiffers

    /** The body size is not the header's `block_body_size`. */
    case BodySizeDiffers(actual: Long, declared: BigInt)

    /** `block_body_contains_leios_cert` disagrees with the presence of the certificate. */
    case CertificateFlagDiffers(declared: Boolean, present: Boolean)

    /** A block that certifies an endorser block carries it instead of transactions, never both. */
    case CertificateWithTransactions(transactions: Int)

  // no budget of items, string bytes or nesting, as for a block of another era (`Block`, #749)
  private val limits = Cbor.Limits.Unbounded

  /** Decode a BlockFetch block `[tag, block]` as the testnet's build does (ouroboros-consensus
    * 2416493b, cardano-ledger 9df9f98c). The envelope is read by `enforceSize "CardanoBlock" 2`, a
    * definite list, and its tag must be 8, Dijkstra's (`decodeDiskHfcBlock`,
    * `Ouroboros/Consensus/Cardano/Node.hs:174-199`; tag 7 is a Conway block with a Praos header,
    * which [[Block.decode]] reads). The block is read at Dijkstra's decoder version 12 by
    * `decodeRecordNamed "Block" (const 2)` (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/
    * Block.hs:34-42`), its body by `decodeRecordNamed "DijkstraBlockBodyRaw" (const 3)` over
    * `decodeSeq` of the transactions and the two nullable certificates (`BlockBody/Internal.hs:
    * 191-208`), and each transaction by `decodeRecordNamed "DijkstraTx" (const 4)`
    * (`Tx.hs:175-182`): each a definite list or an indefinite one with its items before the break.
    * No list of the block is a `RecD` record at version 12 ([[LeiosHeader.decode]]; the records of
    * a transaction are read by `decodeRecordNamed` from version 12, e.g. `Mary/Value.hs:308-321`),
    * so the block is read as a tree of items, and an empty indefinite list with fields after it is
    * refused where the reference refuses it. Each transaction is decoded in full at version 12, in
    * one pass into Dijkstra's types ([[era.dijkstra.DijkstraTx.inBlock]]): its body, witness set,
    * auxiliary data and sub-transactions, each with its original bytes; no ledger rule is applied.
    * The decoder's refusal is the block's, the first in the order of the items; a value its own
    * bounds rule out, or a field Dijkstra does not have, is no refusal of the decoder
    * ([[LeiosBlock.unread]], [[LeiosBlock.outsideEra]]).
    */
  def decode(raw: Bytes): Either[ChainError, LeiosBlock] =
    decodeWith(raw, EraDijkstraTx.inBlock)

  /** The header of a block in the hard-fork envelope whose tag is Dijkstra's, 8, read alone, its
    * body not read at all, as a chain database's follower reads a stored block's header from the
    * header's own bytes (`GetHeader`, by the header's offset and size in the block,
    * `BinaryBlockInfo`): so a block whose body does not decode still has its header. None for a
    * block of another era's tag. Bytes whose envelope or header is not as a block's are read whole
    * as [[decode]] reads them, for its refusal.
    */
  def dijkstraHeader(raw: Bytes): Either[ChainError, Option[LeiosHeader]] =
    headerBytes(raw) match
      case Some(Left(()))     => Right(None)
      case Some(Right(bytes)) => LeiosHeader.decode(bytes).map(Some(_))
      case None =>
        for
          root <- CborRead.decode(raw, limits).leftMap(fail)
          outer <- CborRead.enforceSize(root, 2, DecodeField.LeiosBlock).leftMap(fail)
          tag <- uint(outer(0))
          read <-
            if tag == HfcHeader.DijkstraBlockTag then header(root).map(Some(_)) else Right(None)
        yield read

  /** The bytes of the header of a stored block, `[tag, [header, body]]` (the inner record definite
    * of any length or indefinite), found by the heads before it, the header item read alone:
    * another era's tag on the left; none where a head is not as a block's or the header item does
    * not read.
    */
  private def headerBytes(raw: Bytes): Option[Either[Unit, Bytes]] =
    // a head's major type, its argument and its length, a definite one only
    def head(at: Int): Option[(Int, BigInt, Int)] =
      raw.lift(at).map(_ & 0xff).flatMap { first =>
        val ai = first & 31
        val width = if ai < 24 then 0 else if ai <= 27 then 1 << (ai - 24) else -1
        Option.when(width >= 0 && at + 1 + width <= raw.size) {
          val argument =
            if ai < 24 then BigInt(ai)
            else BigInt(1, raw.slice(at + 1, at + 1 + width).toArray)
          (first >>> 5, argument, 1 + width)
        }
      }
    for
      (outer, two, outerLength) <- head(0)
      if outer == 4 && two == 2
      (major, tag, tagLength) <- head(outerLength)
      if major == 0
      read <-
        if tag != BigInt(HfcHeader.DijkstraBlockTag) then Some(Left(()))
        else
          // the block's record, `[header, body]`, of a definite length or an indefinite one; the
          // header is read at its place whatever length the record declares, as the follower reads
          // it by its offset in the block (`BinaryBlockInfo`), and a record of another length
          // fails only the block's decoding
          val at = outerLength + tagLength
          val innerLength =
            if raw.lift(at).exists(b => (b & 0xff) == 0x9f) then Some(1)
            else head(at).collect { case (4, parts, length) if parts >= 1 => length }
          for
            length <- innerLength
            node <- Cbor.decodePrefix(raw.drop(at + length), limits).toOption
          yield Right(node.original)
    yield read

  /** A block that certifies an endorser block, with the endorser block's transactions, `txs`, as
    * its body's (`inlineEndorserBlockTxs`, ouroboros-consensus a65b396b
    * `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Leios.hs:93-114`), as
    * node-to-client ChainSync sends it (consensus#2566): each transaction decoded as a block's
    * (`decCBOR` of a top-level transaction, `decodeDijkstraTopTxInBlock`, cardano-ledger cf400247
    * `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Tx.hs:268-277`) and written as its bytes
    * (`toCBORForBlockInclusion = encodePreEncoded . originalBytes`, `Tx.hs:595-596`) in place of
    * the body's, the certificates written again from their values (the body re-memoized by
    * `txSeqBlockBodyL`, `lensMemoRawType`, `Dijkstra/BlockBody/Internal.hs:119, 186-191`), and the
    * header kept as it came, so that its body hash and size no longer match the body. The first
    * transaction that does not decode refuses it, by its index.
    */
  def withEndorserBlockTxs(
      block: LeiosBlock,
      txs: Vector[Bytes]
  ): Either[(Int, EraTxError), Bytes] =
    txs.zipWithIndex
      .traverse_((tx, index) =>
        Cbor
          .decode(tx, limits)
          .leftMap(e => EraTxError.Decode(LedgerDecodeError.Syntax(e)))
          .flatMap(EraDijkstraTx.inBlock)
          .leftMap(index -> _)
      )
      .as(
        encode(
          block.header.raw,
          LeiosBlockBody.encoded(
            txs,
            block.leiosCertificate.map(_.certificate),
            block.perasCertificate
          )
        )
      )

  /** [[decode]] with the transactions read by `reader`: the era's decoder, or a test's. */
  private[ledger] def decodeWith(
      raw: Bytes,
      reader: Node => Either[EraTxError, EraDijkstraTx[TxLevel.Top]]
  ): Either[ChainError, LeiosBlock] =
    CborRead.decode(raw, limits).leftMap(fail).flatMap(readWith(_, reader))

  /** [[decode]] of a block already read as a tree of items; [[Block.decode]] reads a block of tag 8
    * with it. A Dijkstra block holds no `RecD` record at its decoder version 12
    * ([[DetachedRecords.Shapes.block]]), so the tree is the reference's reading of it.
    */
  private[ledger] def read(root: Node): Either[ChainError, LeiosBlock] =
    readWith(root, EraDijkstraTx.inBlock)

  /** [[read]] with the transactions read by `reader`. The first refusal of the decoder in the order
    * of the items is the block's, and no item after it is read, as the build's decoder stops; the
    * transactions Dijkstra's types do not hold are kept apart ([[Unread]], [[OutsideEra]]), as the
    * flat decoder accepted them before the one pass and only their projection into the era's types
    * met them (#85), and the reading goes on past them.
    */
  private def readWith(
      root: Node,
      reader: Node => Either[EraTxError, EraDijkstraTx[TxLevel.Top]]
  ): Either[ChainError, LeiosBlock] =
    for
      (header, body) <- framed(root)
      xs <- array(body, 3)
      items <- list(xs(0))
      // `traverse` of `Either` stops at the first refusal: no item after it is read
      readings <- items.zipWithIndex.traverse((n, i) => reading(i, reader(n)))
      txs = readings.collect { case Reading.Read(t) => t }
      unread = readings.collect { case Reading.Kept(u) => u }
      outsideEra = readings.collect { case Reading.Outside(o) => o }
      cert <- nullable(xs(1))(certificate)
      peras <- nullable(xs(2))(c =>
        CborRead.bytes(c, DecodeField.PerasCertificate)(using ByteStrings.Chunked).leftMap(fail)
      )
      bytes = body.original
    yield LeiosBlock(
      header,
      txs,
      cert,
      peras,
      bytes.size.toLong,
      Blake2b.hash256.hash(bytes),
      unread,
      outsideEra
    )

  /** The header of a block already read as a tree of items, its envelope and header read as
    * [[read]] reads them and its body's contents not decoded ([[Block.decodeHeader]]).
    */
  private[ledger] def header(root: Node): Either[ChainError, LeiosHeader] =
    framed(root).map(_._1)

  /** The envelope, the block's two parts and its header: what [[read]] and [[header]] share. */
  private def framed(root: Node): Either[ChainError, (LeiosHeader, Node)] =
    for
      outer <- CborRead.enforceSize(root, 2, DecodeField.LeiosBlock).leftMap(fail)
      tag <- uint(outer(0))
      _ <- Either.cond(
        tag == HfcHeader.DijkstraBlockTag,
        (),
        fail(LedgerDecodeError.UnknownTag(DecodeField.LeiosBlockTag, tag))
      )
      parts <- array(outer(1), 2)
      header <- LeiosHeader.decode(parts(0).original)
    yield (header, parts(1))

  /** `DecCBOR LeiosCert` (cardano-ledger-binary `Decoding/DecCBOR.hs:721-736`, 9df9f98c):
    * `decodeRecordNamed` of the signers, a byte string of at most 8192 bytes, and the signature, a
    * byte string that is a BLS12-381 MinSig signature; at decoder version 12 a byte string is
    * definite or chunked (`decodeByteArray`, `decodeBytes`,
    * `Decoding/Decoder.hs:359-364, 1388-1394`).
    */
  private[ledger] def certificate(n: Node): Either[ChainError, CertificateBytes] =
    certificate(n, ReferenceBuild.Leios)

  private[ledger] def certificate(
      n: Node,
      build: ReferenceBuild
  ): Either[ChainError, CertificateBytes] =
    given ByteStrings = ByteStrings.Chunked
    for
      xs <- array(n, 2)
      signerBytes <- CborRead.bytes(xs(0), DecodeField.LeiosCertificate).leftMap(fail)
      signers <- (build match
        case ReferenceBuild.Release11_2 | ReferenceBuild.Leios =>
          Signers
            .fromBytes(signerBytes)
            .toRight(BlsError.MalformedCbor(CborFault.SignersTooLong(signerBytes.size)))
        case ReferenceBuild.Release11_1 => Right(Signers.fromBytesUnbounded(signerBytes))
      ).leftMap(e => fail(LedgerDecodeError.LeiosCertificate(e)))
      signatureBytes <- CborRead.bytes(xs(1), DecodeField.LeiosCertificate).leftMap(fail)
      // the Leios build reads the post-quantum objects of Dingo's prototype, as its headers' keys
      // and signatures ([[Header.bytesOrObject]]): the signature may be a vote list of FN-DSA-512
      // votes, as gouroboros bf8e7766 reads every certificate's (`ValidateLeiosSignature`,
      // `ledger/common/leios.go:320-333`), which only an FN-DSA-512 committee verifies
      signature <- (build match
        case ReferenceBuild.Leios => CertificateSignature.decoded(signatureBytes)
        case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 =>
          Signature.decoded(signatureBytes).map(CertificateSignature.Bls(_))
      ).leftMap(e => fail(LedgerDecodeError.LeiosCertificate(e)))
    yield CertificateBytes(Certificate(signers, signature), n.original)

  private def nullable[A](n: Node)(
      f: Node => Either[ChainError, A]
  ): Either[ChainError, Option[A]] =
    n.value match
      case Value.Null => Right(None)
      case _          => f(n).map(Some(_))

  private def list(n: Node): Either[ChainError, Vector[Node]] = n.value match
    case Value.Arr(xs) => Right(xs)
    case _ =>
      Left(
        fail(
          LedgerDecodeError.Expected(DecodeField.LeiosBlock, LedgerDecodeError.Shape.Array, n.value)
        )
      )
end LeiosBlock

/** The body of a Dijkstra block, `DijkstraBlockBodyRaw` (`eras/dijkstra/impl/src/Cardano/Ledger/
  * Dijkstra/BlockBody/Internal.hs:100-106`, cardano-ledger 9df9f98c): the transactions, and the
  * Leios and the Peras certificates, each optional. The reference builds the body of a block it
  * forges from these and memoizes its encoding at Dijkstra's version (`mkBasicBlockBodyDijkstra`
  * and the lenses of `lensMemoRawType`, `:119, 123-127, 138`, `MemoBytes/Internal.hs:299-300,
  * 337-344`; `mkBody`, ouroboros-consensus 2416493b
  * `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Forge.hs:152-160`):
  * [[encode]], whose digest is the header's body hash and whose length its body size. The
  * transactions are the era's (`StrictSeq (Tx TopTx era)`), each with the flag of its verdict.
  */
final case class LeiosBlockBody(
    transactions: Vector[Tx[TxLevel.Top, Dijkstra]],
    leiosCertificate: Option[Certificate],
    perasCertificate: Option[Bytes]
):
  /** `encCBOR` of `DijkstraBlockBodyRaw` (`Internal.hs:184-189`, cardano-ledger 9df9f98c):
    * `encodeListLen 3`, the transactions each in its block form
    * ([[EraDijkstraTx.forBlockInclusion]]) in a list that is definite up to 23 of them and
    * indefinite above (`encodeFoldableEncoder`,
    * `libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding/Encoder.hs:363-367, 463-466`),
    * then the Leios certificate (`[signers, signature]`, `Encoding/EncCBOR.hs:481-485`) and the
    * Peras certificate (a byte string: `newtype PerasCert = PerasCert ByteArray`,
    * `Internal.hs:224`), each or null (`encodeNullStrictMaybe`).
    */
  lazy val encode: Bytes =
    LeiosBlockBody.encoded(
      transactions.map(EraDijkstraTx.forBlockInclusion),
      leiosCertificate,
      perasCertificate
    )

  /** `hashBlockBody`: the Blake2b-256 digest of the memoized bytes (`Internal.hs:120`, 9df9f98c).
    */
  def hash: Bytes = Blake2b.hash256.hash(encode)

  /** `blockBodySize (ProtVer v _) = BS.length . serialize' v . encCBOR` (`Internal.hs:121`,
    * 9df9f98c): the encoding of a memoized body is its bytes (`encodePreEncoded`,
    * `MemoBytes/Internal.hs:167-168`), whatever the version.
    */
  def size: Long = encode.size.toLong

object LeiosBlockBody:
  /** The encoding of a body of transactions already in their block form, `transactions`, and the
    * two certificates, as [[LeiosBlockBody.encode]] writes it.
    */
  private[ledger] def encoded(
      transactions: Vector[Bytes],
      leiosCertificate: Option[Certificate],
      perasCertificate: Option[Bytes]
  ): Bytes =
    import HeaderBodyEncoding.{bytes as bstr, join, list, Null}
    val txs = transactions.map(_.toArray)
    val seq =
      if txs.sizeIs <= LengthThreshold then list(txs.size) +: txs
      else (Array(IndefiniteList) +: txs) :+ Array(Break)
    join(
      Vector(list(3)) ++ seq ++ Vector(
        leiosCertificate.fold(Null)(_.encode.toArray),
        perasCertificate.fold(Null)(bstr)
      )
    )

  /** `lengthThreshold` (`Encoder.hs:442-443`, cardano-ledger 9df9f98c): the most items a list is
    * written with a definite length.
    */
  private val LengthThreshold = 23
  private val IndefiniteList: Byte = 0x9f.toByte
  private val Break: Byte = 0xff.toByte
