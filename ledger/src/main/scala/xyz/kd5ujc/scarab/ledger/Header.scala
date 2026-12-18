// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import cats.syntax.all.*
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.crypto.pq.PqObject
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value}
import xyz.kd5ujc.scarab.protocol.{
  ChainSync,
  Era,
  NtNHeader,
  ProtocolError,
  ReferenceBuild,
  StateLayout
}
import xyz.kd5ujc.scarab.ledger.byron.{ByronTransport, ByronVersion}

/** VRF certificate: the output, 64 bytes in any certificate that verifies, and the 80-byte proof.
  */
final case class VrfCert(output: Bytes, proof: Bytes)

/** The VRF evidence of a header: TPraos (Shelley-Alonzo) has separate nonce and leader
  * certificates, Praos (Babbage-Conway) a single one for both uses.
  */
enum HeaderVrf:
  case TPraos(nonce: VrfCert, leader: VrfCert)
  case Praos(result: VrfCert)

/** A decoded block header. `raw` is the exact encoding; its Blake2b-256 digest is the block hash
  * (for Byron, of the tagged `[subtag, header]` wrapper).
  */
sealed trait Header:
  def era: Era
  def raw: Bytes
  def hash: Bytes
  def blockNo: BigInt
  def slot: BigInt
  def prevHash: Option[Bytes]
  def point: ChainSync.Point = cachedPoint

  /** [[point]], typed as the block point it always is. */
  def blockPoint: ChainSync.Point.Block = cachedPoint

  // computed once: candidates, fragments and chain-selection walks ask every header of a candidate
  // for its point, again on each new header (issue 1394)
  private lazy val cachedPoint: ChainSync.Point.Block =
    new ChainSync.Point.Block(ChainSync.UInt64.saturating(slot), hash)
  def prevPoint: Option[Bytes] = prevHash

  /** The predecessor chain selection reads, consensus's `headerPrevHash` (`None` for its
    * `GenesisHash`): [[prevHash]], but none for a Byron boundary block that names the genesis
    * ([[Header.Byron.namesGenesis]]), whatever bytes its header holds there (`fromByronPrevHash`,
    * `Byron/Ledger/Block.hs:240-246`, ouroboros-consensus 82ecba32). The VolatileDB files a block
    * under it (`biPrevHash = blockPrevHash blk`, `Storage/VolatileDB/Impl/Parser.hs:117-123`, and
    * `insertMapSet biPrevHash`, `Storage/VolatileDB/Impl.hs:436`), and only the ledger reads the
    * bytes themselves (`updateChainBoundary`, `Chain/Block/Validation.hs:276-287`, cardano-ledger
    * f649f975), #1505.
    */
  def predecessor: Option[Bytes] = prevHash

  /** A Byron epoch-boundary block: it shares its slot with the epoch's first slot and its block
    * number with the previous block.
    */
  def isBoundary: Boolean = false

