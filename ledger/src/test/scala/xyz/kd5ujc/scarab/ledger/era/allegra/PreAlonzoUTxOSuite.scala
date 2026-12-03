// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.allegra

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.era.{
  EraPParams,
  EraTxBody,
  EraUTxO,
  MultiAssetValue,
  ScriptsProvided,
  ShelleyScriptsNeeded,
  TxLevel,
  UTxO
}
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTestKit.Cb.*
import xyz.kd5ujc.scarab.ledger.era.mary.MaryTx
import xyz.kd5ujc.scarab.ledger.era.shelley.ShelleyTx
import xyz.kd5ujc.scarab.ledger.state.{Allegra, Coin, Mary, Shelley}
import xyz.kd5ujc.scarab.protocol.StateLayout

/** Shelley's, Allegra's and Mary's UTxO class (`instance EraUTxO`, `Shelley/UTxO.hs:164-179`,
  * `Allegra/UTxO.hs:23-38`, `Mary/UTxO.hs:39-54`, cardano-ledger f649f975) on crafted transactions:
  * what a body consumes (`getConsumedCoin`, Mary's with the assets it mints) and produces
  * (`shelleyProducedValue`, Mary's with the assets it burns), and the scripts it needs
  * (`getShelleyScriptsNeeded`: the scripts locking the spent outputs; Mary's with the policies it
  * mints), and those its witnesses provide.
  */
