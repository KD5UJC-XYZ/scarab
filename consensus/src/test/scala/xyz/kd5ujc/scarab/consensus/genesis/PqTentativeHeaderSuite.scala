// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.genesis

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.state.{BlockIssuer, KeyHash, ShelleyBasedEra}
import xyz.kd5ujc.scarab.ledger.{Header, PqFixtures, TentativeHeaderError}

import DiffusionPunishment.*

/** The tentative-header view of a header of Dingo's post-quantum prototype ([[PqFixtures]]): its
  * issuer is the hash of the key object, and a key that is neither 32 bytes nor an object has no
  * view.
  */
class PqTentativeHeaderSuite extends FunSuite:
  private def header: Header.Shelley =
    PqFixtures.header.getOrElse(fail("the header does not read")).dijkstraView

  test("a header whose issuer key is an object has a view: the issuer is the object's hash") {
    val h = header
    val issuer = KeyHash
      .fromBytes[BlockIssuer](Blake2b.hash224.hash(h.issuerVkey))
      .fold(e => fail(e.toString), identity)
    view(h) match
      case Right(View.Shelley(ShelleyBasedEra.SDijkstra, blockNo, identity)) =>
        assertEquals(blockNo.toBigInt, BigInt(4))
        assertEquals(identity.issuer, issuer)
        assertEquals(identity.issueNo.toBigInt, BigInt(0))
      case other => fail(s"expected a Dijkstra view, got $other")
  }

  test("an issuer key of 901 bytes that is no object has no view") {
    val noObject = Bytes(Vector.fill(901)(0.toByte))
    assertEquals(
      view(header.copy(issuerVkey = noObject)),
      Left(TentativeHeaderError.IssuerKeyLength(901))
    )
  }
