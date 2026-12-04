// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.protocol

import cats.data.StateT
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes

import LeiosFetch.{Message, State}
import LeiosWire.bitmapWord
import LeiosWord.{Word16, Word64}

/** The concrete LeiosFetch decoder, as the build the Leios testnet runs reads every message
  * (ouroboros-consensus `2416493b`, [[LeiosFetch]]): the message frame, the point
  * ([[LeiosStream.point]]), the endorser block (the bytes inside its tag 24, [[endorserBlock]]),
  * the bitmaps and `MsgLeiosBlockTxs`. Bounded collections reject their length before reading
  * entries; bitmap checks run before the next entry. Transactions and hashes use cborg's definite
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

    /** The bitmaps of `MsgLeiosBlockTxsRequest` for `point`, after the entries `read`, in a message
      * framed `framing`.
      */
    case Bitmaps(
        framing: Framing,
        point: EbPoint,
        size: Option[BigInt],
        read: Entries[(Word16, Word64)]
    )

    /** The `length` bytes of an endorser block inside its tag 24, from where the step begins
      * ([[endorserBlock]]).
      */
    case EndorserBlock(framing: Framing, length: BigInt)

    /** The transactions of `MsgLeiosBlockTxs`, after the transactions `read`. */
    case Transactions(framing: Framing, size: Option[BigInt], read: Entries[Bytes])

    /** `message` of key `tag`, its fields read: its frame closed next ([[LeiosStream.closed]]). */
    case Close(framing: Framing, tag: Int, expected: Int, message: Message)

  /** A message read from its start, before any step. */
  val start: (Checkpoint, Int) = (Checkpoint.Frame, 0)

  /** One entry of the bitmaps of `MsgLeiosBlockTxsRequest`, read as `decodeSizedNEIntMap` reads an
    * entry (`decodeIncreasingEntry`, ouroboros-consensus a65b396b
    * `Ouroboros/Consensus/Util/SparseBitmap.hs:295-306`): the window, a `Word16`
    * (`decodeTxsBitmap`, `MiniProtocol/LeiosFetch/Type.hs:422-430`), refused past the last window
    * (`decodeChunkIndex`, `SparseBitmap.hs:207-215`); then refused unless strictly after the window
    * before it; then its bitmap, a definite byte string (`decodeByteArray`, `:217-219`) of exactly
    * the 8 bytes of 64 bits with a bit set (`mkNonEmptyBitmap`, `Util/NonEmptyBitmap.hs:71-98`).
    * Every window is 64 transactions wide: the width of the bitmaps is [[LeiosFetch.MaxTxsPerEb]]
    * rounded up to whole windows (`txsBitmapTotalWidth`, `Type.hs:150-159`), so no bit of the last
    * window is refused here.
    */
  private def bitmap(tag: Int)(previous: Option[(Word16, Word64)]): Decoder[(Word16, Word64)] =
    for
      window <- unsigned(0, Word16.Max, LeiosWireError.BadField(tag, LeiosField.Word16))
        .flatMap(n => StateT.liftF(Word16.from(n)))
      _ <- check(
        window.toInt < LeiosFetch.MaxBitmapEntries,
        LeiosWireError.BitmapWindowOutOfRange(tag, window.toInt, LeiosFetch.MaxBitmapEntries)
      )
      _ <- check(
        previous.forall(_._1.toInt < window.toInt),
        LeiosWireError.BitmapWindowsNotAscending(tag, window.toInt)
      )
      raw <- bytes(LeiosWireError.BadField(tag, LeiosField.Bitmaps))
      _ <- check(
        raw.size == 8,
        LeiosWireError.BitmapNotEightBytes(tag, window.toInt, raw.size.toLong)
      )
      bits = bitmapWord(raw)
      _ <- check(bits.toBigInt != 0, LeiosWireError.ZeroBitmap(tag, window.toInt))
    yield window -> bits

  /** A collection that must hold at least one entry: refused with `none` when it ends empty, as
    * `decodeSizedNEIntMap` refuses a map of no entry (ouroboros-consensus a65b396b
    * `Util/SparseBitmap.hs:261-284`) and `decodeLeiosFetch` a `MsgLeiosBlockTxs` of no transaction
    * (`MiniProtocol/LeiosFetch/Type.hs:350-355`).
    */
  private def nonEmpty[S, A](
      step: Decoder[Either[S, Vector[A]]],
      none: LeiosWireError
  ): Decoder[Either[S, Vector[A]]] =
    step.flatMap {
      case Right(entries) if entries.isEmpty => fail(none)
      case other                             => pure(other)
    }

  /** The head of the endorser block of `MsgLeiosBlock`: `decodeSerialisedEndorserBlock`
    * (ouroboros-consensus 3d046fb64e `Leios/Types.hs:472-480`), `decodeNestedCborBytes`, the tag 24
    * (`decodeTag`, at any width) and the head of a definite byte string (cborg's `decodeBytes`):
    * the length of the bytes inside it, which [[endorserBlock]] reads.
    */
  private val embeddedBlock: Decoder[BigInt] =
    val error = LeiosWireError.BadField(2, LeiosField.EndorserBlock)
    unsigned(6, Word64.Max, error).flatMap(tag => check(tag == 24, error)) *>
      head.flatMap {
        case Head(2, Some(length)) => pure(length)
        case _                     => fail(error)
      }

  /** The endorser block's `length` bytes, once all have arrived, as they came: refused beyond
    * `maxEndorserBlockBytesSize` ([[LeiosFetch.MaxEbBytes]]) after they are read, as
    * `decodeSerialisedEndorserBlock` refuses them, and otherwise not decoded: whether they are an
    * endorser block is the client's to judge, once it has checked their hash (`processLeiosBlock`,
    * `Client/Replies.hs:257-287`, ouroboros-consensus 3d046fb64e). [[LeiosFetch]] says why this is
    * the one place of the format.
    */
  private def endorserBlock(
      framing: Framing,
      length: BigInt
  ): Decoder[Either[Checkpoint, Message]] =
    take(length).flatMap(bytes =>
      check(
        length <= LeiosFetch.MaxEbBytes,
        LeiosWireError.EndorserBlockTooLarge(bytes.size.toLong, LeiosFetch.MaxEbBytes)
      ).as(Left(Checkpoint.Close(framing, 2, 2, Message.Block(bytes))))
    )

  private def transaction(index: Int): Decoder[Bytes] =
    val error = LeiosWireError.BadTransaction(index)
    unsigned(6, Word64.Max, error).flatMap(tag => check(tag == 24, error)) *> bytes(error)

  /** The frame of `decode` of `codecLeiosFetch` (ouroboros-consensus a65b396b
    * `Ouroboros/Consensus/MiniProtocol/LeiosFetch/Type.hs:282-285, 337-361`): `decodeRecordSum`,
    * the outer list definite or indefinite (`decodeListLenOrIndef`) and `decodeWord`, then the key
    * matched with the state and the message's fields read, and only then its length checked, or the
    * break of an indefinite list read ([[LeiosStream.closed]], `Close`). The point, and the head of
    * the collection that follows, are read in the same step.
    */
  private def frame(state: State): Decoder[Either[Checkpoint, Message]] =
    for
      f <- framing
      tag <- unsigned(0, Word64.Max, LeiosWireError.BadField(-1, LeiosField.Word64))
      next <- (state, tag) match
        case (State.Idle, t) if t == 0 => pure(Left(Checkpoint.Close(f, 0, 1, Message.Done)))
        case (State.Idle, t) if t == 1 =>
          point(1).map(p => Left(Checkpoint.Close(f, 1, 2, Message.BlockRequest(p))))
        case (State.Idle, t) if t == 3 =>
          (
            point(3),
            collectionHead(3, LeiosField.Bitmaps, 5, LeiosFetch.MaxBitmapEntries)
          ).mapN((p, n) => Left(Checkpoint.Bitmaps(f, p, n, Entries.none)))
        case (State.Block, t) if t == 2 =>
          embeddedBlock.map(n => Left(Checkpoint.EndorserBlock(f, n)))
        case (State.BlockTxs, t) if t == 4 =>
          collectionHead(4, LeiosField.Transactions, 4, LeiosFetch.MaxTxsPerEb)
            .map(n => Left(Checkpoint.Transactions(f, n, Entries.none)))
        case (_, t) if t <= 4 => fail(LeiosWireError.NotAdmitted(t.toInt))
        case (_, t)           => fail(LeiosWireError.UnknownTag(t))
    yield next

  /** One step of a message of `state` from `stage`: the frame, or one entry of its collection. */
  private def step(state: State)(stage: Checkpoint): Decoder[Either[Checkpoint, Message]] =
    stage match
      case Checkpoint.Frame => frame(state)
      case Checkpoint.Bitmaps(f, p, size, read) =>
        nonEmpty(
          collectionStep(3, LeiosField.Bitmaps, LeiosFetch.MaxBitmapEntries, size, read)(
            (_, previous) => bitmap(3)(previous)
          ),
          LeiosWireError.NoBitmaps(3)
        ).map(
          _.fold(
            entries => Left(Checkpoint.Bitmaps(f, p, size, entries)),
            b => Left(Checkpoint.Close(f, 3, 3, Message.BlockTxsRequest(p, TxBitmaps(b))))
          )
        )
      case Checkpoint.EndorserBlock(f, length) => endorserBlock(f, length)
      case Checkpoint.Transactions(f, size, read) =>
        nonEmpty(
          collectionStep(4, LeiosField.Transactions, LeiosFetch.MaxTxsPerEb, size, read)(
            (index, _) => transaction(index)
          ),
          LeiosWireError.NoTransactions
        ).map(
          _.fold(
            entries => Left(Checkpoint.Transactions(f, size, entries)),
            txs => Left(Checkpoint.Close(f, 4, 2, Message.BlockTxs(txs)))
          )
        )
      case Checkpoint.Close(f, tag, expected, message) =>
        closed(f, tag, expected).as(Right(message))

  /** A message of `state` read on from the checkpoint `at` of a shorter prefix of `input`. */
  def resumed(state: State, at: (Checkpoint, Int), input: Bytes): Resumed[Checkpoint, Message] =
    resume(at._1, at._2, input)(step(state))

  /** A message of `state` read from the start of `input`. */
  def decode(state: State, input: Bytes): Result[(Message, Int)] =
    resumed(state, start, input) match
      case Resumed.Short(_, _)  => Left(LeiosWireError.Incomplete)
      case Resumed.Done(result) => result
