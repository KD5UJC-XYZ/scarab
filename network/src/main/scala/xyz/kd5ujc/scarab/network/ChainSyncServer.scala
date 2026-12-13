// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import cats.effect.Temporal
import cats.mtl.Raise
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import xyz.kd5ujc.scarab.protocol.ChainSync
import xyz.kd5ujc.scarab.protocol.ChainSync.{Point, Tip}

/** Strict Cardano ChainSync server facade over the generic typed runtime. */
object ChainSyncServer:
  enum Update[+P]:
    /** The block at `point`, as `payload`. */
    case RollForward(point: Point, payload: P, tip: Tip)
    case RollBackward(point: Point, tip: Tip)

    /** The block after `after` is not kept: the connection ends with [[NetworkError.NotKept]]. */
    case NotKept(after: Point)

  trait Source[F[_], P]:
    def intersect(points: Vector[Point]): F[Either[Tip, (Point, Tip)]]
    def poll: F[Option[Update[P]]]
    def await: F[Update[P]]

  final case class Settings(
      limits: ChainSync.Limits = ChainSync.Limits(),
      idle: ProtocolDeadline = ChainSyncRuntime.DefaultIdle,
      protocol: Int = Protocols.ChainSync
  )

  val NodeToClient: Settings =
    Settings(
      ChainSync.Limits.NodeToClient,
      idle = ProtocolDeadline.Unbounded,
      protocol = Protocols.LocalChainSync
    )

  def run[F[_]: Temporal, P](
      channel: MuxChannel[F],
      codec: ChainSync.PayloadCodec[P],
      source: Source[F, P],
      settings: Settings = Settings(),
      trace: Option[DiffusionEvent => F[Unit]] = None
  )(using Raise[F, NetworkError]): F[Unit] =
    def instruction(update: Update[P]): F[ChainSyncRuntime.Update[Point, Tip, P]] = update match
      case Update.RollForward(_, payload, tip) =>
        Temporal[F].pure(ChainSyncRuntime.Update.RollForward(payload, tip))
      case Update.RollBackward(point, tip) =>
        Temporal[F].pure(ChainSyncRuntime.Update.RollBackward(point, tip))
      case Update.NotKept(after) =>
        NetworkError
          .NotKept(settings.protocol, after)
          .raise[F, ChainSyncRuntime.Update[Point, Tip, P]]

    // before the update is sent, as the reference traces its rising edge (`Server.hs` 120-155)
    def traced(blocking: Boolean)(update: Update[P]): F[Unit] = trace.traverse_(emit =>
      update match
        case Update.RollForward(point, _, tip) =>
          emit(DiffusionEvent.ServerUpdate(tip, ServedChange.AddBlock(point), blocking))
        case Update.RollBackward(point, tip) =>
          emit(DiffusionEvent.ServerUpdate(tip, ServedChange.RollBack(point), blocking))
        case Update.NotKept(_) => Temporal[F].unit
    )

    val genericSource = new ChainSyncRuntime.Source[F, Point, Tip, P]:
      def intersect(points: Vector[Point]) = source.intersect(points)
      def poll = source.poll.flatTap(_.traverse_(traced(false))).flatMap(_.traverse(instruction))
      def await = source.await.flatTap(traced(true)).flatMap(instruction)

    ChainSyncRuntime.run(
      channel,
      ChainSync.enginePointCodec,
      ChainSync.engineTipCodec,
      ChainSync.enginePayloadCodec(codec),
      genericSource,
      ChainSyncRuntime.ServerSettings(
        settings.limits,
        settings.idle,
        settings.protocol
      )
    )
