// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value}
import xyz.kd5ujc.scarab.ledger.dijkstra as flat
import xyz.kd5ujc.scarab.ledger.era.{EraTxError, Tx, TxLevel, dijkstra as typed}
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTx
import xyz.kd5ujc.scarab.ledger.era.dijkstra.EndorserBlock
import xyz.kd5ujc.scarab.ledger.era.rules.{DijkstraClosure, LeiosClosureDefect}
import xyz.kd5ujc.scarab.ledger.state.Dijkstra
import xyz.kd5ujc.scarab.protocol.{
  EbHash,
  Era,
  HfcHeader,
  LeiosTxHash,
  NtNHeader,
  ReferenceBuild,
  StateLayout
}

/** The readers of blocks, headers and Dijkstra's parts for the tests that are of no build: each
  * reads as the build that fixed its era's recorded data, the Leios build for Dijkstra and release
  * 11.1 before. In main sources every reader takes the build it reads as; a test of what a build
  * reads names it too.
  */
object EraDefaultReaders:
  /** The build the recorded data of `era` is read as. */
  def buildOf(era: Era): ReferenceBuild =
    if era == Era.Dijkstra then ReferenceBuild.Leios else ReferenceBuild.Release11_1

  /** [[buildOf]] of the era the tag of the block `raw` names, any other bytes' release 11.1. */
  def buildOfBlock(raw: Bytes): ReferenceBuild =
    val head = raw.headOption.fold(0)(_ & 31) match
      case 24 => 2
      case 25 => 3
      case 26 => 5
      case 27 => 9
      case _  => 1
    Cbor.decodePrefix(raw.drop(head), Cbor.Limits.Unbounded).toOption.map(_.value) match
      case Some(Value.UInt(tag)) => Era.fromBlockTag(tag).fold(ReferenceBuild.Release11_1)(buildOf)
      case _                     => ReferenceBuild.Release11_1

  private val leios = ReferenceBuild.Leios

  extension (block: Block.type)
    def decode(raw: Bytes, byronEpochSlots: BigInt): Either[ChainError, Block] =
      block.decode(raw, byronEpochSlots, buildOfBlock(raw))
    def decode(
        raw: Bytes,
        byronEpochSlots: BigInt,
        version: Era => DecoderVersion
    ): Either[ChainError, Block] =
      block.decode(raw, byronEpochSlots, version, buildOfBlock(raw))
    def decodeShelley(raw: Bytes): Either[ChainError, Block] =
      block.decodeShelley(raw, buildOfBlock(raw))
    def decodeShelley(raw: Bytes, version: Era => DecoderVersion): Either[ChainError, Block] =
      block.decodeShelley(raw, version, buildOfBlock(raw))
    def decodeHeader(raw: Bytes, byronEpochSlots: BigInt): Either[ChainError, Header] =
      block.decodeHeader(raw, byronEpochSlots, buildOfBlock(raw))

  extension (header: Header.type)
    def fromEnvelope(envelope: Bytes, byronEpochSlots: BigInt): Either[ChainError, Header] =
      NtNHeader.codec
        .decode(envelope)
        .fold(
          _ => header.fromEnvelope(envelope, byronEpochSlots, ReferenceBuild.Release11_1),
          h => header.fromNtN(h, byronEpochSlots, buildOf(h.era))
        )
    def fromNtN(h: NtNHeader, byronEpochSlots: BigInt): Either[ChainError, Header] =
      header.fromNtN(h, byronEpochSlots, buildOf(h.era))
    def fromRaw(era: Era, raw: Bytes): Either[ChainError, Header.Shelley] =
      header.fromRaw(era, raw, buildOf(era))
    def fromRaw(
        era: Era,
        raw: Bytes,
        version: DecoderVersion
    ): Either[ChainError, Header.Shelley] =
      header.fromRaw(era, raw, version, buildOf(era))

  extension (transport: BlockTransport.type)
    def check(announced: Header, raw: Bytes): Either[BlockTransportError, Block] =
      transport.check(announced, raw, buildOfBlock(raw))
    def checkWith(
        announced: Header,
        raw: Bytes,
        readTx: (Block.Transaction, Era, StateLayout) => Either[EraTxError, Unit]
    ): Either[BlockTransportError, Block] =
      transport.checkWith(announced, raw, buildOfBlock(raw), readTx)

    def matches(announced: Header, block: Block): Either[BlockTransportError, Block] =
      transport.matchesWith(
        announced,
        block,
        BlockTransport.decodeEraTx,
        StateLayout.of(buildOf(announced.era))
      )

  extension (shapes: DetachedRecords.Shapes.type)
    /** A block's shape, each era's at its own decoder version and [[buildOf]] it. */
    def blockShape(raw: Bytes): DetachedRecords.Shape =
      shapes.blockAt(DecoderVersion.of, buildOfBlock(raw))

  extension (decoded: era.DecodedBlock.type)
    def decode(raw: Bytes): Either[ChainError, Either[Block, era.DecodedBlock]] =
      decoded.decode(raw, buildOfBlock(raw))

  extension (envelope: TxEnvelope.type)
    def parts(node: Node, era: Era): Either[LedgerDecodeError, Block.Transaction] =
      envelope.parts(node, era, buildOf(era))

  extension (header: LeiosHeader.type)
    def byEra(h: HfcHeader): Either[ChainError, Header.Shelley] = header.byEra(h, leios)

  extension (block: LeiosBlock.type)
    def decode(raw: Bytes): Either[ChainError, LeiosBlock] = block.decode(raw, leios)
    def decodeWith(
        raw: Bytes,
        reader: Node => Either[EraTxError, typed.DijkstraTx[TxLevel.Top]]
    ): Either[ChainError, LeiosBlock] = block.decodeWith(raw, reader, leios)
    def certificate(n: Node): Either[ChainError, LeiosBlock.CertificateBytes] =
      block.certificate(n, leios)
    def withEndorserBlockTxs(b: LeiosBlock, txs: Vector[Bytes]): Either[(Int, EraTxError), Bytes] =
      block.withEndorserBlockTxs(b, txs, leios)

  extension (closure: DijkstraClosure.type)
    def deserializeTxForLeios(raw: Bytes): Either[EraTxError, Tx[TxLevel.Top, Dijkstra]] =
      closure.deserializeTxForLeios(raw, leios)
    def resolveLeiosClosure(
        eb: EbHash,
        stored: Option[Vector[(LeiosTxHash, Bytes)]]
    ): Either[LeiosClosureDefect, Vector[(LeiosTxHash, Tx[TxLevel.Top, Dijkstra])]] =
      closure.resolveLeiosClosure(eb, stored, leios)
    def resolveEndorserBlock(
        eb: EbHash,
        references: Option[Bytes],
        stored: Option[Vector[(LeiosTxHash, Bytes)]]
    ): Either[LeiosClosureDefect, EndorserBlock] =
      closure.resolveEndorserBlock(eb, references, stored, leios)

  extension (tx: typed.DijkstraTx.type)
    def inBlock(n: Node): Either[EraTxError, typed.DijkstraTx[TxLevel.Top]] =
      tx.inBlockFor(leios)(n)
    def submitted(n: Node): Either[EraTxError, typed.DijkstraTx[TxLevel.Top]] =
      tx.submittedFor(leios)(n)
    def fromSubmission(raw: Bytes): Either[EraTxError, typed.DijkstraTx[TxLevel.Top]] =
      tx.fromSubmission(raw, leios)
    def translate(
        conway: ConwayTx
    ): Either[typed.DijkstraTxTranslationError, typed.DijkstraTx[TxLevel.Top]] =
      tx.translate(conway, leios)

  extension (block: typed.DijkstraBlock.type)
    def decode(
        raw: Bytes
    ): Either[typed.DijkstraBlockError, era.Block[typed.DijkstraBlockHeader, Dijkstra]] =
      block.decode(raw, leios)
    def decodeWith(
        raw: Bytes,
        reader: Node => Either[EraTxError, typed.DijkstraTx[TxLevel.Top]]
    ): Either[typed.DijkstraBlockError, era.Block[typed.DijkstraBlockHeader, Dijkstra]] =
      block.decodeWith(raw, reader, leios)

  extension (references: typed.EbReferences.type)
    def decode(bytes: Bytes): Either[LedgerDecodeError, typed.EbReferences] =
      references.decode(bytes, leios)

  extension (output: typed.DijkstraTxOut.type)
    def decode(n: Node): Either[EraTxError, typed.DijkstraTxOut] = output.decode(n, leios)

  extension (wits: typed.DijkstraTxWits.type)
    def decode(n: Node): Either[EraTxError, typed.DijkstraTxWits] = wits.decode(n, leios)

  extension (auxiliary: typed.DijkstraTxAuxData.type)
    def decode(n: Node): Either[EraTxError, typed.DijkstraTxAuxData] = auxiliary.decode(n, leios)

  extension (script: typed.DijkstraScript.type)
    def decode(n: Node): Either[EraTxError, typed.DijkstraScript] = script.decode(n, leios)

  extension (script: typed.DijkstraNativeScript.type)
    def decode(n: Node): Either[EraTxError, typed.DijkstraNativeScript] = script.decode(n, leios)

  extension (output: flat.DijkstraTxOut.type)
    def decode(n: Node)(using ByteStrings): Either[LedgerDecodeError, flat.DijkstraTxOut] =
      output.decode(n, leios)
    def list(n: Node)(using ByteStrings): Either[LedgerDecodeError, Vector[flat.DijkstraTxOut]] =
      output.list(n, leios)

  extension (value: flat.DijkstraValue.type)
    def decode(n: Node)(using ByteStrings): Either[LedgerDecodeError, flat.DijkstraValue] =
      value.decode(n, leios)

  extension (certificate: flat.DijkstraCert.type)
    def decode(n: Node): Either[LedgerDecodeError, flat.DijkstraCert] =
      certificate.decode(n, leios)
    def set(n: Node): Either[LedgerDecodeError, Vector[flat.DijkstraCert]] =
      certificate.set(n, leios)

  extension (voting: flat.DijkstraVoting.type)
    def procedures(n: Node): Either[
      LedgerDecodeError,
      Vector[(flat.DijkstraVoter, Vector[(flat.DijkstraGovActionId, flat.DijkstraVotingProcedure)])]
    ] = voting.procedures(n, leios)

  extension (relay: flat.DijkstraRelay.type)
    def decode(n: Node): Either[LedgerDecodeError, flat.DijkstraRelay] = relay.decode(n, leios)

  extension (anchor: flat.DijkstraAnchor.type)
    def decode(n: Node): Either[LedgerDecodeError, flat.DijkstraAnchor] = anchor.decode(n, leios)

  extension (proposal: flat.DijkstraProposal.type)
    def decode(n: Node): Either[LedgerDecodeError, flat.DijkstraProposal] =
      proposal.decode(n, leios)
    def set(n: Node): Either[LedgerDecodeError, Vector[flat.DijkstraProposal]] =
      proposal.set(n, leios)

  extension (update: flat.DijkstraParamUpdate.type)
    def decode(n: Node): Either[LedgerDecodeError, flat.DijkstraParamUpdate] =
      update.decode(n, leios)
