// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.protocol

import cats.data.StateT
import cats.syntax.all.*
import scala.annotation.tailrec
import xyz.kd5ujc.scarab.codec.Bytes

import LeiosFetch.{Message, State}
import LeiosWord.{Word16, Word64}

/** The concrete LeiosFetch decoder, as the build the Leios testnet runs reads every message
  * (ouroboros-consensus `2416493b`, [[LeiosFetch]]): the message frame, the point
  * ([[LeiosStream.point]]), the endorser block (as e22007791 reads it, [[endorserBlock]]), the
  * bitmaps and `MsgLeiosBlockTxs`. Bounded collections reject their length before reading entries;
  * bitmap checks run before the next entry. Transactions and hashes use cborg's definite
  * decodeBytes. Protocol byte limits belong to the receiving driver, not the CBOR codec.
  *
  * A message is read in steps ([[LeiosStream.resume]]): the frame, with the point and the head of
  * the collection that follows, then each entry of the collection. A prefix that runs out of input
  * waits at the step it is in, and a token the codec refuses fails the message as soon as it has
  * arrived, however the message is cut into parts, as cborg's decoder fails a message the driver
  * feeds it chunk by chunk (`runDecoderWithLimit`).
  */
private[protocol] object LeiosFetchDecoder:
  import LeiosStream.*

  /** Where the decoding of a message stands between its steps. */
  enum Checkpoint:
    case Frame

    /** The bitmaps of `MsgLeiosBlockTxsRequest` for `point`, after the entries `read`. */
    case Bitmaps(point: EbPoint, size: Option[BigInt], read: Entries[(Word16, Word64)])

    /** The endorser block, read as a term and written again ([[endorserBlock]]): the items open
      * around the cursor, innermost first; the indefinite string whose chunks are being read, by
      * its major type; and the bytes written before the cursor, newest first, `size` of them.
      */
    case EndorserBlock(open: List[Open], chunks: Option[Int], written: List[Bytes], size: Long)

    /** The transactions of `MsgLeiosBlockTxs`, after the transactions `read`. */
    case Transactions(size: Option[BigInt], read: Entries[Bytes])

  /** An item of the endorser block's term that is open: its items follow it. */
  enum Open:
    /** A definite array or map, or a tag: the items it still needs (a map's keys and values both
      * count, a tag's one item).
      */
    case Items(remaining: BigInt)

    /** An indefinite array, which a break closes. */
    case OpenItems

    /** An indefinite map, which a break closes where its next item would be a key (`key`). */
    case OpenEntries(key: Boolean)

  /** A message read from its start, before any step. */
  val start: (Checkpoint, Int) = (Checkpoint.Frame, 0)

  private def bitmap(tag: Int)(previous: Option[(Word16, Word64)]): Decoder[(Word16, Word64)] =
    for
      window <- unsigned(0, Word16.Max, LeiosWireError.BadField(tag, LeiosField.Word16))
        .flatMap(n => StateT.liftF(Word16.from(n)))
      bitmap <- unsigned(0, Word64.Max, LeiosWireError.BadField(tag, LeiosField.Word64))
        .flatMap(n => StateT.liftF(Word64.from(n)))
      _ <- check(bitmap.toBigInt != 0, LeiosWireError.ZeroBitmap(tag, window.toInt))
      _ <- check(
        window.toInt < LeiosFetch.MaxBitmapEntries,
        LeiosWireError.BitmapWindowOutOfRange(tag, window.toInt, LeiosFetch.MaxBitmapEntries)
      )
      _ <- check(
        previous.forall(_._1.toInt < window.toInt),
        LeiosWireError.BitmapWindowsNotAscending(tag, window.toInt)
      )
    yield window -> bitmap

  /** The endorser block of `MsgLeiosBlock`: `decodeSerialisedEndorserBlock` (ouroboros-consensus
    * e22007791 `Leios/Types.hs:466-479`), `encodeTerm <$> decodeTerm`, any one CBOR item read as
    * cborg's `decodeTerm` reads it and written again as its `encodeTerm` writes the term
    * (`cborg/src/Codec/CBOR/Term.hs`, cborg 0.2.10.0, as [[Handshake.Term]] reads and writes one):
    * every integer, length and tag in its shortest head, an indefinite array, map or string kept
    * indefinite, a string's empty chunks dropped, a bignum (the heads `0xc2` and `0xc3` over a
    * definite byte string, which cborg reads as an integer) written as the integer it is, a float
    * kept at its width. The bytes written are refused beyond `maxEndorserBlockBytesSize`
    * ([[LeiosFetch.MaxEbBytes]]). Whether they are an endorser block is the client's to judge, once
    * it has checked their hash (`processLeiosBlock`, `Client/Replies.hs:257-287`).
    *
    * A step reads every head the input holds and, where the input ends inside one, leaves its
    * checkpoint after the last whole head, so a block that arrives in many parts is read once. The
    * input's heads that are already as they are written again are not copied one by one: what is
    * written is the runs of input that stay as they came, and what is written again between them.
    */
  private def endorserBlock(
      open: List[Open],
      chunks: Option[Int],
      written: List[Bytes],
      size: Long
  ): Decoder[Either[Checkpoint, Message]] =
    StateT(cursor =>
      TermReader
        .read(cursor.input, cursor.position, open, chunks, written, size)
        .map((at, result) => (cursor.copy(position = at), result))
    )

  /** The reader of an endorser block's term ([[endorserBlock]]) over the bytes of the message. */
  private object TermReader:
    /** A head at a position: its major type, its additional information, its argument as an
      * unsigned 64-bit number (none for an indefinite length or a break) and where it ends.
      */
    private final case class Head(major: Int, ai: Int, argument: Option[Long], end: Int)

    /** What one head gives: none while the input ends inside it; or where it ends, its bytes
      * written again (none where they stay as they came), the items and the string open after it,
      * and whether the term has ended.
      */
    private enum Next:
      case Short
      case Token(end: Int, out: Option[Bytes], open: List[Open], chunks: Option[Int], done: Boolean)

    def read(
        input: Bytes,
        start: Int,
        open: List[Open],
        chunks: Option[Int],
        written: List[Bytes],
        size: Long
    ): Result[(Int, Either[Checkpoint, Message])] =
      // from `run` to `at` the input is written as it came; `size` counts it
      @tailrec def go(
          at: Int,
          run: Int,
          open: List[Open],
          chunks: Option[Int],
          written: List[Bytes],
          size: Long
      ): Result[(Int, Either[Checkpoint, Message])] =
        def kept(until: Int): List[Bytes] =
          if until > run then input.slice(run, until) :: written else written
        next(input, at, open, chunks) match
          case Left(error) => Left(error)
          case Right(Next.Short) =>
            if at == start then Left(LeiosWireError.Incomplete)
            else Right((at, Left(Checkpoint.EndorserBlock(open, chunks, kept(at), size))))
          case Right(Next.Token(end, out, after, string, done)) =>
            val (more, nextRun, total) = out match
              case None => (written, run, size + (end - at))
              case Some(bytes) =>
                ((if bytes.isEmpty then kept(at) else bytes :: kept(at)), end, size + bytes.size)
            if !done then go(end, nextRun, after, string, more, total)
            else if total > LeiosFetch.MaxEbBytes then
              Left(LeiosWireError.EndorserBlockTooLarge(total, LeiosFetch.MaxEbBytes))
            else
              val parts = if end > nextRun then input.slice(nextRun, end) :: more else more
              Right((end, Right(Message.Block(LeiosStream.concatenated(parts.reverse)))))
      go(start, start, open, chunks, written, size)

    // an item has ended at `end`, in the items `around` it: the innermost takes it, and ends too
    // once it has them all
    private def ended(end: Int, out: Option[Bytes], around: List[Open]): Next =
      @tailrec def close(open: List[Open]): Option[List[Open]] = open match
        case Nil                              => None
        case Open.Items(n) :: outer if n == 1 => close(outer)
        case Open.Items(n) :: outer           => Some(Open.Items(n - 1) :: outer)
        case Open.OpenItems :: _              => Some(open)
        case Open.OpenEntries(key) :: outer   => Some(Open.OpenEntries(!key) :: outer)
      close(around).fold(Next.Token(end, out, Nil, None, done = true))(still =>
        Next.Token(end, out, still, None, done = false)
      )

    private def next(
        input: Bytes,
        at: Int,
        open: List[Open],
        chunks: Option[Int]
    ): Result[Next] =
      val isBreak = input.lift(at).contains(0xff.toByte)
      chunks match
        // the string's break ends it, an item of the containers open around it
        case Some(_) if isBreak => Right(ended(at + 1, None, open))
        case Some(major) =>
          headAt(input, at).flatMap {
            case None => Right(Next.Short)
            case Some(Head(`major`, ai, Some(n), end)) =>
              string(input, major, ai, n, end).map(_.fold(Next.Short) { (stop, payload, out) =>
                Next.Token(
                  stop,
                  if payload.isEmpty then Some(Bytes.empty) else out,
                  open,
                  chunks,
                  done = false
                )
              })
            case Some(_) => Left(LeiosWireError.Syntax(ProtocolError.InvalidIndefiniteStringChunk))
          }
        // a break ends the innermost indefinite container, an item of those around it
        case None if isBreak && open.headOption.exists {
              case Open.OpenItems | Open.OpenEntries(true) => true
              case _                                       => false
            } =>
          Right(ended(at + 1, None, open.drop(1)))
        case None =>
          headAt(input, at).flatMap {
            case None       => Right(Next.Short)
            case Some(head) => item(input, head, open)
          }

    /** The item whose head is `head`, as `decodeTerm` reads it by its token type. */
    private def item(input: Bytes, head: Head, open: List[Open]): Result[Next] =
      val Head(major, ai, argument, end) = head
      def opened(out: Option[Bytes], item: Open) =
        Next.Token(end, out, item :: open, None, done = false)
      // the head as it came, unless it is not its shortest
      def headOut(n: Long) = Option.when(shortestAi(n) != ai)(shortest(major, n))
      (major, argument) match
        // an integer: `TInt` or `TInteger`, written in its shortest head
        case (0 | 1, Some(n)) => Right(ended(end, headOut(n), open))
        case (2 | 3, None) =>
          Right(Next.Token(end, None, open, Some(major), done = false))
        case (2 | 3, Some(n)) =>
          string(input, major, ai, n, end).map(
            _.fold(Next.Short)((stop, _, out) => ended(stop, out, open))
          )
        case (4 | 5, None) =>
          Right(opened(None, if major == 4 then Open.OpenItems else Open.OpenEntries(true)))
        // a length cborg's `Int` does not hold (`word64ToInt`)
        case (4 | 5, Some(n)) if n < 0 => Left(LeiosWireError.BadField(2, LeiosField.EndorserBlock))
        case (4 | 5, Some(n)) =>
          if n == 0 then Right(ended(end, headOut(n), open))
          else
            Right(opened(headOut(n), Open.Items(if major == 5 then BigInt(n) * 2 else BigInt(n))))
        // `0xc2` and `0xc3` are cborg's `TypeInteger`: a bignum over a definite byte string
        case (6, Some(_)) if ai == 2 || ai == 3 =>
          headAt(input, end).flatMap {
            case None => Right(Next.Short)
            case Some(Head(2, _, Some(n), from)) if n >= 0 =>
              Right(
                if from.toLong + n > input.size then Next.Short
                else
                  val stop = from + n.toInt
                  val magnitude = BigInt(1, input.slice(from, stop).toArray)
                  ended(stop, Some(integer(if ai == 2 then magnitude else -1 - magnitude)), open)
              )
            case Some(_) => Left(LeiosWireError.BadField(2, LeiosField.EndorserBlock))
          }
        case (6, Some(tag)) => Right(opened(headOut(tag), Open.Items(1)))
        // a boolean, null or simple value in the head of its value (`encodeSimple`: `0xe0 + n` up
        // to 23, else `0xf8 n`), a float at its width, its bits as they came
        case (7, Some(n)) if ai == 24 =>
          Right(ended(end, Option.when(n <= 23)(Bytes.wrap(Array((0xe0 + n.toInt).toByte))), open))
        case (7, Some(_)) => Right(ended(end, None, open))
        case (7, None)    => Left(LeiosWireError.Syntax(ProtocolError.UnexpectedBreak))
        case _            => Left(LeiosWireError.Syntax(ProtocolError.ReservedCBORArgument))

    /** A definite string's `n` bytes after its head, which ends at `from`, once they have all
      * arrived: where it ends, its payload and its bytes written again (none where they stay as
      * they came). A text's must be UTF-8, as `decodeString` decodes them.
      */
    private def string(
        input: Bytes,
        major: Int,
        ai: Int,
        n: Long,
        from: Int
    ): Result[Option[(Int, Bytes, Option[Bytes])]] =
      if n < 0 then Left(LeiosWireError.BadField(2, LeiosField.EndorserBlock))
      else if from.toLong + n > input.size then Right(None)
      else
        val stop = from + n.toInt
        val payload = input.slice(from, stop)
        if major == 3 && !LeiosStream.utf8(payload) then
          Left(LeiosWireError.Syntax(ProtocolError.InvalidUTF8))
        else
          Right(
            Some((stop, payload, Option.when(shortestAi(n) != ai)(shortest(major, n) ++ payload)))
          )

    /** The head at `at`, none while the input ends inside it. */
    private def headAt(input: Bytes, at: Int): Result[Option[Head]] =
      input.lift(at) match
        case None => Right(None)
        case Some(b) =>
          val first = b & 0xff
          val ai = first & 31
          if ai < 24 then Right(Some(Head(first >>> 5, ai, Some(ai.toLong), at + 1)))
          else if ai == 31 then Right(Some(Head(first >>> 5, ai, None, at + 1)))
          else if ai <= 27 then
            val width = 1 << (ai - 24)
            Right(
              input
                .bigEndian(at + 1, width)
                .map(n => Head(first >>> 5, ai, Some(n), at + 1 + width))
            )
          else Left(LeiosWireError.Syntax(ProtocolError.ReservedCBORArgument))

    /** The additional information of the shortest head of the unsigned 64-bit `n`. */
    private def shortestAi(n: Long): Int =
      if n >= 0 && n < 24 then n.toInt
      else if n >= 0 && n < 0x100L then 24
      else if n >= 0 && n < 0x10000L then 25
      else if n >= 0 && n < 0x100000000L then 26
      else 27

    /** The head of major type `major` with the unsigned 64-bit argument `n`, in its shortest form.
      */
    private def shortest(major: Int, n: Long): Bytes =
      val ai = shortestAi(n)
      val width = if ai < 24 then 0 else 1 << (ai - 24)
      Bytes.wrap(
        ((major << 5) | ai).toByte +: Array.tabulate(width)(i =>
          (n >>> (8 * (width - 1 - i))).toByte
        )
      )

    /** `encodeInteger`: in a head of major type 0 or 1 where it fits one, else as a bignum, its
      * magnitude's bytes without leading zeros.
      */
    private def integer(value: BigInt): Bytes =
      val word = BigInt(1) << 64
      if value >= 0 && value < word then shortest(0, value.toLong)
      else if value < 0 && -1 - value < word then shortest(1, (-1 - value).toLong)
      else
        val magnitude = if value >= 0 then value else -1 - value
        val bytes = magnitude.toByteArray.dropWhile(_ == 0)
        Bytes.wrap(Array((if value >= 0 then 0xc2 else 0xc3).toByte)) ++
          shortest(2, bytes.length.toLong) ++ Bytes.wrap(bytes)

  private def transaction(index: Int): Decoder[Bytes] =
    val error = LeiosWireError.BadTransaction(index)
    unsigned(6, Word64.Max, error).flatMap(tag => check(tag == 24, error)) *> bytes(error)

  /** The frame of `decode` of `codecLeiosFetch` (ouroboros-consensus `2416493b`,
    * `LeiosDemoOnlyTestFetch.hs:279-282, 350-388`): `decodeListLen`, a definite list only, and
    * `decodeWord`, then the length and the key are matched together with the state before any field
    * is read, so a list of another length is refused before its fields. The point, and the head of
    * the collection that follows, are read in the same step.
    */
  private def frame(state: State): Decoder[Either[Checkpoint, Message]] =
    for
      size <- definite(4, LeiosWireError.NotAnArray)
      tag <- unsigned(0, Word64.Max, LeiosWireError.BadField(-1, LeiosField.Word64))
      next <- (state, tag) match
        case (State.Idle, t) if t == 0 => fields(0, size, 1)(pure(Right(Message.Done)))
        case (State.Idle, t) if t == 1 =>
          fields(1, size, 2)(point(1).map(p => Right(Message.BlockRequest(p))))
        case (State.Idle, t) if t == 3 =>
          fields(3, size, 3)(
            (
              point(3),
              collectionHead(3, LeiosField.Bitmaps, 5, LeiosFetch.MaxBitmapEntries)
            ).mapN((p, n) => Left(Checkpoint.Bitmaps(p, n, Entries.none)))
          )
        case (State.Block, t) if t == 2 =>
          fields(2, size, 2)(pure(Left(Checkpoint.EndorserBlock(Nil, None, Nil, 0L))))
        case (State.BlockTxs, t) if t == 4 =>
          fields(4, size, 2)(
            collectionHead(4, LeiosField.Transactions, 4, LeiosFetch.MaxTxsPerEb)
              .map(n => Left(Checkpoint.Transactions(n, Entries.none)))
          )
        case (_, t) if t <= 4 => fail(LeiosWireError.NotAdmitted(t.toInt))
        case (_, t)           => fail(LeiosWireError.UnknownTag(t))
    yield next

  /** One step of a message of `state` from `stage`: the frame, or one entry of its collection. */
  private def step(state: State)(stage: Checkpoint): Decoder[Either[Checkpoint, Message]] =
    stage match
      case Checkpoint.Frame => frame(state)
      case Checkpoint.Bitmaps(p, size, read) =>
        collectionStep(3, LeiosField.Bitmaps, LeiosFetch.MaxBitmapEntries, size, read)(
          (_, previous) => bitmap(3)(previous)
        ).map(
          _.bimap(Checkpoint.Bitmaps(p, size, _), b => Message.BlockTxsRequest(p, TxBitmaps(b)))
        )
      case Checkpoint.EndorserBlock(open, chunks, written, size) =>
        endorserBlock(open, chunks, written, size)
      case Checkpoint.Transactions(size, read) =>
        collectionStep(4, LeiosField.Transactions, LeiosFetch.MaxTxsPerEb, size, read)((index, _) =>
          transaction(index)
        ).map(_.bimap(Checkpoint.Transactions(size, _), Message.BlockTxs(_)))

  /** A message of `state` read on from the checkpoint `at` of a shorter prefix of `input`. */
  def resumed(state: State, at: (Checkpoint, Int), input: Bytes): Resumed[Checkpoint, Message] =
    resume(at._1, at._2, input)(step(state))

  /** A message of `state` read from the start of `input`. */
  def decode(state: State, input: Bytes): Result[(Message, Int)] =
    resumed(state, start, input) match
      case Resumed.Short(_, _)  => Left(LeiosWireError.Incomplete)
      case Resumed.Done(result) => result

  /** The fields of message `tag` when the list has the `expected` length, key included. */
  private def fields[A](tag: Int, size: BigInt, expected: Int)(body: Decoder[A]): Decoder[A] =
    check(size == expected, LeiosWireError.WrongArity(tag, expected - 1, size - 1)) *> body
