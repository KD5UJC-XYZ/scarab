// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.metrics

import xyz.kd5ujc.scarab.network.{Mux, MuxCounters, Protocols}

/** The gauges of the node-wide mux counters, set from each snapshot as cardano-node 11.2.4 sets its
  * metrics from each `Net.Mux.Counters` trace (`asMetrics`, ouroboros-network f4bf3dd0
  * `ouroboros-network/tracing/Network/Mux/Tracing.hs` 711-732), under the names its
  * `PrometheusSimple suffix` backend gives them, as scraped from a running 11.2.4 node:
  * `cardano_node_metrics_mux_*` for the node-to-node muxes, `cardano_node_metrics_localMux_*` for
  * the node-to-client ones. The help is the reference's documentation of each metric
  * (`failureCounts` 629-660, `metricsDoc` 760-779), a mini-protocol's own series described by its
  * total as the reference describes it.
  *
  * A mini-protocol's failures have a series of their own, named by its number and our side of it,
  * once there is one; the numbers the node runs under the 11.2 build are listed, so every name is
  * checked when it is written. The bytes of `metricsDoc` are not counted yet.
  */
object MuxCountersGauges:
  /** The gauges of one side. */
  final case class Side(
      writeTimeouts: GaugeDef[Unit],
      writeErrors: GaugeDef[Unit],
      readTimeouts: GaugeDef[Unit],
      overruns: GaugeDef[Unit],
      protocolErrors: GaugeDef[Unit],
      readErrors: GaugeDef[Unit],
      peerClosed: GaugeDef[Unit],
      otherErrors: GaugeDef[Unit],
      miniProtocolFailures: GaugeDef[Unit],
      miniProtocols: Map[(Int, Mux.Role), GaugeDef[Unit]]
  ):
    def all: List[GaugeDef[Unit]] =
      List(
        writeTimeouts,
        writeErrors,
        readTimeouts,
        overruns,
        protocolErrors,
        readErrors,
        peerClosed,
        otherErrors,
        miniProtocolFailures
      ) ++ miniProtocols.values

    /** Each gauge with its value in `failures`: every total, and the mini-protocols that have
      * failed, as the reference writes a protocol's series once it has a count.
      */
    def values(failures: MuxCounters.Failures): List[(GaugeDef[Unit], Long)] =
      List(
        writeTimeouts -> failures.writeTimeouts,
        writeErrors -> failures.writeErrors,
        readTimeouts -> failures.readTimeouts,
        overruns -> failures.overruns,
        protocolErrors -> failures.protocolErrors,
        readErrors -> failures.readErrors,
        peerClosed -> failures.peerClosed,
        otherErrors -> failures.otherErrors,
        miniProtocolFailures -> failures.miniProtocolFailures
      ) ++ failures.miniProtocols.toList.flatMap((key, n) => miniProtocols.get(key).map(_ -> n))

  private val WriteTimeoutsHelp =
    "Muxes dropped because the peer took nothing within the SDU timeout."
  private val WriteErrorsHelp =
    "Muxes dropped because a write failed otherwise than by the peer closing; on Windows a reset counts here."
  private val ReadTimeoutsHelp =
    "Muxes dropped because an SDU did not arrive in full within the SDU timeout."
  private val OverrunsHelp =
    "Muxes dropped because the peer exceeded a mini-protocol's ingress limit."
  private val ProtocolErrorsHelp =
    "Muxes dropped for undecodable SDUs, unknown mini-protocols, or data an initiator-only mux cannot take."
  private val ReadErrorsHelp =
    "Muxes dropped because a read failed otherwise than by the peer closing: a connection that timed out, a host unreachable; on Windows a reset counts here."
  private val PeerClosedHelp =
    "Muxes dropped because the peer closed the connection: read as its end while a mini-protocol was running, or met by a read or a write as a reset or a broken pipe by errno. On Windows the socket library reports a reset under EINVAL, not its own errno, so it counts as a read or write error instead, and a client closing its named pipe is read as a broken pipe, so a node-to-client session's normal end counts here, which on other platforms it does not."
  private val OtherErrorsHelp =
    "Muxes dropped because the muxer or the demuxer died with an exception of a kind not listed: an encoding that would not force, a bug."
  private val MiniProtocolsHelp =
    "Muxes dropped because a mini-protocol's thread died with an exception of its own; the same per mini-protocol and direction under .failures.<num>.<initiator|responder>."

  val remote: Side = Side(
    GaugeDef(MetricName("cardano_node_metrics_mux_egress_writeTimeouts_int"), WriteTimeoutsHelp),
    GaugeDef(MetricName("cardano_node_metrics_mux_egress_writeErrors_int"), WriteErrorsHelp),
    GaugeDef(MetricName("cardano_node_metrics_mux_ingress_readTimeouts_int"), ReadTimeoutsHelp),
    GaugeDef(MetricName("cardano_node_metrics_mux_ingress_overruns_int"), OverrunsHelp),
    GaugeDef(MetricName("cardano_node_metrics_mux_ingress_protocolErrors_int"), ProtocolErrorsHelp),
    GaugeDef(MetricName("cardano_node_metrics_mux_ingress_readErrors_int"), ReadErrorsHelp),
    GaugeDef(MetricName("cardano_node_metrics_mux_peerClosed_int"), PeerClosedHelp),
    GaugeDef(MetricName("cardano_node_metrics_mux_otherErrors_int"), OtherErrorsHelp),
    GaugeDef(MetricName("cardano_node_metrics_mux_miniProtocols_failures_int"), MiniProtocolsHelp),
    Map(
      remoteSeries(Protocols.ChainSync, Mux.Role.Initiator)(
        MetricName("cardano_node_metrics_mux_miniProtocols_failures_2_initiator_int")
      ),
      remoteSeries(Protocols.ChainSync, Mux.Role.Responder)(
        MetricName("cardano_node_metrics_mux_miniProtocols_failures_2_responder_int")
      ),
      remoteSeries(Protocols.BlockFetch, Mux.Role.Initiator)(
        MetricName("cardano_node_metrics_mux_miniProtocols_failures_3_initiator_int")
      ),
      remoteSeries(Protocols.BlockFetch, Mux.Role.Responder)(
        MetricName("cardano_node_metrics_mux_miniProtocols_failures_3_responder_int")
      ),
      remoteSeries(Protocols.TxSubmission2, Mux.Role.Initiator)(
        MetricName("cardano_node_metrics_mux_miniProtocols_failures_4_initiator_int")
      ),
      remoteSeries(Protocols.TxSubmission2, Mux.Role.Responder)(
        MetricName("cardano_node_metrics_mux_miniProtocols_failures_4_responder_int")
      ),
      remoteSeries(Protocols.KeepAlive, Mux.Role.Initiator)(
        MetricName("cardano_node_metrics_mux_miniProtocols_failures_8_initiator_int")
      ),
      remoteSeries(Protocols.KeepAlive, Mux.Role.Responder)(
        MetricName("cardano_node_metrics_mux_miniProtocols_failures_8_responder_int")
      ),
      remoteSeries(Protocols.PeerSharing, Mux.Role.Initiator)(
        MetricName("cardano_node_metrics_mux_miniProtocols_failures_10_initiator_int")
      ),
      remoteSeries(Protocols.PeerSharing, Mux.Role.Responder)(
        MetricName("cardano_node_metrics_mux_miniProtocols_failures_10_responder_int")
      )
    )
  )

  val local: Side = Side(
    GaugeDef(
      MetricName("cardano_node_metrics_localMux_egress_writeTimeouts_int"),
      WriteTimeoutsHelp
    ),
    GaugeDef(MetricName("cardano_node_metrics_localMux_egress_writeErrors_int"), WriteErrorsHelp),
    GaugeDef(
      MetricName("cardano_node_metrics_localMux_ingress_readTimeouts_int"),
      ReadTimeoutsHelp
    ),
    GaugeDef(MetricName("cardano_node_metrics_localMux_ingress_overruns_int"), OverrunsHelp),
    GaugeDef(
      MetricName("cardano_node_metrics_localMux_ingress_protocolErrors_int"),
      ProtocolErrorsHelp
    ),
    GaugeDef(MetricName("cardano_node_metrics_localMux_ingress_readErrors_int"), ReadErrorsHelp),
    GaugeDef(MetricName("cardano_node_metrics_localMux_peerClosed_int"), PeerClosedHelp),
    GaugeDef(MetricName("cardano_node_metrics_localMux_otherErrors_int"), OtherErrorsHelp),
    GaugeDef(
      MetricName("cardano_node_metrics_localMux_miniProtocols_failures_int"),
      MiniProtocolsHelp
    ),
    Map(
      localSeries(Protocols.LocalChainSync)(
        MetricName("cardano_node_metrics_localMux_miniProtocols_failures_5_responder_int")
      ),
      localSeries(Protocols.LocalTxSubmission)(
        MetricName("cardano_node_metrics_localMux_miniProtocols_failures_6_responder_int")
      ),
      localSeries(Protocols.LocalStateQuery)(
        MetricName("cardano_node_metrics_localMux_miniProtocols_failures_7_responder_int")
      ),
      localSeries(Protocols.LocalTxMonitor)(
        MetricName("cardano_node_metrics_localMux_miniProtocols_failures_9_responder_int")
      )
    )
  )

  private def remoteSeries(protocol: Int, role: Mux.Role)(
      name: MetricName
  ): ((Int, Mux.Role), GaugeDef[Unit]) =
    (protocol, role) -> GaugeDef(name, MiniProtocolsHelp)

  // the node serves its local clients and runs no initiator there
  private def localSeries(protocol: Int)(name: MetricName): ((Int, Mux.Role), GaugeDef[Unit]) =
    (protocol, Mux.Role.Responder) -> GaugeDef(name, MiniProtocolsHelp)

  val all: List[GaugeDef[Unit]] = remote.all ++ local.all
