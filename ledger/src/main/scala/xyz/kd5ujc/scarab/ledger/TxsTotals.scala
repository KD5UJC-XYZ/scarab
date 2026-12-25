// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import cats.Monoid
import cats.syntax.all.*
import xyz.kd5ujc.scarab.ledger.era.{AlonzoEraTx, Tx, TxLevel}
import xyz.kd5ujc.scarab.ledger.state.{EraTag, Word64}

/** The sizes of some transactions in each dimension of block capacity: how many, their bytes, and
  * the memory and steps their scripts declare (`TxsTotals`, ouroboros-consensus ee9649b0
  * `Ouroboros/Consensus/Block/SupportsLeios.hs:102-122`). Only observed, never part of a state or
  * of a verdict.
  */
final case class TxsTotals(txs: Word64, bytes: Word64, exUnitsMem: Word64, exUnitsSteps: Word64)

object TxsTotals:
  /** Field by field, in `Word64`. */
  given Monoid[TxsTotals] with
    val empty: TxsTotals = TxsTotals(Word64.zero, Word64.zero, Word64.zero, Word64.zero)
    def combine(a: TxsTotals, b: TxsTotals): TxsTotals = TxsTotals(
      Word64.wrappingAdd(a.txs, b.txs),
      Word64.wrappingAdd(a.bytes, b.bytes),
      Word64.wrappingAdd(a.exUnitsMem, b.exUnitsMem),
      Word64.wrappingAdd(a.exUnitsSteps, b.exUnitsSteps)
    )

  /** `txsTotals` (ouroboros-consensus ee9649b0 `ouroboros-consensus-cardano/src/shelley/Ouroboros/
    * Consensus/Shelley/Leios.hs:203-219`): the transactions counted, their `sizeTxF` and their
    * `getTotalExUnits` summed, each natural taken modulo 2^64 as `fromIntegral` takes it.
    */
  def of[E <: EraTag](txs: Vector[Tx[TxLevel.Top, E]])(using t: AlonzoEraTx[E]): TxsTotals =
    given t.bodyOf.Level[TxLevel.Top] = t.bodyOf.top
    txs.foldMap { tx =>
      val units = t.getTotalExUnits[TxLevel.Top](tx)
      TxsTotals(
        Word64.fromUnsigned(1L),
        Word64.fromUnsigned(t.sizeTxF[TxLevel.Top](tx)),
        Word64.fromUnsigned(units.mem.longValue),
        Word64.fromUnsigned(units.steps.longValue)
      )
    }
