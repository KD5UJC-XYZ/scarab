// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.protocol

import xyz.kd5ujc.scarab.codec.Bytes
import scala.util.boundary

import ProtocolWire.{attempt, bad, get}
import ChainSync.{DecodeResult, Role}

/** Shared typed TxSubmission2 agency and envelope codec. Profiles own the protocol-specific ID and
  * transaction representations; the state machine and outer wire format are common.
  */
private[scarab] object TxSubmission2Engine:
  enum State:
    case Init, Idle, Txs, Done
    case Ids(blocking: Boolean)

  enum Message[+I, +B]:
    case Init
    case RequestIds(blocking: Boolean, acknowledge: Int, request: Int)
    case ReplyIds(offers: Vector[Offer[I]])
    case RequestTxs(ids: Vector[I])
    case ReplyTxs(originals: Vector[B])
    case Done

  final case class Offer[+I](transactionId: I, advertisedSize: Long)

  trait Profile[I, B]:
    def maxOriginalBytes: Int
    def maxAdvertisedSize: Long
    def maxMessageBytes(state: State): Int
    def writeId(value: I, state: State, writer: ProtocolWire.Writer)(using ProtocolWire.Scope): Unit
    def readId(reader: ProtocolWire.Reader)(using ProtocolWire.Scope): I
    private[protocol] def readIdResult(reader: ProtocolWire.Reader)(using
        ProtocolWire.Scope
    ): Either[ProtocolError, I] = Right(readId(reader))
    def readOfferArity(reader: ProtocolWire.Reader)(using ProtocolWire.Scope): BigInt =
      BigInt(reader.arrayLength())
    def readOfferSize(reader: ProtocolWire.Reader)(using ProtocolWire.Scope): BigInt =
      reader.uint().value
    def validateOffer(offer: Offer[I])(using ProtocolWire.Scope): Unit
    private[protocol] def validateOfferResult(offer: Offer[I])(using
        ProtocolWire.Scope
    ): Either[ProtocolError, Unit] = Right(validateOffer(offer))
    def writeBody(value: B, state: State, writer: ProtocolWire.Writer)(using
        ProtocolWire.Scope
    ): Unit
    def readBody(reader: ProtocolWire.Reader)(using ProtocolWire.Scope): B
    private[protocol] def bufferedControlTokens: Boolean = false
    private[protocol] def readBodyResult(reader: ProtocolWire.Reader)(using
        ProtocolWire.Scope
    ): Either[ProtocolError, B] = Right(readBody(reader))

  trait Codec[I, B]:
    def maxOriginalBytes: Int
    def maxAdvertisedSize: Long
    def maxMessageBytes(state: State): Int
    def advertisedSize(originalBytes: Int): Either[ProtocolError, Long]
    def bodyId(original: B): Either[ProtocolError, I]

    /** The bytes of `body`'s encoding as an item of `MsgReplyTxs`. */
    def bodySize(body: B): Either[ProtocolError, Long]
    def encode(state: State, sender: Role, message: Message[I, B]): Either[ProtocolError, Bytes]
    def decodePrefix(
        state: State,
        sender: Role,
        bytes: Bytes
    ): DecodeResult[Message[I, B]]

    /** [[decodePrefix]], resumed on each longer prefix of a message
      * ([[TxSubmission2Engine.incremental]]).
      */
    def incremental(state: State, sender: Role): IncrementalDecoder[Message[I, B]]
    private[scarab] def muxIncremental(
        state: State,
        sender: Role
    ): IncrementalDecoder[Message[I, B]] = incremental(state, sender)

  private[protocol] def codec[I, B](
      profile: Profile[I, B],
      size: Int => Either[ProtocolError, Long],
      identity: B => Either[ProtocolError, I]
  ): Codec[I, B] = new Codec[I, B]:
    def maxOriginalBytes: Int = profile.maxOriginalBytes
    def maxAdvertisedSize: Long = profile.maxAdvertisedSize
    def maxMessageBytes(state: State): Int = profile.maxMessageBytes(state)
    def advertisedSize(originalBytes: Int): Either[ProtocolError, Long] = size(originalBytes)
    def bodyId(original: B): Either[ProtocolError, I] = identity(original)
    def bodySize(body: B): Either[ProtocolError, Long] = attempt {
      val w = new ProtocolWire.Writer(
        ProtocolWire.Limits(
          profile.maxMessageBytes(State.Txs),
          profile.maxOriginalBytes,
          32,
          ProtocolWire.MaxItems,
          ProtocolWire.MaxItems
        )
      )
      profile.writeBody(body, State.Txs, w)
      w.result.size.toLong
    }
    def encode(state: State, sender: Role, message: Message[I, B]) =
      TxSubmission2Engine.encode(state, sender, message, profile)
    def decodePrefix(state: State, sender: Role, bytes: Bytes) =
      TxSubmission2Engine.decodePrefix(state, sender, bytes, profile)
    def incremental(state: State, sender: Role) =
      TxSubmission2Engine.incremental(state, sender, profile)
    override def muxIncremental(state: State, sender: Role) =
      TxSubmission2Engine.muxIncremental(state, sender, profile)

  /** Construct a typed profile from exact single-item codecs. The protocol engine owns the CBOR
    * envelope and enforces the current protocol state's byte bounds around each encoded item.
    */
  def fromCodecs[I, B](
      maxOriginalBytes: Int,
      maxAdvertisedSize: Long,
      maxMessageBytes: State => Int,
      encodeId: I => Either[ProtocolError, Bytes],
      decodeId: Bytes => Either[ProtocolError, I],
      encodeBody: B => Either[ProtocolError, Bytes],
      decodeBody: Bytes => Either[ProtocolError, B],
      checkOffer: Offer[I] => Either[ProtocolError, Unit],
      advertisedSize: Int => Either[ProtocolError, Long],
      bodyId: B => Either[ProtocolError, I]
  ): Either[ProtocolError, Codec[I, B]] =
    val states =
      Vector(State.Init, State.Idle, State.Ids(false), State.Ids(true), State.Txs, State.Done)
    val stateLimits = states.map(state => state -> maxMessageBytes(state)).toMap
    val validMessageLimits = stateLimits.forall { case (state, limit) =>
      if state == State.Done then limit >= 0 else limit > 0
    }
    if maxOriginalBytes <= 0 || maxAdvertisedSize <= 0 || maxAdvertisedSize > 0xffffffffL ||
      !validMessageLimits
    then Left(ProtocolError.InvalidTxSubmission2Limits)
    else
      val originalLimit = maxOriginalBytes
      val relayLimit = maxAdvertisedSize
      val messageLimit = maxMessageBytes
      val profile = new Profile[I, B]:
        val maxOriginalBytes = originalLimit
        val maxAdvertisedSize = relayLimit
        def maxMessageBytes(state: State): Int = messageLimit(state)
        private def limits(state: State) = ProtocolWire.Limits(
          maxMessageBytes(state),
          maxOriginalBytes,
          64,
          ProtocolWire.MaxItems,
          ProtocolWire.MaxItems
        )
        private def item(bytes: Bytes, state: State)(using ProtocolWire.Scope): Unit =
          get(ProtocolWire.validateItem(bytes, limits(state)))
        def writeId(value: I, state: State, writer: ProtocolWire.Writer)(using
            ProtocolWire.Scope
        ): Unit =
          val bytes = get(encodeId(value)); item(bytes, state); writer.raw(bytes)
        override private[protocol] def readIdResult(reader: ProtocolWire.Reader)(using
            ProtocolWire.Scope
        ): Either[ProtocolError, I] =
          decodeId(reader.muxItem())
        def readId(reader: ProtocolWire.Reader)(using ProtocolWire.Scope): I =
          get(readIdResult(reader))
        override def readOfferArity(reader: ProtocolWire.Reader)(using
            ProtocolWire.Scope
        ): BigInt =
          if reader.bufferedItems then reader.arrayArityBuffered() else super.readOfferArity(reader)
        override def readOfferSize(reader: ProtocolWire.Reader)(using
            ProtocolWire.Scope
        ): BigInt =
          if reader.bufferedItems then reader.uintBuffered().value else super.readOfferSize(reader)
        override private[protocol] def validateOfferResult(offer: Offer[I])(using
            ProtocolWire.Scope
        ): Either[ProtocolError, Unit] =
          checkOffer(offer)
        def validateOffer(offer: Offer[I])(using ProtocolWire.Scope): Unit =
          get(validateOfferResult(offer))
        def writeBody(value: B, state: State, writer: ProtocolWire.Writer)(using
            ProtocolWire.Scope
        ): Unit =
          val bytes = get(encodeBody(value)); item(bytes, state); writer.raw(bytes)
        override private[protocol] def readBodyResult(reader: ProtocolWire.Reader)(using
            ProtocolWire.Scope
        ): Either[ProtocolError, B] =
          decodeBody(reader.muxItem())
        def readBody(reader: ProtocolWire.Reader)(using ProtocolWire.Scope): B =
          get(readBodyResult(reader))
      Right(codec(profile, advertisedSize, bodyId))

  def transition[I, B](
      state: State,
      sender: Role,
      message: Message[I, B]
  ): Either[ProtocolError, State] =
    (state, sender, message) match
      case (State.Init, Role.Client, Message.Init)                => Right(State.Idle)
      case (State.Idle, Role.Server, Message.RequestIds(b, _, _)) => Right(State.Ids(b))
      case (State.Idle, Role.Server, Message.RequestTxs(_))       => Right(State.Txs)
      case (State.Ids(false), Role.Client, Message.ReplyIds(_))   => Right(State.Idle)
      case (State.Ids(true), Role.Client, Message.ReplyIds(xs)) if xs.nonEmpty => Right(State.Idle)
      case (State.Ids(true), Role.Client, Message.Done)                        => Right(State.Done)
      case (State.Txs, Role.Client, Message.ReplyTxs(_))                       => Right(State.Idle)
      case _ => Left(ProtocolError.TxSubmission2Agency(state, sender))

  def encode[I, B](
      state: State,
      sender: Role,
      message: Message[I, B],
      profile: Profile[I, B]
  ): Either[ProtocolError, Bytes] = attempt {
    get(transition(state, sender, message))
    val w = new ProtocolWire.Writer(
      ProtocolWire.Limits(
        profile.maxMessageBytes(state),
        profile.maxOriginalBytes,
        32,
        ProtocolWire.MaxItems,
        ProtocolWire.MaxItems
      )
    )
    def count(n: Int): Unit =
      if n < 0 || n > 65535 then bad(ProtocolError.CountOutsideUint16(BigInt(n)))
    def outer(n: Int, tag: Int): Unit = { w.head(4, n); w.head(0, tag) }
    // the lists are written whole, with no bound on their length but the state's byte limit
    // (`encodeTxSubmission2`, `TxSubmission2/Codec.hs:329-356`, ouroboros-network c45735a5 and
    // 4646039f)
    def list[A](items: Vector[A])(f: A => Unit): Unit =
      w.byte(0x9f); items.foreach(f); w.byte(0xff)
    message match
      case Message.Init => outer(1, 6)
      case Message.Done => outer(1, 4)
      case Message.RequestIds(blocking, ack, req) =>
        count(ack); count(req); outer(4, 0); w.bool(blocking); w.head(0, ack); w.head(0, req)
      case Message.ReplyIds(offers) =>
        outer(2, 1)
        list(offers) { offer =>
          profile.validateOffer(offer)
          w.head(4, 2); profile.writeId(offer.transactionId, state, w);
          w.head(0, offer.advertisedSize)
        }
      case Message.RequestTxs(ids) => outer(2, 2); list(ids)(profile.writeId(_, state, w))
      case Message.ReplyTxs(originals) =>
        outer(2, 3); list(originals)(profile.writeBody(_, state, w))
    w.result
  }

  /** The list of a message whose input ran out before it ended, with its elements read whole: a
    * longer prefix of the message goes on after them, so that each element is read once, as the
    * reference's codec reads each from the stream (`codecTxSubmission2`,
    * `ouroboros-network/protocols/lib/Ouroboros/Network/Protocol/TxSubmission2/Codec.hs`, decoded
    * through `mkCodecCborLazyBS`; c45735a5 and 4646039f).
    */
  enum Kept[+I, +B]:
    case Offers(listing: ProtocolWire.Listing[Offer[I]])
    case Ids(listing: ProtocolWire.Listing[I])
    case Bodies(listing: ProtocolWire.Listing[B])

  def decodePrefix[I, B](
      state: State,
      sender: Role,
      bytes: Bytes,
      profile: Profile[I, B]
  ): DecodeResult[Message[I, B]] = incremental(state, sender, profile).decodePrefix(bytes)

  private val MaxFinalSduBytes = 65535

  /** The decoder of one message, resumed on each longer prefix of it: the elements of its list read
    * whole are kept, and a longer prefix reads on from the first one that was not.
    */
  def incremental[I, B](
      state: State,
      sender: Role,
      profile: Profile[I, B]
  ): IncrementalDecoder[Message[I, B]] =
    incrementalDecoder(state, sender, profile, enforceCompletedLimit = true)

  private[scarab] def muxIncremental[I, B](
      state: State,
      sender: Role,
      profile: Profile[I, B]
  ): IncrementalDecoder[Message[I, B]] =
    incrementalDecoder(state, sender, profile, enforceCompletedLimit = false)

  private enum AttemptOutcome[+I, +B]:
    case Protocol(attempt: ProtocolWire.Attempt[Kept[I, B], Message[I, B]])
    case Overrun(kept: Option[Kept[I, B]], reader: ProtocolWire.Progress)
    case Embedded(error: ProtocolError)

  private def incrementalDecoder[I, B](
      state: State,
      sender: Role,
      profile: Profile[I, B],
      enforceCompletedLimit: Boolean
  ): IncrementalDecoder[Message[I, B]] = new IncrementalDecoder[Message[I, B]]:
    type Cursor = (Option[Kept[I, B]], ProtocolWire.Progress)
    val initial: Cursor = (None, ProtocolWire.Progress.none)
    def resume(cursor: Cursor, input: Bytes): (Cursor, DecodeResult[Message[I, B]]) =
      attempted(state, sender, input, profile, cursor._1, cursor._2, enforceCompletedLimit) match
        case AttemptOutcome.Embedded(err) => (initial, DecodeResult.Failed(err))
        case AttemptOutcome.Protocol(ProtocolWire.Attempt.Short(kept, progress)) =>
          ((kept, progress), DecodeResult.NeedMore)
        case AttemptOutcome.Overrun(_, _) =>
          (initial, DecodeResult.Failed(ProtocolError.MessageByteLimitExceeded))
        case AttemptOutcome.Protocol(ProtocolWire.Attempt.Done(result)) => (initial, result)

    override private[scarab] def resumeForMux(
        cursor: Cursor,
        input: Bytes
    ): (Cursor, Either[Unit, DecodeResult[Message[I, B]]]) =
      attempted(state, sender, input, profile, cursor._1, cursor._2, enforceCompletedLimit) match
        case AttemptOutcome.Embedded(err) => (initial, Right(DecodeResult.Failed(err)))
        case AttemptOutcome.Protocol(ProtocolWire.Attempt.Short(kept, progress)) =>
          ((kept, progress), Right(DecodeResult.NeedMore))
        case AttemptOutcome.Overrun(kept, progress) =>
          ((kept, progress), Left(()))
        case AttemptOutcome.Protocol(
              ProtocolWire.Attempt.Done(DecodeResult.Failed(ProtocolError.MessageByteLimitExceeded))
            ) if !enforceCompletedLimit =>
          (cursor, Left(()))
        case AttemptOutcome.Protocol(ProtocolWire.Attempt.Done(result)) =>
          (initial, Right(result))

  private def attempted[I, B](
      state: State,
      sender: Role,
      bytes: Bytes,
      profile: Profile[I, B],
      kept: Option[Kept[I, B]],
      from: ProtocolWire.Progress,
      enforceCompletedLimit: Boolean
  ): AttemptOutcome[I, B] =
    val limit = profile.maxMessageBytes(state)
    // Standalone decoding sees at most the state's byte budget plus one final 16-bit Ouroboros Mux
    // SDU payload (`65,535` bytes), preserving final-SDU diagnostics and short prefix messages
    // while bounding work independently of trailing list or buffer size.
    val viewCapLong = limit.toLong + MaxFinalSduBytes.toLong
    val view =
      if enforceCompletedLimit && bytes.size.toLong > viewCapLong then
        bytes.take(viewCapLong.min(Int.MaxValue.toLong).toInt)
      else bytes
    attempt {
      if state == State.Done || (state == State.Idle) != (sender == Role.Server) then
        bad(ProtocolError.WrongTxSubmission2Agency)
      val limits = ProtocolWire.Limits(
        limit,
        profile.maxOriginalBytes,
        32,
        ProtocolWire.MaxItems,
        ProtocolWire.MaxItems
      )
      ProtocolWire.Reader(view, limits, from, allowBufferedItems = !enforceCompletedLimit)
    }.fold(
      error => AttemptOutcome.Protocol(ProtocolWire.Attempt.Done(DecodeResult.Failed(error))),
      r =>
        boundary[AttemptOutcome[I, B]] {
          val embedded = summon[boundary.Label[AttemptOutcome[I, B]]]
          AttemptOutcome.Protocol(
            ProtocolWire.resumed[Kept[I, B], Message[I, B]](r) {
              def controlToken(buffered: Boolean): Int =
                if profile.bufferedControlTokens then r.controlHead(buffered)
                else if buffered then r.readBuffered()
                else r.read()
              // a list is read to its break whatever its length: the reference's codec bounds it by
              // nothing but the state's byte limit (`decodeSequenceLenIndef`,
              // `TxSubmission2/Codec.hs:407-436`, ouroboros-network c45735a5 and 4646039f)
              def list[A](listed: Option[ProtocolWire.Listing[A]])(
                  wrap: ProtocolWire.Listing[A] => Kept[I, B]
              )(f: ProtocolWire.Scope ?=> A): Vector[A] =
                val openList = controlToken(r.bufferedItems)
                if openList != 0x9f then bad(ProtocolError.ExpectedIndefiniteProtocolList)
                val start = r.mark
                val resumed = listed.filter(_.start == start)
                resumed.foreach(l => r.resumeAt(l.at))
                @scala.annotation.tailrec
                def loop(collected: Vector[A]): Vector[A] =
                  val at = r.mark
                  def short: Nothing =
                    ProtocolWire.keep(wrap(ProtocolWire.Listing(start, at, collected, -1L)), r)
                  def overrun: Nothing =
                    boundary.break(
                      AttemptOutcome.Overrun(
                        Some(wrap(ProtocolWire.Listing(start, at, collected, -1L))),
                        r.progress
                      )
                    )(using embedded)
                  view.lift(r.position) match
                    case None =>
                      if view.size > limit then
                        if !enforceCompletedLimit then overrun
                        else bad(ProtocolError.MessageByteLimitExceeded)
                      else short
                    case Some(b) if b == 0xff.toByte =>
                      r.readBuffered(); collected
                    case Some(_) =>
                      ProtocolWire.attempt(f) match
                        case Right(value) =>
                          r.settleChunked()
                          loop(collected :+ value)
                        case Left(error) if error.incomplete => short
                        case Left(ProtocolError.MessageByteLimitExceeded)
                            if !enforceCompletedLimit =>
                          overrun
                        case Left(error) => bad(error)
                loop(resumed.fold(Vector.empty[A])(_.collected))
              def uint16(): Int =
                val n =
                  if r.bufferedItems || profile.bufferedControlTokens then r.uintBuffered().value
                  else r.uint().value
                if n > 65535 then bad(ProtocolError.CountOutsideUint16(n))
                n.toInt
              val rawArity =
                if r.bufferedItems then r.arrayArityBuffered() else BigInt(r.arrayLength())
              val rawTag =
                if r.bufferedItems then r.uintBuffered().value else r.uint().value
              val arity = if rawArity > 4 then -1 else rawArity.toInt
              val tag = if rawTag > 6 then BigInt(-1) else rawTag
              val message: Message[I, B] = (state, arity, tag.toInt) match
                case (State.Init, 1, 6) if tag == 6 => Message.Init
                case (State.Idle, 4, 0) if tag == 0 =>
                  val blockingByte =
                    controlToken(r.bufferedItems || profile.bufferedControlTokens)
                  if blockingByte != 0xf4 && blockingByte != 0xf5 then
                    bad(ProtocolError.ExpectedBlockingBoolean)
                  val blocking = blockingByte == 0xf5
                  Message.RequestIds(blocking, uint16(), uint16())
                case (State.Ids(_), 2, 1) if tag == 1 =>
                  Message.ReplyIds(list(kept.collect { case Kept.Offers(l) => l })(Kept.Offers(_)) {
                    if profile.readOfferArity(r) != BigInt(2) then bad(ProtocolError.OfferArity)
                    val id = profile.readIdResult(r) match
                      case Right(value) => value
                      case Left(err) =>
                        boundary.break(AttemptOutcome.Embedded(err))(using embedded)
                    val size = profile.readOfferSize(r)
                    if size <= 0 || size > 0xffffffffL then bad(ProtocolError.SizeOutsideUint32)
                    val offer = Offer(id, size.toLong)
                    profile.validateOfferResult(offer) match
                      case Right(()) => ()
                      case Left(err) =>
                        boundary.break(AttemptOutcome.Embedded(err))(using embedded)
                    offer
                  })
                case (State.Idle, 2, 2) if tag == 2 =>
                  Message.RequestTxs(
                    list(kept.collect { case Kept.Ids(l) => l })(Kept.Ids(_)) {
                      profile.readIdResult(r) match
                        case Right(value) => value
                        case Left(err) =>
                          boundary.break(AttemptOutcome.Embedded(err))(using embedded)
                    }
                  )
                case (State.Txs, 2, 3) if tag == 3 =>
                  Message.ReplyTxs(
                    list(kept.collect { case Kept.Bodies(l) => l })(Kept.Bodies(_)) {
                      profile.readBodyResult(r) match
                        case Right(body) => body
                        case Left(err) =>
                          boundary.break(AttemptOutcome.Embedded(err))(using embedded)
                    }
                  )
                case (State.Ids(true), 1, 4) if tag == 4 => Message.Done
                case _ => bad(ProtocolError.UnknownTxSubmission2TagStateArity)
              get(transition(state, sender, message))
              if enforceCompletedLimit && r.position > limit then
                bad(ProtocolError.MessageByteLimitExceeded)
              DecodeResult.Decoded(message, r.position)
            }
          )
        }
    )

  def decode[I, B](
      state: State,
      sender: Role,
      bytes: Bytes,
      profile: Profile[I, B]
  ): Either[ProtocolError, Message[I, B]] =
    decodePrefix(state, sender, bytes, profile) match
      case DecodeResult.NeedMore      => Left(ProtocolError.TruncatedTxSubmission2Message)
      case DecodeResult.Failed(error) => Left(error)
      case DecodeResult.Decoded(message, n) =>
        if n == bytes.size then Right(message) else Left(ProtocolError.TrailingTxSubmission2Bytes)
