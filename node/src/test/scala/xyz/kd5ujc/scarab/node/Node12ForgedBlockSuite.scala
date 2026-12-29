// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.testkit.TestControl
import xyz.kd5ujc.scarab.consensus.{Anchor, VolatileChain}
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.node.ForgedRetention.{adopted, lost, node}
import xyz.kd5ujc.scarab.node.forge.{BlockBuilder, OversizedOutput}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** What the node keeps of a block it forged under the 12.0 build that only this build reads
  * ([[OversizedOutput]]): the reference adds the block it forged to its ChainDB and reads nothing
  * back (`NodeKernel/Forge.hs:449-454`, ouroboros-consensus ea09ca5b), so the block is kept,
  * adopted at once or taken up by a later selection.
  */
class Node12ForgedBlockSuite extends FailsOnUncaught:
  private val build = ReferenceBuild.Release12_0
  private val empty = BlockBuilder.Assembly.minimalDijkstra
  private val anchor = OversizedOutput.block(0, 5000, None, empty)
  private val forged = OversizedOutput.block(1, 5020, Some(anchor.header.hash))
  private val rival = OversizedOutput.block(1, 5005, Some(anchor.header.hash), empty)
  private val child = OversizedOutput.block(2, 5040, Some(forged.header.hash), empty)

  private def started = Some(
    VolatileChain(3, Anchor(Some(ForgedRetention.ref(anchor.header)), BigInt(0)), Vector.empty)
  )

  private def peers(made: OversizedOutput.Made): Vector[BlockPool.Delivered] = Vector(
    BlockPool.Delivered
      .checked(made.header, made.raw, BlockPool.Matched.unrevealed, build)
      .fold(e => fail(e.message), identity)
  )

  test("a forged block past the compact bound is adopted, and kept") {
    TestControl.executeEmbed(node(None, initial = started, build = build) { n =>
      for
        submission <- n.offer(forged.header, forged.raw)
        after <- n.follower.committedChain.get
        stored <- n.stored.get
        fatals <- n.fatals.get
      yield
        assertEquals(submission, adopted(forged.header))
        assertEquals(after.tip, forged.header.point)
        assertEquals(stored, Vector(forged.header.hash), "written to the received log")
        assertEquals(fatals, Vector.empty)
    })
  }

  test("a forged block past the compact bound that lost to the tip is taken up later") {
    TestControl.executeEmbed(node(None, initial = started, build = build) { n =>
      for
        _ <- n.deliver(peers(rival))
        submission <- n.offer(forged.header, forged.raw)
        before <- n.follower.committedChain.get
        _ <- n.deliver(peers(child))
        after <- n.tipAt(child.header.point) <* n.settled
        prepared <- n.prepared.get
        fatals <- n.fatals.get
      yield
        assertEquals(before.tip, rival.header.point)
        assertEquals(
          submission,
          lost(Follower.AdoptionLoss.SelectionPrefersTip(rival.header.point))
        )
        assertEquals(after.blocks.map(_._1.hash), Vector(forged.header.hash, child.header.hash))
        assert(!prepared.contains(forged.header.hash), "it was not delivered")
        assertEquals(fatals, Vector.empty)
    })
  }

  // the Leios build's readers keep the bound: under it the block is not its header's
  test("the Leios build does not keep the same block") {
    TestControl.executeEmbed(
      node(None, initial = started, build = ReferenceBuild.Leios)(
        _.offer(forged.header, forged.raw)
      )
        .map(_.retention match
          case Follower.Retention.Unmatched(_) => ()
          case other                           => fail(s"kept: $other"))
    )
  }
