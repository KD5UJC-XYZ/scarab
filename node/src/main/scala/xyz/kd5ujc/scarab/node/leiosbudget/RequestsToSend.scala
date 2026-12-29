// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosbudget

import cats.data.NonEmptyVector
import cats.effect.{Async, Deferred, Ref}
import cats.syntax.all.*
import xyz.kd5ujc.scarab.consensus.leios.fetch.FetchRequest

import RequestsToSend.{State, Taken}

/** The requests the decision assigned one peer that its LeiosFetch client has not sent yet, and the
  * client's stop: `lfpRequestsToSend` (ouroboros-consensus ea09ca5b
  * `MiniProtocol/LeiosFetch/Kernel.hs:194-196`) and the `Terminate` of the control message, which
  * the client reads in one transaction, the stop first (`next`,
  * `MiniProtocol/LeiosFetch/Client.hs:91-92` there). One cell holds both, so that the stop and the
  * next request are one decision: once stopped, the client is given the stop, whatever was queued
  * before or after it.
  */
final class RequestsToSend[F[_]] private (cell: Ref[F, State[F]])(using F: Async[F]):
  /** The decision's new requests, after those queued already. After the stop they are never sent.
    */
  def offer(requests: NonEmptyVector[FetchRequest]): F[Unit] =
    F.uncancelable(_ =>
      Deferred[F, Unit].flatMap(fresh =>
        cell.flatModify {
          case State.Open(queued, changed) =>
            (State.Open(queued ++ requests.toVector, fresh), changed.complete(()).void)
          case stopped @ State.Stopped() => (stopped, F.unit)
        }
      )
    )

  /** The control message's `Terminate`: the client's next instruction is the stop. */
  def terminate: F[Unit] =
    F.uncancelable(_ =>
      cell.flatModify {
        case State.Open(_, changed)    => (State.Stopped(), changed.complete(()).void)
        case stopped @ State.Stopped() => (stopped, F.unit)
      }
    )

  /** The stop, else the oldest request, waiting for one. A cancelled wait takes nothing. */
  def take: F[Taken] =
    F.uncancelable(poll =>
      F.untilDefinedM(attempt.flatMap {
        case Right(taken)  => F.pure(Some(taken))
        case Left(changed) => poll(changed).as(None)
      })
    )

  /** The stop, else the oldest request, taken in the same step; else the wait for a change. */
  private def attempt: F[Either[F[Unit], Taken]] =
    cell.modify {
      case stopped @ State.Stopped() => (stopped, Right(Taken.Stop))
      case open @ State.Open(queued, changed) =>
        queued.headOption.fold((open, Left(changed.get)))(request =>
          (State.Open(queued.drop(1), changed), Right(Taken.Request(request)))
        )
    }

object RequestsToSend:
  /** What the client is given next: the stop, or the oldest request queued. */
  enum Taken derives CanEqual:
    case Stop
    case Request(request: FetchRequest)

  /** The requests queued and the signal of their next change, until the stop. */
  private enum State[F[_]]:
    case Open(queued: Vector[FetchRequest], changed: Deferred[F, Unit])
    case Stopped()

  /** No request, not stopped. */
  def create[F[_]: Async]: F[RequestsToSend[F]] =
    Deferred[F, Unit].flatMap(changed =>
      Ref.of[F, State[F]](State.Open(Vector.empty, changed)).map(new RequestsToSend(_))
    )
