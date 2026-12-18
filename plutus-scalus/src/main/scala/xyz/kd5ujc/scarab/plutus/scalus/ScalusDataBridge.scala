// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.plutus.scalus

import scalus.cardano.onchain.plutus.prelude.List as PList
import scalus.uplc.builtin.{ByteString, Data}
import xyz.kd5ujc.scarab.codec.{Bytes, TreeFold}
import xyz.kd5ujc.scarab.plutus.PlutusData

/** Stack-safe conversion between Scarab's [[PlutusData]] and Scalus's `Data` (STK-1 / STK-2). */
object ScalusDataBridge:
  def toScalus(root: PlutusData): Data =
    import TreeFold.Step
    TreeFold.fold[PlutusData, Data](root) {
      case PlutusData.Constr(tag, fields) =>
        Step.Branch(fields, ds => Right(Data.Constr(tag, PList.from(ds))))
      case PlutusData.Map(entries) =>
        Step.Branch(
          TreeFold.flatten(entries),
          ds => Right(Data.Map(PList.from(TreeFold.pairs(ds))))
        )
      case PlutusData.List(items) =>
        Step.Branch(items, ds => Right(Data.List(PList.from(ds))))
      case PlutusData.I(v) =>
        Step.Leaf(Data.I(v))
      case PlutusData.B(b) =>
        Step.Leaf(Data.B(ByteString.fromArray(b.toArray)))
    }

  def fromScalus(root: Data): PlutusData =
    import TreeFold.Step
    TreeFold.fold[Data, PlutusData](root) {
      case Data.Constr(tag, fields) =>
        Step.Branch(fields.toScalaList.toVector, ds => Right(PlutusData.Constr(tag, ds)))
      case Data.Map(entries) =>
        val pairs = entries.toScalaList.toVector
        Step.Branch(
          TreeFold.flatten(pairs),
          ds => Right(PlutusData.Map(TreeFold.pairs(ds)))
        )
      case Data.List(items) =>
        Step.Branch(items.toScalaList.toVector, ds => Right(PlutusData.List(ds)))
      case Data.I(v) =>
        Step.Leaf(PlutusData.I(v))
      case Data.B(b) =>
        Step.Leaf(PlutusData.B(Bytes.fromArray(b.bytes)))
    }
