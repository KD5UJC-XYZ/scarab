// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import cats.Functor
import cats.effect.{Concurrent, MonadCancelThrow, Ref}
import cats.effect.syntax.all.*
import cats.mtl.Handle
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.DomainError
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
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

  /** The most bytes one reply may have: a `Word` in the reference (`sizeLimitForState`,
    * ouroboros-network `Driver/Limits.hs:378` at b658ab88), so never negative. One above the
    * largest receive buffer is that buffer ([[ReceiveBuffer.MaxArray]]).
    */
  opaque type MessageLimit = Int

  object MessageLimit:
    def from(bytes: Long): Either[InvalidMessageLimit, MessageLimit] =
      Either.cond(0 <= bytes, bytes.min(ReceiveBuffer.MaxArray).toInt, InvalidMessageLimit(bytes))

    /** The limit of an unsigned size, as the reference's `Word` is. */
    def of(bytes: Word64): MessageLimit =
      bytes.toBigInt.min(BigInt(ReceiveBuffer.MaxArray)).toInt

    extension (limit: MessageLimit) def bytes: Int = limit

  /** A limit on a reply's bytes that is negative. */
  final case class InvalidMessageLimit(bytes: Long) extends DomainError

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
    * `Driver/Progress.hs` 102-119 at b658ab88, whose `currentReceive` is kept beside it in the
    * [[Observer]]'s cell).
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

  /** The observer of one run of a mini-protocol's receives: its chunk bound, what it knows of the
    * input between replies, and the scope of the receive in progress, in one cell, as the
    * reference's driver keeps them in one variable (`progressDriverWithLimits` and `ObserverState`
    * 's `currentReceive`, `Driver/Progress.hs` 102-128 and 184-188 at b658ab88). Make one for each
    * run, as the reference builds one driver for each.
    */
  final class Observer[F[_]: Functor] private (
      val bound: ChunkBound,
      cell: Ref[F, Observer.Cell[F]]
  ):
    private[network] def get: F[ObserverState] = cell.get.map(_.state)
    private[network] def update(f: ObserverState => ObserverState): F[Unit] =
      cell.update(c => c.copy(state = f(c.state)))

    /** The acquired scope is the receive's (`recvStarting`, `Driver/Progress.hs` 245-249 at
      * b658ab88).
      */
    private[network] def register(scope: ReceiveScope[F]): F[Unit] =
      cell.update(_.copy(current = Some(scope)))

    /** The completed reply's trailing input kept and its receive ended, in one step
      * (`recvComplete`, `Driver/Progress.hs` 305-310 at b658ab88).
      */
    private[network] def commit(next: ObserverState): F[Unit] = cell.set(Observer.Cell(next, None))

    /** The receive failed: the input forgotten and the receive ended in one step, giving the scope
      * still registered, if any (`recvFailed`, `Driver/Progress.hs` 319-328 at b658ab88).
      */
    private[network] def fail: F[Option[ReceiveScope[F]]] =
      cell.modify(c => (Observer.Cell(ObserverState.empty, None), c.current))

  object Observer:
    /** The input known and the receive in progress (`ObserverState`, `Driver/Progress.hs` 107-119
      * at b658ab88).
      */
    private[network] final case class Cell[F[_]](
        state: ObserverState,
        current: Option[ReceiveScope[F]]
    )

    def apply[F[_]: Concurrent](bound: ChunkBound): F[Observer[F]] =
      Ref.of[F, Cell[F]](Cell(ObserverState.empty, None)).map(new Observer(bound, _))

  /** Run one receive under the scope `acquire` gives, with the failure handler installed before the
    * acquisition, as `recvMessageObserved` installs it before `RecvStarting` (`Driver/Limits.hs`
    * 306-316 at b658ab88). The scope is registered once acquired, and only then is the receive
    * built and run (`recvStarting`, `Driver/Progress.hs` 245-249 at b658ab88). A failure, a raised
    * error, a thrown exception or a cancellation, ends the receive in one step, the observer
    * forgetting its input and giving the scope still registered, which is told once; the failure
    * then surfaces unchanged (`recvFailed`, `Driver/Progress.hs` 319-330 at b658ab88). An error
    * raised through the caller's capability, by the receive or by a callback of the scope, reaches
    * the scope as that error. A failure of `acquire`, or a cancellation before the registration,
    * reaches no scope, and a completed receive has none: its completion ended it
    * ([[Observer.commit]]). Nothing is masked.
    */
  private[network] def observed[F[_], A](observer: Observer[F], acquire: F[ReceiveScope[F]])(
      body: ReceiveScope[F] => F[A]
  )(using F: MonadCancelThrow[F], handle: Handle[F, NetworkError]): F[A] =
    def failed(cause: ReceiveFailure): F[Unit] =
      observer.fail.flatMap(_.traverse_(_.failed(cause)))
    handle
      .handleWith(acquire.flatMap(scope => observer.register(scope).flatMap(_ => body(scope))))(
        error => failed(ReceiveFailure.Raised(error)) *> handle.raise[NetworkError, A](error)
      )
      .onCancel(failed(ReceiveFailure.Cancelled))
      .onError { case cause => failed(ReceiveFailure.Defect(cause)) }
