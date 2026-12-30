// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.syntax.all.*
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.network.egress.W49PoolAllowances
import xyz.kd5ujc.scarab.protocol.{ConnectionState, ReferenceBuild}
import com.comcast.ip4s.IpAddress

/** W49 cardano-node 2d43d1c5, Cardano/Node/Run.hs:1036-1045. */
class W49NodeEgressSuite extends xyz.kd5ujc.scarab.network.FailsOnUncaught:
  private def rate(build: ReferenceBuild, json: String): Double =
    NodeConfig.parse(build)(json).fold(e => fail(e.message), _.settings.leios.egressBudgetMbps)

  test("release nodes have no budget, whether none, zero or a positive one is configured") {
    val budgets = List("{}", """{"EgressBudgetMbps":0}""", """{"EgressBudgetMbps":17.5}""")
    for
      build <- List(ReferenceBuild.Release11_1, ReferenceBuild.Release11_2)
      json <- budgets
    do assertEquals(W49NodeEgress.config(build.egress, rate(build, json), 7L), None)
  }

  test(
    "the node's writer factory preserves the poll interval of W49, 11.2 and 12.0, and a configured budget"
  ) {
    import cats.effect.IO
    import cats.mtl.Handle
    import com.comcast.ip4s.*
    import xyz.kd5ujc.scarab.network.{ConnectionError, ConnectionManager, Mux, NodeAddresses}
    import xyz.kd5ujc.scarab.network.egress.NegotiatedEgress
    import xyz.kd5ujc.scarab.network.selection.{DiffusionMode, UseLedgerPeers}
    val listener = NodeAddresses
      .listening(SocketAddress[IpAddress](ip"127.0.0.1", port"3002"))
      .fold(e => fail(e.toString), identity)
    val interval = 100.millis
    // the writer a release's node gives a connection, as its configuration asks for an interval
    def release(build: ReferenceBuild, seconds: Double) =
      val stated = NodeConfig
        .parse(build)(s"""{"EgressPollInterval":$seconds}""")
        .fold(e => fail(e.message), _.settings.leios)
      W49NodeEgress.writers[IO](build.egress, stated.egressPollInterval, None)
    val free = W49NodeEgress
      .writers[IO](ReferenceBuild.Egress.W49, interval, None)
      .getOrElse(fail("missing unbudgeted writer"))
    for
      manager <- ConnectionManager.create[IO](ConnectionManager.Limits())
      config = NodeConfig
        .parse(ReferenceBuild.Leios)("""{"DiffusionMode":"InitiatorOnly","EgressBudgetMbps":250}""")
        .fold(e => fail(e.message), _.settings)
      budget <- W49NodeEgress.create[IO](
        ReferenceBuild.Egress.W49,
        config.leios.copy(egressPollInterval = interval),
        7L,
        1.hour,
        IO.pure(W49PoolAllowances.Reading(0, 1000))
      )
      mode = config.diffusionMode.getOrElse(fail("missing configured mode"))
      resolver <- W49PoolRelays.configure(
        budget.map(_.allowances),
        mode,
        Some(listener),
        UseLedgerPeers.Disabled
      )
      funded = W49NodeEgress
        .writers[IO](ReferenceBuild.Egress.W49, interval, budget.map(_.connections))
        .getOrElse(fail("missing budgeted writer"))
      _ <- Handle
        .allow[ConnectionError](
          manager.include(SocketAddress[IpAddress](ip"127.0.0.1", port"3001"), None).use {
            connection =>
              for
                unbudgeted <- NegotiatedEgress.prepare(free(connection))
                batched <- List(ReferenceBuild.Release11_2, ReferenceBuild.Release12_0).traverse(
                  build =>
                    List(0.1, 0.0).traverse(seconds =>
                      NegotiatedEgress.prepare(
                        release(build, seconds)
                          .getOrElse(fail(s"${build.name} has no batch writer"))(connection)
                      )
                    )
                )
                scheduled <- NegotiatedEgress.prepare(funded(connection))
              yield
                batched.foreach(writers =>
                  assertEquals(
                    writers.map(_.scheduling),
                    List(interval, Duration.Zero).map(Mux.Unscheduled[IO](_))
                  )
                )
                List(0.1, 0.0).foreach(seconds =>
                  assert(release(ReferenceBuild.Release11_1, seconds).isEmpty)
                )
                assertEquals(unbudgeted.scheduling, Mux.Unscheduled[IO](interval))
                assertEquals(mode, DiffusionMode.InitiatorOnly)
                assert(resolver.isEmpty)
                scheduled.scheduling match
                  case Mux.Scheduling(_, _, _, observed) => assertEquals(observed, interval)
                  case _: Mux.Unscheduled[IO] => fail("initiator-only connection lost its budget")
          }
        )
        .rescue(error => IO(fail(error.toString)))
    yield ()
  }

  test("the Leios writer follows its build's selected mux policy") {
    val build = ReferenceBuild.Leios
    val default = W49NodeEgress.config(build.egress, rate(build, "{}"), 7L)
    assertEquals(default.isDefined, build.egress == ReferenceBuild.Egress.W49)
    assertEquals(
      W49NodeEgress.config(build.egress, rate(build, """{"EgressBudgetMbps":0}"""), 7L),
      None
    )
  }

  test(
    "W49 absent and fractional rates follow the decimal megabit conversion and network defaults"
  ) {
    val mode = ReferenceBuild.Egress.W49
    val seed = 1721L
    val default = W49NodeEgress
      .config(mode, rate(ReferenceBuild.Leios, "{}"), seed)
      .getOrElse(fail("missing W49 default"))
    assertEquals(default.rateBytesPerSecond, 31250000d)
    assertEquals(default.capacity, 262144)
    assertEquals(default.floorShare, 0.10)
    assertEquals(default.sliceShare, 0.15)
    val rotation = default.rotation.getOrElse(fail("missing rotation"))
    assertEquals(rotation.period, 599.seconds)
    assertEquals(rotation.seed, seed)
    assertEquals(rotation.turnsFrom, W49PoolAllowances.Tier.Rest.ordinal)
    val positive = rate(ReferenceBuild.Leios, """{"EgressBudgetMbps":17.5}""")
    assertEquals(
      W49NodeEgress.config(mode, positive, seed).map(_.rateBytesPerSecond),
      Some(2187500d)
    )
    List(0d, -0.01d).foreach(value => assertEquals(W49NodeEgress.config(mode, value, seed), None))
  }

  test("local root takes precedence; a duplex partner needs remote hot and continuous hot tenure") {
    import ConnectionState.DataFlow
    import W49PoolAllowances.Standing
    def rank(
        root: Boolean,
        flow: DataFlow,
        since: Option[FiniteDuration],
        hot: Boolean,
        now: FiniteDuration
    ) =
      W49NodeEgress.standing(root, flow, since, hot, now)
    val start = Some(9.seconds)
    assertEquals(rank(true, DataFlow.Unidirectional, None, false, 0.seconds), Standing.LocalRoot)
    assertEquals(
      rank(false, DataFlow.Duplex, start, true, 8109.seconds - 1.nanosecond),
      Standing.Other
    )
    assertEquals(rank(false, DataFlow.Duplex, start, true, 8109.seconds), Standing.Partner)
    assertEquals(rank(false, DataFlow.Duplex, start, false, 8109.seconds), Standing.Other)
    assertEquals(rank(false, DataFlow.Unidirectional, start, true, 8109.seconds), Standing.Other)
    assertEquals(rank(false, DataFlow.Duplex, None, true, 9000.seconds), Standing.Other)
  }

  test("a dual-stack socket's IPv4-mapped address uses the same key as an A-record") {
    def ip(value: String) = IpAddress.fromString(value).getOrElse(fail(value))
    assertEquals(W49NodeEgress.addressKey(ip("::ffff:192.0.2.1")), ip("192.0.2.1"))
    assertEquals(W49NodeEgress.addressKey(ip("2001:db8::1")), ip("2001:db8::1"))
  }

  test(
    "W49 polling parses DiffTime seconds and clamps at 0 and 200ms; ordinary writers retain ignored-key behavior"
  ) {
    val key = "EgressPollInterval"
    def poll(json: String) = for
      fields <- ConfigFields.keyed[NodeConfig.TopLevelKey](
        "configuration",
        io.circe.parser.parse(json).fold(e => fail(e.message), identity)
      )
      duration <- LeiosSettings.pollInterval(fields, ReferenceBuild.Leios)
    yield duration
    List(
      "{}" -> Duration.Zero,
      s"""{"$key":-10}""" -> Duration.Zero,
      s"""{"$key":0.00125}""" -> 1250.microseconds,
      s"""{"$key":3}""" -> 200.millis
    ).foreach { case (text, expected) =>
      assertEquals(poll(text), Right(expected))
    }
    assert(poll(s"""{"$key":false}""").isLeft)
    // 11.2 and 12.0 read the key as W49 does ([[NetworkSettingsSuite]])
    assertEquals(
      NodeConfig
        .parse(ReferenceBuild.Release11_1)(s"""{"$key":false}""")
        .map(_.ignoredKeys),
      Right(List(key))
    )
  }

  test(
    "a resolved configured local root retains W49 priority while the peer governor clamps its active group"
  ) {
    import xyz.kd5ujc.scarab.network.selection.*
    import com.comcast.ip4s.*
    import PeerNetwork.given
    val address = SocketAddress[Host](ipv4"192.0.2.11", port"3001")
    val cfg = RootConfig(
      false,
      DiffusionMode.InitiatorAndResponder,
      ConnectionState.Provenance.Outbound,
      false
    )
    val roots = LocalRoots.fromGroups(List(RootGroupSpec(1L, 1L, List(address -> cfg))))
    val state =
      GovernorState.initial(1L, roots, Targets.zero, Sensitivity.initial(BootstrapPeers.DontUse))
    assert(!state.localRoots.contains(address))
    val read =
      W49NodeEgress.Peers(Versioned(0, roots.keys), Map.empty).observe(state, Duration.Zero)
    assert(read.local.value.contains(address))
  }
