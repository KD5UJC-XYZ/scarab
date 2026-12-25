// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.syntax.all.*
import com.comcast.ip4s.{ip, port, IpAddress, Port, SocketAddress}
import munit.FunSuite
import xyz.kd5ujc.scarab.network.ConnectionId
import xyz.kd5ujc.scarab.network.ConnectionId.Endpoint

/** The order in which the Leios fetch visits its peers: `Ord (ConnectionId addr)`,
  * ouroboros-network b658ab88
  * `ouroboros-network/framework/lib/Ouroboros/Network/ConnectionId.hs:58-68`.
  */
class LeiosPeerSuite extends FunSuite:
  private def endpoint(address: IpAddress, port: Port): Endpoint =
    Endpoint
      .fromSocketAddress(SocketAddress(address, port))
      .fold(error => fail(error.toString), identity)

  private def peer(connection: Long, local: Port, remote: Port): LeiosPeer =
    LeiosPeer(
      connection,
      ConnectionId(endpoint(ip"10.0.0.1", local), endpoint(ip"10.0.0.2", remote)).some
    )

  test("peers are visited by remote address, then local address, whichever connected first") {
    val first = peer(1L, port"4000", port"3002")
    val second = peer(2L, port"4001", port"3001")
    val third = peer(3L, port"4000", port"3001")
    assertEquals(
      List(first, second, third).sorted(using LeiosPeer.given_Order_LeiosPeer.toOrdering),
      List(third, second, first)
    )
  }

  test("connections with the same addresses, or with none, stay apart by their number") {
    val none = LeiosPeer(5L, None)
    val later = LeiosPeer(6L, None)
    val named = peer(1L, port"4000", port"3001")
    val again = peer(2L, port"4000", port"3001")
    assert(none < later && later < named && named < again)
  }
