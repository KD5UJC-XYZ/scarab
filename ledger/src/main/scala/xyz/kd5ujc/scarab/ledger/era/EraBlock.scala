// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import cats.syntax.all.*
import scala.annotation.unused
import xyz.kd5ujc.scarab.ledger.{LeiosBlock, Nonce, Unsigned}
import xyz.kd5ujc.scarab.ledger.Unsigned.Width.W32
import xyz.kd5ujc.scarab.ledger.state.{
  Allegra,
  Alonzo,
  Babbage,
  BlockIssuer,
  Conway,
  Dijkstra,
  EraTag,
  Hash32,
  KeyHash,
  Mary,
  Shelley,
  SlotNo
}

// A block and the classes of its body and header as the reference declares them (cardano-ledger
// 9df9f98c `libs/cardano-ledger-core/src/Cardano/Ledger/Core.hs:644-669`,
// `libs/cardano-ledger-core/src/Cardano/Ledger/Block.hs:51-158`,
// `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/BlockBody/Internal.hs:100-246`), with the
// members BBODY reads and Conway's and Dijkstra's instances. The reference's lenses are getters
// here: the rules only read a block. The members the rules do not read (`mkBasicBlockBody`,
// `blockHeaderSizeBlockHeaderG`, `ebReferencesAnnouncementBlockHeaderL`) come with their readers.

/** The block body of era `E` (`type BlockBody era`, `Core.hs:654`, cardano-ledger 9df9f98c):
  * Shelley's own (`ShelleyBlockBody era`,
  * `eras/shelley/impl/src/Cardano/Ledger/Shelley/BlockBody/Internal.hs:106-107`, cardano-ledger
  * f649f975), Alonzo's own and Babbage's Alonzo's (`AlonzoBlockBody era`,
  * `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/BlockBody/Internal.hs:98`,
  * `eras/babbage/impl/src/Cardano/Ledger/Babbage/BlockBody.hs:15`, cardano-ledger f649f975),
  * Conway's Alonzo's (`eras/conway/impl/src/Cardano/Ledger/Conway/BlockBody.hs:14-15`,
  * cardano-ledger f649f975) and Dijkstra's own.
  */
type BlockBody[E <: EraTag] = E match
  case Shelley  => ShelleyBlockBody[Shelley]
  case Allegra  => ShelleyBlockBody[Allegra]
  case Mary     => ShelleyBlockBody[Mary]
  case Alonzo   => AlonzoBlockBody[Alonzo]
  case Babbage  => AlonzoBlockBody[Babbage]
  case Conway   => conway.ConwayBlockBody
  case Dijkstra => dijkstra.DijkstraBlockBody

/** `data Block h era = Block {blockHeader :: h, blockBody :: BlockBody era}` (`Block.hs:51-55`,
  * cardano-ledger 9df9f98c): a header of type `H` and the era's body.
  */
final case class Block[H, E <: EraTag](blockHeader: H, blockBody: BlockBody[E])

/** `data BlockHeaderVersionInfo` (`Block.hs:151-158`, cardano-ledger 9df9f98c): what the block's
  * producer reports of its version, two `Word32`, neither validated when decoded.
  *
  * @param bhviHighestSupportedMajorVersion
  *   the highest major protocol version the producer can hard fork into
  * @param bhviSelfReportedSoftwareTag
  *   a value of the producer's software, which the ledger does not interpret
  */
final case class BlockHeaderVersionInfo(
    bhviHighestSupportedMajorVersion: Unsigned[W32],
    bhviSelfReportedSoftwareTag: Unsigned[W32]
)

object BlockHeaderVersionInfo:
  /** The two words, or none where one is outside `Word32`. */
  def of(highest: BigInt, tag: BigInt): Option[BlockHeaderVersionInfo] =
    (Unsigned.from[W32](highest), Unsigned.from[W32](tag)).mapN(BlockHeaderVersionInfo(_, _))

  given CanEqual[BlockHeaderVersionInfo, BlockHeaderVersionInfo] = CanEqual.derived

/** `PerasCert` (`Dijkstra/BlockBody/Internal.hs:221-226`, cardano-ledger 9df9f98c): a placeholder
  * of the build, a byte array, which its block decoder reads as a byte string.
  */
final case class PerasCert(bytes: xyz.kd5ujc.scarab.codec.Bytes)

