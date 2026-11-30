// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import com.comcast.ip4s.{Host, IpAddress, Port, SocketAddress}
import java.nio.charset.StandardCharsets

/** A root as a topology names it, or a ledger relay as the providers look it up: `RelayAccessPoint`
  * (`ouroboros-network/api/lib/Ouroboros/Network/PeerSelection/RelayAccessPoint.hs:38-42` at
  * ouroboros-network c45735a5 and 2f1c154f, `:40-44` at 4646039f). An address is reached as it is;
  * a name is reached through its lookup, whatever it is: a name that is not a valid DNS name is a
  * root all the same, and only its lookup fails ([[PeerDns]]). The governor never sees one; it sees
  * the addresses the lookups give (`localRootPeersProvider` and `publicRootPeersProvider`,
  * `RootPeersDNS/LocalRootPeers.hs:62-83` and `RootPeersDNS/PublicRootPeers.hs:47-59` at c45735a5).
  */
sealed trait RelayAccessPoint

object RelayAccessPoint:
  /** `RelayAccessAddress`: an IP address and a port, reached without a lookup. */
  final case class Address(ip: IpAddress, port: Port) extends RelayAccessPoint:
    def socketAddress: SocketAddress[Host] = SocketAddress(ip, port)
    override def toString: String = s"$ip:$port"

  /** A root given by a name: what a lookup takes. The reference's lookups take any
    * `RelayAccessPoint` and leave the address impossible (`monitorDomain`,
    * `RootPeersDNS/LocalRootPeers.hs:190-193` at c45735a5); here an address cannot be one.
    */
  sealed trait Named extends RelayAccessPoint:
    def name: DnsName

  /** `RelayAccessDomain`: the A and AAAA records of `name`, each address with `port`. */
  final case class Domain(name: DnsName, port: Port) extends Named:
    override def toString: String = s"${name.value}:$port"

  /** `RelayAccessSRVDomain`: the SRV records of `name`, which name the targets and their ports. */
  final case class Srv(name: DnsName) extends Named:
    override def toString: String = name.value

  /** A root of `--peer`, which the reference has not: an IP address as it is, a host name as a
    * domain.
    */
  def of(peer: SocketAddress[Host]): RelayAccessPoint = peer.host match
    case ip: IpAddress => Address(ip, peer.port)
    case host          => Domain(DnsName.fullyQualified(host.toString), peer.port)

  /** The derived `Ord` of the names (`deriving (Eq, Ord)`, `RelayAccessPoint.hs:42` at c45735a5): a
    * domain before an SRV domain, then the name's bytes, unsigned, then the port. The public roots'
    * lookups are listed in this order (`Map.assocs`, `RootPeersDNS/PublicRootPeers.hs:91`), and
    * when two of them give one address the later one's `PeerAdvertise` is kept (`Map.fromList`,
    * `:122`).
    */
  given Ordering[Named] with
    private def rank(named: Named): Int = named match
      case Domain(_, _) => 0
      case Srv(_)       => 1

    private def bytes(name: DnsName): Array[Byte] = name.value.getBytes(StandardCharsets.UTF_8)

    private def port(named: Named): Int = named match
      case Domain(_, port) => port.value
      case Srv(_)          => 0

    def compare(x: Named, y: Named): Int =
      val byRank = Integer.compare(rank(x), rank(y))
      if byRank != 0 then byRank
      else
        val byName = java.util.Arrays.compareUnsigned(bytes(x.name), bytes(y.name))
        if byName != 0 then byName else Integer.compare(port(x), port(y))
