// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import java.nio.charset.StandardCharsets.US_ASCII
import java.util.Arrays
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** The layout of [[RocksLeiosStore]] on disk: its column families, their keys and values, and the
  * records of its `meta` family. This file holds nothing else, so that the storage format guard
  * pins it whole (FMT-1).
  *
  * The store holds the reference's two partitions, `leios.vol.db` and `leios.imm.db`, each with one
  * row per point: the slot of the announcing block and the endorser block's hash (`ebsTable`,
  * ouroboros-consensus d6856cd1 `Storage/LeiosDB/Impl/SQLite/Schema.hs:24-47`). An endorser block
  * announced at two slots has a row at each, and neither's bytes are the other's.
  *
  *   - `meta`: `format` to the magic `SCRBLEIO` and the version, a 32-bit big-endian integer (2);
  *     and `chainChecked` to nothing, present once every block of the immutable chain was checked
  *     against this store;
  *   - `vol.ebs` and `imm.ebs`: a point, its slot (64-bit big-endian) and its hash (32 bytes), to
  *     the body as received ([[LeiosEb.encoded]]);
  *   - `vol.txs` and `imm.txs`: a point and a transaction's offset in the body (32-bit big-endian)
  *     to the transaction's bytes.
  *
  * A transaction is written when its key is there, and an endorser block is whole when the key of
  * every offset of its body is: the reference's `txWritten` markers are these keys, and its
  * `txBounds` follow from the body. Points sort by slot, so that what is older than a slot is a
  * prefix of a family.
  */
private[storage] object LeiosStoreLayout:
  /** The store's magic: the first eight bytes of its format record. */
  val Magic: String = "SCRBLEIO"

  /** The version of the layout. Version 1 kept bodies and transactions by hash. */
  val Version: Int = 2

  /** The format record a store of this build holds. */
  val FormatRecord: Bytes = Bytes.wrap(Magic.getBytes(US_ASCII) ++ be(Version.toLong, 4))

  /** The key of the format record. */
  def formatKey: Array[Byte] = "format".getBytes(US_ASCII)

  /** The key of the mark that the whole immutable chain was checked against the store. No build
    * writes or reads it yet: the check at open does (#1690).
    */
  def chainCheckedKey: Array[Byte] = "chainChecked".getBytes(US_ASCII)

  /** The value of [[chainCheckedKey]]. */
  def chainCheckedValue: Array[Byte] = Array.emptyByteArray

  /** The column families, in the order they are opened after the default one. */
  enum Family(val label: String):
    case Meta extends Family("meta")
    case VolEbs extends Family("vol.ebs")
    case VolTxs extends Family("vol.txs")
    case ImmEbs extends Family("imm.ebs")
    case ImmTxs extends Family("imm.txs")

  /** The reference's two partitions, and the families of each. */
  enum Partition(val ebs: Family, val txs: Family) derives CanEqual:
    case Volatile extends Partition(Family.VolEbs, Family.VolTxs)
    case Immutable extends Partition(Family.ImmEbs, Family.ImmTxs)

  private val SlotBytes = 8
  private val HashBytes = 32
  private val PointBytes = SlotBytes + HashBytes
  private val OffsetBytes = 4

  /** The key of a point's row, and the prefix of the keys of its transactions. */
  opaque type PointKey <: Array[Byte] = Array[Byte]

  object PointKey:
    /** The key of `point`, whose hash must be 32 bytes. */
    def of(point: EbPoint): Either[LeiosStoreError, PointKey] =
      Either.cond(
        point.hash.bytes.size == HashBytes,
        slotKey(point.slot) ++ point.hash.bytes.toArray,
        LeiosStoreError.HashLength(point.hash.bytes.size)
      )

    /** The point whose row has this key. */
    def decode(key: Array[Byte]): Either[LeiosStoreError, (PointKey, EbPoint)] =
      Either.cond(
        key.length == PointBytes,
        key -> EbPoint(
          Word64.fromUnsigned(readBe(key, 0, SlotBytes)),
          EbHash.fromBytes(Bytes.wrap(key.drop(SlotBytes)))
        ),
        LeiosStoreError.Corrupt(LeiosRecord.PointKey, Bytes.wrap(key))
      )

  /** What sorts before every key of a point or a transaction at `slot`, and after those older. */
  def slotKey(slot: Word64): Array[Byte] = be(slot.toBigInt.longValue, SlotBytes)

  /** What sorts after every key of a point or a transaction. */
  def endKey: Array[Byte] = Array.fill(PointBytes + OffsetBytes + 1)(0xff.toByte)

  /** The key of the transaction at `offset`, which is not negative. */
  def txKey(point: PointKey, offset: Int): Array[Byte] = point ++ be(offset.toLong, OffsetBytes)

  /** What sorts after every transaction key of a point: offsets are non-negative `Int`s. */
  def txsEnd(point: PointKey): Array[Byte] = point ++ be(1L << 31, OffsetBytes)

  def isTxOf(point: PointKey)(key: Array[Byte]): Boolean =
    key.length >= point.length && Arrays.equals(key, 0, point.length, point, 0, point.length)

  /** The offset of the transaction that has this key. */
  def txOffset(key: Array[Byte]): Either[LeiosStoreError, Int] =
    Option
      .when(key.length == PointBytes + OffsetBytes)(readBe(key, PointBytes, OffsetBytes))
      .filter(_ <= Int.MaxValue)
      .map(_.toInt)
      .toRight(LeiosStoreError.Corrupt(LeiosRecord.TxKey, Bytes.wrap(key)))

  private def be(n: Long, width: Int): Array[Byte] =
    Array.tabulate(width)(i => (n >>> (8 * (width - 1 - i))).toByte)

  private def readBe(bytes: Array[Byte], from: Int, width: Int): Long =
    (from until from + width).foldLeft(0L)((n, i) => (n << 8) | (bytes(i) & 0xffL))
