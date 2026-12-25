// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios.fetch

import cats.{Monad, Order}
import cats.data.{NonEmptyMap, NonEmptySet}
import cats.mtl.{Ask, Raise, Stateful, Tell}
import cats.syntax.all.*
import scala.collection.immutable.{SortedMap, SortedSet}
import xyz.kd5ujc.scarab.consensus.leios.{
  EbBounds,
  LeiosJobId,
  LeiosJobPool,
  OfferedHalves,
  PeerOffer,
  StdGen
}
import xyz.kd5ujc.scarab.consensus.leios.LeiosOrders.given
import xyz.kd5ujc.scarab.protocol.EbPoint
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

import FetchDecision.*
import FetchRuntime.given

/** How the decision runs its transactions over the shared facts: each is one `atomically` of the
  * reference, and others may run between two of them.
  */
trait FetchTransactions[F[_], R, P]:
  /** Runs a transaction that cannot fail. */
  def atomically[A](transaction: FetchRuntime.Step[R, P, A]): F[A]

  /** Runs a transaction given what a session's reader gives in it (`connectionRtt`), for it to read
    * where it needs a round trip.
    */
  def withRoundTrips[A](
      transaction: (R => Option[RttObservation]) => FetchRuntime.Transact[R, P, A]
  ): F[A]

/** How far back a point is still worth voting on, with the current slot (the horizon of
  * `leiosFetchLogicIteration`, `Decision.hs:796-800` at ouroboros-consensus d6856cd1): `window` is
  * `3 * L_hdr + L_vote + L_diff` in slots, as of the ledger at `current`.
  */
final case class LeiosVotingHorizon(current: Word64, window: Word64) derives CanEqual

/** The decision of what is asked of which peer, for all of them at once (`assignRequestsObserved`,
  * ouroboros-consensus ee9649b0 `MiniProtocol/LeiosFetch/Decision.hs:770-881`). The outstanding
  * state is the caller's to hold for the whole pass; the facts are read and written a transaction
  * at a time.
  *
  * `R` is how a session's connection round trip is read, as in [[FetchRuntime]].
  */
