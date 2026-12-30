// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.secret

import cats.syntax.all.*
import java.lang.foreign.{Arena, MemorySegment, ValueLayout}
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.{MalformedInputException, StandardCharsets}
import java.nio.file.{Path, StandardOpenOption}
import scala.annotation.tailrec
import scala.util.Using
import scala.util.Using.Releasable
import scala.util.control.Exception.allCatch
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor}

/** The cardano-cli text envelope of a signing key, `{"type": ..., "description": ..., "cborHex":
  * ...}` whose `cborHex` is the hex of the CBOR byte string of the key, read and written as bytes
  * in storage that is zeroed: the file's bytes and the decoded key in a [[Scratch]], and the bytes
  * that pass between the file and the heap in native memory that is zeroed before it is freed. A
  * read or a write through the JDK from or to a heap array goes through a temporary direct buffer
  * that the JDK keeps for the thread and does not clear, so the key would stay in it until the
  * thread did other I/O.
  *
  * A read takes the envelope in place when it is flat (an object of string members without escapes
  * or control characters, `type` and `cborHex` once each, the form cardano-cli and this node write)
  * and its `cborHex` is hex of a CBOR byte string the text reader's decoder takes (a definite one,
  * its head of any width, or an indefinite one of definite chunks): no `String` holds the hex, and
  * no array but the scratch's holds the key. Anything else, an envelope that is not flat or whose
  * hex or CBOR that reader refuses, is handed back as text ([[Read.Other]]), for the text reader to
  * say what it is, as it said before: the envelope's text is then a `String` that nothing erases.
  */
