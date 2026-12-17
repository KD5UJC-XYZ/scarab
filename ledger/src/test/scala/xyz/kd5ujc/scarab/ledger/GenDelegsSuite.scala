// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import io.circe.Json
import io.circe.syntax.*
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes

/** [[GenesisState.genDelegs]] reads the Shelley genesis's `genDelegs` as aeson's
  * `FromJSON (Map (KeyHash GenesisRole) GenDelegPair)` does (cardano-ledger f649f975
  * `Cardano/Ledger/Hashes.hs:295-300`; aeson v2.2.5.0
  * `src/Data/Aeson/Types/FromJSON.hs:2026-2029`).
  */
class GenDelegsSuite extends FunSuite:
  private val genesisKey = "ab" * 28
  private val delegate = "cd" * 28
  private val vrf = "ef" * 32

  private def bytes(hex: String): Bytes = Bytes.fromHex(hex).fold(e => fail(e.toString), identity)

  private def shelley(entries: (String, Json)*): Json =
    Json.obj("genDelegs" -> Json.obj(entries*))

  private def pair(delegate: String, vrf: String, more: (String, Json)*): Json =
    Json.obj((Seq("delegate" -> delegate.asJson, "vrf" -> vrf.asJson) ++ more)*)

  test("a member of a pair other than delegate and vrf is not read, whatever its value") {
    assertEquals(
      GenesisState.genDelegs(shelley(genesisKey -> pair(delegate, vrf, "note" -> false.asJson))),
      Right(Map(bytes(genesisKey) -> GenDelegPair(bytes(delegate), bytes(vrf))))
    )
  }

  test("of two spellings of one genesis key, the first in aeson's key order is kept") {
    val other = "12" * 28
    // "AB.." sorts before "ab.." in aeson's Text order, so its pair is kept; a reader that kept the
    // last entry written would keep the lowercase one's.
    val read = GenesisState.genDelegs(
      shelley(
        genesisKey.toUpperCase -> pair(delegate, vrf),
        genesisKey -> pair(other, vrf)
      )
    )
    assertEquals(read, Right(Map(bytes(genesisKey) -> GenDelegPair(bytes(delegate), bytes(vrf)))))
  }

  test("a pair without vrf, or with a vrf that is not a string, is refused") {
    val missing = Json.obj("delegate" -> delegate.asJson)
    assertEquals(
      GenesisState.genDelegs(shelley(genesisKey -> missing)).left.map(_.problem),
      Left(ConfigProblem.MissingField("genDeleg", "vrf"))
    )
    val number = Json.obj("delegate" -> delegate.asJson, "vrf" -> 1.asJson)
    assert(
      GenesisState.genDelegs(shelley(genesisKey -> number)).left.map(_.problem) match
        case Left(ConfigProblem.JsonField("genesis", "genDelegs", _)) => true
        case _                                                        => false
    )
  }
