// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.IO
import cats.effect.testkit.TestControl
import xyz.kd5ujc.scarab.network.{Mux, MuxCounters, NodeToNodeServer, Protocols}
import xyz.kd5ujc.scarab.node.metrics.{
  Catalogue,
  Exposition,
  Family,
  GaugeDef,
  Metrics,
  MuxCountersGauges
}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** The node's mux counters: kept by the 11.2 build alone, and set into their gauges every
  * `countersInterval`, a mini-protocol's series once it has failed.
  */
class NodeMuxCountersSuite extends xyz.kd5ujc.scarab.network.FailsOnUncaught:
  private val roles = List(Mux.Role.Initiator, Mux.Role.Responder)

  test("every mini-protocol a node-to-node or node-to-client mux can fail by has its series"):
    val remote = (NodeToNodeServer.Protocol - Protocols.Handshake).flatMap(p => roles.map(p -> _))
    val local = Set(
      Protocols.LocalChainSync,
      Protocols.LocalTxSubmission,
      Protocols.LocalStateQuery,
      Protocols.LocalTxMonitor
    ).map(_ -> Mux.Role.Responder)
    assertEquals(MuxCountersGauges.remote.miniProtocols.keySet, remote)
    assertEquals(MuxCountersGauges.local.miniProtocols.keySet, local)

  test("only the 11.2 build keeps counters, and a local set only with a local socket"):
    for
      release11_1 <- NodeMuxCounters.forBuild[IO](ReferenceBuild.Release11_1, localSocket = true)
      leios <- NodeMuxCounters.forBuild[IO](ReferenceBuild.Leios, localSocket = true)
      remoteOnly <- NodeMuxCounters.forBuild[IO](ReferenceBuild.Release11_2, localSocket = false)
      both <- NodeMuxCounters.forBuild[IO](ReferenceBuild.Release11_2, localSocket = true)
    yield
      assertEquals(release11_1.isDefined, false)
      assertEquals(leios.isDefined, false)
      assertEquals(remoteOnly.map(_.local.isDefined), Some(false))
      assertEquals(both.map(_.local.isDefined), Some(true))

  private def value(metrics: Metrics[IO], gauge: GaugeDef[Unit]): IO[Option[Double]] =
    metrics.snapshot.map(
      _.families
        .get(gauge.name)
        .collect { case g: Family.Gauge =>
          g.series.get(Nil)
        }
        .flatten
    )

  test("the gauges are set an interval after the start, a mini-protocol's once it has failed"):
    val side = MuxCountersGauges.remote
    for
      metrics <- Metrics.create[IO](Catalogue.registered)
      remote <- MuxCounters.make[IO]
      _ <- remote.count(MuxCounters.Failure.PeerClosed)
      _ <- remote.count(MuxCounters.Failure.MiniProtocol(Protocols.ChainSync, Mux.Role.Initiator))
      control <- TestControl.execute(
        NodeMuxCounters.gauging(NodeMuxCounters(remote, None), metrics)
      )
      _ <- control.tick
      before <- value(metrics, side.peerClosed)
      scrapedBefore <- metrics.snapshot.map(Exposition.render)
      _ <- control.advanceAndTick(NodeMuxCounters.Interval)
      peerClosed <- value(metrics, side.peerClosed)
      readErrors <- value(metrics, side.readErrors)
      total <- value(metrics, side.miniProtocolFailures)
      chainSync <- value(metrics, side.miniProtocols((Protocols.ChainSync, Mux.Role.Initiator)))
      blockFetch <- value(metrics, side.miniProtocols((Protocols.BlockFetch, Mux.Role.Initiator)))
      local <- value(metrics, MuxCountersGauges.local.peerClosed)
      scraped <- metrics.snapshot.map(Exposition.render)
    yield
      // no mux name is scraped before the first snapshot, nor a local one without a local set
      assert(!scrapedBefore.contains("_mux_") && !scrapedBefore.contains("localMux"), scrapedBefore)
      assert(scraped.contains("cardano_node_metrics_mux_peerClosed_int 1"), scraped)
      assert(!scraped.contains("localMux"), scraped)
      assertEquals(before, None)
      assertEquals(peerClosed, Some(1.0))
      assertEquals(readErrors, Some(0.0))
      assertEquals(total, Some(1.0))
      assertEquals(chainSync, Some(1.0))
      assertEquals(blockFetch, None)
      assertEquals(local, None)
