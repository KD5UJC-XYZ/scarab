// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.protocol

import xyz.kd5ujc.scarab.codec.Bytes
import scala.concurrent.duration.*

import ChainSync.DecodeResult

/** The PeerSharing mini-protocol (node-to-node, number 10, from version 14): the pure codec, the
  * agency and the limits. [[PeerSharingEngine]] owns the generic framing; this facade supplies the
  * Cardano address domain. No transport and no timer is implemented here.
  *
  * Reference (ouroboros-network `c45735a5`, the tag `ouroboros-network-1.2.0.0` of
  * docs/design/peer-selection/reference-model.md section 1.1; the vendored CDDL is
  * cardano-diffusion's at `c5117705`, models/.../SOURCES):
  *   - states and messages:
  *     `ouroboros-network/protocols/lib/Ouroboros/Network/Protocol/PeerSharing/Type.hs` lines 29
  *     (amount, a Word8), 38-40 (result), 45-58 (`StIdle` client agency, `StBusy` server agency,
  *     `StDone`), 74-95 (`MsgShareRequest`, `MsgSharePeers`, `MsgDone`; "it is a protocol error to
  *     respond with more peers than requested", 80-82);
  *   - codec: `.../PeerSharing/Codec.hs` 42-93 (`[0, amount]`, `[1, [* address]]`, `[2]`; a list of
  *     peers is written indefinite unless it is empty, 81-84; the decoder takes a definite or an
  *     indefinite list, 89-93), 127-128 (5760 bytes), 133-140 (the size limit of `StIdle` and
  *     `StBusy`), 153-162 (`StIdle` waits forever, `StBusy` `longWait`), with `longWait = 60 s` at
  *     `ouroboros-network/api/lib/Ouroboros/Network/Protocol/Limits.hs:114-115`;
  *   - addresses: `ouroboros-network/api/lib/Ouroboros/Network/PeerSelection/PeerSharing/Codec.hs`
  *     29-42 (encode: `[0, word32, port]` for IPv4, `[1, word32 x 4, port]` for IPv6) and 49-65
  *     (decode; the port is a Word16, 15-19);
  *   - the CDDL: `cardano-diffusion/protocols/cddl/specs/peer-sharing-v14.cddl`.
  *
  * As the reference, the decoder reads the length of the outer array and of an address and ignores
  * it (`decodeListLen`, `Codec.hs:63`, and `PeerSelection/PeerSharing/Codec.hs:51`), so a message
  * whose declared length is wrong is read as if it were right: the fields read are those its key
  * (or an address's tag) names. A length cborg cannot hold in an `Int` is refused, as there.
  * Unsigned integers in any definite width and definite and indefinite lists of peers are accepted.
  */
