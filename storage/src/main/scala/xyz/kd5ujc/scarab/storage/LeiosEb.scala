// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import cats.data.NonEmptyVector
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, DomainError}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.LedgerDecodeError
import xyz.kd5ujc.scarab.ledger.era.dijkstra.{EbReferences, TransactionCount}
import xyz.kd5ujc.scarab.protocol.{EbHash, LeiosFetch, LeiosTxHash, ReferenceBuild}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word32

/** An endorser block's body: the hash and the size of each transaction it lists, in order, with the
  * bytes it is: those it was read from, or for a body this node made, its encoding
  * (`EndorserBlock`, ouroboros-consensus e22007791 `Ouroboros/Consensus/Leios/Types.hs:405-421`,
  * which keeps the references' `originalBytes`: "its hash and encoding are of the bytes received",
  * `:438-439`). A body lists at least one transaction and no hash twice, each hash 32 bytes, as the
  * ledger's references do ([[EbReferences]]): a body is made by [[LeiosEb.decode]], which reads
  * bytes with the ledger's decoder, or by [[LeiosEb.of]] or [[LeiosEb.from]], which encode it, so
  * that what is stored reads back and resolves at block application. It is not a case class: a case
  * class's product mirror (`fromProduct`) would make one without either.
  */
final class LeiosEb private (
    val transactions: NonEmptyVector[(LeiosTxHash, Word32)],
    val encoded: Bytes
):
  def size: Int = transactions.length

  // the bytes are the body: two bodies of one hash are the same bytes
  override def equals(that: Any): Boolean = that match
    case other: LeiosEb => encoded == other.encoded
    case _              => false

  override def hashCode: Int = encoded.hashCode

  override def toString: String = s"LeiosEb(${transactions.toVector.mkString(", ")})"

  /** The declared size of the transaction at `offset`, if the body lists one there. */
  def declared(offset: Int): Option[Long] = transactions.get(offset).map(_._2.toLong)

  /** The length of [[encoded]] (`encodeEndorserBlockSize`, `Types.hs:525-528` at e22007791: the
    * `originalBytesSize` of the references).
    */
  def encodedSize: Long = encoded.size.toLong

  /** Where each transaction is in the closure: `n + 1` positions, each the sum of the sizes before
    * it (`encodeTxBounds`, `Storage/LeiosDB/Impl/SQLite/Read.hs:264-267` at 2416493b).
    */
  def bounds: Vector[Long] = transactions.toVector.scanLeft(0L)(_ + _._2.toLong)

  /** [[bounds]] as the reference stores them in `txBounds`, each a 32-bit big-endian word; none
    * when a bound does not fit one (`encodeTxBounds`, `Read.hs:264-267` at 2416493b).
    */
  def txBounds: Option[Bytes] =
    Option.when(bounds.forall(_ <= 0xffffffffL))(
      Bytes.wrap(bounds.toArray.flatMap(b => Array.tabulate(4)(i => (b >>> (8 * (3 - i))).toByte)))
    )

