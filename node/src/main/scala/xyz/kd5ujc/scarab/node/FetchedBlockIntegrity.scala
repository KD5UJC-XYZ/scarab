// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.era.EraTxError
import xyz.kd5ujc.scarab.ledger.{Block, BlockTransport, Header, PeerError}
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild, StateLayout}

/** A malformed or mismatched body cannot enter the semantic-invalidity punishment path. The block,
  * decoded, is what the forest reads its Leios fields from ([[BlockPool.Delivered.checked]]).
  */
private[node] object FetchedBlockIntegrity:
  def check(
      header: Header,
      raw: Bytes,
      build: ReferenceBuild
  ): Either[PeerError.ProtocolProblem, Block] =
    checkWith(header, raw, build, BlockTransport.decodeEraTx)

  /** The check of a block a peer sent: a body that is not the announced header's is refused before
    * its contents are decoded ([[BlockTransport.fetchedWith]]).
    */
  def fetched(
      header: Header,
      raw: Bytes,
      build: ReferenceBuild
  ): Either[PeerError.ProtocolProblem, Block] =
    BlockTransport
      .fetchedWith(header, raw, Some(build), BlockTransport.decodeEraTx)
      .leftMap(PeerError.ProtocolProblem.FetchedBlockIntegrity(_))

  private[node] def checkWith(
      header: Header,
      raw: Bytes,
      build: ReferenceBuild,
      readTx: (Block.Transaction, Era, StateLayout) => Either[EraTxError, Unit]
  ): Either[PeerError.ProtocolProblem, Block] =
    BlockTransport
      .checkWith(header, raw, Some(build), readTx)
      .leftMap(PeerError.ProtocolProblem.FetchedBlockIntegrity(_))
