// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import com.comcast.ip4s.{Host, SocketAddress}
import scala.collection.immutable.ListMap
import xyz.kd5ujc.scarab.network.selection.{RootConfig, RootGroupSpec}

/** Roots of the tests' peer addresses: an IP address as an address root, a host name as a domain.
  */
object TestRoots:
  def access(peer: SocketAddress[Host]): RelayAccessPoint = RelayAccessPoint.of(peer)

  def group(
      hot: Long,
      warm: Long,
      members: List[(SocketAddress[Host], RootConfig)]
  ): RootGroupSpec[RelayAccessPoint] =
    RootGroupSpec(hot, warm, members.map((peer, config) => access(peer) -> config))

  def public(
      peers: Iterable[SocketAddress[Host]],
      advertise: Map[SocketAddress[Host], Boolean] = Map.empty
  ): ListMap[RelayAccessPoint, Boolean] =
    ListMap.from(peers.map(peer => access(peer) -> advertise.getOrElse(peer, false)))

  val none: ListMap[RelayAccessPoint, Boolean] = ListMap.empty
