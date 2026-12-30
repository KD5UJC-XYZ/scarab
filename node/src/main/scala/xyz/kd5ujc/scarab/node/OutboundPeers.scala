// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{Async, Deferred, Fiber, Outcome, Ref, Resource}
import cats.effect.std.{Mutex, Supervisor}
import cats.effect.syntax.all.*
import cats.mtl.{Handle, Raise, Stateful}
import cats.syntax.all.*
import com.comcast.ip4s.{IpAddress, SocketAddress}
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.consensus.ChainSelection
import xyz.kd5ujc.scarab.ledger.{GenesisInternalProblem, NodeError, PeerError, ValidationError}
import xyz.kd5ujc.scarab.network.*
import xyz.kd5ujc.scarab.network.selection.*
import xyz.kd5ujc.scarab.protocol.NtNHeader
import xyz.kd5ujc.scarab.protocol.ConnectionState.Provenance

/** How a peer's address becomes a bearer: the TCP connection in the node, an in-memory pair in the
  * tests of the governor with many peers.
  */
trait Transport[F[_], A]:
  /** The address the connection manager knows the peer by. */
  def resolve(peer: A): F[Either[PeerError, SocketAddress[IpAddress]]]

  /** Open the bearer to a resolved peer, for a connection in diffusion `mode` (which decides
    * whether the TCP socket is bound to the node's listening address).
    */
  def bearer(peer: A, remote: SocketAddress[IpAddress], mode: DiffusionMode)(using
      Raise[F, NetworkError]
  ): Resource[F, Bearer[F]]

/** The connections the governor opens, as the temperatures it moves peers between (the reference's
  * `withPeerStateActions`, `PeerSelection/PeerStateActions.hs` 590-):
  *
  *   - `establish` opens a connection through the connection manager, negotiates the handshake and
  *     runs KeepAlive: the peer is warm.
  *   - `activate` starts ChainSync, BlockFetch and TxSubmission2 and the [[Follower]] session over
  *     them: the peer is hot. The session owns its claims on the [[BlockPool]], so releasing the
  *     session releases whatever it still held (issue 130).
  *   - `deactivate` brings the session to rest between two batches, ends the hot protocols on the
  *     wire and leaves the connection warm; when that does not work within the deactivation
  *     timeout, or the session failed, the connection is closed.
  *   - `close` requests protocol termination and releases the connection; the governor job waits
  *     for the retained handle to become Cold.
  *
  * What the world does without being asked (a session fails, the bearer closes) is reported to the
  * governor as [[Event.Observed]] through `report`, once as the connection starts to go (`released =
  * false`) and once the manager has released it (`released = true`).
  *
  * Each connection is the resource of a fiber of its own and each hot session the resource of a
  * second one, both under the outer `supervisor`. Its retained result/control handles and status
  * are observed by a separate monitor under `monitors`, which survives both resources and ends
  * before `supervisor` ends the connections ([[OutboundPeers.create]]).
  */
