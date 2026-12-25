// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import cats.effect.{Async, Deferred, Ref, Resource}
import cats.data.NonEmptyVector
import cats.syntax.all.*

/** The application result handles read by PeerStateActions (ouroboros-network c45735a5,
  * PeerSelection/PeerStateActions.hs:254–420). Each activation replaces its hot handles; retiring
  * them preserves their previous result for the exit policy. A completed old run cannot overwrite a
  * later activation.
  */
final class ProtocolResults[F[_]: Async, A] private (
    state: Ref[F, ProtocolResults.State[F, A]],
    stops: Ref[F, ProtocolResults.Stops[F]]
):
  import ProtocolResults.*
  private val F = Async[F]

  /** One immutable read and the notification that changes that read. */
  def snapshot: F[Snapshot[F, A]] =
    state.get.map(s => Snapshot(s.entries, s.controls, s.changed.get))

  /** Wake readers after a peer-status or control transition, using the same wait registration. */
  def notifyChange: F[Unit] = update(identity)

  private def update(f: State[F, A] => State[F, A]): F[Unit] =
    F.uncancelable { _ =>
      Deferred[F, Unit].flatMap { changed =>
        state.modify(s => (f(s).copy(changed = changed), s.changed)).flatMap(_.complete(())).void
      }
    }

  private def install(
      protocols: Vector[(Int, Temperature)],
      controls: Map[Temperature, Control],
      replace: Option[Temperature] = None
  ): F[BigInt] =
    F.uncancelable { _ =>
      Deferred[F, Unit].flatMap { changed =>
        state
          .modify { s =>
            val generation = s.generation + 1
            val retained = s.entries.filterNot((_, entry) => replace.contains(entry.temperature))
            val entries = protocols.foldLeft(retained) { case (all, (protocol, temperature)) =>
              all.updated(protocol, Entry(temperature, generation, Result.Running))
            }
            (
              s.copy(
                entries = entries,
                controls = s.controls ++ controls,
                generation = generation,
                changed = changed
              ),
              (generation, s.changed)
            )
          }
          .flatMap((generation, previous) => previous.complete(()).as(generation))
      }
    }

  private def run(protocol: Int, generation: BigInt): Run[F, A] = new Run[F, A]:
    def complete(result: Either[NetworkError, A]): F[Unit] = update(s =>
      s.entries.get(protocol) match
        case Some(entry) if entry.generation == generation && entry.result == Result.Running =>
          s.copy(entries =
            s.entries.updated(
              protocol,
              entry.copy(result = result.fold(Result.Errored(_), Result.Returned(_)))
            )
          )
        case _ => s
    )

  /** Install a protocol handle before its application begins. */
  def start(protocol: Int, temperature: Temperature): F[Run[F, A]] =
    install(Vector(protocol -> temperature), Map(temperature -> Control.Continue))
      .map(run(protocol, _))

  /** Replace the whole hot bundle as one write, as `startProtocols` does (1164–1174). With
    * `leiosFetch` the Leios build's LeiosFetch client is one of them, and with `leiosNotify` its
    * LeiosNotify client.
    */
  def startHot(
      transactions: Boolean,
      leiosFetch: Boolean = false,
      leiosNotify: Boolean = false
  ): F[Hot[F, A]] =
    val ids = Vector(Protocols.ChainSync, Protocols.BlockFetch) ++ Option.when(transactions)(
      Protocols.TxSubmission2
    ) ++ Option.when(leiosNotify)(Protocols.LeiosNotify) ++ Option.when(leiosFetch)(
      Protocols.LeiosFetch
    )
    install(
      ids.map(_ -> Temperature.Hot),
      Map.empty,
      Some(Temperature.Hot)
    )
      .map(generation =>
        Hot(
          run(Protocols.ChainSync, generation),
          run(Protocols.BlockFetch, generation),
          Option.when(transactions)(run(Protocols.TxSubmission2, generation)),
          Option.when(leiosFetch)(run(Protocols.LeiosFetch, generation)),
          Option.when(leiosNotify)(run(Protocols.LeiosNotify, generation))
        )
      )

  /** Run `stop`, that of the activation's `client`, when the hot protocols are told to terminate,
    * before the control message says so ([[terminateHot]], [[terminateAll]]), for the life of the
    * resource. Whichever registered first, the stops run in the order of [[LeiosClient]]: one
    * registered while they are being told runs in its client's turn, and at once if that turn has
    * come. A client whose own stop must come no later than the control message's registers it here:
    * the Leios build's LeiosFetch client, whose stop and next request are one decision
    * (`nextLeiosFetchClientCommand`, `LeiosDemoLogic.hs` 716-794 of ouroboros-consensus 2416493b).
    */
  def onHotStop(client: LeiosClient, stop: F[Unit]): Resource[F, Unit] =
    Resource
      .make(
        F.uncancelable(_ =>
          stops
            .modify(s =>
              if s.phase.reached(client) then (s, (None, stop))
              else
                (
                  s.copy(
                    hooks = s.hooks.updated(client)(_.updated(s.next, stop)),
                    next = s.next + 1
                  ),
                  (Some(s.next), F.unit)
                )
            )
            .flatMap((id, now) => now.as(id))
        )
      )(id =>
        id.traverse_(key => stops.update(s => s.copy(hooks = s.hooks.updated(client)(_ - key))))
      )
      .void

  /** Tell the hot protocols to stop: each client's registered stops in its turn, once, also where
    * one fails, then the control message `told`. A call that finds them being told, or told
    * already, leaves the stops to the call that tells them.
    */
  private def stopHot(told: F[Unit]): F[Unit] =
    def advance(from: StopPhase): F[Unit] = stops
      .modify(s =>
        if s.phase != from then (s, F.unit)
        else
          val next = s.copy(phase = from.next)
          next.phase match
            case StopPhase.Telling(client) =>
              (
                next.copy(hooks = s.hooks.updated(client)(_ => Map.empty)),
                s.hooks(client).values.foldRight(advance(next.phase))(F.guarantee(_, _))
              )
            case StopPhase.Active | StopPhase.Told => (next, F.unit)
      )
      .flatten
    F.uncancelable(_ => F.guarantee(advance(StopPhase.Active), told))

  def activateHot: F[Unit] = stops.update(_.copy(phase = StopPhase.Active)) *> update(s =>
    s.copy(controls =
      s.controls ++ Map(Temperature.Hot -> Control.Continue, Temperature.Warm -> Control.Quiesce)
    )
  )

  def control(temperature: Temperature): F[Control] = state.get.map(_.controls(temperature))

  def awaitTermination(temperature: Temperature): F[Unit] = F.tailRecM(()) { _ =>
    snapshot.flatMap { current =>
      if current.controls(temperature) == Control.Terminate then F.pure(Right(()))
      else current.changed.as(Left(()))
    }
  }

  def terminateHot: F[Unit] = stopHot(
    update(s =>
      s.copy(controls =
        s.controls ++ Map(
          Temperature.Hot -> Control.Terminate,
          Temperature.Warm -> Control.Continue
        )
      )
    )
  )

  def terminateAll: F[Unit] =
    stopHot(update(s => s.copy(controls = Temperature.values.map(_ -> Control.Terminate).toMap)))

  /** Retain the bearer failure before releasing protocol resources. Already returned values and
    * inactive handles keep their results; the mux API currently exposes one terminal cause.
    */
  def abortRunning(error: NetworkError): F[Unit] = update(s =>
    s.copy(entries = s.entries.map { (id, entry) =>
      id -> (if entry.result == Result.Running then entry.copy(result = Result.Errored(error))
             else entry)
    })
  )

  /** `awaitAllResults`: running protocols block; protocols never started contribute no result.
    * Close combines Hot, Warm, Established in that order (PeerStateActions.hs:1072–1079,
    * ouroboros-network c45735a5), with protocol-number order inside each bundle (408–420).
    */
  def awaitAll(temperatures: Set[Temperature]): F[LastToFinish[A]] =
    F.tailRecM(()) { _ =>
      snapshot.flatMap { s =>
        val entries = Vector(Temperature.Hot, Temperature.Warm, Temperature.Established)
          .filter(temperatures)
          .flatMap(temperature =>
            s.entries.toVector.filter(_._2.temperature == temperature).sortBy(_._1)
          )
        if entries.exists(_._2.result == Result.Running) then s.changed.as(Left(()))
        else
          val values = entries.flatMap { (id, entry) =>
            entry.result match
              case Result.Returned(value)             => Vector(id -> Right(value))
              case Result.Errored(error)              => Vector(id -> Left(error))
              case Result.NotRunning(result)          => Vector(id -> result)
              case Result.NotStarted | Result.Running => Vector.empty
          }
          val errors = values.collect { case (id, Left(error)) => MiniProtocolFailure(id, error) }
          val result = NonEmptyVector.fromVector(errors) match
            case Some(failures) => LastToFinish.SomeErrored(failures)
            case None =>
              LastToFinish.AllSucceeded(values.collect { case (id, Right(value)) =>
                id -> value
              }.toMap)
          F.pure(Right(result))
      }
    }

  /** After a successful hot deactivation, retain outcomes without triggering first-to-finish. */
  def retireHot: F[Unit] = update(s =>
    s.copy(entries = s.entries.map { (id, entry) =>
      val result = entry.result match
        case Result.Returned(value) if entry.temperature == Temperature.Hot =>
          Result.NotRunning(Right(value))
        case Result.Errored(error) if entry.temperature == Temperature.Hot =>
          Result.NotRunning(Left(error))
        case other => other
      id -> entry.copy(result = result)
    })
  )

