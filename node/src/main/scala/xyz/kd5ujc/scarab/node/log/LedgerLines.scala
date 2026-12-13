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
      "chainDensity" -> exact(m.chainDensity)
    )

  /** A `Double` as the reference writes it in `LedgerMetrics`: the exact value of the binary
    * fraction (`toRational`, then `fromRational`, to a `Scientific`, cardano-node 938cba99
    * `Tracers/LedgerMetrics.hs` 135-142) in aeson's form of a number: an integer as one, else the
    * digits with a point where the decimal exponent is from 0 to 7 and in exponent notation outside
    * it (`Data.Aeson.Encoding.Builder.scientific`, `formatScientificBuilder Generic`). So 2/13 is
    * `0.153846153846153854694...` and 4/119 `3.361344537815125904...e-2`, as a cardano-node 11.1.3
    * pool wrote them. A value that is not finite, which the density never is, is `null`.
    */
  private[log] def exact(d: Double): Json =
    if !d.isFinite then Json.Null
    else
      val value = new java.math.BigDecimal(d).stripTrailingZeros
      val sign = if value.signum < 0 then "-" else ""
      val digits = value.unscaledValue.abs.toString
      val text =
        if value.signum == 0 then "0"
        else if value.scale <= 0 then sign + value.toBigIntegerExact.abs.toString
        else
          // the value is 0.digits times 10 to the power of `exponent`
          val exponent = digits.length - value.scale
          if exponent < 0 || exponent > 7 then
            s"$sign${digits.head}.${if digits.length == 1 then "0" else digits.tail}e${exponent - 1}"
          else if exponent == 0 then s"${sign}0.$digits"
          else s"$sign${digits.take(exponent)}.${digits.drop(exponent)}"
      Json.fromJsonNumber(io.circe.JsonNumber.fromDecimalStringUnsafe(text))

  /** `TookSnapshot` (cardano-node 11.1.3 `Tracers/ChainDB.hs` 1862-1867) of the state at `at`: that
    * writing it begins, or that it took `duration`. The tip is a point, `<hash>@<slot>`, the draft
    * observability specification's form (its S2), where the reference writes the `show` of a
    * `RealPoint` (#1742).
    */
  def snapshot(at: BlockRef, duration: Option[FiniteDuration]): Line =
    EventKind.TookSnapshot.line(
      "snapshot" -> Json.obj("kind" -> "snapshot".asJson),
      "tip" -> s"${at.hash.hex}@${at.slot}".asJson,
      "enclosedTime" -> Json.obj(
        "edge" -> duration.fold("Starting".asJson)(DiffusionLines.seconds(_).asJson)
      )
    )