final class FetchDecision[R, P: Order]:
  private type Facts[G[_]] = Stateful[G, RuntimeState[R, P]]
  private type Step[A] = FetchRuntime.Step[R, P, A]
  private type Transact[A] = FetchRuntime.Transact[R, P, A]
  private type Sessions = SortedMap[P, Session[R, P]]
  private given Ordering[P] = Order[P].toOrdering
  private given Ordering[ClientRef[P]] = Order[ClientRef[P]].toOrdering
  private val runtime = FetchRuntime[R, P]

  /** `assignRequestsObserved` (`Decision.hs:770-881` at ee9649b0): one pass over the focused
    * points, the most urgent first ([[FetchDecision.priorityTiers]]). Each body is asked of the
    * peers that offer it, those that stalled bodies least first ([[FetchDecision.bodySources]]),
    * and each closure's jobs of the peers that offer it, the best first
    * ([[FetchDecision.closureSources]]); the admission refuses a copy unless every earlier one is
    * stalled. A refusal for want of room at a peer keeps that peer, for the rest of the pass, from
    * being given less urgent work in its place.
    *
    * @param forecast
    *   the ledger's bounds at a slot, for an offer that brought none; an offer beyond the forecast
    *   waits for a later pass
    * @param horizon
    *   unknown while the node syncs
    * @param offers
    *   what each peer offers, read once with `times` for the whole pass (`Kernel.hs:702-706` at
    *   ee9649b0)
    */
  def assignRequests[F[_]: Monad, E](
      transactions: FetchTransactions[F, R, P],
      now: MonotonicTime,
      forecast: Word64 => Either[E, EbBounds],
      horizon: Option[LeiosVotingHorizon],
      times: ClosureOfferTimes[P],
      offers: Map[P, Map[EbPoint, PeerOffer]],
      outstanding: FetchOutstanding[P]
  ): F[(FetchOutstanding[P], Vector[FetchObservation[P]])] =
    def offered(peer: P, point: EbPoint): Option[PeerOffer] = offers.get(peer).flatMap(_.get(point))

    def visitPoint(sessions: Sessions)(pass: Pass[P], point: EbPoint): F[Pass[P]] =
      pass.outstanding.ebState.get(point).map(_.progress) match
        case Some(EbProgress.NoBody) =>
          bodySources(sessions, now).foldM(pass) { case (acc, (peer, session)) =>
            visitBody(ClientRef(peer, session.invocation), point, acc)
          }
        case Some(EbProgress.BodyAcquired(jobs)) if !jobs.isEmpty =>
          closureSources(
            point,
            sessions.map((peer, s) => peer -> s.closureScore(now)),
            times,
            offers
          )
            .flatMap((peer, score) => sessions.get(peer).map(s => (peer, s.invocation, score)))
            .foldM(pass) { case (acc, (peer, invocation, score)) =>
              visitClosure(
                ClientRef(peer, invocation),
                point,
                FetchSelection(now, score, times.get(peer).flatMap(_.get(point))),
                acc
              )
            }
        case Some(EbProgress.BodyAcquired(_) | EbProgress.ReceivingFromForge(_)) | None =>
          pass.pure[F]

    def visitBody(client: ClientRef[P], point: EbPoint, pass: Pass[P]): F[Pass[P]] =
      (for
        offer <- offered(client.peer, point) if pass.stopsOf(client).admitsBodies
        size <- bodySize(offer.offered)
        bounds <- offer.ebBounds.orElse(forecast(point.slot).toOption)
      yield FetchRequest.Body(point, size, bounds)).fold(pass.pure[F])(request =>
        admit(transactions, client, now, None, request).map(
          _.fold(pass.refused(client, Work.Body(point), _), pass.observed)
        )
      )

    def visitClosure(
        client: ClientRef[P],
        point: EbPoint,
        selected: FetchSelection,
        pass: Pass[P]
    ): F[Pass[P]] =
      pass.outstanding.ebState.get(point).map(_.progress) match
        case Some(EbProgress.BodyAcquired(jobs)) if pass.stopsOf(client).admitsTransactions =>
          assignJobs(transactions, client, now, selected, point, jobs, pass)
        case _ => pass.pure[F]

    for
      sessions <- transactions.atomically(Stateful[Step, RuntimeState[R, P]].inspect(_.sessions))
      pass <- pointsInOrder(horizon, outstanding).foldM(Pass.start(outstanding))(
        visitPoint(sessions)
      )
      changes <- transactions.atomically(conclude[Step](sessions.keys.toVector, pass))
    yield (pass.outstanding, pass.observations ++ changes)

  /** `assignJobs` (`Decision.hs:943-1009` at ee9649b0): the least-requested jobs of the closure the
    * client does not have in flight, drawn one by one until none is left or a refusal stops the
    * client. A refusal of the job alone leaves it out and goes on. Every draw advances the
    * generator, also one that was refused; only an admitted one is recorded in the pool.
    */
  private def assignJobs[F[_]: Monad](
      transactions: FetchTransactions[F, R, P],
      client: ClientRef[P],
      now: MonotonicTime,
      selected: FetchSelection,
      point: EbPoint,
      jobs: LeiosJobPool,
      pass: Pass[P]
  ): F[Pass[P]] =
    val out = pass.outstanding
    val inFlight = out.requestedJobs
      .get(client.peer)
      .flatMap(_.get(point))
      .fold(SortedSet.empty[Int])(_.toSortedSet)
    Picking(jobs, out.prng, inFlight, SortedSet.empty, Vector.empty[FetchObservation[P]])
      .tailRecM[F, Pass[P]](picking =>
        picking.jobs.pickLeastRequestedExcept(picking.prng, picking.excluded) match
          case None => pass.picked(client.peer, point, picking).asRight[Picking[P]].pure[F]
          case Some((id, job, taken, prng)) =>
            val work = Work.Job(point, id)
            val drawn = picking.copy(prng = prng, excluded = picking.excluded + id.toInt)
            val request = FetchRequest.Transactions(point, NonEmptyMap.one(id.toInt, job))
            admit(transactions, client, now, Some(selected), request).map {
              case Right(observations) =>
                drawn
                  .copy(
                    jobs = taken,
                    picked = picking.picked + id.toInt,
                    observations = picking.observations ++ observations
                  )
                  .asLeft[Pass[P]]
              case Left(reason) if stopOf(work, reason).isDefined =>
                pass
                  .picked(client.peer, point, drawn)
                  .refused(client, work, reason)
                  .asRight[Picking[P]]
              case Left(_) => drawn.asLeft[Pass[P]]
            }
      )

  /** `admitObserved` (`Decision.hs:894-931` at ee9649b0): one transaction that admits the request
    * and captures what it reports, or says why not.
    */
  private def admit[F[_]](
      transactions: FetchTransactions[F, R, P],
      client: ClientRef[P],
      now: MonotonicTime,
      selected: Option[FetchSelection],
      request: FetchRequest
  ): F[Either[AdmissionRejection, Vector[FetchObservation[P]]]] =
    transactions.withRoundTrips(admitObserved[Transact](client, now, _, selected, request))

  private def admitObserved[G[_]: Monad: Facts](
      client: ClientRef[P],
      now: MonotonicTime,
      sampled: R => Option[RttObservation],
      selected: Option[FetchSelection],
      request: FetchRequest
  )(using
      Raise[G, RuntimeError],
      Ask[G, RuntimeEnv]
  ): G[Either[AdmissionRejection, Vector[FetchObservation[P]]]] =
    for
      env <- Ask[G, RuntimeEnv].ask
      before <- Stateful[G, RuntimeState[R, P]].get
      result <- runtime.enqueueRequest[G](client, now, sampled, request)
      after <- Stateful[G, RuntimeState[R, P]].get
    yield result.map(key =>
      val summary = RequestSummary.of(key, request)
      val admitted = after.attempts
        .get(key)
        .map(attempt =>
          FetchObservation.Admitted(
            key,
            summary,
            env.config.serviceRate,
            attempt.clock.snapshot,
            now,
            UsageSummary.of(env.config, key.peer, after),
            selected
          )
        )
      val hedge = hedgeCause(before, RuntimeState.workOf(request))
        .map(FetchObservation.HedgeOpened(key, summary, _))
      admitted.toVector ++ hedge
    )

  /** Why the work, which the facts before its admission hold copies of, got another: none for its
    * first (`Decision.hs:908-925` at ee9649b0). A copy beside one of a peer that is not blocked was
    * admitted for that peer's body score alone (approved deviation, #1968).
    */
  private def hedgeCause(before: RuntimeState[R, P], work: Work[EbPoint]): Option[HedgeCause] =
    before.workOwners(work) match
      case Nil => None
      case owners if owners.forall(key => before.blocked(key.peer)) =>
        val allExpired =
          owners.forall(before.attempts.get(_).exists(_.clock.expiry == Expiry.Fired))
        Some(if allExpired then HedgeCause.OwnHeadExpiry else HedgeCause.BlockedFollower)
      case _ => Some(HedgeCause.ChargedBodySource)

  /** The end of a pass (`Decision.hs:791-804` at ee9649b0), one transaction: the coordinator is
    * woken once if work a client was kept free for needs it no more, as another source took it, so
    * that the client's credit is offered again; a pass that changes nothing wakes nobody. Then each
    * client's change of pressure.
    */
  private def conclude[G[_]: Monad: Facts](peers: Vector[P], pass: Pass[P])(using
      Ask[G, RuntimeEnv],
      Tell[G, RuntimeNotice]
  ): G[Vector[FetchObservation[P]]] =
    for
      env <- Ask[G, RuntimeEnv].ask
      facts <- Stateful[G, RuntimeState[R, P]].get
      reconsider = pass.stops.exists((client, stops) =>
        stops.barrier.exists(work =>
          facts.liveSession(client).isDefined &&
            !(pass.outstanding.stillNeeds(work) && facts.workEligible(work))
        )
      )
      _ <- Tell[G, RuntimeNotice].tell(RuntimeNotice.Notify).whenA(reconsider)
      changes <- peers.flatTraverse(peer =>
        pressureChange[G](env.config, peer, pass.pressure.getOrElse(peer, SortedSet.empty))
      )
    yield changes

  /** `pressureChange` (`Trace/Policy.hs:117-141` at ee9649b0): the limits are kept in the peer's
    * session, and reported, if they are not those kept there.
    */
  private def pressureChange[G[_]: Monad: Facts](
      config: FetchConfig,
      peer: P,
      limits: SortedSet[FetchLimit]
  ): G[Vector[FetchObservation[P]]] =
    Stateful[G, RuntimeState[R, P]].get.flatMap(facts =>
      facts.sessions.get(peer).filter(_.pressure != limits) match
        case None => Vector.empty[FetchObservation[P]].pure[G]
        case Some(session) =>
          Stateful[G, RuntimeState[R, P]]
            .set(
              facts
                .copy(sessions = facts.sessions.updated(peer, session.copy(pressure = limits)))
            )
            .as(
              Vector(
                FetchObservation.PressureChanged(
                  ClientRef(peer, session.invocation),
                  limits,
                  UsageSummary.of(config, peer, facts)
                )
              )
            )
    )

