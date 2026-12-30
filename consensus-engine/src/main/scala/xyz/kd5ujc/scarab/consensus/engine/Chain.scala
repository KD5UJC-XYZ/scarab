// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.engine

import xyz.kd5ujc.scarab.consensus.{AnchoredFragment, BlockRef, SelectView}
import xyz.kd5ujc.scarab.consensus.state.ProtocolState
import xyz.kd5ujc.scarab.protocol.ChainSync.{Point, UInt64}
import xyz.kd5ujc.scarab.protocol.Era

/** The state after a block, with the rules resolved for the chain's first Shelley epoch: two
  * branches can learn different ones, so it is the block's and not the context's.
  */
private[engine] final case class Standing(era: Era, protocol: ProtocolState, rules: ShelleyRules)

/** A place on a chain: after `block`, or at Origin. */
private[engine] final case class Place(block: Option[BlockRef], standing: Standing)

/** A block of a chain, by its header: what a comparison reads of it and the state after it. */
private[engine] final case class Kept(block: BlockRef, view: SelectView, standing: Standing):
  def place: Place = Place(Some(block), standing)

private[engine] object Kept:
  given AnchoredFragment.HasPoint[Kept] with
    def point(kept: Kept): Point.Block =
      // exact: a decoded header's slot is a `Word64`
      new Point.Block(UInt64.saturating(kept.block.slot), kept.block.hash)

/** A stretch of a chain: `base`, the oldest place kept, and the blocks after it. */
private[engine] final case class Chain(base: Place, blocks: AnchoredFragment[Kept]):
  def tip: Place = blocks.toOldestFirst.lastOption.fold(base)(_.place)

  /** The place at `point`, if the stretch has it. */
  def at(point: Point): Option[Place] =
    blocks
      .offsetOf(point)
      .flatMap(offset =>
        if offset == 0 then Some(base) else blocks.toOldestFirst.lift(offset - 1).map(_.place)
      )

  /** The stretch that ends at `point`. */
  def upTo(point: Point): Option[Chain] = blocks.rollback(point).map(kept => copy(blocks = kept))

  def add(kept: Kept): Chain = copy(blocks = blocks.addBlock(kept))

  /** The newest `limit` blocks, and those before them, which are no longer kept. */
  def newest(limit: Int): (Chain, Vector[BlockRef]) =
    val (gone, _) = blocks.toOldestFirst.splitAt(blocks.length - limit)
    gone.lastOption.fold((this, Vector.empty[BlockRef]))(last =>
      (Chain(last.place, blocks.anchorNewest(limit)), gone.map(_.block))
    )

private[engine] object Chain:
  def from(base: Place): Chain =
    Chain(base, AnchoredFragment.empty(Points.of(base.block)))

private[engine] object Points:
  def of(block: Option[BlockRef]): Point = block.fold(Point.Origin)(_.point)
