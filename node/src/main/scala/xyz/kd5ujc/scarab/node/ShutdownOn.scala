// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.syntax.all.*
import fs2.Stream
import io.circe.Json
import io.circe.syntax.*
import xyz.kd5ujc.scarab.consensus.BlockRef
import xyz.kd5ujc.scarab.ledger.state.{BlockNo, SlotNo}

/** Where `--shutdown-on-slot-synced` or `--shutdown-on-block-synced` ends a run (cardano-node
  * 11.1.3, `Cardano/Node/Handlers/Shutdown.hs` 59-63 and 70-92): once the tip of the node's current
  * chain has reached a slot, or a block number. The two flags are one option of the reference's
  * (`parseShutdownOn`, `Parsers.hs` 81), taken once: one given twice, or both, is refused.
  */
enum ShutdownOn:
  case Slot(slot: SlotNo)
  case Block(block: BlockNo)

  /** Whether `tip` has reached this limit, which it never has at the origin; the comparison is the
    * reference's `cur >= lim` (`Shutdown.hs` 171-187).
    */
  def reachedBy(tip: Option[BlockRef]): Boolean = tip.exists(t =>
    this match
      case Slot(slot)   => t.slot >= slot.toBigInt
      case Block(block) => t.blockNo >= block.toBigInt
  )

  /** The reference's `ToJSON ShutdownOn`, the generic encoding of its constructors (`Shutdown.hs`
    * 59-66): `{"tag":"ASlot","contents":n}`.
    */
  def json: Json = this match
    case Slot(slot)   => Json.obj("tag" -> "ASlot".asJson, "contents" -> slot.toBigInt.asJson)
    case Block(block) => Json.obj("tag" -> "ABlock".asJson, "contents" -> block.toBigInt.asJson)

  /** The reason the reference gives as it ends the run, with the `show` of the slot or block number
    * its tip has (`Shutdown.hs` 176-186).
    */
  def reason(tip: BlockRef): String = this match
    case Slot(_)  => show"spawnLimitTerminator: reached target slot SlotNo ${tip.slot}"
    case Block(_) => show"spawnLimitTerminator: reached target block BlockNo ${tip.blockNo}"

object ShutdownOn:
  /** The flags, as the reference names them. */
  val SlotFlag: String = "shutdown-on-slot-synced"
  val BlockFlag: String = "shutdown-on-block-synced"

  /** A flag's integer, within the bounds of a `Word64` as the reference's `bounded` takes it
    * (`Shutdown.hs` 87-92); none outside them.
    */
  def slot(n: BigInt): Option[ShutdownOn] = SlotNo.fromBigInt(n).toOption.map(Slot(_))
  def block(n: BigInt): Option[ShutdownOn] = BlockNo.fromBigInt(n).toOption.map(Block(_))

  /** The first tip of `tips` that reaches `limit`: the reference's watcher of the chain's tip,
    * which acts on each tip it sees (`forkLinkedWatcher`, `Shutdown.hs` 166-187). None if `tips`
    * ends first.
    */
  def reached[F[_]: fs2.Compiler.Target](
      limit: ShutdownOn,
      tips: Stream[F, Option[BlockRef]]
  ): F[Option[BlockRef]] =
    tips.collectFirst { case Some(tip) if limit.reachedBy(Some(tip)) => tip }.compile.last