object PeerSharing:
  val MiniProtocolId: Int = 10

  /** 4 * 1440 (`Codec.hs:127-128`, ouroboros-network c45735a5): a TCP segment of 1440 bytes and an
    * initial window of 4, so that the request and the response take one round trip. The limit
    * applies to each state.
    */
  val UpstreamMessageBytes: Int = 4 * 1440

  /** Pinned protocol-driver metadata only, not a scheduling interval. */
  object UpstreamTimeLimits:
    /** In `StBusy` the server has this long to answer (`longWait`). In `StIdle` the client may wait
      * forever.
      */
    val busy: FiniteDuration = 60.seconds

  // --- values -----------------------------------------------------------------------------------

  /** The scalar types of the wire. They are opaque in this object only, so that the rest of
    * [[PeerSharing]] sees them as the extension methods they offer and no more.
    */
  object Values:
    /** How many peers a request asks for: the Word8 of `PeerSharingAmount`. */
    opaque type Amount = Int
    object Amount:
      val Max: Int = 255
      val Zero: Amount = 0
      def from(value: Int): Option[Amount] = Option.when(value >= 0 && value <= Max)(value)
      private[protocol] def trusted(value: Long): Amount = value.toInt

      /** The amount of a count, saturating at 255. */
      def saturating(value: Int): Amount = math.max(0, math.min(value, Max))
      given Ordering[Amount] = Ordering.Int
      extension (amount: Amount) def value: Int = amount

    /** An unsigned 32-bit word: a quarter of an IPv6 address, or an IPv4 address. */
    opaque type Word32 = Long
    object Word32:
      val Max: Long = 0xffffffffL
      def from(value: Long): Option[Word32] = Option.when(value >= 0 && value <= Max)(value)
      private[protocol] def trusted(value: Long): Word32 = value

      /** The word with the bits of an `Int`. */
      def ofBits(bits: Int): Word32 = bits.toLong & Max
      extension (word: Word32) def value: Long = word

    /** A TCP port: the Word16 of the CDDL `portNumber`. */
    opaque type Port = Int
    object Port:
      val Max: Int = 65535
      def from(value: Int): Option[Port] = Option.when(value >= 0 && value <= Max)(value)
      private[protocol] def trusted(value: Long): Port = value.toInt
      extension (port: Port) def value: Int = port

  export Values.{Amount, Port, Word32}

  /** A peer address as it travels: IPv4 or IPv6 and a port (`peerAddress` of the CDDL). The words
    * are the wire's, not an interpretation of them: the reference writes an IPv4 `HostAddress` (a
    * `Word32` that holds the four octets in memory order, so 127.0.0.1 is `0x0100007f` on a
    * little-endian host) as it is, and an IPv6 address as four such words in their order (`::1` is
    * `0, 0, 0, 1`). Observed against the reference node on the devnet: a peer at 127.0.0.1 arrives
    * as the word `0x0100007f`. Converting to and from a socket address (and the byte swap of an
    * IPv4 word) belongs to the code that has one, not to the codec.
    */
  enum Address:
    case V4(address: Word32, port: Port)
    case V6(a: Word32, b: Word32, c: Word32, d: Word32, port: Port)

    /** The address bytes in network order and then the port: 6 or 18 bytes. */
    def toBytes: Bytes =
      def word(w: Word32): Vector[Byte] =
        (3 to 0 by -1).toVector.map(i => ((w.value >> (i * 8)) & 255).toByte)
      def portBytes(p: Port): Vector[Byte] = Vector((p.value >> 8).toByte, p.value.toByte)
      this match
        case V4(x, p)          => Bytes(word(x) ++ portBytes(p))
        case V6(x, y, z, t, p) => Bytes(word(x) ++ word(y) ++ word(z) ++ word(t) ++ portBytes(p))

  object Address:
    /** Any total order will do: the bytes, lexicographically (a prefix sorts first). */
    given Ordering[Address] = (x, y) => x.toBytes.compareTo(y.toBytes)

  // --- the state machine ------------------------------------------------------------------------

  /** `StIdle` (client agency), `StBusy` (server agency), `StDone` (nobody). */
  enum State:
    case Idle, Busy, Done
  enum Role:
    case Client, Server
  enum Message:
    case ShareRequest(amount: Amount)
    case SharePeers(peers: Vector[Address])
    case Done

  def direction(sender: Role): Mux.Direction = sender match
    case Role.Client => Mux.Direction.Initiator
    case Role.Server => Mux.Direction.Responder

  /** The message is legal in `state` from `sender`; the state after it. */
  def transition(state: State, sender: Role, message: Message): Either[Error, State] =
    PeerSharingEngine.transitionTyped(state, sender, toEngine(message))

  // --- errors -----------------------------------------------------------------------------------

  /** What a field of the wire is; the subject of [[Error.OutOfRange]]. */
  enum Field:
    case Key, Amount, AddressTag, Word32, Port

  /** What the decoder wanted when the byte it found was something else. */
  enum Expectation:
    case UnsignedInteger, DefiniteArray, ArrayOrIndefiniteArray, Break

  /** The closed set of reasons a message is not encoded or decoded. */
  enum Error:
    /** A message in `StDone`: the protocol has ended. */
    case Terminal

    /** The sender does not have agency in this state. */
    case WrongAgency(state: State, sender: Role)

    /** The key is not a message of this state (`unexpected key` in the reference). */
    case UnexpectedKey(state: State, key: BigInt)

    /** A field outside its CDDL range (`word8`, `word32`, `word16`). */
    case OutOfRange(field: Field, value: BigInt)

    /** The initial byte is not the kind of item the position needs. */
    case Unexpected(expected: Expectation, initialByte: Int)

    /** An additional-information value that CBOR reserves (28 to 30), or an indefinite integer. */
    case ReservedHead(initialByte: Int)

    /** The message is longer than `limit` bytes (the byte limit of the state). */
    case TooLarge(limit: Int)

    /** [[PeerSharing.decode]]: the input ends inside the message. */
    case Truncated

    /** [[PeerSharing.decode]]: bytes follow the message. */
    case Trailing(surplus: Int)

    /** A generic peer codec refused its complete CBOR item. */
    case PeerItem(cause: ProtocolError)

    def message: String = this match
      case Terminal             => "PeerSharing is terminal"
      case WrongAgency(s, r)    => s"illegal PeerSharing message in $s from $r"
      case UnexpectedKey(s, k)  => s"unexpected PeerSharing key $k in $s"
      case OutOfRange(field, v) => s"PeerSharing $field outside its range: $v"
      case Unexpected(e, b) => s"PeerSharing expected $e, found initial byte 0x${"%02x".format(b)}"
      case ReservedHead(b)  => s"PeerSharing reserved or indefinite head 0x${"%02x".format(b)}"
      case TooLarge(limit)  => s"PeerSharing message exceeds $limit bytes"
      case Truncated        => "truncated PeerSharing message"
      case Trailing(n)      => s"$n trailing bytes after a PeerSharing message"
      case PeerItem(cause)  => s"PeerSharing peer item: ${cause.message}"

  /** A message the peer sent that the protocol forbids although it decoded. */
  enum Violation:
    /** More peers came back than were asked for (`Type.hs:80-82`, ouroboros-network c45735a5; the
      * client checks at `PeerSharing.hs:126-131`).
      */
    case TooManyPeers(requested: Amount, received: Int)

    def message: String = this match
      case TooManyPeers(requested, received) =>
        s"PeerSharing answered $received peers to a request for ${requested.value}"

  /** The ceiling of a message is the upstream one; a smaller local value is allowed. */
  final case class Limits(maxMessageBytes: Int = UpstreamMessageBytes)

  object Limits:
    /** The limit of a message under `build` (REF-9). ouroboros-network f4bf3dd0, which cardano-node
      * 11.2.4 links, leaves room in the four segments for the header of the mux SDU that carries
      * the message: `4 * 1440 - 8` (`maxTransmissionUnit`, `Codec.hs` 123-130, from df82ef54). The
      * 11.1.3 build (c45735a5) and the Leios build (rc-2026w49, 7732e7ec) keep `4 * 1440`;
      * rc-2026w50 (610b560d) has the smaller limit too.
      */
    def of(build: ReferenceBuild): Limits = build match
      case ReferenceBuild.Release11_1 | ReferenceBuild.Leios => Limits()
      case ReferenceBuild.Release11_2 => Limits(UpstreamMessageBytes - Mux.HeaderBytes)

  /** The decoding of one message from a prefix of the input. */
  enum Decoding[+A]:
    case NeedMore
    case Failed(error: Error)
    case Decoded(value: A, consumed: Int)

  /** `decodePrefix` with the error as its message: [[incremental]] started afresh. */
  def decoder(state: State, sender: Role, limits: Limits = Limits())(
      bytes: Bytes
  ): DecodeResult[Message] =
    incremental(state, sender, limits).decodePrefix(bytes)

  /** The decoder of one message as the multiplexer takes it (`MuxChannel.recv`), resumed on each
    * longer prefix of it: the peers of a `MsgSharePeers` read whole are kept, so that each is read
    * once. The error is its message.
    */
  def incremental(
      state: State,
      sender: Role,
      limits: Limits = Limits()
  ): IncrementalDecoder[Message] =
    PeerSharingEngine.incremental(state, sender, addressCodec, limits).map(fromEngine)

  private def toEngine(message: Message): PeerSharingEngine.Message[Address] = message match
    case Message.ShareRequest(amount) => PeerSharingEngine.Message.ShareRequest(amount)
    case Message.SharePeers(peers)    => PeerSharingEngine.Message.SharePeers(peers)
    case Message.Done                 => PeerSharingEngine.Message.Done

  private def fromEngine(message: PeerSharingEngine.Message[Address]): Message = message match
    case PeerSharingEngine.Message.ShareRequest(amount) => Message.ShareRequest(amount)
    case PeerSharingEngine.Message.SharePeers(peers)    => Message.SharePeers(peers)
    case PeerSharingEngine.Message.Done                 => Message.Done

  private def writeAddress(writer: PeerSharingEngine.Writer, address: Address): Unit = address match
    case Address.V4(x, p) =>
      writer.head(4, 3); writer.head(0, 0); writer.head(0, x.value); writer.head(0, p.value.toLong)
    case Address.V6(w, x, y, z, p) =>
      writer.head(4, 6); writer.head(0, 1)
      Vector(w, x, y, z).foreach(q => writer.head(0, q.value))
      writer.head(0, p.value.toLong)

  /** `decodeRemoteAddress` (`PeerSelection/PeerSharing/Codec.hs:49-65`, ouroboros-network
    * c45735a5): the address's length is read and ignored, then its tag names its fields.
    */
  private def readAddress(c: PeerSharingEngine.Cursor): PeerSharingEngine.Parse[Address] =
    def word() = c.ranged(Field.Word32, BigInt(Word32.Max)).map(Word32.trusted)
    def port() = c.ranged(Field.Port, BigInt(Port.Max)).map(Port.trusted)
    for
      _ <- c.definiteArray()
      tag <- c.ranged(Field.AddressTag, BigInt(1))
      decoded <- tag match
        case 0 =>
          for
            a <- word()
            p <- port()
          yield Address.V4(a, p)
        case _ =>
          for
            a <- word()
            b <- word()
            d <- word()
            e <- word()
            p <- port()
          yield Address.V6(a, b, d, e, p)
    yield decoded

  private val addressCodec: PeerSharingEngine.PeerCodec[Address] =
    new PeerSharingEngine.PeerCodec[Address]:
      def encode(value: Address): Either[ProtocolError, Bytes] =
        val writer = new PeerSharingEngine.Writer
        writeAddress(writer, value)
        Right(writer.result)
      def decode(item: Bytes): Either[ProtocolError, Address] =
        PeerSharingEngine.decodePeer(item, this).left.map(ProtocolError.PeerSharing.apply)
      override private[protocol] def readFrom(
          cursor: PeerSharingEngine.Cursor
      ): PeerSharingEngine.Parse[Address] =
        readAddress(cursor)
      override private[protocol] def writeTo(
          writer: PeerSharingEngine.Writer,
          value: Address
      ): Either[Error, Unit] =
        writeAddress(writer, value)
        Right(())

  /** The message's bytes; nothing bounds them, as nothing bounds what the reference sends. */
  def encode(state: State, sender: Role, message: Message): Either[Error, Bytes] =
    PeerSharingEngine.encodeTyped(state, sender, toEngine(message), addressCodec)

  /** One message prefix; the strict address domain keeps its original validation order. */
  def decodePrefix(
      state: State,
      sender: Role,
      bytes: Bytes,
      limits: Limits = Limits()
  ): Decoding[Message] =
    PeerSharingEngine.decodeTyped(state, sender, bytes, addressCodec, limits) match
      case Decoding.NeedMore               => Decoding.NeedMore
      case Decoding.Failed(error)          => Decoding.Failed(error)
      case Decoding.Decoded(message, used) => Decoding.Decoded(fromEngine(message), used)

  /** The whole of `bytes` is one message. */
  def decode(
      state: State,
      sender: Role,
      bytes: Bytes,
      limits: Limits = Limits()
  ): Either[Error, Message] =
    decodePrefix(state, sender, bytes, limits) match
      case Decoding.NeedMore      => Left(Error.Truncated)
      case Decoding.Failed(error) => Left(error)
      case Decoding.Decoded(m, used) =>
        Either.cond(used == bytes.size, m, Error.Trailing(bytes.size - used))
end PeerSharing
