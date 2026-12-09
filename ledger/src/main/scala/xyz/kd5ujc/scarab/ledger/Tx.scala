// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, Node, Rational, Unique}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.plutus.ExUnits
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}

/** DRep a stake credential delegates its vote to. */
enum DRep:
  case Registered(credential: Credential)
  case AlwaysAbstain
  case AlwaysNoConfidence

  def render: String = this match
    case Registered(Credential.Key(h))    => s"drep-keyHash-${h.hex}"
    case Registered(Credential.Script(h)) => s"drep-scriptHash-${h.hex}"
    case AlwaysAbstain                    => "drep-alwaysAbstain"
    case AlwaysNoConfidence               => "drep-alwaysNoConfidence"

object DRep:
  /** The derived `Ord DRep` (`libs/cardano-ledger-core/src/Cardano/Ledger/DRep.hs:67-72`,
    * cardano-ledger 29a7d656): a key hash, a script hash, abstain, no confidence, in the order of
    * the constructors, then the hash, whose `Ord` is that of [[Bytes]].
    */
  given Ordering[DRep] = (a, b) =>
    def rank(d: DRep): Int = d match
      case Registered(Credential.Key(_))    => 0
      case Registered(Credential.Script(_)) => 1
      case AlwaysAbstain                    => 2
      case AlwaysNoConfidence               => 3
    (a, b) match
      case (Registered(x), Registered(y)) if rank(a) == rank(b) =>
        summon[Ordering[Credential]].compare(x, y)
      case _ => Integer.compare(rank(a), rank(b))

  def decode(n: Node)(using ByteStrings): Either[LedgerDecodeError, DRep] =
    CborRead.array(n, DecodeField.Drep).flatMap {
      case Vector(t, h) =>
        // `Summands "DRep"` (`DRep.hs:90-99`): the tag is a full-width `Word`
        (
          CborRead.uint(t, DecodeField.Drep),
          CborRead.bytesN(h, 28, DecodeField.DrepHash)
        ).tupled
          .flatMap { (tag, hash) =>
            CborRead.small(tag) match
              case Some(0) => Right(Registered(Credential.Key(hash)))
              case Some(1) => Right(Registered(Credential.Script(hash)))
              case _       => Left(LedgerDecodeError.UnknownTag(DecodeField.Drep, tag))
          }
      case Vector(t) =>
        CborRead.uint(t, DecodeField.Drep).flatMap { tag =>
          CborRead.small(tag) match
            case Some(2) => Right(AlwaysAbstain)
            case Some(3) => Right(AlwaysNoConfidence)
            case _       => Left(LedgerDecodeError.UnknownTag(DecodeField.Drep, tag))
        }
      case _ =>
        Left(LedgerDecodeError.Expected(DecodeField.Drep, LedgerDecodeError.Shape.Array, n.value))
    }

/** The comparison key of a pool registration: the parameters without the fields Scarab keeps as
  * their original encodings, and the meaning of those.
  */
private[ledger] final case class PoolIdentity(
    fixed: PoolParams,
    relays: Semantic,
    metadata: Option[Semantic]
)

final case class PoolParams(
    operator: Bytes,
    vrfKeyHash: Bytes,
    pledge: BigInt,
    cost: BigInt,
    margin: Rational,
    rewardAccount: RewardAccount,
    owners: Set[Bytes],
    relays: Bytes,
    metadata: Option[Bytes]
)

