// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.byron

import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.TxIn

import ByronCbor.{bytes, concat, uint}

/** Byron values as the reference encodes them at `byronProtVer`, whatever bytes they were read
  * from: the `EncCBOR` instances of cardano-ledger f649f975, whose lists are of indefinite length
  * and whose maps are definite below version 2.
  */
private[byron] object ByronCanonical:
  /** An output at its address encoded again. [[output]] alone makes one. */
  opaque type Output <: ByronOut = ByronOut

  def output(destination: ByronAddress, value: BigInt): Output =
    ByronOut(destination.canonical, value)

  /** `Tx` (`UTxO/Tx.hs:102-108`, cardano-ledger f649f975). */
  def transaction(
      inputs: Vector[TxIn],
      outputs: Vector[Output],
      attributes: Vector[(BigInt, Bytes)]
  ): Bytes =
    array(
      list(inputs.map(input)),
      list(outputs.map(txOut)),
      ByronAddress.canonicalAttributes(attributes)
    )

  /** `TxIn` (`UTxO/Tx.hs:164-169`, cardano-ledger f649f975): `[0, #6.24(bytes .cbor [id, index])]`.
    */
  private def input(in: TxIn): Bytes =
    array(uint(0), ByronCbor.of(0xd8, 0x18) ++ bytes(array(bytes(in.id), uint(in.index))))

  /** `TxOut` (`UTxO/Tx.hs:204-206`, cardano-ledger f649f975). */
  private def txOut(out: Output): Bytes = array(out.address, uint(out.value))

  private def array(items: Bytes*): Bytes = concat(ByronCbor.arrayHead(items.size) +: items*)

  /** A list below version 2, of indefinite length. */
  private def list(items: Vector[Bytes]): Bytes =
    concat((ByronCbor.of(0x9f) +: items) :+ ByronCbor.of(0xff)*)
