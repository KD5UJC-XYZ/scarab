// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.protocol

import xyz.kd5ujc.scarab.crypto.bls.BlsError
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, DomainError, Node, Value}

import LeiosWord.{Word16, Word64}

/** What a field of a Leios message should have been. */
enum LeiosField:
  case Point, Slot, Hash, Word32, Word16, Word64, Header, Votes, EndorserBlock, Bitmaps,
    Transactions, Transaction

/** Closed set of codec failures of the Leios mini-protocols (18 and 19). */
enum LeiosWireError:
  /** The bytes so far are a proper prefix of a message; read more. */
  case Incomplete

  /** Not decodable CBOR within the local limits. */
  case Syntax(cause: ProtocolError)
  case NotAnArray
  case EmptyMessage
  case UnknownTag(tag: BigInt)

  /** A known tag that the protocol state does not admit (wrong direction or state). */
  case NotAdmitted(tag: Int)
  case WrongArity(tag: Int, expected: Int, actual: BigInt)
  case ExcessTerms(tag: Int)
  case BadField(tag: Int, field: LeiosField)
  case OutsideWord(field: LeiosField, value: BigInt)

  /** A vote inside `MsgLeiosVotes` failed strict decoding. */
  case BadVote(index: Int, error: BlsError)

  /** The announced header, in the envelope of an era, is not a header of that era as its decoder
    * reads it; `cause` is that decoder's refusal (the ledger's errors are not visible to the
    * protocols, so it is kept as the `DomainError` it is).
    */
  case UndecodableAnnouncement(cause: DomainError)

  /** The CBOR encoder refused the value of the message; `cause` retains its typed reason. */
  case Unencodable(cause: Cbor.Error)

  /** An endorser block of `size` bytes, as `MsgLeiosBlock` carries it, beyond
    * `maxEndorserBlockBytesSize`, `limit` (`decodeSerialisedEndorserBlock`, ouroboros-consensus
    * 3d046fb64e `Leios/Types.hs:472-480`).
    */
  case EndorserBlockTooLarge(size: Long, limit: Int)

  /** A list or map of `actual` entries where the message admits at most `limit`. */
  case TooMany(tag: Int, field: LeiosField, limit: Int, actual: BigInt)

  /** Transaction `index` of `MsgLeiosBlockTxs` is not `#6.24(bytes)`. */
  case BadTransaction(index: Int)

  /** A bitmap of window `window` is zero: a window that names no transaction is not sent. */
  case ZeroBitmap(tag: Int, window: Int)

  /** The bitmap of window `window` is a byte string of `size` bytes, not the 8 of its 64 bits
    * (`mkNonEmptyBitmap`, ouroboros-consensus a65b396b
    * `Ouroboros/Consensus/Util/NonEmptyBitmap.hs:80-98`).
    */
  case BitmapNotEightBytes(tag: Int, window: Int, size: Long)

  /** A request's bitmaps name no window (`NoEntries` of `decodeSizedNEIntMap`, ouroboros-consensus
    * a65b396b `Ouroboros/Consensus/Util/SparseBitmap.hs:256-293`): a request names at least one
    * transaction.
    */
  case NoBitmaps(tag: Int)

  /** `MsgLeiosBlockTxs` carries no transaction (`decodeLeiosFetch`, ouroboros-consensus a65b396b
    * `Ouroboros/Consensus/MiniProtocol/LeiosFetch/Type.hs:351-355`): a request names at least one,
    * so a conforming answer carries at least one.
    */
  case NoTransactions

  /** `MsgLeiosVotes` carries no vote (`decodeLeiosNotify`, ouroboros-consensus a65b396b
    * `Ouroboros/Consensus/MiniProtocol/LeiosNotify/Type.hs:349-353`).
    */
  case NoVotes

  /** Window `window` is at or above `limit`, the number of windows `maxTxsPerEb` transactions need.
    */
  case BitmapWindowOutOfRange(tag: Int, window: Int, limit: Int)

  /** Window `window` does not come after the window before it. */
  case BitmapWindowsNotAscending(tag: Int, window: Int)

  /** The answer carries `actual` transactions where the request's bitmaps name `expected`. */
  case TransactionCountMismatch(expected: Long, actual: Int)

/** A point on the Leios protocols: `[slot, eb_hash]`. */
final case class EbPoint(slot: Word64, hash: EbHash)

/** Where a transaction's durable bytes are: the point of an endorser block that lists it, and its
  * offset there (`TxLocation`, ouroboros-consensus d6856cd1 `Ouroboros/Consensus/Leios/Types.hs`
  * 328-334). One that names bytes gone since is harmless: nothing is copied from it, and the
  * transaction is fetched.
  */
final case class TxLocation(point: EbPoint, offset: Int) derives CanEqual

/** The window bitmaps of a transaction request: 64-transaction window index (16 bits) to a 64-bit
  * presence bitmap, in wire order, the most significant bit naming the window's first transaction.
  * On the wire each bitmap is its 8 bytes, most significant first (the `txs_bitmap` of
  * ouroboros-consensus a65b396b `ouroboros-consensus-cardano/cddl/node-to-node/leiosfetch/
  * leiosFetch.cddl:30-47`, a `NonEmptyBitmap` of 64 bits, index `i` bit `7 - i mod 8` of byte `i
  * div 8`, `Ouroboros/Consensus/Util/NonEmptyBitmap.hs:7-14`): the same bits as the `Word64` in
  * big-endian order.
  */
