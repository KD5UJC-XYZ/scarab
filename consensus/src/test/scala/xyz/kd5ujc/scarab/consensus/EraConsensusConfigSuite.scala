// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus

import java.nio.file.Path
import java.time.Instant
import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.forAll
import scala.language.strictEquality
import xyz.kd5ujc.scarab.codec.Rational
import xyz.kd5ujc.scarab.ledger.{EpochGeometry, Genesis, TestGeometry}
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild}

/** Equivalence and type-safety tests for [[EraConsensusConfig]] and the opaque candidate-nonce
  * windows of [[EpochGeometry]].
  */
class EraConsensusConfigSuite extends ScalaCheckSuite:

  // a genesis file's value as the node reads it (`AesonFile`)
  private def genesisJson(path: java.nio.file.Path): io.circe.Json =
    xyz.kd5ujc.scarab.ledger.json.AesonFile
      .read(xyz.kd5ujc.scarab.codec.Bytes.fromArray(java.nio.file.Files.readAllBytes(path)))
      .flatMap(r => r.finish(r.json))
      .fold(e => fail(e.message), identity)

  private given ReferenceBuild = ReferenceBuild.Release11_1
  private val start = Instant.parse("2026-01-01T00:00:00Z")

  private def legacyCandidateNonceWindow(era: Era, geometry: EpochGeometry): BigInt =
    if era.ordinal >= Era.Conway.ordinal then geometry.randomnessStabilisationWindow.toBigInt
    else geometry.stabilityWindow.toBigInt

  private def geometryOf(k: Long, f: Rational): EpochGeometry =
    EpochGeometry(
      start,
      1000,
      TestGeometry.slots(86400),
      TestGeometry.k(k),
      TestGeometry.f(f)
    )

  private def assertEquivalenceForAllEras(geometry: EpochGeometry): Unit =
    assertEquals(
      EraConsensusConfig[Shelley].candidateNonceWindow(geometry).toBigInt,
      legacyCandidateNonceWindow(Era.Shelley, geometry)
    )
    assertEquals(
      EraConsensusConfig[Allegra].candidateNonceWindow(geometry).toBigInt,
      legacyCandidateNonceWindow(Era.Allegra, geometry)
    )
    assertEquals(
      EraConsensusConfig[Mary].candidateNonceWindow(geometry).toBigInt,
      legacyCandidateNonceWindow(Era.Mary, geometry)
    )
    assertEquals(
      EraConsensusConfig[Alonzo].candidateNonceWindow(geometry).toBigInt,
      legacyCandidateNonceWindow(Era.Alonzo, geometry)
    )
    assertEquals(
      EraConsensusConfig[Babbage].candidateNonceWindow(geometry).toBigInt,
      legacyCandidateNonceWindow(Era.Babbage, geometry)
    )
    assertEquals(
      EraConsensusConfig[Conway].candidateNonceWindow(geometry).toBigInt,
      legacyCandidateNonceWindow(Era.Conway, geometry)
    )
    assertEquals(
      EraConsensusConfig[Dijkstra].candidateNonceWindow(geometry).toBigInt,
      legacyCandidateNonceWindow(Era.Dijkstra, geometry)
    )
    Vector(
      Era.Shelley,
      Era.Allegra,
      Era.Mary,
      Era.Alonzo,
      Era.Babbage,
      Era.Conway,
      Era.Dijkstra
    ).foreach { era =>
      assertEquals(
        EraConsensusConfig.windowForEra(era, geometry).map(_.windowSlots),
        Some(legacyCandidateNonceWindow(era, geometry)),
        s"era $era"
      )
    }
    assertEquals(EraConsensusConfig.windowForEra(Era.Byron, geometry), None)

  test(
    "EraConsensusConfig candidate-nonce window matches legacy era ordinal check across all eras"
  ) {
    Vector("mainnet", "preprod", "preview").foreach { network =>
      val g = Genesis
        .shelley(genesisJson(Path.of(s"fixtures/$network/genesis/shelley-genesis.json")))
        .fold(e => fail(e.message), _.geometry)
      assertEquivalenceForAllEras(g)
    }
  }

  property(
    "EraConsensusConfig candidate-nonce window equals legacy ordinal branch for any k and f"
  ) {
    forAll(Gen.choose(1L, 5000L), Gen.choose(1, 999)) { (k, thousandths) =>
      val g = geometryOf(k, Rational(thousandths, 1000))
      val expected = Vector(
        Era.Shelley -> EraConsensusConfig[Shelley].candidateNonceWindow(g).toBigInt,
        Era.Allegra -> EraConsensusConfig[Allegra].candidateNonceWindow(g).toBigInt,
        Era.Mary -> EraConsensusConfig[Mary].candidateNonceWindow(g).toBigInt,
        Era.Alonzo -> EraConsensusConfig[Alonzo].candidateNonceWindow(g).toBigInt,
        Era.Babbage -> EraConsensusConfig[Babbage].candidateNonceWindow(g).toBigInt,
        Era.Conway -> EraConsensusConfig[Conway].candidateNonceWindow(g).toBigInt,
        Era.Dijkstra -> EraConsensusConfig[Dijkstra].candidateNonceWindow(g).toBigInt
      )
      expected.forall((era, window) => window == legacyCandidateNonceWindow(era, g))
    }
  }

  test("each era resolves its protocol family and window type") {
    assertEquals(EraConsensusConfig[Shelley].protocol, ConsensusProtocol.TPraos)
    assertEquals(EraConsensusConfig[Allegra].protocol, ConsensusProtocol.TPraos)
    assertEquals(EraConsensusConfig[Mary].protocol, ConsensusProtocol.TPraos)
    assertEquals(EraConsensusConfig[Alonzo].protocol, ConsensusProtocol.TPraos)
    assertEquals(EraConsensusConfig[Babbage].protocol, ConsensusProtocol.Praos)
    assertEquals(EraConsensusConfig[Conway].protocol, ConsensusProtocol.Praos)
    assertEquals(
      EraConsensusConfig.dijkstra(using ReferenceBuild.Release11_1).protocol,
      ConsensusProtocol.Praos
    )
    assertEquals(
      EraConsensusConfig.dijkstra(using ReferenceBuild.Release11_2).protocol,
      ConsensusProtocol.Praos
    )
    assertEquals(
      EraConsensusConfig.dijkstra(using ReferenceBuild.Leios).protocol,
      ConsensusProtocol.Praos2
    )
    val g = geometryOf(432, Rational(1, 20))
    val frac = xyz.kd5ujc.scarab.crypto.vrf.PraosLeaderThreshold.Fraction
      .checked(1, 20)
      .fold(e => fail(e.toString), identity)
    val cfg = PraosConfig(g, 129600, 62, frac)
    assert(
      EraConsensusConfig
        .dijkstra(using ReferenceBuild.Release11_1)
        .params(cfg)
        .isInstanceOf[ConsensusParams.Praos[?]]
    )
    assert(
      EraConsensusConfig
        .dijkstra(using ReferenceBuild.Leios)
        .params(cfg)
        .isInstanceOf[ConsensusParams.Praos2]
    )
  }

  test(
    "StabilityWindow and RandomnessWindow are distinct opaque types built only by EpochGeometry"
  ) {
    val g = geometryOf(432, Rational(1, 20))
    val s: EpochGeometry.StabilityWindow = EraConsensusConfig[Babbage].candidateNonceWindow(g)
    val r: EpochGeometry.RandomnessWindow = EraConsensusConfig[Conway].candidateNonceWindow(g)
    assertEquals(s.toBigInt, BigInt(25920))
    assertEquals(r.toBigInt, BigInt(34560))

    val rInS = compileErrors("val x: EpochGeometry.StabilityWindow = r")
    val sInR = compileErrors("val x: EpochGeometry.RandomnessWindow = s")
    val eqMixed = compileErrors("val x: Boolean = (s == r)")
    val wordInS = compileErrors(
      "val x: EpochGeometry.StabilityWindow = xyz.kd5ujc.scarab.ledger.state.Word64.zero"
    )
    val wordInR = compileErrors(
      "val x: EpochGeometry.RandomnessWindow = xyz.kd5ujc.scarab.ledger.state.Word64.zero"
    )
    val babbageInR = compileErrors(
      "val x: EpochGeometry.RandomnessWindow = EraConsensusConfig[Babbage].candidateNonceWindow(g)"
    )
    val conwayInS = compileErrors(
      "val x: EpochGeometry.StabilityWindow = EraConsensusConfig[Conway].candidateNonceWindow(g)"
    )
    assert(rInS.contains("Found:"), rInS)
    assert(sInR.contains("Found:"), sInR)
    assert(eqMixed.contains("cannot be compared"), eqMixed)
    assert(wordInS.contains("Found:"), wordInS)
    assert(wordInR.contains("Found:"), wordInR)
    assert(babbageInR.contains("Found:"), babbageInR)
    assert(conwayInS.contains("Found:"), conwayInS)
  }
