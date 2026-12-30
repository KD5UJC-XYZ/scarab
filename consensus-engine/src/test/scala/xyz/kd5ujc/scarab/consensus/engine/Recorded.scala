// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.engine

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.BlockRef
import xyz.kd5ujc.scarab.consensus.state.{EraLedgerState, MirrorState, Word32}
import xyz.kd5ujc.scarab.ledger.{Block, Header}
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.node.{MirrorSteps, NodeSetup}
import xyz.kd5ujc.scarab.node.read.ChainRead.given
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild}

/** A recorded chain from its genesis files, with the state the node's block rules give after each
  * block: the ledgers its headers are judged from.
  */
final class Recorded(genesis: String, file: String, limit: Int):
  import HeaderKit.right

  val setup: NodeSetup = right(
    NodeSetup.fromDirectory(ReferenceBuild.Release11_1)(Path.of(genesis))
  )

  val context: ConsensusContext = right(
    ConsensusContext.of(
      setup.globals,
      setup.geometry,
      setup.praos.forks,
      limit,
      setup.praos.checkpoints
    )
  )

  /** A block of the chain, and the state after it. */
  final case class Step(header: Header, state: MirrorState):
    val ref: BlockRef = BlockRef(header.slot, header.hash, header.blockNo, header.isBoundary)

    /** The checkpoint after the block, of the state the node's rules give. */
    def checkpoint: Checkpoint = Checkpoint.At(
      ref,
      header.era,
      ChainState.Shelley(
        state.protocol.dep,
        Option
          .when(context.geometry.byron.derived)(state.consensus.byron.firstShelleyEpoch)
          .flatten
          .map(epoch => right(xyz.kd5ujc.scarab.ledger.state.EpochNo.fromBigInt(epoch)))
      )
    )

    def encoded: EncodedHeader = header match
      case h: Header.Shelley => EncodedHeader(h.era, h.raw)
      case other             => munit.Assertions.fail(s"a ${other.era} header")

    def anchor: LedgerAnchor = Recorded.anchor(Some(ref), state)

  val steps: Vector[Step] =
    Files
      .readAllLines(Path.of(file))
      .asScala
      .toVector
      .filter(_.nonEmpty)
      .foldLeft((setup.mirrorStart, Vector.empty[Step])) { case ((before, done), line) =>
        val raw = right(Bytes.fromHex(line))
        val header = right(Block.decode(raw, setup.geometry.byron.epochSlots)).header
        val after = right(MirrorSteps.block(setup, before, header, raw))
        (after, done :+ Step(header, after))
      }
      ._2

  /** The blocks of the Shelley-based eras. */
  val shelley: Vector[Step] = steps.dropWhile(_.header.era == Era.Byron)

object Recorded:
  def anchor(tip: Option[BlockRef], state: MirrorState): LedgerAnchor =
    state.ext.ledgerState.state match
      case in: EraLedgerState.InShelleyEra[e] =>
        LedgerAnchor.ofState(
          tip,
          in.era,
          in.state.nes,
          Word32.fromUnsigned(state.afterVoting.toInt)
        )
      case EraLedgerState.ByronCurrent(_) => munit.Assertions.fail("a Byron ledger")

  /** `selection` after each of `steps`, whose headers must be valid: each judged from the ledger of
    * the block `lag` before its parent, or of the oldest one there is.
    */
  def follow(
      from: Selection,
      anchors: Vector[LedgerAnchor],
      steps: Vector[Recorded#Step],
      lag: Int
  ): Vector[Selection] =
    steps
      .foldLeft((anchors, Vector(from))) { case ((known, done), step) =>
        val ours = done.last
        val anchor = known.takeRight(lag + 1).head
        val next = HeaderKit.valid(
          HeaderKit.right(ours.forkAt(Points.of(ours.tip))).extend(anchor, step.encoded)
        )
        (known :+ step.anchor, done :+ HeaderKit.right(ours.adopt(next)).selection)
      }
      ._2
      .tail
