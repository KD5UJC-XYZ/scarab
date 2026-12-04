// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.models

import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.models.leios.fetch.LeiosBlockFetchMessage
import xyz.kd5ujc.scarab.models.runtime.DecodeError
import xyz.kd5ujc.scarab.protocol.{
  EbHash,
  EbPoint,
  LeiosFetch,
  LeiosTxHash,
  LeiosField,
  LeiosWireError,
  LeiosWord,
  TxBitmaps
}
import xyz.kd5ujc.scarab.codec.Cbor

/** The generated reader of the LeiosFetch messages (`models.conf`: the Blueprint's
  * `leios-fetch/messages.cddl` at `0460c5a6`, whose `base` is the consensus module plus `word16`
  * and which includes the `dijkstra` module for `dijkstra.block_transaction`) against the
  * hand-written codec of `protocol`: every message the one writes, the other reads as the same case
  * with the same fields, and writes back compatible bytes. Malformed-input comparisons below
  * distinguish the native decoder from the Blueprint constraints.
  *
  * The native and Blueprint differences are explicit and tested below. The codec carries the bytes
  * inside a transaction's tag 24 without reading them, as the reference decoder does, while the
  * Blueprint's `.cbor dijkstra.block_transaction` makes the generated reader decode them. The CDDL
  * reads an endorser block as references where the codec reads it as any one CBOR item, which the
  * client decodes once it has checked its hash (`decodeSerialisedEndorserBlock`,
  * ouroboros-consensus e22007791 `Leios/Types.hs:466-479`): an indefinite map, which both take, and
  * an empty one or more than `maxTxsPerEb` entries, which the codec takes too. The older form of
  * `MsgLeiosBlockTxs` (`fe4cceb9`) is read by neither (#744).
  *
  * The Blueprint draws `MsgLeiosBlock` as `[2, endorser_block]`, the endorser block itself, as the
  * Leios prototype and rc-2026w48 sent it; the codec sends it inside tag 24, `[2, #6.24(bytes .cbor
  * eb_references)]` (`ouroboros-consensus-cardano/cddl/node-to-node/leiosfetch/leiosFetch.cddl:
  * 22-27`, ouroboros-consensus 3d046fb64e). The generated reader is given the endorser block as the
  * Blueprint draws it, and the codec the same bytes inside the tag ([[embedded]]): what is compared
  * is the endorser block, not its wrapping.
  *
  * The Blueprint also draws the bitmaps of `MsgLeiosBlockTxsRequest` as rc-2026w48 sent them, each
  * window's bitmap an unsigned integer, and allows a request of no window and an answer of no
  * transaction. The codec writes and reads the sparse bitmap of consensus#2541, each bitmap its 8
  * bytes, at least one window and one transaction (`txs_bitmap`, `txs`, ouroboros-consensus
  * a65b396b `ouroboros-consensus-cardano/cddl/node-to-node/leiosfetch/leiosFetch.cddl:17-53`),
  * which the generated reader refuses: requests are not compared with the generated reader until it
  * is generated from that CDDL.
  */
