// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import io.circe.{Json, parser}
import io.circe.syntax.*
import java.nio.file.{Files, Path}
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** The Conway genesis committee's members are read as aeson's `FromJSON (Map k v)` of a key read by
  * a parser reads them (aeson v2.2.5.0 `src/Data/Aeson/Types/FromJSON.hs:2026-2029`): of two
  * spellings of one credential, the first in the `KeyMap` 's key order is kept.
  */
class CommitteeMembersSuite extends FunSuite:
  private given ReferenceBuild = ReferenceBuild.Release11_1

  private val conway =
    val text = Files.readString(Path.of("fixtures", "preview", "genesis", "conway-genesis.json"))
    parser.parse(text).fold(e => fail(e.message), identity)

  test("of two spellings of one member's credential, the first in aeson's key order is kept") {
    val hash = "ab" * 28
    // "keyHash-AB.." sorts before "keyHash-ab.." in aeson's Text order, so its expiry is kept; a
    // reader that kept the last entry written would keep 20.
    val members =
      Json.obj(s"keyHash-${hash.toUpperCase}" -> 10.asJson, s"keyHash-$hash" -> 20.asJson)
    val genesis = conway.hcursor.downField("committee").downField("members").set(members).top
    val read = genesis
      .toRight(fail("no committee members in the fixture"))
      .flatMap(g => ConwayGenesis.committeeAndConstitution(g.hcursor).left.map(_.problem))
      .map(_._1.map(_.members))
    val key = Bytes.fromHex(hash).fold(e => fail(e.toString), identity)
    val kept: Map[Credential, BigInt] = Map(Credential.Key(key) -> BigInt(10))
    assertEquals(read, Right(Some(kept)))
  }
