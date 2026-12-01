// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage.haskell.state

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.{Address, Datum, Script, ScriptKind, TxIn, TxOut, Value}
import xyz.kd5ujc.scarab.ledger.state.{ProtVer, Word64}
import xyz.kd5ujc.scarab.models.runtime.ConstraintViolation

import NodeOrders.given

/** The UTxO codecs and the unordered-container combinators the node-to-client answers are written
  * with: the bytes are those the reference ledger writes (`Mary/Value.hs`, `Babbage/TxOut.hs`,
  * `encodeMap`, `encodeSet`), worked out by hand.
  */
class UtxoCodecsSuite extends FunSuite:
  private given ProtVer = ProtVer(Word64.fromUnsigned(9), Word64.zero)

  private def bytes(from: Int, size: Int): Bytes =
    Bytes(Vector.tabulate(size)(i => (from + i).toByte))

  private val address = bytes(0x61, 29)
  private val owner = Address.decode(address).fold(e => fail(e.toString), identity)

  private def hex(expected: String)(actual: Bytes): Unit =
    assertEquals(actual.hex, expected.filterNot(_.isWhitespace))

  test("a value with no assets is the bare coin; with assets it is [coin, {policy: {asset: n}}]") {
    hex("1a000f4240")(
      UtxoCodecs.value.encodeUnchecked(Value(1000000, Map.empty))
    )
    val policy = Bytes(Vector.fill(28)(7.toByte))
    val multi = Value(
      5,
      Map(
        policy -> Map(Bytes(Vector(2.toByte)) -> BigInt(-3), Bytes(Vector(1.toByte)) -> BigInt(4))
      )
    )
    hex(s"8205 a1 581c${policy.hex} a2 4101 04 4102 22")(
      UtxoCodecs.value.encodeUnchecked(multi)
    )
    assertEquals(
      UtxoCodecs.value.decodeBytes(UtxoCodecs.value.encodeUnchecked(multi)),
      Right(multi)
    )
  }

  test("an output is [address, value] with no datum, and the UTxO is in input order") {
    val out = TxOut(owner, Value(2, Map.empty))
    hex(s"82 581d${address.hex} 02")(UtxoCodecs.txOut.encodeUnchecked(out))
    val low = TxIn(bytes(0, 32), 1)
    val high = TxIn(bytes(0x80, 32), 0)
    val encoded = UtxoCodecs.utxo.encodeUnchecked(Map(high -> out, low -> out))
    assert(encoded.hex.startsWith("a2825820" + low.id.hex + "01"), encoded.hex)
    assertEquals(out.datum, Datum.NoDatum)
  }

  test("a definite set or map stays definite above 23 entries, the others become indefinite") {
    val keys = (0 until 30).map(i => bytes(i, 28)).toSet
    val word = Wire.word(64)
    val definite = Wire.definiteSetOf(Wire.hash(28)).encodeUnchecked(keys)
    assert(definite.hex.startsWith("d90102981e"), definite.hex.take(12))
    val variable = Wire.sortedSetOf(Wire.hash(28)).encodeUnchecked(keys)
    assert(variable.hex.startsWith("d901029f"), variable.hex.take(12))
    val entries = keys.map(_ -> BigInt(1)).toMap
    assert(
      Wire
        .definiteMapOf(Wire.hash(28), word)
        .encodeUnchecked(entries)
        .hex
        .startsWith("b8 1e".filterNot(_.isWhitespace))
    )
    assert(Wire.sortedMapOf(Wire.hash(28), word).encodeUnchecked(entries).hex.startsWith("bf"))
  }

  test("a value out of the range of its Haskell type is refused, not written") {
    assert(UtxoCodecs.txIn.write(TxIn(bytes(0, 31), 0)) match {
      case Left(ConstraintViolation(_, _, _, _)) => true
      case _                                     => false
    })
    assert(UtxoCodecs.txIn.write(TxIn(bytes(0, 32), 70000)) match {
      case Left(ConstraintViolation(_, _, _, _)) => true
      case _                                     => false
    })
  }

  test(
    "an output holding a PlutusV4 reference script is written as the Leios testnet build writes it"
  ) {
    // The rc-2026w47 relay's answer to `GetUTxOByTxIn` for an output a stress transaction created on
    // the Leios testnet on 2026-12-01 (`ddb5a49d…#0`): 10 ada at a key address, its reference script
    // the PlutusV4 always-succeeds program as `#6.24([4, h'450101002499'])` (Dijkstra's
    // `DijkstraPlutusV4`, `Dijkstra/Scripts.hs:480`, cardano-ledger 9df9f98c). Scarab refused to
    // write it, kind 4 being outside the kinds it knew, and so closed the client's query (#1596)
    val answer =
      "a1825820ddb5a49daf179efe7e0871227653e8cfada9c8349466b681eaa31421ad85bffd00a3005839" +
        "00f3ceb83634409df0bab2d19f7fddcd58c50d55f9c860016603adf428fd0e76758056faf339ce7e443b3cd3" +
        "63adba749de1318fe2bca32e65011a0098968003d81849820446450101002499"
    // the output (the answer's one value) as the node's store keeps a Dijkstra output
    // (`DijkstraTxOut.toStored`, StoredScriptKindSuite): its own bytes, and its reference script by
    // kind and hash, re-read from those bytes when written; after the map head (1 byte) and the
    // input `[h'…', 0]` (36 bytes); the address is the 57 bytes after `a3 00 58 39`
    val output = Bytes.fromHex(answer.drop(2 + 2 * 36)).fold(e => fail(e.toString), identity)
    val keyAddress = Bytes
      .fromHex(answer.slice(2 + 2 * 36 + 8, 2 + 2 * 36 + 8 + 2 * 57))
      .fold(e => fail(e.toString), identity)
    val plutus = Bytes.fromHex("450101002499").fold(e => fail(e.toString), identity)
    val script = Script(
      ScriptKind.PlutusV4,
      Blake2b.hash224.hash(Bytes(ScriptKind.PlutusV4.tag.toByte +: plutus.value)),
      None
    )
    val out = TxOut(
      output,
      Address.decode(keyAddress, Address.Mode.Stored).fold(e => fail(e.toString), identity),
      Value(10000000, Map.empty),
      Datum.NoDatum,
      Some(script),
      0
    )
    val in = TxIn(Bytes.fromHex(answer.slice(8, 72)).fold(e => fail(e.toString), identity), 0)
    assertEquals(UtxoCodecs.utxo.write(Map(in -> out)).map(_.hex), Right(answer))
  }
