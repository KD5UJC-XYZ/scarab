// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.protocol

import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes

import LeiosFetch.{Message, State, decodePrefix}

class LeiosFetchDecoderSuite extends FunSuite:
  // the era decoders are the ledger's; here every envelope of a known era holds a header
  private given LeiosNotify.AnnouncementReader = _ => Right(())

  private def bs(values: Int*): Bytes = Bytes.wrap(values.map(_.toByte).toArray)
  private def ok[A, E](value: Either[E, A]): A =
    value.fold(error => throw new AssertionError(error.toString), identity)
  private val ebHash = Bytes.wrap(Array.fill[Byte](32)(0x0e))
  private val point = bs(0x82, 0x00, 0x58, 0x20) ++ ebHash
  private val transaction = bs(0xd8, 0x18, 0x41, 0xa0)

  /** A window's bitmap on the wire, its 8 bytes, the last `bits`. */
  private def chunk(bits: Int): Bytes = bs(0x48, 0, 0, 0, 0, 0, 0, 0, bits)

  /** `#6.24(bytes)` of `inner`: an endorser block as `MsgLeiosBlock` carries it, its byte string's
    * head in its shortest form.
    */
  private def embedded(inner: Bytes): Bytes =
    val n = inner.size
    val head =
      if n < 24 then bs(0x40 | n)
      else if n < 256 then bs(0x58, n)
      else if n < 65536 then bs(0x59, n >> 8, n & 0xff)
      else bs(0x5a, n >>> 24, (n >> 16) & 0xff, (n >> 8) & 0xff, n & 0xff)
    bs(0xd8, 0x18) ++ head ++ inner

  test("native decodeBytes refuses chunked payloads and hashes, including empty chunks") {
    Vector(bs(0x5f, 0xff), bs(0x5f, 0x41, 0xa0, 0xff)).foreach { chunked =>
      assertEquals(
        decodePrefix(State.BlockTxs, bs(0x82, 4, 0x81, 0xd8, 0x18) ++ chunked),
        Left(LeiosWireError.BadTransaction(0))
      )
      assertEquals(
        decodePrefix(State.Idle, bs(0x82, 1, 0x82, 0) ++ chunked),
        Left(LeiosWireError.BadField(1, LeiosField.Hash))
      )
      // an endorser block's bytes are not judged by the codec (`decodeSerialisedEndorserBlock`,
      // ouroboros-consensus 3d046fb64e `Leios/Types.hs:472-480`), kept as they came; the byte
      // string around them is cborg's definite `decodeBytes`
      assertEquals(
        decodePrefix(State.Block, bs(0x82, 2) ++ embedded(bs(0xa1) ++ chunked ++ bs(0))).map(_._1),
        Right(Message.Block(bs(0xa1) ++ chunked ++ bs(0)))
      )
      assertEquals(
        decodePrefix(State.Block, bs(0x82, 2, 0xd8, 0x18) ++ chunked),
        Left(LeiosWireError.BadField(2, LeiosField.EndorserBlock))
      )
    }
  }

  test("native non-shortest tag and definite bytes framing preserve the opaque payload") {
    val raw = bs(0x82, 4, 0x81, 0xd9, 0, 0x18, 0x58, 1, 0xa0)
    assertEquals(
      decodePrefix(State.BlockTxs, raw),
      Right(Message.BlockTxs(Vector(bs(0xa0))) -> raw.size)
    )
  }

  test("every valid framing prefix asks for more; complete message leaves trailing bytes") {
    val messages = Vector(
      State.Idle -> (bs(0x82, 1) ++ point),
      State.Idle -> (bs(0x83, 3) ++ point ++ bs(0xbf, 0) ++ chunk(1) ++ bs(0xff)),
      State.Block -> (bs(0x82, 2) ++
        embedded(bs(0xa1, 0x58, 0x20) ++ ebHash ++ bs(0x1a, 0xff, 0xff, 0xff, 0xff))),
      State.BlockTxs -> (bs(0x82, 4, 0x9f) ++ transaction ++ bs(0xff))
    )
    messages.foreach { (state, raw) =>
      (0 until raw.size).foreach { n =>
        assertEquals(
          decodePrefix(state, raw.take(n)),
          Left(LeiosWireError.Incomplete),
          s"${raw.hex}: $n"
        )
      }
      val result = ok(decodePrefix(state, raw))
      assertEquals(result._2, raw.size)
      assertEquals(decodePrefix(state, raw ++ bs(0xff, 0x1c)), Right(result))
    }
  }

  test("declared collection bounds fail before any entry or declared body arrives") {
    // an endorser block's bytes are read whole before their bound is checked, as
    // `decodeNestedCborBytes` reads them (`decodeSerialisedEndorserBlock`, ouroboros-consensus
    // 3d046fb64e `Leios/Types.hs:472-480`): one declared past the bound waits, as one within it
    // does, for the receiving driver's byte limit
    assertEquals(
      decodePrefix(State.Block, bs(0x82, 2, 0xd8, 0x18, 0x5a, 0, 0x09, 0x27, 0xc1)),
      Left(LeiosWireError.Incomplete)
    )
    assertEquals(
      decodePrefix(State.Block, bs(0x82, 2, 0xd8, 0x18, 0x5b, 0x80, 0, 0, 0, 0, 0, 0, 0)),
      Left(LeiosWireError.Incomplete)
    )
    assertEquals(
      decodePrefix(State.BlockTxs, bs(0x82, 4, 0x99, 0x42, 0xf7)),
      Left(LeiosWireError.TooMany(4, LeiosField.Transactions, 17142, 17143))
    )
    assertEquals(
      decodePrefix(State.Idle, bs(0x83, 3) ++ point ++ bs(0xb9, 1, 0x0d)),
      Left(LeiosWireError.TooMany(3, LeiosField.Bitmaps, 268, 269))
    )
    assertEquals(
      decodePrefix(State.Block, bs(0x82, 2) ++ embedded(bs(0xbb, 0x7f, 0xff, 0xff, 0xff))),
      Right(Message.Block(bs(0xbb, 0x7f, 0xff, 0xff, 0xff)) -> 10)
    )
  }

  test("bitmap entry errors precede later truncated fields") {
    val prefix = bs(0x83, 3) ++ point
    assertEquals(
      decodePrefix(State.Idle, prefix ++ bs(0xa2, 0) ++ chunk(0)),
      Left(LeiosWireError.ZeroBitmap(3, 0))
    )
    assertEquals(
      decodePrefix(State.Idle, prefix ++ bs(0xbf, 0x19, 1, 0x0c)),
      Left(LeiosWireError.BitmapWindowOutOfRange(3, 268, 268))
    )
    assertEquals(
      decodePrefix(State.Idle, prefix ++ bs(0xa3, 1) ++ chunk(1) ++ bs(1)),
      Left(LeiosWireError.BitmapWindowsNotAscending(3, 1))
    )
    // An out-of-range window wins over a zero bitmap, as `decodeSizedNEIntMap` reads the window
    // first (ouroboros-consensus a65b396b `Util/SparseBitmap.hs:207-219, 295-306`).
    assertEquals(
      decodePrefix(State.Idle, prefix ++ bs(0xa1, 0x19, 1, 0x0c) ++ chunk(0)),
      Left(LeiosWireError.BitmapWindowOutOfRange(3, 268, 268))
    )
    // A bitmap of another length is refused once its bytes are in.
    assertEquals(
      decodePrefix(State.Idle, prefix ++ bs(0xa1, 0, 0x41, 1)),
      Left(LeiosWireError.BitmapNotEightBytes(3, 0, 1))
    )
  }

  test("a record's length is checked after its fields, an indefinite one closed by its break") {
    // `decodeRecordSum` (ouroboros-consensus a65b396b
    // `Ouroboros/Consensus/MiniProtocol/LeiosFetch/Type.hs:282-285`; cardano-ledger cf400247
    // `libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:116-140`): the key, then the
    // fields, then the length (`matchSize`) or the break
    assertEquals(decodePrefix(State.Idle, bs(0x81, 1)), Left(LeiosWireError.Incomplete))
    assertEquals(
      decodePrefix(State.Idle, bs(0x81, 1) ++ point),
      Left(LeiosWireError.WrongArity(1, 1, 0))
    )
    assertEquals(decodePrefix(State.Idle, bs(0x82, 0)), Left(LeiosWireError.WrongArity(0, 0, 1)))
    assertEquals(decodePrefix(State.Idle, bs(0x9f, 0, 0xff)), Right((Message.Done, 3)))
    assertEquals(
      decodePrefix(State.Idle, bs(0x9f, 1) ++ point ++ bs(0xff)).map(_._2),
      Right(point.size + 3)
    )
    assertEquals(
      decodePrefix(State.Idle, bs(0x9f, 0, 0x00, 0xff)),
      Left(LeiosWireError.ExcessTerms(0))
    )
    assertEquals(decodePrefix(State.Idle, bs(0x82, 2)), Left(LeiosWireError.NotAdmitted(2)))
    assertEquals(
      decodePrefix(State.Block, bs(0x82, 0x1a, 0, 1, 0, 0)),
      Left(LeiosWireError.UnknownTag(BigInt(65536)))
    )
    // `decodeRecordNamed` of the point (ouroboros-consensus a65b396b `Leios/Types.hs:232-235`)
    // reads its two fields first, then matches a definite length or reads an indefinite list's
    // break: a list of one holding both fields is refused after them, an indefinite point is a
    // point (the reference's "an indefinite point", `Test/Consensus/Leios/LeiosNotify/Codec.hs:73-78`),
    // and an indefinite point with a third item is refused
    val fields = bs(0) ++ bs(0x58, 0x20) ++ ebHash
    assertEquals(
      decodePrefix(State.Idle, bs(0x82, 1, 0x81) ++ fields),
      Left(LeiosWireError.BadField(1, LeiosField.Point))
    )
    val indefinite = bs(0x82, 1, 0x9f) ++ fields ++ bs(0xff)
    assertEquals(
      decodePrefix(State.Idle, indefinite),
      Right(
        (
          Message.BlockRequest(EbPoint(ok(LeiosWord.Word64.from(0)), EbHash.fromBytes(ebHash))),
          indefinite.size
        )
      )
    )
    assertEquals(
      decodePrefix(State.Idle, bs(0x82, 1, 0x9f) ++ fields ++ bs(0, 0xff)),
      Left(LeiosWireError.BadField(1, LeiosField.Point))
    )
    assertEquals(decodePrefix(State.Idle, bs(0x82, 1, 0x82, 0)), Left(LeiosWireError.Incomplete))
  }

  test("indefinite bound checks inspect break before refusing the next entry") {
    val items =
      Bytes.wrap(Array.fill(LeiosFetch.MaxTxsPerEb)(Array[Byte](0xd8.toByte, 0x18, 0x40)).flatten)
    val prefix = bs(0x82, 4, 0x9f) ++ items
    assertEquals(decodePrefix(State.BlockTxs, prefix), Left(LeiosWireError.Incomplete))
    assertEquals(ok(decodePrefix(State.BlockTxs, prefix ++ bs(0xff)))._2, prefix.size + 1)
    assertEquals(
      decodePrefix(State.BlockTxs, prefix ++ bs(0xd8)),
      Left(LeiosWireError.TooMany(4, LeiosField.Transactions, 17142, 17143))
    )
  }

  test(
    "an invalid announcement wrapper is refused before scanning its contents, on a small stack"
  ) {
    // The reference reads the hard-fork wrapper before the opaque header bytes. A malformed
    // wrapper is refused immediately, including when its contents are incomplete or deeply nested.
    val deep = Bytes.wrap(Array.fill[Byte](30000)(0x81.toByte) :+ 0.toByte)
    val wide = bs(0x9f) ++ Bytes.wrap(Array.fill[Byte](70000)(0)) ++ bs(0xff)
    val result = new CompletableFuture[Either[Throwable, Vector[Either[LeiosWireError, Int]]]]()
    val thread = new Thread(
      null,
      () => {
        try
          result.complete(
            Right(
              Vector(deep, wide, bs(0x9f), bs(0x82, 0x08), bs(0x82, 0x07, 0xd7)).map(item =>
                LeiosNotify
                  .decodePrefix(LeiosNotify.State.Busy, bs(0x82, 0x04) ++ item)
                  .map(_._2)
              )
            )
          )
        catch case error: Throwable => result.complete(Left(error))
        ()
      },
      "leios-notify-small-stack",
      256 * 1024
    )
    thread.start()
    try
      val decoded = result.get(30, TimeUnit.SECONDS)
      assertEquals(
        decoded,
        Right(Vector.fill(5)(Left(LeiosWireError.BadField(4, LeiosField.Header))))
      )
    finally thread.join()
    // the decoder has no bound of its own; the receiving driver applies the state's
    // (`byteLimitsLeiosNotify`, 1,536 bytes in Busy at ouroboros-consensus a65b396b
    // `Ouroboros/Consensus/MiniProtocol/LeiosNotify/Type.hs:203-210`)
    assertEquals(LeiosNotify.byteLimit(LeiosNotify.State.Busy), Some(1536))
    assertEquals(LeiosNotify.byteLimit(LeiosNotify.State.Done), None)
  }

  test("maximum-width list decoding uses a 256 KiB stack") {
    val message = Message.BlockTxs(Vector.fill(LeiosFetch.MaxTxsPerEb)(bs(0)))
    val raw = ok(LeiosFetch.encode(message))
    val result = new CompletableFuture[Either[Throwable, Either[LeiosWireError, (Message, Int)]]]()
    val thread = new Thread(
      null,
      () => {
        try result.complete(Right(decodePrefix(State.BlockTxs, raw)))
        catch case error: Throwable => result.complete(Left(error))
        ()
      },
      "leios-fetch-small-stack",
      256 * 1024
    )
    thread.start()
    try
      val actual = result.get(30, TimeUnit.SECONDS)
      assertEquals(actual, Right(Right(message -> raw.size)))
    finally thread.join()
  }

  test("native pure encoders do not apply receiver byte limits or the generic CBOR one-MiB cap") {
    val payload = Bytes.wrap(Array.fill[Byte](1048577)(0x5a))
    val slot = ok(LeiosWord.Word64.from(0))
    val size = ok(LeiosWord.Word32.from(0))
    val eb = LeiosEbBytes.of(Vector(LeiosTxHash.fromBytes(payload) -> size))
    val messages = Vector(
      State.Idle -> Message.BlockRequest(EbPoint(slot, EbHash.fromBytes(payload))),
      State.Block -> Message.Block(eb),
      State.BlockTxs -> Message.BlockTxs(Vector(payload))
    )
    // the decoder reads a hash of 32 bytes only, and an endorser block of at most
    // `maxEndorserBlockBytesSize` bytes, so the first two are refused there
    val decoded = Vector(
      Left(LeiosWireError.BadField(1, LeiosField.Hash)),
      Left(LeiosWireError.EndorserBlockTooLarge(eb.size.toLong, LeiosFetch.MaxEbBytes))
    )
    messages.zip(decoded.map(Some(_)) :+ None).foreach { case ((state, message), refusal) =>
      val encoded = ok(LeiosFetch.encode(message))
      assert(encoded.size > 1048576)
      assertEquals(decodePrefix(state, encoded), refusal.getOrElse(Right(message -> encoded.size)))
    }
    // Pinned encodeLeiosTx (consensus 7b239a16) with cardano-binary 1.9.1.0/cborg 0.2.10.0:
    // remove the message/list framing and compare the entire native tag-24 encoding.
    val txEncoding = ok(LeiosFetch.encode(Message.BlockTxs(Vector(payload)))).drop(3)
    val digest = java.security.MessageDigest.getInstance("SHA-256").digest(txEncoding.toArray)
    assertEquals(
      Bytes.wrap(digest).hex,
      "5c64a6dff9bbb0ffd5544d1cb695ccef70c791f230f7e9e2de335b4877056abe"
    )
  }

  test("native encoders write empty and over-bound collections and unchecked bitmap pairs") {
    val slot = ok(LeiosWord.Word64.from(0))
    val p = EbPoint(slot, EbHash.fromBytes(Bytes.empty))
    val zero = TxBitmaps(Vector(ok(LeiosWord.Word16.from(5)) -> slot))
    assertEquals(
      LeiosFetch.encode(Message.BlockTxsRequest(p, zero)),
      Right(bs(0x83, 3, 0x82, 0, 0x40, 0xbf, 5) ++ chunk(0) ++ bs(0xff))
    )
    Vector(
      Vector(268 -> 1) -> (bs(0xbf, 0x19, 1, 0x0c) ++ chunk(1) ++ bs(0xff)),
      Vector(3 -> 1, 2 -> 1) -> (bs(0xbf, 3) ++ chunk(1) ++ bs(2) ++ chunk(1) ++ bs(0xff))
    ).foreach { (pairs, native) =>
      val bitmaps = TxBitmaps(pairs.map { (window, bitmap) =>
        ok(LeiosWord.Word16.from(window)) -> ok(LeiosWord.Word64.from(bitmap))
      })
      assertEquals(ok(LeiosFetch.encode(Message.BlockTxsRequest(p, bitmaps))).drop(5), native)
    }
    // an endorser block is written inside tag 24 as it is given, whatever it holds
    // (`encodeNestedCborBytes`)
    val repeated = LeiosEbBytes.of(
      Vector.fill(LeiosFetch.MaxTxsPerEb + 1)(
        LeiosTxHash.fromBytes(Bytes.empty) -> ok(LeiosWord.Word32.from(0))
      )
    )
    val encoded = ok(LeiosFetch.encode(Message.Block(repeated)))
    assertEquals(encoded, bs(0x82, 2) ++ embedded(repeated))
    assertEquals(encoded.take(10), bs(0x82, 2, 0xd8, 0x18, 0x59, 0x85, 0xf1, 0xb9, 0x42, 0xf7))
    assertEquals(decodePrefix(State.Block, encoded), Right(Message.Block(repeated) -> encoded.size))
  }

  test("reference byte policy is separate for each receiving state") {
    assertEquals(LeiosFetch.byteLimit(State.Idle), Some(65535))
    assertEquals(LeiosFetch.byteLimit(State.Block), Some(600010))
    assertEquals(LeiosFetch.byteLimit(State.BlockTxs), Some(550000))
    assertEquals(LeiosFetch.byteLimit(State.Done), None)
  }
