// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import cats.effect.{Ref, Resource, Sync}
import cats.syntax.all.*

/** Node-wide counters of the multiplexers of one set: how they have failed, each mux counted once,
  * as it ends, and the bytes they have sent and read: network-mux 1.2.0.0's `Counters`
  * (`network-mux/src/Network/Mux/Counters.hs` at ouroboros-network f4bf3dd0), which cardano-node
  * 11.2.4 keeps for its node-to-node muxes and for its node-to-client ones and traces every seven
  * seconds. A mux made without counters counts nothing.
  */
trait MuxCounters[F[_]]:
  /** Count one failure. */
  def count(failure: MuxCounters.Failure): F[Unit]

  /** The failures counted so far. */
  def failures: F[MuxCounters.Failures]

  /** The failures, and the bytes of every mux, ended or running, as the reference's loop reads them
    * (`snapshotCountersWith atomically`): the set at once, then each running mux's cells one at a
    * time, not in one transaction (the reference's `readCounters`, for its tests); a mux's cells
    * are left as they were when it ends, so a mux ending meanwhile is counted once, and a sum never
    * goes down.
    */
  def snapshot: F[MuxCounters.Counts]

  /** A mux's byte cells for as long as it runs (`withByteCells`, `Counters.hs` 221-258): among the
    * running muxes' while it runs, and their counts into the ended muxes' totals as it is released.
    * The cells must be written no more once released: their mux's reader and writer have stopped.
    */
  def cells: Resource[F, MuxCounters.Cells[F]]

