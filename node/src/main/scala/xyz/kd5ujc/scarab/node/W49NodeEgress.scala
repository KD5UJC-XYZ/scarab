// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{Ref, Temporal}
import com.comcast.ip4s.{Host, IpAddress, Ipv4Address, SocketAddress}
import xyz.kd5ujc.scarab.ledger.LedgerRelay
import xyz.kd5ujc.scarab.network.NodeToClientServer
import xyz.kd5ujc.scarab.network.selection.{GovernorState, LocalRoots}
import cats.syntax.all.*
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.network.egress.{
  EgressBucket,
  NegotiatedEgress,
  W49EgressBudget,
  W49PoolAllowances
}
import xyz.kd5ujc.scarab.protocol.{ConnectionState, ReferenceBuild}

/** The W49 diffusion-wide buckets, allocated once per node, shared by every NTN connection. Local
  * node-to-client sockets use their own mux and do not register here. See ouroboros-network
  * 7732e7ec `Ouroboros/Network/Diffusion.hs:264-271,307-325`.
  */
final class W49NodeEgress[F[_]] private (
    val allowances: W49PoolAllowances[F, IpAddress, LedgerRelay],
    peers: Ref[F, W49NodeEgress.Peers],
    tenure: FiniteDuration,
    pollInterval: FiniteDuration
)(using F: Temporal[F]):
  import W49NodeEgress.*

  def publish(state: GovernorState[PeerNetwork.Addr], now: FiniteDuration): F[Unit] =
    peers.update(_.observe(state, now))

  def publishResolvedRoots(generation: BigInt, roots: LocalRoots[PeerNetwork.Addr]): F[Unit] =
    val next = Versioned[Set[PeerNetwork.Addr]](generation, roots.keys)
    peers.update(snapshot =>
      if generation >= snapshot.local.version then snapshot.copy(local = next) else snapshot
    )

  /** W49 (ouroboros-network 7732e7ec, `Ouroboros/Network/Diffusion.hs:511-525`) reads the
    * provider's last published membership and the governor's hot tenure at grant time.
    */
  private[node] def standingOf(
      endpoint: PeerNetwork.Addr,
      flow: ConnectionState.DataFlow,
      hotResponders: F[Boolean],
      now: FiniteDuration
  ): F[W49PoolAllowances.Standing] =
    peers.get.flatMap { snapshot =>
      if snapshot.local.value.contains(endpoint) then F.pure(W49PoolAllowances.Standing.LocalRoot)
      else
        val since = snapshot.hotSince.get(endpoint)
        if eligible(flow, since, now, tenure) then
          hotResponders.map(hot => standing(false, flow, since, hot, now, tenure))
        else F.pure(W49PoolAllowances.Standing.Other)
    }

  def connections: ForConnection[F] = connection =>
    NegotiatedEgress.Register(
      pollInterval,
      (flow, hotResponders) =>
        val remote = connection.remote
        val endpoint = SocketAddress[Host](remote.host, remote.port)
        allowances.register(
          addressKey(remote.host),
          now => standingOf(endpoint, flow, hotResponders, now)
        )
    )