class PreAlonzoUTxOSuite extends FunSuite:
  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.toString), identity)

  private def filled(n: Int, b: Int): Bytes = Bytes(Vector.fill(n)(b.toByte))

  private val script: Bytes = filled(28, 0x33)
  private val policy: Bytes = filled(28, 0x77)

  /** One input, one output of 2,000,000 to `address`, a fee of 200,000 and a time to live (Shelley)
    * or an end of validity (Allegra, Mary) of slot 1,000.
    */
  private def fields(address: String): String =
    "0081825820111111111111111111111111111111111111111111111111111111111111111100018182581d" +
      address + "1a001e8480021a00030d40031903e8"

  private val toKey = "61" + "22" * 28
  private val toScript = "71" + "33" * 28

  private def shelley(address: String): ShelleyTx =
    ShelleyTx
      .fromEnvelope(arr(hex("a4" + fields(address)), map(), `null`), StateLayout.Node11_1)
      .fold(e => fail(e.toString), identity)

  private def allegra(address: String): AllegraTx =
    AllegraTx
      .fromEnvelope(
        arr(hex("a5" + fields(address) + "081864"), map(), `null`),
        StateLayout.Node11_1
      )
      .fold(e => fail(e.toString), identity)

  /** Mary's: 5 of one asset minted and 3 of another burned. */
  private def mary(address: String): MaryTx =
    MaryTx
      .fromEnvelope(
        arr(
          hex("a6" + fields(address) + "081864") ++ uint(9) ++ map(
            bytes(policy) -> map(bytes(hex("41")) -> uint(5), bytes(hex("42")) -> int(-3))
          ),
          map(),
          `null`
        ),
        StateLayout.Node11_1
      )
      .fold(e => fail(e.toString), identity)

  test("Shelley and Allegra: consumed and produced lovelace, the scripts the spent outputs need") {
    def check(what: String)(run: => (Coin, Coin, Set[Bytes], Set[Bytes], Set[Bytes])): Unit =
      val (consumed, produced, needed, neededNone, provided) = run
      assertEquals(consumed, Coin(2000000), what)
      assertEquals(produced, Coin(2200000), what)
      assertEquals(needed, Set(script), what)
      assertEquals(neededNone, Set.empty[Bytes], what)
      assertEquals(provided, Set.empty[Bytes], what)

    check("Shelley") {
      val u = EraUTxO.shelley
      val b = EraTxBody.shelley
      given b.Level[TxLevel.Top] = b.top
      val locked = shelley(toScript)
      val spend = shelley(toKey)
      val in = b.inputs[TxLevel.Top](spend.body).head
      val utxo = UTxO[Shelley](Map(in -> b.outputs[TxLevel.Top](locked.body).head))
      val pp = EraPParams.shelley.emptyPParams
      (
        Coin(u.getConsumedValue[TxLevel.Top](pp, _ => None, utxo, spend.body).lovelace),
        Coin(u.getProducedValue(pp, _ => false, spend.body).lovelace),
        u.getScriptsHashesNeeded(u.getScriptsNeeded[TxLevel.Top](utxo, spend.body)),
        u.getScriptsNeeded[TxLevel.Top](UTxO[Shelley](Map.empty), spend.body).scriptHashes,
        u.getScriptsProvided[TxLevel.Top](utxo, spend).unScriptsProvided.keySet
      )
    }
    check("Allegra") {
      val u = EraUTxO.allegra
      val b = EraTxBody.allegra
      given b.Level[TxLevel.Top] = b.top
      val locked = allegra(toScript)
      val spend = allegra(toKey)
      val in = b.inputs[TxLevel.Top](spend.body).head
      val utxo = UTxO[Allegra](Map(in -> b.outputs[TxLevel.Top](locked.body).head))
      val pp = EraPParams.allegra.emptyPParams
      (
        Coin(u.getConsumedValue[TxLevel.Top](pp, _ => None, utxo, spend.body).lovelace),
        Coin(u.getProducedValue(pp, _ => false, spend.body).lovelace),
        u.getScriptsHashesNeeded(u.getScriptsNeeded[TxLevel.Top](utxo, spend.body)),
        u.getScriptsNeeded[TxLevel.Top](UTxO[Allegra](Map.empty), spend.body).scriptHashes,
        u.getScriptsProvided[TxLevel.Top](utxo, spend).unScriptsProvided.keySet
      )
    }
  }

  /** `getConsumedCoin` sums the spent outputs' lovelace in a `Word64` that wraps (`sumCoinUTxO`,
    * `State/UTxO.hs:194-212`, cardano-ledger f649f975): two outputs of `2^64 - 1` and 1 consume 0.
    */
  test("Shelley and Allegra: the spent outputs' lovelace wraps in a Word64, as sumCoinUTxO") {
    val max = "1bffffffffffffffff"
    def body(prefix: String, extra: String): Bytes =
      hex(
        prefix + "0082825820" + "11" * 32 + "00825820" + "11" * 32 + "01" + "0182825839" + "00" +
          "22" * 56 + max + "825839" + "00" + "22" * 56 + "01" + "021a00030d40031903e8" + extra
      )
    val sb = EraTxBody.shelley
    val shelleyTx = ShelleyTx
      .fromEnvelope(arr(body("a4", ""), map(), `null`), StateLayout.Node11_1)
      .fold(e => fail(e.toString), identity)
    val sOuts = sb.outputs[TxLevel.Top](shelleyTx.body)(using sb.top)
    val sIns = sb.inputs[TxLevel.Top](shelleyTx.body)(using sb.top).toVector.sorted
    val sUtxo = UTxO[Shelley](sIns.zip(sOuts).toMap)
    assertEquals(
      EraUTxO.shelley
        .getConsumedValue[TxLevel.Top](
          EraPParams.shelley.emptyPParams,
          _ => None,
          sUtxo,
          shelleyTx.body
        )(using sb.top)
        .lovelace,
      BigInt(0)
    )
    val ab = EraTxBody.allegra
    val allegraTx = AllegraTx
      .fromEnvelope(arr(body("a5", "081864"), map(), `null`), StateLayout.Node11_1)
      .fold(e => fail(e.toString), identity)
    val aOuts = ab.outputs[TxLevel.Top](allegraTx.body)(using ab.top)
    val aIns = ab.inputs[TxLevel.Top](allegraTx.body)(using ab.top).toVector.sorted
    val aUtxo = UTxO[Allegra](aIns.zip(aOuts).toMap)
    assertEquals(
      EraUTxO.allegra
        .getConsumedValue[TxLevel.Top](
          EraPParams.allegra.emptyPParams,
          _ => None,
          aUtxo,
          allegraTx.body
        )(using ab.top)
        .lovelace,
      BigInt(0)
    )
  }

  test("Mary: the minted assets consumed, the burned produced, the minted policies needed") {
    val u = EraUTxO.mary
    val b = EraTxBody.mary
    given b.Level[TxLevel.Top] = b.top
    val locked = mary(toScript)
    val spend = mary(toKey)
    val in = b.inputs[TxLevel.Top](spend.body).head
    val utxo = UTxO[Mary](Map(in -> b.outputs[TxLevel.Top](locked.body).head))
    val pp = EraPParams.mary.emptyPParams
    val consumed: MultiAssetValue = u.getConsumedValue[TxLevel.Top](pp, _ => None, utxo, spend.body)
    val produced: MultiAssetValue = u.getProducedValue(pp, _ => false, spend.body)
    // 5 of one asset minted is consumed, 3 of the other burned is produced
    assertEquals(consumed.lovelace, BigInt(2000000))
    assertEquals(produced.lovelace, BigInt(2200000))
    assertEquals(consumed.assets, Map(policy -> Map(hex("41") -> BigInt(5))))
    assertEquals(produced.assets, Map(policy -> Map(hex("42") -> BigInt(3))))
    assertEquals(
      u.getScriptsHashesNeeded(u.getScriptsNeeded[TxLevel.Top](utxo, spend.body)),
      Set(script, policy)
    )
    assertEquals(
      u.getScriptsNeeded[TxLevel.Top](UTxO[Mary](Map.empty), spend.body),
      ShelleyScriptsNeeded[Mary](Set(policy))
    )
    assertEquals(
      u.getScriptsProvided[TxLevel.Top](utxo, spend),
      ScriptsProvided[Mary](Map.empty)
    )
  }

  test("only the three eras' bodies take Shelley's form of the scripts needed") {
    assertEquals(
      compileErrors(
        "summon[EraUTxO[Mary]].getScriptsHashesNeeded(ShelleyScriptsNeeded[Mary](Set.empty))"
      ),
      ""
    )
    assert(
      compileErrors(
        "summon[EraUTxO[xyz.kd5ujc.scarab.ledger.state.Alonzo]].getScriptsHashesNeeded(ShelleyScriptsNeeded[xyz.kd5ujc.scarab.ledger.state.Alonzo](Set.empty))"
      ).nonEmpty
    )
  }
