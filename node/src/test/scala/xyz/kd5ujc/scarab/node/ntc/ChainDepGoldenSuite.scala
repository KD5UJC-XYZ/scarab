// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import io.circe.parser
import java.nio.file.{Files, Path}
import munit.FunSuite
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.state.{MirrorState, SomeEra}
import xyz.kd5ujc.scarab.ledger.Block
import xyz.kd5ujc.scarab.node.read.ChainRead
import xyz.kd5ujc.scarab.node.read.ChainRead.given
import xyz.kd5ujc.scarab.node.{MirrorSteps, NodeSetup}
import xyz.kd5ujc.scarab.protocol.ChainSync.{Point, UInt64}
import xyz.kd5ujc.scarab.protocol.Era
import xyz.kd5ujc.scarab.storage.haskell.state.ReferenceLayout

/** `DebugChainDepState` (`GetChainDepState`, `cardano-cli query protocol-state`) as the reference
  * node answers it, at points of an era-walking chain (`fixtures/chain-dep`, issue 90): the TPraos
  * state in the Shelley to Alonzo eras, the Praos state from Babbage, and the first Babbage epoch,
  * where the Praos state is the translation of the TPraos one (`Praos.hs:763-773`,
  * ouroboros-consensus 82ecba32). The chain is replayed from its blocks and each answer must be the
  * reference's bytes.
  */