object LeiosEb:
  /** Why bytes are not an endorser block body, or transactions cannot make one. */
  enum Error extends DomainError:
    /** The serialized body exceeds the W49 EB limit before its references are read. */
    case TooLarge(size: Int)

    /** The bytes are not the references of an endorser block, as the ledger decodes them. */
    case Undecodable(cause: LedgerDecodeError)

    /** Entry `index` is not a 32-byte hash. */
    case BadEntry(index: Int)

  /** A body of these transactions, encoded ([[encode]]), refused if a hash is not 32 bytes
    * (`BadEntry` of its index): the wire's hashes keep any length (`LeiosTxHash`), the reference's
    * are 32 bytes.
    */
  def from(transactions: NonEmptyVector[(LeiosTxHash, Word32)]): Either[Error, LeiosEb] =
    transactions.toVector.indexWhere(_._1.bytes.size != HashBytes) match
      case -1    => Right(build(transactions))
      case index => Left(Error.BadEntry(index))

  /** The body of the transactions `txs`, each as the bytes the closure holds, in order: the body of
    * `endorserBlockFromTxBytes` (W49 ouroboros-consensus d6856cd1, Leios/Types.hs:318-324).
    */
  def of(txs: NonEmptyVector[Bytes]): LeiosEb =
    build(txs.map(tx => hashTx(tx) -> Word32.wrap(tx.size.toLong)))

  /** W49's `mkEndorserBlock` builds a SimpleOMap with `fromList`. The first occurrence supplies
    * both the position and the size, even when a later size differs.
    */
  private def build(transactions: NonEmptyVector[(LeiosTxHash, Word32)]): LeiosEb =
    val first = transactions.toVector.distinctBy(_._1)
    new LeiosEb(NonEmptyVector(transactions.head, first.drop(1)), encode(first))

  /** `encodeLeiosEbItemSize` (`Types.hs:229-232` at 2416493b): the bytes one reference takes in a
    * body, for a transaction of `txSize` bytes: the 32-byte hash under its head, and the size.
    */
  def itemSize(txSize: Long): Long =
    cborIntBytesSize(HashBytes.toLong) + HashBytes + cborIntBytesSize(txSize)

  /** `encodeLeiosEbMaxFramingSize` (`Types.hs:263-264` at 2416493b): the widest map head a body can
    * have, that of a count as wide as a `Word32`.
    */
  val MaxFramingSize: Long = cborIntBytesSize(0xffffffffL)

  /** `leiosReferencesCapacity` (`Types.hs:266-271` at 2416493b): the bytes of references a body may
    * hold under a `maxEndorserBlockReferencesSize` of `parameter`, the widest head taken off; a
    * parameter smaller than the head leaves none.
    */
  def referencesCapacity(parameter: Long): Long = parameter - parameter.min(MaxFramingSize)

  /** `cborIntBytesSize` (`Types.hs:283-288` at 2416493b): the length of the head of an unsigned
    * integer `n` in its shortest form, at most that of a `Word32`, as the reference counts it.
    */
  def cborIntBytesSize(n: Long): Long =
    if n < 24 then 1
    else if n < 0x100L then 2
    else if n < 0x10000L then 3
    else 5

  /** `deserialiseEndorserBlock` (ouroboros-consensus d6856cd1, `Leios/Types.hs:438-455`): check the
    * serialized size, then decode the references at Dijkstra's version, as `build` reads them, and
    * keep the original bytes.
    */
  def decode(
      bytes: Bytes,
      build: ReferenceBuild = ReferenceBuild.Leios
  ): Either[Error, LeiosEb] =
    if bytes.size > LeiosFetch.MaxEbBytes then Left(Error.TooLarge(bytes.size))
    else kept(bytes, EbReferences.decode(bytes, build))

  /** Read W49's stored references as voting and block application decode a stored body
    * (`decodeEndorserBlock`, Shelley/Leios.hs:117-129 at ouroboros-consensus d6856cd1, reading the
    * stored body directly, SQLite/Read.hs:141-143): the ledger's decoder, which refuses a repeated
    * hash, without the size ceiling only the LeiosFetch client applies ([[decode]]), and with the
    * original bytes kept. The native store also needs these references for closure offsets when a
    * local producer used a large ledger budget. The byte strings are read by the Leios build's rule
    * whatever `build` is, so that a body an import admits is one the native store reads back;
    * `build` is the one whose count applies: 12.0 refuses more references than a block has
    * transactions, once they are read (`Dijkstra/Block/Endorser.hs:75-79`, cardano-ledger 89d02d31,
    * [[TransactionCount]]).
    */
  private[storage] def decodeReferences(
      bytes: Bytes,
      build: ReferenceBuild
  ): Either[Error, LeiosEb] =
    kept(
      bytes,
      EbReferences
        .decode(bytes, ReferenceBuild.Leios)
        .flatTap(refs => TransactionCount.of(build).guard(refs.txRefs.length))
    )

  /** The body `bytes` of the references read from them. */
  private def kept(
      bytes: Bytes,
      read: Either[LedgerDecodeError, EbReferences]
  ): Either[Error, LeiosEb] =
    read
      .bimap(
        Error.Undecodable(_),
        refs =>
          new LeiosEb(refs.txRefs.map((h, size) => h -> Word32.wrap(size.value.toLong)), bytes)
      )

  /** The encoding of a body that lists these transactions, whatever their number and the lengths of
    * their hashes (`encodeLeiosEb`, `Types.hs:247-252` at 2416493b): a definite map of each hash, a
    * byte string, to its size, an unsigned integer in its shortest form.
    */
  def encode(transactions: Vector[(LeiosTxHash, Word32)]): Bytes =
    val parts = transactions.flatMap { case (hash, bytes) =>
      Vector(head(2, hash.bytes.size.toLong), hash.bytes.toArray, head(0, bytes.toLong))
    }
    Bytes.wrap((head(5, transactions.size.toLong) +: parts).toArray.flatten)

  /** The endorser-block hash of a body that lists these transactions: the Blake2b-256 of its
    * encoding (`hashLeiosEb`, `LeiosDemoTypes.hs:1297-1299` at 2416493b).
    */
  def hashOf(transactions: Vector[(LeiosTxHash, Word32)]): EbHash =
    EbHash.fromBytes(Blake2b.hash256.hash(encode(transactions)))

  /** The length of an endorser-block hash and of a transaction hash (`PackedBytes 32`). */
  val HashBytes: Int = 32

  /** A transaction's hash as an endorser block lists it (`hashTxBytes`, `Types.hs:162-163` at
    * 2416493b).
    */
  def hashTx(tx: Bytes): LeiosTxHash = LeiosTxHash.fromBytes(Blake2b.hash256.hash(tx))

  /** The head of a CBOR item of major type `major` and argument `n`, in its shortest form. */
  private def head(major: Int, n: Long): Array[Byte] =
    def be(width: Int): Array[Byte] =
      Array.tabulate(width)(i => (n >>> (8 * (width - 1 - i))).toByte)
    val m = major << 5
    if n < 24 then Array((m | n.toInt).toByte)
    else if n < 0x100L then (m | 24).toByte +: be(1)
    else if n < 0x10000L then (m | 25).toByte +: be(2)
    else if n < 0x100000000L then (m | 26).toByte +: be(4)
    else (m | 27).toByte +: be(8)