object MuxCounters:
  /** A mini-protocol by its number and our side of it: the reference's `(MiniProtocolNum,
    * MiniProtocolDir)`.
    */
  type Key = (Int, Mux.Role)

  /** One set's counts as a snapshot reads them (`Counts`, `Counters.hs` 102-108). The bytes are
    * those on the wire, SDU headers included, by mini-protocol and our side of it, the handshake's
    * not; a mini-protocol appears once it has carried something. A count is a `Long`, the
    * reference's a `Word64`: they part past 2^63 bytes, which a node does not move in its lifetime.
    */
  final case class Counts(failures: Failures, sent: Map[Key, Long], received: Map[Key, Long]):
    def bytesSent: Long = sent.values.sum
    def bytesReceived: Long = received.values.sum

  /** What one mux has sent and read, written by its writer and its reader alone (`ByteCells`,
    * `Counters.hs` 120-136).
    */
  trait Cells[F[_]]:
    /** Bytes written for a mini-protocol. */
    def sent(key: Key, bytes: Long): F[Unit]

    /** Bytes read for a mini-protocol. */
    def received(key: Key, bytes: Long): F[Unit]

  private final class Cell[F[_]](
      val sentBytes: Ref[F, Map[Key, Long]],
      val receivedBytes: Ref[F, Map[Key, Long]]
  ) extends Cells[F]:
    def sent(key: Key, bytes: Long): F[Unit] = sentBytes.update(_ |+| Map(key -> bytes))
    def received(key: Key, bytes: Long): F[Unit] = receivedBytes.update(_ |+| Map(key -> bytes))

  /** The set: its failures, the bytes of the muxes that have ended, the cells of the running ones
    * under the key each registered with, and the next key (`Counters`, `Counters.hs` 149-160).
    */
  private final case class State[F[_]](
      failures: Failures,
      retiredSent: Map[Key, Long],
      retiredReceived: Map[Key, Long],
      live: Map[Long, Cell[F]],
      next: Long
  )

  /** A fresh set, nothing counted (`newCounters`). */
  def make[F[_]: Sync]: F[MuxCounters[F]] =
    Ref.of[F, State[F]](State(Failures.none, Map.empty, Map.empty, Map.empty, 0L)).map(of[F])

  private def of[F[_]: Sync](state: Ref[F, State[F]]): MuxCounters[F] = new MuxCounters[F]:
    def count(failure: Failure): F[Unit] =
      state.update(st => st.copy(failures = st.failures.counted(failure)))
    def failures: F[Failures] = state.get.map(_.failures)
    def snapshot: F[Counts] =
      state.get.flatMap { st =>
        st.live.values.toList
          .traverse(cell => (cell.sentBytes.get, cell.receivedBytes.get).tupled)
          .map { read =>
            Counts(
              st.failures,
              (st.retiredSent :: read.map(_._1)).combineAll,
              (st.retiredReceived :: read.map(_._2)).combineAll
            )
          }
      }
    def cells: Resource[F, Cells[F]] =
      Resource
        .make(
          (Ref.of[F, Map[Key, Long]](Map.empty), Ref.of[F, Map[Key, Long]](Map.empty))
            .mapN(Cell[F](_, _))
            .flatMap(cell =>
              state.modify(st =>
                (
                  st.copy(live = st.live.updated(st.next, cell), next = st.next + 1),
                  st.next -> cell
                )
              )
            )
        ) { (key, cell) =>
          (cell.sentBytes.get, cell.receivedBytes.get).tupled.flatMap((sent, received) =>
            state.update(st =>
              st.copy(
                retiredSent = st.retiredSent |+| sent,
                retiredReceived = st.retiredReceived |+| received,
                live = st.live - key
              )
            )
          )
        }
        .map(_._2)

  /** One failure of a mux, as the reference's monitor classifies the exception it died of
    * (`muxerFailure`, `demuxerFailure` and `countMiniProtocolFailure`, `Counters.hs` 296-390).
    */
  enum Failure:
    /** The peer took nothing within the SDU timeout (`SDUWriteTimeout`). */
    case WriteTimeout

    /** The bearer's write failed otherwise. */
    case WriteError

    /** An SDU header arrived and the rest did not in time (`SDUReadTimeout`). */
    case ReadTimeout

    /** The peer exceeded a mini-protocol's ingress limit (`IngressQueueOverRun`). */
    case Overrun

    /** An undecodable SDU, an unknown mini-protocol, data an initiator-only mux cannot take, or
      * data for an initiator that is not running.
      */
    case ProtocolError

    /** The bearer's read failed otherwise. */
    case ReadError

    /** The peer closed the connection while a mini-protocol ran. */
    case PeerClosed

    /** The reader or the writer ended for a reason of no other kind. */
    case OtherError

    /** A mini-protocol ended with a failure of its own, by its number and our side of it. */
    case MiniProtocol(protocol: Int, role: Mux.Role)

  /** How the muxes have failed (`Failures`, `Counters.hs` 51-90). */
  final case class Failures(
      writeTimeouts: Long,
      writeErrors: Long,
      readTimeouts: Long,
      overruns: Long,
      protocolErrors: Long,
      readErrors: Long,
      peerClosed: Long,
      otherErrors: Long,
      miniProtocols: Map[(Int, Mux.Role), Long]
  ):
    /** These failures and one more. */
    def counted(failure: Failure): Failures = failure match
      case Failure.WriteTimeout  => copy(writeTimeouts = writeTimeouts + 1)
      case Failure.WriteError    => copy(writeErrors = writeErrors + 1)
      case Failure.ReadTimeout   => copy(readTimeouts = readTimeouts + 1)
      case Failure.Overrun       => copy(overruns = overruns + 1)
      case Failure.ProtocolError => copy(protocolErrors = protocolErrors + 1)
      case Failure.ReadError     => copy(readErrors = readErrors + 1)
      case Failure.PeerClosed    => copy(peerClosed = peerClosed + 1)
      case Failure.OtherError    => copy(otherErrors = otherErrors + 1)
      case Failure.MiniProtocol(p, r) =>
        copy(miniProtocols = miniProtocols.updatedWith((p, r))(n => Some(n.getOrElse(0L) + 1)))

    /** The mini-protocol failures, summed. */
    def miniProtocolFailures: Long = miniProtocols.values.sum

  object Failures:
    /** No failure counted (`noFailures`). */
    val none: Failures = Failures(0, 0, 0, 0, 0, 0, 0, 0, Map.empty)

  /** Who ended a mux, and with what: its reader (the reference's demuxer), its writer (the muxer),
    * one of its mini-protocols, or its owner, which releases it. The first end wins, so a mux has
    * exactly one.
    */
  enum End:
    case Reader(error: NetworkError)
    case Writer(error: NetworkError)
    case MiniProtocol(protocol: Int, role: Mux.Role, error: NetworkError)

    /** The owner let the connection go: the reference's mux stopped or its threads cancelled, which
      * counts nothing.
      */
    case Released(error: NetworkError)

    /** The mux refused the application it was asked to install: a refusal the reference throws to
      * its caller (`RuntimeError`), which counts nothing.
      */
    case Refused(error: NetworkError)

    /** What the channels raise once the mux has ended this way. */
    def cause: NetworkError = this match
      case Reader(e)             => e
      case Writer(e)             => e
      case MiniProtocol(_, _, e) => e
      case Released(e)           => e
      case Refused(e)            => e

  /** What an end counts as, if anything. `running` says whether a mini-protocol was running when it
    * ended: a peer's close read while none was is a clean end and counts nothing, as the
    * reference's monitor stops the mux then (`Network/Mux.hs` 638-660 at f4bf3dd0). The reference's
    * bearer reads an end of the stream within an SDU as the peer's close too (`Bearer/Socket.hs`
    * 436-457), so a truncated SDU counts as one.
    *
    * A reset or a broken pipe is a peer's close in the reference, which tells it by the socket's
    * errno; the JVM gives a transport failure no errno, so here it counts as a read or a write
    * error.
    */
  def classify(end: End, running: Boolean): Option[Failure] = end match
    case End.Released(_) | End.Refused(_) => None
    case End.Reader(error)                => reader(error, running)
    case End.Writer(error)                => writer(error)
    case End.MiniProtocol(p, r, error)    => miniProtocol(p, r, error)

  private def closedByPeer(running: Boolean): Option[Failure] =
    Option.when(running)(Failure.PeerClosed)

  private def reader(error: NetworkError, running: Boolean): Option[Failure] =
    import NetworkError.*
    error match
      case BearerClosed(Closure.PeerClosed) => closedByPeer(running)
      case Framing(xyz.kd5ujc.scarab.protocol.Mux.Error.TruncatedHeader(_)) |
          Framing(xyz.kd5ujc.scarab.protocol.Mux.Error.TruncatedPayload(_, _)) =>
        closedByPeer(running)
      case BearerClosed(Closure.Transport(_, _)) => Some(Failure.ReadError)
      case SduTimeout(_)                         => Some(Failure.ReadTimeout)
      case IngressLimit(_, _)                    => Some(Failure.Overrun)
      case UnexpectedIngress(_) | Framing(_) | IllegalTransition(_, _) =>
        Some(Failure.ProtocolError)
      case BearerClosed(Closure.Aborted) | BearerClosed(Closure.AbortedBy(_)) => None
      case Connect(_, _) | Timeout(_, _) | DeactivationTimeout() | TxSubmission(_) |
          HandshakeRefused(
            _
          ) | VersionMismatch(_, _) | Decode(_, _) | LeiosFetchRefused(_) | LeiosFetchInvalidReply(
            _
          ) | LeiosNotifyExcessiveRequests(_) | QueryRefused(_) | StateAcquireFailure(_, _, _, _) |
          NotKept(_, _) | Unjudged(_, _) | RangeRefused(_) | ProtocolIdleTimeout(_) | Defect(_) |
          DecoderDefect(_, _) | ServingDefect(_, _) | BearerDefect(_) | MuxSetup(_) | MuxWrite(_) =>
        Some(Failure.OtherError)

  private def writer(error: NetworkError): Option[Failure] =
    import NetworkError.*
    error match
      case SduTimeout(_)                         => Some(Failure.WriteTimeout)
      case BearerClosed(Closure.Transport(_, _)) => Some(Failure.WriteError)
      case BearerClosed(Closure.PeerClosed)      => Some(Failure.PeerClosed)
      case BearerClosed(Closure.Aborted) | BearerClosed(Closure.AbortedBy(_)) => None
      case Connect(_, _) | Timeout(_, _) | DeactivationTimeout() | TxSubmission(_) |
          HandshakeRefused(
            _
          ) | VersionMismatch(_, _) | IngressLimit(_, _) | UnexpectedIngress(_) | Decode(_, _) |
          IllegalTransition(_, _) | LeiosFetchRefused(_) | LeiosFetchInvalidReply(_) |
          LeiosNotifyExcessiveRequests(_) | QueryRefused(_) | StateAcquireFailure(_, _, _, _) |
          NotKept(_, _) | Unjudged(_, _) | RangeRefused(_) | ProtocolIdleTimeout(_) | Defect(_) |
          DecoderDefect(_, _) | ServingDefect(_, _) | BearerDefect(_) | Framing(_) | MuxSetup(_) |
          MuxWrite(_) =>
        Some(Failure.OtherError)

  /** A mini-protocol's own failure counts under its number and our side of it, but for data its
    * initiator was not running for, which the reference counts as a protocol error
    * (`countMiniProtocolFailure`, `Counters.hs` 367-390). The mux's own errors, raised to a
    * mini-protocol after its end, and a cancellation by the connection's release count nothing: the
    * reference's `muxOwn` and asynchronous exceptions.
    */
  private def miniProtocol(protocol: Int, role: Mux.Role, error: NetworkError): Option[Failure] =
    import NetworkError.*
    error match
      case UnexpectedIngress(_) => Some(Failure.ProtocolError)
      case BearerClosed(Closure.PeerClosed) | BearerClosed(Closure.Transport(_, _)) | BearerClosed(
            Closure.Aborted
          ) | SduTimeout(_) | Framing(_) | MuxSetup(_) | MuxWrite(_) | BearerDefect(_) =>
        None
      case BearerClosed(Closure.AbortedBy(_)) | Connect(_, _) | Timeout(_, _) |
          DeactivationTimeout() | TxSubmission(_) | HandshakeRefused(_) | VersionMismatch(_, _) |
          IngressLimit(_, _) | Decode(_, _) | IllegalTransition(_, _) | LeiosFetchRefused(_) |
          LeiosFetchInvalidReply(_) | LeiosNotifyExcessiveRequests(_) | QueryRefused(_) |
          StateAcquireFailure(_, _, _, _) | NotKept(_, _) | Unjudged(_, _) | RangeRefused(_) |
          ProtocolIdleTimeout(_) | Defect(_) | DecoderDefect(_, _) | ServingDefect(_, _) =>
        Some(Failure.MiniProtocol(protocol, role))