final class OutboundPeers[F[_]: Async, A] private (
    node: Handle[F, NodeError],
    transport: Transport[F, A],
    manager: ConnectionManager[F],
    config: OutboundPeers.Config,
    hot: OutboundPeers.Hot[F],
    supervisor: Supervisor[F],
    monitors: Supervisor[F],
    report: Event[A] => F[Unit],
    metrics: Stateful[F, PeerMetrics[A]],
    table: Ref[F, Map[A, OutboundPeers.Link[F]]],
    connected: Option[(A, SocketAddress[IpAddress]) => F[Unit]],
    sourceCounter: Ref[F, BigInt],
    liveSources: Ref[F, Map[BigInt, PeerError => F[Unit]]],
    sourceLock: Mutex[F],
    handles: Ref[F, Map[A, PeerStateActions.Connection[F]]],
    connectionCounter: Ref[F, BigInt],
    beforeObservation: Option[F[Unit]],
    reports: Ref[F, Map[A, OutboundPeers.SessionReport]],
    childSupervisor: Resource[F, Supervisor[F]]
) extends PeerStateActions[F, A],
      PeerStateActions.Connections[F, A]:
  import OutboundPeers.*
  import Peer.networkAsPeer
  private val F = Async[F]

  // ------------------------------------------------------------------ warm

  /** The dial of an ordinary peer, counted by the outbound limit, in no roots generation. */
  def establish(
      peer: A,
      mode: DiffusionMode,
      provenance: Provenance
  ): F[Either[EstablishmentError, PeerStateActions.Connection[F]]] =
    establishAt(peer, mode, provenance, F.pure(OutboundLimit.Dial.Counted), BigInt(0))

  override def establishAt(
      peer: A,
      mode: DiffusionMode,
      provenance: Provenance,
      kind: F[OutboundLimit.Dial],
      generation: BigInt
  ): F[Either[EstablishmentError, PeerStateActions.Connection[F]]] =
    transport
      .resolve(peer)
      .flatMap {
        case Left(error)   => F.pure(Left(EstablishmentError.Failed(error)))
        case Right(remote) =>
          // Transfer ownership only when the ready wait succeeds. Cancellation during acquisition
          // releases that exact fiber; cancellation after return does not own the connection.
          F.uncancelable { poll =>
            for
              ready <- Deferred[F, Either[EstablishmentError, PeerStateActions.Connection[F]]]
              acquiring <- supervisor.supervise(
                connection(peer, remote, mode, provenance, kind, generation, ready)
              )
              waited <- poll(F.race(ready.get, acquiring.join)).onCancel(acquiring.cancel)
              result <- waited match
                case Left(outcome) => F.pure(outcome)
                case Right(outcome) =>
                  ready.tryGet.map {
                    case Some(already) => already
                    case None =>
                      outcome match
                        case Outcome.Errored(cause) => Left(EstablishmentError.Defect(cause))
                        case Outcome.Canceled() | Outcome.Succeeded(_) =>
                          Left(
                            EstablishmentError.Failed(
                              PeerError.Unavailable(
                                PeerError.Unavailability.Network(
                                  NetworkError.BearerClosed(NetworkError.Closure.Aborted)
                                )
                              )
                            )
                          )
                  }
            yield result
          }
      }
      // an exception of our own while connecting ends that attempt, not the node; the governor
      // counts nothing against the peer for it ([[PeerGovernor]], issue 567)
      .handleErrorWith(cause => F.pure(Left(EstablishmentError.Defect(cause))))

  /** The outbound use of a connection to `peer` (`acquireOutboundConnection`, `Core.hs` 1250-1755):
    * the peer's duplex connection reused, or one dialled by a fiber of its own under the outer
    * supervisor, which owns its transport as the reference's connection thread does and keeps it
    * while the peer still uses it after we let go. Its release ends only our use: after a clean
    * close the manager decides about the connection ([[Connection.releaseOutbound]]); otherwise the
    * shared mux is stopped, as the reference stops it on a protocol failure or a close timeout
    * (`PeerStateActions.hs` 1079-1104).
    */
  private def outboundUse(
      peer: A,
      remote: SocketAddress[IpAddress],
      mode: DiffusionMode,
      provenance: Provenance,
      kind: F[OutboundLimit.Dial],
      demoted: Ref[F, Boolean]
  )(using Raise[F, PeerError]): Resource[F, (Connection[F], Negotiated[F])] =
    Resource.makeFull[F, (Connection[F], Negotiated[F])] { poll =>
      Deferred[F, Either[Fault, (Connection[F], Negotiated[F])]].flatMap { ready =>
        supervisor
          .supervise(dial(peer, remote, mode, provenance, kind, ready))
          // waiting for the dial, we own it: a cancelled establishment leaves no connection
          .flatMap(thread =>
            // a use handed over just before the cancellation is given back: the outbound side
            // releases it, as its owner would (a dialled one ends with its thread)
            poll(F.race(ready.get, thread.join))
              .onCancel(
                thread.cancel *> ready.tryGet.flatMap(
                  _.traverse_(_.traverse_((connection, _) => connection.releaseOutbound.void))
                )
              )
              .flatMap {
                case Left(outcome) => F.pure(outcome)
                case Right(outcome) =>
                  ready.tryGet.map {
                    case Some(already) => already
                    case None =>
                      outcome match
                        case Outcome.Errored(cause) => Left(Fault.Defect(cause))
                        case Outcome.Canceled() | Outcome.Succeeded(_) =>
                          Left(
                            Fault.Failed(
                              PeerError.Unavailable(
                                PeerError.Unavailability.Network(
                                  NetworkError.BearerClosed(NetworkError.Closure.Aborted)
                                )
                              )
                            )
                          )
                  }
              }
          )
          .flatMap(Fault.land(_))
      }
    } { (connection, handle) =>
      // the stopped connection is closed by its owner before our use of it counts as released
      demoted.get.flatMap(clean =>
        (handle.mux.abort(NetworkError.BearerClosed(NetworkError.Closure.Aborted)) *>
          connection.closed).unlessA(clean)
      )
    }

  /** The connection thread of an outbound acquisition: the reused connection is handed over at
    * once; a reservation is connected (`Connected` as soon as the transport is up, before the
    * handshake, `Core.hs` 1540-1547), negotiated and held until its mux closes or the manager ends
    * it. It runs in an error scope of its own and hands its fault to the waiting establishment.
    */
  private def dial(
      peer: A,
      remote: SocketAddress[IpAddress],
      mode: DiffusionMode,
      provenance: Provenance,
      kind: F[OutboundLimit.Dial],
      ready: Deferred[F, Either[Fault, (Connection[F], Negotiated[F])]]
  ): F[Unit] =
    Fault
      .fiber {
        given Raise[F, ConnectionError] =
          Peer.contramapped[F, PeerError, ConnectionError](summon)(e =>
            PeerError.Unavailable(PeerError.Unavailability.Connection(e))
          )
        manager.acquire(remote, provenance, kind).use {
          case Acquired.Reused(connection, handle) =>
            ready.complete(Right((connection, handle))).void
          case Acquired.Reserved(connection) =>
            // a defect of the transport's own release stops the node, as on any connection
            ConnectionResources
              .retainReleaseDefects(transport.bearer(peer, remote, mode))(hot.fatal)
              .use { bearer =>
                bearer.connectionId
                  .fold(F.pure(Option.empty[ConnectionId.Endpoint]))(_.map(_.toOption.map(_.local)))
                  .flatMap(connection.connected) *> {
                  val serve = mode match
                    case DiffusionMode.InitiatorOnly         => None
                    case DiffusionMode.InitiatorAndResponder => hot.serve
                  // a duplex connection this side announces is registered with the inbound
                  // governor once negotiated, before the outbound side uses it (`Core.hs`
                  // 1594-1630 at c45735a5)
                  NodeToNode
                    .negotiate[F, NtNHeader](
                      bearer,
                      hot.magic,
                      connection,
                      hot.network,
                      serve,
                      hot.server,
                      announced =
                        handle => hot.inboundGovernor.traverse_(_(remote, handle.peerSharing)),
                      egress = hot.egress.map(_(connection)),
                      counters = hot.muxCounters
                    )
                    .use { handle =>
                      ready.complete(Right((connection, handle))) *>
                        F.race(handle.mux.closed, connection.stopped)
                          .flatMap(end =>
                            connection.close(end.fold(ConnectionEnd.fromNetwork, identity))
                          )
                          .guarantee(
                            handle.mux
                              .abort(NetworkError.BearerClosed(NetworkError.Closure.Aborted))
                          )
                    }
                }
              }
        }
      }
      .flatMap(_.fold(fault => ready.complete(Left(fault)).void, F.pure))

  /** The life of one connection: opened, registered, held until the governor lets go of it or the
    * bearer closes, and released in every case. It runs in a fiber of its own, in an error scope of
    * its own: what it meets is a value ([[Fault]]) that it reports, never an exception. The peer is
    * cold once the outbound side holds the connection no more (`waitForOutboundDemotion`, `Core.hs`
    * 438-457).
    */
  private def connection(
      peer: A,
      remote: SocketAddress[IpAddress],
      mode: DiffusionMode,
      provenance: Provenance,
      kind: F[OutboundLimit.Dial],
      generation: BigInt,
      ready: Deferred[F, Either[EstablishmentError, PeerStateActions.Connection[F]]]
  ): F[Unit] =
    (
      Deferred[F, Unit],
      Deferred[F, Unit],
      Ref.of[F, Option[Link[F]]](None),
      Ref.of[F, Vector[Fatal.Defect]](Vector.empty),
      Ref.of[F, Boolean](false),
      Ref.of[F, F[Unit]](F.unit)
    ).tupled.flatMap { (release, gone, linked, releaseDefects, demoted, demotion) =>
      def releaseOwnership: F[Unit] =
        table.update { current =>
          if current.get(peer).exists(_.release eq release) then current - peer else current
        } *> gone.complete(()).void

      def resetCold: F[Unit] = linked.get.flatMap(
        _.traverse_(link =>
          link.transition(
            link.phase.set(Phase.Cold()) *> link.warm.applications.notifyChange
          )
        )
      )

      def publishReleaseDefects(defects: Vector[Fatal.Defect]): F[Unit] =
        (releaseOwnership *> resetCold *> defects.traverse_(hot.fatal)).whenA(defects.nonEmpty)

      // The Resource has unwound before a startup failure reaches this boundary. Reset partial
      // installation before publishing Left; a monitor may not have been started yet.
      def startupFailed(error: EstablishmentError): F[Unit] =
        val cause = error match
          case EstablishmentError.Failed(problem) =>
            SessionEnd.networkFailure(SessionEnd.Failed(problem))
          case EstablishmentError.Defect(problem) => Some(NetworkError.Defect(problem))
          case EstablishmentError.Superseded      => None
        F.uncancelable { _ =>
          releaseOwnership *> linked.get.flatMap(
            _.traverse_(link =>
              link.transition(
                cause.traverse_(link.warm.applications.abortRunning) *>
                  link.phase.set(Phase.Cold()) *> link.warm.applications.notifyChange
              )
            )
          ) *> ready.complete(Left(error)).void
        }

      val body: Raise[F, PeerError] ?=> F[Option[EstablishmentError]] =
        val open: Resource[
          F,
          (Connection[F], WarmConnection[F, NtNHeader, SessionEnd], Supervisor[F])
        ] =
          for
            used <- outboundUse(peer, remote, mode, provenance, kind, demoted)
            (slot, handle) = used
            _ <- Resource.eval(demotion.set(slot.awaitOutboundDemotion))
            warm <- NodeToNode.attach[F, NtNHeader, SessionEnd](
              handle,
              NtNHeader.codec,
              SessionEnd.Returned,
              hot.network
            )
            _ <- Resource.onFinalize(
              ready.tryGet.flatMap {
                case Some(Right(_)) =>
                  warm.mux.failure.flatMap(cause =>
                    warm.applications.abortRunning(
                      cause.getOrElse(NetworkError.BearerClosed(NetworkError.Closure.Aborted))
                    )
                  )
                case _ => F.unit
              }
            )
            children <- childSupervisor
          yield (slot, warm, children)

        ConnectionResources
          .retainReleaseDefects(open)(defect => releaseDefects.update(_ :+ defect))
          .use { (slot, warm, children) =>
            for
              phase <- Ref.of[F, Phase[F]](Phase.Warm())
              terminal <- Deferred[F, SessionEnd]
              transitions <- Mutex[F]
              identity <- connectionCounter.updateAndGet(_ + 1)
              link = Link(
                slot,
                warm,
                release,
                gone,
                phase,
                generation,
                identity,
                terminal,
                transitions,
                children,
                demoted
              )
              handle = PeerStateActions.Connection(
                identity,
                generation,
                warm.peerSharing.isDefined,
                readConnection(link),
                activate(peer, link, _, _),
                deactivate(link),
                close(link),
                awaitCold(link),
                link.connection.exempt
              )
              installed <- table.modify { current =>
                if current.contains(peer) then (current, false)
                else (current.updated(peer, link), true)
              }
              result <-
                if !installed then F.pure(Some(EstablishmentError.Superseded))
                else
                  (linked.set(Some(link)) *>
                    handles.update(_.updated(peer, handle)) *>
                    connected.traverse_(_(peer, remote)) *>
                    report(
                      Event.SharingNegotiated(peer, warm.peerSharing.isDefined, Some(generation))
                    ) *>
                    monitors.supervise(peerMonitoringLoop(peer, link)).void *>
                    ready.complete(Right(handle)) *>
                    F.race(release.get, warm.mux.closed).flatMap {
                      case Left(_)      => F.unit
                      case Right(error) => warm.applications.abortRunning(error)
                    }).as(None)
            yield result
          }
          // cold once the outbound side holds the connection no more
          .flatTap(_ => demotion.get.flatten)

      def failed(error: EstablishmentError): F[Unit] =
        ready.tryGet.flatMap {
          case Some(Right(_)) =>
            error match
              case EstablishmentError.Failed(problem) =>
                linked.get.flatMap(_.traverse_(publish(_, SessionEnd.Failed(problem))))
              // an exception of our own on the live connection ends it as a lost one, uncharged
              case EstablishmentError.Defect(cause) =>
                linked.get.flatMap(
                  _.traverse_(publish(_, SessionEnd.Failed(PeerError.ConnectionDefect(cause))))
                )
              case EstablishmentError.Superseded => F.unit
          case _ => startupFailed(error)
        }

      F.uncancelable { poll =>
        Fault.fiber(poll(body)).flatMap { outcome =>
          releaseDefects.getAndSet(Vector.empty).flatMap { defects =>
            publishReleaseDefects(defects) *> (outcome match
              case Right(error)              => error.traverse_(startupFailed(_))
              case Left(Fault.Failed(error)) => failed(EstablishmentError.Failed(error))
              case Left(Fault.Defect(cause)) => failed(EstablishmentError.Defect(cause)))
          }
        }
      }.guarantee(
        releaseOwnership *> ready.tryGet.flatMap {
          case Some(Right(_)) => F.unit
          case _              => resetCold
        } *> releaseDefects.getAndSet(Vector.empty).flatMap(publishReleaseDefects)
      )
    }

  /** Producers publish values; only the per-connection monitor handles asynchronous demotions. */
  private def publish(link: Link[F], end: SessionEnd): F[Unit] =
    link.terminal.complete(end).void *> link.warm.applications.notifyChange

  /** One job outside both the bearer and the hot session: PeerStateActions.hs:662–776,838–848 at
    * ouroboros-network c45735a5. The loop observes retained application results, handles a clean
    * hot return by deactivation, and waits for manager release before Cooling becomes Cold.
    */
  private def peerMonitoringLoop(peer: A, link: Link[F]): F[Unit] =
    def failed(error: NetworkError, demoting: Boolean = false): F[Unit] =
      link.warm.applications.abortRunning(error) *> (error match
        case NetworkError.BearerClosed(NetworkError.Closure.AbortedBy(problem: Fatal)) =>
          fatal(problem)
        case other =>
          Peer.networkFault(other) match
            case Fault.Failed(problem) => lost(problem, demoting)
            case Fault.Defect(cause)   => fatal(Fatal.Defect(cause)))

    def cooling: F[Boolean] = link.transition(
      link.phase
        .modify {
          case phase @ (Phase.Cooling() | Phase.Cold()) => (phase, false)
          case _                                        => (Phase.Cooling(), true)
        }
        .flatTap(_ => link.warm.applications.notifyChange)
    )

    def cold: F[Unit] = link.gone.get *> link.transition(
      link.phase.set(Phase.Cold()) *> link.warm.applications.notifyChange
    )

    def fatal(problem: Fatal): F[Unit] =
      cooling *> link.release.complete(()).void *> hot.fatal(problem) *> cold

    def lost(error: PeerError, demoting: Boolean = false): F[Unit] =
      cooling.flatMap { changed =>
        def observed(released: Boolean): F[Unit] = report(
          Event.Observed(
            peer,
            Observation
              .Lost(FailurePolicy.classify(error), config.repromoteDelay, released, error.message),
            Some(link.rootsGeneration),
            Some(link.identity)
          )
        )
        link.release.complete(()).void *>
          (hot.lost(error) *> observed(false)).whenA(changed || demoting) *>
          cold *> observed(true).whenA(changed || demoting)
      }

    def ended(end: SessionEnd): F[Unit] =
      SessionEnd.networkFailure(end).traverse_(link.warm.applications.abortRunning) *>
        (FailurePolicy.disposition(end) match
          case Disposition.StopNode(problem) => fatal(problem)
          case Disposition.Forget | Disposition.Backoff =>
            SessionEnd.peerError(end).traverse_(lost(_))
          case Disposition.Settled => F.unit)

    val loop = F.tailRecM(()) { _ =>
      for
        _ <- beforeObservation.sequence_
        observed <- link.transition(
          (link.warm.applications.snapshot, link.terminal.tryGet, link.phase.get).tupled
        )
        (snapshot, terminal, phase) = observed
        next <- terminal match
          case Some(end) => ended(end).as(Right(()))
          case None =>
            phase match
              case Phase.Cold()    => F.pure(Right(()))
              case Phase.Cooling() => cold.as(Right(()))
              case Phase.Warm() | Phase.Hot(_) =>
                snapshot.first match
                  case Some((_, _, Left(error))) => failed(error).as(Right(()))
                  case Some((_, ProtocolResults.Temperature.Hot, Right(_))) =>
                    phase match
                      case Phase.Hot(session) =>
                        deactivate(link, Some(peer -> session)).flatMap {
                          case Right(PeerStateActions.Deactivation.Warm) => F.pure(Left(()))
                          case Left(failure) =>
                            report(
                              Event.Observed(
                                peer,
                                Observation.ActionFailed(PeerOperation.Deactivate, failure.cause),
                                Some(link.rootsGeneration),
                                Some(link.identity)
                              )
                            ) *>
                              link.warm.mux.closed.flatMap(failed(_, demoting = true)).as(Right(()))
                          case _ =>
                            link.warm.mux.closed.flatMap(failed(_, demoting = true)).as(Right(()))
                        }
                      case _ => F.pure(Left(()))
                  case Some((protocol, _, Right(_))) =>
                    close(link).flatMap {
                      case Left(failure) =>
                        report(
                          Event.Observed(
                            peer,
                            Observation.ActionFailed(PeerOperation.Close, failure.cause),
                            Some(link.rootsGeneration),
                            Some(link.identity)
                          )
                        )
                      case Right(result)
                          if result.completion == PeerStateActions.CloseCompletion.TimedOut =>
                        report(
                          Event.Observed(
                            peer,
                            Observation.ActionFailed(
                              PeerOperation.Close,
                              PeerActionError.TimedOut(PeerOperation.Close)
                            ),
                            Some(link.rootsGeneration),
                            Some(link.identity)
                          )
                        )
                      case _ => F.unit
                    } *> cold *> readConnection(link)
                      .flatMap { current =>
                        report(
                          Event.Observed(
                            peer,
                            Observation.Lost(
                              FailureClass.Transient,
                              current.repromoteDelay.getOrElse(Duration.Zero),
                              released = true,
                              s"mini-protocol $protocol returned"
                            ),
                            Some(link.rootsGeneration),
                            Some(link.identity)
                          )
                        )
                      }
                      .as(Right(()))
                  case None =>
                    F.race(snapshot.changed, F.race(link.terminal.get, link.warm.mux.closed))
                      .flatMap {
                        case Left(_)          => F.pure(Left(()))
                        case Right(Left(end)) => ended(end).as(Right(()))
                        case Right(Right(error)) =>
                          link.terminal.tryGet.flatMap {
                            case Some(end) => ended(end).as(Right(()))
                            case None      => failed(error).as(Right(()))
                          }
                      }
      yield next
    }
    // the monitor of one connection that fails ends that connection, not the node (issue 567); if
    // ending it fails too, the node's own connection state is broken, and that stops the node.
    // The defect is retained in the application results before the release, as every other abort
    // here does: the connection's own race of the release against the mux's closure may see the
    // release first, and an application asleep between messages never completes on its own
    loop.handleErrorWith { cause =>
      val defect = NetworkError.Defect(cause)
      (link.warm.applications.abortRunning(defect) *> link.warm.mux.abort(defect) *>
        lost(PeerError.ConnectionDefect(cause)))
        .handleErrorWith(again => fatal(Fatal.Defect(again)))
    }

  /** Match the adding hot BlockFetch client, never a later activation on the same bearer. The
    * bounded pool reporter retains only immutable metadata; resource-owned callbacks disappear
    * before release of their mux. Native mkPunishThisThread captures the adding ThreadId
    * (82ecba329, ChainDB/API/Types/InvalidBlockPunishment.hs:48–56).
    */
  private def source(
      peer: A,
      rootsGeneration: BigInt,
      abort: PeerError => F[Unit]
  ): Resource[F, SourceKey[A]] =
    Resource
      .eval(sourceCounter.modify(n => (n + 1, SourceKey(peer, rootsGeneration, n + 1))))
      .flatMap { key =>
        Resource.make(
          sourceLock.lock
            .surround(liveSources.update(_ + (key.activationGeneration -> abort)))
            .as(key)
        )(_ => retire(key))
      }

  private def retire(key: SourceKey[A]): F[Unit] =
    sourceLock.lock.surround(liveSources.update(_ - key.activationGeneration))

  private[node] def cachedSource(peer: A): F[Option[SourceKey[A]]] =
    table.get
      .flatMap(_.get(peer).traverse { link =>
        link.phase.get.flatMap {
          case Phase.Hot(session) =>
            session.source.get.map(_.map(SourceKey(peer, link.rootsGeneration, _)))
          case _ => F.pure(None)
        }
      })
      .map(_.flatten)

  private[node] def rejectedCachedBlock(key: SourceKey[A], refusal: ValidationError): F[Unit] =
    F.uncancelable { _ =>
      sourceLock.lock
        .surround(liveSources.get.flatMap { current =>
          val abort = current.get(key.activationGeneration)
          abort.traverse_(_(PeerError.InvalidBlock(refusal))).as(abort.isDefined)
        })
        .flatMap(live =>
          report(
            Event.Observed(
              key.peer,
              Observation
                .CachedBlockRejected(SourceRefusal.Typed(refusal), key.activationGeneration, live),
              Some(key.rootsGeneration)
            )
          )
        )
    }

  /** A request starts in its own scope. Domain network failures terminate that mini-protocol's
    * connection; defects stop the node without peer blame. A missing controller is no answer, and
    * neither is one whose client has said `Done`: a closing connection keeps its link until the
    * connection manager lets it go, while the reference unregisters the controller when its client
    * ends (`bracketPeerSharingClient`, `PeerSharing.hs` 81-93 at ouroboros-network c45735a5;
    * [[PeerSharingController]], issue 1439).
    */
  def requestPeerShare(peer: A, amount: xyz.kd5ujc.scarab.protocol.PeerSharing.Amount)(
      address: xyz.kd5ujc.scarab.protocol.PeerSharing.Address => Option[A]
  ): F[PeerShare.Result[A]] =
    table.get.map(_.get(peer)).flatMap {
      case None => F.pure(PeerShare.Result.NotRegistered())
      case Some(link) =>
        link.warm.peerSharing match
          case None => F.pure(PeerShare.Result.NotRegistered())
          case Some(client) =>
            Fibers
              .scoped[F, NetworkError, PeerSharingController.Result](
                NetworkError.fromThrowable("peer-sharing", _)
              )(client.request(amount))
              .flatMap {
                case Right(PeerSharingController.Result.Peers(peers)) =>
                  F.pure(PeerShare.Result.Peers(peers.flatMap(address)))
                case Right(PeerSharingController.Result.NotRegisteredYet) =>
                  F.pure(PeerShare.Result.NotRegistered())
                // an exception of ours processing the reply ends that connection like any other
                // failure of it (issue 567)
                case Left(error) => link.warm.mux.abort(error).as(PeerShare.Result.Failed(error))
              }
    }

  // ------------------------------------------------------------------ hot

  override def activate(
      peer: A,
      trust: ChainSyncTimeouts.PeerTrust,
      population: PeerPopulation
  ): F[Either[PeerActionError, Unit]] =
    table.get.map(_.get(peer)).flatMap {
      case None => F.pure(Left(PeerActionError.Inactive(PeerOperation.Activate, PeerStatus.Cold)))
      case Some(link) => activate(peer, link, trust, population)
    }

  private def cancellationError(link: Link[F]): F[NetworkError] =
    (link.terminal.tryGet, link.warm.mux.failure, link.warm.applications.snapshot).mapN {
      (terminal, muxFailure, snapshot) =>
        terminal
          .flatMap(SessionEnd.networkFailure)
          .orElse(muxFailure)
          .orElse(snapshot.first.collect { case (_, _, Left(error)) => error })
          .getOrElse(NetworkError.BearerClosed(NetworkError.Closure.Aborted))
    }

  private def failHotResults(
      results: ProtocolResults.Hot[F, SessionEnd],
      error: NetworkError
  ): F[Unit] =
    val failed: Either[NetworkError, SessionEnd] = Left(error)
    results.chainSync.complete(failed) *>
      results.blockFetch.complete(failed) *>
      results.transactions.traverse_(_.complete(failed)) *>
      results.leiosFetch.traverse_(_.complete(failed)) *>
      results.leiosNotify.traverse_(_.complete(failed))

  private def settleUnstarted(
      link: Link[F],
      started: Deferred[F, Either[PeerActionError, Unit]],
      results: ProtocolResults.Hot[F, SessionEnd],
      outcome: Outcome[F, Throwable, Unit]
  ): F[Either[PeerActionError, Unit]] =
    F.uncancelable { _ =>
      started.tryGet.flatMap {
        case Some(result) => F.pure(result)
        case None =>
          val cause = outcome match
            case Outcome.Errored(problem) => F.pure(NetworkError.Defect(problem))
            case Outcome.Canceled() | Outcome.Succeeded(_) =>
              cancellationError(link)
          cause.flatMap { error =>
            val failure: Either[PeerActionError, Unit] =
              Left(PeerActionError.ConnectionFailure(error))
            failHotResults(results, error) *>
              started.complete(failure) *>
              link.warm.applications.notifyChange *>
              started.get
          }
      }
    }

  private def awaitHotStart(
      link: Link[F],
      started: Deferred[F, Either[PeerActionError, Unit]],
      results: ProtocolResults.Hot[F, SessionEnd],
      watcher: Fiber[F, Throwable, Unit]
  ): F[Either[PeerActionError, Unit]] =
    F.race(started.get, watcher.join).flatMap {
      case Left(result)   => F.pure(result)
      case Right(outcome) => settleUnstarted(link, started, results, outcome)
    }

  private def activate(
      peer: A,
      link: Link[F],
      trust: ChainSyncTimeouts.PeerTrust,
      population: PeerPopulation
  ): F[Either[PeerActionError, Unit]] =
    def closeAfterFailure(error: PeerActionError): F[Either[PeerActionError, Unit]] =
      close(link).map {
        case Left(failure) => Left(failure.cause)
        case Right(_)      => Left(error)
      }
    Session.create[F].flatMap { session =>
      Deferred[F, Either[PeerActionError, Unit]].flatMap { started =>
        link
          .transition(link.phase.get.flatMap {
            case Phase.Warm() =>
              for
                _ <- link.warm.applications.activateHot
                results <- link.warm.applications
                  .startHot(
                    hot.transactions.nonEmpty,
                    leiosFetch = hot.leiosOf(link).isDefined,
                    leiosNotify = hot.notifyInitiator(link, population).isDefined
                  )
                _ <- session.result.complete(results.chainSync)
                _ <- link.phase.set(Phase.Hot(session))
                runSession = hotSession(peer, link, session, started, trust, population, results)
                supervised <- link.children.supervise(runSession).attempt
                start <- supervised match
                  case Right(fiber) =>
                    // Single owner for settling an unstarted child, supervised outside
                    // `link.children` so that if `children` cancels the child before its first
                    // step and the caller waiting in `activate` is also cancelled, the hot handles
                    // and `started` still settle with one cause and never pin a concurrent `close`.
                    val watch: F[Unit] =
                      F.race(started.get, fiber.join)
                        .flatMap {
                          case Left(_) => F.unit
                          case Right(outcome) =>
                            settleUnstarted(link, started, results, outcome).void
                        }
                        .handleErrorWith(cause =>
                          F.uncancelable { _ =>
                            val error = NetworkError.Defect(cause)
                            failHotResults(results, error) *>
                              started
                                .complete(Left(PeerActionError.ConnectionFailure(error)))
                                .void *>
                              link.warm.applications.notifyChange
                          }
                        )
                    supervisor.supervise(watch).attempt.flatMap {
                      case Right(watcher) =>
                        link.warm.applications.notifyChange.as(
                          ActivationStart.Started(results, watcher)
                        )
                      case Left(_: IllegalStateException) =>
                        cancellationError(link).flatMap { error =>
                          val failure: Either[PeerActionError, Unit] =
                            Left(PeerActionError.ConnectionFailure(error))
                          failHotResults(results, error) *>
                            started.complete(failure).void *>
                            link.warm.applications.notifyChange.as(
                              ActivationStart.ClosedBeforeStart(
                                PeerActionError.ConnectionFailure(error),
                                fiber.cancel
                              )
                            )
                        }
                      case Left(cause) =>
                        failHotResults(results, NetworkError.Defect(cause)) *>
                          link.warm.applications.notifyChange.as(
                            ActivationStart.Failed(cause, fiber.cancel)
                          )
                    }
                  case Left(_: IllegalStateException) =>
                    cancellationError(link).flatMap { error =>
                      failHotResults(results, error) *>
                        link.warm.applications.notifyChange.as(
                          ActivationStart.ClosedBeforeStart(
                            PeerActionError.ConnectionFailure(error),
                            F.unit
                          )
                        )
                    }
                  case Left(cause) =>
                    failHotResults(results, NetworkError.Defect(cause)) *>
                      link.warm.applications.notifyChange *>
                      F.raiseError(cause)
              yield start
            case Phase.Hot(_) =>
              F.pure(
                ActivationStart.Rejected(
                  PeerActionError.Inactive(PeerOperation.Activate, PeerStatus.Hot)
                )
              )
            case Phase.Cooling() =>
              F.pure(
                ActivationStart.Rejected(
                  PeerActionError.Inactive(PeerOperation.Activate, PeerStatus.Cooling)
                )
              )
            case Phase.Cold() =>
              F.pure(
                ActivationStart.Rejected(
                  PeerActionError.Inactive(PeerOperation.Activate, PeerStatus.Cold)
                )
              )
          })
          .flatMap {
            case ActivationStart.Rejected(error) => F.pure(Left(error))
            case ActivationStart.ClosedBeforeStart(error, cancel) =>
              cancel *> closeAfterFailure(error)
            case ActivationStart.Failed(cause, cancel) =>
              cancel *> F.raiseError(cause)
            case ActivationStart.Started(results, fiber) =>
              awaitHotStart(link, started, results, fiber).flatMap {
                case Right(())   => F.pure(Right(()))
                case Left(error) => closeAfterFailure(error)
              }
          }
      }
    }

  /** What the session of `peer` in `activation` observes: the node's own observer, and the peer
    * metrics (who is first with a header and a block), one update of the shared board per batch of
    * headers and per range of blocks.
    */
  private def metered(peer: A, activation: BigInt): Peer.Observation => F[Unit] =
    given Stateful[F, PeerMetrics[A]] = metrics
    val measured = PeerMetricsObserver(peer, hot.observe)
    observation =>
      reports.update(m =>
        m.updated(peer, m.getOrElse(peer, SessionReport()).observed(activation, observation))
      ) *> measured(observation)

  /** The report of `peer` 's session in `activation` over `link` 's connection, for as long as the
    * session lasts.
    */
  private def reporting(peer: A, link: Link[F], activation: BigInt): Resource[F, Unit] =
    Resource.make(
      reports.update(m =>
        m.updated(peer, m.getOrElse(peer, SessionReport()).began(link.connection.id, activation))
      )
    )(_ => reports.update(m => m.updatedWith(peer)(_.map(_.ended(activation)))))

  /** The session of `peer` in `activation` sent a TxSubmission2 reply of `bytes` of transactions.
    */
  private def served(peer: A, activation: BigInt)(bytes: Long): F[Unit] =
    reports.update(m => m.updatedWith(peer)(_.map(_.served(activation, bytes))))

  /** What the hot sessions saw of each peer, for `GET /connections`. */
  def sessionReports: F[Vector[(A, SessionReport)]] = reports.get.map(_.toVector)

  /** The hot protocols and the session over them, for as long as the session lasts. The session
    * runs in an error scope of its own and ends with a [[SessionEnd]], a value: what the peer does,
    * what our rules and stores raise through the node's scope, and what throws, all become one of
    * its cases in this fiber, and [[FailurePolicy.disposition]] says what the node does about it.
    */
  private def hotSession(
      peer: A,
      link: Link[F],
      session: Session[F],
      started: Deferred[F, Either[PeerActionError, Unit]],
      trust: ChainSyncTimeouts.PeerTrust,
      population: PeerPopulation,
      results: ProtocolResults.Hot[F, SessionEnd]
  ): F[Unit] =
    def asked: F[Boolean] = session.asked.get

    /** Run the follower session over the peer; stopping it ends it with `Stopped`. */
    def follow(over: Peer[F]): F[SessionEnd] =
      SessionEnd.scoped(node) { (scope, _) ?=>
        val gated = new Peer[F]:
          override def headerCandidate = over.headerCandidate
          override def selectionWork = over.selectionWork
          override def invalidBlocks = over.invalidBlocks
          def intersect(candidates: Vector[xyz.kd5ujc.scarab.protocol.ChainSync.Point])(using
              Raise[F, PeerError]
          ) = over.intersect(candidates)
          // the control message is read before the next action is chosen (`nextStep`,
          // ouroboros-consensus 88ae3dbc `MiniProtocol/ChainSync/Client.hs` 1258-1261): a stop
          // told while the intersection was sought sends no request
          def next(using Raise[F, PeerError]) =
            def stopped = scope.raise[SessionEnd, SyncEvent](SessionEnd.Stopped(false))
            link.warm.applications.control(ProtocolResults.Temperature.Hot).flatMap {
              case ProtocolResults.Control.Terminate => stopped
              case ProtocolResults.Control.Continue | ProtocolResults.Control.Quiesce =>
                F.race(
                  link.warm.applications.awaitTermination(ProtocolResults.Temperature.Hot),
                  Fault.fiber(over.next)
                ).flatMap {
                  case Left(_)       => stopped
                  case Right(result) => Fault.land(result)
                }
            }
        hot
          .follow(gated, candidate => session.candidate.complete(candidate).void)
          .as(SessionEnd.Returned)
      }

    val run: F[SessionEnd] =
      SessionEnd.scoped(node) { (_, _) ?=>
        source(
          peer,
          link.rootsGeneration,
          error =>
            link.warm.mux.abort(NetworkError.BearerClosed(NetworkError.Closure.AbortedBy(error)))
        ).evalTap(key => session.source.set(Some(key.activationGeneration)))
          .onFinalize(session.source.set(None))
          .flatTap(key => reporting(peer, link, key.activationGeneration))
          .flatMap(key =>
            link.warm
              .startHotProtocols(
                results,
                hot.transactions,
                Some(retire(key)),
                trust,
                Some(result => session.result.complete(result).void),
                Some(served(peer, key.activationGeneration)),
                hot
                  .leiosOf(link)
                  .map(_.initiator(link.leiosPeer, population, link.warm.keepAliveRtt)),
                hot.notifyInitiator(link, population)
              )
              .map(_ -> key)
          )
          .use { (connection, sourceKey) =>
            // the Leios build's ChainSync client runs inside the peer's registration, which it shares
            // with the connection's LeiosFetch and LeiosNotify clients (`withLeiosFetchPeerIfLeios`,
            // `Ouroboros/Consensus/Network/NodeToNode.hs:1115-1147` at ouroboros-consensus
            // ee9649b0), and outside any where its version has no Leios mini-protocols
            def withLeios[R](use: Option[LeiosChainSync[F]] => F[R]): F[R] =
              hot
                .leiosOf(link)
                .fold(use(None))(_.chainSyncOf(link.leiosPeer, population)(l => use(Some(l))))
            withLeios { leios =>
              // Classify and publish terminal outcomes before `startHotProtocols` unwinds: its
              // Leios client finalizers complete their protocol handles on unwind and wake the
              // monitor, which must already see `link.terminal` for a node-fatal pre-start defect.
              // So must it before the peer's registration is released, which ends those clients too.
              SessionEnd
                .scoped(node) { (_, _) ?=>
                  val abort: PeerError => F[Unit] = error =>
                    connection.mux.abort(
                      NetworkError.BearerClosed(NetworkError.Closure.AbortedBy(error))
                    )
                  // an invariant of the Genesis code met on this connection ends it, uncharged
                  val invariant: GenesisInternalProblem => F[Unit] =
                    problem => abort(PeerError.GenesisInvariant(problem))
                  GenesisRuntime
                    .controls(
                      hot.genesis,
                      hot.pool,
                      peer.hashCode.toLong,
                      connection.mux.connectionId,
                      abort,
                      invariant,
                      leios
                    )
                    .use { (fetching, genesis) =>
                      Peer
                        .over(
                          connection,
                          hot.peer,
                          hot.heightSnapshot,
                          genesis.fold(
                            Peer.Chain.Praos(
                              hot.headers.map(h =>
                                leios.fold(h.withInvariant(invariant))(
                                  h.withInvariant(invariant).withLeios
                                )
                              )
                            )
                          )(bound =>
                            Peer.Chain.Genesis(
                              leios.fold(bound.headers)(bound.headers.withLeios),
                              bound.control
                            )
                          ),
                          Some(metered(peer, sourceKey.activationGeneration)),
                          Some(hot.pool),
                          Some(rejectedCachedBlock(sourceKey, _)),
                          fetchIdentity = Some(peer.hashCode.toLong),
                          patience = genesis.map(_.patience),
                          received = genesis.map(_.received),
                          chainSyncObserver = genesis.map(_.observer),
                          fetchSession = fetching,
                          retainedHeaders = genesis.fold(BlockPool.Retained)(_.retainedHeaders),
                          selectionWork = genesis.map(_.work)
                        )
                        .use { over =>
                          session.connection.complete(connection) *> started.complete(Right(())) *>
                            follow(over)
                              .flatTap {
                                // asked to stop: bring the pipeline to rest before the wire is
                                // ended
                                case SessionEnd.Stopped(_) =>
                                  asked.flatMap(a => over.quiesce.whenA(a))
                                case end
                                    if SessionEnd
                                      .returnDelay(end)
                                      .nonEmpty || end == SessionEnd.Returned =>
                                  session.result.get.flatMap(_.complete(Right(end))) *>
                                    over.quiesce
                                case end =>
                                  publish(link, end).whenA(
                                    SessionEnd.networkFailure(end).nonEmpty
                                  ) *>
                                    SessionEnd.networkFailure(end).traverse_(connection.mux.abort)
                              }
                        }
                        .flatMap {
                          case SessionEnd.Stopped(_) =>
                            connection.finishGracefully(false).as(SessionEnd.Stopped(true))
                          case SessionEnd.Returned =>
                            connection.finishGracefully(false).as(SessionEnd.Returned)
                          case end if SessionEnd.returnDelay(end).nonEmpty =>
                            connection.finishGracefully(true).as(end)
                          case other => F.pure(other)
                        }
                    }
                }
                .flatTap { end =>
                  FailurePolicy.disposition(end) match
                    case Disposition.Settled => F.unit
                    case _                   => link.terminal.complete(end).void
                }
            }
          }
      }

    // Save terminal values before abort/cleanup can cancel this producer; reporting belongs to
    // the connection monitor, which is not a child of this session or bearer.
    run
      .onCancel(
        F.uncancelable { _ =>
          cancellationError(link).flatMap { error =>
            failHotResults(results, error) *>
              started.complete(Left(PeerActionError.ConnectionFailure(error))).void *>
              link.warm.applications.notifyChange
          }
        }
      )
      .flatMap { end =>
        val result =
          if end == SessionEnd.Returned || end == SessionEnd
              .Stopped(true) || SessionEnd.returnDelay(end).nonEmpty
          then Right(end)
          else
            Left(
              SessionEnd
                .networkFailure(end)
                .getOrElse(NetworkError.BearerClosed(NetworkError.Closure.Aborted))
            )
        val record = result match
          case Right(_)    => results.chainSync.complete(result)
          case Left(error) => failHotResults(results, error)
        // Publish the classified terminal outcome before completing application handles or
        // `started`, uncancelably, so the connection monitor cannot wake on a handle error before
        // `link.terminal` carries a node-fatal disposition (e.g. `SessionEnd.Defect`).
        F.uncancelable { _ =>
          (FailurePolicy.disposition(end) match
            case Disposition.Settled => F.unit
            case _                   => link.terminal.complete(end).void
          ) *>
            record *>
            started.complete(result.leftMap(PeerActionError.ConnectionFailure(_)).void).void *>
            link.warm.applications.notifyChange
        }
      }

  def deactivate(peer: A): F[PeerStateActions.Result[PeerStateActions.Deactivation]] =
    table.get.map(_.get(peer)).flatMap {
      case Some(link) => deactivate(link)
      case None =>
        F.pure(
          Left(
            PeerStateActions.Failure(
              PeerActionError.Inactive(PeerOperation.Deactivate, PeerStatus.Cold),
              PeerStateActions.Release.Released
            )
          )
        )
    }

  private def released(link: Link[F]): F[PeerStateActions.Release] =
    link.gone.tryGet.map(
      _.fold(PeerStateActions.Release.Lingering)(_ => PeerStateActions.Release.Released)
    )

  private def awaitCold(link: Link[F]): F[Unit] = F.tailRecM(()) { _ =>
    link.transition((link.phase.get, link.warm.applications.snapshot).tupled).flatMap {
      case (Phase.Cold(), _) => F.pure(Right(()))
      case (_, snapshot)     => snapshot.changed.as(Left(()))
    }
  }

  /** Preserve all application failures at the action boundary. Today's mux abort accepts one cause;
    * that projection is separate from the aggregate and every fatal cause reaches its sink. A time
    * limit's cause names a hot protocol that had not ended: ChainSync while BlockFetch has not
    * returned either, as the session ends the two in that order and publishes ChainSync's result
    * last, and else the first of the others, by number.
    */
  private def abortAction(link: Link[F], error: PeerActionError): F[PeerStateActions.Failure] =
    val causes = error match
      case PeerActionError.ConnectionFailure(error)    => F.pure(Vector(error))
      case PeerActionError.ApplicationFailures(errors) => F.pure(errors.toVector.map(_.error))
      case PeerActionError.TimedOut(operation) =>
        link.warm.applications.snapshot.map { s =>
          val running = s.entries.collect {
            case (id, ProtocolResults.Entry(ProtocolResults.Temperature.Hot, _, result))
                if result == ProtocolResults.Result.Running =>
              id
          }.toSet
          val protocol =
            if running(Protocols.BlockFetch) then Protocols.ChainSync
            else (running - Protocols.ChainSync).minOption.getOrElse(Protocols.ChainSync)
          Vector(NetworkError.Timeout(protocol, operation.toString))
        }
      case PeerActionError.Inactive(_, _) => F.pure(Vector.empty)
    causes.flatMap { failures =>
      val fatals = failures.flatMap {
        case NetworkError.BearerClosed(NetworkError.Closure.AbortedBy(problem: Fatal)) =>
          Vector(problem)
        case cause =>
          Peer.networkFault(cause) match
            case Fault.Defect(problem) => Vector(Fatal.Defect(problem))
            case _                     => Vector.empty
      }
      fatals.traverse_(hot.fatal) *>
        failures.headOption.traverse_(cause =>
          link.warm.applications.abortRunning(cause) *> link.warm.mux.abort(cause)
        ) *>
        link.release.complete(()).void *> released(link).map(PeerStateActions.Failure(error, _))
    }

  private def deactivate(
      link: Link[F],
      observed: Option[(A, Session[F])] = None
  ): F[PeerStateActions.Result[PeerStateActions.Deactivation]] =
    def closed: F[PeerStateActions.Result[PeerStateActions.Deactivation]] = released(link).map {
      case PeerStateActions.Release.Released  => Right(PeerStateActions.Deactivation.Closed)
      case PeerStateActions.Release.Lingering => Right(PeerStateActions.Deactivation.Lingering)
    }
    def finish(
        session: Session[F],
        notify: Option[A]
    ): F[PeerStateActions.Result[PeerStateActions.Deactivation]] =
      val all = link.warm.applications.awaitAll(Set(ProtocolResults.Temperature.Hot)).flatMap {
        case ProtocolResults.LastToFinish.SomeErrored(errors) =>
          F.pure(Left(PeerActionError.ApplicationFailures(errors)))
        case ProtocolResults.LastToFinish.AllSucceeded(results) => F.pure(Right(results))
      }
      F.timeoutTo(
        all,
        config.deactivateTimeout,
        F.pure(Left(PeerActionError.TimedOut(PeerOperation.Deactivate)))
      ).flatMap {
        case Right(results) =>
          link
            .transition(link.phase.get.flatMap {
              case Phase.Hot(current) if current eq session =>
                link.warm.applications.retireHot *> link.phase.set(Phase.Warm()) *>
                  link.warm.applications.notifyChange.as((Phase.Warm(): Phase[F], true))
              case phase => F.pure((phase, false))
            })
            .flatMap { (phase, changed) =>
              notify
                .traverse_(peer =>
                  report(
                    Event.Observed(
                      peer,
                      Observation.HotEnded(
                        results.values.map(SessionEnd.initiatorReturnDelay).maxOption,
                        results.get(Protocols.ChainSync).flatMap(SessionEnd.returnReason)
                      ),
                      Some(link.rootsGeneration),
                      Some(link.identity)
                    )
                  )
                )
                .whenA(changed) *>
                (phase match
                  case Phase.Warm() | Phase.Hot(_) =>
                    F.pure(Right(PeerStateActions.Deactivation.Warm))
                  case _ => closed)
            }
        case Left(error) =>
          link
            .transition(link.phase.get.flatMap {
              case Phase.Hot(current) if current eq session =>
                link.phase.set(Phase.Cooling()) *> link.warm.applications.notifyChange.as(true)
              case Phase.Cooling() | Phase.Cold() => F.pure(true)
              case _                              => F.pure(false)
            })
            .flatMap {
              case true  => abortAction(link, error).map(Left(_))
              case false => F.pure(Right(PeerStateActions.Deactivation.Warm))
            }
      }
    link
      .transition(link.phase.get.flatMap {
        case Phase.Warm() => F.pure(F.pure(Right(PeerStateActions.Deactivation.Warm)))
        case Phase.Hot(session) if observed.forall((_, expected) => expected eq session) =>
          session.asked.getAndSet(true).flatMap { asked =>
            link.warm.applications.terminateHot
              .as(finish(session, observed.map(_._1).filterNot(_ => asked)))
          }
        case Phase.Hot(_) => F.pure(F.pure(Right(PeerStateActions.Deactivation.Warm)))
        case phase =>
          val status = phase match
            case Phase.Cold() => PeerStatus.Cold
            case _            => PeerStatus.Cooling
          F.pure(
            released(link).map(release =>
              Left(
                PeerStateActions
                  .Failure(PeerActionError.Inactive(PeerOperation.Deactivate, status), release)
              )
            )
          )
      })
      .flatten

  // ------------------------------------------------------------------ cold

  def close(peer: A): F[PeerStateActions.Result[PeerStateActions.CloseResult]] =
    table.get
      .map(_.get(peer))
      .flatMap(
        _.fold(
          F.pure(
            Right(
              PeerStateActions
                .CloseResult(PeerStateActions.Release.Released, status = PeerStatus.Cold)
            ): PeerStateActions.Result[PeerStateActions.CloseResult]
          )
        )(close)
      )

  def exempt(peer: A): F[Unit] =
    table.get.flatMap(_.get(peer).traverse_(_.connection.exempt))

  override def closeIfGeneration(
      peer: A,
      generation: BigInt
  ): F[Option[PeerStateActions.Result[PeerStateActions.CloseResult]]] =
    table.get.map(_.get(peer)).flatMap {
      case Some(link) if link.rootsGeneration == generation => close(link).map(Some(_))
      case _                                                => F.pure(None)
    }

  private def close(link: Link[F]): F[PeerStateActions.Result[PeerStateActions.CloseResult]] =
    def completed(
        completion: PeerStateActions.CloseCompletion = PeerStateActions.CloseCompletion.Clean,
        status: PeerStatus = PeerStatus.Cooling
    ) =
      released(link).map(release =>
        Right(PeerStateActions.CloseResult(release, completion, status)): PeerStateActions.Result[
          PeerStateActions.CloseResult
        ]
      )
    link
      .transition(link.phase.get.flatMap { phase =>
        val markRequested = phase match
          case Phase.Hot(session) => session.asked.set(true)
          case _                  => F.unit
        markRequested *> link.warm.applications.terminateAll *>
          link.phase.set(phase match
            case Phase.Cold() | Phase.Cooling() => phase
            case _                              => Phase.Cooling()) *>
          link.warm.applications.notifyChange.as(phase)
      })
      .flatMap {
        case Phase.Cold()    => completed(status = PeerStatus.Cold)
        case Phase.Cooling() => completed()
        case _ =>
          val stopApplications = link.warm.stopEstablished *>
            link.warm.applications.awaitAll(ProtocolResults.Temperature.values.toSet)
          F.timeoutTo(stopApplications.map(Some(_)), config.closeTimeout, F.pure(None)).flatMap {
            case Some(ProtocolResults.LastToFinish.SomeErrored(errors)) =>
              abortAction(link, PeerActionError.ApplicationFailures(errors)).map(Left(_))
            // every application returned: `releaseOutboundConnection` (`PeerStateActions.hs`
            // 1094-1105); the connection stays while the peer uses it
            case Some(ProtocolResults.LastToFinish.AllSucceeded(_)) =>
              link.demoted.set(true) *> link.connection.releaseOutbound *>
                link.release.complete(()).void *> completed()
            case None =>
              val error = NetworkError.Timeout(Protocols.KeepAlive, "close")
              link.warm.applications.abortRunning(error) *> link.warm.mux.abort(error) *>
                link.release.complete(()).void *> completed(
                  PeerStateActions.CloseCompletion.TimedOut
                )
          }
      }

  /** The handle is retained until the governor forgets its peer. Holding an older handle keeps its
    * final Cold snapshot even after a new connection is installed at the same address.
    */
  def monitorPeerConnection(peer: A): F[Option[PeerStateActions.Connection[F]]] =
    handles.get.map(_.get(peer))

  def retainConnections(known: Set[A]): F[Unit] = handles.update(_.filter((peer, _) => known(peer)))

  private def readConnection(link: Link[F]): F[PeerStateActions.Monitoring] =
    link.transition(
      (link.phase.get, link.warm.applications.snapshot, link.terminal.tryGet).mapN {
        (phase, applications, terminal) =>
          val delays = applications.entries.values.toVector.flatMap(_.result match
            case ProtocolResults.Result.Errored(_) | ProtocolResults.Result.NotRunning(Left(_)) =>
              Vector(config.repromoteDelay)
            case ProtocolResults.Result.Returned(value) =>
              Vector(SessionEnd.initiatorReturnDelay(value))
            case ProtocolResults.Result.NotRunning(Right(value)) =>
              Vector(SessionEnd.initiatorReturnDelay(value))
            case _ => Vector.empty) ++ terminal
            .flatMap(SessionEnd.networkFailure)
            .map(_ => config.repromoteDelay)
          val delay = delays.maxOption
          val failure = terminal
            .flatMap(SessionEnd.peerError)
            .orElse(
              applications.first.flatMap {
                case (_, _, Left(error)) =>
                  Peer.networkFault(error) match
                    case Fault.Failed(problem) => Some(problem)
                    case Fault.Defect(_)       => None
                case _ => None
              }
            )
          phase match
            case Phase.Warm() =>
              PeerStateActions.Monitoring(PeerStateActions.Status.Warm, delay, failure)
            case Phase.Hot(_) =>
              PeerStateActions.Monitoring(PeerStateActions.Status.Hot, delay, failure)
            case Phase.Cooling() =>
              PeerStateActions.Monitoring(PeerStateActions.Status.Cooling, None, failure)
            case Phase.Cold() =>
              PeerStateActions.Monitoring(PeerStateActions.Status.Cold, delay, failure)
      }
    )

  // ------------------------------------------------------------------ what is hot

  /** What each hot session says for the Genesis State Machine: whether its peer is idle and how its
    * candidate chain compares with our selection.
    */
  def readings: F[Vector[Gsm.PeerReading]] =
    table.get.flatMap(_.values.toVector.flatTraverse { link =>
      link.phase.get.flatMap {
        case Phase.Hot(session) =>
          (session.connection.tryGet, session.candidate.tryGet).tupled.flatMap {
            case (Some(connection), Some(candidate)) =>
              (connection.chainSync.idling, candidate.get.flatMap(hot.versus))
                .mapN(Gsm.PeerReading(_, _))
                .map(Vector(_))
            case _ => F.pure(Vector.empty[Gsm.PeerReading])
          }
        case _ => F.pure(Vector.empty[Gsm.PeerReading])
      }
    })

