// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import munit.FunSuite
import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.pq.{
  PqOpCerts,
  PqCrypto,
  PqKesScheme,
  VrfParamsSeed,
  PqPlutusBuiltins
}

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

  test("a network of Dingo's post-quantum prototype: a few megabytes queued, by fewer requests"):
    val on = VrfParamsSeed
      .fromBytes(Bytes(Vector.fill(32)(1.toByte)))
      .fold(fail("a seed is 32 bytes"))(
        PqCrypto
          .Enabled(_, PqKesScheme.Sum6FnDsa512, PqOpCerts.InEveryHeader, PqPlutusBuiltins.Closed)
      )
    val parameters = IngressLimits.Parameters.window(600).sized(on)
    assertEquals(parameters.chainSyncPipeliningHighMark, 50)
    assertEquals(parameters.leiosNotifyDepth, 100)
    assertEquals(parameters.leiosNotifyReplyBytes, 65535)
    val sized = IngressLimits.release11_1(parameters)
    // gouroboros's PostQuantumMaxPendingMessageBytes, 1.1 * 100 * 32,768, as 1.1 * 50 * 65,536:
    // 50 replies of the largest message, whatever header size the network allows
    assertEquals(sized(Protocols.ChainSync), 3604480L)
    // 1.1 * 100 * 65,535
    assertEquals(sized(Protocols.LeiosNotify), 7208850L)
    assertEquals(sized(Protocols.BlockFetch), limit(Protocols.BlockFetch))
    val off = IngressLimits.release11_1(IngressLimits.Parameters().sized(PqCrypto.Disabled))
    assertEquals(off(Protocols.ChainSync), limit(Protocols.ChainSync))
    assertEquals(off(Protocols.LeiosNotify), limit(Protocols.LeiosNotify))
    val accepted = IngressLimits.accepted(ReferenceBuild.Leios, parameters)
    assertEquals(accepted.limit(Protocols.ChainSync, Mux.Role.Responder), 3604480L)
    assertEquals(accepted.limit(Protocols.LeiosNotify, Mux.Role.Responder), 7208850L)
    // the setting off: an accepted connection of the Leios build keeps the default window
    val plain = IngressLimits.accepted(ReferenceBuild.Leios, IngressLimits.Parameters.window(600))
    assertEquals(plain.limit(Protocols.ChainSync, Mux.Role.Responder), limit(Protocols.ChainSync))
    assertEquals(
      plain.limit(Protocols.LeiosNotify, Mux.Role.Responder),
      limit(Protocols.LeiosNotify)
    )

  test("the setting off: an accepted 11.1 or Leios connection ignores a small high mark"):
    val small = IngressLimits.Parameters(chainSyncPipeliningHighMark = 1).sized(PqCrypto.Disabled)
    List(ReferenceBuild.Leios, ReferenceBuild.Release11_1).foreach { build =>
      val accepted = IngressLimits.accepted(build, small)
      // 1.1 * 300 * 1400, the figure before the setting existed
      assertEquals(accepted.limit(Protocols.ChainSync, Mux.Role.Responder), 462000L)
      assertEquals(accepted.limit(Protocols.ChainSync, Mux.Role.Initiator), 462000L)
    }

  test("the ChainSync client pipelines no more than the queue of a post-quantum network holds"):
    val on = VrfParamsSeed
      .fromBytes(Bytes(Vector.fill(32)(1.toByte)))
      .fold(fail("a seed is 32 bytes"))(
        PqCrypto
          .Enabled(_, PqKesScheme.Sum6FnDsa512, PqOpCerts.InEveryHeader, PqPlutusBuiltins.Closed)
      )
    val gated = NodeToNode.Settings().pipelining(ReferenceBuild.Leios, 300, on)
    assertEquals(gated.chainSync.pipelineCapacity, 50)
    val budget = gated.mux.ingress.limit(Protocols.ChainSync, Mux.Role.Initiator)
    assertEquals(budget, 3604480L)
    // every outstanding request answered with the largest message ChainSync takes
    assert(gated.chainSync.pipelineCapacity * 65535L <= budget)
    val plain = NodeToNode.Settings().pipelining(ReferenceBuild.Leios, 600)
    assertEquals(plain.chainSync.pipelineCapacity, 600)
    val window = ChainSyncPipelineDecision.Window.Default
    assertEquals((window.within(100).low, window.within(100).high), (100, 100))
    assertEquals((window.within(300).low, window.within(300).high), (200, 300))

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

  test(
    "an accepted connection under 11.2 follows the ChainSync window; under 11.1 and Leios it keeps the default"
  ):
    val window = IngressLimits.Parameters.window(600)
    assertEquals(
      IngressLimits
        .accepted(ReferenceBuild.Release11_2, window)
        .limit(Protocols.ChainSync, Mux.Role.Initiator),
      929280L
    )
    for build <- List(ReferenceBuild.Release11_1, ReferenceBuild.Leios) do
      assertEquals(
        IngressLimits.accepted(build, window).limit(Protocols.ChainSync, Mux.Role.Initiator),
        IngressLimits.release11_1()(Protocols.ChainSync),
        build.name
      )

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
