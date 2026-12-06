// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.protocol

import xyz.kd5ujc.scarab.codec.Bytes

import Handshake.*

/** The Leios build's node-to-node version table at rc-2026w49 (ouroboros-network 7732e7ec
  * `cardano-diffusion/api/lib/Cardano/Network/NodeToNode/Version.hs:86-111, 158-234`): versions 14
  * to 17, the Peras flag from 17, so version 16's data is four fields; the release builds' table
  * (14 to 16, the flag from 16) is unchanged.
  */
class LeiosVersionTableSuite extends munit.FunSuite:
  private def hexOf(suite: Suite, m: Message): String =
    encode(suite, m).fold(e => fail(e.toString), identity).hex

  private def bytes(hex: String): Bytes = Bytes.fromHex(hex).fold(e => fail(e.toString), identity)

  private val ours: Vector[(Int, Data)] =
    nodeToNodeOffers(NtnVersion.V17, Data(164, initiatorOnly = true))

  /** A w49 relay's versions as its `encodeData` writes them (`Version.hs:184-199`,
    * ouroboros-network 7732e7ec): four fields up to 16, the Peras flag fifth at 17.
    */
  private val relayOffers: Vector[(Int, Data)] =
    Vector(14, 15, 16, 17).map(_ -> Data(164, initiatorOnly = false, peerSharing = true))

  test("the Leios table knows 14 to 17 and writes the Peras flag from 17 only") {
    assertEquals(NtnVersionTable.Leios.versions.map(_.number), Vector(14, 15, 16, 17))
    assertEquals(NtnVersionTable.Leios.perasFrom, NtnVersion.V17)
    assertEquals(NtnVersionTable.Leios.maximum(experimentalProtocols = true), NtnVersion.V17)
    assertEquals(NtnVersionTable.Leios.maximum(experimentalProtocols = false), NtnVersion.V15)
  }

  test("the release table is as before: 14 to 16, the Peras flag from 16, no 17") {
    assertEquals(NtnVersionTable.Release.versions.map(_.number), Vector(14, 15, 16))
    assertEquals(NtnVersionTable.Release.perasFrom, NtnVersion.V16)
    assertEquals(NtnVersion.All, NtnVersionTable.Release.versions)
    assertEquals(NtnVersion.fromNumber(17), None)
    assertEquals(recognized(Suite.NodeToNode, 17), false)
    assertEquals(recognized(Suite.LeiosNodeToNode, 17), true)
  }

  test("our Leios proposal of 14 to 17: four fields up to 16, the Peras flag at 17") {
    val proposal =
      clientStart(Suite.LeiosNodeToNode, ours).fold(e => fail(e.toString), identity)._2
    assertEquals(
      hexOf(Suite.LeiosNodeToNode, proposal),
      "8200a4" + "0e8418a4f500f4" + "0f8418a4f500f4" + "108418a4f500f4" + "118518a4f500f4f4"
    )
  }

  test("the release proposal of 14 to 16 keeps the Peras flag at 16") {
    val release = nodeToNodeOffers(NtnVersion.V16, Data(164, initiatorOnly = true))
    val proposal = clientStart(Suite.NodeToNode, release).fold(e => fail(e.toString), identity)._2
    assertEquals(
      hexOf(Suite.NodeToNode, proposal),
      "8200a3" + "0e8418a4f500f4" + "0f8418a4f500f4" + "108518a4f500f4f4"
    )
  }

  test("version 16's data is four fields under the Leios table, five under the release one") {
    val fields = Vector(Term.Integer(164), Term.Bool(true), Term.Integer(0), Term.Bool(false))
    val four = Term.Arr(fields)
    val five = Term.Arr(fields :+ Term.Bool(false))
    assertEquals(decodeData(Suite.LeiosNodeToNode, 16, four), Right(Data(164)))
    // `decodePerasSupportOptional` (ouroboros-network 7732e7ec
    // `cardano-diffusion/api/lib/Cardano/Network/NodeToNode/Version.hs:229-237`)
    assertEquals(
      decodeData(Suite.LeiosNodeToNode, 16, five).left.map(_.message),
      Left("invalid encoding for perasSupport given the version NodeToNodeV_16: [TBool False]")
    )
    assertEquals(decodeData(Suite.LeiosNodeToNode, 17, five), Right(Data(164)))
    assertEquals(
      decodeData(Suite.LeiosNodeToNode, 17, four),
      Left(ProtocolError.NtNPerasEncoding(17, Vector.empty))
    )
    assertEquals(decodeData(Suite.NodeToNode, 16, five), Right(Data(164)))
    assertEquals(
      decodeData(Suite.NodeToNode, 16, four),
      Left(ProtocolError.NtNPerasEncoding(16, Vector.empty))
    )
  }

  test("a w49 relay offering 14 to 17 answers our proposal with 17, Peras off") {
    val proposal =
      clientStart(Suite.LeiosNodeToNode, ours).fold(e => fail(e.toString), identity)._2
    val (answer, result) = responder(Suite.LeiosNodeToNode, relayOffers, proposal)
      .fold(e => fail(e.toString), identity)
    assertEquals(hexOf(Suite.LeiosNodeToNode, answer), "8301" + "11" + "8518a4f500f4f4")
    assertEquals(result, Result.Negotiated(17, Data(164, initiatorOnly = true)))
  }

  test("a w49 relay's acceptance of 16, four fields, is read and agreed") {
    val (client, _) = clientStart(Suite.LeiosNodeToNode, ours).fold(e => fail(e.toString), identity)
    val accept = decode(Suite.LeiosNodeToNode, State.Confirm, bytes("8301" + "10" + "8418a4f500f4"))
      .fold(e => fail(e.message), identity)
    assertEquals(
      client.receive(accept).map(_._2),
      Right(Result.Negotiated(16, Data(164, initiatorOnly = true)))
    )
  }

  test("our Leios responder answers a w49 node's proposal of 14 to 17 with 17") {
    val theirs =
      clientStart(Suite.LeiosNodeToNode, relayOffers).fold(e => fail(e.toString), identity)._2
    val (_, result) =
      responder(Suite.LeiosNodeToNode, ours, theirs).fold(e => fail(e.toString), identity)
    assertEquals(result, Result.Negotiated(17, Data(164, initiatorOnly = true)))
  }
end LeiosVersionTableSuite
