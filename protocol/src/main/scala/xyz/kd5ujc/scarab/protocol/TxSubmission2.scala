// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.protocol

import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor}

import ChainSync.Role
import ProtocolWire.{attempt, bad, get}

/** TxSubmission2's wire profiles: [[eraCodec]], the primary multi-era codec whose transactions and
  * ids are the hard-fork combinator's of every Shelley-based era (`Shelley` through `Dijkstra`),
  * which the node runs, and [[codec]], the view of Conway's alone kept for the `Message`
  * upstream-mock facade. Source pins and local policy: docs/design/network-limits.md.
  */
object TxSubmission2:
  val MiniProtocolId = 4

  /** The most bytes of one transaction this codec carries, a bound of Scarab's own: the reference's
    * codec bounds a transaction only by the byte limit of the `MsgReplyTxs` around it
    * (`TxSubmission2/Codec.hs:47-59, 432-436`, ouroboros-network c45735a5). The number is the
    * reference's `max_TX_SIZE`, the transaction size its request budget and ingress queue are sized
    * for (`TxSubmission/Inbound/V2/Policy.hs:18-27`), taken here on the transaction's own bytes, so
    * that a transaction of 65,536 bytes to the ledger is carried in its form with the validity
    * flag, a byte longer. The difference and its reason: docs/design/network-limits.md.
    */
  val MaxOriginalBytes = 65540

  /** The largest advertised size of an offer whose transaction is asked for; an offer above it is
    * passed over and the peer kept. It is a number of its own, 65,552, not derived from
    * [[MaxOriginalBytes]]: the advertised size of the largest transaction carried is 65,549
    * ([[advertisedSize]]), and a higher ceiling would only ask for more transactions whose delivery
    * ends the connection.
    */
  val MaxAdvertisedSize = 65552L

  /** The byte limit of a message in `StTxIds` and `StTxs`, the reference's `largeByteLimit`
    * ([[maxMessageBytes]]).
    */
  val MaxMessageBytes = 2500000
  type State = TxSubmission2Engine.State
  val State = TxSubmission2Engine.State
  enum Message:
    case Init
    case RequestIds(blocking: Boolean, acknowledge: Int, request: Int)
    case ReplyIds(offers: Vector[RelayOffer])
    case RequestTxs(ids: Vector[Bytes])
    case ReplyTxs(originals: Vector[Bytes])
    case Done

  private[scarab] def toEngine(message: Message): TxSubmission2Engine.Message[Bytes, Bytes] =
    message match
      case Message.Init => TxSubmission2Engine.Message.Init
      case Message.RequestIds(blocking, acknowledge, request) =>
        TxSubmission2Engine.Message.RequestIds(blocking, acknowledge, request)
      case Message.ReplyIds(offers) =>
        TxSubmission2Engine.Message.ReplyIds(
          offers.map(o => TxSubmission2Engine.Offer(o.transactionId, o.advertisedSize))
        )
      case Message.RequestTxs(ids)     => TxSubmission2Engine.Message.RequestTxs(ids)
      case Message.ReplyTxs(originals) => TxSubmission2Engine.Message.ReplyTxs(originals)
      case Message.Done                => TxSubmission2Engine.Message.Done

  private[scarab] def fromEngine(message: TxSubmission2Engine.Message[Bytes, Bytes]): Message =
    message match
      case TxSubmission2Engine.Message.Init => Message.Init
      case TxSubmission2Engine.Message.RequestIds(blocking, acknowledge, request) =>
        Message.RequestIds(blocking, acknowledge, request)
      case TxSubmission2Engine.Message.ReplyIds(offers) =>
        Message.ReplyIds(offers.map(o => RelayOffer(o.transactionId, o.advertisedSize)))
      case TxSubmission2Engine.Message.RequestTxs(ids)     => Message.RequestTxs(ids)
      case TxSubmission2Engine.Message.ReplyTxs(originals) => Message.ReplyTxs(originals)
      case TxSubmission2Engine.Message.Done                => Message.Done

  /** How the transactions of each era are read: the reference's TxSubmission2 codec takes the
    * transaction decoder of the block type (`codecTxSubmission2` over `decodeNodeToNode`,
    * `Ouroboros/Consensus/Network/NodeToNode.hs`, ouroboros-consensus 82ecba32), which for a
    * `GenTx` is the era's own after the hard-fork combinator's era index (`dispatchDecoder`,
    * `HardFork/Combinator/Serialisation/SerialiseNodeToNode.hs:80-109,156-159`), and for a
    * Shelley-based era is the ledger's decoder of the transaction inside CBOR-in-CBOR
    * (`unwrapCBORinCBOR (eraDecoder @era decCBOR)`, `Shelley/Ledger/Mempool.hs:261-266`).
    *
    * [[body(Bytes, Era)]] and [[read(Bytes, Era)]] are the primary multi-era entry points for
    * Shelley-based eras (`Shelley` through `Dijkstra`). The 1-argument [[body(Bytes)]] and
    * [[read(Bytes)]] methods remain for the Conway upstream-mock facade ([[codec]]) until all
    * callers migrate off Conway-only readers.
    */
  trait TransactionReader:
    /** The bytes of the body of the Conway transaction `original` for the Conway-only facade. */
    def body(original: Bytes): Either[ProtocolError, Bytes]

    /** [[body]] once Conway's decoders have read the whole transaction `original` for the
      * Conway-only facade (#708).
      */
    def read(original: Bytes): Either[ProtocolError, Bytes]

    /** The bytes of the body of the transaction `original` in `era`, as that era's decoder reads
      * them: the transaction id is their hash. A refusal where `original` is not a transaction
      * those decoders frame. A reader of Conway's transactions alone refuses the other eras.
      */
    def body(original: Bytes, era: Era): Either[ProtocolError, Bytes] =
      if era == Era.Conway then body(original) else Left(ProtocolError.ExpectedConwayGenTx)

    /** [[body]] of `original` in `era`, once `era` 's decoders have read the whole transaction: a
      * refusal where they refuse it. The reference's codec reads every transaction of a reply so,
      * and a transaction they refuse fails the codec (`DecoderFailure`, network
      * `Ouroboros/Network/Driver/Simple.hs:171`, c45735a5), which ends the connection
      * (`ShutdownPeer`, the unit of `RethrowPolicy`, `Ouroboros/Network/RethrowPolicy.hs:99-103`).
      * A transaction this side sends is written by the reference's encoder, not read; so only a
      * reply this side takes is read whole here (#708).
      */
    def read(original: Bytes, era: Era): Either[ProtocolError, Bytes] =
      if era == Era.Conway then read(original) else Left(ProtocolError.ExpectedConwayGenTx)

    /** The reference build whose wire rules this reader follows: `Leios` (rc-2026w51,
      * cardano-ledger 8261c3ff) requires definite-length byte strings in every era including
      * Dijkstra; `Release11_1` and `Release11_2` accept chunked Dijkstra ids.
      */
    def referenceBuild: ReferenceBuild = ReferenceBuild.Release11_1

  object TransactionReader:
    /** Build a multi-era [[TransactionReader]] from explicit `(original, era)` readers, with the
      * 1-argument Conway facade methods forwarding to `Era.Conway`.
      */
    def of(
        readBody: (Bytes, Era) => Either[ProtocolError, Bytes],
        readWhole: (Bytes, Era) => Either[ProtocolError, Bytes],
        build: ReferenceBuild = ReferenceBuild.Release11_1
    ): TransactionReader = new TransactionReader:
      def body(original: Bytes): Either[ProtocolError, Bytes] = readBody(original, Era.Conway)
      def read(original: Bytes): Either[ProtocolError, Bytes] = readWhole(original, Era.Conway)
      override def body(original: Bytes, era: Era): Either[ProtocolError, Bytes] =
        readBody(original, era)
      override def read(original: Bytes, era: Era): Either[ProtocolError, Bytes] =
        readWhole(original, era)
      override def referenceBuild: ReferenceBuild = build

  /** A transaction id as the hard-fork combinator carries it, `[era, id]` (`dispatchEncoder` and
    * `dispatchDecoder` of `GenTxId`,
    * `HardFork/Combinator/Serialisation/SerialiseNodeToNode.hs:80-109, 156-159`,
    * ouroboros-consensus 82ecba32): the index of the era and, in each Shelley-based era, the
    * 32-byte hash of the body (`Shelley/Node/Serialisation.hs:348-351`). Its identity in the
    * reference is the hash alone, whatever the era (`OneEraGenTxId`'s order,
    * `HardFork/Combinator/AcrossEras.hs:167-181`).
    */
  final case class EraTxId(era: Era, id: Bytes)

  /** A transaction as the hard-fork combinator carries it, `[era, #6.24(original)]`: the era's
    * `GenTx`, CBOR-in-CBOR (`wrapCBORinCBOR`, `Shelley/Ledger/Mempool.hs:256-266`,
    * ouroboros-consensus 82ecba32).
    */
  final case class EraTx(era: Era, original: Bytes)

  /** The era of a `GenTx` or `GenTxId` index that this profile carries: a Shelley-based era. A
    * Byron `GenTx` is not read: no reference peer holds one once the chain has left Byron.
    */
  private def shelleyBased(index: BigInt): Option[Era] =
    Era.fromIndex(index).filter(_ != Era.Byron)

  private def eraProfile(reader: TransactionReader) =
    new TxSubmission2Engine.Profile[EraTxId, EraTx]:
      override private[protocol] def bufferedControlTokens: Boolean = true
      def maxOriginalBytes: Int = MaxOriginalBytes
      def maxAdvertisedSize: Long = MaxAdvertisedSize
      def maxMessageBytes(state: State): Int = TxSubmission2.maxMessageBytes(state)
      def writeId(value: EraTxId, state: State, writer: ProtocolWire.Writer)(using
          ProtocolWire.Scope
      ): Unit =
        if shelleyBased(value.era.index).isEmpty then
          bad(ProtocolError.ExpectedShelleyBasedTransactionID)
        checkId(value.id); writer.head(4, 2); writer.head(0, value.era.index)
        writer.head(2, 32); writer.raw(value.id)
      def readId(in: ProtocolWire.Reader)(using ProtocolWire.Scope): EraTxId =
        if in.arrayArityBuffered() != BigInt(2) then
          bad(ProtocolError.ExpectedShelleyBasedTransactionID)
        val era =
          shelleyBased(in.uintBuffered().value)
            .getOrElse(bad(ProtocolError.ExpectedShelleyBasedTransactionID))
        // `fromEraCBOR @era` uses the era's lowest protocol version; under Release11_1 and
        // Release11_2 Dijkstra (12) accepts chunked byte strings (`Decoder.hs:355-373`,
        // cardano-ledger f649f975 / 29a7d656), whereas under Leios (rc-2026w51, cardano-ledger
        // 8261c3ff, cardano-ledger#6326) every version requires a definite byte string. All eras
        // check the 32-byte `SafeHash` length only after the byte string completes
        // (`DecCBOR.hs:492-497`).
        val (result, total) = era match
          case Era.Dijkstra =>
            reader.referenceBuild match
              case ReferenceBuild.Leios | ReferenceBuild.Release12_0 => in.definiteBytesBounded(32)
              case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 =>
                in.bytesOrChunked(32)
          case Era.Byron | Era.Shelley | Era.Allegra | Era.Mary | Era.Alonzo | Era.Babbage |
              Era.Conway =>
            in.definiteBytesBounded(32)
        if total != 32L then
          bad(ProtocolError.TransactionIDMustBe32Bytes(total.min(Int.MaxValue.toLong).toInt))
        checkId(result)
        EraTxId(era, result)
      def validateOffer(offer: TxSubmission2Engine.Offer[EraTxId])(using ProtocolWire.Scope): Unit =
        checkId(offer.transactionId.id)
        if offer.advertisedSize <= 0 || offer.advertisedSize > 0xffffffffL then
          bad(ProtocolError.SizeOutsideUint32)
      override def readOfferArity(in: ProtocolWire.Reader)(using ProtocolWire.Scope): BigInt =
        in.arrayArityBuffered()
      override def readOfferSize(in: ProtocolWire.Reader)(using ProtocolWire.Scope): BigInt =
        in.uintBuffered().value
      def writeBody(value: EraTx, state: State, writer: ProtocolWire.Writer)(using
          ProtocolWire.Scope
      ): Unit =
        if shelleyBased(value.era.index).isEmpty then bad(ProtocolError.ExpectedShelleyBasedGenTx)
        original(value.original, reader.body(_, value.era))
        writer.head(4, 2); writer.head(0, value.era.index); writer.head(6, 24)
        writer.head(2, value.original.size); writer.raw(value.original)
      def readBody(in: ProtocolWire.Reader)(using ProtocolWire.Scope): EraTx =
        get(readBodyResult(in))
      override private[protocol] def readBodyResult(in: ProtocolWire.Reader)(using
          ProtocolWire.Scope
      ): Either[ProtocolError, EraTx] =
        if in.arrayArityBuffered() != BigInt(2) then bad(ProtocolError.ExpectedShelleyBasedGenTx)
        val era =
          shelleyBased(in.uintBuffered().value)
            .getOrElse(bad(ProtocolError.ExpectedShelleyBasedGenTx))
        if in.tagBuffered() != 24 then bad(ProtocolError.ExpectedShelleyBasedGenTx)
        val value = in.bytesBuffered(MaxOriginalBytes)
        reader
          .read(value, era)
          .left
          .map {
            case cause if cause.incomplete => ProtocolError.UndecodableTransaction(cause)
            case cause @ ProtocolError.Codec(
                  Cbor.Error.UnexpectedEnd | Cbor.Error.TruncatedString
                ) =>
              ProtocolError.UndecodableTransaction(cause)
            case other => other
          }
          .flatMap(_ => advertisedSize(value.size).map(_ => EraTx(era, value)))

  /** The transaction id of `tx` in its Shelley-based era: the hash of its body as `reader` reads it
    * (`txIdTx`, `Shelley/Ledger/Mempool.hs:204-206`, ouroboros-consensus 82ecba32), within the size
    * this codec carries; Byron is refused with [[ProtocolError.ExpectedShelleyBasedGenTx]].
    */
  def eraBodyId(tx: EraTx)(using reader: TransactionReader): Either[ProtocolError, EraTxId] =
    if shelleyBased(tx.era.index).isEmpty then Left(ProtocolError.ExpectedShelleyBasedGenTx)
    else
      advertisedSize(tx.original.size)
        .flatMap(_ => reader.body(tx.original, tx.era))
        .map(body => EraTxId(tx.era, Blake2b.hash256.hash(body)))

  /** The codec of the hard-fork combinator's `GenTx` and `GenTxId` of every Shelley-based era, its
    * transactions read by `reader` in the era each names: the reference's TxSubmission2 codec over
    * the `HardForkBlock` 's (`dispatchDecoder`, `SerialiseNodeToNode.hs:80-109`,
    * ouroboros-consensus 82ecba32). A transaction's id is the hash of its body as its era's
    * decoders read it, under its era.
    */
  private[scarab] def eraCodec(
      reader: TransactionReader
  ): TxSubmission2Engine.Codec[EraTxId, EraTx] =
    TxSubmission2Engine.codec(
      eraProfile(reader),
      advertisedSize,
      eraBodyId(_)(using reader)
    )

  /** An engine message of [[eraCodec]] as the facade shows it: each id and transaction without its
    * era.
    */
  private[scarab] def fromEraEngine(
      message: TxSubmission2Engine.Message[EraTxId, EraTx]
  ): Message =
    message match
      case TxSubmission2Engine.Message.Init => Message.Init
      case TxSubmission2Engine.Message.RequestIds(blocking, acknowledge, request) =>
        Message.RequestIds(blocking, acknowledge, request)
      case TxSubmission2Engine.Message.ReplyIds(offers) =>
        Message.ReplyIds(offers.map(o => RelayOffer(o.transactionId.id, o.advertisedSize)))
      case TxSubmission2Engine.Message.RequestTxs(ids) => Message.RequestTxs(ids.map(_.id))
      case TxSubmission2Engine.Message.ReplyTxs(originals) =>
        Message.ReplyTxs(originals.map(_.original))
      case TxSubmission2Engine.Message.Done => Message.Done

  private def profile(reader: TransactionReader) = new TxSubmission2Engine.Profile[Bytes, Bytes]:
    def maxOriginalBytes: Int = MaxOriginalBytes
    def maxAdvertisedSize: Long = MaxAdvertisedSize
    def maxMessageBytes(state: State): Int = TxSubmission2.maxMessageBytes(state)
    def writeId(value: Bytes, state: State, writer: ProtocolWire.Writer)(using
        ProtocolWire.Scope
    ): Unit =
      checkId(value); writer.head(4, 2); writer.head(0, 6); writer.head(2, 32); writer.raw(value)
    def readId(reader: ProtocolWire.Reader)(using ProtocolWire.Scope): Bytes =
      if reader.arrayLength() != 2 || reader.uint().value != 6 then
        bad(ProtocolError.ExpectedConwayTransactionID)
      val result = reader.bytes(32); checkId(result); result
    def validateOffer(offer: TxSubmission2Engine.Offer[Bytes])(using ProtocolWire.Scope): Unit =
      checkId(offer.transactionId)
      if offer.advertisedSize <= 0 || offer.advertisedSize > 0xffffffffL then
        bad(ProtocolError.SizeOutsideUint32)
    def writeBody(value: Bytes, state: State, writer: ProtocolWire.Writer)(using
        ProtocolWire.Scope
    ): Unit =
      original(value, reader.body)
      writer.head(4, 2); writer.head(0, 6); writer.head(6, 24)
      writer.head(2, value.size); writer.raw(value)
    def readBody(in: ProtocolWire.Reader)(using ProtocolWire.Scope): Bytes =
      if in.arrayLength() != 2 || in.uint().value != 6 || in.tag() != 24 then
        bad(ProtocolError.ExpectedConwayGenTx)
      val value = in.bytes(MaxOriginalBytes); original(value, reader.read); value

  /** The codec of Conway's `GenTx` alone, its transactions read by `reader`: the view the `Message`
    * facade keeps ([[encode]], [[decode]]); the node runs [[eraCodec]].
    */
  private[scarab] def codec(reader: TransactionReader): TxSubmission2Engine.Codec[Bytes, Bytes] =
    TxSubmission2Engine.codec(profile(reader), advertisedSize, bodyId(_)(using reader))

  /** The byte limit of a message in `state`, the reference's `byteLimitsTxSubmission2`
    * (`TxSubmission2/Codec.hs:47-59`, ouroboros-network c45735a5 and 4646039f): `smallByteLimit`
    * (65,535) in `StInit` and `StIdle`, `largeByteLimit` (2,500,000) in both `StTxIds` and in
    * `StTxs` (`Protocol/Limits.hs:105-109`). No other bound applies to the length of a message's
    * lists.
    */
  def maxMessageBytes(state: State): Int = state match
    case State.Init | State.Idle  => 65535
    case State.Ids(_) | State.Txs => MaxMessageBytes
    case State.Done               => 0

  def transition(state: State, sender: Role, message: Message): Either[ProtocolError, State] =
    TxSubmission2Engine.transition(state, sender, toEngine(message))

  /** Size of a Shelley-based `GenTx` encoding (`[era, #6.24(tx)]` for `Shelley` through
    * `Dijkstra`), excluding `ReplyTxs` list/message/mux framing.
    */
  def advertisedSize(originalBytes: Int): Either[ProtocolError, Long] =
    if originalBytes <= 0 || originalBytes > MaxOriginalBytes then
      Left(ProtocolError.OriginalSizeOutsidePolicy(originalBytes, MaxOriginalBytes))
    else
      Right(
        originalBytes.toLong + 4 + (if originalBytes < 24 then 1
                                    else if originalBytes <= 255 then 2
                                    else if originalBytes <= 65535 then 3
                                    else 5)
      )

  /** The transaction id of `original`, the hash of its body as `reader` reads it, within the size
    * this codec carries; admission remains the caller's responsibility.
    */
  def bodyId(original: Bytes)(using reader: TransactionReader): Either[ProtocolError, Bytes] =
    advertisedSize(original.size).flatMap(_ => reader.body(original)).map(Blake2b.hash256.hash)

  private def checkId(id: Bytes)(using ProtocolWire.Scope): Unit =
    if id.size != 32 then bad(ProtocolError.TransactionIDMustBe32Bytes(id.size))
  private def checkOffer(o: RelayOffer)(using ProtocolWire.Scope): Unit =
    checkId(o.transactionId)
    if o.advertisedSize <= 0 || o.advertisedSize > 0xffffffffL then
      bad(ProtocolError.SizeOutsideUint32)
  private def count(n: Int)(using ProtocolWire.Scope): Unit =
    if n < 0 || n > 65535 then bad(ProtocolError.CountOutsideUint16(BigInt(n)))
  private def original(bytes: Bytes, check: Bytes => Either[ProtocolError, Bytes])(using
      ProtocolWire.Scope
  ): Unit =
    get(advertisedSize(bytes.size))
    get(check(bytes))

  def encode(state: State, sender: Role, message: Message)(using
      TransactionReader
  ): Either[ProtocolError, Bytes] =
    codec(summon[TransactionReader]).encode(state, sender, toEngine(message))

  def decodePrefix(state: State, sender: Role, bytes: Bytes)(using
      TransactionReader
  ): ChainSync.DecodeResult[Message] =
    codec(summon[TransactionReader]).decodePrefix(state, sender, bytes) match
      case ChainSync.DecodeResult.NeedMore      => ChainSync.DecodeResult.NeedMore
      case ChainSync.DecodeResult.Failed(error) => ChainSync.DecodeResult.Failed(error)
      case ChainSync.DecodeResult.Decoded(message, consumed) =>
        ChainSync.DecodeResult.Decoded(fromEngine(message), consumed)

  def decode(state: State, sender: Role, bytes: Bytes)(using
      TransactionReader
  ): Either[ProtocolError, Message] =
    codec(summon[TransactionReader]).decodePrefix(state, sender, bytes) match
      case ChainSync.DecodeResult.NeedMore      => Left(ProtocolError.TruncatedTxSubmission2Message)
      case ChainSync.DecodeResult.Failed(error) => Left(error)
      case ChainSync.DecodeResult.Decoded(message, n) =>
        if n == bytes.size then Right(fromEngine(message))
        else Left(ProtocolError.TrailingTxSubmission2Bytes)

  /** One finite lease. Ack removes oldest outstanding IDs, never implies acceptance. */
  final case class Inventory private (
      remaining: Vector[RelayOffer],
      outstanding: Vector[RelayOffer],
      requested: Set[Bytes]
  ):
    def requestIds(
        blocking: Boolean,
        ack: Int,
        request: Int
    ): Either[ProtocolError, (Inventory, Message, Vector[Bytes])] = attempt {
      count(ack); count(request)
      if ack > outstanding.size then
        bad(ProtocolError.AckExceedsOutstandingInventory(ack, outstanding.size))
      val retained = outstanding.drop(ack)
      if blocking && (request == 0 || retained.nonEmpty) then
        bad(ProtocolError.InvalidBlockingInventoryRequest)
      if !blocking && (retained.isEmpty || (ack == 0 && request == 0)) then
        bad(ProtocolError.InvalidNonblockingInventoryRequest)
      val offered = remaining.take(request)
      val reply = if blocking && offered.isEmpty then Message.Done else Message.ReplyIds(offered)
      (
        copy(remaining = remaining.drop(offered.size), outstanding = retained ++ offered),
        reply,
        outstanding.take(ack).map(_.transactionId)
      )
    }
    def requestTxs(ids: Vector[Bytes]): Either[ProtocolError, Inventory] = attempt {
      if ids.distinct.sizeIs != ids.size then bad(ProtocolError.DuplicateBodyRequest)
      val known = outstanding.map(_.transactionId).toSet
      if ids.exists(id => !known(id) || requested(id)) then
        bad(ProtocolError.UnadvertisedAcknowledgedOrRepeatedBodyRequest)
      copy(requested = requested ++ ids)
    }
  object Inventory:
    def create(offers: Vector[RelayOffer]): Either[ProtocolError, Inventory] = attempt {
      offers.foreach(checkOffer)
      if offers.map(_.transactionId).distinct.sizeIs != offers.size then
        bad(ProtocolError.DuplicateOfferID)
      Inventory(offers, Vector.empty, Set.empty)
    }

/** Wire size includes the Shelley-based era tag and CBOR-in-CBOR envelope, not mux/message
  * overhead.
  */
final case class RelayOffer(transactionId: Bytes, advertisedSize: Long)
