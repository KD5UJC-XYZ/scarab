// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.protocol

import xyz.kd5ujc.scarab.codec.{Bytes, Value}

import LeiosWire.*

/** Pure codec of the LeiosFetch mini-protocol (number 19) as the build of the public Leios testnet
  * runs it, the Leios reference (#711): `codecLeiosFetch` of ouroboros-consensus `2416493b`
  * (`ouroboros-consensus/src/ouroboros-consensus/LeiosDemoOnlyTestFetch.hs:255-391`), wired in
  * `Ouroboros/Consensus/Network/NodeToNode.hs:1082-1090` with `maxTxsPerEb` and the
  * `LeiosDemoTypes` point, endorser block and transaction codecs. The Blueprint's
  * `network/node-to-node/leios-fetch/messages.cddl` (cardano-blueprint `0460c5a6`) draws the same
  * messages.
  *
  * A message is a definite list (`decodeListLen`) whose length and key are checked together before
  * any field is read (`:279-282, 350-388` at 2416493b). The build of rc-2026w49 reads the frame
  * with `decodeRecordSum` (ouroboros-consensus a65b396b `MiniProtocol/LeiosFetch/Type.hs:282-285`),
  * which also takes an indefinite list and checks its length after the fields: a difference only a
  * non-reference sender meets, since every encoder writes the definite list. The current wire form:
  *
  *   - `MsgLeiosBlock` is `[2, #6.24(bytes .cbor eb_references)]`, the endorser block's bytes
  *     inside tag 24, sent as they are and read as they came, at most [[MaxEbBytes]] of them
  *     (`encodeSerialisedEndorserBlock`, `decodeSerialisedEndorserBlock`: `encodeNestedCborBytes`,
  *     `decodeNestedCborBytes`, `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/
  *     Leios/Types.hs:466-480`, and `endorser_block`, `ouroboros-consensus-cardano/cddl/
  *     node-to-node/leiosfetch/leiosFetch.cddl:22-27`, ouroboros-consensus 3d046fb64e): the client
  *     hashes them, then decodes them. The one place of this format (the encoder below and
  *     [[LeiosFetchDecoder]] 's `embeddedBlock` and `endorserBlock`). The build of rc-2026w48 sent
  *     the endorser block's encoding itself and read any one CBOR item, written again from its
  *     term, only to stay compatible with the Leios prototype (ouroboros-consensus 89de932c7, "send
  *     endorser blocks as plain CBOR, as the prototype does", `Leios/Types.hs:466-485` at
  *     e22007791);
  *   - `MsgLeiosBlockTxs` is `[4, [+ tx]]`, only the transactions: the client checks them against
  *     its own request ([[answers]]), the message echoes neither the point nor the bitmaps. The
  *     encoder writes a definite list (`MiniProtocol/LeiosFetch/Type.hs:316-320`); the decoder
  *     reads a definite or an indefinite one, refuses more than [[MaxTxsPerEb]] transactions before
  *     it reads the one past the bound (`decodeListUpTo`, `Util/CBOR.hs:343-344`), and refuses a
  *     list of none (`MsgLeiosBlockTxs: no transactions`, `Type.hs:350-355`, consensus#2541), all
  *     at ouroboros-consensus a65b396b;
  *   - a transaction is `#6.24(bytes)` (`encodeLeiosTx`, `decodeLeiosTx`: `encodeNestedCborBytes`,
  *     `decodeNestedCborBytes`, `LeiosDemoTypes.hs:1222-1229`). The codec keeps the bytes inside
  *     the tag exactly as they came and does not interpret them, as the reference does not.
  *
  * The older form of Blueprint `fe4cceb9`, `[4, point, bitmaps, tx_list]`, is not read: the build
  * neither writes nor reads it (#744).
  *
  * The bitmaps of `MsgLeiosBlockTxsRequest` are the sparse bitmap of consensus#2541 (`txs_bitmap =
  * { + uint .size 2 => bytes .size 8 }`, ouroboros-consensus a65b396b
  * `ouroboros-consensus-cardano/cddl/node-to-node/leiosfetch/leiosFetch.cddl:30-47`;
  * `encodeTxsBitmap`, `decodeTxsBitmap`, `MiniProtocol/LeiosFetch/Type.hs:418-430`): each window, a
  * `Word16`, to the 8 bytes of its 64 bits, the most significant bit of the first byte naming the
  * window's first transaction. The encoder always writes the indefinite map; the decoder reads both
  * and applies the reference's checks, see [[LeiosFetchDecoder]]: at least one and at most
  * [[MaxBitmapEntries]] entries, windows below [[MaxBitmapEntries]] and strictly ascending, each
  * bitmap 8 bytes and not zero. As in the reference, the encoder writes the typed fields as
  * supplied; these are decoder checks, not additional constructor or encoder bounds. The build of
  * rc-2026w48 wrote each bitmap as an unsigned integer (`encodeBitmaps`, ouroboros-consensus
  * e22007791 `MiniProtocol/LeiosFetch/Type.hs`), which this codec no longer reads.
  *
  * Agency: the client in `Idle`, the server in `Block` and `BlockTxs`.
  */
