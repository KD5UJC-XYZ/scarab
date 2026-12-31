// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import cats.Monad
import cats.effect.{Async, Clock, Deferred, Ref, Resource}
import cats.effect.std.{Mutex, Semaphore}
import cats.data.Chain
import cats.mtl.{Handle, Raise}
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import fs2.{Chunk, Pull, Stream}
import fs2.concurrent.SignallingRef
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import xyz.kd5ujc.scarab.network.egress.{EgressGrants, EgressLane}
import xyz.kd5ujc.scarab.protocol.ChainSync.DecodeResult
import xyz.kd5ujc.scarab.protocol.{IncrementalDecoder, ProtocolError}
import xyz.kd5ujc.scarab.protocol.Mux as WireMux
import scala.concurrent.duration.*

/** One mini-protocol's view of the multiplexed connection. Use from a single fiber at a time.
  *
  * A channel holds no error capability: `send` and `recv` raise through the `Raise` of the fiber
  * that calls them. A channel is used by the fibers of a connection (the client of a protocol, its
  * keep-alive, the pipeline), each in an error scope of its own; a `Raise` fixed when the channel
  * is made would belong to whichever fiber made it, and a failure raised through it in another
  * fiber would end that fiber with an exception nobody handles (issue 130).
  */
trait MuxChannel[F[_]]:
  def protocol: Int

  /** Queue one complete protocol message; it is split into SDUs by the writer. It returns once the
    * message is queued, and raises the connection's closure only when the message was not.
    */
  def send(message: Bytes)(using Raise[F, NetworkError]): F[Unit]

  /** Record terminal admission even if the sending fiber is cancelled. Buffered channels complete
    * the receipt when the outbox grants the sender.
    */
  private[network] def sendTracked(message: Bytes, admitted: Deferred[F, Unit])(using
      Raise[F, NetworkError]
  ): F[Unit]

  /** Completes once everything queued on the connection so far has been written to the bearer (or
    * the connection has failed). Used before closing, so that a final message is not lost.
    */
  def flush: F[Unit]

  /** Finish this protocol and direction: once its last bytes are written, or once the writer has
    * taken them, as the connection's build has it ([[IngressLimits.RunEnd]]). Where initiators
    * queue between runs (11.1) and the writer does not batch, the wait is the caller's `ordinary`.
    */
  def drain(ordinary: => F[Unit])(using
      @scala.annotation.unused raise: Raise[F, NetworkError]
  ): F[Unit] = ordinary

  /** The next complete message. `decoder` reads the message of the current protocol state from the
    * bytes held: more SDUs are awaited while it answers `NeedMore`, and it is resumed from its
    * cursor on each longer prefix, so that a decoder that keeps its progress there does not read
    * again what it read, as the reference's driver feeds each chunk to its decoder's continuation
    * (`runDecoderWithLimit`,
    * `ouroboros-network/framework/lib/Ouroboros/Network/Driver/Limits.hs:281-331`, c45735a5 and
    * 4646039f). Bytes beyond the message are kept for the next call. Fails with `IngressLimit` if
    * the first message exceeds `maxBytes`, including when the decoder completes in one call.
    */
  def recv[A](maxBytes: Int)(decoder: IncrementalDecoder[A])(using
      Raise[F, NetworkError]
  ): F[A]

  /** [[recv]], with the reply observed as the reference's progress driver observes it
    * (`progressDriverWithLimits`, ouroboros-network
    * `framework/lib/Ouroboros/Network/Driver/Progress.hs` 145-234 at b658ab88): `acquire` gives the
    * reply's scope at the start of the receive; the scope is told each wait for input, each chunk
    * (the batch the channel takes from its ingress queue at once) before its read time is taken and
    * before the decoder sees it, and the reply's receipt, the read time of the chunk that held its
    * last byte, which input left over by an earlier reply keeps. A chunk above `observer` 's bound
    * fails the receive (`ProgressInputLimit`), and so does a reply that does not end in the last
    * chunk (`InvalidProgressTrailing`); any failure is told to the scope once
    * ([[Progress.observed]]). One `observer` serves one run of the protocol's receives, all made
    * with this method; it counts only the input it observed.
    *
    * `deadline` is the protocol's time limit in `state`, which its `Timeout` names: it limits the
    * decoding of the reply, not the scope's acquisition or the reply's completion, and its
    * `Timeout` is told to the scope and raised, as the reference's `ExceededTimeLimit` is
    * (`Driver/Limits.hs` 375-391 and 306-316 at b658ab88). `limit` is the protocol's size limit.
    * The handshake channel refuses an observed receive (`UnexpectedProtocol`).
    *
    * Observed receives of one channel take turns: one asked for while another runs acquires its
    * scope only after that one has ended and its scope was told how, so no scope hears of another's
    * reply (one reply at a time, ouroboros-network `docs/progress-driver.md` 80-92 at b658ab88).
    */
  def recvObserved[A](
      limit: Progress.MessageLimit,
      observer: Progress.Observer[F],
      acquire: F[Progress.ReceiveScope[F]],
      deadline: ProtocolDeadline,
      state: String
  )(decoder: IncrementalDecoder[A])(using Handle[F, NetworkError]): F[A]

/** Multiplexer over one [[Bearer]]: a reader fiber routes SDUs into the ingress queue of their
  * mini-protocol and a writer fiber rotates complete SDUs between admitted outbound channels.
  *
  * An ingress queue is counted in bytes, not in SDUs, with the limit of the reference for its
  * protocol ([[IngressLimits]]); the reader never waits for a slow protocol, and a peer that has
  * more unread bytes queued on a protocol than its limit allows ends the connection with
  * [[NetworkError.IngressLimit]] (the reference's `IngressQueueOverRun`). What slows a fast peer
  * down is the protocol, not the queue: a peer may only send what the protocol's state gives it
  * agency for, and pipelines no more than the window, so a well behaved peer stays within the limit
  * however slowly we read. Egress is bounded in bytes per channel (mini-protocol and direction) by
  * a soft limit, [[Mux.Config.egressBufferBytes]]: `send` waits while the channel has that many
  * bytes queued or staged and not yet written, and one message may pass the limit.
  *
  * Both fibers end by completing [[closed]] with the typed reason, which the channels raise.
  */
trait Mux[F[_]]:
  /** Native StartOnDemandAny: wait for the first nonempty remote-initiated mini-protocol SDU.
    * Handshake traffic and responses to our own initiators do not activate responders.
    */
  def awaitResponderActivity(using Raise[F, NetworkError]): F[Unit]

  /** Wait until the responder channel of `protocol` holds bytes not yet read, those a finished
    * conversation left in it included: the reference starts a responder on demand when its
    * mini-protocol's ingress queue is not empty (`StartOnDemand`, network-mux `Mux.hs` 437-443 at
    * c45735a5, 438-444 at 4646039f), and a finished job returns its trailing bytes to that queue
    * (345-351, 346-352). A closed connection raises its reason, as `runMiniProtocol` refuses to
    * start on a stopped mux (785-791, 770-776). The default, for multiplexers that track no
    * channel, is the first responder activity.
    */
  def awaitResponderInput(@scala.annotation.unused protocol: Int)(using
      Raise[F, NetworkError]
  ): F[Unit] =
    awaitResponderActivity

  /** Mark any unread bytes still sitting in the responder channel's receive buffer as idle ingress
    * bytes when a conversation finishes cleanly (`Mux.hs` 334-351, ouroboros-network c45735a5).
    */
  private[network] def finishResponder(@scala.annotation.unused protocol: Int)(using
      A: cats.Applicative[F]
  ): F[Unit] = A.unit

  /** Finish the handshake mux and install exactly the negotiated application and directions. */
  def installApplication(initiators: Set[Int], responders: Set[Int])(using
      Raise[F, NetworkError]
  ): F[Unit]

  /** Captured transport identity; in-memory and Unix bearers have no TCP identity. */
  def connectionId
      : Option[Either[xyz.kd5ujc.scarab.protocol.ConnectionIdentityError, ConnectionId]] = None

  /** The channel of `protocol` in the connection's own role ([[Mux.Config.role]]). */
  def channel(protocol: Int)(using Raise[F, NetworkError]): F[MuxChannel[F]]

  /** The channel of `protocol` for one side of the mini-protocol: `Initiator` is the client side
    * (it sends with the initiator mode bit), `Responder` the server side. A connection carries both
    * for the same protocol number only when it was opened with [[Mux.Config.duplex]].
    */
  def channel(protocol: Int, role: Mux.Role)(using Raise[F, NetworkError]): F[MuxChannel[F]]

  /** Completes with the reason once the bearer has failed or been closed, or the peer broke a limit
    * of the multiplexer. Every pending and later operation of a channel raises it.
    */
  def closed: F[NetworkError]

  /** The reason the connection ended, once it has, without waiting for it: the reference's mux
    * status (`Failed e` after a failure; ouroboros-network c45735a5
    * network-mux/src/Network/Mux.hs:458–463).
    */
  def failure: F[Option[NetworkError]]

  /** Close the connection locally for `reason`: every pending and later operation of a channel
    * raises it. The first reason wins. The connection's owner lets it go: its counters, if it has
    * them, count nothing.
    */
  def abort(reason: NetworkError): F[Unit]

  /** End the connection because the `role` side of `protocol` failed with `error`: as [[abort]],
    * and, if this is the connection's end, its counters count it as that mini-protocol's failure
    * ([[MuxCounters.classify]]), as the reference's monitor counts the exception a mini-protocol's
    * thread died of (`Network/Mux.hs` 610-618 at f4bf3dd0).
    */
  def miniProtocolFailed(
      @scala.annotation.unused protocol: Int,
      @scala.annotation.unused role: Mux.Role,
      error: NetworkError
  ): F[Unit] = abort(error)

  /** The handshake, run on this connection's own handshake channel, agreed: from here its end is
    * counted, as the reference's mux starts after its handshake (`ConnectionHandler.hs` 429-474 at
    * f4bf3dd0). A mux whose handshake input is raw ([[Mux.handshakeResource]]) starts counting when
    * its application is installed instead.
    */
  def applicationStarted(using @scala.annotation.unused F: cats.Applicative[F]): F[Unit] = F.unit

  /** `protocol` 's responder started without a byte of its own, as a `StartOnDemandAny` responder
    * starts with another's (`Network/Mux.hs` 747-786 at f4bf3dd0): it runs until it finishes.
    */
  private[network] def responderStarted(@scala.annotation.unused protocol: Int)(using
      @scala.annotation.unused F: cats.Applicative[F]
  ): F[Unit] = F.unit