object FetchDecision:
  /** `fetchPriorityTiers` (`Decision.hs:706-725` at ee9649b0), in the order they are fetched: the
    * points a verified certificate names, oldest first, as no block certifying one can be selected
    * until the node holds its closure; then those still worth voting on, oldest first; then the
    * rest, freshest first. While the horizon is unknown every uncertified point is in the second
    * tier. A point is stale if its slot plus the window is before the current slot, the sum not
    * wrapping at the greatest slot. The sorts are stable, over the order the offers are given in.
    */
  def priorityTiers[V](
      horizon: Option[LeiosVotingHorizon],
      offers: Vector[(EbPoint, ElectionFocus, V)]
  ): (Vector[V], Vector[V], Vector[V]) =
    def slotOf(offer: (EbPoint, ElectionFocus, V)): BigInt = offer._1.slot.toBigInt
    def stale(slot: BigInt): Boolean =
      horizon.exists(h => slot + h.window.toBigInt < h.current.toBigInt)
    val (certified, uncertified) = offers.partition((_, focus, _) =>
      focus match
        case ElectionFocus.Certified(_) => true
        case ElectionFocus.Announced(_) => false
    )
    val (low, high) = uncertified.partition(offer => stale(slotOf(offer)))
    (
      certified.sortBy(slotOf).map(_._3),
      high.sortBy(slotOf).map(_._3),
      low.sortBy(slotOf)(using Ordering[BigInt].reverse).map(_._3)
    )

  /** When each registered peer first offered each closure (`ClosureOfferTimes`,
    * `Decision.hs:1011-1013` at ee9649b0). A source without a time stays eligible.
    */
  type ClosureOfferTimes[P] = Map[P, Map[EbPoint, MonotonicTime]]

  /** `orderedClosureSources` (`Decision.hs:1015-1035` at ee9649b0): the scored peers that offer the
    * closure, those that stalled least first, then the earliest to offer it, those with no time
    * last, then by registration.
    */
  def closureSources[P: Order](
      point: EbPoint,
      scores: Map[P, Score],
      times: ClosureOfferTimes[P],
      offers: Map[P, Map[EbPoint, PeerOffer]]
  ): Vector[(P, Score)] =
    scores.toVector
      .filter((peer, _) => offers.get(peer).flatMap(_.get(point)).exists(_.offered.offersClosure))
      .map((peer, score) => (score, times.get(peer).flatMap(_.get(point)), peer))
      .sortBy((score, at, peer) => (score, at.isEmpty, at, peer))(using
        Order[(Score, Boolean, Option[MonotonicTime], P)].toOrdering
      )
      .map((score, _, peer) => (peer, score))

  /** The sessions a body is asked of, in order: the least body score first, then by peer. The
    * reference asks them by peer alone (`Decision.hs:808-815` at ee9649b0), which is this order
    * while no peer has a body score (approved deviation, decisions register, 2026-12-25, #1968).
    */
  def bodySources[R, P: Order](
      sessions: SortedMap[P, Session[R, P]],
      now: MonotonicTime
  ): Vector[(P, Session[R, P])] =
    sessions.toVector.sortBy((peer, session) => (session.bodyScore(now), peer))(using
      Order[(Score, P)].toOrdering
    )

  /** `orderedOffers` (`Decision.hs:883-892` at ee9649b0): the tracked points some election focuses,
    * one tier after the other.
    */
  private def pointsInOrder[P](
      horizon: Option[LeiosVotingHorizon],
      outstanding: FetchOutstanding[P]
  ): Vector[EbPoint] =
    val focused = outstanding.ebState.keys.toVector
      .flatMap(point => outstanding.pointFocus(point).map(focus => (point, focus, point)))
    val (certified, high, low) = priorityTiers(horizon, focused)
    certified ++ high ++ low

  private def bodySize(offered: OfferedHalves) = offered match
    case OfferedHalves.Body(size)           => Some(size)
    case OfferedHalves.BodyAndClosure(size) => Some(size)
    case OfferedHalves.Closure              => None

  /** What a refusal keeps a client from for the rest of the pass (`AssignmentStop`,
    * `Decision.hs:737-743` at ee9649b0).
    */
  private enum AssignmentStop:
    case Source
    case Bodies

    /** Any more transactions: this work waits for the credit they would take. */
    case Transactions(work: Work[EbPoint])

  /** `assignmentStop` (`Decision.hs:758-768` at ee9649b0): only a refusal for want of room at the
    * peer stops it. Work that is not eligible, or could never fit, keeps nothing else out.
    */
  private def stopOf(work: Work[EbPoint], reason: AdmissionRejection): Option[AssignmentStop] =
    import AdmissionRejection.*
    reason match
      case SourceClosed | SourceBlocked                          => Some(AssignmentStop.Source)
      case ReservationRejected(AdmissionError.RequestCountLimit) => Some(AssignmentStop.Source)
      case ReservationRejected(AdmissionError.BodyCountLimit)    => Some(AssignmentStop.Bodies)
      case ReservationRejected(AdmissionError.TransactionCreditLimit) =>
        Some(AssignmentStop.Transactions(work))
      case ReservationRejected(
            AdmissionError.DuplicateAttempt | AdmissionError.SamePeerCopy |
            AdmissionError.RequestExceedsCredit
          ) | WorkIneligible | ProtocolInvalid =>
        None

  /** `admissionPressure` (`Decision.hs:933-941` at ee9649b0): the limit that refused the work. */
  private def limitOf(reason: AdmissionRejection): Option[FetchLimit] = reason match
    case AdmissionRejection.ReservationRejected(limit) =>
      limit match
        case AdmissionError.RequestCountLimit      => Some(FetchLimit.CommandCount)
        case AdmissionError.BodyCountLimit         => Some(FetchLimit.BodyCount)
        case AdmissionError.TransactionCreditLimit => Some(FetchLimit.TransactionCredit)
        case AdmissionError.DuplicateAttempt | AdmissionError.SamePeerCopy |
            AdmissionError.RequestExceedsCredit =>
          None
    case AdmissionRejection.SourceClosed | AdmissionRejection.SourceBlocked |
        AdmissionRejection.WorkIneligible | AdmissionRejection.ProtocolInvalid =>
      None

  /** The kinds of request a client is given no more of in a pass, beside its barrier. */
  private enum StoppedKinds derives CanEqual:
    case NoKind, Bodies, Every

  /** What the refusals so far keep one client from (`SourceStops`, `Decision.hs:745-756` at
    * ee9649b0).
    *
    * @param barrier
    *   the first work that waits for transaction credit: no later job may take it
    */
  private final case class SourceStops(kinds: StoppedKinds, barrier: Option[Work[EbPoint]]):
    def admitsBodies: Boolean = kinds == StoppedKinds.NoKind
    def admitsTransactions: Boolean = kinds != StoppedKinds.Every && barrier.isEmpty

    def after(stop: AssignmentStop): SourceStops = stop match
      case AssignmentStop.Source             => copy(kinds = StoppedKinds.Every)
      case AssignmentStop.Bodies             => copy(kinds = StoppedKinds.Bodies)
      case AssignmentStop.Transactions(work) => copy(barrier = Some(work))

  private object SourceStops:
    val none: SourceStops = SourceStops(StoppedKinds.NoKind, None)

  /** The jobs of one closure being given to one client: the pool with those admitted, the
    * generator, what is not to be drawn, and the ids admitted with what they report.
    */
  private final case class Picking[P](
      jobs: LeiosJobPool,
      prng: StdGen,
      excluded: SortedSet[Int],
      picked: SortedSet[Int],
      observations: Vector[FetchObservation[P]]
  )

  /** A pass so far: the outstanding state, the reports in order, and by client the limits met and
    * the stops.
    */
  private final case class Pass[P](
      outstanding: FetchOutstanding[P],
      observations: Vector[FetchObservation[P]],
      pressure: SortedMap[P, SortedSet[FetchLimit]],
      stops: SortedMap[ClientRef[P], SourceStops]
  ):
    def stopsOf(client: ClientRef[P]): SourceStops = stops.getOrElse(client, SourceStops.none)

    def observed(more: Vector[FetchObservation[P]]): Pass[P] =
      copy(observations = observations ++ more)

    def refused(client: ClientRef[P], work: Work[EbPoint], reason: AdmissionRejection): Pass[P] =
      copy(
        pressure = limitOf(reason).fold(pressure)(limit =>
          pressure.updatedWith(client.peer)(met =>
            Some(met.getOrElse(SortedSet.empty[FetchLimit]) + limit)
          )
        ),
        stops = stopOf(work, reason)
          .fold(stops)(stop => stops.updated(client, stopsOf(client).after(stop)))
      )

    /** The jobs admitted are in flight from the peer, and the generator is where the draws left it.
      */
    def picked(peer: P, point: EbPoint, picking: Picking[P]): Pass[P] =
      val held = outstanding.requestedJobs
        .getOrElse(peer, SortedMap.empty[EbPoint, NonEmptySet[Int]])
      val recorded = NonEmptySet
        .fromSet(picking.picked)
        .fold(outstanding)(ids =>
          outstanding.copy(
            ebState = outstanding.ebState.updatedWith(point)(
              _.map(_.copy(progress = EbProgress.BodyAcquired(picking.jobs)))
            ),
            requestedJobs = outstanding.requestedJobs
              .updated(peer, held.updated(point, held.get(point).fold(ids)(_ | ids)))
          )
        )
      copy(
        outstanding = recorded.copy(prng = picking.prng),
        observations = observations ++ picking.observations
      )

  private object Pass:
    def start[P](outstanding: FetchOutstanding[P])(using
        Ordering[P],
        Ordering[ClientRef[P]]
    ): Pass[P] = Pass(outstanding, Vector.empty, SortedMap.empty, SortedMap.empty)
