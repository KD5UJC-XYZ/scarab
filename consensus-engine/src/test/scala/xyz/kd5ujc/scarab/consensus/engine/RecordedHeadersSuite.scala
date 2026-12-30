// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.engine

import java.nio.file.{Files, Path}
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.state.Hash32
import xyz.kd5ujc.scarab.protocol.Era

/** The engine on recorded chains whose headers a real network or the reference made: every header
  * is valid. The states are compared with the ones the node's own block rules give, which tells of
  * a regression and is no evidence of the reference.
  */
class RecordedHeadersSuite extends FunSuite:
  import HeaderKit.right

  private def sameStates(followed: Vector[Selection], steps: Vector[Recorded#Step]): Unit =
    assertEquals(followed.size, steps.size)
    followed.zip(steps).foreach { (selection, step) =>
      assertEquals(
        right(selection.checkpoint(Points.of(selection.tip))),
        step.checkpoint,
        s"${step.header.era} slot ${step.ref.slot}"
      )
    }

  test("the first 20 blocks of Preview, from the origin of a chain that starts in Alonzo") {
    val preview = Recorded(
      "fixtures/preview/genesis",
      "fixtures/preview/alonzo-first-20.hex",
      limit = 432
    )
    val genesisHash = Blake2b.hash256.hash(
      Bytes.fromArray(Files.readAllBytes(Path.of("fixtures/preview/genesis/shelley-genesis.json")))
    )
    val start =
      right(
        Selection.start(
          preview.context,
          Checkpoint.origin(preview.context, right(Hash32.fromBytes(genesisHash)))
        )
      )
    val origin = Recorded.anchor(None, preview.setup.mirrorStart)
    assertEquals(preview.steps.map(_.header.era).distinct, Vector(Era.Alonzo))
    assertEquals(preview.steps.size, 20)
    sameStates(
      Recorded.follow(start, Vector(origin), preview.steps, lag = 0),
      preview.steps
    )
    // the forecast of the origin's ledger alone reaches them all
    sameStates(
      Recorded.follow(start, Vector(origin), preview.steps, lag = 20),
      preview.steps
    )
  }

  private def fromFirstShelley(chain: Recorded, lag: Int): Vector[Selection] =
    val first = chain.shelley.head
    val start = right(Selection.start(chain.context, first.checkpoint))
    Recorded.follow(start, Vector(first.anchor), chain.shelley.tail, lag)

  test("the era-walking capture, from ledgers at the parent and up to three blocks behind") {
    val eras = Recorded("fixtures/eras/genesis", "fixtures/eras/blocks.hex", limit = 5)
    assertEquals(
      eras.shelley.map(_.header.era).distinct,
      Vector(Era.Shelley, Era.Allegra, Era.Mary, Era.Alonzo, Era.Babbage, Era.Conway)
    )
    Vector(0, 3).foreach(lag => sameStates(fromFirstShelley(eras, lag), eras.shelley.tail))
  }

  test("preprod's first Shelley blocks, whose first Shelley epoch the state brings") {
    val preprod =
      Recorded("fixtures/preprod/genesis", "fixtures/preprod/blocks.hex", limit = 2160)
    assert(preprod.context.geometry.byron.derived)
    assertEquals(preprod.shelley.size, 24)
    sameStates(fromFirstShelley(preprod, lag = 0), preprod.shelley.tail)
    val first = preprod.shelley.head
    first.checkpoint match
      case Checkpoint.At(block, era, ChainState.Shelley(state, _)) =>
        assertEquals(
          Selection
            .start(preprod.context, Checkpoint.At(block, era, ChainState.Shelley(state, None)))
            .left
            .toOption,
          Some(StartError.FirstShelleyEpochMissing)
        )
      case other => fail(s"$other")
  }