object W49NodeEgress:
  private[node] final case class Peers(
      local: Versioned[Set[PeerNetwork.Addr]],
      hotSince: Map[PeerNetwork.Addr, FiniteDuration]
  ):
    def observe(state: GovernorState[PeerNetwork.Addr], now: FiniteDuration): Peers =
      copy(hotSince = state.peers.iterator.collect {
        case (address, record) if record.status.active =>
          address -> hotSince.getOrElse(address, now)
      }.toMap)

  /** `sockAddrWithoutPort` also collapses an IPv4-mapped IPv6 peer to the A-record address. */
  def addressKey(ip: IpAddress): IpAddress =
    val bytes = ip.toBytes
    if bytes.length == 16 && bytes.take(10).forall(_ == 0) && bytes(10) == -1 && bytes(11) == -1
    then Ipv4Address.fromBytes(bytes.drop(12)).getOrElse(ip)
    else ip

  type ForConnection[F[_]] = xyz.kd5ujc.scarab.network.Connection[
    F
  ] => NegotiatedEgress.Writer[F]

  /** The writer of each node-to-node connection, the mux's own where there is none. The batch
    * writer of 11.2 and 12.0 is W49's without a budget, whatever the interval.
    */
  def writers[F[_]](
      mode: ReferenceBuild.Egress,
      pollInterval: FiniteDuration,
      budget: Option[ForConnection[F]]
  ): Option[ForConnection[F]] = mode match
    case ReferenceBuild.Egress.Ordinary => None
    case ReferenceBuild.Egress.Batched =>
      Some(_ => NegotiatedEgress.Unscheduled(pollInterval))
    case ReferenceBuild.Egress.W49 =>
      Some(budget.getOrElse(_ => NegotiatedEgress.Unscheduled(pollInterval)))

  /** The writer of each local socket's connections: that of 11.2 and 12.0 takes what is queued in
    * batches (`makeLocalBearer`, `Ouroboros/Network/Snocket.hs:450-456` at ouroboros-network
    * f4bf3dd0); the other builds keep the writer of one SDU.
    */
  def localWriter(mode: ReferenceBuild.Egress): NodeToClientServer.LocalWriter = mode match
    case ReferenceBuild.Egress.Batched => NodeToClientServer.LocalWriter.Batched
    case ReferenceBuild.Egress.Ordinary | ReferenceBuild.Egress.W49 =>
      NodeToClientServer.LocalWriter.OneSdu

  /** `ncEgressBudgetMbps` is a decimal megabit rate (W49 cardano-node 2d43d1c5,
    * `Cardano/Node/Run.hs:1036-1045`). Capacity, shares and period are the W49 network defaults
    * (ouroboros-network 7732e7ec, `Ouroboros/Network/Diffusion/Configuration.hs:132-148`).
    */
  def config(
      mode: ReferenceBuild.Egress,
      mbps: Double,
      rotationSeed: Long
  ): Option[W49EgressBudget.Config] = mode match
    case ReferenceBuild.Egress.Ordinary | ReferenceBuild.Egress.Batched => None
    case ReferenceBuild.Egress.W49 =>
      Option.unless(mbps <= 0)(
        W49EgressBudget.Config(
          rateBytesPerSecond = mbps * 1000000 / 8,
          capacity = 2 * 131072,
          rotation = Some(
            EgressBucket.Rotation(rotationSeed, 599.seconds, W49PoolAllowances.Tier.Rest.ordinal)
          ),
          floorShare = 0.10,
          sliceShare = 0.15
        )
      )

  /** W49 `standingOf` (ouroboros-network 7732e7ec, `Ouroboros/Network/Diffusion.hs:511-525`). The
    * default tenure covers two deadline churn intervals, their maximum fuzz and deactivation.
    */
  def standing(
      localRoot: Boolean,
      flow: ConnectionState.DataFlow,
      hotSince: Option[FiniteDuration],
      remoteHot: Boolean,
      now: FiniteDuration,
      tenure: FiniteDuration = 8100.seconds
  ): W49PoolAllowances.Standing =
    import W49PoolAllowances.Standing
    if localRoot then Standing.LocalRoot
    else if remoteHot && eligible(flow, hotSince, now, tenure) then Standing.Partner
    else Standing.Other

  private def eligible(
      flow: ConnectionState.DataFlow,
      since: Option[FiniteDuration],
      now: FiniteDuration,
      tenure: FiniteDuration
  ): Boolean =
    flow == ConnectionState.DataFlow.Duplex && since.exists(t => now - t >= tenure)

  def create[F[_]: Temporal](
      mode: ReferenceBuild.Egress,
      settings: LeiosSettings,
      rotationSeed: Long,
      deadlineChurnInterval: FiniteDuration,
      reading: F[W49PoolAllowances.Reading]
  ): F[Option[W49NodeEgress[F]]] =
    config(mode, settings.egressBudgetMbps, rotationSeed).traverse { cfg =>
      val tenure = (deadlineChurnInterval + 600.seconds) * 2 + 300.seconds
      W49EgressBudget.create[F](cfg).flatMap { budget =>
        (
          W49PoolAllowances.create[F, IpAddress, LedgerRelay](budget, reading),
          Ref.of[F, Peers](Peers(Versioned(0, Set.empty), Map.empty))
        ).mapN(new W49NodeEgress(_, _, tenure, settings.egressPollInterval))
      }
    }
