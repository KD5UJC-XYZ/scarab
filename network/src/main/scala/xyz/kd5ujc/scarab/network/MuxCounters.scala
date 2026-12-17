// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import cats.effect.{Ref, Sync}
import cats.syntax.all.*

/** Node-wide counters of how the multiplexers of one set have failed, each mux counted once, as it
  * ends: network-mux 1.2.0.0's `Counters` (`network-mux/src/Network/Mux/Counters.hs` at
  * ouroboros-network f4bf3dd0), which cardano-node 11.2.4 keeps for its node-to-node muxes and for
  * its node-to-client ones and traces every seven seconds. A mux made without counters counts
  * nothing.
  */
trait MuxCounters[F[_]]:
  /** Count one failure. */
  def count(failure: MuxCounters.Failure): F[Unit]

  /** What has been counted so far. */
  def failures: F[MuxCounters.Failures]

object MuxCounters:
  /** A fresh set, nothing counted (`newCounters`). */
  def make[F[_]: Sync]: F[MuxCounters[F]] =
    Ref.of[F, Failures](Failures.none).map(of[F])

  private def of[F[_]](state: Ref[F, Failures]): MuxCounters[F] = new MuxCounters[F]:
    def count(failure: Failure): F[Unit] = state.update(_.counted(failure))
    def failures: F[Failures] = state.get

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
      case Connect(_, _) | Timeout(_, _) | TxSubmission(_) | HandshakeRefused(_) |
          VersionMismatch(_, _) | Decode(_, _) | LeiosFetchRefused(_) | LeiosFetchInvalidReply(_) |
          LeiosNotifyExcessiveRequests(_) | QueryRefused(_) | StateAcquireFailure(_, _, _, _) |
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
      case Connect(_, _) | Timeout(_, _) | TxSubmission(_) | HandshakeRefused(_) |
          VersionMismatch(_, _) | IngressLimit(_, _) | UnexpectedIngress(_) | Decode(_, _) |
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
      case BearerClosed(Closure.AbortedBy(_)) | Connect(_, _) | Timeout(_, _) | TxSubmission(_) |
          HandshakeRefused(_) | VersionMismatch(_, _) | IngressLimit(_, _) | Decode(_, _) |
          IllegalTransition(_, _) | LeiosFetchRefused(_) | LeiosFetchInvalidReply(_) |
          LeiosNotifyExcessiveRequests(_) | QueryRefused(_) | StateAcquireFailure(_, _, _, _) |
          NotKept(_, _) | Unjudged(_, _) | RangeRefused(_) | ProtocolIdleTimeout(_) | Defect(_) |
          DecoderDefect(_, _) | ServingDefect(_, _) =>
        Some(Failure.MiniProtocol(protocol, role))
