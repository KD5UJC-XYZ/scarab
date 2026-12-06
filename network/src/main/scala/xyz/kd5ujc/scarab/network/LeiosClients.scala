// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import xyz.kd5ujc.scarab.protocol.ProtocolError
import cats.effect.Temporal
import cats.mtl.Raise
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.ChainSync.DecodeResult
import xyz.kd5ujc.scarab.protocol.{
  EbPoint,
  IncrementalDecoder,
  LeiosFetch,
  LeiosNotify,
  LeiosWireError
}
import scala.concurrent.duration.*

/** A decoded server message with the exact bytes it arrived as. */
final case class Observed[+A](message: A, raw: Bytes)

private object LeiosDecode:
  /** A Leios decoder as the multiplexer takes it. The Leios decoders keep no progress on a message
    * that has not all arrived, so each longer prefix is read from its start: these clients serve
    * the hand-run probe of the Leios testnet only (`LeiosProbe`), never the node.
    */
  def restarting[A](decode: Bytes => DecodeResult[A]): IncrementalDecoder[A] =
    new IncrementalDecoder[A]:
      type Cursor = Unit
      def initial: Cursor = ()
      def resume(cursor: Cursor, input: Bytes): (Cursor, DecodeResult[A]) = ((), decode(input))

  def result[A](
      decoded: Either[LeiosWireError, (A, Int)],
      bytes: Bytes
  ): DecodeResult[Observed[A]] =
    decoded match
      case Right((message, consumed)) =>
        DecodeResult.Decoded(Observed(message, bytes.take(consumed).compact), consumed)
      case Left(LeiosWireError.Incomplete) => DecodeResult.NeedMore
      case Left(error)                     => DecodeResult.Failed(ProtocolError.Leios(error))

/** LeiosNotify client (mini-protocol 18): pull one notification at a time. Single fiber. */
trait LeiosNotifyClient[F[_]]:
  /** Send `MsgLeiosNotificationRequestNext` and wait for the server's reply. */
  def requestNext: F[Observed[LeiosNotify.Message]]

  /** Leave from Idle: send `MsgQuit` and wait for `MsgDone`. */
  def quit: F[Unit]

object LeiosNotifyClient:
  /** `timeLimitsLeiosNotify` of ouroboros-consensus `2416493b`
    * (`LeiosDemoOnlyTestNotify.hs:249-255`): Busy waits forever, Quit uses `longWait` (60 seconds).
    */
  final case class Settings(
      busyTimeout: ProtocolDeadline = ProtocolDeadline.Unbounded,
      quitTimeout: FiniteDuration = 60.seconds
  )

  /** `reader` reads an announced header as the build does ([[LeiosNotify.AnnouncementReader]]). */
  def apply[F[_]: Temporal](channel: MuxChannel[F], settings: Settings = Settings())(using
      Raise[F, NetworkError],
      LeiosNotify.AnnouncementReader
  ): LeiosNotifyClient[F] =
    val id = Protocols.LeiosNotify
    def illegal[A](detail: NetworkError.Violation): F[A] =
      NetworkError.IllegalTransition(id, detail).raise[F, A]
    def send(m: LeiosNotify.Message): F[Unit] =
      LeiosNotify.encode(m).fold(e => illegal(ProtocolError.Leios(e)), channel.send)
    def receive(state: LeiosNotify.State): F[Observed[LeiosNotify.Message]] =
      // `byteLimitsLeiosNotify`: the limit of the state received in, Busy or Quit
      channel.recv(LeiosNotify.byteLimit(state).getOrElse(LeiosNotify.SmallByteLimit))(
        LeiosDecode.restarting(bytes =>
          LeiosDecode.result(LeiosNotify.decodePrefix(state, bytes), bytes)
        )
      )
    new LeiosNotifyClient[F]:
      def requestNext: F[Observed[LeiosNotify.Message]] =
        send(LeiosNotify.Message.RequestNext) *>
          Timed.within(settings.busyTimeout, id, "Busy")(receive(LeiosNotify.State.Busy))
      def quit: F[Unit] =
        send(LeiosNotify.Message.Quit) *>
          Timed.within(settings.quitTimeout, id, "Quit")(receive(LeiosNotify.State.Quit)).void

/** LeiosFetch client (mini-protocol 19). Single fiber. */
trait LeiosFetchClient[F[_]]:
  def block(point: EbPoint): F[Observed[LeiosFetch.Message]]
  def done: F[Unit]

object LeiosFetchClient:
  final case class Settings(timeout: FiniteDuration = 60.seconds)

  def apply[F[_]: Temporal](channel: MuxChannel[F], settings: Settings = Settings())(using
      Raise[F, NetworkError]
  ): LeiosFetchClient[F] =
    val id = Protocols.LeiosFetch
    def illegal[A](detail: NetworkError.Violation): F[A] =
      NetworkError.IllegalTransition(id, detail).raise[F, A]
    def send(m: LeiosFetch.Message): F[Unit] =
      LeiosFetch.encode(m).fold(e => illegal(ProtocolError.Leios(e)), channel.send)
    new LeiosFetchClient[F]:
      def block(point: EbPoint): F[Observed[LeiosFetch.Message]] =
        send(LeiosFetch.Message.BlockRequest(point)) *>
          Timed.within(settings.timeout, id, "Block")(
            channel.recv(LeiosFetch.BlockByteLimit)(
              LeiosDecode.restarting(bytes =>
                LeiosDecode.result(LeiosFetch.decodePrefix(LeiosFetch.State.Block, bytes), bytes)
              )
            )
          )
      def done: F[Unit] = send(LeiosFetch.Message.Done)