class LeiosFetchCddlSuite extends munit.FunSuite:
  private def big(x: Any): BigInt = BigInt(x.toString)
  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.message), identity)
  private def hash(n: Int): EbHash =
    EbHash.fromBytes(Bytes.wrap(Array.fill[Byte](32)(n.toByte)))
  private def word16(value: BigInt): LeiosWord.Word16 =
    LeiosWord.Word16.from(value).fold(e => fail(e.toString), identity)
  private def word32(value: BigInt): LeiosWord.Word32 =
    LeiosWord.Word32.from(value).fold(e => fail(e.toString), identity)
  private def word64(value: BigInt): LeiosWord.Word64 =
    LeiosWord.Word64.from(value).fold(e => fail(e.toString), identity)
  private def txHash(n: Int): LeiosTxHash = LeiosTxHash.fromBytes(hash(n).bytes)
  private def bitmap(windows: Vector[(Int, BigInt)]): TxBitmaps =
    TxBitmaps(windows.map((window, bits) => word16(window) -> word64(bits)))
  private val point = EbPoint(word64(1455818L), hash(7))
  private val references = Vector(txHash(1) -> word32(100L), txHash(2) -> word32(0xffffffffL))
  // the references in a definite map, as the ledger encodes them
  private val endorserBlock =
    hex("a2" + "5820" + "01" * 32 + "1864" + "5820" + "02" * 32 + "1affffffff")
  private val bitmaps = bitmap(Vector(0 -> BigInt(1), 3 -> BigInt("ffffffffffffffff", 16)))
  // two Dijkstra block transactions [body, witness set, auxiliary data, is_valid], with the inputs as the
  // generated writer writes a set (tag 258): the least one, and one with a time to live
  private val tx1Hex = "84" + "a3" + "00d9010280" + "0180" + "0200" + "a0f6f5"
  private val tx2Hex = "84" + "a4" + "00d9010280" + "0180" + "0205" + "031864" + "a0f6f5"
  private val transactions = Vector(hex(tx1Hex), hex(tx2Hex))

  private def written(m: LeiosFetch.Message): Bytes =
    LeiosFetch.encode(m).fold(e => fail(s"$m: $e"), identity)

  private def generated(bytes: Bytes) = LeiosBlockFetchMessage.decodeBytes(bytes)

  /** The codec's `MsgLeiosBlock` of a Blueprint one, `[2, endorser_block]`: the endorser block's
    * bytes inside tag 24.
    */
  private def embedded(blueprint: Bytes): Bytes =
    assertEquals(blueprint.take(2), hex("8202"))
    val inner = blueprint.drop(2)
    val n = inner.size
    val head =
      if n < 24 then f"${0x40 | n}%02x"
      else if n < 256 then f"58$n%02x"
      else if n < 65536 then f"59$n%04x"
      else f"5a$n%08x"
    hex("8202" + "d818" + head) ++ inner

  private val messages: Vector[LeiosFetch.Message] = Vector(
    LeiosFetch.Message.Done,
    LeiosFetch.Message.BlockRequest(point),
    LeiosFetch.Message.Block(endorserBlock),
    LeiosFetch.Message.BlockTxs(transactions)
  )

  test("each message the codec writes, the generated reader reads as the same case") {
    import LeiosBlockFetchMessage.*
    messages.foreach { m =>
      val bytes = m match
        case LeiosFetch.Message.Block(eb) =>
          assertEquals(embedded(hex("8202") ++ eb), written(m))
          hex("8202") ++ eb
        case _ => written(m)
      (m, generated(bytes).fold(e => fail(e.toString), identity)) match
        case (LeiosFetch.Message.Done, MsgDone) => ()
        case (LeiosFetch.Message.BlockRequest(p), MsgLeiosBlockRequest(q)) =>
          assertEquals((big(q.slot.value), q.ebHash.value), (p.slot.toBigInt, p.hash.bytes))
        case (LeiosFetch.Message.Block(_), MsgLeiosBlock(eb)) =>
          assertEquals(
            eb.map((h, s) => (h.value, big(s.value))),
            references.map((h, s) => (h.bytes, BigInt(s.toLong)))
          )
        case (LeiosFetch.Message.BlockTxsRequest(p, b), MsgLeiosBlockTxsRequest(q, bs)) =>
          assertEquals((big(q.slot.value), q.ebHash.value), (p.slot.toBigInt, p.hash.bytes))
          assertEquals(
            bs.map((w, bits) => (big(w.value), big(bits.value))),
            b.windows.map((w, bits) => (BigInt(w.toInt), bits.toBigInt))
          )
        case (LeiosFetch.Message.BlockTxs(txs), MsgLeiosBlockTxs(list)) =>
          assertEquals(list.size, txs.size)
        case other => fail(s"$m read as $other")
      // and writes back as the very bytes the hand-written codec wrote
      val back = generated(bytes).map(LeiosBlockFetchMessage.encodeUnchecked)
      assertEquals(back, Right(bytes), m.toString)
    }
  }

  test("the Blueprint's bitmaps are rc-2026w48's; the codec writes and reads consensus#2541's") {
    val p = written(LeiosFetch.Message.BlockRequest(point)).drop(2).hex
    // each bitmap an unsigned integer: read by the generated reader, refused by the codec
    Vector("a1" + "0001", "a1" + "0500", "a2" + "0301" + "0201").foreach { map =>
      val bytes = hex("83" + "03" + p + map)
      assert(generated(bytes).isRight, map)
      assertEquals(
        LeiosFetch.decodePrefix(LeiosFetch.State.Idle, bytes),
        Left(LeiosWireError.BadField(3, LeiosField.Bitmaps)),
        map
      )
    }
    // each bitmap its 8 bytes: the codec's form, which the generated reader refuses
    val request = written(LeiosFetch.Message.BlockTxsRequest(point, bitmaps))
    assert(generated(request).isLeft)
    assertEquals(
      LeiosFetch.decodePrefix(LeiosFetch.State.Idle, request),
      Right(LeiosFetch.Message.BlockTxsRequest(point, bitmaps) -> request.size)
    )
    // no window, and no transaction: the Blueprint allows them, the codec refuses them
    Vector("83" + "03" + p + "a0", "83" + "03" + p + "bfff").foreach { message =>
      assert(generated(hex(message)).isRight, message)
      assertEquals(
        LeiosFetch.decodePrefix(LeiosFetch.State.Idle, hex(message)),
        Left(LeiosWireError.NoBitmaps(3))
      )
    }
    assert(generated(hex("820480")).isRight)
    assertEquals(
      LeiosFetch.decodePrefix(LeiosFetch.State.BlockTxs, hex("820480")),
      Left(LeiosWireError.NoTransactions)
    )
  }

  test("an indefinite-length bitmaps map and transaction list are read by both") {
    // [3, point, {_ 0: 1}] and [4, [_ #6.24(bytes)...]].
    val p = "82" + "1a0005a91e" + "5820" + "07" * 32
    val request = hex("83" + "03" + p + "bf" + "0001" + "ff")
    val tx = tx1Hex
    val answer = hex("82" + "04" + "9f" + "d818" + "58" + "0e" + tx + "ff")
    assert(generated(request).isRight)
    assert(generated(answer).isRight)
    // the codec's request, each bitmap its 8 bytes
    val ours = hex("83" + "03" + p + "bf" + "00" + "48" + "0000000000000001" + "ff")
    assert(LeiosFetch.decodePrefix(LeiosFetch.State.Idle, ours).isRight)
    assertEquals(
      LeiosFetch.decodePrefix(LeiosFetch.State.BlockTxs, answer).map(_._1),
      Right(LeiosFetch.Message.BlockTxs(Vector(hex(tx))))
    )
    // an indefinite-length endorser block map: both take it, the codec as the term it is
    val eb = hex("82" + "02" + "bf" + "5820" + "01" * 32 + "01" + "ff")
    assert(generated(eb).isRight)
    assertEquals(
      LeiosFetch.decodePrefix(LeiosFetch.State.Block, embedded(eb)).map(_._1),
      Right(LeiosFetch.Message.Block(eb.drop(2)))
    )
  }

  test("native decodeNestedCborBytes refuses chunked bytes admitted by the Blueprint reader") {
    // Cardano.Binary.Deserialize.decodeNestedCborBytes delegates to cborg decodeBytes;
    // the native primitive rejects 0x5f even when every chunk is valid CBOR payload bytes.
    // the same transaction as an indefinite-length byte string of two chunks inside the tag
    val chunked =
      hex(
        "82" + "04" + "81" + "d818" + "5f" + "44" + "84a300d9" + "4a" + "01028001800200a0f6f5" + "ff"
      )
    assertEquals(
      LeiosFetch.decodePrefix(LeiosFetch.State.BlockTxs, chunked),
      Left(LeiosWireError.BadTransaction(0))
    )
    assert(generated(chunked).isRight)
  }

  test("an endorser block with no transaction: the Blueprint refuses it, the codec reads it") {
    // the ledger's decoder refuses it once the client has the bytes ("Empty EbReferences are not
    // allowed", cardano-ledger 2db03976 `Endorser.hs:66-69`)
    Vector("8202a0", "8202bfff").foreach { message =>
      assert(generated(hex(message)) match {
        case Left(DecodeError(DecodeError.Kind.NoAlternative(_), _, _, _)) => true
        case _                                                             => false
      })
      assertEquals(
        LeiosFetch.decodePrefix(LeiosFetch.State.Block, embedded(hex(message))).map(_._1),
        Right(LeiosFetch.Message.Block(hex(message).drop(2)))
      )
    }
  }

  test("a transaction that is not tag 24 around bytes is refused by both") {
    val tx = tx1Hex
    val untagged = hex("82" + "04" + "81" + "58" + "0e" + tx) // the old plain byte string
    val wrongTag = hex("82" + "04" + "81" + "d819" + "58" + "0e" + tx)
    val notBytes = hex("82" + "04" + "81" + "d818" + tx)
    Vector(untagged, wrongTag, notBytes).foreach { bytes =>
      assert(
        generated(bytes) match {
          case Left(DecodeError(DecodeError.Kind.NoAlternative(_), _, _, _)) => true
          case _                                                             => false
        },
        bytes.hex
      )
      assertEquals(
        LeiosFetch.decodePrefix(LeiosFetch.State.BlockTxs, bytes),
        Left(LeiosWireError.BadTransaction(0)),
        bytes.hex
      )
    }
  }

  test("the bytes inside tag 24 are not read by the codec, and are by the generated reader") {
    // a CBOR text string where a block transaction belongs: framing is right, the content is not
    val bytes = hex("82" + "04" + "81" + "d818" + "42" + "6161")
    assert(generated(bytes) match {
      case Left(DecodeError(DecodeError.Kind.NoAlternative(_), _, _, _)) => true
      case _                                                             => false
    })
    assertEquals(
      LeiosFetch.decodePrefix(LeiosFetch.State.BlockTxs, bytes).map(_._1),
      Right(LeiosFetch.Message.BlockTxs(Vector(hex("6161"))))
    )
  }

  test("the entry count of an endorser block: the codec bounds its bytes, the CDDL nothing") {
    def eb(n: Int): Bytes =
      hex("82" + "02" + "b9" + f"$n%04x") ++ Bytes.wrap(
        Array
          .tabulate(n)(i => hex("5820").toArray ++ Array.fill[Byte](32)(i.toByte) ++ Array[Byte](1))
          .flatten
      )
    val ok = eb(LeiosFetch.MaxTxsPerEb)
    val over = eb(LeiosFetch.MaxTxsPerEb + 1)
    assert(LeiosFetch.decodePrefix(LeiosFetch.State.Block, embedded(ok)).isRight)
    assert(generated(ok).isRight)
    // `maxTxsPerEb` is the most references `maxEndorserBlockBytesSize` holds: one more is over it
    assertEquals(
      LeiosFetch.decodePrefix(LeiosFetch.State.Block, embedded(over)),
      Left(LeiosWireError.EndorserBlockTooLarge(over.size.toLong - 2, LeiosFetch.MaxEbBytes))
    )
    assert(generated(over).isRight)
  }

  test("the form of fe4cceb9 is read by neither the codec nor the generated reader") {
    val p = written(LeiosFetch.Message.BlockRequest(point)).drop(2).hex
    // [4, point, {0: 1}, [h'a0']]: the point, the bitmaps and a plain transaction
    val old = hex("84" + "04" + p + "a1" + "0001" + "81" + "a0")
    assert(generated(old) match {
      case Left(DecodeError(DecodeError.Kind.NoAlternative(_), _, _, _)) => true
      case _                                                             => false
    })
    // its fields read before its length (`decodeRecordSum`, ouroboros-consensus a65b396b
    // `Ouroboros/Consensus/MiniProtocol/LeiosFetch/Type.hs:282-285`): the point is no list of
    // transactions
    assertEquals(
      LeiosFetch.decodePrefix(LeiosFetch.State.BlockTxs, old),
      Left(LeiosWireError.BadTransaction(0))
    )
  }

  test("what the generated reader refuses: bounds of the word types, an endorser block's later") {
    val p = "82" + "1a0005a91e" + "5820" + "07" * 32
    // a window index beyond uint16, a bitmap beyond uint64, a size beyond uint32
    val wideWindow = hex("83" + "03" + p + "a1" + "1a00010000" + "01")
    val wideBitmap = hex("83" + "03" + p + "a1" + "00" + "c249" + "01" + "00" * 8)
    val wideSize = hex("82" + "02" + "a1" + "5820" + "01" * 32 + "1b0000000100000000")
    // the codec reads an endorser block as a term, and the ledger's decoder refuses a size beyond
    // a `Word32` once the client has the bytes (`decodeWord32`, cardano-ledger 2db03976
    // `Endorser.hs:66-72`)
    assert(generated(wideSize).isLeft)
    assertEquals(
      LeiosFetch.decodePrefix(LeiosFetch.State.Block, embedded(wideSize)).map(_._1),
      Right(LeiosFetch.Message.Block(wideSize.drop(2)))
    )
    Vector(
      LeiosFetch.State.Idle -> wideWindow,
      LeiosFetch.State.Idle -> wideBitmap
    ).foreach { (state, bytes) =>
      assert(
        generated(bytes) match {
          case Left(DecodeError(DecodeError.Kind.NoAlternative(_), _, _, _)) => true
          case _                                                             => false
        },
        bytes.hex
      )
      assert(
        LeiosFetch.decodePrefix(state, bytes) match {
          case Left(LeiosWireError.BadField(_, _)) => true
          case _                                   => false
        },
        bytes.hex
      )
    }
  }

  test("an unknown tag, a wrong arity and trailing bytes are refused by the generated reader") {
    assert(generated(hex("8105")) match {
      case Left(DecodeError(DecodeError.Kind.NoAlternative(_), _, _, _)) => true
      case _                                                             => false
    })
    assert(generated(hex("820000")) match {
      case Left(DecodeError(DecodeError.Kind.NoAlternative(_), _, _, _)) => true
      case _                                                             => false
    })
    assert(generated(hex("8100") ++ hex("00")) match {
      case Left(DecodeError(DecodeError.Kind.Syntax(Cbor.Error.TrailingBytes), _, _, _)) => true
      case _                                                                             => false
    })
    // [4, []] is the form of 0460c5a6; the point and the bitmaps before the list are the older form
    assert(generated(hex("820480")).isRight)
    assert(generated(hex("8404" + "82" + "1a0005a91e" + "5820" + "07" * 32 + "a0" + "80")) match {
      case Left(DecodeError(DecodeError.Kind.NoAlternative(_), _, _, _)) => true
      case _                                                             => false
    })
  }

  test("a hash of other than 32 bytes is refused by both") {
    // `decodeEbHash` is `decodeFixedSized` of `PackedBytes 32` (`Leios/Types.hs:105-106`, 2416493b)
    val bytes = hex("8201821a0005a91e5810" + "07" * 16)
    assert(generated(bytes) match {
      case Left(DecodeError(DecodeError.Kind.NoAlternative(_), _, _, _)) => true
      case _                                                             => false
    })
    assertEquals(
      LeiosFetch.decodePrefix(LeiosFetch.State.Idle, bytes),
      Left(LeiosWireError.BadField(1, xyz.kd5ujc.scarab.protocol.LeiosField.Hash))
    )
  }
end LeiosFetchCddlSuite
