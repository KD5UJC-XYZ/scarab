// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.protocol

import cats.syntax.all.*
import xyz.kd5ujc.scarab.crypto.bls.{Vote, VoteScheme}
import xyz.kd5ujc.scarab.codec.{Bytes, DomainError, Value}

import LeiosWire.*
import LeiosWord.Word32

/** Pure codec of the LeiosNotify mini-protocol (number 18) as the build the public Leios testnet
  * runs it, the Leios reference (#711): `codecLeiosNotify` of ouroboros-consensus `2416493b`
  * (`LeiosDemoOnlyTestNotify.hs:259-396`). The Blueprint's
  * `network/node-to-node/leios-notify/messages.cddl` (cardano-blueprint `fe4cceb9`) draws the same
  * messages. A message is read as rc-2026w49 reads it (`codecLeiosNotify`, ouroboros-consensus
  * a65b396b `Ouroboros/Consensus/MiniProtocol/LeiosNotify/Type.hs:240-363`): a list, definite or
  * indefinite, whose key is matched with the state, then its fields read, then its length or break
  * checked (`decodeRecordSum`); a point is `enforceSize 2` of a `Word64` slot and a 32-byte hash;
  * `MsgLeiosVotes` is a list of 1 to [[MaxVotesPerMessage]] votes, each `enforceSize 3` of a
  * 32-byte hash, a `Word16` seat and a 48-byte signature.
  *
  * Agency: the client in `Idle`, the server in `Busy` and `Quit`.
  */
