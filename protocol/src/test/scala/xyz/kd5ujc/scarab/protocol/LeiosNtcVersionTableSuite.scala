// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.protocol

import xyz.kd5ujc.scarab.codec.Bytes

import Handshake.*

/** The Leios build's node-to-client version table from rc-2026w50: version 24 beside 16 to 23
  * (ouroboros-network b658ab88
  * `cardano-diffusion/api/lib/Cardano/Network/NodeToClient/Version.hs:74, 91, 99`;
  * ouroboros-consensus ee9649b0
  * `ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Node.hs:352-357`),
  * offered only with `ExperimentalProtocolsEnabled`, 23 being the latest released version
  * (cardano-node 644be620 `cardano-node/src/Cardano/Node/Run.hs:592-602`). The release builds'
  * table (16 to 23) is unchanged: a proposal that holds 24 is answered as before.
  */
class LeiosNtcVersionTableSuite extends munit.FunSuite:
  private def hexOf(suite: Suite, m: Message): String =
    encode(suite, m).fold(e => fail(e.toString), identity).hex

  private def bytes(hex: String): Bytes = Bytes.fromHex(hex).fold(e => fail(e.toString), identity)

  /** A proposal of `versions` with magic 164 and no query, as a client writes it on the wire. */
  private def proposal(suite: Suite, versions: Seq[Int]): Message =
    val entries = versions.map(v => f"1980$v%02x" + "8218a4f4").mkString
    decode(suite, State.Propose, bytes("8200" + f"${0xa0 + versions.size}%02x" + entries))
      .fold(e => fail(e.message), identity)

  /** A w51 client's proposal: 16 to 24 (`cardano-cli` offers every version it knows). */
  private val w51Client = (16 to 24)

  private def answer(suite: Suite, offer: NtcVersionOffer, versions: Seq[Int]) =
    responder(suite, nodeToClientOffers(offer.max, Data(164)), proposal(suite, versions))
      .fold(e => fail(e.toString), identity)

  private val leiosExperimental = NtcVersionOffer.of(NtcVersionTable.Leios, true)
  private val leiosReleased = NtcVersionOffer.of(NtcVersionTable.Leios, false)

  test("the Leios table knows 16 to 24, the release table 16 to 23") {
    assertEquals(NtcVersionTable.Leios.versions.map(_.number), (16 to 24).toVector)
    assertEquals(NtcVersionTable.Release.versions.map(_.number), (16 to 23).toVector)
    assertEquals(NtcVersion.All, NtcVersionTable.Release.versions)
    assertEquals(NtcVersion.fromNumber(24), None)
    assertEquals(NtcVersion.known(24), Some(NtcVersion.V24))
    assertEquals(recognized(Suite.NodeToClient, 24), false)
    assertEquals(recognized(Suite.LeiosNodeToClient, 24), true)
    assertEquals((0 to 40).filter(recognized(Suite.LeiosNodeToClient, _)), (16 to 24).toVector)
    assertEquals(wireVersion(Suite.LeiosNodeToClient, 24), Right(0x8018))
  }

  test("version 24 is offered only with experimental protocols, and only by the Leios build") {
    assertEquals(leiosExperimental.max, NtcVersion.V24)
    assertEquals(leiosReleased.max, NtcVersion.V23)
    assertEquals(NtcVersionOffer.of(NtcVersionTable.Release, true).max, NtcVersion.V23)
    assertEquals(NtcVersionOffer.Release.versions, NtcVersion.All)
    assertEquals(NtcVersionTable.of(ReferenceBuild.Leios), NtcVersionTable.Leios)
    assertEquals(NtcVersionTable.of(ReferenceBuild.Release11_1), NtcVersionTable.Release)
    assertEquals(NtcVersionTable.of(ReferenceBuild.Release11_2), NtcVersionTable.Release11_2)
    assertEquals(NtcVersionTable.Release11_2.versions, NtcVersionTable.Release.versions)
    assertEquals(Suite.nodeToClient(NtcVersionTable.Leios), Suite.LeiosNodeToClient)
    assertEquals(Suite.nodeToClient(NtcVersionTable.Release), Suite.NodeToClient)
    assertEquals(
      Suite.nodeToClient(NtcVersionTable.Release11_2),
      Suite.Release11_2NodeToClient
    )
  }

  test("the Leios build with experimental protocols accepts a w51 client at 24") {
    val (message, result) = answer(Suite.LeiosNodeToClient, leiosExperimental, w51Client)
    assertEquals(hexOf(Suite.LeiosNodeToClient, message), "8301" + "198018" + "8218a4f4")
    assertEquals(result, Result.Negotiated(24, Data(164)))
  }

  test("the Leios build without experimental protocols accepts a w51 client at 23") {
    val (message, result) = answer(Suite.LeiosNodeToClient, leiosReleased, w51Client)
    assertEquals(hexOf(Suite.LeiosNodeToClient, message), "8301" + "198017" + "8218a4f4")
    assertEquals(result, Result.Negotiated(23, Data(164)))
  }

  test("a release build answers a w51 client at 23, and refuses 24 alone listing 16 to 23") {
    val (accepted, result) = answer(Suite.NodeToClient, NtcVersionOffer.Release, w51Client)
    assertEquals(hexOf(Suite.NodeToClient, accepted), "8301" + "198017" + "8218a4f4")
    assertEquals(result, Result.Negotiated(23, Data(164)))
    val (refused, _) = answer(Suite.NodeToClient, NtcVersionOffer.Release, Vector(24))
    assertEquals(
      hexOf(Suite.NodeToClient, refused),
      "82028200" + "88" + (16 to 23).map(v => f"1980$v%02x").mkString
    )
  }

  test(
    "the Leios build with experimental protocols lists 16 to 24 in a refusal and a query reply"
  ) {
    val (refused, _) = answer(Suite.LeiosNodeToClient, leiosExperimental, Vector(25))
    assertEquals(
      hexOf(Suite.LeiosNodeToClient, refused),
      "82028200" + "89" + (16 to 24).map(v => f"1980$v%02x").mkString
    )
    val query = decode(
      Suite.LeiosNodeToClient,
      State.Propose,
      bytes("8200a1" + "198018" + "8218a4f5")
    ).fold(e => fail(e.message), identity)
    val (reply, _) =
      responder(
        Suite.LeiosNodeToClient,
        nodeToClientOffers(leiosExperimental.max, Data(164)),
        query
      )
        .fold(e => fail(e.toString), identity)
    assertEquals(
      hexOf(Suite.LeiosNodeToClient, reply),
      "8203" + "a9" + (16 to 24).map(v => f"1980$v%02x" + "8218a4f4").mkString
    )
  }
end LeiosNtcVersionTableSuite
