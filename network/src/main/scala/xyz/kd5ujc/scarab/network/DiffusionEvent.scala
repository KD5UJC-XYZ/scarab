// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import cats.Applicative
import scala.concurrent.duration.FiniteDuration
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.ConnectionIdentityError
import xyz.kd5ujc.scarab.protocol.ChainSync.{Point, Tip}

/** A step of a block's way through this node on one connection: what the reference traces of its
  * ChainSync and BlockFetch mini-protocols, on the receiving and on the forwarding side, and what
  * the benchmarking team's performance observability specification asks of every node as "block
  * diffusion" (cardano-node f96cc4d3 `bench/perf-observables-spec/perf-observables-spec.typ`,
  * section 5). Each is emitted when its step happens.
  */
enum DiffusionEvent:
  /** A header came from the peer, and is not validated yet (`TraceDownloadedHeader`,
    * ouroboros-consensus 82ecba32 `MiniProtocol/ChainSync/Client.hs` 1452).
    */
  case DownloadedHeader(slot: BigInt, blockNo: BigInt, hash: Bytes)

  /** A request for `length` blocks up to `head` is about to go to the peer (`SendFetchRequest`,
    * ouroboros-network c45735a5 `BlockFetch/Client.hs` 179).
    */
  case SendFetchRequest(head: Bytes, length: Int)

  /** A block's body came from the peer (`CompletedBlockFetch`, `completeBlockDownload` at
    * `BlockFetch/Client.hs` 286): `size` bytes as its header announces them, `delay` after the
    * onset of its slot.
    */
  case CompletedBlockFetch(hash: Bytes, size: Long, delay: FiniteDuration)

  /** The peer's next chain update is about to be sent (`TraceChainSyncServerUpdate`, rising edge,
    * ouroboros-consensus 82ecba32 `MiniProtocol/ChainSync/Server.hs` 120-156). `blocking`: the peer
    * stood at our tip and waited for the chain to change.
    */
  case ServerUpdate(tip: Tip, change: ServedChange, blocking: Boolean)

  /** A block's body is about to be sent to the peer (`TraceBlockFetchServerSendBlock`,
    * ouroboros-consensus 82ecba32 `MiniProtocol/BlockFetch/Server.hs` 139).
    */
  case SendBlock(hash: Bytes)

  /** `count` transactions the peer sent go to the mempool now (`TraceTxSubmissionCollected`,
    * ouroboros-network c45735a5 `TxSubmission/Inbound/V1.hs` 310). `count` is the batch handed to
    * the mempool, the draft observability specification's count (its E1), where the reference
    * counts the bodies of the peer's reply, a duplicate twice: a Deviation the owner approved on
    * 2026-12-13 (#1742).
    */
  case TransactionsCollected(count: Int)

  /** The mempool has answered for all of them, `accepted` of them now held
    * (`TraceTxSubmissionProcessed`, `TxSubmission/Inbound/V1.hs` 325).
    */
  case TransactionsProcessed(accepted: Int, rejected: Int)

/** What a ChainSync server tells a peer of our chain (the reference's `ChainUpdate`). */
enum ServedChange:
  case AddBlock(point: Point)
  case RollBack(point: Point)

/** Where the block diffusion of the connections is reported. */
trait DiffusionEvents[F[_]]:
  /** `event` on the connection `connection` names; none for a bearer that is not a TCP socket. */
  def emit(connection: Option[ConnectionId], event: DiffusionEvent): F[Unit]

object DiffusionEvents:
  def none[F[_]: Applicative]: DiffusionEvents[F] = (_, _) => Applicative[F].unit

  extension [F[_]](events: DiffusionEvents[F])
    /** The events of one connection, whose multiplexer reports `identity`. */
    def of(
        identity: Option[Either[ConnectionIdentityError, ConnectionId]]
    ): DiffusionEvent => F[Unit] =
      val connection = identity.flatMap(_.toOption)
      event => events.emit(connection, event)