object LeiosNotify:
  val MiniProtocolId: Int = 18

  enum State:
    case Idle, Busy, Quit, Done

  /** The decoder of an announced header. The build reads `MsgLeiosBlockAnnouncement` 's header as
    * `Header blk` with the node-to-node decoder of its era (`decodeNodeToNode`, `dispatchDecoder`:
    * `HardFork/Combinator/Serialisation/SerialiseNodeToNode.hs:125-130`, ouroboros-consensus
    * `2416493b`; `codecLeiosNotify` is given it at
    * `Ouroboros/Consensus/Network/NodeToNode.hs:1074-1081`), so a header its era's decoder refuses
    * fails the message. The eras' headers are the ledger's, which the protocols cannot see, so the
    * node supplies this reader (#757).
    */
  trait AnnouncementReader:
    /** Unit where `header`, the envelope of an era of the chain, holds a header of that era as the
      * era's decoder reads it; that decoder's refusal otherwise.
      */
    def read(header: HfcHeader): Either[DomainError, Unit]

    /** The scheme of the network's Leios votes, whose signatures a `MsgLeiosVotes` carries. */
    def voteScheme: VoteScheme = VoteScheme.Bls

  /** `byteLimitsLeiosNotify` (ouroboros-consensus a65b396b
    * `Ouroboros/Consensus/MiniProtocol/LeiosNotify/Type.hs:203-210`): `smallByteLimit`, 65,535
    * bytes (ouroboros-network 7732e7ec `Protocol/Limits.hs`), in Idle and Quit, and
    * [[MaxReplyBytes]] in Busy, the state a reply is received in; Done has no receiver. The
    * receiving driver applies it.
    */
  def byteLimit(state: State): Option[Int] = byteLimit(state, MaxReplyBytes)

  /** [[byteLimit]] where a reply may take `replyBytes`. */
  def byteLimit(state: State, replyBytes: Int): Option[Int] = state match
    case State.Idle | State.Quit => Some(SmallByteLimit)
    case State.Busy              => Some(replyBytes)
    case State.Done              => None

  /** `smallByteLimit`: the limit of Idle and Quit. */
  val SmallByteLimit: Int = 65535

  /** `maxLeiosNotifyReplyBytes` (`Type.hs:193-201` at a65b396b): the most bytes one reply may take,
    * 1.5 KiB, which a `MsgLeiosVotes` of [[MaxVotesPerMessage]] votes and an announcing header of
    * the ledger's largest fit in.
    */
  val MaxReplyBytes: Int = 1536

  /** `maxLeiosVotesPerMessage` (`Type.hs:187-191` at a65b396b): the most votes one `MsgLeiosVotes`
    * may carry.
    */
  val MaxVotesPerMessage: Int = 16

  enum Message:
    /** `[0]`, the server's closing reply to `Quit`. */
    case Done

    /** `[1]`, the client leaving. */
    case Quit
    case Canceled
    case RequestNext

    /** The received header envelope. Encoding rebuilds its wrapper and retains the header bytes. */
    case BlockAnnouncement(header: Bytes)
    case BlockOffer(point: EbPoint, ebSize: Word32)
    case BlockTxsOffer(point: EbPoint)

    /** `[* vote]`, each decoded as the build decodes it; `raw` keeps the original bytes of every
      * vote.
      */
    case Votes(votes: Vector[Vote], raw: Vector[Bytes])

  /** The state after `message` was sent in `state`, or `None` if the message is not admitted. */
  def next(state: State, message: Message): Option[State] = (state, message) match
    case (State.Idle, Message.RequestNext)          => Some(State.Busy)
    case (State.Idle, Message.Quit)                 => Some(State.Quit)
    case (State.Busy, Message.Canceled)             => Some(State.Idle)
    case (State.Busy, _: Message.BlockAnnouncement) => Some(State.Idle)
    case (State.Busy, _: Message.BlockOffer)        => Some(State.Idle)
    case (State.Busy, _: Message.BlockTxsOffer)     => Some(State.Idle)
    case (State.Busy, _: Message.Votes)             => Some(State.Idle)
    case (State.Quit, Message.Done)                 => Some(State.Done)
    case _                                          => None

  def encode(message: Message): Either[LeiosWireError, Bytes] = message match
    case Message.Done        => LeiosWire.encode(tagged(0))
    case Message.Quit        => LeiosWire.encode(tagged(1))
    case Message.Canceled    => LeiosWire.encode(tagged(2))
    case Message.RequestNext => LeiosWire.encode(tagged(3))
    case Message.BlockAnnouncement(h) =>
      for
        header <- HfcHeader
          .decode(h)
          .leftMap(e => LeiosWireError.Syntax(ProtocolError.HfcHeader(e)))
        encoded <- HfcHeader.encode(header).leftMap(LeiosWireError.Syntax(_))
        message <- arrayWithVerbatim(Vector(Value.UInt(BigInt(4))), Vector(encoded))
      yield message
    case Message.BlockOffer(p, size) =>
      LeiosWire.encode(tagged(5, pointValue(p), Value.UInt(BigInt(size.toLong))))
    case Message.BlockTxsOffer(p) => LeiosWire.encode(tagged(6, pointValue(p)))
    case Message.Votes(votes, _) =>
      all(votes)(v => embed(v.encode)).flatMap(ns => LeiosWire.encode(tagged(7, Value.Arr(ns))))

  /** Decode the first message of `bytes` admitted in `state`, as the Leios testnet's build does
    * ([[LeiosNotifyDecoder]]); returns the message and the number of bytes consumed.
    * `Left(Incomplete)` means more bytes are needed.
    */
  def decodePrefix(state: State, bytes: Bytes)(using
      reader: AnnouncementReader
  ): Either[LeiosWireError, (Message, Int)] =
    LeiosNotifyDecoder.decode(state, bytes)

  /** The decoder a client receives the server's message of `state` with, Busy or Quit, read in
    * steps across the parts it arrives in ([[LeiosNotifyDecoder.resumed]]): the frame, then each
    * vote of `MsgLeiosVotes`, so that a prefix that runs short reads again only the step it is in,
    * as cborg's incremental decoder reads the message once.
    */
  def incremental(state: State)(using AnnouncementReader): IncrementalDecoder[Message] =
    new IncrementalDecoder[Message]:
      type Cursor = (LeiosNotifyDecoder.Checkpoint, Int)
      val initial: Cursor = LeiosNotifyDecoder.start
      def resume(cursor: Cursor, input: Bytes): (Cursor, ChainSync.DecodeResult[Message]) =
        LeiosNotifyDecoder.resumed(state, cursor, input) match
          case LeiosStream.Resumed.Short(stage, position) =>
            ((stage, position), ChainSync.DecodeResult.NeedMore)
          case LeiosStream.Resumed.Done(Right((message, consumed))) =>
            (initial, ChainSync.DecodeResult.Decoded(message, consumed))
          case LeiosStream.Resumed.Done(Left(error)) =>
            (initial, ChainSync.DecodeResult.Failed(ProtocolError.Leios(error)))

  /** The decoder the server receives the client's next message with, from Idle: `RequestNext` or
    * `Quit` (`codecLeiosNotify`'s `decode`, `LeiosDemoOnlyTestNotify.hs:353-396` at 2416493b). A
    * server that holds requests reads ahead from Idle, as the reference's lookahead server does
    * (`leiosNotifyServerPeerLookahead`, `:636-722`). These messages are two bytes, so each longer
    * prefix is read from its start.
    */
  val idleIncremental: IncrementalDecoder[Message] =
    new IncrementalDecoder[Message]:
      type Cursor = Unit
      def initial: Cursor = ()
      def resume(cursor: Cursor, input: Bytes): (Cursor, ChainSync.DecodeResult[Message]) =
        (
          (),
          LeiosNotifyDecoder.decodeIdle(input) match
            case Right((message, consumed)) => ChainSync.DecodeResult.Decoded(message, consumed)
            case Left(LeiosWireError.Incomplete) => ChainSync.DecodeResult.NeedMore
            case Left(error) => ChainSync.DecodeResult.Failed(ProtocolError.Leios(error))
        )
