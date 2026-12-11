// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.log

import io.circe.Json
import io.circe.syntax.*
import scala.concurrent.duration.FiniteDuration
import xyz.kd5ujc.scarab.consensus.BlockRef
import xyz.kd5ujc.scarab.node.LedgerMetrics

/** The reference's lines of the ledger's state and of its snapshots, as its `forMachine` writes
  * them.
  */
private[log] object LedgerLines:
  /** `LedgerMetrics` (cardano-node 11.1.3 `Tracers/LedgerMetrics.hs`). */
  def metrics(m: LedgerMetrics): Line =
    EventKind.LedgerMetrics.line(
      "slot" -> m.slot.asJson,
      "utxoSize" -> m.utxoSize.asJson,
      "delegMapSize" -> m.delegMapSize.asJson,
      "chainDensity" -> m.chainDensity.asJson
    )

  /** `TookSnapshot` (cardano-node 11.1.3 `Tracers/ChainDB.hs` 1862-1867) of the state at `at`: that
    * writing it begins, or that it took `duration`. The point is the `show` of a `RealPoint`.
    */
  def snapshot(at: BlockRef, duration: Option[FiniteDuration]): Line =
    EventKind.TookSnapshot.line(
      "snapshot" -> Json.obj("kind" -> "snapshot".asJson),
      "tip" -> s"RealPoint (SlotNo ${at.slot}) ${at.hash.hex}".asJson,
      "enclosedTime" -> Json.obj(
        "edge" -> duration.fold("Starting".asJson)(DiffusionLines.seconds(_).asJson)
      )
    )
