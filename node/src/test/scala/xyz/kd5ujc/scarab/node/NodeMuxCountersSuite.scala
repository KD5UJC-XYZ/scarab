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

  /** A failure of the loop's or of the body's, which [[NodeMuxCounters.during]] carries out. */
  private final case class Ended(by: String) extends RuntimeException(by)

  test(
    "the loop runs only while its body does, and the body's end or failure ends it, as withCounters"
  ):
    import cats.effect.{Deferred, Outcome}
    import scala.concurrent.duration.*
    for
      metrics <- Metrics.create[IO](Catalogue.registered)
      remote <- MuxCounters.make[IO]
      traces <- Ref.of[IO, Vector[FiniteDuration]](Vector.empty)
      traced = (_: MuxSet, _: MuxCounters.Counts) =>
        IO.monotonic.flatMap(now => traces.update(_ :+ now))
      sets = Some(NodeMuxCounters(remote, None))
      // the body ends when `end` is completed, with its value or by failing
      run = (counters: Option[NodeMuxCounters[IO]], end: Deferred[IO, Either[Throwable, Int]]) =>
        TestControl.execute(
          NodeMuxCounters.during(counters, metrics, traced, IO.raiseError)(end.get.rethrow)
        )
      // a body ended after 14 s: snapshots at 7 s and 14 s, none after it
      ended <- Deferred[IO, Either[Throwable, Int]]
      control <- run(sets, ended)
      _ <- control.tick *> control.advanceAndTick(7.seconds) *> control.advanceAndTick(7.seconds)
      _ <- ended.complete(Right(5)) *> control.tick *> control.advanceAndTick(30.seconds)
      value <- control.results
      whileRunning <- traces.getAndSet(Vector.empty)
      // a body that fails at 7 s, after the first snapshot, ends the loop
      failing <- Deferred[IO, Either[Throwable, Int]]
      control <- run(sets, failing)
      _ <- control.tick *> control.advanceAndTick(7.seconds)
      _ <- failing.complete(Left(Ended("body"))) *> control.tick *> control.advanceAndTick(
        30.seconds
      )
      failed <- control.results
      beforeFailure <- traces.getAndSet(Vector.empty)
      // a loop that fails at its first snapshot cancels a body that would run on, and its failure is
      // the one `failed` makes of it
      cancelled <- Ref.of[IO, Boolean](false)
      control <- TestControl.execute(
        NodeMuxCounters
          .during(
            sets,
            metrics,
            (_, _) => IO.raiseError[Unit](Ended("loop")),
            cause => IO.raiseError(Ended(s"failed: ${cause.getMessage}"))
          )(IO.never[Unit].onCancel(cancelled.set(true)))
      )
      _ <- control.tick *> control.advanceAndTick(7.seconds)
      loopFailed <- control.results
      bodyCancelled <- cancelled.get
      // without sets the body runs alone
      alone <- Deferred[IO, Either[Throwable, Int]]
      control <- run(None, alone)
      _ <- control.tick *> control.advanceAndTick(14.seconds)
      _ <- alone.complete(Right(3)) *> control.tick
      result <- control.results
      withoutSets <- traces.get
    yield
      assertEquals(value, Some(Outcome.succeeded[cats.Id, Throwable, Int](5)))
      assertEquals(whileRunning, Vector(7.seconds, 14.seconds))
      assertEquals(failed, Some(Outcome.errored[cats.Id, Throwable, Int](Ended("body"))))
      assertEquals(beforeFailure, Vector(7.seconds))
      assertEquals(
        loopFailed,
        Some(Outcome.errored[cats.Id, Throwable, Unit](Ended("failed: loop")))
      )
      assert(bodyCancelled)
      assertEquals(result, Some(Outcome.succeeded[cats.Id, Throwable, Int](3)))
      assertEquals(withoutSets, Vector.empty)