object PoolParams:
  /** `PoolMetadata` (`State/StakePool.hs:516-524`, f649f975) of a registration in a body read at
    * `version`: its url is a `Url` ([[CborRead.url]]); the hash is arbitrary bytes, whose upper
    * bound POOL, rather than decoding, enforces after protocol 4.0. The original metadata term is
    * kept for hashing, snapshots and transaction presentation.
    */
  private[ledger] def decodeMetadata(raw: Bytes, version: DecoderVersion)(using
      ByteStrings
  ): Either[LedgerDecodeError, Bytes] =
    metadata(raw, CborRead.url(_, DecodeField.PoolMetadataURL, version))

  /** `DecCBOR PoolMetadata` at `version` in the build of `layout` (cardano-ledger f649f975
    * `State/StakePool.hs:522-524`, 9df9f98c `:683-685`), as a stored record of the state is read:
    * `decodeRecordNamed` of two items, a `Url` (`BaseTypes.hs:678-685`: at most 64 bytes of UTF-8
    * below version 9 and 128 from it) and the hash, a byte string (`decodeByteArray`, definite
    * below version 12 and definite or chunked from it in both builds, [[ByteStrings.of]]). The
    * `Url` 's text is `decodeString`, which differs by build: f649f975 takes definite text at every
    * version ([[CborRead.text]]), and 9df9f98c also chunked text from version 12
    * (`Decoding/Decoder.hs:1564-1598`). The result is the hash.
    */
  private[ledger] def metadataAt(
      raw: Bytes,
      version: DecoderVersion,
      layout: StateLayout
  ): Either[LedgerDecodeError, Bytes] =
    given ByteStrings = ByteStrings.of(version)
    metadata(raw, urlAt(_, version, layout))

  /** A `Url` read at `version` in the build of `layout` ([[metadataAt]]). */
  private def urlAt(
      n: Node,
      version: DecoderVersion,
      layout: StateLayout
  ): Either[LedgerDecodeError, String] =
    val text = layout match
      case StateLayout.Leios if version.atLeast(12) =>
        CborRead
          .indefinite(n)
          .map(_._1)
          .toRight(
            LedgerDecodeError
              .Expected(DecodeField.PoolMetadataURL, LedgerDecodeError.Shape.Text, n.value)
          )
      case StateLayout.Leios | StateLayout.Node11_1 => CborRead.text(n, DecodeField.PoolMetadataURL)
    text.flatMap { s =>
      val limit = if version.atLeast(9) then 128 else 64
      val size = s.getBytes(java.nio.charset.StandardCharsets.UTF_8).length
      Either.cond(
        size <= limit,
        s,
        LedgerDecodeError.TextTooLong(DecodeField.PoolMetadataURL, limit, size)
      )
    }

  /** The hash of a metadata term the body decoder took ([[decodeMetadata]]), for POOL. */
  private[ledger] def metadataHash(
      raw: Bytes
  )(using ByteStrings): Either[LedgerDecodeError, Bytes] =
    metadata(raw, CborRead.text(_, DecodeField.PoolMetadataURL))

  private def metadata(raw: Bytes, url: Node => Either[LedgerDecodeError, String])(using
      ByteStrings
  ): Either[LedgerDecodeError, Bytes] =
    for
      node <- CborRead.decode(raw)
      fields <- CborRead.arrayN(node, 2, DecodeField.PoolMetadata)
      _ <- url(fields(0))
      hash <- CborRead.bytes(fields(1), DecodeField.PoolMetadataHash)
    yield hash

  /** The values the reference's derived `Ord StakePoolParams` compares
    * (`State/StakePool.hs:424-435`, f649f975): the relays (`StrictSeq StakePoolRelay`) and the
    * metadata (`PoolMetadata`, derived `Ord`, `State/StakePool.hs:293-297`) as what they mean, not
    * as their original encodings.
    */
  private[ledger] def identity(p: PoolParams): PoolIdentity =
    PoolIdentity(
      p.copy(relays = Bytes.empty, metadata = None),
      Semantic.ofBytes(p.relays),
      p.metadata.map(Semantic.ofBytes)
    )

  extension (p: PoolParams)
    /** The parameters of a registered pool as the reference reads them back: `StakePoolState` and
      * `StakePoolSnapShot` keep the reward account's credential only (`mkStakePoolState`,
      * `State/StakePool.hs:256-269`), and `stakePoolStateToStakePoolParams`
      * (`State/StakePool.hs:275-292`) puts the account on the node's `network`. A registration
      * before protocol version 5 may name an account on another network (B22); the future
      * parameters of a re-registration keep it (`StakePoolParams`).
      */
    def registeredOn(network: Int): PoolParams =
      if p.rewardAccount.network == network then p
      else p.copy(rewardAccount = p.rewardAccount.copy(network = network))

