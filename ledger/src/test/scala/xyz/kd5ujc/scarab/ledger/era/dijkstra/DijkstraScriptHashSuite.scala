// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.dijkstra

import munit.ScalaCheckSuite
import org.scalacheck.{Gen, Prop}
import org.scalacheck.Prop.forAll
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.era.Plutus

/** Dijkstra's script hash, which each script memoizes (an Optimisation approved for #1380 on
  * 2026-12-10, REF-6), against the hash it stands beside, `hashScript` of every era: Blake2b-224 of
  * the script's prefix and its original bytes (`Core.hs:612-617`, cardano-ledger 7e72138b), on
  * Plutus scripts of each of Dijkstra's languages. The native scripts' are in
  * [[DijkstraNativeScriptSuite]].
  */
class DijkstraScriptHashSuite extends ScalaCheckSuite:
  private val s = DijkstraScript.instance

  private val plutus: Gen[DijkstraPlutusScript] =
    for
      bytes <- Gen.containerOf[Vector, Byte](Gen.choose(Byte.MinValue, Byte.MaxValue))
      make <- Gen.oneOf[Bytes => DijkstraPlutusScript](
        b => DijkstraPlutusScript.V1(Plutus(b)),
        b => DijkstraPlutusScript.V2(Plutus(b)),
        b => DijkstraPlutusScript.V3(Plutus(b)),
        b => DijkstraPlutusScript.V4(Plutus(b))
      )
    yield make(Bytes(bytes))

  property("a Plutus script's memoized hash is the hash of its prefix and bytes, asked twice") {
    forAll(plutus) { p =>
      val script = s.fromPlutusScript(p)
      val expected =
        Blake2b.hash224.hash(Bytes(Vector(s.scriptPrefixTag(script))) ++ s.originalBytes(script))
      Prop(s.hashScript(script) == expected) && Prop(s.hashScript(script) == expected)
    }
  }
