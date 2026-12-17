// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{IO, Ref}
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

/** The node's mux counters: kept by the 11.2 build alone, and set into their gauges and traced
  * every `countersInterval`, a mini-protocol's series once it has a count.
  */
class NodeMuxCountersSuite extends xyz.kd5ujc.scarab.network.FailsOnUncaught:
  private val roles = List(Mux.Role.Initiator, Mux.Role.Responder)

  test("every mini-protocol a node-to-node or node-to-client mux runs has its series of each kind"):
    val remote = (NodeToNodeServer.Protocol - Protocols.Handshake).flatMap(p => roles.map(p -> _))
    val local = Set(
      Protocols.LocalChainSync,
      Protocols.LocalTxSubmission,
      Protocols.LocalStateQuery,
      Protocols.LocalTxMonitor
    ).map(_ -> Mux.Role.Responder)
    def families(side: MuxCountersGauges.Side) =
      List(side.miniProtocols, side.egressBytes, side.ingressBytes)
    families(MuxCountersGauges.remote).foreach(f => assertEquals(f.byProtocol.keySet, remote))
    families(MuxCountersGauges.local).foreach(f => assertEquals(f.byProtocol.keySet, local))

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

  test(
    "the gauges are set and the counts traced an interval after the start, by mini-protocol once"
  ):
    val side = MuxCountersGauges.remote
    val chainSyncKey = (Protocols.ChainSync, Mux.Role.Initiator)
    for
      metrics <- Metrics.create[IO](Catalogue.registered)
      remote <- MuxCounters.make[IO]
      _ <- remote.count(MuxCounters.Failure.PeerClosed)
      _ <- remote.count(MuxCounters.Failure.MiniProtocol(Protocols.ChainSync, Mux.Role.Initiator))
      traces <- Ref.of[IO, List[(MuxSet, MuxCounters.Counts)]](Nil)
      control <- TestControl.execute(
        remote.cells.use(cells =>
          cells.sent(chainSyncKey, 20L) *> cells.received(chainSyncKey, 30L) *>
            NodeMuxCounters.gauging(
              NodeMuxCounters(remote, None),
              metrics,
              (set, counts) => traces.update(_ :+ (set -> counts))
            )
        )
      )
      _ <- control.tick
      before <- value(metrics, side.peerClosed)
      tracedBefore <- traces.get
      scrapedBefore <- metrics.snapshot.map(Exposition.render)
      _ <- control.advanceAndTick(NodeMuxCounters.Interval)
      peerClosed <- value(metrics, side.peerClosed)
      readErrors <- value(metrics, side.readErrors)
      total <- value(metrics, side.miniProtocols.total)
      chainSync <- value(metrics, side.miniProtocols.byProtocol(chainSyncKey))
      blockFetch <- value(
        metrics,
        side.miniProtocols.byProtocol((Protocols.BlockFetch, Mux.Role.Initiator))
      )
      sent <- value(metrics, side.egressBytes.total)
      sentChainSync <- value(metrics, side.egressBytes.byProtocol(chainSyncKey))
      received <- value(metrics, side.ingressBytes.total)
      local <- value(metrics, MuxCountersGauges.local.peerClosed)
      traced <- traces.get
      scraped <- metrics.snapshot.map(Exposition.render)
    yield
      assertEquals(tracedBefore, Nil)
      assertEquals(traced.map(_._1), List(MuxSet.Remote))
      assertEquals(
        traced.map(_._2).map(c => (c.failures.peerClosed, c.sent, c.received)),
        List((1L, Map(chainSyncKey -> 20L), Map(chainSyncKey -> 30L)))
      )
      assertEquals((sent, sentChainSync, received), (Some(20.0), Some(20.0), Some(30.0)))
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