/** Kept temporarily under FMT-1 solely for `storage/haskell/state/ConwayCodecs.scala`
  * (`certificate`/`certificates`) until the owner-approved follow-up `(storage)!` PR drops those
  * codecs. Never use in rules, decoders, fuzz targets, tools, or tests.
  */
enum Certificate:
  case Register(credential: Credential, deposit: Option[BigInt])
  case Unregister(credential: Credential, refund: Option[BigInt])
  case Delegate(
      credential: Credential,
      pool: Option[Bytes],
      drep: Option[DRep],
      deposit: Option[BigInt]
  )
  case RegisterPool(params: PoolParams)
  case RetirePool(pool: Bytes, epoch: BigInt)

  /** Pre-Conway genesis key delegation (tag 5). */
  case GenesisDelegate(genesisKey: Bytes, delegate: Bytes, vrf: Bytes)

  /** Pre-Conway move of instantaneous rewards (tag 6): either a coin amount moved to the other pot,
    * or per-credential amounts (deltas from Alonzo) paid from `pot`.
    */
  case MoveRewards(pot: Pot, transfer: Either[BigInt, Map[Credential, BigInt]])
  case RegisterDRep(credential: Credential, deposit: BigInt, anchor: Option[Anchor] = None)
  case UnregisterDRep(credential: Credential, refund: BigInt)
  case UpdateDRep(credential: Credential, anchor: Option[Anchor] = None)
  case CommitteeAuthorize(cold: Credential, hot: Credential)
  case CommitteeResign(cold: Credential, anchor: Option[Anchor] = None)

enum Pot:
  case Reserves
  case Treasury

/** A pre-Conway protocol-parameter update proposal: per genesis key hash the proposed fields, and
  * the epoch the proposal targets.
  */
final case class Update(proposals: Map[Bytes, ParamUpdate], epoch: BigInt)

/** A Byron bootstrap witness: `[vkey, signature, chain_code, attributes]`. */
final case class BootstrapWitness(
    vkey: Bytes,
    signature: Bytes,
    chainCode: Bytes,
    attributes: Bytes
):
  /** The address root this witness authorises: `blake2b-224(sha3-256([0, [0, vkey‖chaincode],
    * attributes]))`, with the attributes spliced in as the original CBOR map. As in
    * `bootstrapWitKeyHash` (`Keys/Bootstrap.hs:112-146`, cardano-ledger f649f975), the prefix names
    * a 64-byte key whatever the chain code's length, and the chain code is hashed as read.
    */
  lazy val addressRoot: Bytes =
    val prefix = Vector(0x83, 0x00, 0x82, 0x00, 0x58, 0x40).map(_.toByte)
    val data = prefix ++ vkey.value ++ chainCode.value ++ attributes.value
    val sha3 = java.security.MessageDigest.getInstance("SHA3-256").digest(data.toArray)
    Blake2b.hash224.hash(Bytes.fromArray(sha3))