private[scarab] object KeyText:
  /** Where the bytes of an envelope come from: they are put in a buffer of the scratch given. */
  type Source = (s: Scratch) => s.Buffer

  /** What a read found. */
  enum Read[+F, +K]:
    /** The bytes could not be read. */
    case Unreadable(cause: Throwable)

    /** The bytes are not UTF-8: the failure `Files.readString` has on them. It is the content of
      * what was read, not a failure to read it.
      */
    case NotUtf8(cause: MalformedInputException)

    /** A flat envelope of the expected type whose CBOR is a byte string of the expected size: what
      * the key's constructor made of those bytes.
      */
    case Payload(made: Either[F, K])

    /** A flat envelope whose hex is well formed, of another type. */
    case WrongType(found: String)

    /** Not such an envelope: its text, for the text reader. */
    case Other(text: String)

  /** One of the envelopes of a file of several, which were all read in place. */
  enum Envelope[+F, +K]:
    /** An envelope of the expected type: what its payload made. */
    case Payload(key: Either[F, K])

    /** An envelope of another type, `found`. */
    case WrongType(found: String)

    /** An envelope of the expected type whose CBOR is a byte string of indefinite length, of which
      * no key is made: the reader of its JSON refuses it too, after its type.
      */
    case IndefiniteString

  /** What a read of a file of several envelopes found. */
  enum Several[+F, +K]:
    /** The bytes could not be read. */
    case Unreadable(cause: Throwable)

    /** One flat envelope, or a JSON array of them, each with well formed hex of a CBOR byte string:
      * what the read made of each, in their order.
      */
    case Each(read: Vector[Envelope[F, K]])

    /** Not such a file: a copy of its bytes, for the reader of its JSON to say what it is; nothing
      * erases it.
      */
    case Other(file: Bytes)

  /** The bytes of `file`, read as `Files.readString` reads them, with its failures to open or read
    * it; whether they are UTF-8 is [[read]]'s to say ([[Read.NotUtf8]]).
    */
  def file(path: Path): Source = s => readInto(s, path)

  /** Read the envelope of `source`: when it is flat, of type `expected`, and its CBOR a byte
    * string, `make` is given an array of its bytes, valid for the call only, which the scratch
    * zeroes once the read ends; `make` copies what it keeps.
    */
  def read[F: Public, K: Public](source: Source, expected: String)(
      make: Array[Byte] => Either[F, K]
  ): Read[F, K] =
    Scratch.within(s => readIn(s, source, expected)(make))

  /** [[read]] in the scratch `s`. */
  private[scarab] def readIn[F, K](s: Scratch, source: Source, expected: String)(
      make: Array[Byte] => Either[F, K]
  ): Read[F, K] =
    scala.util
      .Try(source(s))
      .toEither
      .fold(
        Read.Unreadable(_),
        text => utf8(s)(text).fold(Read.NotUtf8(_), parsed(s, expected, make))
      )

  /** Read the envelopes of `source`, a file that holds one or a JSON array of them, as [[read]]
    * reads one. Only a file whose every envelope that reader would take is read in place, so that
    * one that is refused is refused as the reader of the whole file refuses it. One whose CBOR is a
    * string of indefinite length is read in place too ([[Envelope.IndefiniteString]]), so that the
    * keys beside it are not read as text. When a `make` throws, the keys made before it are given
    * to `forget`.
    */
  def readSeveral[F: Public, K: Public](source: Source, expected: String)(
      make: Array[Byte] => Either[F, K],
      forget: K => Unit
  ): Several[F, K] =
    Scratch.within(s => readSeveralIn(s, source, expected)(make, forget))

  /** [[readSeveral]] in the scratch `s`. */
  private[scarab] def readSeveralIn[F, K](s: Scratch, source: Source, expected: String)(
      make: Array[Byte] => Either[F, K],
      forget: K => Unit
  ): Several[F, K] =
    scala.util
      .Try(source(s))
      .toEither
      .fold(
        Several.Unreadable(_),
        text =>
          val t = s.array(text)
          // every envelope is known to be readable before a key of one is made
          utf8(s)(text).toOption
            .flatMap(_ => flats(t))
            .flatMap(
              _.traverse(fields => payload(s, t, fields).tupleLeft(fields))
            )
            .fold(Several.Other(Bytes.fromArray(t)))(found =>
              Several.Each(found.foldLeft(Vector.empty[Envelope[F, K]]) {
                case (made, (fields, key)) =>
                  made :+ (
                    if !isOfType(t, fields, expected) then Envelope.WrongType(typeOf(t, fields))
                    else if indefinite(t, fields) then Envelope.IndefiniteString
                    else Envelope.Payload(owning(made, forget)(make(s.array(key))))
                  )
              })
            )
      )

  /** The text of an envelope of type `typ` and description `description` around the CBOR byte
    * string of the `payloadBytes` bytes `payload` puts in a scratch, laid out as circe's `spaces2`
    * prints it, handed to `use` in native memory that is zeroed and freed when `use` returns or
    * throws (a buffer kept past that refuses every access). `typ` and `description` are this node's
    * own constants: printable ASCII that JSON does not escape.
    */
  def written[A](typ: String, description: String, payloadBytes: Int, payload: Source)(
      use: ByteBuffer => A
  ): A =
    Using.resource(Arena.ofConfined())(writtenIn(_, typ, description, payloadBytes, payload)(use))

  /** [[written]] with the native memory allocated in `arena`, which a suite can keep open to see it
    * zeroed.
    */
  private[scarab] def writtenIn[A](
      arena: Arena,
      typ: String,
      description: String,
      payloadBytes: Int,
      payload: Source
  )(use: ByteBuffer => A): A =
    val head = ascii(
      s"{\n  \"type\" : \"$typ\",\n  \"description\" : \"$description\",\n  \"cborHex\" : \""
    )
    val tail = ascii("\"\n}")
    val header = headerOf(payloadBytes)
    val size = head.length + 2 * (header.length + payloadBytes) + tail.length
    nativeIn(arena, size.toLong) { segment =>
      Scratch.within { s =>
        val key = payload(s)
        written(s.size(key), payloadBytes)
        val at = head.length + 2 * header.length
        MemorySegment.copy(head, 0, segment, ValueLayout.JAVA_BYTE, 0L, head.length)
        header.indices.foreach(i => hexInto(segment, head.length + 2 * i, header(i)))
        (0 until s.size(key)).foreach(i => hexInto(segment, at + 2 * i, s.array(key)(i)))
        MemorySegment.copy(
          tail,
          0,
          segment,
          ValueLayout.JAVA_BYTE,
          (at + 2 * payloadBytes).toLong,
          tail.length
        )
      }
      use(segment.asByteBuffer())
    }

  /** A payload of another size than the caller said is a defect of the caller. */
  @SuppressWarnings(Array("org.wartremover.warts.Throw"))
  private def written(size: Int, expected: Int): Unit =
    if size != expected then
      throw new IllegalArgumentException(s"a payload of $size bytes, not $expected")

  // ---- reading

  private def parsed[F, K](
      s: Scratch,
      expected: String,
      make: Array[Byte] => Either[F, K]
  )(
      text: s.Buffer
  ): Read[F, K] =
    val t = s.array(text)
    flat(t).fold(Read.Other(new String(t, StandardCharsets.UTF_8))) { fields =>
      if !hexed(t, fields) then Read.Other(new String(t, StandardCharsets.UTF_8))
      else if !isOfType(t, fields, expected) then Read.WrongType(typeOf(t, fields))
      else
        payload(s, t, fields).fold(Read.Other(new String(t, StandardCharsets.UTF_8)))(key =>
          Read.Payload(make(s.array(key)))
        )
    }

  private def hexed(t: Array[Byte], fields: Fields): Boolean =
    (fields.hexEnd - fields.hexAt) % 2 == 0 &&
      (fields.hexAt until fields.hexEnd).forall(i => isHex(t(i)))

  private def isOfType(t: Array[Byte], fields: Fields, expected: String): Boolean =
    sameBytes(t, fields.typeAt, fields.typeEnd, ascii(expected))

  private def typeOf(t: Array[Byte], fields: Fields): String =
    new String(t, fields.typeAt, fields.typeEnd - fields.typeAt, StandardCharsets.UTF_8)

  /** The bytes of the CBOR byte string whose hex the envelope `fields` holds, in a buffer of `s`;
    * none if it is no hex, or no such byte string.
    */
  private def payload(s: Scratch, t: Array[Byte], fields: Fields): Option[s.Buffer] =
    val length = (fields.hexEnd - fields.hexAt) / 2
    Option
      .when(hexed(t, fields)) {
        val cbor = s.buffer(length)
        (0 until length).foreach(i => s.array(cbor)(i) = decoded(t, fields.hexAt + 2 * i))
        s.array(cbor)
      }
      .flatMap(cbor =>
        chunksOf(cbor).map { chunks =>
          val key = s.buffer(chunks.map(_._2).sum)
          chunks.foldLeft(0) { case (at, (from, length)) =>
            System.arraycopy(cbor, from, s.array(key), at, length)
            at + length
          }
          key
        }
      )

  /** Whether the byte string [[payload]] found in the envelope `fields` is one of indefinite
    * length: its head is `5f`.
    */
  private def indefinite(t: Array[Byte], fields: Fields): Boolean =
    decoded(t, fields.hexAt) == 0x5f.toByte

  /** `next`; when it throws, whatever it throws, the keys of `made` are forgotten first and its
    * `Throwable` passed on as it came (ERR-4), the reason for the suppression.
    */
  @SuppressWarnings(Array("org.wartremover.warts.Throw"))
  private def owning[F, K, A](made: Vector[Envelope[F, K]], forget: K => Unit)(next: => A): A =
    allCatch.either(next) match
      case Right(value) => value
      case Left(thrown) =>
        made.foreach {
          case Envelope.Payload(key)                             => key.foreach(forget)
          case Envelope.WrongType(_) | Envelope.IndefiniteString => ()
        }
        throw thrown

  /** The parts `(start, length)` of the byte string the CBOR item `c` is, as the text reader's
    * decoder (`Cbor.decode` with its default limits) reads one: a definite string, its head of any
    * width, or an indefinite one of definite chunks, filling `c` exactly and within the limits.
    * None for any other item, and for anything that decoder refuses, which the text reader then
    * says.
    */
  private def chunksOf(c: Array[Byte]): Option[List[(Int, Int)]] =
    val limits = Cbor.Limits()
    @tailrec def chunks(at: Int, found: List[(Int, Int)], total: Long): Option[List[(Int, Int)]] =
      if at >= c.length then None
      else if (c(at) & 0xff) == 0xff then Option.when(at + 1 == c.length)(found.reverse)
      else if (c(at) & 0xff) >> 5 != 2 || (c(at) & 31) == 31 then None
      else
        definite(c, at) match
          case Some((from, length)) if total + length <= limits.maxStringBytes =>
            chunks(from + length, (from, length) :: found, total + length)
          case _ => None
    if c.isEmpty || c.length > limits.maxInputBytes || (c(0) & 0xff) >> 5 != 2 then None
    else if (c(0) & 31) == 31 then chunks(1, Nil, 0L)
    else
      definite(c, 0)
        .filter((from, length) => from + length == c.length && length <= limits.maxStringBytes)
        .map(List(_))

  /** The start and length of the definite string whose head is at `c(at)`, if its argument (of one
    * to eight bytes after the head, or in it) and its bytes are within `c`.
    */
  private def definite(c: Array[Byte], at: Int): Option[(Int, Int)] =
    val ai = c(at) & 31
    val width = ai match
      case 24 => 1
      case 25 => 2
      case 26 => 4
      case 27 => 8
      case _  => 0
    Option
      .when(ai < 28 && at + 1 + width <= c.length) {
        if ai < 24 then ai.toLong
        else (1 to width).foldLeft(0L)((n, i) => (n << 8) | (c(at + i) & 0xff).toLong)
      }
      .filter(n => n >= 0 && n <= c.length - (at + 1 + width))
      .map(n => (at + 1 + width, n.toInt))

  /** Where the `type` and `cborHex` strings of a flat envelope lie in `t`, the index of each first
    * character and of each closing quote: a JSON object, between JSON whitespace, whose every
    * member is a string and has a key that is a string, without escapes or control characters,
    * `type` and `cborHex` among them once each. Every such text is a JSON object aeson reads with
    * those two strings; any other is none.
    */
  private final case class Fields(typeAt: Int, typeEnd: Int, hexAt: Int, hexEnd: Int)

  private val TypeKey = ascii("type")
  private val HexKey = ascii("cborHex")

  private def flat(t: Array[Byte]): Option[Fields] =
    flatAt(t, space(t, 0)).collect { case (fields, after) if after == t.length => fields }

  /** The flat envelope whose brace is at `open`, and where what follows it and its whitespace
    * begins.
    */
  private def flatAt(t: Array[Byte], open: Int): Option[(Fields, Int)] =
    Option
      .when(open < t.length && t(open) == '{')(space(t, open + 1))
      .flatMap(members(t, _, None, None))

  /** The flat envelopes of a text that is one, or a JSON array of them and of nothing else. */
  private def flats(t: Array[Byte]): Option[Vector[Fields]] =
    val open = space(t, 0)
    def closes(at: Int): Boolean =
      at < t.length && t(at) == ']' && space(t, at + 1) == t.length
    @tailrec def elements(at: Int, found: Vector[Fields]): Option[Vector[Fields]] =
      flatAt(t, at) match
        case None => None
        case Some((fields, after)) =>
          if closes(after) then Some(found :+ fields)
          else if after < t.length && t(after) == ',' then
            elements(space(t, after + 1), found :+ fields)
          else None
    if open < t.length && t(open) == '[' then
      val first = space(t, open + 1)
      if closes(first) then Some(Vector.empty) else elements(first, Vector.empty)
    else flat(t).map(Vector(_))

  @tailrec private def members(
      t: Array[Byte],
      at: Int,
      typ: Option[(Int, Int)],
      hex: Option[(Int, Int)]
  ): Option[(Fields, Int)] =
    val member =
      for
        key <- string(t, at)
        colon = space(t, key._2 + 1)
        if colon < t.length && t(colon) == ':'
        value <- string(t, space(t, colon + 1))
      yield (key, value)
    member match
      case None => None
      case Some((key, value)) =>
        val isType = sameBytes(t, key._1, key._2, TypeKey)
        val isHex = sameBytes(t, key._1, key._2, HexKey)
        if (isType && typ.isDefined) || (isHex && hex.isDefined) then None
        else
          val nextType = if isType then Some(value) else typ
          val nextHex = if isHex then Some(value) else hex
          val after = space(t, value._2 + 1)
          if after < t.length && t(after) == ',' then
            members(t, space(t, after + 1), nextType, nextHex)
          else if after < t.length && t(after) == '}' then
            for
              (ta, te) <- nextType
              (ha, he) <- nextHex
            yield (Fields(ta, te, ha, he), space(t, after + 1))
          else None

  /** The first character and the closing quote of the string that opens at `at`, if it is one
    * without escapes or control characters.
    */
  private def string(t: Array[Byte], at: Int): Option[(Int, Int)] =
    @tailrec def close(i: Int): Option[Int] =
      if i >= t.length || t(i) == '\\' || (t(i) & 0xff) < 0x20 then None
      else if t(i) == '"' then Some(i)
      else close(i + 1)
    Option
      .when(at < t.length && t(at) == '"')(at + 1)
      .flatMap(start => close(start).map((start, _)))

  /** The index of the first byte from `at` that is not JSON whitespace. */
  @tailrec private def space(t: Array[Byte], at: Int): Int =
    if at < t.length && (t(at) == ' ' || t(at) == '\t' || t(at) == '\n' || t(at) == '\r') then
      space(t, at + 1)
    else at

  private def sameBytes(t: Array[Byte], from: Int, until: Int, expected: Array[Byte]): Boolean =
    until - from == expected.length && expected.indices.forall(i => t(from + i) == expected(i))

  private def isHex(b: Byte): Boolean =
    (b >= '0' && b <= '9') || (b >= 'a' && b <= 'f') || (b >= 'A' && b <= 'F')

  private def nibble(b: Byte): Int = Character.digit(b.toInt, 16)

  /** The byte of the two hex digits at `t(at)`. */
  private def decoded(t: Array[Byte], at: Int): Byte =
    ((nibble(t(at)) << 4) | nibble(t(at + 1))).toByte

  /** The head of a definite CBOR byte string of `n` bytes, in its shortest form. */
  private def headerOf(n: Int): Array[Byte] =
    if n < 24 then Array((0x40 + n).toByte)
    else if n < 0x100 then Array(0x58.toByte, n.toByte)
    else if n < 0x10000 then Array(0x59.toByte, (n >> 8).toByte, n.toByte)
    else Array(0x5a.toByte, (n >> 24).toByte, (n >> 16).toByte, (n >> 8).toByte, n.toByte)

  private def ascii(text: String): Array[Byte] = text.getBytes(StandardCharsets.US_ASCII)

  private val Digits: Array[Byte] = ascii("0123456789abcdef")

  /** The two lower-case hex digits of `b`, at `segment(at)`. */
  private def hexInto(segment: MemorySegment, at: Int, b: Byte): Unit =
    segment.set(ValueLayout.JAVA_BYTE, at.toLong, Digits((b >> 4) & 0xf))
    segment.set(ValueLayout.JAVA_BYTE, at.toLong + 1, Digits(b & 0xf))

  // ---- UTF-8, as `Files.readString` decodes it

  /** `text`, if it is UTF-8; otherwise the failure `Files.readString` has on those bytes, the
    * `MalformedInputException` of the length its decoder gives the first malformed sequence. That
    * decoder (`String.decodeUTF8_UTF16` in the JDK) reports a sequence by its kind: one byte for a
    * byte that starts none, for a two-byte sequence and for one cut short; three for a three-byte
    * one that is malformed, overlong or a surrogate, two for one cut short after a byte that
    * already makes it so; four for a four-byte one, one when cut short.
    */
  private def utf8(s: Scratch)(text: s.Buffer): Either[MalformedInputException, s.Buffer] =
    malformed(s.array(text), 0).map(new MalformedInputException(_)).toLeft(text)

  private def continuation(b: Int): Boolean = (b & 0xc0) == 0x80

  @tailrec private def malformed(t: Array[Byte], at: Int): Option[Int] =
    def b(i: Int): Int = t(i) & 0xff
    val left = t.length - at
    if left <= 0 then None
    else
      val b1 = b(at)
      if b1 < 0x80 then malformed(t, at + 1)
      else if b1 >= 0xc2 && b1 <= 0xdf then
        if left >= 2 && continuation(b(at + 1)) then malformed(t, at + 2) else Some(1)
      else if b1 >= 0xe0 && b1 <= 0xef then
        if left >= 3 then
          val (b2, b3) = (b(at + 1), b(at + 2))
          val c = ((b1 & 0x0f) << 12) | ((b2 & 0x3f) << 6) | (b3 & 0x3f)
          if (b1 == 0xe0 && (b2 & 0xe0) == 0x80) || !continuation(b2) || !continuation(b3) ||
            (c >= 0xd800 && c <= 0xdfff)
          then Some(3)
          else malformed(t, at + 3)
        else if left == 2 && ((b1 == 0xe0 && (b(at + 1) & 0xe0) == 0x80) || !continuation(
            b(at + 1)
          ))
        then Some(2)
        else Some(1)
      else if b1 >= 0xf0 && b1 <= 0xf7 then
        if left >= 4 then
          val (b2, b3, b4) = (b(at + 1), b(at + 2), b(at + 3))
          val c = ((b1 & 0x07) << 18) | ((b2 & 0x3f) << 12) | ((b3 & 0x3f) << 6) | (b4 & 0x3f)
          if !continuation(b2) || !continuation(b3) || !continuation(
              b4
            ) || c < 0x10000 || c > 0x10ffff
          then Some(4)
          else malformed(t, at + 4)
        else Some(1)
      else Some(1)

  // ---- native memory

  /** Native memory, zeroed when it is released, before its arena frees it. */
  private final class Wiped(val segment: MemorySegment)
  private given Releasable[Wiped] = _.segment.fill(0.toByte)

  /** `use` with `size` bytes of native memory of its own, zeroed and freed when it ends. */
  private def native[A](size: Long)(use: MemorySegment => A): A =
    Using.resource(Arena.ofConfined())(nativeIn(_, size)(use))

  /** `use` with `size` bytes of native memory allocated in `arena`, zeroed when it ends. */
  private[secret] def nativeIn[A](arena: Arena, size: Long)(use: MemorySegment => A): A =
    Using.resource(new Wiped(arena.allocate(math.max(1L, size))))(w => use(w.segment))

  /** The bytes of the file of `channel`, a new channel, handed to `use` in native memory that is
    * zeroed and freed when `use` returns or throws.
    */
  def lent[A](channel: FileChannel)(use: ByteBuffer => A): A =
    val size = channel.size()
    native(size) { segment =>
      val into = segment.asByteBuffer().limit(Math.toIntExact(size))
      val _ = filledFrom(channel, into)
      use(into.flip())
    }

  private def readInto(s: Scratch, path: Path): s.Buffer =
    Using.resource(FileChannel.open(path, StandardOpenOption.READ))(channel =>
      filled(s, channel, None, channel.size() + 1)
    )

  /** `into` filled from `channel`: true at the end of the input, false when it is full. */
  @tailrec private def filledFrom(channel: FileChannel, into: ByteBuffer): Boolean =
    if !into.hasRemaining then false
    else if channel.read(into) < 0 then true
    else filledFrom(channel, into)

  /** The rest of `channel`, read forward to its end, as `Files.readAllBytes` reads it (a pipe,
    * whose size is 0, and a file that grows meanwhile included), into native memory of `capacity`
    * bytes, after the `have` bytes `before` holds; when that is full, into memory of twice the
    * room, the smaller one zeroed and freed when the read ends. Then copied into a buffer of `s`.
    */
  private def filled(
      s: Scratch,
      channel: FileChannel,
      before: Option[(MemorySegment, Int)],
      capacity: Long
  ): s.Buffer =
    native(capacity) { segment =>
      val have = before.fold(0)(_._2)
      before.foreach((b, n) => MemorySegment.copy(b, 0L, segment, 0L, n.toLong))
      val into = segment.asByteBuffer().position(have)
      if filledFrom(channel, into) then
        val bytes = s.buffer(into.position())
        MemorySegment.copy(segment, ValueLayout.JAVA_BYTE, 0L, s.array(bytes), 0, into.position())
        bytes
      else filled(s, channel, Some((segment, into.position())), Math.multiplyExact(capacity, 2))
    }