object OutboundPeers:
  /** @param deactivateTimeout
    *   How long the hot protocols get to end on the wire (`deactivateTimeout`, `Policies.hs` 30).
    * @param repromoteDelay
    *   The exit policy's wait before a peer whose connection failed is tried again.
    */
  final case class Config(
      deactivateTimeout: FiniteDuration = 300.seconds,
      repromoteDelay: FiniteDuration = 10.seconds,
      closeTimeout: FiniteDuration = 120.seconds
  )

  /** What the hot session of a peer that is running saw of it: the connection it runs over (the
    * manager's [[xyz.kd5ujc.scarab.network.Connection.id]]), its activation (one per hot session),
    * its intersection, the headers received, the block number of the tip it announced last, and the
    * bytes of the transactions this node served it over TxSubmission2.
    */
  final case class ActiveSession(
      connection: Long,
      activation: BigInt,
      intersection: Option[xyz.kd5ujc.scarab.protocol.ChainSync.Point] = None,
      headers: Long = 0,
      peerTip: Option[BigInt] = None,
      txBytesServed: Long = 0
  )

  /** Over every hot session of a peer: how many there were, the headers they received and the bytes
    * of the transactions served over them.
    */
  final case class SessionTotals(activations: Long = 0, headers: Long = 0, txBytesServed: Long = 0)

  /** What the hot sessions of one peer saw of it: the running one's observations, kept apart from
    * the totals over all of them, so that what one session saw is never read as another's.
    */
  final case class SessionReport(
      active: Option[ActiveSession] = None,
      lifetime: SessionTotals = SessionTotals()
  ):
    /** A session began in `activation` over the connection `connection`. */
    def began(connection: Long, activation: BigInt): SessionReport =
      SessionReport(
        Some(ActiveSession(connection, activation)),
        lifetime.copy(activations = lifetime.activations + 1)
      )

    /** The session of `activation` ended; a later one's report is left as it is. */
    def ended(activation: BigInt): SessionReport =
      copy(active = active.filterNot(_.activation == activation))

    /** The session of `activation` served `bytes` of transactions: the running session's report
      * takes them only if it is that session's; the totals take every byte.
      */
    def served(activation: BigInt, bytes: Long): SessionReport =
      SessionReport(
        active.map(a =>
          if a.activation == activation then a.copy(txBytesServed = a.txBytesServed + bytes) else a
        ),
        lifetime.copy(txBytesServed = lifetime.txBytesServed + bytes)
      )

    /** What the session of `activation` observed: the running session's report takes it only if it
      * is that session's; the totals take every header.
      */
    def observed(activation: BigInt, observation: Peer.Observation): SessionReport =
      def mine(f: ActiveSession => ActiveSession) =
        copy(active = active.map(a => if a.activation == activation then f(a) else a))
      observation match
        case Peer.Observation.Intersected(point) => mine(_.copy(intersection = Some(point)))
        case Peer.Observation.HeadersArrived(slots, _) =>
          mine(a => a.copy(headers = a.headers + slots.size))
            .copy(lifetime = lifetime.copy(headers = lifetime.headers + slots.size))
        case Peer.Observation.Announced(tip) => mine(_.copy(peerTip = Some(tip.blockNo.value)))
        case _                               => this

  /** The session reports as JSON, by peer (`GET /connections`). */
  def json[A](reports: Vector[(A, SessionReport)]): io.circe.Json =
    import io.circe.Json
    import io.circe.syntax.*
    reports
      .sortBy(_._1.toString)
      .map { (peer, r) =>
        Json.obj(
          "peer" -> peer.toString.asJson,
          "active" -> r.active.map { a =>
            Json.obj(
              "connection" -> a.connection.asJson,
              "activation" -> a.activation.asJson,
              "intersection" -> a.intersection.map(xyz.kd5ujc.scarab.ledger.Points.show).asJson,
              "headers" -> a.headers.asJson,
              "peerTipBlock" -> a.peerTip.map(_.toString).asJson,
              "txBytesServed" -> a.txBytesServed.asJson
            )
          }.asJson,
          "lifetime" -> Json.obj(
            "activations" -> r.lifetime.activations.asJson,
            "headers" -> r.lifetime.headers.asJson,
            "txBytesServed" -> r.lifetime.txBytesServed.asJson
          )
        )
      }
      .asJson

  /** Receives the candidate chain of a session once it exists. */
  type Tracker[F[_]] = Ref[F, ChainSelection.Candidate] => F[Unit]

  /** The follower session over a peer, which hands its candidate chain to the tracker. */
  type Follow[F[_]] = (Peer[F], Tracker[F]) => Raise[F, NodeError] ?=> F[Unit]

  /** What the hot part needs, besides the connection: the follower session, the pool, the header
    * check, the transactions, the settings and how a candidate compares with our selection.
    *
    * @param lost
    *   A connection was lost (once per loss): the log's `reconnecting`.
    * @param fatal
    *   A session ended in a way no peer policy handles (storage, an internal failure, a defect):
    *   the node stops ([[FailurePolicy.disposition]]).
    * @param serve
    *   Responder protocols served on outbound peers whose diffusion mode is duplex.
    * @param server
    *   How those are served: as on an accepted connection.
    * @param inboundGovernor
    *   Registers the peer of a dialled connection whose handshake agreed on duplex with the inbound
    *   governor, for the connection's life, with whether it agreed on peer sharing: present when
    *   the node runs one, as the reference's connection manager announces such a connection to its
    *   inbound governor only in responder mode (`InResponderMode`, `ConnectionManager/Core.hs`
    *   1621-1625 at ouroboros-network `c45735a5`, the same at `4646039f` and `2f1c154f`).
    * @param leios
    *   The Leios build's endorser-block fetch, whose LeiosFetch client each hot activation runs;
    *   `network` 's bundle is then the Leios build's ([[HotBundle.Leios]]).
    * @param leiosNotify
    *   What the Leios build's LeiosNotify client of each hot activation needs beside the fetch
    *   ([[LeiosFetchNode.notifyInitiator]]); it runs beside the LeiosFetch client where `leios` is
    *   present too, as the reference's hot bundle runs both (`NodeToNode.hs` 2000-2020 at
    *   ouroboros-consensus 2416493b).
    */
  final case class Hot[F[_]](
      magic: Long,
      network: NodeToNode.Settings,
      peer: Peer.Settings,
      follow: Follow[F],
      heightSnapshot: Peer.HeightSnapshot[F],
      headers: Option[HeaderCheck[F]],
      transactions: Option[TxSubmissionClient.Source[F]],
      observe: Option[Peer.Observation => F[Unit]],
      pool: BlockPool[F],
      versus: ChainSelection.Candidate => F[Gsm.Candidate],
      lost: PeerError => F[Unit],
      fatal: Fatal => F[Unit],
      serve: Option[ServerHandlers[F, NtNHeader]] = None,
      genesis: Option[GenesisRuntime[F]] = None,
      inboundGovernor: Option[(SocketAddress[IpAddress], Boolean) => Resource[F, Unit]] = None,
      leios: Option[LeiosNode.Any[F]] = None,
      leiosNotify: Option[LeiosNotifyContext[F]] = None,
      egress: Option[W49NodeEgress.ForConnection[F]] = None,
      muxCounters: Option[MuxCounters[F]] = None,
      server: NodeToNodeServer.Settings = NodeToNodeServer.Settings()
  ):
    /** The endorser-block fetch over `link`, where the version its connection agreed on has the
      * Leios mini-protocols: a peer without them offers no endorser block and is asked for none
      * (`withLeiosFetchPeerIfLeios`, `Ouroboros/Consensus/Network/NodeToNode.hs:1144-1147` of
      * ouroboros-consensus ee9649b0).
      */
    private[node] def leiosOf(link: Link[F]): Option[LeiosNode.Any[F]] = link.warm.leios.run(leios)

    /** The LeiosNotify client of an activation of `link`, where its version has one. */
    private[node] def notifyInitiator(
        link: Link[F],
        population: PeerPopulation
    ): Option[LeiosNotifyInitiator[F]] =
      (leiosOf(link), leiosNotify).mapN(_.notifyInitiator(link.leiosPeer, population, _))

  /** A connection of ours, and what its owner can do to it.
    *
    * @param connection
    *   The manager's connection, which a clean close releases from the outbound side.
    * @param release
    *   Completed to let go of the connection.
    * @param gone
    *   Completed once the outbound side holds the connection no more.
    * @param demoted
    *   Set once a clean close released the outbound use; letting go otherwise stops the mux.
    */
  private[node] final class Link[F[_]](
      val connection: Connection[F],
      val warm: WarmConnection[F, NtNHeader, SessionEnd],
      val release: Deferred[F, Unit],
      val gone: Deferred[F, Unit],
      val phase: Ref[F, Phase[F]],
      val rootsGeneration: BigInt,
      val identity: BigInt,
      val terminal: Deferred[F, SessionEnd],
      val transitions: Mutex[F],
      val children: Supervisor[F],
      val demoted: Ref[F, Boolean]
  ):
    /** The connection as a peer of the Leios fetch. */
    def leiosPeer: LeiosPeer =
      LeiosPeer(connection.id, warm.mux.connectionId.flatMap(_.toOption))

    def transition[B](body: F[B])(using F: Async[F]): F[B] =
      transitions.lock.surround(F.uncancelable(_ => body))

  private[node] final case class SourceKey[A](
      peer: A,
      rootsGeneration: BigInt,
      activationGeneration: BigInt
  )

  private enum ActivationStart[F[_]]:
    case Rejected(error: PeerActionError)
    case ClosedBeforeStart(error: PeerActionError, cancel: F[Unit])
    case Failed(cause: Throwable, cancel: F[Unit])
    case Started(results: ProtocolResults.Hot[F, SessionEnd], fiber: Fiber[F, Throwable, Unit])

  private[node] enum Phase[F[_]]:
    case Warm()
    case Hot(session: Session[F])

    case Cooling()
    case Cold()

  /** One hot period. Termination is read from the shared hot application control; the retained
    * result is scoped to this activation, including its normal ChainSync return value.
    */
  private[node] final class Session[F[_]](
      val asked: Ref[F, Boolean],
      val connection: Deferred[F, NodeToNodeConnection[F, NtNHeader]],
      val candidate: Deferred[F, Ref[F, ChainSelection.Candidate]],
      val source: Ref[F, Option[BigInt]],
      val result: Deferred[F, ProtocolResults.Run[F, SessionEnd]]
  )

  private[node] object Session:
    def create[F[_]: Async]: F[Session[F]] =
      (
        Ref.of[F, Boolean](false),
        Deferred[F, NodeToNodeConnection[F, NtNHeader]],
        Deferred[F, Ref[F, ChainSelection.Candidate]],
        Ref.of[F, Option[BigInt]](None),
        Deferred[F, ProtocolResults.Run[F, SessionEnd]]
      ).mapN(new Session[F](_, _, _, _, _))

  /** The outbound connections of the node.
    *
    * @param supervisor
    *   Holds each connection, its dialling and its hot session.
    * @param monitors
    *   Holds each connection's monitor. Released before `supervisor`, so that every monitor has
    *   ended before a connection is torn down: a monitor that outlived its connection would report
    *   the release as a loss. The reference closes the job pool of its peer state actions, which
    *   holds the monitors, inside the scope of its connection manager (ouroboros-network c45735a5
    *   `Ouroboros/Network/Diffusion.hs` 769-786, 801-826, `PeerSelection/PeerStateActions.hs` 630,
    *   836-848, `network-mux` `Control/Concurrent/JobPool.hs` 54-55, 70-73).
    * @param beforeObservation
    *   run by each connection's monitor before it observes the connection's applications: a test
    *   seam for a monitor that fails (issue 579); the node passes none
    * @param childSupervisor
    *   the supervisor resource for each connection's hot session: `Supervisor[F](await = false)` in
    *   production; a test seam for cancelling the child supervisor right after `supervise` returns
    *   (issue 1159)
    */
  def create[F[_]: Async, A](
      transport: Transport[F, A],
      manager: ConnectionManager[F],
      config: Config,
      hot: Hot[F],
      supervisor: Supervisor[F],
      monitors: Supervisor[F],
      report: Event[A] => F[Unit],
      metrics: Stateful[F, PeerMetrics[A]],
      connected: Option[(A, SocketAddress[IpAddress]) => F[Unit]] = None,
      beforeObservation: Option[F[Unit]] = None,
      childSupervisor: Option[Resource[F, Supervisor[F]]] = None
  )(using node: Handle[F, NodeError]): F[OutboundPeers[F, A]] =
    (
      Ref.of[F, Map[A, Link[F]]](Map.empty),
      Ref.of[F, BigInt](0),
      Ref.of[F, Map[BigInt, PeerError => F[Unit]]](Map.empty),
      Mutex[F],
      Ref.of[F, Map[A, PeerStateActions.Connection[F]]](Map.empty),
      Ref.of[F, BigInt](0),
      Ref.of[F, Map[A, SessionReport]](Map.empty)
    ).mapN { (table, counter, sources, lock, handles, connections, reports) =>
      new OutboundPeers[F, A](
        node,
        transport,
        manager,
        config,
        hot,
        supervisor,
        monitors,
        report,
        metrics,
        table,
        connected,
        counter,
        sources,
        lock,
        handles,
        connections,
        beforeObservation,
        reports,
        childSupervisor.getOrElse(Supervisor[F](await = false))
      )
    }