object Header:
  /** Shelley..Conway header. `raw` is the exact encoding, which the hash is over; `signable` is the
    * header body as the reference encodes it again, which the KES signature is over
    * ([[HeaderBodyEncoding]]): not the body's original bytes, from which it differs when they hold
    * a non-minimal head, an indefinite list or a detached record (#698).
    */
  final case class Shelley(
      era: Era,
      raw: Bytes,
      signable: Bytes,
      hash: Bytes,
      blockNo: BigInt,
      slot: BigInt,
      prevHash: Option[Bytes],
      issuerVkey: Bytes,
      vrfVkey: Bytes,
      vrf: HeaderVrf,
      bodySize: BigInt,
      bodyHash: Bytes,
      opCert: OpCert,
      protocolVersion: (BigInt, BigInt),
      kesSignature: Bytes
  ) extends Header:
    /** The pool that issued the header ([[OpCert.poolOf]]). */
    def issuerHash: Bytes = opCert.poolOf(issuerVkey)

  /** A Byron header decoded without its BlockFetch size hint: native UnsizedHeader, consensus
    * 82ecba329 Byron/Ledger/Block.hs:274–338. Raw header bytes cannot determine the block's size.
    * Joining the actual wire hint or full-block estimate creates a Header.
    */
  final case class UnsizedByron(
      raw: Bytes,
      hash: Bytes,
      boundary: Boolean,
      epoch: BigInt,
      slotInEpoch: BigInt,
      epochSlots: BigInt,
      blockNo: BigInt,
      prevHash: Option[Bytes],
      protocolMagic: BigInt = 0,
      bodyProof: Bytes = Bytes(Vector.empty),
      main: Option[ByronMain] = None,
      blockVersion: ByronVersion = ByronVersion.zero,
      genesisTag: Boolean = false
  ):
    def slot: BigInt = Header.byronSlot(epoch, epochSlots, slotInEpoch)
    def withSizeHint(blockSizeHint: Unsigned[Unsigned.Width.W32]): Byron = Byron(
      raw,
      hash,
      boundary,
      epoch,
      slotInEpoch,
      epochSlots,
      blockNo,
      prevHash,
      blockSizeHint,
      protocolMagic,
      bodyProof,
      main,
      blockVersion,
      genesisTag
    )

  /** Byron main or epoch-boundary header. For a boundary block `slotInEpoch` is 0; `blockNo` is the
    * header's chain difficulty (a boundary block repeats its predecessor's). `main` holds what a
    * main header adds: issuer key, signature and the bytes the signature covers. `genesisTag`: a
    * boundary header's attributes hold the "Genesis" tag ([[byron.ByronTransport.boundaryExtra]]).
    */
  final case class Byron(
      raw: Bytes,
      hash: Bytes,
      boundary: Boolean,
      epoch: BigInt,
      slotInEpoch: BigInt,
      epochSlots: BigInt,
      blockNo: BigInt,
      prevHash: Option[Bytes],
      blockSizeHint: Unsigned[Unsigned.Width.W32],
      protocolMagic: BigInt = 0,
      bodyProof: Bytes = Bytes(Vector.empty),
      main: Option[ByronMain] = None,
      blockVersion: ByronVersion = ByronVersion.zero,
      genesisTag: Boolean = false
  ) extends Header:
    def era: Era = Era.Byron
    def slot: BigInt = cachedSlot

    // computed once: the BlockFetch decision asks every header of every candidate for its slot at
    // each round (issue 810)
    private lazy val cachedSlot: BigInt = Header.byronSlot(epoch, epochSlots, slotInEpoch)

    /** The epoch of the flattened slot (`slotNumberEpoch`, `Slotting/EpochAndSlotCount.hs:98-99`,
      * cardano-ledger f649f975), which the reference reads where it needs a block's epoch; it is
      * [[epoch]] unless the slot count is at least the epoch's length or the slot wrapped.
      */
    def slotEpoch: BigInt = slot / epochSlots
    override def isBoundary: Boolean = boundary

    /** The header names the genesis as its predecessor, not a block: a boundary header of epoch 0
      * or with the "Genesis" tag, whose previous hash is then the genesis hash
      * (`decCBORABoundaryHeader`, `Block/Header.hs:623-624`, cardano-ledger f649f975; consensus's
      * `headerPrevHash` is then `GenesisHash`, `abobHdrPrevHash`, `Block/Block.hs:620-624`, and
      * `Byron/Ledger/Block.hs:241-246`, ouroboros-consensus 82ecba32). A main header always names a
      * block.
      */
    def namesGenesis: Boolean = boundary && (epoch == 0 || genesisTag)
    override def predecessor: Option[Bytes] = if namesGenesis then None else prevHash
    def withoutSizeHint: UnsizedByron = UnsizedByron(
      raw,
      hash,
      boundary,
      epoch,
      slotInEpoch,
      epochSlots,
      blockNo,
      prevHash,
      protocolMagic,
      bodyProof,
      main,
      blockVersion,
      genesisTag
    )

  /** How a Byron main block header is signed: only heavyweight delegation exists (the signature
    * tags for no delegation and light delegation are not decodable upstream). `cert` is the
    * issuer's (the genesis key's) signature over the delegation, valid from `epoch`.
    */
  enum ByronSignature:
    case Delegated(
        epoch: BigInt,
        issuer: Bytes,
        delegate: Bytes,
        cert: Bytes,
        signature: Bytes
    )

  /** The consensus data of a Byron main header: slot leader key (64-byte extended public key), its
    * signature, and the exact bytes `[prev, proof, slot, difficulty, extra]` the signature covers.
    */
  final case class ByronMain(leader: Bytes, signature: ByronSignature, signed: Bytes)

  /** An operational certificate as a header holds it; `auth` is its fourth item. */
  final case class OpCert(hotVkey: Bytes, sequence: BigInt, kesPeriod: BigInt, auth: OpCert.Auth):
    /** The cold key's signature, where the header holds it. */
    def signature: Option[Bytes] = auth match
      case OpCert.Auth.Signed(sigma)        => Some(sigma)
      case OpCert.Auth.Introduced(_, sigma) => Some(sigma)
      case OpCert.Auth.Reused               => None

    /** The pool that issued a header whose issuer position holds `issuer`: the hash of the cold key
      * there, or under operational certificate reuse the hash that is there (`PoolKeyHash`, dingo
      * 91dbdeae33 `internal/issuer/issuer.go:63-77`).
      */
    def poolOf(issuer: Bytes): Bytes = auth match
      case OpCert.Auth.Signed(_)                             => Blake2b.hash224.hash(issuer)
      case OpCert.Auth.Introduced(_, _) | OpCert.Auth.Reused => issuer

  object OpCert:
    /** The fourth item of a certificate. [[Signed]]: the cold key's signature, the cold key being
      * in the header's issuer position. The two others are the form of operational certificate
      * reuse of Dingo's post-quantum prototype, `auth = [ ? cold_auth ]`, `cold_auth =
      * [issuer_vkey, sigma]`, whose header has the pool's 28-byte key hash in the issuer position
      * (`BabbageOpCert`, gouroboros ab1345fcdf `ledger/babbage/babbage.go:676-693`; the two appear
      * together, `:575-580`): [[Introduced]] with the cold key and its signature, [[Reused]] with
      * neither.
      */
    enum Auth:
      case Signed(sigma: Bytes)
      case Introduced(coldVkey: Bytes, sigma: Bytes)
      case Reused

    /** A certificate with its signature, the form of every header but those of operational
      * certificate reuse.
      */
    def apply(hotVkey: Bytes, sequence: BigInt, kesPeriod: BigInt, sigma: Bytes): OpCert =
      OpCert(hotVkey, sequence, kesPeriod, Auth.Signed(sigma))

  /** A header is read as the reference reads it, with no budget of items, string bytes or nesting
    * (`decodeFullAnnotator`): what bounds it is the ChainSync codec's 65535 bytes a message
    * (`smallByteLimit`, `Ouroboros/Network/Protocol/ChainSync/Codec.hs:47-51`, ouroboros-network
    * c45735a5), which the codec here enforces, and after decoding `maxBHSize`
    * (`Shelley/Protocol/EnvelopeChecks.hs:86-88`, ouroboros-consensus 82ecba32). From decoder
    * version 12 a byte string may be chunked and every chunk is an item, so a header within
    * `maxBHSize` can hold any number of items (#749).
    */
  private[ledger] val headerLimits = Cbor.Limits.Unbounded

  extension (h: Shelley)
    /** The single VRF result for Praos headers; `None` for TPraos. */
    def praosVrf: Option[VrfCert] = h.vrf match
      case HeaderVrf.Praos(r) => Some(r)
      case _                  => None

  /** Decode a ChainSync node-to-node header envelope `[era, payload]`, defaulting each era to its
    * historical build ([[ReferenceBuild.Leios]] for Dijkstra, [[ReferenceBuild.Release11_1]] for
    * earlier eras).
    */
  def fromEnvelope(
      envelope: Bytes,
      byronEpochSlots: BigInt
  ): Either[ChainError, Header] =
    NtNHeader.codec
      .decode(envelope)
      .leftMap(e => fail(LedgerDecodeError.Protocol(e)))
      .flatMap(fromNtN(_, byronEpochSlots))

  /** Decode a ChainSync node-to-node header envelope `[era, payload]` for `build`. */
  def fromEnvelope(
      envelope: Bytes,
      byronEpochSlots: BigInt,
      build: ReferenceBuild
  ): Either[ChainError, Header] =
    NtNHeader.codec
      .decode(envelope)
      .leftMap(e => fail(LedgerDecodeError.Protocol(e)))
      .flatMap(fromNtN(_, byronEpochSlots, build))

  def fromNtN(
      h: NtNHeader,
      byronEpochSlots: BigInt
  ): Either[ChainError, Header] =
    fromNtN(h, byronEpochSlots, defaultBuildFor(h.era))

  def fromNtN(
      h: NtNHeader,
      byronEpochSlots: BigInt,
      build: ReferenceBuild
  ): Either[ChainError, Header] =
    h.byron match
      case Some(info) =>
        for
          hint <- byronSizeHint(info.sizeHint)
          header <- byronFromRaw(h.raw, info.boundary, byronEpochSlots)
        yield header.withSizeHint(hint)
      case None => fromRaw(h.era, h.raw, DecoderVersion.of(h.era), build)

  /** The native SizeInBytes is a Word32; keep an invalid outer wrapper out of a sized header. */
  private[ledger] def byronSizeHint(
      value: BigInt
  ): Either[ChainError, Unsigned[Unsigned.Width.W32]] =
    Unsigned
      .from[Unsigned.Width.W32](value)
      .toRight(
        fail(LedgerDecodeError.Protocol(ProtocolError.SizeHint(value)))
      )

  /** Decode a Shelley-based raw header `[header_body, kes_signature]` of the given era, as the
    * reference reads it at the era's decoder version (`eraDecoder`, consensus 82ecba32
    * `Shelley/Ledger/Block.hs:340-350`).
    *
    * A Praos header (Babbage, Conway) and its body are `RecD` records
    * (`libs/cardano-protocol/src/Cardano/Protocol/Praos/BlockHeader.hs:203-229`, cardano-ledger
    * f649f975): a definite list or a detached one, `9f ff` with the fields after it, whose fields
    * are read by [[DetachedRecords]] ([[CborRead.record]]); its operational certificate and
    * protocol version are `CBORGroup` lists (`decodeRecordNamed`, `Binary/Group.hs:27-35`),
    * definite or indefinite. A TPraos header (Shelley to Alonzo) and its body are read by
    * `decodeRecordNamed` (`TPraos/BlockHeader.hs:193-241`), definite or indefinite, never detached.
    * A VRF certificate is a definite list in both (`enforceSize`, `Decoding/DecCBOR.hs:568-573`).
    * The body size is a `Word32`, the protocol version a `Version` (a `Word32` up to
    * [[DecoderVersion.MaxVersion]], `decodeVersion`, `Decoding/Decoder.hs:462-463`) and a `Word32`.
    * The hash is over `raw`. A Dijkstra header is the Leios header of the build the Leios testnet
    * runs, read by [[LeiosHeader.decode]] (ouroboros-consensus 2416493b: `ShelleyProtocolHeader
    * (Praos2 c) = Leios.Header c`, `Ouroboros/Consensus/Protocol/Praos2.hs:57`).
    */
  def fromRaw(era: Era, raw: Bytes): Either[ChainError, Header.Shelley] =
    fromRaw(era, raw, DecoderVersion.of(era))

  private[scarab] def defaultBuildFor(era: Era): ReferenceBuild =
    if era == Era.Dijkstra then ReferenceBuild.Leios else ReferenceBuild.Release11_1

  private[ledger] def buildFor(layout: StateLayout): ReferenceBuild = layout match
    case StateLayout.Node11_1 => ReferenceBuild.Release11_1
    case StateLayout.Leios    => ReferenceBuild.Leios

  /** [[fromRaw]] at `version`, read as given, as `decodeFull'` reads a type at any `Version`. */
  def fromRaw(era: Era, raw: Bytes, version: DecoderVersion): Either[ChainError, Header.Shelley] =
    fromRaw(era, raw, version, defaultBuildFor(era))

  /** [[fromRaw]] at `version` for `build`: Dijkstra uses the 12-field Leios header under
    * [[ReferenceBuild.Leios]] (`Praos2`) and the 10-field Praos header under release builds
    * (`Cardano/Node.hs:824-837`, ouroboros-consensus 82ecba329). All Praos eras (`Babbage`,
    * `Conway`, `Dijkstra`) use `RecD` in release 11.1 (`f649f975` `:203-229`), and `RecD` below
    * version 12 and `decodeRecordNamed` from it in release 11.2 (cardano-protocol 0.2.0.3,
    * `526942ec` `:207-248`) and in Leios (`df9c5805` `:207-236`).
    */
  def fromRaw(
      era: Era,
      raw: Bytes,
      version: DecoderVersion,
      build: ReferenceBuild
  ): Either[ChainError, Header.Shelley] =
    era match
      case Era.Byron => Left(fail(LedgerDecodeError.ByronLayout))
      case Era.Dijkstra =>
        build match
          case ReferenceBuild.Leios => LeiosHeader.decode(raw).map(_.dijkstraView)
          case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 =>
            DetachedRecords.read(
              raw,
              headerLimits,
              DetachedRecords.Shapes.header(era, version, build)
            )(e => fail(LedgerDecodeError.Syntax(e)))(read(era, version, raw, _, build))
      case _ =>
        DetachedRecords.read(raw, headerLimits, DetachedRecords.Shapes.header(era, version, build))(
          e => fail(LedgerDecodeError.Syntax(e))
        )(read(era, version, raw, _, build))

  private def read(
      era: Era,
      version: DecoderVersion,
      raw: Bytes,
      root: Node,
      build: ReferenceBuild
  ): Either[ChainError, Header.Shelley] =
    val strings = ByteStrings.of(version)
    val list: (Node, Int) => Either[ChainError, Vector[Node]] =
      if era.usesTPraos then array
      else
        build match
          case ReferenceBuild.Release11_1                                                => record
          case ReferenceBuild.Release11_2 | ReferenceBuild.Leios if !version.atLeast(12) => record
          case ReferenceBuild.Release11_2 | ReferenceBuild.Leios                         => array
    for
      outer <- list(root, 2)
      kes <- bytes(outer(1), 448, strings)
      body <- list(outer(0), if era.usesTPraos then 15 else 10)
      blockNo <- uint(body(0))
      slot <- uint(body(1))
      prev <- optHash(body(2), strings)
      issuer <- bytes(body(3), 32, strings)
      vrfVkey <- bytes(body(4), 32, strings)
      layout <-
        if era.usesTPraos then tpraosTail(body, strings, version, build)
        else praosTail(body, strings, version, build)
      (vrf, bodySize, bodyHash, opCert, pv) = layout
      fields = HeaderBodyEncoding.Fields(
        blockNo,
        slot,
        prev,
        issuer,
        vrfVkey,
        vrf,
        bodySize,
        bodyHash,
        opCert,
        pv
      )
    yield Shelley(
      era,
      raw,
      HeaderBodyEncoding.encode(fields),
      Blake2b.hash256.hash(raw),
      blockNo,
      slot,
      prev,
      issuer,
      vrfVkey,
      vrf,
      bodySize,
      bodyHash,
      opCert,
      pv,
      kes
    )

  private type Tail = (HeaderVrf, BigInt, Bytes, OpCert, (BigInt, BigInt))

  /** TPraos tail: nonce_vrf, leader_vrf, size, hash, hot_vkey, seq, kes_period, sigma, major,
    * minor.
    */
  private def tpraosTail(
      body: Vector[Node],
      strings: ByteStrings,
      version: DecoderVersion,
      build: ReferenceBuild
  ): Either[ChainError, Tail] =
    for
      nonce <- vrfCert(body(5), strings, version, build)
      leader <- vrfCert(body(6), strings, version, build)
      size <- word32(body(7), DecodeField.BlockBodySize)
      hash <- bytes(body(8), 32, strings)
      hot <- bytes(body(9), 32, strings)
      seq <- uint(body(10))
      period <- uint(body(11))
      sigma <- bytes(body(12), 64, strings)
      pv <- protocolVersion(body(13), body(14))
    yield (
      HeaderVrf.TPraos(nonce, leader),
      size,
      hash,
      OpCert(hot, seq, period, sigma),
      pv
    )

  /** Praos tail: vrf_result, size, hash, operational_cert, protocol_version. */
  private def praosTail(
      body: Vector[Node],
      strings: ByteStrings,
      version: DecoderVersion,
      build: ReferenceBuild
  ): Either[ChainError, Tail] =
    for
      vrf <- vrfCert(body(5), strings, version, build)
      size <- word32(body(6), DecodeField.BlockBodySize)
      hash <- bytes(body(7), 32, strings)
      oc <- array(body(8), 4)
      hot <- bytes(oc(0), 32, strings)
      seq <- uint(oc(1))
      period <- uint(oc(2))
      sigma <- bytes(oc(3), 64, strings)
      version <- array(body(9), 2)
      pv <- protocolVersion(version(0), version(1))
    yield (HeaderVrf.Praos(vrf), size, hash, OpCert(hot, seq, period, sigma), pv)

  /** `ProtVer` (`BaseTypes.hs:211-244`, cardano-ledger f649f975): the major a `Version`
    * (`decodeVersion`, a `Word32` that `mkVersion32` takes up to [[DecoderVersion.MaxVersion]],
    * `Binary/Version.hs:111-124`), the minor a `Word32`.
    */
  private[ledger] def protocolVersion(
      major: Node,
      minor: Node
  ): Either[ChainError, (BigInt, BigInt)] =
    for
      ma <- word32(major, DecodeField.Major)
      _ <- Either.cond(
        ma <= DecoderVersion.MaxVersion,
        (),
        fail(
          LedgerDecodeError.NumberOutOfRange(DecodeField.Major, ma, 0, DecoderVersion.MaxVersion)
        )
      )
      mi <- word32(minor, DecodeField.Minor)
    yield (ma, mi)

  /** `decodeWord32`: an unsigned integer of any head width whose value fits 32 bits. */
  private[ledger] def word32(n: Node, site: DecodeSite): Either[ChainError, BigInt] =
    Unsigned.read[Unsigned.Width.W32](n, site).bimap(fail, _.value)

  private[ledger] def vrfCert(n: Node): Either[ChainError, VrfCert] =
    vrfCert(n, ByteStrings.Chunked)

  private[ledger] def vrfCert(n: Node, strings: ByteStrings): Either[ChainError, VrfCert] =
    vrfCert(n, strings, DecoderVersion.of(Era.Conway), ReferenceBuild.Release11_1)

  /** `DecCBOR (CertifiedVRF v a)`: below version 12 (or under release 11.1 `f649f975`
    * `Decoding/DecCBOR.hs:564-573`), `enforceSize` requires a definite 2-element list and accepts
    * an output byte string of any length; from version 12 under release 11.2 / Leios (`29a7d656` /
    * `9df9f98c` `Decoding/DecCBOR.hs:627-652`), `decodeRecordNamed` accepts definite or populated
    * indefinite pairs and requires a 64-byte `OutputVRF`.
    */
  private[ledger] def vrfCert(
      n: Node,
      strings: ByteStrings,
      version: DecoderVersion,
      build: ReferenceBuild
  ): Either[ChainError, VrfCert] =
    val useVersion12Record = version.atLeast(12) && (build match
      case ReferenceBuild.Release11_1                        => false
      case ReferenceBuild.Release11_2 | ReferenceBuild.Leios => true)
    for
      xs <-
        if useVersion12Record then array(n, 2)
        else CborRead.enforceSize(n, 2, DecodeField.Header).leftMap(fail)
      out <-
        if useVersion12Record then bytes(xs(0), 64, strings)
        else CborRead.bytes(xs(0), DecodeField.Header)(using strings).leftMap(fail)
      proof <- bytes(xs(1), 80, strings)
    yield VrfCert(out, proof)

  /** A Byron block's slot as the reference flattens it: `toSlotNumber`
    * (`Slotting/EpochAndSlotCount.hs:71-81`, cardano-ledger f649f975) adds the slot count to
    * `epoch * epochSlots` in `Word64` arithmetic, which wraps modulo 2^64, and checks no slot count
    * against the epoch's length; a boundary block's slot is `boundaryBlockSlot`
    * (`Block/Block.hs:533-539`), the same product (#818).
    */
  def byronSlot(epoch: BigInt, epochSlots: BigInt, slotInEpoch: BigInt): BigInt =
    (epoch * epochSlots + slotInEpoch).mod(Word64Modulus)

  private val Word64Modulus = BigInt(1) << 64

  /** Byron header. Main: `[magic, prev, bodyProof,
    * [[epoch, slot], pubkey, [difficulty], sig], extra]`; boundary: `[magic, prev, bodyProof, [epoch, [difficulty]],
    * extra]`. The block hash is Blake2b-256 of `0x82 subtag header` (the CBOR pair
    * `[subtag, header]`).
    *
    * Its byte strings are read at Byron's decoder version 1 (`byronProtVer`,
    * `libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Version.hs:162-163`, cardano-ledger
    * f649f975), where `decodeBytes` takes a definite string only (`Decoder.hs:350-373`): the
    * previous hash, the leader's key and the delegation certificate and signature
    * (`Block/Header.hs:351-374`), a verification key also with its length in the shortest form
    * ([[verificationKey]]), and the body proof ([[byron.ByronTransport.bodyProof]]), whose original
    * bytes are kept. A boundary header's extra data is its attributes, read as
    * `decCBORABoundaryHeader` reads them ([[byron.ByronTransport.boundaryExtra]], #754).
    *
    * Every list is definite and of its exact length (`enforceSize`, #634): the header, its
    * consensus data, the slot, the difficulty (`Common/ChainDifficulty.hs:47-50`), the signature
    * and its delegation certificate (`Block/Header.hs:691-700`,
    * `Delegation/Certificate.hs:209-217`) and a boundary header's consensus data
    * (`Block/Boundary.hs:33-38`). A main header's magic is a `Word32` (`ProtocolMagicId`,
    * `Crypto/ProtocolMagic.hs:58-62`); a boundary header's is dropped with `dropInt32`
    * (`Block/Header.hs:617`), so it is any `Int32`, and nothing checks it. Epochs, slot counts and
    * difficulties are `Word64` (`Slotting/EpochAndSlotCount.hs:65-68`), the signature's kind a
    * `Word8`. A main header's extra data is read as `decCBORBlockVersions` reads it
    * ([[byron.ByronTransport.blockVersions]]).
    */
  def byronFromRaw(
      raw: Bytes,
      boundary: Boolean,
      epochSlots: BigInt
  ): Either[ChainError, Header.UnsizedByron] =
    for
      root <- CborRead.decode(raw, headerLimits).leftMap(fail)
      h <- byronList(root, 5, DecodeField.Header)
      magic <- if boundary then int32(h(0)) else word(h(0), 32, DecodeField.NetworkMagic)
      prev <- bytes(h(1), 32, ByteStrings.Definite)
      proof <- ByronTransport
        .bodyProof(h(2), boundary)
        .leftMap(fail)
        .as(Bytes(h(2).original.value))
      consensus <- byronList(h(3), if boundary then 2 else 4, DecodeField.Header)
      parsed <-
        if boundary then
          for
            epoch <- word(consensus(0), 64, DecodeField.Header)
            no <- difficulty(consensus(1))
            tagged <- ByronTransport.boundaryExtra(h(4)).leftMap(fail)
          yield (epoch, BigInt(0), no, None, ByronVersion.zero, tagged)
        else
          for
            slotId <- byronList(consensus(0), 2, DecodeField.EpochAndSlot)
            epoch <- word(slotId(0), 64, DecodeField.EpochAndSlot)
            inEpoch <- word(slotId(1), 64, DecodeField.EpochAndSlot)
            leader <- verificationKey(consensus(1))
            no <- difficulty(consensus(2))
            signature <- byronSignature(consensus(3))
            version <- ByronTransport.blockVersions(h(4)).leftMap(fail)
            signed = Bytes(
              Vector(0x85.toByte) ++ Vector(h(1), h(2), consensus(0), consensus(2), h(4))
                .flatMap(_.original.value)
            )
          yield (epoch, inEpoch, no, Some(ByronMain(leader, signature, signed)), version, false)
      (epoch, inEpoch, no, main, version, tagged) = parsed
    yield Header.UnsizedByron(
      raw,
      Blake2b.hash256.hash(
        Bytes(Vector(0x82.toByte, (if boundary then 0 else 1).toByte) ++ raw.value)
      ),
      boundary,
      epoch,
      inEpoch,
      epochSlots,
      no,
      Some(prev),
      magic,
      proof,
      main,
      version,
      tagged
    )

  /** A Byron `VerificationKey`: 64 bytes read with `decodeBytesCanonical` (`decCBORXPub`,
    * `eras/byron/crypto/src/Cardano/Crypto/Signing/VerificationKey.hs:96-97`, cardano-ledger
    * f649f975), so the length is in its shortest form, by the reader of every Byron key
    * ([[byron.ByronTransport.verificationKey]]). A `Signature` reads plain `decodeBytes`
    * (`Signing/Signature.hs:129-130`).
    */
  private def verificationKey(n: Node): Either[ChainError, Bytes] =
    ByronTransport.verificationKey(n, DecodeField.Header).leftMap(fail)

  /** `[2, [[epoch, issuer, delegate, cert], sig]]`: heavyweight delegation, the only kind; the kind
    * is a `Word8` (`Block/Header.hs:691-700`, cardano-ledger f649f975).
    */
  private def byronSignature(n: Node): Either[ChainError, ByronSignature] =
    for
      outer <- byronList(n, 2, DecodeField.ByronBlockSignature)
      kind <- word(outer(0), 8, DecodeField.ByronBlockSignature)
      _ <- Either.cond(
        kind == 2,
        (),
        fail(LedgerDecodeError.UnknownTag(DecodeField.ByronBlockSignature, kind))
      )
      proxy <- byronList(outer(1), 2, DecodeField.ByronBlockSignature)
      psk <- byronList(proxy(0), 4, DecodeField.DelegationCertificate)
      epoch <- word(psk(0), 64, DecodeField.DelegationEpoch)
      issuer <- verificationKey(psk(1))
      delegate <- verificationKey(psk(2))
      cert <- bytes(psk(3), 64, ByteStrings.Definite)
      sig <- bytes(proxy(1), 64, ByteStrings.Definite)
    yield ByronSignature.Delegated(epoch, issuer, delegate, cert, sig)

  /** A Byron list: definite and of `size` items (`enforceSize`). */
  private def byronList(n: Node, size: Int, site: DecodeSite): Either[ChainError, Vector[Node]] =
    ByronTransport.tuple(n, size, site).leftMap(fail)

  private def word(n: Node, bits: Int, site: DecodeSite): Either[ChainError, BigInt] =
    ByronTransport.word(n, bits, site).leftMap(fail)

  /** `ChainDifficulty`: a definite list of one `Word64` (`Common/ChainDifficulty.hs:47-50`,
    * cardano-ledger f649f975).
    */
  private def difficulty(n: Node): Either[ChainError, BigInt] =
    byronList(n, 1, DecodeField.ChainDifficulty).flatMap(d =>
      word(d(0), 64, DecodeField.ChainDifficulty)
    )

  /** `decodeInt32`: an unsigned or negative integer within `Int32`. */
  private def int32(n: Node): Either[ChainError, BigInt] =
    CborRead
      .int(n, DecodeField.NetworkMagic)
      .flatMap(v =>
        Either.cond(
          v >= Int32Min && v <= Int32Max,
          v,
          LedgerDecodeError.NumberOutOfRange(DecodeField.NetworkMagic, v, Int32Min, Int32Max)
        )
      )
      .leftMap(fail)

  private val Int32Min = BigInt(Int.MinValue)
  private val Int32Max = BigInt(Int.MaxValue)

  private[ledger] def optHash(n: Node): Either[ChainError, Option[Bytes]] =
    optHash(n, ByteStrings.Chunked)

  private[ledger] def optHash(
      n: Node,
      strings: ByteStrings
  ): Either[ChainError, Option[Bytes]] = n.value match
    case Value.Null => Right(None)
    case _          => bytes(n, 32, strings).map(Some(_))

  private[ledger] def fail(reason: LedgerDecodeError): ChainError =
    ChainError.Decode(DecodeField.Header, reason)
  private[ledger] def array(n: Node, size: Int): Either[ChainError, Vector[Node]] =
    CborRead.arrayN(n, size, DecodeField.Header).leftMap(fail)
  private[ledger] def record(n: Node, size: Int): Either[ChainError, Vector[Node]] =
    CborRead.record(n, size, DecodeField.Header).leftMap(fail)
  private[ledger] def uint(n: Node): Either[ChainError, BigInt] = n.value match
    case Value.UInt(v) => Right(v)
    case _ =>
      Left(
        fail(
          LedgerDecodeError.Expected(DecodeField.Header, LedgerDecodeError.Shape.Unsigned, n.value)
        )
      )
  // Shelley headers read a byte string in the form of the era's own decoder version, as the reference
  // does. Two decoder paths, both bottoming out in `decodeBytes`, which refuses an indefinite string
  // below decoder version 12 (`Decoder.hs:350-373`, cardano-ledger f649f975): the fixed-size fields —
  // the 448-byte KES signature and the VRF certificate's 64-byte output and 80-byte proof — use
  // `decodeFixedSized`, which is `rawDecodeFixedSized =<< decodeBytes` (`Decoder.hs:375-376`); the
  // issuer key, the VRF key, the previous hash and the body hash use their own `DecCBOR` instances —
  // `DecCBOR (VerKeyDSIGN)` (`DecCBOR.hs:472`) and `DecCBOR (Hash h a)` through
  // `DecCBOR ByteString = decodeBytes` (`DecCBOR.hs:353, 492-496`). A Shelley header is serialised and
  // decoded at the era's lowest protocol version — the header's own codec at ouroboros-consensus
  // 82ecba32: `Block.hs:337` is `encodeShelleyHeader = toEraCBOR @era`, and `:346` is the
  // `eraDecoder @era` inside `decodeShelleyHeader` — 2..9 from Shelley to Conway, so `Header.fromRaw`
  // passes `ByteStrings.of(DecoderVersion.of(era))` and every era Scarab reads takes a definite string.
  // A version a reader names (`fromRaw(era, raw, version)`) is read as given: from 12 a chunked string
  // is taken, as `decodeBytes` takes it there.
  //
  // The policy-less forms (`bytes(n, size)`, `optHash(n)`, `vrfCert(n)`) keep the policy this file had
  // before #437: `Chunked`. They serve `LeiosBlock`, which #437 did not measure (#570 Leios). The
  // Byron header reads at decoder version 1, `Definite` (#574). Evidence: #437.
  private[ledger] def bytes(n: Node, size: Int): Either[ChainError, Bytes] =
    bytes(n, size, ByteStrings.Chunked)

  private[ledger] def bytes(
      n: Node,
      size: Int,
      strings: ByteStrings
  ): Either[ChainError, Bytes] =
    CborRead.bytesN(n, size, DecodeField.Header)(using strings).leftMap(fail)

  /** [[bytes]] of `size`, or the post-quantum object `asObject` reads
    * ([[CborRead.bytesNOrObject]]).
    */
  private[ledger] def bytesOrObject(n: Node, size: Int)(
      asObject: Bytes => Option[PqObject]
  ): Either[ChainError, Bytes] =
    CborRead
      .bytesNOrObject(n, size, DecodeField.Header)(asObject)(using ByteStrings.Chunked)
      .leftMap(fail)
