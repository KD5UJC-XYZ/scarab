// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.Order
import xyz.kd5ujc.scarab.network.ConnectionId

/** An upstream peer of the Leios fetch: its connection's number in this run, which orders and tells
  * the peers apart, and the connection's transport addresses, which name it in the log as the
  * reference's `ConnectionId` does. The name goes wherever the peer does, so that what is told of
  * it after its connection ended, by a write that settled late, still has it.
  *
  * @param identity
  *   none of a connection with no transport addresses, as one in memory
  */
final case class LeiosPeer(connection: Long, identity: Option[ConnectionId]) derives CanEqual

object LeiosPeer:
  given Order[LeiosPeer] = Order.by(_.connection)
