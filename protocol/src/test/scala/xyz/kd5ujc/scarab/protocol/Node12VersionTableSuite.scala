// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.protocol

import xyz.kd5ujc.scarab.codec.Bytes

import Handshake.*

/** The handshake of cardano-node 12.0.0 beside those of the other builds: node-to-node 14 to 17
  * with 16 released, whose data is four fields (ouroboros-network e1d9cb90
  * `cardano-diffusion/api/lib/Cardano/Network/NodeToNode/Version.hs:86-117, 158-236`), and
  * node-to-client 23 and 24 with 24 released (`NodeToClient/Version.hs:70-115`; ouroboros-consensus
  * ea09ca5b
  * `ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Node.hs:337-365`).
  * What is above the released versions waits for `ExperimentalProtocolsEnabled` (cardano-node
  * d9ee5c7a `cardano-node/src/Cardano/Node/Run.hs:589-599`).
  */
class Node12VersionTableSuite extends munit.FunSuite:
  private def ok[E, A](result: Either[E, A]): A = result.fold(e => fail(e.toString), identity)
  private def hexOf(suite: Suite, m: Message): String = ok(encode(suite, m)).hex

  /** What the node of `table` offers. */
  private def offers(table: NtnVersionTable, experimental: Boolean): Vector[(Int, Data)] =
    nodeToNodeOffers(table.maximum(experimental), Data(164, initiatorOnly = false))

  private val node12 = offers(NtnVersionTable.Node12, experimental = false)

  /** The answer of the node of `suite` offering `ours` to the proposal `theirs`, written by a node
    * of `from`.
    */
  private def answered(
      suite: Suite,
      ours: Vector[(Int, Data)],
      from: Suite,
      theirs: Vector[(Int, Data)]
  ): (Message, Result) =
    val wire = ok(encode(from, ok(clientStart(from, theirs))._2))
    ok(responder(suite, ours, ok(decode(suite, State.Propose, wire))))

  test("each build's newest node-to-node version, without and with experimental protocols") {
    val tables = Vector(NtnVersionTable.Release, NtnVersionTable.Leios, NtnVersionTable.Node12)
    assertEquals(
      tables.map(t => (t.maximum(false).number, t.maximum(true).number)),
      Vector((15, 16), (15, 17), (16, 17))
    )
    assertEquals(NtnVersionTable.Node12.versions.map(_.number), Vector(14, 15, 16, 17))
    assertEquals(
      NtnVersionTable.Node12.versions.filter(NtnVersionTable.Node12.carriesPeras),
      Vector(NtnVersion.V17)
    )
  }

  test("the 12.0 node proposes 14 to 16, each of four fields, and 17 of five as an experiment") {
    val released = "0e8418a4f400f4" + "0f8418a4f400f4" + "108418a4f400f4"
    val suite = Suite.Node12NodeToNode
    assertEquals(hexOf(suite, ok(clientStart(suite, node12))._2), "8200a3" + released)
    assertEquals(
      hexOf(suite, ok(clientStart(suite, offers(NtnVersionTable.Node12, true)))._2),
      "8200a4" + released + "118518a4f400f4f4"
    )
  }

  test("two 12.0 nodes agree 16; with an 11.x or a Leios node as released, 15") {
    val suite = Suite.Node12NodeToNode
    val peers = Vector(
      (suite, NtnVersionTable.Node12, 16),
      (Suite.NodeToNode, NtnVersionTable.Release, 15),
      (Suite.LeiosNodeToNode, NtnVersionTable.Leios, 15)
    )
    peers.foreach { (peer, table, version) =>
      val theirs = offers(table, experimental = false)
      val agreed = Result.Negotiated(version, Data(164, initiatorOnly = false))
      assertEquals(answered(suite, node12, peer, theirs)._2, agreed, peer)
      assertEquals(answered(peer, theirs, suite, node12)._2, agreed, peer)
    }
  }

  test("with a Leios node running experimental protocols a 12.0 node agrees 16") {
    val theirs = offers(NtnVersionTable.Leios, experimental = true)
    val agreed = Result.Negotiated(16, Data(164, initiatorOnly = false))
    assertEquals(
      answered(Suite.Node12NodeToNode, node12, Suite.LeiosNodeToNode, theirs)._2,
      agreed
    )
    assertEquals(
      answered(Suite.LeiosNodeToNode, theirs, Suite.Node12NodeToNode, node12)._2,
      agreed
    )
  }

  // 16 is the highest version of both sides, and neither side tries 15 once its data does not
  // decode (`acceptOrRefuse`, ouroboros-network e1d9cb90
  // `ouroboros-network/framework/lib/Ouroboros/Network/Protocol/Handshake/Client.hs`)
  test("an 11.x node offering its experimental 16 and a 12.0 node refuse each other") {
    val theirs = offers(NtnVersionTable.Release, experimental = true)
    val (toThem, refused) = answered(Suite.Node12NodeToNode, node12, Suite.NodeToNode, theirs)
    assertEquals(
      refused,
      Result.Rejected(
        Reason.DecodeError(
          16,
          "invalid encoding for perasSupport given the version NodeToNodeV_16: [TBool False]"
        )
      )
    )
    assert(hexOf(Suite.Node12NodeToNode, toThem).startsWith("820283" + "01" + "10"))
    assertEquals(
      answered(Suite.NodeToNode, theirs, Suite.Node12NodeToNode, node12)._2,
      Result.Rejected(
        Reason.DecodeError(
          16,
          "invalid encoding for perasSupport given the version NodeToNodeV_16: []"
        )
      )
    )
  }

  /** The answer of the node-to-client server of `offer` to a client that proposes `versions`. */
  private def local(offer: NtcVersionOffer, versions: Seq[Int]): (Message, Result) =
    val suite = Suite.nodeToClient(offer.table)
    val entries = versions.map(v => f"1980$v%02x" + "8218a4f4").mkString
    val wire = Bytes.fromHex("8200" + f"${0xa0 + versions.size}%02x" + entries)
    ok(
      responder(
        suite,
        nodeToClientOffers(offer, Data(164)),
        ok(decode(suite, State.Propose, ok(wire)))
      )
    )

  test("the node-to-client versions of each build, without and with experimental protocols") {
    def offered(build: ReferenceBuild): (Vector[Int], Vector[Int]) =
      def under(experimental: Boolean) =
        NtcVersionOffer.of(NtcVersionTable.of(build), experimental).versions.map(_.number)
      (under(false), under(true))
    val (to23, to24) = ((16 to 23).toVector, (16 to 24).toVector)
    assertEquals(
      ReferenceBuild.values.toVector.map(b => b -> offered(b)),
      Vector(
        ReferenceBuild.Release11_1 -> (to23, to23),
        ReferenceBuild.Release11_2 -> (to23, to23),
        ReferenceBuild.Leios -> (to23, to24),
        ReferenceBuild.Release12_0 -> (Vector(23, 24), Vector(23, 24))
      )
    )
  }

  test("the 12.0 node serves a client at 24 or 23, and refuses one that offers up to 22") {
    val offer = NtcVersionOffer.of(NtcVersionTable.Node12, experimentalProtocols = false)
    val suite = Suite.Node12NodeToClient
    assertEquals(local(offer, 16 to 24)._2, Result.Negotiated(24, Data(164)))
    assertEquals(local(offer, 16 to 23)._2, Result.Negotiated(23, Data(164)))
    val (refusal, refused) = local(offer, 16 to 22)
    assertEquals(refused, Result.Rejected(Reason.VersionMismatch(Vector(23, 24))))
    assertEquals(hexOf(suite, refusal), "82028200" + "82" + "198017" + "198018")
    assertEquals((0 to 40).filter(recognized(suite, _)).toVector, Vector(23, 24))
  }

  /** The refusal `suite` 's node answers a proposal of `version` with data `data` with, read back
    * from its bytes.
    */
  private def refusal(suite: Suite, ours: Vector[(Int, Data)], version: String, data: String) =
    val proposal = ok(decode(suite, State.Propose, ok(Bytes.fromHex("8200a1" + version + data))))
    val (answer, result) = ok(responder(suite, ours, proposal))
    val wire = ok(encode(suite, answer))
    assertEquals(ok(decode(suite, State.Confirm, wire)), answer)
    result match
      case Result.Rejected(reason) =>
        assertEquals(answer, Message.Refuse(reason))
        reason
      case other => fail(other.toString)

  // `acceptableVersion` and `decodeTerm` (ouroboros-network f4bf3dd0
  // `cardano-diffusion/api/lib/Cardano/Network/NodeToClient/Version.hs:123-152`; the same at
  // e1d9cb90, 127-156)
  private def refusesClients(table: NtcVersionTable): Unit =
    val offer = NtcVersionOffer.of(table, experimentalProtocols = false)
    val (suite, newest) = (Suite.nodeToClient(table), offer.max.number)
    val ours = nodeToClientOffers(offer, Data(1))
    def refused(data: String) = refusal(suite, ours, f"1980$newest%02x", data)
    assertEquals(
      refused("8202f4"),
      Reason.Refused(
        newest,
        "version data mismatch: " +
          "NodeToClientVersionData {networkMagic = NetworkMagic 1, query = False} /= " +
          "NodeToClientVersionData {networkMagic = NetworkMagic 2, query = False}"
      )
    )
    assertEquals(
      refused("8102"),
      Reason.DecodeError(newest, "unknown encoding: TList [TInt 2]")
    )
    assertEquals(
      refused("821b0000000100000000f4"),
      Reason.DecodeError(newest, "networkMagic out of bound: 4294967296")
    )
    assertEquals(refused("8220f4"), Reason.DecodeError(newest, "networkMagic out of bound: -1"))
    assertEquals(
      refused("821bfffffffffffffffff4"),
      Reason.DecodeError(
        newest,
        "unknown encoding: TList [TInteger 18446744073709551615,TBool False]"
      )
    )

  test("the 11.2 and the 12.0 node refuse a client's version data in the reference's words") {
    refusesClients(NtcVersionTable.Release11_2)
    refusesClients(NtcVersionTable.Node12)
  }

  // `acceptableVersion` of node-to-node (f4bf3dd0 `NodeToNode/Version.hs:134-148`; the
  // same at e1d9cb90, 138-153)
  test("the 11.2 and the 12.0 node refuse a peer of another network in the reference's words") {
    def refused(suite: Suite, ours: Vector[(Int, Data)], version: Int) = assertEquals(
      refusal(suite, ours, f"$version%02x", "8402f501f4"),
      Reason.Refused(
        version,
        "version data mismatch: NodeToNodeVersionData {networkMagic = NetworkMagic 164, " +
          "diffusionMode = InitiatorAndResponderDiffusionMode, peerSharing = PeerSharingDisabled, " +
          "query = False, perasSupport = PerasUnsupported} /= " +
          "NodeToNodeVersionData {networkMagic = NetworkMagic 2, " +
          "diffusionMode = InitiatorOnlyDiffusionMode, peerSharing = PeerSharingEnabled, " +
          "query = False, perasSupport = PerasUnsupported}"
      ),
      suite
    )
    refused(Suite.Release11_2NodeToNode, offers(NtnVersionTable.Release, false), 15)
    refused(Suite.Node12NodeToNode, node12, 16)
  }

  test("11.1 and the Leios build word their refusals as they did") {
    Vector(Suite.NodeToClient, Suite.LeiosNodeToClient).foreach { suite =>
      def refused(data: String) = refusal(suite, Vector(23 -> Data(1)), "198017", data)
      assertEquals(refused("8202f4"), Reason.Refused(23, "network magic mismatch"), suite)
      assertEquals(refused("8102"), Reason.DecodeError(23, "NtC data arity"), suite)
    }
    Vector(Suite.NodeToNode, Suite.LeiosNodeToNode).foreach(suite =>
      assertEquals(
        refusal(suite, Vector(15 -> Data(1)), "0f", "8402f501f4"),
        Reason.Refused(15, "network magic mismatch"),
        suite
      )
    )
  }

  test("a 12.0 session writes the inner result of GetCBOR at 24") {
    assertEquals(
      NtcVersionTable.Node12.versions.map(NtcVersionTable.Node12.cborEncoding),
      Vector(NtcVersion.V24, NtcVersion.V24)
    )
  }
end Node12VersionTableSuite
