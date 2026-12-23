// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import cats.effect.{Async, Concurrent, Resource}
import cats.syntax.all.*
import fs2.Stream
import fs2.concurrent.{Signal, SignallingRef}
import xyz.kd5ujc.scarab.network.selection.FetchGsv
import scala.concurrent.duration.FiniteDuration

/** The latest successful KeepAlive exchange of a connection: its raw round trip, from the request's
  * start to the checked response, and the monotonic time it completed (`KeepAliveRtt`,
  * ouroboros-network `ouroboros-network/lib/Ouroboros/Network/KeepAlive/Types.hs` 19-29 at
  * b658ab88). Its consumers choose freshness, headroom and smoothing.
  */
final case class KeepAliveRtt(duration: FiniteDuration, completedAt: FiniteDuration)

object KeepAliveRtt:

  /** A registration's raw-RTT cell: active, with the latest sample once there is one, or retired
    * for good when its client ended (`KeepAliveRttState`, `KeepAlive/Types.hs` 31-33 at b658ab88).
    */
  enum State:
    case Active(latest: Option[KeepAliveRtt])
    case Retired

    /** A sample published: a retired cell stays retired (`publishKeepAliveRtt`, `KeepAlive.hs`
      * 82-91 at b658ab88).
      */
    def publish(rtt: KeepAliveRtt): State = this match
      case Active(_) => Active(Some(rtt))
      case Retired   => Retired

    /** What a reader sees: the sample while active, nothing once retired (`readKeepAliveRtt`,
      * `KeepAlive/Registry.hs` 44-53 at b658ab88).
      */
    def sample: Option[KeepAliveRtt] = this match
      case Active(latest) => latest
      case Retired        => None

  /** The connection's KeepAlive measurements: the smoothed GSV, as before, and the raw-RTT cell,
    * which a sample updates together, as the reference publishes the sample in the transaction that
    * updates the GSV (`keepAliveClientWithSample`, `KeepAlive.hs` 140-148 at b658ab88).
    */
  final case class Measurements(gsv: FetchGsv.PeerGsv, rtt: State)

  object Measurements:
    val initial: Measurements = Measurements(FetchGsv.default, State.Active(None))

  /** A read-only handle on one registration's cell: it never follows another registration, and
    * reads nothing before the first sample and after the client ended (`KeepAliveRttReader`,
    * `KeepAlive/Types.hs` 35-40 at b658ab88). The connection hands it to its consumers, where the
    * reference's look it up by connection in its registry (`lookupKeepAliveRtt`,
    * `KeepAlive/Registry.hs` 34-42 at b658ab88).
    */
  final class Reader[F[_]] private[network] (measured: Signal[F, Measurements]):
    def read(using cats.Functor[F]): F[Option[KeepAliveRtt]] = measured.get.map(_.rtt.sample)

    /** What is read now, and what is read after each change from then on, none missed at the end:
      * for a consumer that keeps the sample with state of its own, where the reference's reads the
      * cell in its own transaction.
      */
    def follow(using
        Concurrent[F]
    ): Resource[F, (Option[KeepAliveRtt], Stream[F, Option[KeepAliveRtt]])] =
      measured.getAndDiscreteUpdates.map((now, later) => (now.rtt.sample, later.map(_.rtt.sample)))

  /** One connection's KeepAlive registration: its measurements, made for the client, and retired
    * when it is released (`bracketKeepAliveClientWithRtt`, `KeepAlive/Registry.hs` 89-143 at
    * b658ab88).
    */
  final class Registration[F[_]] private (cell: SignallingRef[F, Measurements]):
    /** The smoothed GSV estimate, as the client has updated it. */
    def gsv(using cats.Functor[F]): F[FetchGsv.PeerGsv] = cell.get.map(_.gsv)

    def reader: Reader[F] = Reader(cell)

    /** A completed exchange: the GSV updated as `gsv` gives, and the raw sample published, in one
      * step.
      */
    def sampled(rtt: KeepAliveRtt, gsv: FetchGsv.PeerGsv => FetchGsv.PeerGsv): F[Unit] =
      cell.update(m => Measurements(gsv(m.gsv), m.rtt.publish(rtt)))

    /** The client ended: the cell is retired for good, and its readers read nothing (`unregister`,
      * `KeepAlive/Registry.hs` 147-151 at b658ab88).
      */
    def retire: F[Unit] = cell.update(_.copy(rtt = State.Retired))

  object Registration:
    def resource[F[_]: Async]: Resource[F, Registration[F]] =
      Resource.make(
        SignallingRef.of[F, Measurements](Measurements.initial).map(new Registration(_))
      )(
        _.retire
      )
