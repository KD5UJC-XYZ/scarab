// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import cats.data.NonEmptyList
import xyz.kd5ujc.scarab.ledger.era.{EraTx, PParams, ShelleyGovStateRecord, Sized, TxLevel}
import xyz.kd5ujc.scarab.ledger.era.TxOut as EraTxOut
import xyz.kd5ujc.scarab.ledger.era.babbage.BabbageTestKit
import xyz.kd5ujc.scarab.ledger.era.conway.{ConwayPParams, ConwayTestKit}
import xyz.kd5ujc.scarab.ledger.era.rules.{BabbageUtxo, BabbageUtxoPredFailure}
import xyz.kd5ujc.scarab.ledger.rules.Test
import xyz.kd5ujc.scarab.ledger.state.{Babbage, Coin, Conway, EraTag}

/** The Babbage and Conway minimum ada of an output is `(160 + size) * coinsPerUTxOByte` over the
  * `Sized` length of the output as its era's decoder read it (Babbage's
  * `validateOutputTooSmallUTxO`, `Babbage/Rules/Utxo.hs`; `decodeSized`, `Decoding/Sized.hs`;
  * `babbageMinUTxOValue`, `Babbage/TxOut.hs`; cardano-ledger f649f975). The map and the array form
  * of an output count as they arrived.
  */
class MinUtxoSizeSuite extends FunSuite:
  private val hash = "11" * 28
  // enterprise address, key payment, testnet (header 0x60): 29 bytes, `581d` + 29 bytes as a string
  private val address = s"581d60$hash"

  /** The coin as an unsigned 32-bit integer: 5 bytes whatever the value. */
  private def coin(n: Long): String = f"1a$n%08x"

  /** `{0: address, 1: coin}`: 1 + 1 + 31 + 1 + 5 = 39 bytes. */
  private def mapForm(n: Long): Bytes = bytes(s"a200${address}01${coin(n)}")

  /** `[address, coin]`: 1 + 31 + 5 = 37 bytes. */
  private def arrayForm(n: Long): Bytes = bytes(s"82${address}${coin(n)}")

  private def bytes(hex: String): Bytes = Bytes.fromHex(hex).fold(e => fail(e.toString), identity)

  private def decode(raw: Bytes): TxOut =
    TxOut.fromBytes(raw).fold(e => fail(e.toString), identity)

  private val perByte = TestLedger.params(7).coinsPerUTxOByte

  /** A body of one input and the output `out`, as its era's decoder reads it: the outputs sized as
    * they arrived (`decodeSized`).
    */
  private def body(out: TxOut) = BabbageTestKit.flatBody(Vector(TestLedger.txIn(1)), Vector(out), 0)

  /** Babbage's `validateOutputTooSmallUTxO` on the output as its era's decoder sized it, held to
    * `minimum`: none for no failure, or the one failure of that output with that least lovelace.
    */
  private def holds[E <: EraTag](
      what: String,
      sized: Vector[Sized[EraTxOut[E]]],
      pp: PParams[E],
      minimum: Option[BigInt]
  )(using
      xyz.kd5ujc.scarab.ledger.era.EraTxOut[E],
      xyz.kd5ujc.scarab.ledger.era.BabbageEraPParams[E],
      xyz.kd5ujc.scarab.ledger.era.Value[E] =:= xyz.kd5ujc.scarab.ledger.era.MultiAssetValue
  ): Unit =
    val read = sized.headOption.getOrElse(fail(s"$what: no output")).value
    assertEquals(
      Test
        .failures(BabbageUtxo.validateOutputTooSmallUTxO[E](pp, sized))
        .map(_.toNonEmptyList.toList),
      minimum.map(m =>
        List(BabbageUtxoPredFailure.BabbageOutputTooSmallUTxO[E](NonEmptyList.one(read -> Coin(m))))
      ),
      what
    )

  /** [[holds]] in the era of `major`: Babbage's at 7, Conway's (Babbage's predicate) at 9. */
  private def checked(major: Int, out: TxOut, minimum: Option[BigInt]): Unit =
    val what = s"protocol $major"
    if major >= 9 then
      val t = EraTx.conway
      val tx = ConwayTestKit
        .read(
          Block.Transaction(
            ConwayTestKit.body(body(out)),
            Bytes(Vector(0xa0.toByte)),
            None,
            isValid = true
          )
        )
        .typed
      val pp = PParams[Conway](
        ConwayPParams.fromStored(TestLedger.params(major)).fold(e => fail(s"$e"), identity)
      )
      holds[Conway](
        what,
        t.bodyOf.sizedOutputs[TxLevel.Top](t.body[TxLevel.Top](tx)(using t.bodyOf.top))(using
          t.bodyOf.top
        ),
        pp,
        minimum
      )
    else
      val t = EraTx.babbage
      val tx = BabbageTestKit.encode(body(out)).tx
      val pp = summon[ShelleyGovStateRecord[Babbage]]
        .pparams(TestLedger.params(major))
        .fold(e => fail(s"$e"), identity)
      holds[Babbage](
        what,
        t.bodyOf.sizedOutputs[TxLevel.Top](t.body[TxLevel.Top](tx)(using t.bodyOf.top))(using
          t.bodyOf.top
        ),
        pp,
        minimum
      )

  List(7, 9).foreach { major =>
    test(s"map form: the minimum is over the original 39 bytes (protocol $major)") {
      val minimum = (160 + 39) * perByte
      assertEquals(decode(mapForm(0)).ledgerSize, 39)
      checked(major, decode(mapForm(minimum.toLong)), None)
      checked(major, decode(mapForm(minimum.toLong - 1)), Some(minimum))
    }

    test(s"map form: two bytes of the old normalisation are not subtracted (protocol $major)") {
      // the minimum of a 37 byte output was enough while the map form lost two bytes
      val old = (160 + 37) * perByte
      checked(major, decode(mapForm(old.toLong)), Some(199 * perByte))
    }

    test(s"array form: the minimum is over the original 37 bytes (protocol $major)") {
      val minimum = (160 + 37) * perByte
      assertEquals(decode(arrayForm(0)).ledgerSize, 37)
      checked(major, decode(arrayForm(minimum.toLong)), None)
      checked(major, decode(arrayForm(minimum.toLong - 1)), Some(minimum))
    }
  }
