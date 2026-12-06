// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.protocol

import cats.Monad
import cats.data.StateT
import cats.syntax.all.*
import java.nio.ByteBuffer
import java.nio.charset.{CodingErrorAction, StandardCharsets}
import scala.annotation.tailrec
import xyz.kd5ujc.scarab.codec.Bytes

import LeiosWord.Word64

/** The stream decoder the Leios mini-protocol codecs share: a cursor over the input, the CBOR heads
  * cborg reads, and the field decoders of the build the public Leios testnet runs
  * (ouroboros-consensus `2416493b`, `LeiosDemoTypes.hs`, `Ouroboros/Consensus/Leios/Types.hs`).
  * Byte strings are cborg's `decodeBytes`, definite only.
  */
private[protocol] object LeiosStream:
  private[protocol] type Result[A] = Either[LeiosWireError, A]
  private[protocol] final case class Cursor(input: Bytes, position: Int)
  private[protocol] type Decoder[A] = StateT[Result, Cursor, A]
  private[protocol] final case class Head(major: Int, argument: Option[BigInt])

  private[protocol] def pure[A](value: A): Decoder[A] = StateT.pure(value)
  private[protocol] def fail[A](error: LeiosWireError): Decoder[A] = StateT.liftF(Left(error))
  private[protocol] def check(condition: Boolean, error: => LeiosWireError): Decoder[Unit] =
    if condition then pure(()) else fail(error)
  private[protocol] val peek: Decoder[Int] = StateT { cursor =>
    cursor.input
      .lift(cursor.position)
      .toRight(LeiosWireError.Incomplete)
      .map(b => cursor -> (b & 255))
  }
  private[protocol] def take(length: BigInt): Decoder[Bytes] = StateT { cursor =>
    if length > cursor.input.size - cursor.position then Left(LeiosWireError.Incomplete)
    else
      val end = cursor.position + length.toInt
      Right(cursor.copy(position = end) -> cursor.input.slice(cursor.position, end))
  }
  private[protocol] val byte: Decoder[Int] = peek.flatMap(b => take(1).map(_ => b))
  private[protocol] val head: Decoder[Head] = byte.flatMap { first =>
    val ai = first & 31
    val argument: Decoder[Option[BigInt]] =
      if ai < 24 then pure(Some(BigInt(ai)))
      else if ai == 31 then pure(None)
      else if ai <= 27 then
        take(1 << (ai - 24)).map(bytes =>
          Some(bytes.value.foldLeft(BigInt(0))((n, b) => (n << 8) | BigInt(b & 255)))
        )
      else fail(LeiosWireError.Syntax(ProtocolError.ReservedCBORArgument))
    argument.map(Head(first >>> 5, _))
  }
  private[protocol] def unsigned(major: Int, max: BigInt, error: LeiosWireError): Decoder[BigInt] =
    head.flatMap {
      case Head(`major`, Some(value)) if value <= max => pure(value)
      case _                                          => fail(error)
    }
  private[protocol] def length(major: Int, error: LeiosWireError): Decoder[Option[BigInt]] =
    head.flatMap {
      case Head(`major`, size) if size.forall(_ <= Long.MaxValue) => pure(size)
      case _                                                      => fail(error)
    }
  private[protocol] def bytes(error: LeiosWireError): Decoder[Bytes] =
    head.flatMap {
      case Head(2, Some(size)) if size <= Long.MaxValue => take(size).map(_.compact)
      case _                                            => fail(error)
    }
  private[protocol] val break: Decoder[Boolean] = peek.flatMap { next =>
    if next == 255 then byte.as(true) else pure(false)
  }

  /** The entries of a collection read so far, newest first, and how many. */
  private[protocol] final case class Entries[A](count: Int, newestFirst: List[A]):
    def added(entry: A): Entries[A] = Entries(count + 1, entry :: newestFirst)
    def inOrder: Vector[A] = newestFirst.reverse.toVector

  private[protocol] object Entries:
    def none[A]: Entries[A] = Entries(0, Nil)

  /** The head of a collection of at most `maximum` entries, as Util.CBOR.decodeElemsUpTo reads it:
    * its length, definite or not, refused above the bound before any entry is read.
    */
  private[protocol] def collectionHead(
      tag: Int,
      field: LeiosField,
      major: Int,
      maximum: Int
  ): Decoder[Option[BigInt]] =
    length(major, LeiosWireError.BadField(tag, field)).flatMap { size =>
      check(
        size.forall(_ <= maximum),
        LeiosWireError.TooMany(tag, field, maximum, size.getOrElse(BigInt(maximum) + 1))
      ).as(size)
    }

  /** The next step of a collection whose head gave `size`, after the entries `read`: an indefinite
    * collection looks for its break before the bound, then decodes one entry
    * (Util.CBOR.decodeElemsUpTo). The collection once it has ended, else the entries with one more.
    */
  private[protocol] def collectionStep[A](
      tag: Int,
      field: LeiosField,
      maximum: Int,
      size: Option[BigInt],
      read: Entries[A]
  )(entry: (Int, Option[A]) => Decoder[A]): Decoder[Either[Entries[A], Vector[A]]] =
    size.fold(break)(n => pure(BigInt(read.count) == n)).flatMap { ended =>
      if ended then pure(Right(read.inOrder))
      else if read.count >= maximum then
        fail(LeiosWireError.TooMany(tag, field, maximum, BigInt(read.count) + 1))
      else entry(read.count, read.newestFirst.headOption).map(value => Left(read.added(value)))
    }

  /** The outer list of a message as `decodeRecordSum` reads it (`decodeListLikeT`, cardano-ledger
    * cf400247 `libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:116-140`): its length
    * (`decodeListLenOrIndef`), or none for an indefinite list.
    */
  private[protocol] enum Framing:
    case Definite(length: BigInt)
    case Indefinite

  /** The head of a message's outer list, definite or indefinite. */
  private[protocol] val framing: Decoder[Framing] =
    length(4, LeiosWireError.NotAnArray).map(_.fold(Framing.Indefinite)(Framing.Definite(_)))

  /** The end of `decodeRecordSum`, once the fields of message `tag` are read: a definite list of
    * `expected` items, the key included (`matchSize`), else `WrongArity`; an indefinite list closed
    * by its break, else `ExcessTerms` ("Excess terms in array").
    */
  private[protocol] def closed(framing: Framing, tag: Int, expected: Int): Decoder[Unit] =
    framing match
      case Framing.Definite(n) =>
        check(n == expected, LeiosWireError.WrongArity(tag, expected - 1, n - 1))
      case Framing.Indefinite =>
        break.flatMap(ended => check(ended, LeiosWireError.ExcessTerms(tag)))

  /** A definite length: cborg's `decodeListLen` or `decodeMapLen`, which refuse an indefinite one.
    */
  private[protocol] def definite(major: Int, error: LeiosWireError): Decoder[BigInt] =
    length(major, error).flatMap(_.fold(fail[BigInt](error))(pure))

  /** `enforceSize`: a definite list of exactly `size` items, checked before its fields. */
  private[protocol] def enforceSize(size: Int, error: LeiosWireError): Decoder[Unit] =
    definite(4, error).flatMap(n => check(n == size, error))

  /** `decodeFixedSized` of a `PackedBytes n` (`Cardano.Binary.FixedSizeCodec`: `decodeBytes`, then
    * the length), or `decodeRbHash` (`Leios/Types.hs:127-133`, ouroboros-consensus 2416493b): a
    * definite byte string of exactly `size` bytes.
    */
  private[protocol] def fixed(size: Int, error: LeiosWireError): Decoder[Bytes] =
    bytes(error).flatMap(b => check(b.size == size, error).as(b))

  /** `decodeRecordNamed` (cardano-ledger cf400247 `libs/cardano-ledger-binary/src/Cardano/Ledger/
    * Binary/Plain.hs:100-114`, through `decodeListLikeT`, `:125-141`): a record of `size` fields in
    * a definite or an indefinite list, its fields read first, and only then the definite length
    * matched (`matchSize`) or the indefinite list's break read; either failing is `error`.
    */
  private[protocol] def record[A](size: Int, error: LeiosWireError)(
      fields: Decoder[A]
  ): Decoder[A] =
    for
      framing <- length(4, error)
      value <- fields
      _ <- framing.fold(break.flatMap(ended => check(ended, error)))(n => check(n == size, error))
    yield value

  /** `decodeLeiosPoint` (ouroboros-consensus a65b396b
    * `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Leios/Types.hs:232-235`):
    * `decodeRecordNamed` of two fields ([[record]]), the slot a `Word64` and the endorser block
    * hash, 32 bytes.
    */
  private[protocol] def point(tag: Int): Decoder[EbPoint] =
    record(2, LeiosWireError.BadField(tag, LeiosField.Point))(
      for
        slot <- unsigned(0, Word64.Max, LeiosWireError.BadField(tag, LeiosField.Slot))
          .flatMap(n => StateT.liftF(Word64.from(n)))
        hash <- fixed(32, LeiosWireError.BadField(tag, LeiosField.Hash))
      yield EbPoint(slot, EbHash.fromBytes(hash))
    )

  /** `n` entries, as `replicateM` /`generateM` reads a counted collection: a reversed accumulator
    * and `tailRecM`, so a count from outside data is stack safe.
    */
  private[protocol] def repeat[A](n: BigInt)(entry: Int => Decoder[A]): Decoder[Vector[A]] =
    Monad[Decoder].tailRecM((0, List.empty[A])) { case (count, acc) =>
      if BigInt(count) >= n then pure(Right(acc.reverse.toVector))
      else entry(count).map(value => Left((count + 1, value :: acc)))
    }

  /** Whether `bytes` are UTF-8, as a text's bytes must be for cborg's `decodeString`. */
  private[protocol] def utf8(bytes: Bytes): Boolean =
    Either
      .catchNonFatal(
        StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(bytes.toArray))
      )
      .isRight

  /** The bytes of `parts`, one after another. */
  private[protocol] def concatenated(parts: List[Bytes]): Bytes =
    Bytes.wrap(Array.concat(parts.map(_.toArray)*))

  /** The position of the cursor. */
  private[protocol] val position: Decoder[Int] = StateT.inspect(_.position)

  /** Run `decoder` over `input` from its start: the value and the bytes consumed. */
  private[protocol] def run[A](decoder: Decoder[A], input: Bytes): Result[(A, Int)] =
    decoder.run(Cursor(input, 0)).map { case (cursor, value) => value -> cursor.position }

  /** Where a decoder run in steps stopped: short of input at the checkpoint `stage`, which begins
    * at `position`, or with its verdict on the message, the value and the bytes it took.
    */
  private[protocol] enum Resumed[+S, +A]:
    case Short(stage: S, position: Int)
    case Done(result: Result[(A, Int)])

  /** A message decoded in steps from the checkpoint `stage` at `position`, each step from where the
    * one before ended, until one gives the value, as cborg's incremental decoder
    * (`deserialiseIncremental`) reads a message token by token across the chunks it comes in and
    * fails at the first token it refuses. A step that runs short of input leaves its checkpoint, so
    * the next, longer prefix reads that step again and nothing before it: each step reads a bounded
    * number of heads, so a message that arrives in many parts is read once.
    */
  @tailrec private[protocol] def resume[S, A](stage: S, position: Int, input: Bytes)(
      step: S => Decoder[Either[S, A]]
  ): Resumed[S, A] =
    step(stage).run(Cursor(input, position)) match
      case Left(LeiosWireError.Incomplete) => Resumed.Short(stage, position)
      case Left(error)                     => Resumed.Done(Left(error))
      case Right((cursor, Left(next)))     => resume(next, cursor.position, input)(step)
      case Right((cursor, Right(value)))   => Resumed.Done(Right(value -> cursor.position))
