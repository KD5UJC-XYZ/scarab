// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.Async
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.{BlockRef, ChainSelection}
import xyz.kd5ujc.scarab.ledger.{Block, Header, PeerError, StorageError}
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.buildOfBlock
import xyz.kd5ujc.scarab.ledger.era.EraTxError
import xyz.kd5ujc.scarab.node.mempool.{DijkstraRead, RelayedTransactions}
import xyz.kd5ujc.scarab.node.relay.ChainServer
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild, StateLayout, TxSubmission2}
import xyz.kd5ujc.scarab.storage.{ChainStorage, ReceivedBlocks}

/** [[xyz.kd5ujc.scarab.ledger.EraDefaultReaders]] for the node's and the storage's readers of whole
  * blocks: for the tests that are of no build.
  */
object EraDefaultNode:
  private type ReadTx = (Block.Transaction, Era, StateLayout) => Either[EraTxError, Unit]

  /** The transaction relay's reader of release 11.1. */
  val relayed: TxSubmission2.TransactionReader = RelayedTransactions.of(ReferenceBuild.Release11_1)

  extension (integrity: FetchedBlockIntegrity.type)
    def check(header: Header, raw: Bytes): Either[PeerError.ProtocolProblem, Block] =
      integrity.check(header, raw, buildOfBlock(raw))
    def checkWith(
        header: Header,
        raw: Bytes,
        readTx: ReadTx
    ): Either[PeerError.ProtocolProblem, Block] =
      integrity.checkWith(header, raw, buildOfBlock(raw), readTx)
    def fetched(header: Header, raw: Bytes): Either[PeerError.ProtocolProblem, Block] =
      integrity.fetched(header, raw, buildOfBlock(raw))

  extension (delivered: BlockPool.Delivered.type)
    def checked(
        header: Header,
        block: Bytes
    ): Either[PeerError.ProtocolProblem, BlockPool.Delivered] =
      delivered.checked(header, block, BlockPool.Matched.unrevealed, buildOfBlock(block))
    def checked(
        header: Header,
        block: Bytes,
        matched: BlockPool.Matched
    ): Either[PeerError.ProtocolProblem, BlockPool.Delivered] =
      delivered.checked(header, block, matched, buildOfBlock(block))
    def checkedWith(
        header: Header,
        block: Bytes,
        readTx: ReadTx
    ): Either[PeerError.ProtocolProblem, BlockPool.Delivered] =
      delivered.checkedWith(
        header,
        block,
        BlockPool.Matched.unrevealed,
        buildOfBlock(block),
        readTx
      )

  extension (pool: BlockPool.type)
    /** A pool of the default build. */
    def ofDefaultBuild[F[_]: Async]: F[BlockPool[F]] =
      pool.create(BlockPool.FetchPolicy(), BlockPool.AttributionPolicy(), ReferenceBuild.Default)
    def ofDefaultBuild[F[_]: Async](policy: BlockPool.FetchPolicy): F[BlockPool[F]] =
      pool.create(policy, BlockPool.AttributionPolicy(), ReferenceBuild.Default)
    def ofDefaultBuild[F[_]: Async](
        policy: BlockPool.FetchPolicy,
        selection: F[ChainSelection.Local]
    ): F[BlockPool[F]] =
      pool.create(policy, BlockPool.AttributionPolicy(), ReferenceBuild.Default, Some(selection))
    def ofDefaultBuild[F[_]: Async](
        policy: BlockPool.FetchPolicy,
        selection: F[ChainSelection.Local],
        recovered: BlockPool.Recovered[F]
    ): F[BlockPool[F]] =
      pool.create(
        policy,
        BlockPool.AttributionPolicy(),
        ReferenceBuild.Default,
        Some(selection),
        Some(recovered)
      )

  extension (recovery: ReceivedBlockRecovery.type)
    def startUp(byronEpochSlots: BigInt): ReceivedBlocks.Check =
      (expected, raw) => recovery.startUp(byronEpochSlots, buildOfBlock(raw))(expected, raw)
    def startUpWith(byronEpochSlots: BigInt, readTx: ReadTx): ReceivedBlocks.Check =
      (expected, raw) =>
        recovery.startUpWith(byronEpochSlots, buildOfBlock(raw), readTx)(expected, raw)
    def checked(
        expected: BlockRef,
        raw: Bytes,
        byronEpochSlots: BigInt
    ): Either[StorageError, BlockPool.Delivered] =
      recovery.checked(expected, raw, byronEpochSlots, buildOfBlock(raw))
    def checkedWith(
        expected: BlockRef,
        raw: Bytes,
        byronEpochSlots: BigInt,
        readTx: ReadTx
    ): Either[StorageError, BlockPool.Delivered] =
      recovery.checkedWith(expected, raw, byronEpochSlots, buildOfBlock(raw), readTx)
    def seeded(
        raw: Bytes,
        byronEpochSlots: BigInt
    ): Either[StorageError, BlockPool.DeliveredHeader] =
      recovery.seeded(raw, byronEpochSlots, buildOfBlock(raw))

  extension (server: ChainServer.type)
    def headerOfBlock(byronEpochSlots: BigInt): ChainServer.HeaderOf =
      raw => server.headerOfBlock(byronEpochSlots, buildOfBlock(raw))(raw)

  extension (storage: ChainStorage.type)
    def fieldsOf(byronEpochSlots: BigInt): Bytes => Option[ReceivedBlocks.Fields] =
      raw => storage.fieldsOf(byronEpochSlots, buildOfBlock(raw))(raw)

  extension (read: DijkstraRead.type)
    def submitted(raw: Bytes): Either[EraTxError, DijkstraRead] =
      read.submitted(raw, ReferenceBuild.Leios)
