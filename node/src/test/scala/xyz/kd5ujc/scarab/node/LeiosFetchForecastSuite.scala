// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.fetch.LeiosVotingHorizon
import xyz.kd5ujc.scarab.consensus.{Anchor, BlockRef}
import xyz.kd5ujc.scarab.consensus.leios.{BytesSize, EbBounds}
import xyz.kd5ujc.scarab.consensus.state.MirrorState
import xyz.kd5ujc.scarab.ledger.Block
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.node.read.ChainRead.given
import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** The closure's bound the Leios build's fetch decision reads from the immutable tip each pass
  * (`forecastMaxEbTxsSize`, `NodeKernel.hs:586-593` at ouroboros-consensus 2416493b), on the
  * reference cluster's chain of `fixtures/dijkstra-devnet`, which forks into Dijkstra at slot 200
  * (provenance in its README).
  */
class LeiosFetchForecastSuite extends FailsOnUncaught:
  private val devnet = Path.of("fixtures", "dijkstra-devnet")
  private val setup = RecordedLeiosSetup
    .fromConfigFile(devnet.resolve("genesis/config.json"))
    .fold(e => fail(e.message), identity)
  private val praos = setup.praos.copy(forks = setup.praos.forks.copy(maxMajorProtVer = 12))
  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.message), identity)

  private val conwayBlocks = Files
    .readAllLines(devnet.resolve("blocks.tsv"))
    .asScala
    .toVector
    .filter(_.nonEmpty)
    .map(_.split('\t'))
    .filter(_(0) == "7")
    .map { r =>
      val raw = hex(r(4))
      (Block.decode(raw, setup.geometry.byron.epochSlots).fold(e => fail(e.message), identity), raw)
    }

  /** The state after the last Conway block, slot 199, and its tip. */
  private lazy val immutable: Anchor[MirrorState] =
    val state = conwayBlocks.foldLeft(setup.mirrorStart) { case (state, (block, raw)) =>
      MirrorSteps
        .block(setup, state, block.header, raw, Some(praos))
        .fold(f => fail(s"block ${block.header.blockNo} refused: ${f.reason}"), identity)
    }
    val last = conwayBlocks.last._1.header
    Anchor(Some(BlockRef(last.slot, last.hash, last.blockNo)), state)

  private def rules(build: ReferenceBuild) =
    given HeaderTimeRead[MirrorState] = HeaderTimeRead.mirror(setup.byronHistory)
    NodeHeaderRules[MirrorState](praos, setup.globals.copy(referenceBuild = build))

  private def forecast(slot: Long, build: ReferenceBuild = ReferenceBuild.Leios) =
    LeiosFetchNode.forecast(rules(build), immutable, Word64.clamped(slot))

  test(
    "a Dijkstra slot has the genesis body and closure limits, and Conway's maxTxSize carried across"
  ) {
    // the reference carries the source ledger's forecast `maxTxSize` through the translation, so
    // the bound on a referenced transaction holds from the first Dijkstra slot (ouroboros-consensus
    // e77b540d `Shelley/ShelleyHFC.hs`, dc3fe614): 16,384 bytes in the genesis, and 1% above it
    // slot 200 is the first of Dijkstra, 202 its first block's
    assertEquals(forecast(200), forecast(202))
    assertEquals(
      forecast(202),
      Right(
        EbBounds(
          BytesSize.wrap(40000L),
          BytesSize.wrap(260000L),
          xyz.kd5ujc.scarab.protocol.LeiosWord.Word64.fromUnsigned(16547L)
        )
      )
    )
  }

  test("a slot still in Conway has a view without the bound, which answers 0") {
    assertEquals(forecast(199), Right(EbBounds.zero))
    assertEquals(forecast(150), Right(EbBounds.zero))
  }

  test("a slot past the forecast's range has no bound yet") {
    forecast(1000000) match
      case Left(LeiosFetchNode.Unforecast.View(Praos2Headers.Unforecast.Horizon)) => ()
      case other => fail(s"expected the horizon, got $other")
  }

  private def forecasts = LeiosFetchNode.forecasts(rules(ReferenceBuild.Leios), immutable, 1000)

  test("a pass forecasts a slot older than the immutable tip as the tip's own") {
    assertEquals(forecasts.ebBounds(Word64.clamped(5)), forecasts.ebBounds(Word64.clamped(199)))
    assertEquals(forecasts.ebBounds(Word64.clamped(202)), forecast(202))
  }

  test("the voting horizon is the certification gap from the current slot, where it has Leios") {
    val view = rules(ReferenceBuild.Leios)
      .leiosView(immutable.state, immutable.block, 202)
      .flatMap(_.toOption.flatten)
      .getOrElse(fail("slot 202 has no Leios view"))
    val gap = xyz.kd5ujc.scarab.consensus.Praos2
      .certificationGap(
        1000,
        view.announcementPeriodMillis.toLong,
        view.votePeriodMillis.toLong,
        view.diffusionPeriodMillis.toLong
      )
      .fold(e => fail(e.toString), identity)
    assertEquals(
      forecasts.votingHorizon(Word64.clamped(202)),
      Some(LeiosVotingHorizon(Word64.clamped(202), Word64.clamped(gap)))
    )
    // a slot in Conway, and one past the forecast's range
    assertEquals(forecasts.votingHorizon(Word64.clamped(199)), None)
    assertEquals(forecasts.votingHorizon(Word64.clamped(1000000)), None)
  }

  test("a build without Praos2 forecasts no Leios view") {
    forecast(202, ReferenceBuild.Release11_2) match
      case Left(LeiosFetchNode.Unforecast.NoPraos2) => ()
      case other                                    => fail(s"expected no Praos2, got $other")
  }