object PerasCert:
  given CanEqual[PerasCert, PerasCert] = CanEqual.derived

/** `class EraTx era => EraBlockBody era` (`Core.hs:644-669`, cardano-ledger 9df9f98c): the
  * transactions of a body, its hash and its size. The superclass is a member ([[txOf]]).
  */
trait EraBlockBody[E <: EraTag]:
  /** The transactions' class. */
  def txOf: EraTx[E]

  /** `txSeqBlockBodyL`: the body's top-level transactions, in order. */
  def txSeqBlockBody(body: BlockBody[E]): Vector[Tx[TxLevel.Top, E]]

  /** `hashBlockBody`: the hash the body's header commits to. */
  def hashBlockBody(body: BlockBody[E]): Hash32

  /** `blockBodySize`: the body's size in bytes at the protocol version, the reference's `Int`. */
  def blockBodySize(protVer: ProtVer, body: BlockBody[E]): Long

/** `class EraBlockBody era => DijkstraEraBlockBody era` (`Dijkstra/BlockBody/Internal.hs:130-135`,
  * cardano-ledger 9df9f98c): the body's Leios and Peras certificates.
  */
trait DijkstraEraBlockBody[E <: EraTag] extends EraBlockBody[E]:
  /** `leiosCertBlockBodyL`. */
  def leiosCertBlockBody(body: BlockBody[E]): Option[LeiosBlock.CertificateBytes]

  /** `perasCertBlockBodyL`. */
  def perasCertBlockBody(body: BlockBody[E]): Option[PerasCert]

object EraBlockBody:
  given shelley: EraBlockBody[Shelley] = ShelleyBlockBody.shelley
  given allegra: EraBlockBody[Allegra] = ShelleyBlockBody.allegra
  given mary: EraBlockBody[Mary] = ShelleyBlockBody.mary
  given alonzo: EraBlockBody[Alonzo] = AlonzoBlockBody.alonzo
  given babbage: EraBlockBody[Babbage] = AlonzoBlockBody.babbage
  given conway: EraBlockBody[Conway] = xyz.kd5ujc.scarab.ledger.era.conway.ConwayBlockBody.instance

  given dijkstra: DijkstraEraBlockBody[Dijkstra] =
    xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraBlockBody.instance

object DijkstraEraBlockBody:
  given dijkstra: DijkstraEraBlockBody[Dijkstra] = EraBlockBody.dijkstra

/** `class Era era => EraBlockHeader h era` (`Block.hs:120-125`, cardano-ledger 9df9f98c): what the
  * header `H` of a block of era `E` gives.
  */
trait EraBlockHeader[H, E <: EraTag]:
  /** `blockIssuerBlockHeaderG`: the hash of the issuer's cold key. */
  def blockIssuerBlockHeader(block: Block[H, E]): KeyHash[BlockIssuer]

  /** `blockBodySizeBlockHeaderL`: the body size the header declares, a `Word32`. */
  def blockBodySizeBlockHeader(block: Block[H, E]): Long

  /** `blockBodyHashBlockHeaderL`: the body hash the header declares. */
  def blockBodyHashBlockHeader(block: Block[H, E]): Hash32

  /** `slotNoBlockHeaderL`. */
  def slotNoBlockHeader(block: Block[H, E]): SlotNo

/** `class Era era => TPraosEraBlockHeader h era` (`Block.hs:127`, cardano-ledger 9df9f98c): the
  * class of a TPraos header, which has no member, as Alonzo's `ApplyBlock` asks for it beside
  * `EraBlockHeader` (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo.hs:122`, cardano-ledger 9df9f98c).
  * At f649f975 there is no such class and Alonzo asks for `EraBlockHeader` alone (`Alonzo.hs:119`);
  * the class marks the header of the TPraos eras, as [[PraosEraBlockHeader]] marks the Praos eras'
  * with the protocol version they read.
  */
trait TPraosEraBlockHeader[H, E <: EraTag]

/** `class Era era => PraosEraBlockHeader h era` (`Block.hs:129-130`, cardano-ledger 9df9f98c): the
  * protocol version a Praos header declares. At f649f975 the member is `EraBlockHeader` 's
  * (`Block.hs:146-152`), and its one reader is Conway's BBODY (`Conway/Rules/Bbody.hs:295`); a
  * class of its own leaves Dijkstra's header without it, as the build's Leios header has no
  * protocol version (`libs/cardano-protocol/src/Cardano/Protocol/Leios/BlockHeader.hs`,
  * cardano-ledger 9df9f98c, which instantiates no `PraosEraBlockHeader`).
  */
