// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.Order
import xyz.kd5ujc.scarab.network.ConnectionId

/** An upstream peer of the Leios fetch: its connection's number in this run, which tells the peers
  * apart, and the connection's transport addresses, which order them and name them in the log as
  * the reference's `ConnectionId` does. The name goes wherever the peer does, so that what is told
  * of it after its connection ended, by a write that settled late, still has it.
  *
  * @param identity
  *   none of a connection with no transport addresses, as one in memory
  */
final case class LeiosPeer(connection: Long, identity: Option[ConnectionId]) derives CanEqual

object LeiosPeer:
  /** By the transport addresses, the remote one first (`Ord (ConnectionId addr)`, ouroboros-network
    * b658ab88 `ouroboros-network/framework/lib/Ouroboros/Network/ConnectionId.hs:58-68`), the order
    * in which the fetch visits the peers that offer a body (ouroboros-consensus ee9649b0
    * `Ouroboros/Consensus/MiniProtocol/LeiosFetch/Decision.hs:811-815`), then by the connection's
    * number; connections with no addresses first.
    */
  given Order[LeiosPeer] =
    Order.fromOrdering(using Ordering.by(peer => (peer.identity, peer.connection)))
