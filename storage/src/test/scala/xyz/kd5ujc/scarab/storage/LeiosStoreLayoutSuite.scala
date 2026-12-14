// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** The bytes of the Leios store's layout, version 2 (docs/architecture/persistence.md): a change of
  * any is a change of the format (FMT-1).
  */
class LeiosStoreLayoutSuite extends munit.FunSuite:
  import LeiosStoreLayout.*

  private val hash = EbHash.fromBytes(Bytes.fromArray(Array.fill(32)(0xab.toByte)))
  private val point = EbPoint(Word64.fromUnsigned(0x0102030405060708L), hash)
  private def hex(bytes: Array[Byte]): String = Bytes.fromArray(bytes).hex

  test("the families, and the records of meta") {
    assertEquals(
      Family.values.toVector.map(_.label),
      Vector("meta", "vol.ebs", "vol.txs", "imm.ebs", "imm.txs")
    )
    assertEquals(hex(formatKey), "666f726d6174")
    assertEquals(FormatRecord.hex, "534352424c45494f" + "00000002")
    assertEquals(hex(chainCheckedKey), "636861696e436865636b6564")
    assertEquals(hex(chainCheckedValue), "")
  }

  test("a point's key is its slot and hash, a transaction's that and its offset") {
    val key = PointKey.of(point).fold(e => fail(e.message), identity)
    assertEquals(hex(key), "0102030405060708" + "ab" * 32)
    assertEquals(hex(txKey(key, 258)), "0102030405060708" + "ab" * 32 + "00000102")
    assertEquals(PointKey.decode(key).map(_._2), Right(point))
    assertEquals(txOffset(txKey(key, Int.MaxValue)), Right(Int.MaxValue))
  }

  test("keys sort by slot, unsigned, then hash, then offset, and the bounds enclose them") {
    val slots =
      Vector(0L, 1L, 255L, 256L, Long.MaxValue, Long.MinValue, -1L).map(Word64.fromUnsigned)
    val keys = slots.flatMap { slot =>
      val key = PointKey.of(EbPoint(slot, hash)).fold(e => fail(e.message), identity)
      Vector(slotKey(slot), key, txKey(key, 0), txKey(key, Int.MaxValue), txsEnd(key))
    } :+ endKey
    assertEquals(keys.sortWith(java.util.Arrays.compareUnsigned(_, _) < 0).map(hex), keys.map(hex))
    assertEquals(keys.map(hex).distinct.size, keys.size)
  }