object Mux:
  type Role = NetworkError.ConnectionRole
  val Role = NetworkError.ConnectionRole

  /** `role` is the side of the connection (who opened it) and the default side of every
    * mini-protocol. With `duplex` both sides of every mini-protocol are available on the one
    * bearer: SDUs carry the mode bit of the sending side, so a client and a server instance of the
    * same protocol number never see each other's traffic.
    *
    * @param ingress
    *   The most unread bytes a mini-protocol may have queued, by protocol number and the side that
    *   receives them, and how they are counted ([[IngressLimits]]; the node-to-node limits of the
    *   default build by default).
    * @param egressBufferBytes
    *   The soft per-channel limit of bytes awaiting write: the reference's `egressSoftBufferLimit`
    *   (network-mux `Network/Mux.hs`, `muxChannel`, ouroboros-network c45735a5).
    * @param maxSduPayload
    *   The largest SDU payload accepted on read: the uint16 length field of the header
    *   (`Network/Mux/Codec.hs:54-82` at ouroboros-network c45735a5 bounds nothing else, and rejects
    *   a zero length). It is not the size of the SDUs sent, see `sduSize`.
    * @param sduSize
    *   The size of the SDUs sent: a message is cut into SDUs of at most this many bytes, one per
    *   turn of each active mini-protocol (`Network/Mux/Egress.hs:199-205`). 12288, the `sduSize` of
    *   the socket bearer (`Network/Mux/Bearer.hs:83-86`), used for both TCP and node-to-client Unix
    *   sockets (`Ouroboros/Network/Snocket.hs:455-456`). It never exceeds `maxSduPayload`.
    * @param sduTimeout
    *   The time one SDU may take to read (from its first header byte) or write once the handshake
    *   is done: `sduTimeout = 30` (`Ouroboros/Network/ConnectionHandler.hs:94-95`, used by the
    *   bearer at `:379` and `:451`); idle between SDUs is indefinite (`Bearer/Socket.hs:73-77`).
    * @param handshakeSduTimeout
    *   The same for the handshake: the reference reads and writes it on a bearer of its own with
    *   `sduHandshakeTimeout = 10` (`ConnectionHandler.hs:98-102`, bearer at `:335` and `:412`),
    *   after which that bearer is dropped for one with the timeout above. The handshake lane here
    *   is that bearer: its SDUs get this timeout, every other protocol's `sduTimeout`.
    */
  final case class Config(
      role: Role = Role.Initiator,
      duplex: Boolean = false,
      maxSduPayload: Int = WireMux.WireMaxPayloadBytes,
      sduSize: Int = 12288,
      readChunkBytes: Int = 16384,
      ingress: IngressLimits.Ingress = IngressLimits.nodeToNode(ReferenceBuild.Default),
      egressBufferBytes: Long = 0x3ffff,
      maxMessageBytes: Int = 2500000,
      sduTimeout: FiniteDuration = 30.seconds,
      handshakeSduTimeout: FiniteDuration = 10.seconds,
      receiveBufferLimit: Long = ReceiveBuffer.MaxArray
  ):
    /** The largest message `protocol` sends: [[maxMessageBytes]], but LeiosFetch's are bounded only
      * by what a byte array holds, as the reference's mux bounds no message it sends
      * (`muxChannel`'s `send`, network-mux `Network/Mux.hs` 908-937 at ouroboros-network 2f1c154f,
      * the Leios testnet's network layer): the server's answer of transactions is as large as the
      * request names (`msgLeiosBlockTxsRequest`, `LeiosDemoLogic.hs` 284-307 at ouroboros-consensus
      * 2416493b), and the receiving client applies its own limit to it.
      */
    def sendLimit(protocol: Int): Int =
      if protocol == Protocols.LeiosFetch then Int.MaxValue else maxMessageBytes

  object Config:
    /** The responder of a node-to-client connection. The reference gives every node-to-client
      * mini-protocol `maximumMiniProtocolLimits` and runs its codecs without byte limits, so a
      * message is bounded only by what a byte array can hold: a LocalStateQuery answer may be tens
      * of megabytes (`GetCBOR DebugEpochState` on preprod).
      */
    val nodeToClient: Config = Config(
      role = Role.Responder,
      ingress = IngressLimits.Ingress.symmetric(IngressLimits.nodeToClient),
      maxMessageBytes = xyz.kd5ujc.scarab.protocol.LocalStateQuery.MaxResultBytes
    )

  private enum WaitChoice:
    case Configured, Unconfigured
    case Denied(error: NetworkError)

  private enum DrainStep:
    case Decode
    case Overrun(bytes: Long)

  /** What a receive's look at its ingress queue found: a batch taken from it now, of `bytes`
    * payload bytes, which is one read of the channel (one chunk of an observed receive), or the
    * batch taken earlier and not yet fed to the decoder.
    */
  private enum Captured:
    case Batch(bytes: Long)
    case Held

  private final case class IngressState(
      frames: IngressQueue,
      pending: Chain[IngressQueue.Frame],
      pendingBytes: Long,
      bytes: Long,
      headerBytes: Long,
      idleBufferBytes: Long,
      received: BigInt,
      consumed: BigInt,
      run: Run
  ):
    def takeBatch: IngressState =
      copy(
        frames = IngressQueue.empty,
        pending = frames.after(pending),
        pendingBytes = pendingBytes + bytes,
        bytes = 0L,
        headerBytes = 0L,
        idleBufferBytes = 0L
      )

  private object IngressState:
    val empty: IngressState =
      IngressState(IngressQueue.empty, Chain.empty, 0L, 0L, 0L, 0L, BigInt(0), BigInt(0), Run.Idle)

  /** Whether an initiator is between its start and the end of its run (`StatusRunning` and
    * `StatusIdle` of network-mux 1.2.0.0); read only under [[IngressLimits.IdleInitiator.Refused]].
    */
  private enum Run:
    case Idle
    case Running

  /** How a run of the mini-protocol behind an ingress queue starts: a responder's with the first
    * byte for it, as the reference starts its responders on demand; an initiator's when its channel
    * is taken ([[Ingress.beginRun]]); the handshake's never, as it is no application protocol and
    * the reference runs it before its mux.
    */
  private enum Start:
    case OnData, OnChannel, Never

  /** What a receive takes from an ingress queue: all that is queued, a stream in which the ends of
    * SDUs mean nothing, or the raw handshake's next SDU, as `bearerAsChannel` reads it.
    */
  private enum Reads:
    case Stream, OneSdu

  /** What became of an SDU offered to an ingress queue. */
  private enum Offered:
    case Queued

    /** Refused: it would take the charged bytes past the limit, to the size given. */
    case Overrun(bytes: Long)

    /** Refused: it is for an initiator that is not running
      * ([[IngressLimits.IdleInitiator.Refused]]).
      */
    case Unexpected

    /** The error that ends the connection over it, for `protocol`. */
    def error(protocol: Int): Option[NetworkError] = this match
      case Queued         => None
      case Overrun(bytes) => Some(NetworkError.IngressLimit(protocol, bytes))
      case Unexpected     => Some(NetworkError.UnexpectedIngress(protocol))

  /** The unread bytes of one mini-protocol and side charged against its ingress limit: the payloads
    * the reader has queued and no receive has taken yet, plus, while the responder is idle, the
    * unread suffix it left (the channel buffer and any captured batch not yet inserted). A receive
    * that captures the queued batch takes its charge with it, as the reference's `recv` empties the
    * ingress queue and resets its byte count in one step (`Network/Mux.hs:712-723`,
    * ouroboros-network c45735a5); a responder that ends cleanly charges what it left unread again
    * (`Network/Mux.hs:334-351`). Each queued SDU also charges `perSdu` bytes for its header, which
    * the receive that takes it releases and nothing charges again ([[IngressLimits.Accounting]]).
    * [[IngressQueue]] says how the payloads are held.
    */
  private final class Ingress[F[_]: Async](
      state: SignallingRef[F, IngressState],
      val limit: Long,
      perSdu: Long,
      val idle: IngressLimits.IdleInitiator,
      start: Start,
      reads: Reads
  ):
    /** Queue a payload, or refuse it: when it would take the charged bytes (queued, and an idle
      * responder's unread suffix) past [[limit]], with the size it would have had, and when it is
      * for an initiator that is not running and `idle` refuses that.
      */
    def offer(payload: Bytes): F[Offered] =
      state.modify { st =>
        val sequence = st.received + 1
        val unexpected = idle match
          case IngressLimits.IdleInitiator.Queued  => false
          case IngressLimits.IdleInitiator.Refused => st.run == Run.Idle
        if unexpected then (st.copy(received = sequence), Offered.Unexpected)
        // Native ingress counts bytes. Empty SDUs do not create unbounded queue items.
        else if payload.size == 0 then (st.copy(received = sequence), Offered.Queued)
        else
          val frame = IngressQueue.Frame.Whole(sequence, payload)
          val grown = st.bytes + st.headerBytes + perSdu + st.idleBufferBytes + payload.size
          if grown <= limit then
            (
              st.copy(
                frames = reads match
                  case Reads.Stream => st.frames.enqueue(frame)
                  case Reads.OneSdu => st.frames.enqueueApart(frame),
                bytes = st.bytes + payload.size,
                headerBytes = st.headerBytes + perSdu,
                received = sequence,
                run = start match
                  case Start.OnData                  => Run.Running
                  case Start.OnChannel | Start.Never => st.run
              ),
              Offered.Queued
            )
          else (st.copy(received = sequence), Offered.Overrun(grown))
      }

    /** Whether bytes are left unread: queued, captured, or in the channel's buffer (`buffered`). */
    def unread(buffered: Long): F[Boolean] =
      state.get.map(st => buffered > 0 || st.frames.nonEmpty || st.pending.nonEmpty)

    /** Completes once the reader queues bytes for this side. */
    def awaitQueued: F[Unit] = state.waitUntil(st => st.frames.nonEmpty || st.pending.nonEmpty)

    /** The initiator is started: its run begins, as `runMiniProtocolSTM` marks an eager start
      * `StatusRunning` (`Network/Mux.hs:960-975`, f4bf3dd0).
      */
    def beginRun: F[Unit] = idle match
      case IngressLimits.IdleInitiator.Queued => Async[F].unit
      case IngressLimits.IdleInitiator.Refused =>
        state.get.flatMap(st => state.update(_.copy(run = Run.Running)).whenA(st.run == Run.Idle))

    /** The run ended, its last message sent ([[IngressLimits.RunEnd]]): idle again if nothing is
      * left unread, the channel's buffer (`buffered`) included, else false, as the reference's job
      * checks its queue and the remainder in the transaction that marks it idle
      * (`Network/Mux.hs:375-387`, f4bf3dd0).
      */
    def endRun(buffered: Long): F[Boolean] = idle match
      case IngressLimits.IdleInitiator.Queued => Async[F].pure(true)
      case IngressLimits.IdleInitiator.Refused =>
        state.modify { st =>
          if buffered == 0 && st.frames.isEmpty && st.pending.isEmpty then
            (st.copy(run = Run.Idle), true)
          else (st, false)
        }

    def capturePending: F[Option[Captured]] =
      state.modify { st =>
        if st.pending.nonEmpty then (st, Some(Captured.Held))
        else if st.frames.isEmpty then (st, None)
        else
          reads match
            case Reads.Stream => (st.takeBatch, Some(Captured.Batch(st.bytes)))
            case Reads.OneSdu =>
              st.frames.uncons match
                case None => (st, None)
                case Some((frame, remaining)) =>
                  val size = frame.bytes.size.toLong
                  (
                    st.copy(
                      frames = remaining,
                      pending = Chain.one(frame),
                      pendingBytes = size,
                      bytes = st.bytes - size,
                      headerBytes = st.headerBytes - perSdu
                    ),
                    Some(Captured.Batch(size))
                  )
      }

    // A clean restart may decode immediately from the old buffer. Its first recv takes the
    // queued batch at that point, just as when its first bytes come from the ingress queue: with
    // the bytes of the old buffer, that batch is one read of the new run's channel.
    def beginBufferedReceive: F[Option[Captured.Batch]] =
      state.modify { st =>
        if st.idleBufferBytes > 0 then
          (st.takeBatch, Some(Captured.Batch(st.idleBufferBytes + st.bytes)))
        else (st, None)
      }

    def headPending: F[Option[IngressQueue.Frame]] = state.get.map(_.pending.headOption)

    def hasPending: F[Boolean] = state.get.map(_.pending.nonEmpty)

    /** The bytes of the captured batch not yet fed to the decoder. */
    def pendingSize: F[Long] = state.get.map(_.pendingBytes)

    // the captured batch carries no charge: moving it into the channel buffer changes no count
    def advancePending(frameSeq: BigInt, rest: Bytes): F[Unit] =
      state.update { st =>
        st.pending.uncons match
          case None => st
          case Some((head, tail)) =>
            val updated =
              if rest.isEmpty then tail
              else tail.prepend(IngressQueue.Frame.Remainder(frameSeq, rest))
            st.copy(
              pending = updated,
              pendingBytes = st.pendingBytes - (head.bytes.size - rest.size),
              consumed = st.consumed.max(frameSeq)
            )
      }

    /** On a clean return the unread suffix precedes arrivals in the next responder's queue. Bytes
      * already in its buffer stay in place and regain their ingress charge until recv.
      */
    def markIdle(bufBytes: Long): F[Unit] =
      // a responder left with bytes unread is started again at once, so it runs on
      state.update { st =>
        val frames = IngressQueue.of(st.frames.after(st.pending))
        st.copy(
          frames = frames,
          bytes = st.bytes + st.pendingBytes,
          pending = Chain.empty,
          pendingBytes = 0L,
          idleBufferBytes = bufBytes,
          run = if frames.nonEmpty || bufBytes > 0 then st.run else Run.Idle
        )
      }

    /** Whether the mini-protocol behind this queue is running: a responder from its first byte to
      * its finish, an initiator under [[IngressLimits.IdleInitiator.Refused]] through its run
      * (`StatusRunning`, `Network/Mux.hs` 521-522 at f4bf3dd0).
      */
    def running: F[Boolean] = state.get.map(_.run == Run.Running)

    /** Wait until the mini-protocol behind this queue is not running. */
    def awaitNotRunning: F[Unit] = state.waitUntil(_.run != Run.Running).void

    /** A responder started by another's byte ([[Mux.responderStarted]]). */
    def startRun: F[Unit] = state.update(_.copy(run = Run.Running))

    def clearHandshakeSuffix: F[Unit] =
      state.update { st =>
        st.pending.uncons match
          case Some((IngressQueue.Frame.Remainder(seq, rem), tail)) =>
            st.copy(
              pending = tail,
              pendingBytes = st.pendingBytes - rem.size,
              consumed = st.consumed.max(seq)
            )
          case _ => st
      }

    def pendingFrames: F[Boolean] =
      state.get.map(st => st.received > st.consumed || st.pending.nonEmpty || st.frames.nonEmpty)

    /** Wait until queued or pending bytes exist that the channel has not inserted. */
    def awaitBytes: F[Unit] = state.waitUntil(_.bytes > 0)

    /** Wait until queued, pending, or idle buffer bytes exist to start the next responder. */
    def awaitResponderBytes: F[Unit] =
      state.waitUntil(st => st.frames.nonEmpty || st.pending.nonEmpty || st.idleBufferBytes > 0)

    /** The bytes queued now (tests). */
    def held: F[Long] = state.get.map(st => st.bytes + st.headerBytes + st.idleBufferBytes)

  private final class HandshakeInput[F[_]: Async](
      pending: Ref[F, Option[(Deferred[F, Unit], Boolean)]],
      val finished: Deferred[F, Unit]
  ):
    private val F = Async[F]
    def consumed: F[Unit] = pending.update(_.map((ack, _) => ack -> true))
    def continue: F[Unit] = F.uncancelable(_ =>
      pending
        .modify {
          case Some((ack, true)) => None -> Some(ack)
          case current           => current -> None
        }
        .flatMap(_.traverse_(_.complete(()).void))
    )
    def complete: F[Unit] = F.uncancelable(_ => finished.complete(()).void *> continue)
    def feed(payload: Bytes)(enqueue: F[Offered]): F[Option[NetworkError]] =
      if payload.size == 0 then F.pure(None)
      else
        Deferred[F, Unit].flatMap { ack =>
          F.uncancelable { poll =>
            pending.set(Some(ack -> false)) *> enqueue.flatMap { offered =>
              offered.error(Protocols.Handshake) match
                case Some(error) => F.pure(Some(error))
                case None        => poll(ack.get).as(None)
            }
          }
        }

  private type Key = (Int, Role)

  /** How the connection ended, once it has: the first [[MuxCounters.End]] to claim it wins, is
    * counted by `counted`, and only then published, all in one uncancelable step; so a mux is
    * counted once, by its end, and whoever sees the end sees it counted.
    */
  private final class Ending[F[_]: Async](
      claimed: Ref[F, Boolean],
      cause: Deferred[F, MuxCounters.End],
      counted: MuxCounters.End => F[Unit]
  ):
    def get: F[NetworkError] = cause.get.map(_.cause)
    def tryGet: F[Option[NetworkError]] = cause.tryGet.map(_.map(_.cause))

    /** End the connection `how`, if nothing has ended it yet; either way, return once its end is
      * published, so that a later caller never sees the connection without its cause.
      */
    def end(how: MuxCounters.End): F[Unit] =
      Async[F].uncancelable(poll =>
        claimed
          .getAndSet(true)
          .ifM(
            poll(cause.get).void,
            Async[F].guarantee(counted(how), cause.complete(how).void)
          )
      )
  private final case class DispatchState(
      application: Option[Set[Key]],
      early: Vector[(Key, Boolean)]
  )
  private final class Dispatch[F[_]: Async](
      state: Ref[F, DispatchState],
      lock: Mutex[F],
      val installed: Deferred[F, Unit],
      val active: Deferred[F, Unit]
  ):
    private val F = Async[F]
    private def denied(allowed: Set[Key], key: Key): Option[NetworkError] =
      Option.unless(allowed(key)) {
        NetworkError.IllegalTransition(
          key._1,
          if allowed.exists(_._1 == key._1) then NetworkError.RuntimeViolation.WrongModeBit
          else NetworkError.RuntimeViolation.UnexpectedProtocol(key._1)
        )
      }
    def check(key: Key): F[Option[NetworkError]] =
      state.get.map(_.application.flatMap(denied(_, key)))
    def waitChoice(key: Key): F[WaitChoice] =
      state.get.map { st =>
        st.application match
          case None => WaitChoice.Unconfigured
          case Some(allowed) =>
            denied(allowed, key) match
              case Some(err) => WaitChoice.Denied(err)
              case None      => WaitChoice.Configured
      }
    def route(key: Key, payload: Bytes)(enqueue: F[Offered]): F[Option[NetworkError]] =
      lock.lock.surround(
        F.uncancelable(_ =>
          state.get.flatMap { current =>
            current.application.flatMap(denied(_, key)) match
              case Some(error) => F.pure(Some(error))
              case None =>
                enqueue.map(_.error(key._1)).flatMap {
                  case Some(error) => F.pure(Some(error))
                  case None =>
                    val responder = key._2 == Role.Responder && key._1 != Protocols.Handshake
                    current.application match
                      case Some(_) =>
                        active
                          .complete(())
                          .void
                          .whenA(responder && payload.size > 0)
                          .as(None)
                      case None if key._1 != Protocols.Handshake =>
                        val seen = current.early.exists(_._1 == key)
                        val updated =
                          if seen then
                            current.early.map { case (k, nonempty) =>
                              k -> (nonempty || (k == key && payload.size > 0))
                            }
                          else current.early :+ (key -> (payload.size > 0))
                        state.set(current.copy(early = updated)).as(None)
                      case None => F.pure(None)
                }
          }
        )
      )
    def install(allowed: Set[Key], handshakePending: F[Boolean]): F[Either[NetworkError, Unit]] =
      lock.lock.surround(
        F.uncancelable(_ =>
          state.get.flatMap { current =>
            current.application match
              case Some(existing) if existing == allowed => F.pure(Right(()))
              case Some(_) =>
                F.pure(
                  Left(
                    NetworkError.IllegalTransition(
                      Protocols.Handshake,
                      NetworkError.RuntimeViolation.ApplicationAlreadyInstalled
                    )
                  )
                )
              case None =>
                handshakePending.flatMap { pending =>
                  val rejected = Option
                    .when(pending)(
                      NetworkError.IllegalTransition(
                        Protocols.Handshake,
                        NetworkError.RuntimeViolation.UnexpectedProtocol(Protocols.Handshake)
                      )
                    )
                    .orElse(
                      current.early.iterator.flatMap((key, _) => denied(allowed, key)).nextOption()
                    )
                  rejected match
                    case Some(error) => F.pure(Left(error))
                    case None =>
                      val awaken = current.early.exists { case ((protocol, role), nonempty) =>
                        role == Role.Responder && protocol != Protocols.Handshake && nonempty
                      }
                      state.set(DispatchState(Some(allowed), Vector.empty)) *>
                        installed
                          .complete(())
                          .void *> active.complete(()).void.whenA(awaken).as(Right(()))
                }
          }
        )
      )

  sealed trait BatchPolicy[F[_]]:
    def pollInterval: FiniteDuration

  final case class Unscheduled[F[_]](pollInterval: FiniteDuration) extends BatchPolicy[F]

  final case class Scheduling[F[_]](
      grants: EgressGrants[F],
      laneOf: (Int, Role) => EgressLane,
      sliceEnabled: Boolean,
      pollInterval: FiniteDuration = Duration.Zero
  ) extends BatchPolicy[F]

  /** Open the multiplexer. `Raise` is the scope of whoever opens it, used only while opening: the
    * resource's own fibers report through [[Mux.closed]], and the channels take the `Raise` of
    * their caller.
    */
  def resource[F[_]: Async](
      bearer: Bearer[F],
      protocols: Set[Int],
      config: Config = Config(),
      scheduling: Option[BatchPolicy[F]] = None,
      counters: Option[MuxCounters[F]] = None
  )(using
      Raise[F, NetworkError]
  ): Resource[F, Mux[F]] =
    open(bearer, protocols, config, handshake = false, scheduling = scheduling, counters)

  /** Native ConnectionHandler.hs:335–381 (ouroboros-network c45735a5): raw handshake SDUs precede
    * application dispatch.
    */
  def handshakeResource[F[_]: Async](
      bearer: Bearer[F],
      protocols: Set[Int],
      config: Config,
      scheduling: Option[BatchPolicy[F]] = None,
      counters: Option[MuxCounters[F]] = None
  )(using Raise[F, NetworkError]): Resource[F, Mux[F]] =
    if protocols(Protocols.Handshake) then
      open(bearer, protocols, config, handshake = true, scheduling = scheduling, counters)
    else
      Resource.eval(
        NetworkError
          .IllegalTransition(
            Protocols.Handshake,
            NetworkError.RuntimeViolation.UnexpectedProtocol(Protocols.Handshake)
          )
          .raise[F, Mux[F]]
      )

  private def open[F[_]: Async](
      transport: Bearer[F],
      protocols: Set[Int],
      config: Config,
      handshake: Boolean,
      scheduling: Option[BatchPolicy[F]],
      counters: Option[MuxCounters[F]]
  )(using Raise[F, NetworkError]): Resource[F, Mux[F]] =
    val F = Async[F]
    val roles: List[Role] =
      if config.duplex then List(Role.Initiator, Role.Responder) else List(config.role)
    def sending(role: Role): WireMux.Direction = role match
      case Role.Initiator => WireMux.Direction.Initiator
      case Role.Responder => WireMux.Direction.Responder
    // An SDU sent by the initiator side of a mini-protocol is for the responder side here.
    def receiverOf(direction: WireMux.Direction): Role = direction match
      case WireMux.Direction.Initiator => Role.Responder
      case WireMux.Direction.Responder => Role.Initiator

    val setup = for
      connectionIdentity <- Resource.eval(transport.connectionId.sequence)
      done <- Resource.eval(
        (Ref.of[F, Boolean](false), Deferred[F, MuxCounters.End], Deferred[F, Unit]).tupled
      )
      handshakeInput <- Resource.eval(
        Option
          .when(handshake)(())
          .traverse(_ =>
            (Ref.of[F, Option[(Deferred[F, Unit], Boolean)]](None), Deferred[F, Unit])
              .mapN(new HandshakeInput[F](_, _))
          )
      )
      dispatch <- Resource.eval(
        (
          Ref.of[F, DispatchState](DispatchState(None, Vector.empty)),
          Mutex[F],
          Deferred[F, Unit],
          Deferred[F, Unit]
        ).mapN(new Dispatch[F](_, _, _, _))
      )
      inbound <- Resource.eval(
        (for p <- protocols.toList; r <- roles yield (p, r))
          .traverse { key =>
            SignallingRef.of[F, IngressState](IngressState.empty).map { st =>
              val rawHandshake = key == (Protocols.Handshake -> config.role)
              // the reference reads the handshake from the bearer, not through an ingress queue
              // (`bearerAsChannel`, `Network/Mux/Types.hs:507-518` at f4bf3dd0): no header counts
              val perSdu =
                if handshake && rawHandshake then 0L else config.ingress.accounting.perSdu
              // a node starts its initiators eagerly and its responders on demand; the handshake is
              // no application protocol
              val idle =
                if key._2 == Role.Initiator && key._1 != Protocols.Handshake then
                  config.ingress.idleInitiator
                else IngressLimits.IdleInitiator.Queued
              val start =
                if key._1 == Protocols.Handshake then Start.Never
                else
                  key._2 match
                    case Role.Initiator => Start.OnChannel
                    case Role.Responder => Start.OnData
              key -> new Ingress[F](
                st,
                if handshake && rawHandshake then WireMux.WireMaxPayloadBytes
                else config.ingress.limit(key._1, key._2),
                perSdu,
                idle,
                start,
                if handshake && rawHandshake then Reads.OneSdu else Reads.Stream
              )
            }
          }
          .map(_.toMap)
      )
      _ <- Resource.eval(
        WireMux.Decoder
          .create(WireMux.Limits(maxPayloadBytes = config.maxSduPayload))
          .fold(e => NetworkError.MuxSetup(e).raise[F, WireMux.Decoder], F.pure)
      )
      _ <- Resource.eval(
        Either
          .cond(
            config.sduSize >= 1 && config.sduSize <= config.maxSduPayload,
            (),
            WireMux.Error.InvalidPayloadLimit(config.sduSize)
          )
          .fold(e => NetworkError.MuxSetup(e).raise[F, Unit], _ => F.unit)
      )
      queues <- Resource.eval(scheduling match
        case Some(policy: Scheduling[F]) =>
          MuxEgress
            .scheduled[F](
              config.egressBufferBytes,
              config.sduSize,
              policy.sliceEnabled,
              policy.laneOf
            )
            .map(out => Right((out, policy)))
        case _ => MuxEgress.create[F](config.egressBufferBytes, config.sduSize).map(Left(_)))
      raw <- Resource.eval(
        Option
          .when(handshake && scheduling.nonEmpty)(
            MuxEgress.create[F](config.egressBufferBytes, config.sduSize)
          )
          .sequence
      )
      // only the scheduled writer waits for the bearer to take a write before it asks for its grant
      view <- queues.fold(
        _ => Resource.pure[F, (Bearer[F], F[Unit])](transport -> F.unit),
        _ => transport.writableTransport
      )
      // acquired before the reader and the writer start, so released after both have stopped
      cells <- counters.traverse(_.cells)
    yield (done, inbound, queues, connectionIdentity, dispatch, handshakeInput, raw, view, cells)

    setup.flatMap { opened =>
      val (
        done,
        inbound,
        queues,
        transportId,
        dispatch,
        handshakeInput,
        raw,
        (bearer, writable),
        cells
      ) = opened
      val outbound: MuxEgress.Output[F] = queues.fold(identity, _._1)
      val (claimed, cause, started) = done
      // The connection counts once the application runs: the reference's mux, and its counters,
      // start after the handshake (`ConnectionHandler.hs` 429-474 at f4bf3dd0), on the bearer
      // before the mux for a raw handshake, else on the mux's own handshake channel
      // ([[Mux.applicationStarted]])
      val counting: F[Boolean] =
        handshakeInput.fold(started.tryGet)(_ => dispatch.installed.tryGet).map(_.isDefined)
      // The bytes of a mini-protocol on the wire, its SDUs' headers included, counted once the
      // connection counts; the handshake's are not among them, as the reference runs it on the
      // bearer before its mux (`ByteCounts`, `Counters.hs` 113-118). A mux without cells sums
      // nothing, as the reference's muxer sums a batch only with byte slots (`Egress.hs` 220-222)
      def tally(count: MuxCounters.Cells[F] => (MuxCounters.Key, Long) => F[Unit])(
          bytes: => List[(MuxCounters.Key, Long)]
      ): F[Unit] =
        cells.traverse_(c =>
          counting.flatMap(on =>
            if on then
              bytes.traverse_((key, n) => count(c)(key, n).whenA(key._1 != Protocols.Handshake))
            else F.unit
          )
        )
      def receivedBytes(key: MuxCounters.Key, bytes: => Long): F[Unit] =
        tally(c => c.received)(List(key -> bytes))
      // A write's bytes are counted under a mask once it returns, so a cancellation lands in the
      // write or before it, never between its return and its count, nor among a batch's keys: the
      // reference's muxer runs masked and unmasks only the write (`Egress.hs` 196-226 at f4bf3dd0)
      def written(write: F[Either[NetworkError, Unit]])(
          bytes: => List[(MuxCounters.Key, Long)]
      ): F[Either[NetworkError, Unit]] =
        F.uncancelable(poll => poll(write).flatTap(_.traverse_(_ => tally(c => c.sent)(bytes))))
      val ending = new Ending[F](
        claimed,
        cause,
        how =>
          counters.traverse_ { set =>
            counting.ifM(
              inbound.values.toList
                .existsM(_.running)
                .flatMap(running => MuxCounters.classify(how, running).traverse_(set.count)),
              F.unit
            )
          }
      )
      // A peer's close read between SDUs is reported, where the connection counts, once each
      // running mini-protocol has had a second to finish, as the reference's socket bearer waits a
      // second before it reports that close, for an orderly shutdown (`bearerClosed`,
      // `Bearer/Socket.hs` 448-457 at f4bf3dd0): another end may come first meanwhile, and the
      // wait is cancelled with the reader. A close within an SDU is reported at once.
      def reported(error: NetworkError): F[Unit] =
        val grace = error match
          case NetworkError.BearerClosed(NetworkError.Closure.PeerClosed) if counters.isDefined =>
            F.timeoutTo(inbound.values.toList.traverse_(_.awaitNotRunning), 1.second, F.unit)
          case _ => F.unit
        grace *> ending.end(MuxCounters.End.Reader(error))
      def routeApplication(sdu: WireMux.Sdu): F[Option[NetworkError]] =
        if !protocols.contains(sdu.protocol) then
          F.pure(
            Some(
              NetworkError.IllegalTransition(
                sdu.protocol,
                NetworkError.RuntimeViolation.UnexpectedProtocol(sdu.protocol)
              )
            )
          )
        else
          val key = (sdu.protocol, receiverOf(sdu.direction))
          inbound.get(key) match
            // a mini-protocol the negotiated application lacks is unknown whichever side sent the
            // SDU; only one it has can be refused for its direction (`demuxer`, ouroboros-network
            // b658ab88 `network-mux/src/Network/Mux/Ingress.hs:126-132`)
            case None =>
              dispatch
                .check(key)
                .map(
                  _.orElse(
                    Some(
                      NetworkError.IllegalTransition(
                        sdu.protocol,
                        NetworkError.RuntimeViolation.WrongModeBit
                      )
                    )
                  )
                )
            case Some(ingress) =>
              // the bytes read for a mini-protocol are counted as they are queued, and not for an
              // SDU refused (`ingressQueue`'s write, `Network/Mux/Ingress.hs` 144-161 at f4bf3dd0)
              dispatch.route(key, sdu.payload)(
                ingress.offer(sdu.payload).flatTap {
                  case Offered.Queued =>
                    receivedBytes(key, WireMux.HeaderBytes.toLong + sdu.payload.size)
                  case Offered.Overrun(_) | Offered.Unexpected => F.unit
                }
              )

      def route(sdu: WireMux.Sdu): F[Option[NetworkError]] = handshakeInput match
        case None => routeApplication(sdu)
        case Some(input) =>
          input.finished.tryGet.flatMap {
            case None =>
              // Native network-mux Types.hs:305–308 (ouroboros-network c45735a5) bearerAsChannel
              // receives msBlob only; protocol and direction checks begin with the negotiated
              // application.
              input.feed(sdu.payload)(
                inbound((Protocols.Handshake, config.role)).offer(sdu.payload)
              )
            case Some(_) => dispatch.installed.get *> routeApplication(sdu)
          }

      val closedByPeer = NetworkError.BearerClosed(NetworkError.Closure.PeerClosed)
      // Socket.hs:74–110 (ouroboros-network c45735a5) reads exactly one SDU. Decoder
      // acknowledgement may pause the handshake; no following SDU's deadline starts until the next
      // logical read begins.
      def readHeader(
          held: Bytes,
          available: Bytes,
          input: Pull.Timed[F, Byte]
      ): Pull[F, NetworkError, Unit] =
        val installed =
          if held.size != 0 then F.unit
          else
            handshakeInput.traverse_(input =>
              input.finished.tryGet.flatMap(_.fold(F.unit)(_ => dispatch.installed.get))
            )
        Pull.eval(installed) >> readHeaderReady(held, available, input)

      def readHeaderReady(
          held: Bytes,
          available: Bytes,
          input: Pull.Timed[F, Byte]
      ): Pull[F, NetworkError, Unit] =
        if available.nonEmpty then
          val count = (WireMux.HeaderBytes - held.size).min(available.size)
          val header = held ++ available.take(count)
          val rest = available.drop(count)
          val deadline =
            if held.size != 0 then Pull.done
            else
              Pull
                .eval(handshakeInput.traverse(_.finished.tryGet).map { status =>
                  if status.exists(_.isEmpty) then config.handshakeSduTimeout
                  else config.sduTimeout
                })
                .flatMap(input.timeout)
          deadline >> (if header.size < WireMux.HeaderBytes then readHeader(header, rest, input)
                       else
                         WireMux.decodeHeader(header, config.maxSduPayload) match
                           case Left(error) => Pull.output1(NetworkError.Framing(error))
                           case Right(value) =>
                             readPayload(value, Nil, value.payloadLength, rest, input))
        else
          input.uncons.flatMap {
            case None =>
              Pull.output1(
                if held.size == 0 then closedByPeer
                else NetworkError.Framing(WireMux.Error.TruncatedHeader(held.size))
              )
            case Some((Left(_), _)) =>
              Pull.output1(NetworkError.SduTimeout(NetworkError.SduOperation.Read))
            case Some((Right(chunk), rest)) => readHeader(held, Bytes.wrap(chunk.toArray), rest)
          }

      // The payload whose parts, newest first, total `size` bytes, in an array of its own: a part
      // shares the read chunk it came from, which a payload kept by its handler (a transaction, a
      // block) would otherwise pin. Copied once, as `protocol/Mux` joins its parts and the
      // reference's socket bearer concatenates the chunks of one SDU (network-mux 0.11.0.0,
      // `Network/Mux/Bearer/Socket.hs`, `recvLen'`); the bytes went through a boxed `Vector[Byte]`
      // before (issue 1567).
      def joined(parts: List[Bytes], size: Int): Bytes = parts match
        case only :: Nil => only.compact
        case _ =>
          val out = new Array[Byte](size)
          // newest first: each part ends where the one after it starts
          val _ = parts.foldLeft(size) { (end, part) =>
            part.copyTo(out, end - part.size)
            end - part.size
          }
          Bytes.wrap(out)

      def readPayload(
          header: WireMux.Header,
          parts: List[Bytes],
          remaining: Int,
          available: Bytes,
          input: Pull.Timed[F, Byte]
      ): Pull[F, NetworkError, Unit] =
        if remaining == 0 then
          val payload = joined(parts, header.payloadLength)
          input.timeout(Duration.Zero) >> Pull
            .eval(
              route(WireMux.Sdu(header.timestamp, header.protocol, header.direction, payload))
            )
            .flatMap {
              case Some(error) => Pull.output1(error)
              case None        => readHeader(Bytes.empty, available, input)
            }
        else if available.nonEmpty then
          val count = remaining.min(available.size)
          readPayload(
            header,
            available.take(count) :: parts,
            remaining - count,
            available.drop(count),
            input
          )
        else
          input.uncons.flatMap {
            case None =>
              Pull.output1(
                NetworkError.Framing(
                  WireMux.Error
                    .TruncatedPayload(header.payloadLength, header.payloadLength - remaining)
                )
              )
            case Some((Left(_), _)) =>
              Pull.output1(NetworkError.SduTimeout(NetworkError.SduOperation.Read))
            case Some((Right(chunk), rest)) =>
              readPayload(header, parts, remaining, Bytes.wrap(chunk.toArray), rest)
          }

      // The bearer's failure ends its stream and is kept aside, then taken as the reader's result
      // ahead of what the pull saw of the end: inside `timed`, fs2's `merge` would raise it in a
      // fiber that may end before the merge joins it, and the runtime reports such a fiber's
      // failure besides (issue 647).
      val reader: F[NetworkError] =
        Deferred[F, Throwable].flatMap { failed =>
          bearer.reads
            .handleErrorWith(cause => Stream.exec(failed.complete(cause).void))
            .chunkLimit(config.readChunkBytes)
            .unchunks
            .pull
            .timed(readHeader(Bytes.empty, Bytes.empty, _))
            .stream
            .compile
            .last
            .flatMap(seen =>
              failed.tryGet.map(_.fold(seen.getOrElse(closedByPeer))(NetworkError.ofReader))
            )
            .handleError(NetworkError.ofReader)
        }

      def legacyWriter(queue: MuxEgress.Outbox[F]): F[NetworkError] =
        queue
          .run { (lane, payload) =>
            dispatch.check((lane.protocol, lane.role)).flatMap {
              case Some(error) => F.pure(Left(error))
              case None =>
                Clock[F].monotonic.flatMap { now =>
                  val frames = WireMux
                    .segmentProtocolMessage(
                      payload,
                      now.toMicros & 0xffffffffL,
                      sending(lane.role),
                      config.sduSize,
                      lane.protocol,
                      config.sendLimit(lane.protocol)
                    )
                    .flatMap(_.traverse(WireMux.encode))
                  frames match
                    case Left(reason)   => F.pure(Left(NetworkError.MuxWrite(reason)))
                    case Right(encoded) =>
                      // Egress.hs:189–213 (ouroboros-network c45735a5) rotates after one SDU.
                      // Socket.hs:190–230 gives each actual write one budget per SDU, and a write
                      // of several SDUs one budget for each of them (`writeSocketMany`,
                      // Socket.hs:219–225).
                      val perSdu =
                        if lane.protocol == Protocols.Handshake then config.handshakeSduTimeout
                        else config.sduTimeout
                      written(
                        F.timeoutTo(
                          bearer
                            .write(Chunk.concat(encoded.map(b => Chunk.array(b.toArray))))
                            .as(Right(()): Either[NetworkError, Unit]),
                          perSdu * encoded.size.toLong,
                          F.pure(Left(NetworkError.SduTimeout(NetworkError.SduOperation.Write)))
                        )
                      )(List((lane.protocol, lane.role) -> encoded.map(_.size.toLong).sum))
                }
            }
          }
          .handleError(t => NetworkError.fromThrowable("bearer failed", t))

      // The native writeMany lock surrounds the bearer's timestamp and timeout. Each lane can
      // still wait for readiness and its grant independently (Mux.hs:465-471 at 7732e7ec).
      def writeBatch(
          parts: Vector[MuxEgress.Part],
          timeout: FiniteDuration
      ): F[Either[NetworkError, Unit]] =
        F.monotonic.flatMap { stamp =>
          parts.traverse { part =>
            WireMux.encode(
              WireMux.Sdu(
                stamp.toMicros & 0xffffffffL,
                part.lane.protocol,
                sending(part.lane.role),
                part.bytes
              )
            )
          } match
            case Left(reason) => F.pure(Left(NetworkError.MuxWrite(reason)))
            case Right(frames) =>
              val chunk = Chunk.concat(frames.map(b => Chunk.array(b.toArray)))
              // a batch's bytes are counted once the write returns, by mini-protocol, and not for
              // a write that fails (`muxer`, `Network/Mux/Egress.hs` 214-228 at f4bf3dd0)
              written(
                F.timeoutTo(
                  bearer.write(chunk).as(Right(()): Either[NetworkError, Unit]),
                  timeout * frames.size.toLong,
                  F.pure(Left(NetworkError.SduTimeout(NetworkError.SduOperation.Write)))
                )
              )(
                parts
                  .groupMapReduce(part => (part.lane.protocol, part.lane.role))(part =>
                    WireMux.HeaderBytes.toLong + part.bytes.size
                  )(_ + _)
                  .toList
              )
        }

      def checkedBatch(parts: Vector[MuxEgress.Part])(
          write: FiniteDuration => F[Either[NetworkError, Unit]]
      ): F[Either[NetworkError, Unit]] =
        parts
          .map(_.lane)
          .distinct
          .traverse(key => dispatch.check(key.protocol -> key.role))
          .flatMap { checks =>
            checks.flatten.headOption match
              case Some(error) => F.pure(Left(error))
              case None =>
                write(
                  if parts.exists(_.lane.protocol == Protocols.Handshake) then
                    config.handshakeSduTimeout
                  else config.sduTimeout
                )
          }

      def scheduledWriter(queue: MuxEgress.Scheduled[F], policy: Scheduling[F]): F[NetworkError] =
        (Ref.of[F, Map[EgressLane, FiniteDuration]](Map.empty), Semaphore[F](1)).tupled
          .flatMap { (previous, lock) =>
            queue.run(131072, policy.pollInterval) { (lane, parts) =>
              checkedBatch(parts) { timeout =>
                val byProtocol = parts.groupMapReduce(_.lane.protocol)(part =>
                  WireMux.HeaderBytes + part.bytes.size
                )(_ + _)
                val bytes = byProtocol.values.sum
                for
                  before <- F.monotonic
                  ready <- F.timeoutTo(writable.as(true), timeout, F.pure(false))
                  result <-
                    if !ready then
                      F.pure(Left(NetworkError.SduTimeout(NetworkError.SduOperation.Write)))
                    else
                      for
                        after <- F.monotonic
                        last <- previous.get.map(_.getOrElse(lane, Duration.Zero))
                        _ <- policy.grants.beforeWrite(
                          lane,
                          bytes,
                          byProtocol,
                          after - before,
                          last
                        )
                        start <- F.monotonic
                        result <- F.uncancelable { poll =>
                          // the lanes write in the order they came, and none after a write that did
                          // not complete, whose lock is never released: part of an SDU may be on the
                          // wire (`withWriteLock`, `network-mux/src/Network/Mux/Egress.hs:203-224` at
                          // ouroboros-network b658ab88). The mux ends with that write
                          poll(lock.acquire) *>
                            poll(writeBatch(parts, timeout)).flatTap {
                              case Left(_) => F.unit
                              case Right(_) =>
                                lock.release *> F.monotonic.flatMap(end =>
                                  policy.grants.afterWrite(lane, bytes, end) *> previous
                                    .update(_.updated(lane, end - start))
                                )
                            }
                        }
                      yield result
                yield result
              }
            }
          }
          .handleError(t => NetworkError.fromThrowable("bearer failed", t))

      val applicationWriter = queues.fold(
        out =>
          scheduling.fold(legacyWriter(out))(policy =>
            out
              .runBatches(131072, policy.pollInterval)(parts =>
                checkedBatch(parts)(writeBatch(parts, _))
              )
              .handleError(t => NetworkError.fromThrowable("bearer failed", t))
          ),
        (q, policy) => scheduledWriter(q, policy)
      )
      val writer =
        raw.fold(applicationWriter)(q => F.race(legacyWriter(q), applicationWriter).map(_.merge))

      for
        _ <- F.background(reader.flatMap(reported))
        // a write that ends canceled of its own accord ends the mux too, as one that fails does: its
        // lock stays held, and nobody else would say that the writer is gone
        _ <- F.background(
          F.background(writer)
            .use(
              _.flatMap(
                _.fold(
                  F.pure(
                    NetworkError.fromThrowable(
                      "bearer failed",
                      new java.util.concurrent.CancellationException("write canceled")
                    )
                  ),
                  F.raiseError,
                  identity
                )
              )
            )
            .flatMap(e => ending.end(MuxCounters.End.Writer(e)))
        )
        channels <- Resource.eval(
          inbound.toList
            .traverse { case (key @ (protocol, role), ingress) =>
              for
                buffer <- Async[F].delay(new ReceiveBuffer(config.receiveBufferLimit))
                lock <- Mutex[F]
              yield key -> (
                channel(
                  protocol,
                  role,
                  ingress,
                  if protocol == Protocols.Handshake then raw.getOrElse(outbound) else outbound,
                  scheduling.nonEmpty,
                  ending,
                  buffer,
                  lock,
                  config,
                  dispatch,
                  handshakeInput
                    .filter(_ => (protocol, role) == (Protocols.Handshake, config.role))
                ),
                buffer,
                lock
              )
            }
            .map(_.toMap)
        )
      yield new Mux[F]:
        override val connectionId = transportId
        def awaitResponderActivity(using Raise[F, NetworkError]): F[Unit] =
          F.race(ending.get, dispatch.active.get).flatMap(_.fold(_.raise[F, Unit], F.pure))
        private[network] override def finishResponder(protocol: Int)(using
            @scala.annotation.unused A: cats.Applicative[F]
        ): F[Unit] =
          val key = protocol -> Role.Responder
          (inbound.get(key), channels.get(key)).tupled.traverse_ { case (ingress, (_, buf, lock)) =>
            lock.lock.surround(
              F.uncancelable(_ => F.delay(buf.size.toLong).flatMap(ingress.markIdle))
            )
          }
        override def awaitResponderInput(protocol: Int)(using Raise[F, NetworkError]): F[Unit] =
          val key = protocol -> Role.Responder
          (inbound.get(key), channels.get(key)).tupled.fold(F.never[Unit]) { case (ingress, _) =>
            ending.tryGet.flatMap {
              case Some(reason) => reason.raise[F, Unit]
              case None         =>
                // Any bytes left in the channel buffer stay in place and are counted in ingress
                // so a restarted responder advances over them linearly (`Network/Mux.hs:334-351`,
                // ouroboros-network c45735a5).
                finishResponder(protocol) *> F
                  .race(ending.get, ingress.awaitResponderBytes)
                  .flatMap(_.fold(_.raise[F, Unit], F.pure))
            }
          }
        def installApplication(initiators: Set[Int], responders: Set[Int])(using
            Raise[F, NetworkError]
        ): F[Unit] =
          val allowed = initiators.map(_ -> Role.Initiator) ++ responders.map(_ -> Role.Responder)
          val invalid = allowed.toVector.sortBy((p, r) => (p, r.ordinal)).find { key =>
            key._1 == Protocols.Handshake || !channels.contains(key)
          }
          val handshakePending = inbound.toVector
            .filter(_._1._1 == Protocols.Handshake)
            .traverse { (key, ingress) =>
              val (_, buffer, _) = channels(key)
              ingress.pendingFrames.map(inQ => inQ || buffer.size > 0)
            }
            .map(_.contains(true))
          val validation = invalid.fold(dispatch.install(allowed, handshakePending)) { (p, role) =>
            F.pure(
              Left(
                NetworkError.IllegalTransition(
                  p,
                  if p == Protocols.Handshake || !protocols(p) then
                    NetworkError.RuntimeViolation.UnexpectedProtocol(p)
                  else NetworkError.RuntimeViolation.NotRegistered(role)
                )
              )
            )
          }
          handshakeInput.traverse_(input =>
            F.race(ending.get, input.finished.get).flatMap(_.fold(_.raise[F, Unit], F.pure))
          ) *> F
            .race(ending.get, raw.fold(outbound.flush)(_.flush))
            .flatMap(
              _.fold(
                _.raise[F, Unit],
                _ =>
                  validation.flatMap(
                    _.fold(
                      error => ending.end(MuxCounters.End.Refused(error)) *> error.raise[F, Unit],
                      F.pure
                    )
                  )
              )
            )
        def channel(protocol: Int)(using Raise[F, NetworkError]) = channel(protocol, config.role)
        def channel(protocol: Int, role: Role)(using Raise[F, NetworkError]) =
          dispatch.check((protocol, role)).flatMap {
            case Some(error) => error.raise[F, MuxChannel[F]]
            case None =>
              channels.get((protocol, role)) match
                case Some((c, _, _)) =>
                  inbound.get((protocol, role)).traverse_(_.beginRun).as(c)
                case None =>
                  NetworkError
                    .IllegalTransition(
                      protocol,
                      NetworkError.RuntimeViolation.NotRegistered(role)
                    )
                    .raise[F, MuxChannel[F]]
          }
        def closed = ending.get
        def failure = ending.tryGet
        def abort(reason: NetworkError) = ending.end(MuxCounters.End.Released(reason))
        override def miniProtocolFailed(protocol: Int, role: Role, error: NetworkError) =
          ending.end(MuxCounters.End.MiniProtocol(protocol, role, error))
        override def applicationStarted(using cats.Applicative[F]) = started.complete(()).void
        private[network] override def responderStarted(protocol: Int)(using cats.Applicative[F]) =
          inbound.get(protocol -> Role.Responder).traverse_(_.startRun)
    }

  /** A queued payload, else the connection's closure, else nothing yet. The reader queues every SDU
    * it has read before it records the closure, so once the closure is seen the queue is looked at
    * again: a payload queued between the first look and the closure is delivered before the closure
    * is reported (issue 389, where a clean shutdown's last message was reported as the peer's close
    * instead).
    */
  private[network] def queuedOrClosed[F[_]: Monad, A](
      tryTake: F[Option[A]],
      closure: F[Option[NetworkError]]
  ): F[Option[Either[NetworkError, A]]] =
    tryTake.flatMap {
      case Some(payload) => Monad[F].pure(Some(Right(payload)))
      case None =>
        closure.flatMap {
          case None         => Monad[F].pure(None)
          case Some(reason) => tryTake.map(again => Some(again.toRight(reason)))
        }
    }

  private def channel[F[_]: Async](
      id: Int,
      role: Role,
      ingress: Ingress[F],
      outbound: MuxEgress.Output[F],
      batched: Boolean,
      closed: Ending[F],
      buffer: ReceiveBuffer,
      lock: Mutex[F],
      config: Config,
      dispatch: Dispatch[F],
      handshakeInput: Option[HandshakeInput[F]]
  ): MuxChannel[F] = new MuxChannel[F]:
    private val F = Async[F]
    def protocol = id

    private def permitted(using Raise[F, NetworkError]): F[Unit] =
      dispatch.check((id, role)).flatMap(_.fold(F.unit)(_.raise[F, Unit]))

    def send(message: Bytes)(using Raise[F, NetworkError]): F[Unit] = enqueue(message, None)
    override private[network] def sendTracked(message: Bytes, admitted: Deferred[F, Unit])(using
        Raise[F, NetworkError]
    ): F[Unit] = enqueue(message, Some(admitted))

    private def enqueue(message: Bytes, receipt: Option[Deferred[F, Unit]])(using
        Raise[F, NetworkError]
    ): F[Unit] = permitted *>
      (if message.size == 0 || message.size > config.sendLimit(id) then
         NetworkError
           .IllegalTransition(
             id,
             NetworkError.RuntimeViolation.OutgoingMessageSize(message.size, config.sendLimit(id))
           )
           .raise
       else
         // The outbox queues the message or reports the closure, never both (issue 389). The
         // reference's send likewise returns once its message is in the egress buffer, and never
         // looks at the mux's status (network-mux `Network/Mux.hs` 694-710, `muxChannel`,
         // ouroboros-network c45735a5).
         closed.tryGet.flatMap {
           case Some(reason) => reason.raise[F, Unit]
           case None =>
             outbound
               .send(id, role, message, closed.get, receipt)
               .flatMap(_.fold(_.raise[F, Unit], F.pure))
         })

    def flush: F[Unit] = F.race(closed.get, outbound.flush).void
    override def drain(ordinary: => F[Unit])(using Raise[F, NetworkError]): F[Unit] =
      def open(wait: F[Unit]) =
        F.race(closed.get, wait).flatMap(_.fold(_.raise[F, Unit], F.pure))
      val lane = open(outbound.drain(MuxEgress.Lane(id, role)))
      val unexpected = NetworkError.UnexpectedIngress(id)
      // the cause the mux records, which is an earlier one when the connection had already ended
      val fail = closed.end(MuxCounters.End.MiniProtocol(id, role, unexpected)) *> closed.get
        .flatMap(_.raise[F, Unit])
      def buffered = F.delay(buffer.size.toLong)
      // what the run waits for of its own last messages, given how it waits for them to be written:
      // the reference's job waits the same whether it was started eagerly or on demand
      // (`Network/Mux.hs:382-386`, f4bf3dd0)
      def sent(written: => F[Unit]) = config.ingress.runEnd match
        case IngressLimits.RunEnd.Written => written
        case IngressLimits.RunEnd.Taken   => open(outbound.taken(MuxEgress.Lane(id, role)))
      ingress.idle match
        case IngressLimits.IdleInitiator.Queued => sent(if batched then lane else ordinary)
        // as the reference's job ends (`Network/Mux.hs:366-387`, f4bf3dd0): bytes left unread
        // fail it at once, and bytes that arrive while its own last messages wait
        // ([[IngressLimits.RunEnd]]); after that the run goes idle in the step that finds nothing
        // unread
        case IngressLimits.IdleInitiator.Refused =>
          buffered
            .flatMap(ingress.unread)
            .ifM(
              fail,
              F.race(ingress.awaitQueued, sent(lane)).flatMap {
                case Left(_) => fail
                case Right(_) =>
                  buffered.flatMap(ingress.endRun).flatMap(idle => F.unlessA(idle)(fail))
              }
            )

    def recv[A](maxBytes: Int)(decoder: IncrementalDecoder[A])(using
        Raise[F, NetworkError]
    ): F[A] =
      receive(maxBytes, decoder.initial)(decoder.resumeForMux)

    def recvObserved[A](
        limit: Progress.MessageLimit,
        observer: Progress.Observer[F],
        acquire: F[Progress.ReceiveScope[F]],
        deadline: ProtocolDeadline,
        state: String
    )(decoder: IncrementalDecoder[A])(using Handle[F, NetworkError]): F[A] =
      if id == Protocols.Handshake then
        NetworkError
          .IllegalTransition(id, NetworkError.RuntimeViolation.UnexpectedProtocol(id))
          .raise[F, A]
      else
        // the lock is taken before the scope is acquired and held until the scope was told of the
        // receive's end, so that receives take turns. The scope registered, the decoder is started,
        // and only its steps are timed: the reply's receipt is told outside the limit
        // (`recvMessageObserved` and `recvMessage`, `Driver/Limits.hs` 306-316 and 375-391 at
        // b658ab88)
        lock.lock.surround(
          Progress.observed(observer, acquire) { scope =>
            val observing = Observing(observer, scope)
            F.delay(decoder.initial).flatMap { initial =>
              val decoded =
                receiving(limit.bytes, initial, Some(observing))(decoder.resumeForMux)
              Timed
                .within(deadline, id, state)(decoded)
                .product(observing.trailing)
                .flatMap((value, trailing) => observing.complete(trailing).as(value))
            }
          }
        )

    /** An observed receive's observer and the scope of its reply. */
    private final case class Observing(
        observer: Progress.Observer[F],
        scope: Progress.ReceiveScope[F]
    ):
      /** The decoder used up its input and the channel is about to take a new batch. */
      def awaiting: F[Unit] = ingress.hasPending.ifM(F.unit, scope.awaiting)

      /** A batch of `bytes` taken from the queue: within the bound, told to the scope, then timed
        * and counted, before the decoder sees it (`recvChunk`, `Driver/Progress.hs` 256-273 at
        * b658ab88).
        */
      def chunk(bytes: Long)(using Raise[F, NetworkError]): F[Unit] =
        observer.bound
          .admit(bytes)
          .fold(
            NetworkError.IllegalTransition(id, _).raise[F, Unit],
            _ =>
              scope.receivedChunk *>
                Clock[F].monotonic.flatMap(at => observer.update(_.chunk(bytes, at)))
          )

      /** The first read of a run started again: the `bytes` its last run left unread and those that
        * arrived since, at hand as the reference's channel finds them in its queue.
        */
      def restored(bytes: Long)(using Raise[F, NetworkError]): F[Unit] =
        scope.awaiting *> chunk(bytes)

      /** The input the decoded reply left over: the rest of the buffer and of the batch taken. */
      def trailing: F[Long] = (F.delay(buffer.size.toLong), ingress.pendingSize).mapN(_ + _)

      /** The reply is decoded, leaving `trailing` bytes: its receipt to the scope, then the input
        * it left over, with its read time, kept for the next as the receive ends (`recvComplete`,
        * `Driver/Progress.hs` 280-313 at b658ab88).
        */
      def complete(trailing: Long)(using Raise[F, NetworkError]): F[Unit] =
        observer.get.flatMap(
          _.complete(trailing).fold(
            NetworkError.IllegalTransition(id, _).raise[F, Unit],
            (receipt, left, next) => scope.complete(receipt, left) *> observer.commit(next)
          )
        )

    /** A receive under the channel's lock. */
    private def receive[S, A](maxBytes: Int, initial: S)(
        decode: (S, Bytes) => (S, Either[Unit, DecodeResult[A]])
    )(using
        Raise[F, NetworkError]
    ): F[A] =
      lock.lock.surround(receiving(maxBytes, initial, None)(decode))

    /** A receive, its caller holding the channel's lock; with `observing`, the receive of
      * [[MuxChannel.recvObserved]], which tells each wait and each batch taken to its scope.
      */
    private def receiving[S, A](maxBytes: Int, initial: S, observing: Option[Observing])(
        decode: (S, Bytes) => (S, Either[Unit, DecodeResult[A]])
    )(using
        Raise[F, NetworkError]
    ): F[A] = {
      def decodeNow(cursor: S): F[A] = permitted *>
        F.delay(buffer.view).flatMap { held =>
          // A decoder that throws on the peer's bytes is a defect of this connection's input
          // (network RethrowPolicy.hs: ShutdownPeer), never one of the node.
          Either.catchNonFatal(decode(cursor, held)) match
            case Left(cause) => NetworkError.DecoderDefect(id, cause).raise[F, A]
            case Right((next, Left(()))) =>
              ingress.hasPending.flatMap {
                case true => await(next)
                case false =>
                  if held.size > maxBytes then NetworkError.IngressLimit(id, held.size).raise[F, A]
                  else NetworkError.Decode(id, ProtocolError.MessageByteLimitExceeded).raise[F, A]
              }
            case Right((_, Right(DecodeResult.Decoded(value, consumed)))) =>
              if consumed > maxBytes then NetworkError.IngressLimit(id, consumed).raise[F, A]
              else
                handshakeInput match
                  case Some(input) =>
                    F.uncancelable { _ =>
                      F.delay {
                        buffer.consume(consumed)
                        buffer.clear()
                      } *>
                        ingress.clearHandshakeSuffix *>
                        input.complete
                    }.as(value)
                  case None =>
                    F.uncancelable { _ =>
                      F.delay(buffer.consume(consumed))
                    }.as(value)
            case Right((_, Right(DecodeResult.Failed(reason)))) =>
              NetworkError.Decode(id, reason).raise[F, A]
            case Right((next, Right(DecodeResult.NeedMore))) =>
              ingress.hasPending.flatMap {
                case true => await(next)
                case false =>
                  if held.size > maxBytes then NetworkError.IngressLimit(id, held.size).raise[F, A]
                  else
                    handshakeInput.traverse_(_.continue) *>
                      await(next)
              }
        }

      // Wait for an SDU, or capture the entire queued ingress batch atomically into `pending`
      // (`Network/Mux.hs:712-723`, ouroboros-network c45735a5) before feeding its chunks into
      // `buffer` one at a time on demand without cancellation windows between dequeue and insertion.
      def await(cursor: S): F[A] =
        def takeOrWait: F[Captured] =
          permitted *> F
            .uncancelable { _ =>
              queuedOrClosed(ingress.capturePending, closed.tryGet)
                .flatMap {
                  case Some(Right(captured)) => F.pure(Some(captured))
                  case Some(Left(reason))    => reason.raise[F, Option[Captured]]
                  case None                  => F.pure(None)
                }
            }
            .flatMap {
              case Some(captured) => F.pure(captured)
              case None =>
                dispatch.waitChoice((id, role)).flatMap {
                  case WaitChoice.Denied(err) => err.raise[F, Captured]
                  case WaitChoice.Configured =>
                    F.race(closed.get, ingress.awaitBytes) *> F.cede *> takeOrWait
                  case WaitChoice.Unconfigured =>
                    F.race(closed.get, F.race(dispatch.installed.get, ingress.awaitBytes)) *>
                      F.cede *> takeOrWait
                }
            }

        def drainPending: F[A] =
          F.uncancelable { _ =>
            ingress.headPending.flatMap {
              case None => F.pure(DrainStep.Decode)
              case Some(h) =>
                F.delay {
                  val attempted = buffer.size.toLong + h.bytes.size.toLong
                  (attempted, buffer.appendPrefix(h.bytes))
                }.flatMap {
                  case (_, (true, rest)) =>
                    val markConsumed =
                      if h.isWhole then handshakeInput.traverse_(_.consumed) else F.unit
                    (ingress.advancePending(h.seq, rest) *> markConsumed)
                      .as(DrainStep.Decode)
                  case (attempted, (false, _)) =>
                    F.pure(DrainStep.Overrun(attempted))
                }
            }
          }.flatMap {
            case DrainStep.Overrun(bytes) => NetworkError.IngressLimit(id, bytes).raise[F, A]
            case DrainStep.Decode         => decodeNow(cursor)
          }

        observing.traverse_(_.awaiting) *> takeOrWait.flatMap {
          case Captured.Batch(bytes) => observing.traverse_(_.chunk(bytes))
          case Captured.Held         => F.unit
        } *> drainPending

      F.delay(buffer.size > 0)
        .ifM(
          ifTrue = permitted *>
            ingress.beginBufferedReceive.flatMap(
              _.traverse_(batch => observing.traverse_(_.restored(batch.bytes)))
            ) *> decodeNow(initial),
          ifFalse = ingress.hasPending.ifM(
            ifTrue = await(initial),
            ifFalse = decodeNow(initial)
          )
        )
    }
