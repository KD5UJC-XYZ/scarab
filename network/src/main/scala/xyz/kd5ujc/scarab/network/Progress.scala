// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import cats.effect.{Concurrent, Ref}
import cats.effect.syntax.all.*
import cats.mtl.{Handle, Raise}
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.DomainError
import scala.concurrent.duration.FiniteDuration

/** Observations of each reply a channel receives ([[MuxChannel.recvObserved]]), as the reference's
  * progress driver makes them around its reads (`Ouroboros.Network.Driver.Progress`,
  * `ouroboros-network/framework/lib/Ouroboros/Network/Driver/Progress.hs` at b658ab88): the scope
  * of the reply is told when the receive waits for input, when a chunk arrives (before its time is
  * taken and before the decoder sees it), and the reply's receipt, the read time of the chunk that
  * held its last byte and its size, once it is decoded. A chunk is what one read of the channel
  * returns: here the batch of SDUs the channel takes from its ingress queue at once
  * (`capturePending`), as the reference's channel `recv` empties the queue in one step.
  */
object Progress:

  /** The most bytes one chunk may hold: positive and less than [[ChunkBound.Max]]
    * (`progressDriverWithLimits`, `Driver/Progress.hs` 184-187 at b658ab88).
    */
  opaque type ChunkBound = Long

  object ChunkBound:
    /** `maxChunkBound`, 1 GiB (`Driver/Progress.hs` 343-346 at b658ab88). */
    val Max: Long = 1L << 30

    /** `maxBound` of `SizeInBytes`, a `Word32` (`SizeInBytes.hs` 17 at b658ab88): the largest size
      * a failure reports (`toSizeInBytes`, `Driver/Progress.hs` 352-354 at b658ab88).
      */
    private val Reported: Long = 0xffffffffL

    def from(bytes: Long): Either[InvalidChunkBound, ChunkBound] =
      Either.cond(0 < bytes && bytes < Max, bytes, InvalidChunkBound(bytes))

    extension (bound: ChunkBound)
      def bytes: Long = bound

      /** A chunk of `size` bytes, if it fits one read, checked before the scope hears of it; a
        * chunk that does not is reported with its size capped at `maxBound` of `SizeInBytes`
        * (`recvChunk`, `Driver/Progress.hs` 261-263 at b658ab88).
        */
      def admit(size: Long): Either[NetworkError.RuntimeViolation, Long] =
        Either.cond(
          size <= bound,
          size,
          NetworkError.RuntimeViolation.ProgressInputLimit(size.min(Reported), bound)
        )

  /** A chunk bound that is zero, negative, or at least [[ChunkBound.Max]]
    * (`InvalidProgressChunkBound`, `Driver/Progress.hs` 96-97 at b658ab88).
    */
  final case class InvalidChunkBound(bytes: Long) extends DomainError

  /** The wire boundary of one reply: the bytes it consumed, without the input it left over, and the
    * read time of the chunk that held its last byte (`MessageReceipt`, `Driver/Progress.hs` 52-59
    * at b658ab88).
    */
  final case class MessageReceipt(bytes: Long, observedAt: FiniteDuration)

  /** Whether the reply left input over for the next one: the `Bool` of `receiveComplete`. */
  enum Trailing:
    case Empty
    case Buffered

  /** Why a receive ended without a reply: the `SomeException` given to `receiveFailed`. */
  enum ReceiveFailure:
    /** The receive raised this error: the peer's input, the connection's end or a bound. */
    case Raised(error: NetworkError)

    /** A callback or the code under the receive threw. */
    case Defect(cause: Throwable)

    /** The fiber that received was cancelled. */
    case Cancelled

  /** The callbacks of one reply, acquired at its start and kept to its end (`ReceiveScope`,
    * `Driver/Progress.hs` 61-81 at b658ab88). Each runs in the receiving fiber, must be bounded and
    * must not wait for storage.
    *
    * @param awaiting
    *   the decoder used up its input and the channel is about to wait for more
    * @param receivedChunk
    *   a chunk within the bound arrived; it runs before the chunk's time is taken and before the
    *   decoder sees it
    * @param complete
    *   the reply was decoded: its receipt, and whether it left input for the next
    * @param failed
    *   the receive failed or was cancelled; it runs once
    */
  final case class ReceiveScope[F[_]](
      awaiting: F[Unit],
      receivedChunk: F[Unit],
      complete: (MessageReceipt, Trailing) => F[Unit],
      failed: ReceiveFailure => F[Unit]
  )

  /** A chunk's size and its read time (`ChunkObservation`, `Driver/Progress.hs` 42-50 at b658ab88).
    */
  final case class ChunkObservation(bytes: Long, at: FiniteDuration)

  /** What the observer knows of the input given to the decoder of the receive in progress: its
    * bytes, the previous reply's trailing input first, and the last chunk; between receives, the
    * input the last reply left over, with the read time of the chunk it came from (`ObserverState`,
    * `Driver/Progress.hs` 102-119 at b658ab88, whose scope is a parameter here).
    */
  final case class ObserverState(received: Long, last: Option[ChunkObservation]):
    /** A chunk of `bytes` the bound admitted, read at `at`, added to the input (`recvChunk`,
      * `Driver/Progress.hs` 264-270 at b658ab88).
      */
    def chunk(bytes: Long, at: FiniteDuration): ObserverState =
      ObserverState(received + bytes, Some(ChunkObservation(bytes, at)))

    /** The reply is decoded and left `trailing` bytes: its receipt, and the state for the next
      * reply, which keeps the trailing input with its chunk's read time (`recvComplete`,
      * `Driver/Progress.hs` 280-313 at b658ab88). A reply that does not end in the last chunk is
      * refused.
      */
    def complete(trailing: Long): Either[
      NetworkError.RuntimeViolation,
      (MessageReceipt, Trailing, ObserverState)
    ] =
      last match
        case Some(chunk) if 0 <= trailing && trailing < chunk.bytes =>
          val left = if trailing > 0 then Trailing.Buffered else Trailing.Empty
          val next = left match
            case Trailing.Buffered => Some(chunk.copy(bytes = trailing))
            case Trailing.Empty    => None
          Right(
            (MessageReceipt(received - trailing, chunk.at), left, ObserverState(trailing, next))
          )
        case _ => Left(NetworkError.RuntimeViolation.InvalidProgressTrailing)

  object ObserverState:
    val empty: ObserverState = ObserverState(0L, None)

  /** The observer of one run of a mini-protocol's receives: its chunk bound and what it knows of
    * the input between replies. Make one for each run, as the reference builds one driver for each
    * (`progressDriverWithLimits`, `Driver/Progress.hs` 121-128 and 184-188 at b658ab88).
    */
  final class Observer[F[_]] private (val bound: ChunkBound, state: Ref[F, ObserverState]):
    private[network] def get: F[ObserverState] = state.get
    private[network] def set(next: ObserverState): F[Unit] = state.set(next)
    private[network] def update(f: ObserverState => ObserverState): F[Unit] = state.update(f)

  object Observer:
    def apply[F[_]: Concurrent](bound: ChunkBound): F[Observer[F]] =
      Ref.of[F, ObserverState](ObserverState.empty).map(new Observer(bound, _))

  /** Run one receive under the scope `acquire` gives, with the failure handler installed before the
    * acquisition, as `recvMessageObserved` installs it before `RecvStarting` (`Driver/Limits.hs`
    * 299-316 at b658ab88). The scope is registered for the receive once acquired (`recvStarting`,
    * `Driver/Progress.hs` 236-249 at b658ab88). Any failure, a raised error, a thrown exception or
    * a cancellation, makes the observer forget the input it knew and is then told once to the
    * registered scope, if any, and surfaces unchanged (`recvFailed`, `Driver/Progress.hs` 315-330
    * at b658ab88). A failure of `acquire` reaches no scope. Nothing is masked: a cancellation
    * between the acquisition and the registration reaches no scope either, as in the reference, so
    * a provider that acquires anything must undo it itself.
    */
  private[network] def observed[F[_], A](observer: Observer[F], acquire: F[ReceiveScope[F]])(
      body: ReceiveScope[F] => Raise[F, NetworkError] ?=> F[A]
  )(using F: Concurrent[F], raise: Raise[F, NetworkError]): F[A] =
    F.ref(Option.empty[ReceiveScope[F]]).flatMap { current =>
      def failed(cause: ReceiveFailure): F[Unit] =
        observer.set(ObserverState.empty) *> current.get.flatMap(_.traverse_(_.failed(cause)))
      acquire
        .flatMap(scope =>
          current.set(Some(scope)) *>
            Handle
              .allow[NetworkError](body(scope).map(_.asRight[NetworkError]))
              .rescue(error => F.pure(error.asLeft[A]))
        )
        .onCancel(failed(ReceiveFailure.Cancelled))
        .onError { case cause => failed(ReceiveFailure.Defect(cause)) }
        .flatMap(_.fold(error => failed(ReceiveFailure.Raised(error)) *> error.raise[F, A], F.pure))
    }