object BootstrapWitness:
  /** The witnesses a set of bootstrap witnesses holds: `Set.fromList` of every witness read, in the
    * order written (from Shelley's `Set.fromList <$> decodeList decCBOR` to Conway's
    * `decodeNonEmptyList`, `eras/shelley/impl/src/Cardano/Ledger/Shelley/TxWits.hs:246-249` and
    * `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:613-668`, cardano-ledger f649f975) under
    * `Ord BootstrapWitness`, which compares the address roots alone
    * (`libs/cardano-ledger-core/src/Cardano/Ledger/Keys/Bootstrap.hs:108-109`). Of the witnesses
    * with one root, which differ in their signatures or in how their chain code and attributes
    * split the hashed bytes, the set keeps the last one read (`Data.Set.insert` replaces an equal
    * element), even when a copy of another of them came before it, and it holds them in the order
    * of their roots. Only the kept witnesses' signatures are checked (`validateVerifiedWits`,
    * `Shelley/Rules/Utxow.hs:391-407`).
    */
  def set(read: Vector[BootstrapWitness]): Vector[BootstrapWitness] =
    Unique.firstsBy(read.reverse)(_.addressRoot).sortBy(_.addressRoot)

  /** Alonzo's `addrWitsSetDecoder` refuses repeated roots from version 12
    * (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:613-641`, f649f975).
    */
  def set(
      read: Vector[BootstrapWitness],
      version: DecoderVersion
  ): Either[LedgerDecodeError, Vector[BootstrapWitness]] =
    if version.atLeast(12) then
      CborRead.unique(read.map(_.addressRoot), DecodeField.BootstrapWitnesses).as(set(read))
    else Right(set(read))

  /** `DecCBOR ChainCode` (`libs/cardano-ledger-core/src/Cardano/Ledger/Keys/Bootstrap.hs:72-78`,
    * cardano-ledger f649f975): a byte string of any length, which must be 32 bytes from decoder
    * version 12 (`whenDecoderVersionAtLeast (natVersion @12)`). Shelley to Conway are read at 2 to
    * 9, so their chain codes have any length.
    */
  def chainCode(n: Node, version: DecoderVersion)(using
      ByteStrings
  ): Either[LedgerDecodeError, Bytes] =
    CborRead
      .bytes(n, DecodeField.ChainCode)
      .flatMap(code =>
        Either.cond(
          !version.atLeast(12) || code.size == 32,
          code,
          LedgerDecodeError.ByteLength(DecodeField.ChainCode, 32, code.size)
        )
      )

/** A redeemer: purpose tag (0 spend, 1 mint, 2 cert, 3 reward, 4 vote, 5 propose), index, data and
  * the execution units budget.
  */
final case class Redeemer(tag: Int, index: BigInt, data: Bytes, exUnits: ExUnits)

object Redeemer:
  /** The largest purpose tag of the era's `PlutusPurpose`. Alonzo's `AlonzoPlutusPurpose`, which
    * Babbage reads too (`eras/babbage/impl/src/Cardano/Ledger/Babbage/Scripts.hs:61`), has spend,
    * mint, cert and reward, 0 to 3
    * (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Scripts.hs:383-397`, cardano-ledger f649f975);
    * Conway's `ConwayPlutusPurpose` adds vote and propose, 0 to 5
    * (`eras/conway/impl/src/Cardano/Ledger/Conway/Scripts.hs:280-296`).
    */
  def maxTag(era: Era): Int = if era.ordinal >= Era.Conway.ordinal then 5 else 3

  /** A redeemer's purpose, the tag and the index, as `decCBORGroup` of the era's
    * `PlutusPurpose AsIx` reads them in both forms of the redeemers: the tag a `Word8`
    * (`decodeWord8`) that names one of the era's purposes ([[maxTag]]), any other failing before
    * the index is read, and the index an `AsIx Word32` (`decodeWord32`; `Alonzo/Scripts.hs:281-283,
    * 332-336`, `Conway/Scripts.hs:202-208`; `Decoding/DecCBOR.hs:157-159`). A tag beyond a `Word8`
    * is refused as one, never read as its low bits.
    */
  private[ledger] def purpose(
      tag: Node,
      index: Node,
      era: Era
  ): Either[LedgerDecodeError, (Int, BigInt)] =
    for
      t <- Unsigned.read[Unsigned.Width.W8](tag, DecodeField.RedeemerTag).map(_.value)
      _ <- Either.cond(
        t <= maxTag(era),
        (),
        LedgerDecodeError.UnknownTag(DecodeField.RedeemerTag, t)
      )
      i <- Unsigned.read[Unsigned.Width.W32](index, DecodeField.RedeemerIndex)
    yield (t.toInt, i.value)