trait PraosEraBlockHeader[H, E <: EraTag]:
  /** `protVerBlockHeaderL`: the protocol version of the header's body. */
  def protVerBlockHeader(block: Block[H, E]): ProtVer

/** `class Era era => LeiosEraBlockHeader h era` (`Block.hs:132-147`, cardano-ledger 9df9f98c). */
trait LeiosEraBlockHeader[H, E <: EraTag]:
  /** `prevNonceBlockHeaderL`: the class's default, the neutral nonce, which no header of the build
    * overrides (`Block.hs:140-141`, cardano-ledger 9df9f98c).
    */
  def prevNonceBlockHeader(@unused block: Block[H, E]): Nonce = Nonce.Neutral

  /** `versionInfoBlockHeaderL`. */
  def versionInfoBlockHeader(block: Block[H, E]): BlockHeaderVersionInfo

  /** `ebReferencesAnnouncementBlockHeaderL` (`Block.hs:155`, cardano-ledger 2db03976): the endorser
    * block the header announces, if any.
    */
  def ebReferencesAnnouncementBlockHeader(
      block: Block[H, E]
  ): Option[xyz.kd5ujc.scarab.ledger.EbReferencesAnnouncement]

  /** `blockBodyContainsLeiosCertBlockHeaderL` (`Block.hs:157`, cardano-ledger 2db03976, 835d2863b):
    * whether the header says the body holds a Leios certificate.
    */
  def blockBodyContainsLeiosCertBlockHeader(block: Block[H, E]): Boolean

  /** `blockHeaderHashBlockHeaderG` (`Block.hs:132`, cardano-ledger 2db03976, 1c6c729f3): the
    * header's hash. The reference's member is `EraBlockHeader` 's, which every era's header has;
    * only Dijkstra's BBODY reads it, so here it is the Leios header's, as the other members of
    * `EraBlockHeader` no rule reads (`blockHeaderSizeBlockHeaderG`) are not held at all.
    */
  def blockHeaderHashBlockHeader(block: Block[H, E]): Hash32

object EraBlockHeader:
  given shelley: EraBlockHeader[TPraosBlockHeader, Shelley] = TPraosBlockHeader.shelley

  given allegra: EraBlockHeader[TPraosBlockHeader, Allegra] = TPraosBlockHeader.allegra

  given mary: EraBlockHeader[TPraosBlockHeader, Mary] = TPraosBlockHeader.mary

  given alonzo: EraBlockHeader[TPraosBlockHeader, Alonzo] = TPraosBlockHeader.alonzo

  given babbage: EraBlockHeader[PraosBlockHeader, Babbage] = PraosBlockHeader.babbage

  given conway: EraBlockHeader[xyz.kd5ujc.scarab.ledger.era.conway.ConwayBlockHeader, Conway] =
    xyz.kd5ujc.scarab.ledger.era.conway.ConwayBlockHeader.instance

  given dijkstra: EraBlockHeader[
    xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraBlockHeader,
    Dijkstra
  ] = xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraBlockHeader.instance

object LeiosEraBlockHeader:
  given dijkstra: LeiosEraBlockHeader[
    xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraBlockHeader,
    Dijkstra
  ] = xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraBlockHeader.instance

object TPraosEraBlockHeader:
  given shelley: TPraosEraBlockHeader[TPraosBlockHeader, Shelley] = TPraosBlockHeader.shelley

  given allegra: TPraosEraBlockHeader[TPraosBlockHeader, Allegra] = TPraosBlockHeader.allegra

  given mary: TPraosEraBlockHeader[TPraosBlockHeader, Mary] = TPraosBlockHeader.mary

  given alonzo: TPraosEraBlockHeader[TPraosBlockHeader, Alonzo] = TPraosBlockHeader.alonzo

object PraosEraBlockHeader:
  given babbage: PraosEraBlockHeader[PraosBlockHeader, Babbage] = PraosBlockHeader.babbage

  given conway: PraosEraBlockHeader[xyz.kd5ujc.scarab.ledger.era.conway.ConwayBlockHeader, Conway] =
    xyz.kd5ujc.scarab.ledger.era.conway.ConwayBlockHeader.instance