final case class TxBitmaps(windows: Vector[(Word16, Word64)]):

  /** The number of transactions the bitmaps name: the set bits of all windows. */
  def count: Long = windows.foldLeft(0L)((n, w) => n + w._2.toBigInt.bitCount)

private[protocol] object LeiosWire:
  /** The encoders' bounds: none but the JVM's array size. The build's encoders have none, and the
    * receiving driver applies the byte limit of the state.
    */
  val EncodingLimits: Cbor.Limits = Cbor.Limits(
    maxInputBytes = Int.MaxValue,
    maxItems = Int.MaxValue,
    maxStringBytes = Int.MaxValue
  )

  // --- encoding ---
  def nodeOf(v: Value): Node = Node(v, Bytes.empty)

  def all[A, B](
      xs: Vector[A]
  )(f: A => Either[LeiosWireError, B]): Either[LeiosWireError, Vector[B]] =
    xs.foldLeft[Either[LeiosWireError, Vector[B]]](Right(Vector.empty))((acc, x) =>
      acc.flatMap(bs => f(x).map(bs :+ _))
    )

  /** A complete CBOR item, as a node to embed in a message. */
  def embed(item: Bytes, limits: Cbor.Limits = EncodingLimits): Either[LeiosWireError, Node] =
    Cbor.decode(item, limits).left.map(e => LeiosWireError.Syntax(ProtocolError.Codec(e)))

  /** The head of a definite-length array of `n` items. */
  private def arrayHead(n: Int): Bytes =
    def be(width: Int): Array[Byte] =
      Array.tabulate(width)(i => (n >>> (8 * (width - 1 - i))).toByte)
    if n < 24 then Bytes.fromArray(Array((0x80 | n).toByte))
    else if n < 256 then Bytes.fromArray(0x98.toByte +: be(1))
    else if n < 65536 then Bytes.fromArray(0x99.toByte +: be(2))
    else Bytes.fromArray(0x9a.toByte +: be(4))

  /** The array of the `head` items, encoded, followed by the complete CBOR items of `verbatim`,
    * written as they came: a transaction or a header that is hashed or signed is never re-encoded
    * (a non-shortest integer in it would change its bytes, and so its hash). Each of `verbatim`
    * must be exactly one item.
    */
  def arrayWithVerbatim(
      head: Vector[Value],
      verbatim: Vector[Bytes],
      limits: Cbor.Limits = EncodingLimits
  ): Either[LeiosWireError, Bytes] =
    for
      heads <- all(head)(v => encode(v, limits))
      _ <- all(verbatim)(item => embed(item, limits))
    yield concatenate(arrayHead(head.size + verbatim.size) +: (heads ++ verbatim))

  private def concatenate(chunks: Vector[Bytes]): Bytes =
    Bytes.wrap(chunks.iterator.flatMap(_.toArray).toArray)

  def tagged(tag: Int, rest: Value*): Value =
    Value.Arr((Value.UInt(BigInt(tag)) +: rest.toVector).map(nodeOf))
  def pointValue(p: EbPoint): Value =
    Value.Arr(Vector(nodeOf(Value.UInt(p.slot.toBigInt)), nodeOf(Value.ByteString(p.hash.bytes))))

  /** `encodeTxsBitmap` (ouroboros-consensus a65b396b `MiniProtocol/LeiosFetch/Type.hs:418-420`):
    * `SparseBitmap.encodeCbor` (`Util/SparseBitmap.hs:176-183, 223-235`), an indefinite map of each
    * window, `encodeWord16`, to its bitmap's 8 bytes (`encodeByteArray`), written as supplied.
    * Collection and semantic checks belong to the decoder, not this encoder.
    */
  def bitmapsBytes(b: TxBitmaps, limits: Cbor.Limits): Either[LeiosWireError, Bytes] =
    all(b.windows) { case (w, bits) =>
      for
        k <- encode(Value.UInt(BigInt(w.toInt)), limits)
        v <- encode(Value.ByteString(bitmapBytes(bits)), limits)
      yield k ++ v
    }.map(entries =>
      concatenate(
        Bytes.fromArray(Array(0xbf.toByte)) +: entries :+ Bytes.fromArray(Array(0xff.toByte))
      )
    )

  /** A window's 64-bit bitmap as the wire's 8 bytes, most significant first. */
  def bitmapBytes(bits: Word64): Bytes =
    val n = bits.toBigInt
    Bytes.wrap(Array.tabulate(8)(i => (n >> (8 * (7 - i))).toByte))

  /** The window's 64-bit bitmap of the wire's 8 bytes, most significant first. */
  def bitmapWord(bytes: Bytes): Word64 =
    Word64.fromUnsigned(bytes.value.foldLeft(0L)((n, b) => (n << 8) | (b & 0xffL)))

  def encode(v: Value, limits: Cbor.Limits = EncodingLimits): Either[LeiosWireError, Bytes] =
    Cbor.encode(v, limits).left.map(LeiosWireError.Unencodable(_))
