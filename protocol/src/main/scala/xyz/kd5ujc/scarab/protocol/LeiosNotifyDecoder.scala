// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.protocol

import cats.data.StateT
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.bls.{
  BlsError,
  CborFault,
  RbHash,
  SeatId,
  Signature,
  Vote,
  VoteScheme,
  VoteSignature
}

import LeiosNotify.{Message, State}
import LeiosWord.{Word16, Word32, Word64}

/** The concrete LeiosNotify decoder, as the build the Leios testnet runs reads every message:
  * `codecLeiosNotify` of ouroboros-consensus `2416493b`
  * (`ouroboros-consensus/src/ouroboros-consensus/LeiosDemoOnlyTestNotify.hs:259-396`), wired in
  * `Ouroboros/Consensus/Network/NodeToNode.hs:1074-1081` with `decodeLeiosPoint`, the node-to-node
  * header decoder and `decodeLeiosVote`.
  */
private[protocol] object LeiosNotifyDecoder:
  import LeiosStream.*

  private def malformed(index: Int, fault: CborFault): LeiosWireError =
    LeiosWireError.BadVote(index, BlsError.MalformedCbor(fault))

  /** `decodeLeiosVote` (ouroboros-consensus a65b396b
    * `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Leios/Types.hs:281-284`):
    * `decodeRecordNamed` of three fields ([[LeiosStream.record]], in a definite or an indefinite
    * list, its length or break checked after them), the announcing ranking block hash (32 bytes),
    * the seat a `Word16` of any head width, and the signature `decodeFixedSized` (48 bytes,
    * decompressed, on the curve, the identity included, its subgroup left to verification:
    * [[Signature.decoded]], cardano-base 3446787a `cardano-crypto-class/src/Cardano/Crypto/DSIGN/
    * BLS12381/Internal.hs:509-517`). `raw` is the vote's whole item as it came. On a network of
    * FN-DSA-512 votes the signature is read as gouroboros reads every vote's (bf8e7766
    * `ledger/common/leios.go:320-333`): a signature object of a scheme other than KES's, or those
    * 48 bytes ([[VoteSignature.decoded]]).
    */
  private def vote(index: Int, scheme: VoteScheme): Decoder[(Vote, Bytes)] =
    for
      start <- position
      fields <- record(3, malformed(index, CborFault.NotAnArray))(
        for
          hash <- bytes(malformed(index, CborFault.FieldNotBytes(0)))
          rbHash <- StateT.liftF[Result, Cursor, RbHash](
            RbHash
              .fromBytes(hash)
              .toRight(malformed(index, CborFault.HashNotThirtyTwoBytes(hash.size)))
          )
          seat <- unsigned(0, Word16.Max, malformed(index, CborFault.SeatAbove16Bits))
          signature <- bytes(malformed(index, CborFault.FieldNotBytes(2)))
        yield (rbHash, seat, signature)
      )
      (rbHash, seat, signature) = fields
      end <- position
      raw <- StateT.inspect[Result, Cursor, Bytes](_.input.slice(start, end))
      decoded <- StateT.liftF[Result, Cursor, Vote](
        (
          SeatId.fromInt(seat.toInt),
          scheme match
            case VoteScheme.Bls      => Signature.decoded(signature).map(VoteSignature.Bls(_))
            case VoteScheme.FnDsa512 => VoteSignature.decoded(signature)
        ).mapN(Vote(rbHash, _, _)).leftMap(LeiosWireError.BadVote(index, _))
      )
    yield decoded -> raw

  /** Where the decoding of a message stands between its steps ([[LeiosStream.resume]]). */
  enum Checkpoint:
    case Frame

    /** The votes of `MsgLeiosVotes`, `size` of them or an indefinite list, after the votes `read`,
      * in a message framed `framing`.
      */
    case Votes(framing: Framing, size: Option[BigInt], read: Entries[(Vote, Bytes)])

    /** `message` of key `key`, its fields read: its frame closed next ([[LeiosStream.closed]]). */
    case Close(framing: Framing, key: Int, expected: Int, message: Message)

  /** A message read from its start, before any step. */
  val start: (Checkpoint, Int) = (Checkpoint.Frame, 0)

  /** The votes of `MsgLeiosVotes`: `decodeListUpTo "MsgLeiosVotes" maxLeiosVotesPerMessage`
    * (ouroboros-consensus a65b396b `Ouroboros/Consensus/MiniProtocol/LeiosNotify/Type.hs:349-353`;
    * `Ouroboros/Consensus/Util/CBOR.hs:340-365`), a list definite or indefinite of at most
    * [[LeiosNotify.MaxVotesPerMessage]], a definite one longer refused before its first vote, then
    * each vote read in a step of its own, so that a vote is decoded, its signature checked in the
    * subgroup, once however the message is cut into parts; a list of none refused (`NoVotes`).
    */
  private def votesHead(framing: Framing): Decoder[Either[Checkpoint, Message]] =
    collectionHead(7, LeiosField.Votes, 4, LeiosNotify.MaxVotesPerMessage)
      .map(n => Left(Checkpoint.Votes(framing, n, Entries.none)))

  private def votesStep(
      framing: Framing,
      size: Option[BigInt],
      read: Entries[(Vote, Bytes)],
      scheme: VoteScheme
  ): Decoder[Either[Checkpoint, Message]] =
    collectionStep(7, LeiosField.Votes, LeiosNotify.MaxVotesPerMessage, size, read)((index, _) =>
      vote(index, scheme)
    ).flatMap {
      case Left(entries)           => pure(Left(Checkpoint.Votes(framing, size, entries)))
      case Right(vs) if vs.isEmpty => fail(LeiosWireError.NoVotes)
      case Right(vs) =>
        pure(Left(Checkpoint.Close(framing, 7, 2, Message.Votes(vs.map(_._1), vs.map(_._2)))))
    }

  /** The announcing header, `Header blk` read by the node-to-node decoder of its era: the hard-fork
    * envelope `[era, payload]` of one of the eras ([[HfcHeader.decode]]), then the header inside it
    * by the era's decoder, which the node supplies ([[LeiosNotify.AnnouncementReader]]); its
    * original bytes are kept.
    */
  private def announcement(using reader: LeiosNotify.AnnouncementReader): Decoder[Message] =
    announcementBytes.flatMap(raw =>
      StateT.liftF[Result, Cursor, Message](
        HfcHeader.decode(raw) match
          case Right(_: HfcHeader.Unrecognised) | Left(_) =>
            Left(LeiosWireError.BadField(4, LeiosField.Header))
          case Right(header) =>
            reader
              .read(header)
              .bimap(LeiosWireError.UndecodableAnnouncement(_), _ => Message.BlockAnnouncement(raw))
      )
    )

  /** The hard-fork wrapper has a fixed grammar ([[NtNHeader]]). Read it before the opaque header
    * bytes, as the reference's node-to-node decoder does; an invalid wrapper must not cause an
    * arbitrary CBOR tree to be scanned while waiting for a header that cannot be admitted.
    */
  private val announcementBytes: Decoder[Bytes] =
    val bad = LeiosWireError.BadField(4, LeiosField.Header)
    for
      start <- position
      _ <- enforceSize(2, bad)
      era <- unsigned(0, BigInt(7), bad)
      _ <-
        if era == 0 then
          enforceSize(2, bad) *> enforceSize(2, bad) *>
            unsigned(0, BigInt(1), bad) *> unsigned(0, Word32.Max, bad).void
        else pure(())
      tag <- unsigned(6, BigInt(24), bad)
      _ <- check(tag == 24, bad)
      _ <- bytes(bad)
      end <- position
      raw <- StateT.inspect[Result, Cursor, Bytes](_.input.slice(start, end))
    yield raw

  /** `decode` of `codecLeiosNotify` (ouroboros-consensus a65b396b
    * `Ouroboros/Consensus/MiniProtocol/LeiosNotify/Type.hs:250-255, 324-363`): `decodeRecordSum`,
    * the outer list definite or indefinite and `decodeWord`, then the key matched with the state
    * and the message's fields read, and only then its length checked, or the break of an indefinite
    * list read ([[LeiosStream.closed]]).
    */
  def decode(state: State, input: Bytes)(using
      LeiosNotify.AnnouncementReader
  ): Result[(Message, Int)] =
    resumed(state, start, input) match
      case Resumed.Short(_, _)  => Left(LeiosWireError.Incomplete)
      case Resumed.Done(result) => result

  /** A message of `state` read on from the checkpoint `at` of a shorter prefix of `input`. */
  def resumed(state: State, at: (Checkpoint, Int), input: Bytes)(using
      reader: LeiosNotify.AnnouncementReader
  ): Resumed[Checkpoint, Message] =
    resume(at._1, at._2, input)(step(state, announcement, reader.voteScheme))

  /** The client's messages, of Idle, which carry no header: the server reads them with no reader of
    * one.
    */
  def decodeIdle(input: Bytes): Result[(Message, Int)] =
    resume(Checkpoint.Frame, 0, input)(
      step(State.Idle, fail(LeiosWireError.NotAdmitted(4)), VoteScheme.Bls)
    ) match
      case Resumed.Short(_, _)  => Left(LeiosWireError.Incomplete)
      case Resumed.Done(result) => result

  /** One step of a message of `state` from `stage`: the frame, or one vote. */
  private def step(state: State, announced: => Decoder[Message], scheme: VoteScheme)(
      stage: Checkpoint
  ): Decoder[Either[Checkpoint, Message]] =
    stage match
      case Checkpoint.Frame                => frame(state, announced)
      case Checkpoint.Votes(f, size, read) => votesStep(f, size, read, scheme)
      case Checkpoint.Close(f, key, expected, message) =>
        closed(f, key, expected).as(Right(message))

  /** The frame of the message of `state` at the cursor, with every field but the votes, an
    * announcement read by `announced`.
    */
  private def frame(
      state: State,
      announced: => Decoder[Message]
  ): Decoder[Either[Checkpoint, Message]] =
    for
      f <- framing
      key <- unsigned(0, Word64.Max, LeiosWireError.BadField(-1, LeiosField.Word64))
      closing = (k: Int, expected: Int, m: Message) =>
        Left(Checkpoint.Close(f, k, expected, m)): Either[Checkpoint, Message]
      message <- (state, key) match
        case (State.Quit, k) if k == 0 => pure(closing(0, 1, Message.Done))
        case (State.Idle, k) if k == 1 => pure(closing(1, 1, Message.Quit))
        case (State.Busy, k) if k == 2 => pure(closing(2, 1, Message.Canceled))
        case (State.Idle, k) if k == 3 => pure(closing(3, 1, Message.RequestNext))
        case (State.Busy, k) if k == 4 => announced.map(closing(4, 2, _))
        case (State.Busy, k) if k == 5 =>
          for
            p <- point(5)
            ebSize <- unsigned(0, Word32.Max, LeiosWireError.BadField(5, LeiosField.Word32))
              .flatMap(n => StateT.liftF(Word32.from(n)))
          yield closing(5, 3, Message.BlockOffer(p, ebSize))
        case (State.Busy, k) if k == 6 =>
          point(6).map(p => closing(6, 2, Message.BlockTxsOffer(p)))
        case (State.Busy, k) if k == 7 => votesHead(f)
        case (_, k) if k <= 7          => fail(LeiosWireError.NotAdmitted(k.toInt))
        case (_, k)                    => fail(LeiosWireError.UnknownTag(k))
    yield message
