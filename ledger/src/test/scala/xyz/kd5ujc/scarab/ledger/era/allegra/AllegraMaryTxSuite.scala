// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.allegra

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.{BootstrapWitness, testByteStrings}
import xyz.kd5ujc.scarab.ledger.era.{EraTx, EraTxBody, EraTxWits, TxLevel, ValidityInterval}
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTestKit.Cb.*
import xyz.kd5ujc.scarab.ledger.era.mary.{MaryTimelock, MaryTx}
import xyz.kd5ujc.scarab.ledger.state.{Allegra, Mary}
import xyz.kd5ujc.scarab.protocol.StateLayout

/** Allegra's and Mary's transactions through their classes: the validity interval of the body, what
  * Mary's body mints, and the evaluation of a time-lock script for the transaction's key witnesses
  * and validity interval (`validateTimelock`,
  * `eras/allegra/impl/src/Cardano/Ledger/Allegra/Tx.hs:104-110`, cardano-ledger f649f975), which
  * reads the address witnesses (`addrTxWitsL`) and not the bootstrap witnesses.
  */
class AllegraMaryTxSuite extends FunSuite:
  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.toString), identity)

  /** A body of one input, one output, a fee of 200,000, valid from slot 100 (key 8) and before slot
    * 1,000 (key 3), and at Mary one asset minted.
    */
  private val shared: String =
    "0081825820111111111111111111111111111111111111111111111111111111111111111100018182581d6122" +
      "2222222222222222222222222222222222222222222222222222221a001e8480021a00030d40031903e8081864"
  private val policy: Bytes = filled(28, 0x77)
  private val allegraBody: Bytes = hex("a5" + shared)
  private val maryBody: Bytes = hex("a6" + shared) ++ uint(9) ++ map(
    bytes(policy) -> map(bytes(hex("41")) -> uint(5))
  )

  private def filled(n: Int, b: Int): Bytes = Bytes(Vector.fill(n)(b.toByte))

  private val vkey: Bytes = filled(32, 0x31)
  private val keyHash: Bytes = Blake2b.hash224.hash(vkey)
  private val bootstrap: BootstrapWitness =
    BootstrapWitness(vkey, filled(64, 0x44), filled(32, 0x55), Bytes(Vector(0xa0.toByte)))

  private def vkeyWitness: Bytes = arr(bytes(vkey), bytes(filled(64, 0x22)))
  private def bootstrapWitness: Bytes =
    arr(
      bytes(bootstrap.vkey),
      bytes(bootstrap.signature),
      bytes(bootstrap.chainCode),
      bytes(bootstrap.attributes)
    )

  private def allegraTx(wits: Bytes): AllegraTx =
    AllegraTx
      .fromEnvelope(arr(allegraBody, wits, `null`), StateLayout.Node11_1)
      .fold(e => fail(e.toString), identity)

  private def maryTx(wits: Bytes): MaryTx =
    MaryTx
      .fromEnvelope(arr(maryBody, wits, `null`), StateLayout.Node11_1)
      .fold(e => fail(e.toString), identity)

  private def allegraScript(raw: Bytes): AllegraTimelock =
    Cbor
      .decode(raw)
      .left
      .map(_.toString)
      .flatMap(n => AllegraTimelock.decode(n).left.map(_.toString))
      .fold(e => fail(e), identity)

  private def maryScript(raw: Bytes): MaryTimelock =
    Cbor
      .decode(raw)
      .left
      .map(_.toString)
      .flatMap(n => MaryTimelock.decode(n).left.map(_.toString))
      .fold(e => fail(e), identity)

  private def allegraHolds(t: AllegraTx, script: Bytes): Boolean =
    EraTx.allegra.validateNativeScript[TxLevel.Top](t, allegraScript(script))(using
      EraTx.allegra.bodyOf.top
    )

  private def maryHolds(t: MaryTx, script: Bytes): Boolean =
    EraTx.mary.validateNativeScript[TxLevel.Top](t, maryScript(script))(using
      EraTx.mary.bodyOf.top
    )

  test("the bodies give their validity interval, and Mary's what it mints, through their classes") {
    val a = allegraTx(map())
    val m = maryTx(map())
    val interval = ValidityInterval(Some(BigInt(100)), Some(BigInt(1000)))
    assertEquals(EraTxBody.allegra.vldt[TxLevel.Top](a.body)(using EraTxBody.allegra.top), interval)
    assertEquals(EraTxBody.mary.vldt[TxLevel.Top](m.body)(using EraTxBody.mary.top), interval)
    assertEquals(
      EraTxBody.mary.mint[TxLevel.Top](m.body)(using EraTxBody.mary.top),
      Map(policy -> Map(hex("41") -> BigInt(5)))
    )
    assertEquals(EraTxBody.mary.minted[TxLevel.Top](m.body)(using EraTxBody.mary.top), Set(policy))
    assertEquals(EraTxBody.allegra.fee(a.body).value, BigInt(200000))
  }

  test(
    "validateTimelock reads the validity interval: a start at or before it, an end at or after"
  ) {
    val a = allegraTx(map())
    val m = maryTx(map())
    // [4, slot]: valid from the slot; [5, slot]: valid before the slot
    val holding = Vector(arr(uint(4), uint(50)), arr(uint(4), uint(100)), arr(uint(5), uint(1000)))
    val failing = Vector(arr(uint(4), uint(101)), arr(uint(5), uint(999)))
    holding.foreach(s => assert(allegraHolds(a, s) && maryHolds(m, s), s.hex))
    failing.foreach(s => assert(!allegraHolds(a, s) && !maryHolds(m, s), s.hex))
    // all of the two bounds holds; one of a failing bound and a holding one holds; two of them not
    val both = arr(uint(1), arr(holding(0), holding(2)))
    val any = arr(uint(2), arr(failing(0), holding(2)))
    val twoOf = arr(uint(3), uint(2), arr(failing(0), holding(2)))
    assert(allegraHolds(a, both) && maryHolds(m, both))
    assert(allegraHolds(a, any) && maryHolds(m, any))
    assert(!allegraHolds(a, twoOf) && !maryHolds(m, twoOf))
  }

  test("validateTimelock reads the address witnesses, not the bootstrap witnesses") {
    val root = bootstrap.addressRoot
    assertNotEquals(root, keyHash)
    val sigKey = arr(uint(0), bytes(keyHash))
    val sigRoot = arr(uint(0), bytes(root))
    val bootstrapOnly = map(uint(2) -> arr(bootstrapWitness))
    val both = map(uint(0) -> arr(vkeyWitness), uint(2) -> arr(bootstrapWitness))
    val a = allegraTx(bootstrapOnly)
    val provided = EraTxWits.keyHashWitnessesTxWits[Allegra](a.wits)
    assert(provided.contains(root) && !provided.contains(keyHash), provided.toString)
    assert(!allegraHolds(a, sigKey) && !allegraHolds(a, sigRoot))
    assert(!maryHolds(maryTx(bootstrapOnly), sigKey) && !maryHolds(maryTx(bootstrapOnly), sigRoot))
    assert(allegraHolds(allegraTx(both), sigKey) && !allegraHolds(allegraTx(both), sigRoot))
    assert(maryHolds(maryTx(both), sigKey) && !maryHolds(maryTx(both), sigRoot))
    assertEquals(
      EraTxWits.keyHashWitnessesTxWits[Mary](maryTx(both).wits),
      Set(keyHash, root)
    )
  }
