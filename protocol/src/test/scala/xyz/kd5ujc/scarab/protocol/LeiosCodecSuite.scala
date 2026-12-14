// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.protocol

import xyz.kd5ujc.scarab.crypto.bls.{BlsError, CborFault, SeatId, Seed, SecretKey, Vote}
import xyz.kd5ujc.scarab.codec.Bytes
import munit.ScalaCheckSuite
import org.scalacheck.Prop.forAll
import org.scalacheck.Gen

import LeiosWord.{Word16, Word32, Word64}

/** Round trips and malformed input for the LeiosNotify and LeiosFetch codecs. */
class LeiosCodecSuite extends ScalaCheckSuite:
  // the era decoders are the ledger's; here every envelope of a known era holds a header
  private given LeiosNotify.AnnouncementReader = _ => Right(())

  private def bs(xs: Int*): Bytes = Bytes.wrap(xs.map(_.toByte).toArray)
  private def ok[A, E](e: Either[E, A]): A =
    e.fold(x => throw new AssertionError(x.toString), identity)
  private def hash(n: Int): EbHash =
    EbHash.fromBytes(Bytes.wrap(Array.fill[Byte](32)(n.toByte)))

  private def txHash(n: Int): LeiosTxHash = LeiosTxHash.fromBytes(hash(n).bytes)
  private def word16(value: BigInt): Word16 = ok(Word16.from(value))
  private def word32(value: BigInt): Word32 = ok(Word32.from(value))
  private def word64(value: BigInt): Word64 = ok(Word64.from(value))
  private def bitmaps(windows: Vector[(Int, BigInt)]): TxBitmaps =
    TxBitmaps(windows.map((window, bits) => word16(window) -> word64(bits)))

  private lazy val sk: SecretKey =
    ok(
      SecretKey.generate(
        ok(Seed.fromBytes(Bytes.wrap(Array.tabulate[Byte](32)(i => (i + 3).toByte))))
      )
    )
  private def vote(seat: Int, n: Int): Vote =
    ok(
      Vote.sign(
        sk,
        ok(SeatId.fromInt(seat)),
        xyz.kd5ujc.scarab.crypto.bls.RbHash
          .fromBytes(Bytes.wrap(Array.fill[Byte](32)(n.toByte)))
          .get
      )
    )

  private val genPoint: Gen[EbPoint] =
    for
      slot <- Gen.choose(0L, Long.MaxValue)
      h <- Gen.choose(0, 255)
    yield EbPoint(word64(slot), hash(h))
  // what the reference accepts: at least one window, ascending, below 268, none of them zero
  private val genBitmaps: Gen[TxBitmaps] =
    Gen
      .nonEmptyListOf(
        Gen.zip(Gen.choose(0, LeiosFetch.MaxBitmapEntries - 1), Gen.choose(1L, Long.MaxValue))
      )
      .map { xs =>
        bitmaps(xs.sortBy(_._1).distinctBy(_._1).map((w, b) => w -> BigInt(b)).toVector)
      }

  private def notifyRoundTrip(state: LeiosNotify.State, m: LeiosNotify.Message): Unit =
    val bytes = ok(LeiosNotify.encode(m))
    assertEquals(LeiosNotify.decodePrefix(state, bytes), Right((m, bytes.size)))
    assert(LeiosNotify.next(state, m).isDefined)

  test("LeiosNotify: every message round-trips in the state that admits it") {
    import LeiosNotify.*
    notifyRoundTrip(State.Idle, Message.RequestNext)
    notifyRoundTrip(State.Idle, Message.Quit)
    notifyRoundTrip(State.Busy, Message.Canceled)
    notifyRoundTrip(State.Quit, Message.Done)
    notifyRoundTrip(State.Busy, Message.BlockOffer(EbPoint(word64(77), hash(1)), word32(123456)))
    notifyRoundTrip(State.Busy, Message.BlockTxsOffer(EbPoint(word64(77), hash(1))))
    val vs = Vector(vote(1, 1), vote(2, 1), vote(900, 2))
    val raw = vs.map(_.encode)
    notifyRoundTrip(State.Busy, Message.Votes(vs, raw))
    // an announcement carries a header envelope verbatim
    val header = bs(0x82, 0x07, 0xd8, 0x18, 0x42, 0xab, 0xcd)
    notifyRoundTrip(State.Busy, Message.BlockAnnouncement(header))
  }

  property("LeiosNotify offers round-trip") {
    forAll(genPoint, Gen.choose(0L, 0xffffffffL)) { (p, size) =>
      notifyRoundTrip(LeiosNotify.State.Busy, LeiosNotify.Message.BlockOffer(p, word32(size)))
      notifyRoundTrip(LeiosNotify.State.Busy, LeiosNotify.Message.BlockTxsOffer(p))
    }
  }

  test("LeiosNotify: messages outside their state are refused, with the tag") {
    import LeiosNotify.*
    val request = ok(encode(Message.RequestNext))
    assertEquals(decodePrefix(State.Busy, request), Left(LeiosWireError.NotAdmitted(3)))
    assertEquals(decodePrefix(State.Quit, request), Left(LeiosWireError.NotAdmitted(3)))
    assertEquals(decodePrefix(State.Done, request), Left(LeiosWireError.NotAdmitted(3)))
    assertEquals(
      decodePrefix(State.Idle, bs(0x81, 0x09)),
      Left(LeiosWireError.UnknownTag(BigInt(9)))
    )
    assertEquals(next(State.Idle, Message.Done), None)
    assertEquals(next(State.Busy, Message.RequestNext), None)
  }

  test("LeiosNotify: incomplete input asks for more, at every prefix length") {
    import LeiosNotify.*
    val bytes = ok(encode(Message.BlockOffer(EbPoint(word64(5), hash(3)), word32(9))))
    (0 until bytes.size).foreach { n =>
      assertEquals(
        decodePrefix(State.Busy, bytes.take(n)),
        Left(LeiosWireError.Incomplete),
        s"prefix $n"
      )
    }
    // two messages back to back: the first is consumed alone
    val twice = bytes ++ bytes
    assertEquals(decodePrefix(State.Busy, twice).map(_._2), Right(bytes.size))
  }

  test("LeiosNotify: malformed shapes are typed errors") {
    import LeiosNotify.*
    // `decodeListLen` then `decodeWord`: a list of no items still has its key read next
    assertEquals(decodePrefix(State.Busy, bs(0x80)), Left(LeiosWireError.Incomplete))
    assertEquals(
      decodePrefix(State.Idle, bs(0x80, 0x03)),
      Left(LeiosWireError.WrongArity(3, 0, -1))
    )
    assertEquals(decodePrefix(State.Busy, bs(0x01)), Left(LeiosWireError.NotAnArray))
    assertEquals(
      decodePrefix(State.Idle, bs(0x82, 0x03, 0x00)),
      Left(LeiosWireError.WrongArity(3, 0, 1))
    )
    // size above 32 bits
    val bigSize =
      bs(0x83, 0x05, 0x82, 0x01, 0x58, 32) ++ Bytes.wrap(new Array[Byte](32)) ++ bs(0x1b, 0, 0, 0,
        1, 0, 0, 0, 0)
    assertEquals(
      decodePrefix(State.Busy, bigSize),
      Left(LeiosWireError.BadField(5, LeiosField.Word32))
    )
    // a vote list that is not a list
    assertEquals(
      decodePrefix(State.Busy, bs(0x82, 0x07, 0x01)),
      Left(LeiosWireError.BadField(7, LeiosField.Votes))
    )
  }

  test("LeiosNotify: a vote that fails strict decoding names its index and the reason") {
    import LeiosNotify.*
    val good = vote(1, 1).encode
    val bad = bs(0x83, 0x01, 0x02, 0x03)
    val message = bs(0x82, 0x07, 0x82) ++ good ++ bad
    decodePrefix(State.Busy, message) match
      case Left(LeiosWireError.BadVote(1, _: BlsError)) => ()
      case other                                        => fail(other.toString)
  }

  test(
    "LeiosNotify: votes are a list of 1 to 16, definite or indefinite, as rc-2026w49 reads them"
  ) {
    import LeiosNotify.*
    // `decodeListUpTo "MsgLeiosVotes" maxLeiosVotesPerMessage`, then non-empty (ouroboros-consensus
    // a65b396b `Ouroboros/Consensus/MiniProtocol/LeiosNotify/Type.hs:349-353`;
    // `Ouroboros/Consensus/Util/CBOR.hs:340-365`)
    def votes(n: Int): Vector[Bytes] = (1 to n).map(i => vote(i, i).encode).toVector
    val sixteen = votes(16)
    val seventeen = votes(17)
    def raw(input: Bytes) = decodePrefix(State.Busy, input).map {
      case (Message.Votes(_, raw), _) => raw
      case (other, _)                 => fail(other.toString)
    }
    // sixteen, definite or indefinite
    assertEquals(raw(bs(0x82, 0x07, 0x90) ++ sixteen.reduce(_ ++ _)), Right(sixteen))
    assertEquals(raw(bs(0x82, 0x07, 0x9f) ++ sixteen.reduce(_ ++ _) ++ bs(0xff)), Right(sixteen))
    // seventeen: a definite list refused on its length, before its first vote; an indefinite one
    // on reaching the seventeenth
    assertEquals(
      decodePrefix(State.Busy, bs(0x82, 0x07, 0x91)),
      Left(LeiosWireError.TooMany(7, LeiosField.Votes, 16, 17))
    )
    assertEquals(
      decodePrefix(State.Busy, bs(0x82, 0x07, 0x9f) ++ seventeen.reduce(_ ++ _) ++ bs(0xff)),
      Left(LeiosWireError.TooMany(7, LeiosField.Votes, 16, 17))
    )
    // none
    assertEquals(decodePrefix(State.Busy, bs(0x82, 0x07, 0x80)), Left(LeiosWireError.NoVotes))
    assertEquals(decodePrefix(State.Busy, bs(0x82, 0x07, 0x9f, 0xff)), Left(LeiosWireError.NoVotes))
  }

  test("LeiosNotify: a frame is read as decodeRecordSum reads it, its length after its fields") {
    import LeiosNotify.*
    // ouroboros-consensus a65b396b `Ouroboros/Consensus/MiniProtocol/LeiosNotify/Type.hs:250-255`;
    // cardano-ledger cf400247 `libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:116-140`
    val one = vote(1, 1).encode
    // an indefinite frame closed by its break
    assertEquals(decodePrefix(State.Idle, bs(0x9f, 0x03, 0xff)), Right((Message.RequestNext, 3)))
    assertEquals(
      decodePrefix(State.Busy, bs(0x9f, 0x07, 0x81) ++ one ++ bs(0xff)).map(_._2),
      Right(one.size + 4)
    )
    // one with a term past its fields: refused at that term
    assertEquals(
      decodePrefix(State.Idle, bs(0x9f, 0x03, 0x00, 0xff)),
      Left(LeiosWireError.ExcessTerms(3))
    )
    // its break not arrived yet: more is needed
    assertEquals(decodePrefix(State.Idle, bs(0x9f, 0x03)), Left(LeiosWireError.Incomplete))
    // a definite frame's wrong length is refused after its fields, so a field's own refusal comes
    // first
    assertEquals(
      decodePrefix(State.Busy, bs(0x83, 0x07, 0x81) ++ one),
      Left(LeiosWireError.WrongArity(7, 1, 2))
    )
    assertEquals(
      decodePrefix(State.Busy, bs(0x83, 0x07, 0x80)),
      Left(LeiosWireError.NoVotes)
    )
  }

  test("LeiosNotify: a reply is bounded at 1,536 bytes in Busy, 65,535 in Idle and Quit") {
    // `byteLimitsLeiosNotify` (ouroboros-consensus a65b396b
    // `Ouroboros/Consensus/MiniProtocol/LeiosNotify/Type.hs:193-210`)
    assertEquals(LeiosNotify.byteLimit(LeiosNotify.State.Busy), Some(1536))
    assertEquals(LeiosNotify.byteLimit(LeiosNotify.State.Idle), Some(65535))
    assertEquals(LeiosNotify.byteLimit(LeiosNotify.State.Quit), Some(65535))
    assertEquals(LeiosNotify.byteLimit(LeiosNotify.State.Done), None)
  }

  test("LeiosNotify: a vote's hash is checked before reading its seat or signature") {
    import LeiosNotify.*
    Vector(31, 33).foreach { size =>
      val prefix = bs(0x82, 0x07, 0x81, 0x83, 0x58, size) ++
        Bytes.wrap(Array.fill[Byte](size)(0))
      val expected = Left(
        LeiosWireError.BadVote(0, BlsError.MalformedCbor(CborFault.HashNotThirtyTwoBytes(size)))
      )
      assertEquals(decodePrefix(State.Busy, prefix), expected)
      assertEquals(decodePrefix(State.Busy, prefix ++ bs(0xf6)), expected)
    }
  }

  test("LeiosNotify: encoding rebuilds the announcement wrapper and keeps the header bytes") {
    import LeiosNotify.*
    // Nonminimal array, era, tag and byte-string heads are accepted by the reference.
    // Its encoder rebuilds those heads but keeps the signed header's original bytes.
    val rawHeader = bs(0x18, 0x00)
    val wide = bs(0x98, 0x02, 0x18, 0x07, 0xd9, 0x00, 0x18, 0x58, 0x02) ++ rawHeader
    val canonical = bs(0x82, 0x07, 0xd8, 0x18, 0x42) ++ rawHeader
    val message = ok(decodePrefix(State.Busy, bs(0x82, 0x04) ++ wide))._1
    assertEquals(message, Message.BlockAnnouncement(wide))
    assertEquals(encode(message), Right(bs(0x82, 0x04) ++ canonical))
  }

  test(
    "LeiosNotify: a vote as `decodeLeiosVote` reads it: any head width, the identity signature"
  ) {
    import LeiosNotify.*
    val v = vote(1, 1)
    // the seat written in two bytes: `decodeWord16` takes any width (`LeiosDemoTypes.hs:1379-1390`,
    // ouroboros-consensus 2416493b)
    val wide =
      bs(0x83, 0x58, 0x20) ++ v.announcingRbHash.bytes ++ bs(0x19, 0x00, 0x01, 0x58, 0x30) ++
        v.signature.bytes
    decodePrefix(State.Busy, bs(0x82, 0x07, 0x81) ++ wide) match
      case Right((message @ Message.Votes(Vector(decoded), Vector(raw)), _)) =>
        assertEquals(decoded, v)
        assertEquals(raw, wide)
        // encoding writes the vote from its fields, the seat in one byte, as `encodeLeiosVote`
        // does (ouroboros-consensus a65b396b `Leios/Types.hs:274-279`); the raw bytes are not sent
        val minimal =
          bs(0x83, 0x58, 0x20) ++ v.announcingRbHash.bytes ++ bs(0x01, 0x58, 0x30) ++
            v.signature.bytes
        assertEquals(encode(message), Right(bs(0x82, 0x07, 0x81) ++ minimal))
      case other => fail(other.toString)
    // the identity signature decodes, as `rawDecodeFixedSized` decodes it
    val identity = bs(0xc0) ++ Bytes.wrap(new Array[Byte](47))
    val withIdentity =
      bs(0x83, 0x58, 0x20) ++ v.announcingRbHash.bytes ++ bs(0x01, 0x58, 0x30) ++ identity
    assert(decodePrefix(State.Busy, bs(0x82, 0x07, 0x81) ++ withIdentity).isRight)
    // an indefinite vote is a vote, `decodeRecordNamed` reading its three fields and then its
    // break (ouroboros-consensus a65b396b `Leios/Types.hs:281-284`; the reference's "an indefinite
    // vote", `Test/Consensus/Leios/LeiosNotify/Codec.hs:79-81`), its raw bytes the whole item
    val indefinite = bs(0x9f) ++ wide.drop(1) ++ bs(0xff)
    decodePrefix(State.Busy, bs(0x82, 0x07, 0x81) ++ indefinite) match
      case Right((Message.Votes(Vector(decoded), Vector(raw)), _)) =>
        assertEquals(decoded, v)
        assertEquals(raw, indefinite)
      case other => fail(other.toString)
    // an indefinite vote with a fourth item, a definite one of two holding three fields, a hash of
    // 31 bytes, a seat over 16 bits are refused
    val extra = bs(0x9f) ++ wide.drop(1) ++ bs(0x00, 0xff)
    val shortList = bs(0x82) ++ wide.drop(1)
    val shortHash =
      bs(0x83, 0x58, 0x1f) ++ v.announcingRbHash.bytes.drop(1) ++ bs(0x01, 0x58, 0x30) ++
        v.signature.bytes
    val wideSeat =
      bs(0x83, 0x58, 0x20) ++ v.announcingRbHash.bytes ++ bs(0x1a, 0, 1, 0, 0, 0x58, 0x30) ++
        v.signature.bytes
    Vector(extra, shortList, shortHash, wideSeat).foreach { bad =>
      decodePrefix(State.Busy, bs(0x82, 0x07, 0x81) ++ bad) match
        case Left(LeiosWireError.BadVote(0, _)) => ()
        case other                              => fail(s"${bad.hex}: $other")
    }
  }

  test("LeiosNotify: an announcement is a header envelope of one of the eras") {
    import LeiosNotify.*
    // `[7, #6.24(h'00')]`: the Dijkstra envelope is read; its header is kept as it came
    val dijkstra = bs(0x82, 0x07, 0xd8, 0x18, 0x41, 0x00)
    assertEquals(
      decodePrefix(State.Busy, bs(0x82, 0x04) ++ dijkstra).map(_._1),
      Right(Message.BlockAnnouncement(dijkstra))
    )
    // no envelope, or an era index past Dijkstra
    Vector(bs(0x41, 0x00), bs(0x82, 0x09, 0x41, 0x00)).foreach { bad =>
      assertEquals(
        decodePrefix(State.Busy, bs(0x82, 0x04) ++ bad),
        Left(LeiosWireError.BadField(4, LeiosField.Header)),
        bad.hex
      )
    }
  }

  test("LeiosNotify: the reader's refusal of an announced header fails the message, typed") {
    import LeiosNotify.*
    val refusing: AnnouncementReader = _ => Left(LeiosCodecSuite.NotAHeader)
    val dijkstra = bs(0x82, 0x07, 0xd8, 0x18, 0x41, 0x00)
    assertEquals(
      decodePrefix(State.Busy, bs(0x82, 0x04) ++ dijkstra)(using refusing),
      Left(LeiosWireError.UndecodableAnnouncement(LeiosCodecSuite.NotAHeader))
    )
    // the reader is not asked about an envelope of no era
    assertEquals(
      decodePrefix(State.Busy, bs(0x82, 0x04, 0x82, 0x09, 0x41, 0x00))(using refusing),
      Left(LeiosWireError.BadField(4, LeiosField.Header))
    )
  }

  test("LeiosNotify: a point as `decodeLeiosPoint` reads it, in both messages that carry one") {
    import LeiosNotify.*
    val h = Bytes.wrap(Array.fill[Byte](32)(3))
    // `decodeRecordNamed` of two fields, a `Word64` slot of any width and a 32-byte hash
    // (ouroboros-consensus a65b396b `Leios/Types.hs:232-235`)
    val wideSlot = bs(0x82, 0x1b, 0, 0, 0, 0, 0, 0, 0, 5, 0x58, 0x20) ++ h
    assertEquals(
      decodePrefix(State.Busy, bs(0x82, 0x06) ++ wideSlot).map(_._1),
      Right(Message.BlockTxsOffer(EbPoint(word64(5), EbHash.fromBytes(h))))
    )
    val indefinite = bs(0x9f, 0x05, 0x58, 0x20) ++ h ++ bs(0xff)
    val shortHash = bs(0x82, 0x05, 0x58, 0x1f) ++ h.drop(1)
    val chunkedHash = bs(0x82, 0x05, 0x5f, 0x50) ++ h.take(16) ++ bs(0x50) ++ h.drop(16) ++ bs(0xff)
    // an indefinite point is a point, in a body's offer and a closure's alike (the reference's "an
    // indefinite point", `Test/Consensus/Leios/LeiosNotify/Codec.hs:73-78`, ouroboros-consensus
    // a65b396b); one with a third item is refused once its two fields are read
    assertEquals(
      decodePrefix(State.Busy, bs(0x82, 0x06) ++ indefinite).map(_._1),
      Right(Message.BlockTxsOffer(EbPoint(word64(5), EbHash.fromBytes(h))))
    )
    assertEquals(
      decodePrefix(State.Busy, bs(0x83, 0x05) ++ indefinite ++ bs(0x09)).map(_._1),
      Right(Message.BlockOffer(EbPoint(word64(5), EbHash.fromBytes(h)), word32(9)))
    )
    assertEquals(
      decodePrefix(State.Busy, bs(0x82, 0x06, 0x9f, 0x05, 0x58, 0x20) ++ h ++ bs(0x00, 0xff)),
      Left(LeiosWireError.BadField(6, LeiosField.Point))
    )
    Vector(shortHash, chunkedHash).foreach { bad =>
      assertEquals(
        decodePrefix(State.Busy, bs(0x83, 0x05) ++ bad ++ bs(0x01)),
        Left(LeiosWireError.BadField(5, LeiosField.Hash)),
        bad.hex
      )
    }
  }

  test("LeiosFetch: every message round-trips in the state that admits it") {
    import LeiosFetch.*
    def rt(state: State, m: Message): Unit =
      val bytes = ok(encode(m))
      assertEquals(decodePrefix(state, bytes), Right((m, bytes.size)))
      assert(next(state, m).isDefined)
    val p = EbPoint(word64(42), hash(7))
    rt(State.Idle, Message.Done)
    rt(State.Idle, Message.BlockRequest(p))
    rt(
      State.Idle,
      Message.BlockTxsRequest(p, bitmaps(Vector(0 -> BigInt(1), 3 -> (BigInt(1) << 63))))
    )
    rt(
      State.Block,
      Message.Block(
        LeiosEbBytes.of(Vector(txHash(1) -> word32(100), txHash(2) -> word32(0xffffffffL)))
      )
    )
    rt(State.BlockTxs, Message.BlockTxs(Vector(bs(0x81, 0x01), bs(0x01))))
  }

  property("LeiosFetch requests round-trip") {
    forAll(genPoint, genBitmaps) { (p, b) =>
      val m = LeiosFetch.Message.BlockTxsRequest(p, b)
      val bytes = ok(LeiosFetch.encode(m))
      assertEquals(LeiosFetch.decodePrefix(LeiosFetch.State.Idle, bytes), Right((m, bytes.size)))
    }
  }

  test("LeiosFetch: an indefinite-length and a definite bitmaps map are both accepted") {
    import LeiosFetch.*
    val p = ok(encode(Message.BlockRequest(EbPoint(word64(1), hash(9))))).drop(2) // the point item
    val chunk = bs(0x48, 0, 0, 0, 0, 0, 0, 0, 0x05)
    val expected =
      Right(Message.BlockTxsRequest(EbPoint(word64(1), hash(9)), bitmaps(Vector(0 -> BigInt(5)))))
    assertEquals(
      decodePrefix(State.Idle, bs(0x83, 0x03) ++ p ++ bs(0xbf, 0x00) ++ chunk ++ bs(0xff))
        .map(_._1),
      expected
    )
    assertEquals(
      decodePrefix(State.Idle, bs(0x83, 0x03) ++ p ++ bs(0xa1, 0x00) ++ chunk).map(_._1),
      expected
    )
  }

  test("LeiosFetch: the CDDL's two examples of txs_bitmap (consensus#2541)") {
    import LeiosFetch.*
    // ouroboros-consensus a65b396b leiosFetch.cddl:43-45: chunk 0 naming txs 0 to 2 is
    // 0xe0_00_00_00_00_00_00_00, and chunk 267 naming all its 54 valid txs (17088 to 17141) is
    // 0xff_ff_ff_ff_ff_ff_fc_00
    val p = EbPoint(word64(1), hash(9))
    val first = bitmaps(Vector(0 -> (BigInt(0xe0) << 56)))
    val last = bitmaps(Vector(267 -> (BigInt("fffffffffffffc00", 16))))
    val point = ok(encode(Message.BlockRequest(p))).drop(2)
    assertEquals(
      ok(encode(Message.BlockTxsRequest(p, first))),
      bs(0x83, 0x03) ++ point ++ bs(0xbf, 0x00, 0x48, 0xe0, 0, 0, 0, 0, 0, 0, 0, 0xff)
    )
    assertEquals(
      ok(encode(Message.BlockTxsRequest(p, last))),
      bs(0x83, 0x03) ++ point ++
        bs(0xbf, 0x19, 0x01, 0x0b, 0x48, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xfc, 0x00, 0xff)
    )
    def offsets(b: TxBitmaps): Vector[Int] =
      b.windows.flatMap((w, bits) =>
        (0 until 64).filter(i => bits.toBigInt.testBit(63 - i)).map(64 * w.toInt + _)
      )
    assertEquals(offsets(first), Vector(0, 1, 2))
    assertEquals(offsets(last), (17088 to 17141).toVector)
    Vector(first, last).foreach { b =>
      val bytes = ok(encode(Message.BlockTxsRequest(p, b)))
      assertEquals(
        decodePrefix(State.Idle, bytes),
        Right((Message.BlockTxsRequest(p, b), bytes.size))
      )
    }
  }

  test("LeiosFetch: no bitmap, or no transaction, is refused (consensus#2541)") {
    import LeiosFetch.*
    val point = ok(encode(Message.BlockRequest(EbPoint(word64(1), hash(9))))).drop(2)
    assertEquals(
      decodePrefix(State.Idle, bs(0x83, 0x03) ++ point ++ bs(0xbf, 0xff)),
      Left(LeiosWireError.NoBitmaps(3))
    )
    assertEquals(
      decodePrefix(State.Idle, bs(0x83, 0x03) ++ point ++ bs(0xa0)),
      Left(LeiosWireError.NoBitmaps(3))
    )
    assertEquals(
      decodePrefix(State.BlockTxs, bs(0x82, 0x04, 0x80)),
      Left(LeiosWireError.NoTransactions)
    )
    assertEquals(
      decodePrefix(State.BlockTxs, bs(0x82, 0x04, 0x9f, 0xff)),
      Left(LeiosWireError.NoTransactions)
    )
  }

  test("LeiosFetch: a bitmap that is an integer, or not 8 bytes, is refused") {
    import LeiosFetch.*
    val point = ok(encode(Message.BlockRequest(EbPoint(word64(1), hash(9))))).drop(2)
    // rc-2026w48's form, the bitmap an unsigned integer
    assertEquals(
      decodePrefix(State.Idle, bs(0x83, 0x03) ++ point ++ bs(0xbf, 0x00, 0x05, 0xff)),
      Left(LeiosWireError.BadField(3, LeiosField.Bitmaps))
    )
    assertEquals(
      decodePrefix(
        State.Idle,
        bs(0x83, 0x03) ++ point ++ bs(0xbf, 0x00, 0x47, 1, 2, 3, 4, 5, 6, 7)
      ),
      Left(LeiosWireError.BitmapNotEightBytes(3, 0, 7))
    )
    assertEquals(
      decodePrefix(
        State.Idle,
        bs(0x83, 0x03) ++ point ++ bs(0xbf, 0x00, 0x49, 1, 2, 3, 4, 5, 6, 7, 8, 9)
      ),
      Left(LeiosWireError.BitmapNotEightBytes(3, 0, 9))
    )
  }

  test("LeiosFetch: agency and malformed input") {
    import LeiosFetch.*
    val block = ok(encode(Message.Block(LeiosEbBytes.of(Vector(txHash(1) -> word32(1))))))
    assertEquals(decodePrefix(State.Idle, block), Left(LeiosWireError.NotAdmitted(2)))
    assertEquals(
      decodePrefix(State.Block, bs(0x82, 0x02, 0xff)),
      Left(LeiosWireError.BadField(2, LeiosField.EndorserBlock))
    )
    assertEquals(
      decodePrefix(State.Idle, bs(0x81, 0x05)),
      Left(LeiosWireError.UnknownTag(BigInt(5)))
    )
    assertEquals(next(State.Block, Message.Done), None)
    assertEquals(decodePrefix(State.Idle, bs(0x82, 0x01)), Left(LeiosWireError.Incomplete))
  }
  private val p0 = EbPoint(word64(5), hash(3))
  private def tag24(payload: Bytes): Bytes = // d8 18 and the byte string head of payload
    val n = payload.size
    val h =
      if n < 24 then bs(0x40 | n) else if n < 256 then bs(0x58, n) else bs(0x59, n >> 8, n & 0xff)
    bs(0xd8, 0x18) ++ h ++ payload

  test("LeiosFetch: a transaction is #6.24(bytes) and its payload is kept as it came") {
    import LeiosFetch.*
    // the payload holds a non-shortest integer (`18 02`), an indefinite-length array and a nested
    // tag: a hash over re-encoded bytes would differ from the hash over these
    val txs = Vector(bs(0x82, 0x18, 0x02, 0x01), bs(0x9f, 0x01, 0xff), bs(0xd8, 0x18, 0x41, 0x00))
    val bytes = ok(encode(Message.BlockTxs(txs)))
    assertEquals(bytes, bs(0x82, 0x04, 0x83) ++ txs.map(tag24).foldLeft(Bytes.empty)(_ ++ _))
    assertEquals(decodePrefix(State.BlockTxs, bytes), Right((Message.BlockTxs(txs), bytes.size)))
    // any payload is carried: the reference decoder checks the framing, not the CBOR inside
    val opaque = Vector(bs(0xff, 0xff), Bytes.empty)
    val enc = ok(encode(Message.BlockTxs(opaque)))
    assertEquals(decodePrefix(State.BlockTxs, enc), Right((Message.BlockTxs(opaque), enc.size)))
    // the list head is right for every width of the count
    Vector(1, 23, 24, 255, 256, 1000).foreach { n =>
      val many = Message.BlockTxs(Vector.fill(n)(bs(0xf6)))
      val e = ok(encode(many))
      assertEquals(decodePrefix(State.BlockTxs, e), Right((many, e.size)))
    }
  }

  test("LeiosFetch: indefinite transaction lists retain definite payloads") {
    import LeiosFetch.*
    val msg =
      bs(0x82, 0x04, 0x9f) ++ tag24(bs(0xa0)) ++ bs(0xd8, 0x18, 0x41, 0xa0, 0xff)
    assertEquals(
      decodePrefix(State.BlockTxs, msg).map(_._1),
      Right(Message.BlockTxs(Vector(bs(0xa0), bs(0xa0))))
    )
  }

  test("LeiosFetch: a transaction without tag 24, or with another tag, is refused with its index") {
    import LeiosFetch.*
    val good = tag24(bs(0xa0))
    // an untagged byte string, a plain map, tag 24 around a non-bytes item, tag 25 around bytes
    Vector(bs(0x41, 0xa0), bs(0xa0), bs(0xd8, 0x18, 0xa0), bs(0xd8, 0x19, 0x41, 0xa0)).foreach {
      bad =>
        val msg = bs(0x82, 0x04, 0x82) ++ good ++ bad
        assertEquals(
          decodePrefix(State.BlockTxs, msg),
          Left(LeiosWireError.BadTransaction(1)),
          bad.hex
        )
    }
    assertEquals(
      decodePrefix(State.BlockTxs, bs(0x82, 0x04, 0xa0)),
      Left(LeiosWireError.BadField(4, LeiosField.Transactions))
    )
  }

  test("LeiosFetch: at most maxTxsPerEb transactions, in a definite or an indefinite list") {
    import LeiosFetch.*
    assertEquals(MaxTxsPerEb, 17142) // (600000 - 5) / 35, Ouroboros.Consensus.Leios.Types
    val one = tag24(bs(0xa0))
    def definite(n: Int) =
      bs(0x82, 0x04) ++ bs(0x99, n >> 8, n & 0xff) ++ Bytes.wrap(Array.fill(n)(one.toArray).flatten)
    def indefinite(n: Int) =
      bs(0x82, 0x04, 0x9f) ++ Bytes.wrap(Array.fill(n)(one.toArray).flatten) ++ bs(0xff)
    Vector(definite, indefinite).foreach { form =>
      assert(decodePrefix(State.BlockTxs, form(MaxTxsPerEb)).isRight)
      assertEquals(
        decodePrefix(State.BlockTxs, form(MaxTxsPerEb + 1)),
        Left(LeiosWireError.TooMany(4, LeiosField.Transactions, MaxTxsPerEb, MaxTxsPerEb + 1))
      )
    }
    assertEquals(
      encode(Message.BlockTxs(Vector.fill(MaxTxsPerEb + 1)(bs(0xa0)))).map(_.take(5)),
      Right(bs(0x82, 4, 0x99, 0x42, 0xf7))
    )
  }

  test("LeiosFetch: the encoder writes any transaction vector; the decoder bounds its count") {
    import LeiosFetch.*
    val atBound = Message.BlockTxs(Vector.fill(MaxTxsPerEb)(bs(0xa0)))
    val bytes = ok(encode(atBound))
    assertEquals(decodePrefix(State.BlockTxs, bytes), Right((atBound, bytes.size)))
    assertEquals(
      decodePrefix(
        State.BlockTxs,
        ok(encode(Message.BlockTxs(Vector.fill(MaxTxsPerEb + 1)(bs(0xa0)))))
      ),
      Left(LeiosWireError.TooMany(4, LeiosField.Transactions, MaxTxsPerEb, MaxTxsPerEb + 1))
    )
  }

  test("LeiosFetch: an endorser block is the bytes inside tag 24, kept as they came (#1573)") {
    import LeiosFetch.*
    // `decodeSerialisedEndorserBlock` (ouroboros-consensus 3d046fb64e `Leios/Types.hs:472-480`):
    // `decodeNestedCborBytes`, then the bytes refused beyond `maxEndorserBlockBytesSize`
    def embedded(inner: Bytes): Bytes =
      val n = inner.size
      val head =
        if n < 24 then bs(0x40 | n)
        else if n < 256 then bs(0x58, n)
        else if n < 65536 then bs(0x59, n >> 8, n & 0xff)
        else bs(0x5a, n >>> 24, (n >> 16) & 0xff, (n >> 8) & 0xff, n & 0xff)
      bs(0xd8, 0x18) ++ head ++ inner
    def read(sent: Bytes) = decodePrefix(State.Block, bs(0x82, 0x02) ++ sent)
    val key = Bytes.wrap(Array.fill[Byte](32)(1))
    val entry = bs(0x58, 0x20) ++ key ++ bs(0x01)
    // `[2, #6.24(bytes .cbor eb_references)]` (`leiosFetch.cddl:22-27` at 3d046fb64e)
    assertEquals(
      encode(Message.Block(bs(0xa1) ++ entry)),
      Right(bs(0x82, 0x02, 0xd8, 0x18, 0x58, 0x24, 0xa1) ++ entry)
    )
    // kept as they came, whatever they hold, wide heads and indefinite items not written again as
    // rc-2026w48 wrote them (ouroboros-consensus 89de932c7); the tag read at any width
    Vector(
      bs(0xa1) ++ entry,
      bs(0xbf) ++ entry ++ bs(0xff),
      bs(0xb8, 0x01) ++ entry,
      bs(0xa1) ++ bs(0x58, 0x20) ++ key ++ bs(0x18, 0x01),
      bs(0xa0),
      bs(0x62, 0xc3, 0x28),
      Bytes.empty
    ).foreach { eb =>
      assertEquals(read(embedded(eb)), Right((Message.Block(eb), embedded(eb).size + 2)), eb.hex)
    }
    assertEquals(
      read(bs(0xd9, 0x00, 0x18, 0x41, 0xa0)).map(_._1),
      Right(Message.Block(bs(0xa0)))
    )
    // the endorser block itself, as rc-2026w48 sent it, another tag, and a byte string that is
    // not cborg's definite `decodeBytes`
    Vector(
      bs(0xa1) ++ entry,
      bs(0xd8, 0x19, 0x41, 0xa0),
      bs(0xd8, 0x18, 0x5f, 0x41, 0xa0, 0xff),
      bs(0xd8, 0x18, 0x61, 0x61)
    ).foreach { sent =>
      assertEquals(read(sent), Left(LeiosWireError.BadField(2, LeiosField.EndorserBlock)), sent.hex)
    }
    // at most `maxEndorserBlockBytesSize` bytes inside the tag, refused once they have arrived
    val largest = Bytes.wrap(Array.fill[Byte](MaxEbBytes)(7))
    assertEquals(read(embedded(largest)).map(_._1), Right(Message.Block(largest)))
    val over = Bytes.wrap(Array.fill[Byte](MaxEbBytes + 1)(7))
    assertEquals(
      read(embedded(over)),
      Left(LeiosWireError.EndorserBlockTooLarge(MaxEbBytes.toLong + 1, MaxEbBytes))
    )
    assertEquals(
      read(embedded(over).take(embedded(over).size - 1)),
      Left(LeiosWireError.Incomplete)
    )
  }

  test("LeiosFetch: MsgLeiosBlockTxs as the testnet's build reads it, its own cases") {
    import LeiosFetch.*
    // prop_decodeBlockTxsChecksCount of ouroboros-consensus 2416493b
    // (`ouroboros-consensus/test/consensus-test/Test/LeiosDemoTypes.hs:323-351`): `[4, txs]` whose
    // list declares `declared` transactions, or is indefinite, and holds `n` of them, each
    // `encodeLeiosTx (MkLeiosTx BS.empty)`, `d8 18 40`; accepted, or refused for the count
    val tx = bs(0xd8, 0x18, 0x40)
    def message(declared: Option[Long], n: Int): Bytes =
      val txs = Bytes.wrap(Array.fill(n)(tx.toArray).flatten)
      val list = declared.fold(bs(0x9f) ++ txs ++ bs(0xff)) { d =>
        val head =
          if d < 24 then bs(0x80 | d.toInt)
          else if d < 65536 then bs(0x99, (d >> 8).toInt, (d & 0xff).toInt)
          else
            Bytes.wrap(
              Array(0x9b.toByte) ++ BigInt(d).toByteArray.reverse.padTo(8, 0.toByte).reverse
            )
        head ++ txs
      }
      bs(0x82, 0x04) ++ list
    def read(declared: Option[Long], n: Int) = decodePrefix(State.BlockTxs, message(declared, n))
    // "one tx", "maxTxsPerEb txs", "indefinite maxTxsPerEb txs"
    assertEquals(read(Some(1), 1).map(_._1), Right(Message.BlockTxs(Vector(Bytes.empty))))
    assert(read(Some(MaxTxsPerEb.toLong), MaxTxsPerEb).isRight)
    assert(read(None, MaxTxsPerEb).isRight)
    // "huge declared count", "one past maxTxsPerEb", "indefinite one past maxTxsPerEb": "exceeds"
    assertEquals(
      read(Some(1L << 40), 0),
      Left(LeiosWireError.TooMany(4, LeiosField.Transactions, MaxTxsPerEb, BigInt(1L << 40)))
    )
    assertEquals(
      read(Some(MaxTxsPerEb.toLong + 1), MaxTxsPerEb + 1),
      Left(LeiosWireError.TooMany(4, LeiosField.Transactions, MaxTxsPerEb, MaxTxsPerEb + 1))
    )
    assertEquals(
      read(None, MaxTxsPerEb + 1),
      Left(LeiosWireError.TooMany(4, LeiosField.Transactions, MaxTxsPerEb, MaxTxsPerEb + 1))
    )
    // the build writes a definite list (`encodeLeiosFetch`, `LeiosDemoOnlyTestFetch.hs:319-323`,
    // ouroboros-consensus 2416493b)
    assertEquals(ok(encode(Message.BlockTxs(Vector(Bytes.empty)))), message(Some(1), 1))
  }

  test("LeiosFetch: the form of Blueprint fe4cceb9 is refused, an indefinite message read") {
    import LeiosFetch.*
    val pt = ok(encode(Message.BlockRequest(p0))).drop(2)
    // [4, point, bitmaps, [tx]]: its fields read as the key's, the point refused as a list of
    // transactions (`decodeRecordSum` reads the fields before the length, ouroboros-consensus
    // a65b396b `Ouroboros/Consensus/MiniProtocol/LeiosFetch/Type.hs:282-285`)
    assertEquals(
      decodePrefix(State.BlockTxs, bs(0x84, 0x04) ++ pt ++ bs(0xa1, 0x00, 0x07, 0x81, 0xa0)),
      Left(LeiosWireError.BadTransaction(0))
    )
    // an indefinite frame is read, its empty transactions refused as a definite one's are
    assertEquals(
      decodePrefix(State.BlockTxs, bs(0x9f, 0x04, 0x80, 0xff)),
      Left(LeiosWireError.NoTransactions)
    )
  }

  test("LeiosFetch: bitmaps are written as the indefinite-length map the reference writes") {
    import LeiosFetch.*
    val m = Message.BlockTxsRequest(p0, bitmaps(Vector(0 -> BigInt(1), 3 -> (BigInt(1) << 63))))
    val bytes = ok(encode(m))
    // each bitmap its 8 bytes, most significant first (`encodeTxsBitmap`, ouroboros-consensus
    // a65b396b `MiniProtocol/LeiosFetch/Type.hs:418-420`)
    val entries =
      bs(0x00, 0x48, 0, 0, 0, 0, 0, 0, 0, 0x01, 0x03, 0x48, 0x80, 0, 0, 0, 0, 0, 0, 0)
    assertEquals(bytes.drop(bytes.size - entries.size - 2), bs(0xbf) ++ entries ++ bs(0xff))
    assertEquals(decodePrefix(State.Idle, bytes), Right((m, bytes.size)))
    // the empty request is written as supplied, the empty indefinite map, and refused when read
    val none = ok(encode(Message.BlockTxsRequest(p0, bitmaps(Vector.empty))))
    assertEquals(none.drop(none.size - 2), bs(0xbf, 0xff))
    assertEquals(decodePrefix(State.Idle, none), Left(LeiosWireError.NoBitmaps(3)))
  }

  test("LeiosFetch: the reference's bitmap checks, each refused with its own error") {
    import LeiosFetch.*
    val pt = ok(encode(Message.BlockRequest(p0))).drop(2)
    def request(entries: Bytes, indefinite: Boolean = false, pairs: Int = 2): Bytes =
      bs(0x83, 0x03) ++ pt ++ (if indefinite then bs(0xbf) ++ entries ++ bs(0xff)
                               else bs(0xa0 | pairs) ++ entries)
    def chunk(bits: Int): Bytes = bs(0x48, 0, 0, 0, 0, 0, 0, 0, bits)
    def windowEntry(w: Int, bits: Int = 1): Bytes = bs(0x19, w >> 8, w & 0xff) ++ chunk(bits)
    // a zero bitmap, in either map form
    assertEquals(
      decodePrefix(State.Idle, request(bs(0x05) ++ chunk(0), pairs = 1)),
      Left(LeiosWireError.ZeroBitmap(3, 5))
    )
    assertEquals(
      decodePrefix(State.Idle, request(bs(0x05) ++ chunk(0), indefinite = true)),
      Left(LeiosWireError.ZeroBitmap(3, 5))
    )
    // a window at the limit is refused, the one below is read
    assertEquals(
      decodePrefix(State.Idle, request(windowEntry(MaxBitmapEntries), pairs = 1)),
      Left(LeiosWireError.BitmapWindowOutOfRange(3, MaxBitmapEntries, MaxBitmapEntries))
    )
    assert(decodePrefix(State.Idle, request(windowEntry(MaxBitmapEntries - 1), pairs = 1)).isRight)
    assertEquals(MaxBitmapEntries, 268)
    // equal and descending windows
    assertEquals(
      decodePrefix(State.Idle, request(bs(0x02) ++ chunk(1) ++ bs(0x02) ++ chunk(1))),
      Left(LeiosWireError.BitmapWindowsNotAscending(3, 2))
    )
    assertEquals(
      decodePrefix(
        State.Idle,
        request(bs(0x03) ++ chunk(1) ++ bs(0x02) ++ chunk(1), indefinite = true)
      ),
      Left(LeiosWireError.BitmapWindowsNotAscending(3, 2))
    )
    // the window is judged before its bitmap: a descending window with a zero bitmap is refused
    // for its order (`decodeIncreasingEntry`, ouroboros-consensus a65b396b
    // `Util/SparseBitmap.hs:295-301`)
    assertEquals(
      decodePrefix(State.Idle, request(bs(0x03) ++ chunk(1) ++ bs(0x02) ++ chunk(0))),
      Left(LeiosWireError.BitmapWindowsNotAscending(3, 2))
    )
    // an out-of-range window is reported before a zero bitmap of the same entry, as in the
    // reference (`decodeChunkIndex` before `decodeBitmap`, `Util/SparseBitmap.hs:207-219`,
    // ouroboros-consensus a65b396b)
    assertEquals(
      decodePrefix(State.Idle, request(windowEntry(1000, 0), pairs = 1)),
      Left(LeiosWireError.BitmapWindowOutOfRange(3, 1000, 268))
    )
    // at most 268 entries, definite or indefinite; 268 windows 0 to 267 are read
    def many(n: Int): Bytes =
      Bytes.wrap((0 until n).flatMap(w => windowEntry(w % 268).toArray).toArray)
    val full = bs(0x83, 0x03) ++ pt ++ bs(0xb9, 268 >> 8, 268 & 0xff) ++ many(268)
    assert(decodePrefix(State.Idle, full).isRight)
    val over = bs(0x83, 0x03) ++ pt ++ bs(0xb9, 269 >> 8, 269 & 0xff) ++ many(269)
    assertEquals(
      decodePrefix(State.Idle, over),
      Left(LeiosWireError.TooMany(3, LeiosField.Bitmaps, 268, 269))
    )
    val overIndef = bs(0x83, 0x03) ++ pt ++ bs(0xbf) ++ many(269) ++ bs(0xff)
    assertEquals(
      decodePrefix(State.Idle, overIndef),
      Left(LeiosWireError.TooMany(3, LeiosField.Bitmaps, 268, 269))
    )
    // Native encodeTxsBitmap writes the supplied Word16/Word64 pairs; decoding applies these checks.
    Vector(
      Vector(5 -> BigInt(0)) -> LeiosWireError.ZeroBitmap(3, 5),
      Vector(268 -> BigInt(1)) -> LeiosWireError.BitmapWindowOutOfRange(3, 268, 268),
      Vector(2 -> BigInt(1), 2 -> BigInt(1)) -> LeiosWireError.BitmapWindowsNotAscending(3, 2),
      Vector(3 -> BigInt(1), 2 -> BigInt(1)) -> LeiosWireError.BitmapWindowsNotAscending(3, 2),
      (0 to 268).map(_ -> BigInt(1)).toVector -> LeiosWireError.TooMany(
        3,
        LeiosField.Bitmaps,
        268,
        269
      )
    ).foreach { case (w, error) =>
      assertEquals(
        decodePrefix(State.Idle, ok(encode(Message.BlockTxsRequest(p0, bitmaps(w))))),
        Left(error),
        w.take(3).toString
      )
    }
  }

  test("LeiosFetch: the client checks an answer against its own request") {
    import LeiosFetch.*
    val request = bitmaps(Vector(0 -> BigInt(5), 3 -> (BigInt(1) << 63)))
    assertEquals(request.count, 3L)
    val txs = Vector.fill(3)(bs(0xa0))
    assertEquals(answers(request, txs), Right(txs))
    assertEquals(
      answers(request, txs.take(2)),
      Left(LeiosWireError.TransactionCountMismatch(3L, 2))
    )
  }

  test("LeiosNotify: a nonminimal era index is rewritten without changing the embedded header") {
    import LeiosNotify.*
    // a Dijkstra envelope whose era index is written in two bytes (`decodeWord8` takes it)
    val header = bs(0x82, 0x18, 0x07, 0xd8, 0x18, 0x43, 0x18, 0x02, 0x01)
    val canonical = bs(0x82, 0x07, 0xd8, 0x18, 0x43, 0x18, 0x02, 0x01)
    val bytes = ok(encode(Message.BlockAnnouncement(header)))
    assertEquals(bytes, bs(0x82, 0x04) ++ canonical)
    assertEquals(
      decodePrefix(State.Busy, bytes),
      Right((Message.BlockAnnouncement(canonical), bytes.size))
    )
  }
end LeiosCodecSuite

object LeiosCodecSuite:
  /** A reader's refusal, for the test of the refusal path. */
  case object NotAHeader extends xyz.kd5ujc.scarab.codec.DomainError
