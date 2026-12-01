// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.shelley

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.{BootstrapWitness, testByteStrings}
import xyz.kd5ujc.scarab.ledger.era.{
  EraTx,
  EraTxBody,
  EraTxWits,
  ShelleyEraTxBodyExactShelley,
  ShelleyTx as ShelleyTxFunctions,
  TxLevel
}
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTestKit.Cb.*
import xyz.kd5ujc.scarab.ledger.state.Shelley
import xyz.kd5ujc.scarab.protocol.StateLayout

/** Shelley's transaction through its classes: the time to live of Shelley's own class, and the
  * evaluation of a native script for the transaction's key witnesses (`validateMultiSig`,
  * `eras/shelley/impl/src/Cardano/Ledger/Shelley/Scripts.hs:315-323`, cardano-ledger f649f975),
  * which reads the address witnesses (`addrTxWitsL`) and not the bootstrap witnesses.
  */
class ShelleyTxSuite extends FunSuite:
  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.toString), identity)

  /** A body of one input, one output, a fee of 200,000 and a time to live of 1,000 (the reference's
    * `era-forms` row "shelley output: two elements").
    */
  private val body: Bytes = hex(
    "a40081825820111111111111111111111111111111111111111111111111111111111111111100018182581d6122" +
      "2222222222222222222222222222222222222222222222222222221a001e8480021a00030d40031903e8"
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

  private def tx(wits: Bytes): ShelleyTx =
    ShelleyTx
      .fromEnvelope(arr(body, wits, `null`), StateLayout.Node11_1)
      .fold(e => fail(e.toString), identity)

  private def requireSignature(h: Bytes): ShelleyMultiSig =
    Cbor
      .decode(arr(uint(0), bytes(h)))
      .left
      .map(_.toString)
      .flatMap(n => ShelleyMultiSig.decode(n).left.map(_.toString))
      .fold(e => fail(e), identity)

  private def holds(t: ShelleyTx, script: ShelleyMultiSig): Boolean =
    ShelleyTxFunctions.validateMultiSig[Shelley, TxLevel.Top](t, script)(using
      summon[ShelleyMultiSig =:= ShelleyMultiSig]
    )(using EraTx.shelley, EraTx.shelley.bodyOf.top)

  test("Shelley's body gives its time to live through Shelley's own class") {
    val t = tx(map())
    val c: ShelleyEraTxBodyExactShelley[Shelley] = EraTxBody.shelley
    assertEquals(c.ttl(t.body).toBigInt, BigInt(1000))
    assertEquals(c.fee(t.body).value, BigInt(200000))
  }

  test("validateMultiSig reads the address witnesses, not the bootstrap witnesses") {
    // A key's hash is no address root, which hashes the key with its chain code and attributes:
    // the bootstrap witness's key and its root are two hashes, and neither is among the address
    // witnesses' key hashes when the key is a bootstrap witness's alone.
    val root = bootstrap.addressRoot
    assertNotEquals(root, keyHash)
    // the key under witness key 2 alone: the transaction's witnesses provide its root
    // (`keyHashWitnessesTxWits`), and neither a script requiring the key nor one requiring the
    // root holds
    val bootstrapOnly = tx(map(uint(2) -> arr(bootstrapWitness)))
    val provided = EraTxWits.keyHashWitnessesTxWits[Shelley](bootstrapOnly.wits)
    assert(provided.contains(root), provided.toString)
    assert(!provided.contains(keyHash), provided.toString)
    assert(!holds(bootstrapOnly, requireSignature(keyHash)))
    assert(!holds(bootstrapOnly, requireSignature(root)))
    assert(
      !EraTx.shelley.validateNativeScript[TxLevel.Top](bootstrapOnly, requireSignature(root))(using
        EraTx.shelley.bodyOf.top
      )
    )
    // the same key under witness key 0, the bootstrap witness kept: the script requiring the key
    // holds, the one requiring the root still does not
    val both = tx(map(uint(0) -> arr(vkeyWitness), uint(2) -> arr(bootstrapWitness)))
    assert(holds(both, requireSignature(keyHash)))
    assert(!holds(both, requireSignature(root)))
    assert(
      EraTx.shelley.validateNativeScript[TxLevel.Top](both, requireSignature(keyHash))(using
        EraTx.shelley.bodyOf.top
      )
    )
  }
