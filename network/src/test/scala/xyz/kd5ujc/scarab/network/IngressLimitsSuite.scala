// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import munit.FunSuite
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** The ingress queue limits are those of the reference (ouroboros-network 1.2.0.0,
  * `Cardano.Network.NodeToNode`, with the default mini-protocol parameters).
  */
class IngressLimitsSuite extends FunSuite:
  private val limit = IngressLimits.release11_1()

  test("ChainSync: 1.1 * 300 pipelined replies * 1400 bytes"):
    assertEquals(limit(Protocols.ChainSync), 462000L)

  test("BlockFetch: 1.1 * max(10 * 2 MiB, 100 * 90112 bytes)"):
    assertEquals(limit(Protocols.BlockFetch), 23068694L)

  test("TxSubmission2: 1.1 * 10 unacknowledged ids * (44 + 65540 bytes)"):
    assertEquals(limit(Protocols.TxSubmission2), 721424L)

  test("KeepAlive: 1.1 * 1280 bytes"):
    assertEquals(limit(Protocols.KeepAlive), 1408L)

  test("Handshake: the message limit of the protocol (4 * 1440 bytes)"):
    assertEquals(limit(Protocols.Handshake), 5760L)

  test("the limits follow the parameters they are derived from"):
    val deeper =
      IngressLimits.release11_1(IngressLimits.Parameters(chainSyncPipeliningHighMark = 600))
    assertEquals(deeper(Protocols.ChainSync), 924000L)

  test("node-to-client queues are as large as the field says"):
    assertEquals(IngressLimits.nodeToClient(Protocols.LocalStateQuery), 0xffffffffL)
    assertEquals(limit(Protocols.LocalTxMonitor), 0xffffffffL)

  test("the 11.1 and Leios builds keep these limits for both sides, counted in payload bytes"):
    List(ReferenceBuild.Release11_1, ReferenceBuild.Leios).foreach { build =>
      val ingress = IngressLimits.nodeToNode(build)
      assertEquals(ingress.accounting, IngressLimits.Accounting.Payload)
      List(
        Protocols.ChainSync,
        Protocols.BlockFetch,
        Protocols.TxSubmission2,
        Protocols.KeepAlive,
        Protocols.PeerSharing,
        Protocols.Handshake,
        Protocols.LeiosNotify,
        Protocols.LeiosFetch
      )
        .foreach { p =>
          List(Mux.Role.Initiator, Mux.Role.Responder).foreach { role =>
            assertEquals(ingress.limit(p, role), limit(p), s"$build $p $role")
          }
        }
    }

  /** cardano-node 11.2.4's limits (`chainSyncProtocolLimits` and its neighbours,
    * `cardano-diffusion/lib/Cardano/Network/NodeToNode.hs:338-516`, ouroboros-network f4bf3dd0),
    * worked out by hand from the default parameters: `framedSize p = p + ceil(p / 12288) * 8`.
    */
  private val release11_2 = IngressLimits.nodeToNode(ReferenceBuild.Release11_2)
  private def at(p: Int) =
    (release11_2.limit(p, Mux.Role.Initiator), release11_2.limit(p, Mux.Role.Responder))

  test("a connection's limits follow the node's ChainSync window under every build"):
    def chainSync(build: ReferenceBuild, requests: Int) =
      IngressLimits.ofWindow(build, requests).limit(Protocols.ChainSync, Mux.Role.Initiator)
    val expected = Map(
      ReferenceBuild.Release11_1 -> (462000L, 924000L),
      ReferenceBuild.Release11_2 -> (464640L, 929280L),
      ReferenceBuild.Leios -> (462000L, 924000L)
    )
    for build <- ReferenceBuild.values do
      val (default, wide) = expected(build)
      assertEquals(chainSync(build, 1), default, s"${build.name}: 300 is the least")
      assertEquals(chainSync(build, 300), default, build.name)
      assertEquals(chainSync(build, 600), wide, build.name)

  test("11.2: SDU headers count toward the limit"):
    assertEquals(release11_2.accounting, IngressLimits.Accounting.Framed)

  test(
    "11.2 ChainSync: 300 framed headers to the client, one framed 65535-byte request to the server"
  ):
    assertEquals(at(Protocols.ChainSync), (464640L, 72141L))

  test(
    "11.2 BlockFetch: ten framed Byron batches to the client, 729 framed range requests to the server"
  ):
    assertEquals(at(Protocols.BlockFetch), (23083962L, 78586L))

  test(
    "11.2 TxSubmission2: 1130 framed request triples to the outbound, ten id and body replies to the inbound"
  ):
    assertEquals(at(Protocols.TxSubmission2), (101926L, 722084L))

  test("11.2 KeepAlive, PeerSharing and the handshake"):
    assertEquals(at(Protocols.KeepAlive), (1416L, 1416L))
    assertEquals(at(Protocols.PeerSharing), (5760L, 1584L))
    assertEquals(at(Protocols.Handshake), (5760L, 5760L))

  test("11.2: the limits follow the parameters they are derived from"):
    val deeper = IngressLimits
      .nodeToNode(
        ReferenceBuild.Release11_2,
        IngressLimits.Parameters(chainSyncPipeliningHighMark = 600)
      )
    assertEquals(deeper.limit(Protocols.ChainSync, Mux.Role.Initiator), 929280L)
    assertEquals(deeper.limit(Protocols.ChainSync, Mux.Role.Responder), 72141L)

  /** The upstream cases of the 11.2 limits, whole (`NodeToNode ingress limits`,
    * `cardano-diffusion/tests/sim/Test/Cardano/Network/NodeToNode.hs:12-62`, ouroboros-network
    * f4bf3dd0), but for the Peras case: Scarab sets no Peras flag, so no Peras mini-protocol runs.
    */
  private def directional(parameters: IngressLimits.Parameters = IngressLimits.Parameters()) =
    val limits = IngressLimits.directional(parameters)
    (p: Int) => (limits(p, Mux.Role.Initiator), limits(p, Mux.Role.Responder))
  private def margin(x: Long) = x + x / 10

  test("upstream: ChainSync budgets one SDU per pipelined block header"):
    val (initiator, responder) =
      directional(IngressLimits.Parameters(chainSyncPipeliningHighMark = 400))(Protocols.ChainSync)
    assertEquals(initiator, margin(400L * (1400 + 8)))
    assertEquals(responder, margin(65535L + 6 * 8))

  test("upstream: BlockFetch covers the Byron floor and the configured pipeline"):
    val byronBlock = 2097154L + 171 * 8 + 2 * (2 + 8)
    val block = 90112L + 8 * 8 + 2 * (2 + 8)
    val defaults = directional()(Protocols.BlockFetch)
    val (initiator, responder) =
      directional(IngressLimits.Parameters(blockFetchPipeliningMax = 1000))(Protocols.BlockFetch)
    assertEquals(defaults._1, margin(10 * byronBlock))
    assertEquals(initiator, margin(1000 * block))
    assertEquals(responder, margin(1000L * (90 + 8)))
    assert(800L * (90 + 8) <= defaults._2, "800 separately framed range requests fit the default")

  test("upstream: TxSubmission covers separate requests and fragmented replies"):
    val (initiator, responder) = directional()(Protocols.TxSubmission2)
    val (wider, _) =
      directional(IngressLimits.Parameters(maxUnacknowledgedTxIds = 2000))(Protocols.TxSubmission2)
    assert(1242L * ((48 + 8) + 2 * (5 + 8)) <= initiator, "a full 1,242-entry request window fits")
    assertEquals(wider, margin(2000L * ((48 + 8) + 2 * (5 + 8))))
    assertEquals(responder, margin(10L * ((48 + 8) + (65540 + 6 * 8))))

  test("upstream: KeepAlive and PeerSharing ingress byte budgets"):
    val (keepAlive, keepAliveResponder) = directional()(Protocols.KeepAlive)
    val (sharing, sharingResponder) = directional()(Protocols.PeerSharing)
    assertEquals(keepAlive, margin(1280L + 8))
    assertEquals(keepAliveResponder, keepAlive)
    assertEquals(sharing, 4L * 1440)
    assertEquals(sharingResponder, margin(1440L))

  test("upstream: the largest BlockFetch window fits the mux limit type"):
    // the reference caps the margin at maxBound :: Int; with Long limits and an Int parameter the
    // cap is never reached, and the largest window gives the uncapped value it gives
    val bytes = 65535L * (90112 + 8 * 8 + 2 * (2 + 8))
    val (initiator, _) =
      directional(IngressLimits.Parameters(blockFetchPipeliningMax = 65535))(Protocols.BlockFetch)
    assertEquals(initiator, math.min(Long.MaxValue, bytes + bytes / 10))
