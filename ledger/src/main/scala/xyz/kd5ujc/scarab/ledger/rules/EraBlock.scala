// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import cats.syntax.all.*
import xyz.kd5ujc.scarab.ledger.{Block, BlockFailure, Header}
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.protocol.Era

/** A block of a Shelley-based era brought to the ledger state: the checks that need no ledger
  * state, then the hard-fork combinator's tick of the state to the block's slot ([[Hfc]], every
  * era's). The node's `MirrorRules` validates the header against the ticked state (the envelope,
  * TPraos, Praos), and each era's run applies the body to it (`era.rules.ShelleyBlockRun` to
  * `ConwayBlockRun`, and Dijkstra's); the forger and the node-to-client queries tick the same way.
  */
object EraBlock:
  /** What the tick reads beyond the state: the network's constants and era history, when the chain
    * leaves an era, and the blocks of the state's epoch after its voting deadline (kept by
    * consensus beside the ledger state, `shelleyAfterVoting`).
    */
  final case class Context(globals: Globals, transition: Hfc.Transition, afterVoting: Long)

  /** The state at the block's slot: the checks that need no ledger state (the header is the
    * block's, the era the header announces is the block's, the epoch does not precede the
    * ledger's), then the hard-fork combinator's tick ([[Hfc.tick]]). The node validates the header
    * against this state (the envelope, the leader check) before its era's run applies the body to
    * it.
    */
  def ticked(ctx: Context)(
      from: EraNes,
      header: Header.Shelley,
      block: Block.Shelley
  ): Either[BlockFailure, EraNes] =
    tickedTo(ctx)(from, header, block.era, block.header.hash)

  /** [[ticked]] for a block of `era` whose header's hash is `hash`: a Dijkstra block read into the
    * era's types holds no flat block.
    */
  def tickedTo(ctx: Context)(
      from: EraNes,
      header: Header.Shelley,
      era: Era,
      hash: xyz.kd5ujc.scarab.codec.Bytes
  ): Either[BlockFailure, EraNes] =
    val globals = ctx.globals
    val epoch = globals.epochOf(header.slot)
    for
      _ <- Either.cond(era == header.era, (), BlockFailure.EraAnnounced(era, header.era))
      _ <- Either.cond(hash == header.hash, (), BlockFailure.HeaderDiffers)
      _ <- Either.cond(epoch >= from.epoch.toBigInt, (), BlockFailure.EpochPrecedesLedger(epoch))
      slot <- SlotNo.fromBigInt(header.slot).leftMap(e => BlockFailure.Tick(TickFailure.Input(e)))
      ticked <- Hfc
        .tick(globals, ctx.transition)(from, ctx.afterVoting, slot)
        .leftMap(BlockFailure.Tick(_))
    yield ticked
