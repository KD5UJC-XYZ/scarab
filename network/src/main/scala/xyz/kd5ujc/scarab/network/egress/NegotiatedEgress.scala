// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network.egress

import cats.effect.{Async, Deferred, Resource}
import cats.syntax.all.*
import scala.concurrent.duration.FiniteDuration
import xyz.kd5ujc.scarab.network.Mux
import xyz.kd5ujc.scarab.protocol.ConnectionState.DataFlow
import xyz.kd5ujc.scarab.protocol.Mux.Direction

/** The W49 connection handler creates its scheduled bearer after the raw handshake, once its data
  * flow is known (ouroboros-network 7732e7ec, ConnectionHandler.hs:301-334). Scarab's mux spans
  * both phases. Its application writer receives the handle before the application is installed.
  */
final class NegotiatedEgress[F[_]] private (
    val scheduling: Mux.BatchPolicy[F],
    val agreed: (DataFlow, F[Boolean]) => Resource[F, Unit]
)

object NegotiatedEgress:
  sealed trait Writer[F[_]]
  final case class Unscheduled[F[_]](pollInterval: FiniteDuration) extends Writer[F]
  final case class Register[F[_]](
      pollInterval: FiniteDuration,
      grants: (DataFlow, F[Boolean]) => Resource[F, EgressGrants[F]]
  ) extends Writer[F]

  def prepare[F[_]: Async](writer: Writer[F]): F[NegotiatedEgress[F]] = writer match
    case Unscheduled(interval) =>
      Async[F].pure(new NegotiatedEgress(Mux.Unscheduled(interval), (_, _) => Resource.unit[F]))
    case register: Register[F] => scheduled(register)

  private def scheduled[F[_]: Async](register: Register[F]): F[NegotiatedEgress[F]] =
    Deferred[F, EgressGrants[F]].map { handle =>
      val grants = new EgressGrants[F]:
        def beforeWrite(
            lane: EgressLane,
            wireBytes: Int,
            bytesByProtocol: Map[Int, Int],
            waitWritable: FiniteDuration,
            previousWrite: FiniteDuration
        ): F[Unit] =
          handle.get.flatMap(
            _.beforeWrite(lane, wireBytes, bytesByProtocol, waitWritable, previousWrite)
          )
        def afterWrite(lane: EgressLane, wireBytes: Int, completed: FiniteDuration): F[Unit] =
          handle.get.flatMap(_.afterWrite(lane, wireBytes, completed))
      def lane(num: Int, role: Mux.Role) = role match
        case Mux.Role.Initiator => W49EgressPolicy.lane(num, Direction.Initiator)
        case Mux.Role.Responder => W49EgressPolicy.lane(num, Direction.Responder)
      new NegotiatedEgress(
        Mux.Scheduling(grants, lane, sliceEnabled = true, pollInterval = register.pollInterval),
        (flow, hotResponders) =>
          register.grants(flow, hotResponders).evalMap(handle.complete(_).void)
      )
    }