class ChainDepGoldenSuite extends FunSuite:
  private val fixtures = Path.of("fixtures/chain-dep")

  private val setup: NodeSetup =
    NodeSetup
      .fromDirectory(ReferenceBuild.Default)(fixtures.resolve("genesis"))
      .fold(e => fail(e.message), identity)

  private val queryEnv = QueryEnv(
    setup.byronParams
      .map(_.startTime)
      .fold(setup.geometry.systemStart)(java.time.Instant.ofEpochSecond),
    setup.geometry,
    setup.praos.forks,
    setup.mirrorEnv().byron,
    setup.globals.maxSupply,
    setup.genesis.raw,
    setup.mirrorEnv().ledger,
    networkMagic = setup.genesis.networkMagic.toLong,
    ledgerConfig = LedgerConfig.answer(setup.ledgerConfig),
    reference = ReferenceLayout.Release11_1
  )

  private val raws: Vector[Bytes] =
    Files
      .readAllLines(fixtures.resolve("blocks.hex"))
      .asScala
      .toVector
      .filter(_.nonEmpty)
      .map(l => Bytes.fromHex(l).fold(e => fail(e.message), identity))

  private val blocks: Vector[Block] =
    raws.map(Block.decode(_, setup.geometry.byron.epochSlots).fold(e => fail(e.message), identity))

  /** The state after each block, by the hash of the block. */
  private lazy val states: Map[String, (Block, MirrorState)] =
    blocks.indices
      .foldLeft((setup.mirrorStart, Map.empty[String, (Block, MirrorState)])) {
        case ((before, acc), i) =>
          MirrorSteps.block(setup, before, blocks(i).header, raws(i)) match
            case Right(next) =>
              val hash = blocks(i).header.hash.hex
              assert(!acc.contains(hash), s"duplicate captured block at line ${i + 1}: $hash")
              (next, acc.updated(hash, (blocks(i), next)))
            case Left(f) => fail(s"block $i rejected by ${f.rule.name}: ${f.reason}")
      }
      ._2

  /** A point the reference was asked at: the tip it acquired, and what it answered. */
  private final case class Golden(
      era: Era,
      epoch: BigInt,
      slot: BigInt,
      hash: String,
      answer: String
  )

  private val goldens: Vector[Golden] =
    parser
      .parse(Files.readString(fixtures.resolve("answers.json")))
      .flatMap(_.as[Vector[io.circe.Json]])
      .fold(e => fail(e.getMessage), identity)
      .map { j =>
        val c = j.hcursor
        val get = (c.get[String]("era"), c.get[BigInt]("epoch"), c.get[BigInt]("slot"))
        val era = get._1.toOption.flatMap(n => Era.values.find(_.toString.equalsIgnoreCase(n)))
        Golden(
          era.getOrElse(fail("unknown era")),
          get._2.getOrElse(fail("epoch")),
          get._3.getOrElse(fail("slot")),
          c.get[String]("hash").getOrElse(fail("hash")),
          c.get[String]("answer").getOrElse(fail("answer"))
        )
      }

  private def label(g: Golden): String = s"${g.era} epoch ${g.epoch} slot ${g.slot}"

  test("the capture has points in every Shelley-based era and in the first Babbage epoch") {
    assertEquals(raws.size, 789, "the complete original block corpus is required")
    assertEquals(goldens.size, 43, "the complete original answer corpus is required")
    assertEquals(goldens.map(_.hash).distinct.size, goldens.size, "acquired points must be unique")
    assertEquals(
      goldens.map(_.era).distinct.toSet,
      Set(Era.Shelley, Era.Allegra, Era.Mary, Era.Alonzo, Era.Babbage, Era.Conway)
    )
    // the first Babbage epoch is the first epoch of that era in the capture
    val babbage = goldens.filter(_.era == Era.Babbage).map(_.epoch)
    assert(goldens.count(g => g.era == Era.Babbage && g.epoch == babbage.min) >= 2)
  }

  test("every point is on the replayed chain, in the era the reference said") {
    goldens.foreach { g =>
      val (block, state) = states.getOrElse(g.hash, fail(s"${label(g)}: no such block"))
      assertEquals(block.header.slot, g.slot, label(g))
      assertEquals(state.era, g.era, label(g))
    }
  }

  private def answered(g: Golden, build: ReferenceBuild): String =
    val (block, state) = states(g.hash)
    val view = QueryView(
      Point.Block(UInt64.saturating(g.slot), block.header.hash),
      Some(block.header.blockNo),
      state
    )
    val query = SomeEra.of(g.era).getOrElse(fail(s"unexpected Byron era ${g.era}")) match
      case SomeEra.Of(w) => NtcQuery.IfCurrent(w, BlockQuery.DebugChainDepState())
    QueryAnswers
      .answer(queryEnv.copy(reference = ReferenceLayout.of(build)), view, Map.empty, query)
      .getOrElse(fail(s"${label(g)}: no answer"))
      .hex

  test("DebugChainDepState is the reference's answer, byte for byte, at every point") {
    goldens.foreach(g => assertEquals(answered(g, ReferenceBuild.Release11_1), g.answer, label(g)))
  }

  // Protocol/Praos.hs and Protocol/TPraos.hs of ouroboros-consensus 88ae3dbc encode the states as
  // 82ecba32, the build that gave the recorded answers
  test("the 11.2 build answers the bytes the 11.1 build does") {
    goldens.foreach(g => assertEquals(answered(g, ReferenceBuild.Release11_2), g.answer, label(g)))
  }

  // Protocol/PolyPraos.hs:385-409 and Protocol/TPraos.hs:318-324 of ouroboros-consensus ee9649b0,
  // and the same file's 385-415 and 317-327 of ea09ca5b, write the fields these recorded answers
  // hold, less the version around them and, in Praos, the constructor of the last slot;
  // cardano-cli 12.0.0 refuses the recorded form ("Size mismatch when decoding PraosState. Expected
  // 8, but found 2."). The codecs themselves are held to rc-2026w51's own examples in
  // `W49ConsensusGoldenSuite`
  test("the Leios build and 12.0 answer the same states without a version") {
    val recorded = "81820[01](82|88)(?:8201|81)(.*)".r
    goldens.foreach { g =>
      val expected = g.answer match
        case recorded(fields, rest) => s"81${fields}81$rest"
        case other                  => fail(s"${label(g)}: not a versioned state: $other")
      List(ReferenceBuild.Leios, ReferenceBuild.Release12_0).foreach(build =>
        assertEquals(answered(g, build), expected, s"${label(g)} $build")
      )
    }
  }