object LeiosFetch:
  val MiniProtocolId: Int = 19

  /** The consensus design ceiling on an endorser block's encoding (`maxLeiosEbBytesSize`). */
  val MaxEbBytes: Int = 600000

  /** The most transactions an endorser block may name: `maxTxsPerEb` of
    * `Ouroboros.Consensus.Leios.Types` (ouroboros-consensus `7b239a16`),
    * `(maxLeiosEbBytesSize - framing) / minItemSize`. The framing is the widest map head (5 bytes);
    * the least item is a 32-byte hash (34 bytes with its head) and a size of one byte.
    */
  val MaxTxsPerEb: Int = (MaxEbBytes - 5) / (34 + 1)

  /** The most windows of 64 transactions a request can name: `maxBitmapEntries maxTxsPerEb` of
    * `Type.hs` (ouroboros-consensus `7b239a16`, line 396), 268.
    */
  val MaxBitmapEntries: Int = (MaxTxsPerEb + 63) / 64

  /** The tag of a CBOR item embedded as bytes (RFC 8949 section 3.4.5.1). */
  private val EmbeddedCbor = BigInt(24)

  enum State:
    case Idle, Block, BlockTxs, Done

  /** `byteLimitsLeiosFetch` (ouroboros-consensus e22007791,
    * `MiniProtocol/LeiosFetch/Type.hs:215-238`): `smallByteLimit` (65,535, ouroboros-network
    * `2f1c154f` `Protocol/Limits.hs:131-132`) in Idle; in Block the 600 kB endorser block
    * ([[MaxEbBytes]]) and the ten bytes a `MsgLeiosBlock` adds to it; in BlockTxs a tenth more than
    * the 500 kB transaction reply (`withMargin`). Done has no receiver. The receiving driver
    * applies it; the decoder has no other bound.
    */
  val BlockByteLimit: Int = MaxEbBytes + 10
  val BlockTxsByteLimit: Int = 550000

  def byteLimit(state: State): Option[Int] = state match
    case State.Idle     => Some(65535)
    case State.Block    => Some(BlockByteLimit)
    case State.BlockTxs => Some(BlockTxsByteLimit)
    case State.Done     => None

  enum Message:
    case Done
    case BlockRequest(point: EbPoint)

    /** `[2, #6.24(bytes)]`: the endorser block's bytes (`Serialised EndorserBlock`,
      * ouroboros-consensus 3d046fb64e `Leios/Types.hs:423-480`), inside tag 24, sent as they are
      * and read as they came ([[LeiosFetchDecoder]]). Neither the codec nor a server decodes them
      * as an endorser block.
      */
    case Block(endorserBlock: Bytes)
    case BlockTxsRequest(point: EbPoint, bitmaps: TxBitmaps)

    /** `[4, [* #6.24(bytes)]]`: the bytes inside each tag 24, as they came, in wire order. */
    case BlockTxs(transactions: Vector[Bytes])

  def next(state: State, message: Message): Option[State] = (state, message) match
    case (State.Idle, Message.Done)               => Some(State.Done)
    case (State.Idle, _: Message.BlockRequest)    => Some(State.Block)
    case (State.Idle, _: Message.BlockTxsRequest) => Some(State.BlockTxs)
    case (State.Block, _: Message.Block)          => Some(State.Idle)
    case (State.BlockTxs, _: Message.BlockTxs)    => Some(State.Idle)
    case _                                        => None

  def encode(message: Message): Either[LeiosWireError, Bytes] = message match
    case Message.Done            => LeiosWire.encode(tagged(0), EncodingLimits)
    case Message.BlockRequest(p) => LeiosWire.encode(tagged(1, pointValue(p)), EncodingLimits)
    // `encodeSerialisedEndorserBlock` (`Types.hs:466-467` at 3d046fb64e): `encodeNestedCborBytes`,
    // the bytes inside tag 24 as they are, not checked
    case Message.Block(eb) =>
      LeiosWire.encode(
        tagged(2, Value.Tag(EmbeddedCbor, nodeOf(Value.ByteString(eb)))),
        EncodingLimits
      )
    case Message.BlockTxsRequest(p, b) =>
      bitmapsBytes(b, EncodingLimits).flatMap(bytes =>
        arrayWithVerbatim(
          Vector(Value.UInt(BigInt(3)), pointValue(p)),
          Vector(bytes),
          EncodingLimits
        )
      )
    case Message.BlockTxs(txs) =>
      LeiosWire.encode(
        tagged(
          4,
          Value.Arr(txs.map(tx => nodeOf(Value.Tag(EmbeddedCbor, nodeOf(Value.ByteString(tx))))))
        ),
        EncodingLimits
      )

  /** The client's check of an answer against its own request: one transaction for each bit the
    * request's bitmaps set. (The answer does not say which; the order is the bitmaps'.)
    */
  def answers(
      request: TxBitmaps,
      transactions: Vector[Bytes]
  ): Either[LeiosWireError, Vector[Bytes]] =
    Either.cond(
      request.count == transactions.size.toLong,
      transactions,
      LeiosWireError.TransactionCountMismatch(request.count, transactions.size)
    )

  def decodePrefix(state: State, bytes: Bytes): Either[LeiosWireError, (Message, Int)] =
    LeiosFetchDecoder.decode(state, bytes)

  /** The decoder the node receives a message of `state` with: [[decodePrefix]] resumed on each
    * longer prefix from the step its last prefix stopped in, as the reference's driver feeds each
    * chunk to its decoder's continuation (`runDecoderWithLimit`). A token the codec refuses fails
    * the message as soon as it arrives, before the rest of the message: an Idle server, which waits
    * for its next request without a time limit, refuses a frame it does not admit at once.
    */
  def incremental(state: State): IncrementalDecoder[Message] =
    new IncrementalDecoder[Message]:
      type Cursor = (LeiosFetchDecoder.Checkpoint, Int)
      val initial: Cursor = LeiosFetchDecoder.start
      def resume(cursor: Cursor, input: Bytes): (Cursor, ChainSync.DecodeResult[Message]) =
        LeiosFetchDecoder.resumed(state, cursor, input) match
          case LeiosStream.Resumed.Short(stage, position) =>
            ((stage, position), ChainSync.DecodeResult.NeedMore)
          case LeiosStream.Resumed.Done(Right((message, consumed))) =>
            (initial, ChainSync.DecodeResult.Decoded(message, consumed))
          case LeiosStream.Resumed.Done(Left(error)) =>
            (initial, ChainSync.DecodeResult.Failed(ProtocolError.Leios(error)))