object ProtocolResults:
  /** Bundle order is the left-biased STM order of `peerMonitoringLoop`. */
  enum Temperature:
    case Established, Warm, Hot

  enum Control:
    case Continue, Quiesce, Terminate

  enum Result[+A]:
    case NotStarted
    case Running
    case Returned(value: A)
    case Errored(error: NetworkError)
    case NotRunning(value: Either[NetworkError, A])

  final case class Entry[+A](temperature: Temperature, generation: BigInt, result: Result[A])

  final case class MiniProtocolFailure(protocol: Int, error: NetworkError)

  enum LastToFinish[+A]:
    case AllSucceeded(values: Map[Int, A])
    case SomeErrored(failures: NonEmptyVector[MiniProtocolFailure])

  trait Run[F[_], A]:
    def complete(result: Either[NetworkError, A]): F[Unit]

  final case class Hot[F[_], A](
      chainSync: Run[F, A],
      blockFetch: Run[F, A],
      transactions: Option[Run[F, A]],
      leiosFetch: Option[Run[F, A]] = None,
      leiosNotify: Option[Run[F, A]] = None
  )

  final case class Snapshot[F[_], A](
      entries: Map[Int, Entry[A]],
      controls: Map[Temperature, Control],
      changed: F[Unit]
  ):
    /** Match the placement of `retry` in awaitFirstResult (366–379): choose the first readable
      * handle in protocol-number order, then retry the entire temperature if that handle is
      * NotRunning or NotStarted. In particular it must not skip an inactive lower-number handle to
      * observe a higher-number completion in that temperature.
      */
    def first: Option[(Int, Temperature, Either[NetworkError, A])] =
      Temperature.values.toVector.flatMap { temperature =>
        entries.toVector
          .filter(_._2.temperature == temperature)
          .sortBy(_._1)
          .find(_._2.result != Result.Running)
          .flatMap {
            case (id, Entry(_, _, Result.Returned(value))) => Some((id, temperature, Right(value)))
            case (id, Entry(_, _, Result.Errored(error)))  => Some((id, temperature, Left(error)))
            case _                                         => None
          }
      }.headOption

  /** Whether the hot protocols were told to terminate since the last activation: not yet, being
    * told, with the client whose turn it is, or told.
    */
  private enum StopPhase derives CanEqual:
    case Active
    case Telling(client: LeiosClient)
    case Told

    def next: StopPhase = this match
      case Active                      => Telling(LeiosClient.Fetch)
      case Telling(LeiosClient.Fetch)  => Telling(LeiosClient.Notify)
      case Telling(LeiosClient.Notify) => Told
      case Told                        => Told

    /** Whether the turn of `client` has come. */
    def reached(client: LeiosClient): Boolean = this match
      case Active      => false
      case Telling(at) => client.ordinal <= at.ordinal
      case Told        => true

  /** The stops registered for the hot protocols ([[ProtocolResults.onHotStop]]) and not run. */
  private final case class Stops[F[_]](
      phase: StopPhase,
      hooks: LeiosClients[Map[Long, F[Unit]]],
      next: Long
  )

  private object Stops:
    val none: LeiosClients[Map[Long, Nothing]] = LeiosClients(Map.empty, Map.empty)

  private final case class State[F[_], A](
      entries: Map[Int, Entry[A]],
      controls: Map[Temperature, Control],
      generation: BigInt,
      changed: Deferred[F, Unit]
  )

  def create[F[_]: Async, A]: F[ProtocolResults[F, A]] =
    Deferred[F, Unit].flatMap(changed =>
      Ref
        .of[F, State[F, A]](
          State(
            Vector(Protocols.ChainSync, Protocols.BlockFetch)
              .map(_ -> Entry[A](Temperature.Hot, 0, Result.NotStarted))
              .toMap,
            Map(
              Temperature.Hot -> Control.Terminate,
              Temperature.Warm -> Control.Continue,
              Temperature.Established -> Control.Continue
            ),
            BigInt(0),
            changed
          )
        )
        .flatMap(state =>
          Ref
            .of[F, Stops[F]](Stops(StopPhase.Told, Stops.none, 0L))
            .map(new ProtocolResults(state, _))
        )
    )
