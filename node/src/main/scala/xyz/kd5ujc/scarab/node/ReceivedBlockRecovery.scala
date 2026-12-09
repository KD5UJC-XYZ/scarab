// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, DomainError}
import xyz.kd5ujc.scarab.consensus.{BlockRef, LeiosBlockInfo}
import xyz.kd5ujc.scarab.ledger.era.EraTxError
import xyz.kd5ujc.scarab.ledger.{
  Block,
  BlockTransport,
  BlockTransportError,
  ChainError,
  Header,
  PeerError,
  StorageError
}
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild, StateLayout}
import xyz.kd5ujc.scarab.storage.{ReceivedBlocks, VolatileStore}

/** Recover actual checked originals, without manufacturing a live adding client. */
private[scarab] object ReceivedBlockRecovery:
  enum Problem extends DomainError:
    case MetadataMismatch(expected: BlockRef, actual: BlockRef)

  /** The start-up check of the received log, run on each record as the log is opened: [[checked]]
    * (the block decodes, its header names the record's point and its body is the header's), its
    * refusal told apart as a block that does not decode or one that decodes and is corrupt.
    */
  def startUp(byronEpochSlots: BigInt): ReceivedBlocks.Check =
    (expected, raw) =>
      refusing(expected, raw, byronEpochSlots, None, BlockTransport.decodeEraTx).void

  /** [[startUp]] for `build`. */
  def startUp(byronEpochSlots: BigInt, build: ReferenceBuild): ReceivedBlocks.Check =
    (expected, raw) =>
      refusing(expected, raw, byronEpochSlots, Some(build), BlockTransport.decodeEraTx).void

  private[node] def startUpWith(
      byronEpochSlots: BigInt,
      readTx: (Block.Transaction, Era, StateLayout) => Either[EraTxError, Unit]
  ): ReceivedBlocks.Check =
    (expected, raw) => refusing(expected, raw, byronEpochSlots, None, readTx).void

  def checked(
      expected: BlockRef,
      raw: Bytes,
      byronEpochSlots: BigInt
  ): Either[StorageError, BlockPool.Delivered] =
    checkedWith(expected, raw, byronEpochSlots, None, BlockTransport.decodeEraTx)

  /** [[checked]] for `build`. */
  def checked(
      expected: BlockRef,
      raw: Bytes,
      byronEpochSlots: BigInt,
      build: ReferenceBuild
  ): Either[StorageError, BlockPool.Delivered] =
    checkedWith(expected, raw, byronEpochSlots, Some(build), BlockTransport.decodeEraTx)

  private[node] def checkedWith(
      expected: BlockRef,
      raw: Bytes,
      byronEpochSlots: BigInt,
      readTx: (Block.Transaction, Era, StateLayout) => Either[EraTxError, Unit]
  ): Either[StorageError, BlockPool.Delivered] =
    checkedWith(expected, raw, byronEpochSlots, None, readTx)

  private def checkedWith(
      expected: BlockRef,
      raw: Bytes,
      byronEpochSlots: BigInt,
      build: Option[ReferenceBuild],
      readTx: (Block.Transaction, Era, StateLayout) => Either[EraTxError, Unit]
  ): Either[StorageError, BlockPool.Delivered] =
    refusing(expected, raw, byronEpochSlots, build, readTx).leftMap {
      case VolatileStore.Refusal.Undecodable(error) => error
      case VolatileStore.Refusal.Corrupt(_, error)  => error
    }

  /** The metadata the block pool is seeded with from a block the received log holds at the node's
    * start ([[BlockPool.DeliveredHeader.checkedAtOpen]]): its header decoded, and its body checked
    * against the header neither here nor again, which the open has done ([[startUp]]). Only a
    * Dijkstra block's body is decoded, for its Leios fields ([[leiosOf]]). A block whose header, or
    * a Dijkstra block whose body, does not decode, or whose header's fields are not the punishment
    * view's, is refused, as that check refuses it.
    */
  def seeded(raw: Bytes, byronEpochSlots: BigInt): Either[StorageError, BlockPool.DeliveredHeader] =
    seededWith(raw, byronEpochSlots, None)

  /** [[seeded]] for `build`. */
  def seeded(
      raw: Bytes,
      byronEpochSlots: BigInt,
      build: ReferenceBuild
  ): Either[StorageError, BlockPool.DeliveredHeader] =
    seededWith(raw, byronEpochSlots, Some(build))

  private def seededWith(
      raw: Bytes,
      byronEpochSlots: BigInt,
      build: Option[ReferenceBuild]
  ): Either[StorageError, BlockPool.DeliveredHeader] =
    for
      header <- build
        .fold(Block.decodeHeader(raw, byronEpochSlots))(Block.decodeHeader(raw, byronEpochSlots, _))
        .leftMap(StorageError.Corrupt("received block", _))
      leios <- leiosOf(header, raw, byronEpochSlots, build)
        .leftMap(StorageError.Corrupt("received block", _))
      metadata <- BlockPool.DeliveredHeader
        .checkedAtOpen(header, leios)
        .leftMap(StorageError.Corrupt("received block header", _))
    yield metadata

  /** The block's Leios fields, as [[LeiosBlockInfo.of]] reads them: a Dijkstra block's body is
    * decoded for them (whether it carries a certificate); a block of an earlier era has none, and
    * its body is not decoded.
    */
  private def leiosOf(
      header: Header,
      raw: Bytes,
      byronEpochSlots: BigInt,
      build: Option[ReferenceBuild]
  ): Either[ChainError, LeiosBlockInfo] =
    header.era match
      case Era.Dijkstra =>
        build
          .fold(Block.decode(raw, byronEpochSlots))(Block.decode(raw, byronEpochSlots, _))
          .map(LeiosBlockInfo.of)
      case Era.Byron | Era.Shelley | Era.Allegra | Era.Mary | Era.Alonzo | Era.Babbage |
          Era.Conway =>
        Right(LeiosBlockInfo.Absent)

  /** [[checked]], with why it refuses a block: the block, or a transaction or Byron body in it,
    * does not decode; or it decodes, and its header is not the record's, its body does not match
    * its header, or its header's fields are not the punishment view's. A block that decodes is
    * refused with its own hash, the decoded header's, as the reference's parser names a corrupt
    * block (`blockHash blk`, `Storage/VolatileDB/Impl/Parser.hs` 102-107, ouroboros-consensus
    * 82ecba329, the same at 808e40054), not with the hash the record names.
    */
  private def refusing(
      expected: BlockRef,
      raw: Bytes,
      byronEpochSlots: BigInt,
      build: Option[ReferenceBuild],
      readTx: (Block.Transaction, Era, StateLayout) => Either[EraTxError, Unit]
  ): Either[VolatileStore.Refusal, BlockPool.Delivered] =
    for
      block <- build
        .fold(Block.decode(raw, byronEpochSlots))(Block.decode(raw, byronEpochSlots, _))
        .leftMap(e => VolatileStore.Refusal.Undecodable(StorageError.Corrupt("received block", e)))
      header = block.header
      actual = BlockRef(header.slot, header.hash, header.blockNo, header.isBoundary)
      _ <- Either.cond(
        actual == expected,
        (),
        VolatileStore.Refusal.Corrupt(
          header.hash,
          StorageError.Corrupt(
            "received block metadata",
            Problem.MetadataMismatch(expected, actual)
          )
        )
      )
      delivered <- BlockPool.Delivered
        .checkedWith(header, raw, BlockPool.Predecessor.Unknown, build, readTx)
        .leftMap {
          case PeerError.ProtocolProblem.FetchedBlockIntegrity(cause) =>
            transport(cause, header.hash, StorageError.Corrupt("received block transport", cause))
          case PeerError.ProtocolProblem.InvalidPunishmentHeader(cause) =>
            VolatileStore.Refusal.Corrupt(
              header.hash,
              StorageError.Corrupt("received block header", cause)
            )
          case other =>
            VolatileStore.Refusal.Corrupt(
              header.hash,
              StorageError.Corrupt("received block", PeerError.Protocol(other))
            )
        }
    yield delivered

  /** A refusal of the transport check of the block decoded with hash `hash`: a part of the block
    * that does not decode, or a block that decodes and does not match its header.
    */
  private def transport(
      cause: BlockTransportError,
      hash: Bytes,
      error: StorageError
  ): VolatileStore.Refusal =
    cause match
      case BlockTransportError.Decode(_) | BlockTransportError.TransactionDecode(_, _) |
          BlockTransportError.TransactionEraDecode(_, _) | BlockTransportError.ByronBodyDecode(_) =>
        VolatileStore.Refusal.Undecodable(error)
      case BlockTransportError.WrongEra(_, _) | BlockTransportError.WrongHeader(_, _) |
          BlockTransportError.WrongBodyHash(_, _) | BlockTransportError.ByronBodyProof(_) |
          BlockTransportError.LeiosBody(_) =>
        VolatileStore.Refusal.Corrupt(hash, error)
