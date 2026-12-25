// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios.fetch

import cats.{Monad, Order}
import cats.data.{ReaderWriterState, ReaderWriterStateT}
import cats.mtl.{Ask, Handle, Raise, Stateful, Tell}
import cats.syntax.all.*
import scala.annotation.tailrec
import scala.collection.immutable.Queue
import xyz.kd5ujc.scarab.consensus.leios.IsBigLedgerPeer
import xyz.kd5ujc.scarab.protocol.EbPoint

/** The transitions of the facts the clients and the coordinator share (ouroboros-consensus ee9649b0
  * `MiniProtocol/LeiosFetch/Runtime.hs`), each a program over the [[RuntimeState]] for what is one
  * transaction there. The capabilities say what a transition does: one that may notify the
  * coordinator tells a [[RuntimeNotice]], one that may fail raises a [[RuntimeError]], and one that
  * reads the configuration or whether the runtime is closing asks for the [[RuntimeEnv]]. A
  * transition without `Tell` never notifies, as the reference's `enqueueRequest`, `commitRequest`
  * and `claimUseful` do not. A raised error leaves the state as it was, as `throwSTM` does.
  *
  * `R` is how a session's connection round trip is read: kept here, and read only by what an
  * admission is given for it.
  */
final class FetchRuntime[R, P: Order]:
  type State = RuntimeState[R, P]
  type Facts[G[_]] = Stateful[G, State]
  type Notices[G[_]] = Tell[G, RuntimeNotice]
  type Faults[G[_]] = Raise[G, RuntimeError]
  type Env[G[_]] = Ask[G, RuntimeEnv]

  private def facts[G[_]: Facts]: G[State] = Stateful[G, State].get
  private def change[G[_]: Facts](f: State => State): G[Unit] = Stateful[G, State].modify(f)
  private def wake[G[_]: Notices]: G[Unit] = Tell[G, RuntimeNotice].tell(RuntimeNotice.Notify)
  private def wakeIf[G[_]: Monad: Notices](changed: Boolean): G[Unit] = wake.whenA(changed)
  private def fail[G[_]: Faults, A](error: RuntimeError): G[A] = Raise[G, RuntimeError].raise(error)
  private def refuse[G[_]: Monad](
      reason: AdmissionRejection
  ): G[Either[AdmissionRejection, AttemptKey[P]]] =
    reason.asLeft[AttemptKey[P]].pure[G]

  /** `openClient` (`Runtime.hs:215-250` at ee9649b0): a session for the peer, under the next
    * invocation; refused while the runtime closes or the peer has one.
    */
  def openClient[G[_]: Monad: Facts: Notices: Faults: Env](
      peer: P,
      peerSize: IsBigLedgerPeer,
      roundTrips: R
  ): G[ClientRef[P]] =
    for
      env <- Ask[G, RuntimeEnv].ask
      _ <- fail[G, Unit](RuntimeError.ClientClosed).whenA(env.admission == Admission.Closing)
      st <- facts
      _ <- fail[G, Unit](RuntimeError.SessionExists).whenA(st.sessions.contains(peer))
      invocation = st.nextInvocation
      _ <- change[G](
        _.copy(
          sessions = st.sessions.updated(peer, Session.opened(invocation, peerSize, roundTrips)),
          nextInvocation = invocation.next
        )
      )
      _ <- wake
    yield ClientRef(peer, invocation)

  /** `closePeer` (`Runtime.hs:256-270` at ee9649b0): the peer's session, requests and leases go
    * together, if it has a session; the coordinator is woken either way. Pending owners stay.
    */
  def closePeer[G[_]: Monad: Facts: Notices](peer: P): G[Unit] =
    change[G](st =>
      if st.sessions.contains(peer) then
        st.copy(
          sessions = st.sessions - peer,
          attempts = st.attempts.filterNot((key, _) => key.peer === peer),
          ledger = st.ledger.removePeer(peer)
        )
      else st
    ) >> wake

  /** `closeClient` (`Runtime.hs:789-794` at ee9649b0): closes the peer only if this client is its
    * live one.
    */
  def closeClient[G[_]: Monad: Facts: Notices](client: ClientRef[P]): G[Unit] =
    facts.flatMap(st => closePeer(client.peer).whenA(st.liveSession(client).isDefined))

  /** `enqueueRequest` (`Runtime.hs:314-366` at ee9649b0): the request admitted, leased and queued
    * for the client, or the reason it is not; nothing changes on a refusal. `sampled` is what a
    * session's round-trip reader gives in this transaction: read, as the reference reads it, only
    * once the request has its lease, so that a refusal does not depend on it.
    */
  def enqueueRequest[G[_]: Monad: Facts: Faults: Env](
      client: ClientRef[P],
      now: MonotonicTime,
      sampled: R => Option[RttObservation],
      request: FetchRequest
  ): G[Either[AdmissionRejection, AttemptKey[P]]] =
    for
      env <- Ask[G, RuntimeEnv].ask
      st <- facts
      admitted <- (env.admission, st.liveSession(client)) match
        case (Admission.Open, Some(session)) =>
          admit(env.config, st, client.peer, session, now, sampled, request)
        case _ => refuse[G](AdmissionRejection.SourceClosed)
    yield admitted

  private def admit[G[_]: Monad: Facts: Faults](
      config: FetchConfig,
      st: State,
      peer: P,
      session: Session[R, P],
      now: MonotonicTime,
      sampled: R => Option[RttObservation],
      request: FetchRequest
  ): G[Either[AdmissionRejection, AttemptKey[P]]] =
    val work = RuntimeState.workOf(request)
    val bytes = RuntimeState.bytesOf(request)
    val key = AttemptKey(peer, session.invocation, session.nextOrdinal)
    (session.nextOrdinal.next, request) match
      case (None, _) => fail(RuntimeError.OrdinalExhausted)
      case (_, FetchRequest.Transactions(_, jobs)) if jobs.length != 1 =>
        fail(RuntimeError.InvalidRequestGeometry)
      case (_, FetchRequest.Transactions(_, _))
          if bytes > FetchConfig.MaxLeiosTxsRequestBytesSize =>
        refuse[G](AdmissionRejection.ProtocolInvalid)
      case _ if st.blocked(peer) => refuse[G](AdmissionRejection.SourceBlocked)
      case _ if !st.workEligibleFor(session, work, now) =>
        refuse[G](AdmissionRejection.WorkIneligible)
      case (Some(following), _) =>
        st.ledger.reserve(config, session.peerSize, key, Lease(work, bytes)) match
          case Left(reason) => refuse[G](AdmissionRejection.ReservationRejected(reason))
          case Right(leased) =>
            val sample = sampled(session.roundTrips)
            val clock = RequestClock.of(TimingSnapshot.of(config, now, sample, bytes))
            val attempt =
              Attempt(request, work, clock, Commitment.Uncommitted, Settlement.Open)
            change[G](
              _.copy(
                sessions = st.sessions.updated(
                  peer,
                  session.copy(
                    nextOrdinal = following,
                    queued = session.queued.enqueue(key.command)
                  )
                ),
                attempts = st.attempts.updated(key, attempt),
                ledger = leased
              )
            ).as(key.asRight[AdmissionRejection])

  /** `takeRequest` (`Runtime.hs:372-386` at ee9649b0): the client's next admitted request, its
    * stale keys dropped from the queue; none, with nothing written, if the queue is empty.
    */
  def takeRequest[G[_]: Monad: Facts: Faults](
      client: ClientRef[P]
  ): G[Option[(AttemptKey[P], FetchRequest)]] =
    facts.flatMap(st =>
      st.liveSession(client) match
        case None                                    => fail(RuntimeError.ClientClosed)
        case Some(session) if session.queued.isEmpty => none[(AttemptKey[P], FetchRequest)].pure[G]
        case Some(session) =>
          val (rest, next) = firstLive(st, client.peer, session.queued)
          change[G](
            _.copy(sessions = st.sessions.updated(client.peer, session.copy(queued = rest)))
          )
            .as(next)
    )

  @tailrec
  private def firstLive(
      st: State,
      peer: P,
      queued: Queue[CommandKey]
  ): (Queue[CommandKey], Option[(AttemptKey[P], FetchRequest)]) =
    queued.dequeueOption match
      case None => (Queue.empty, None)
      case Some((command, rest)) =>
        val key = AttemptKey(peer, command.invocation, command.ordinal)
        st.attempts.get(key) match
          case Some(attempt) => (rest, Some((key, attempt.request)))
          case None          => firstLive(st, peer, rest)

  /** `commitRequest` (`Runtime.hs:392-413` at ee9649b0): the request goes to the wire if the client
    * is live, the runtime open, the point not forged here, the lease held and the request not
    * committed already. It sets no deadline and wakes nobody.
    */
  def commitRequest[G[_]: Monad: Facts: Env](client: ClientRef[P], key: AttemptKey[P]): G[Boolean] =
    for
      env <- Ask[G, RuntimeEnv].ask
      st <- facts
      committed <- (st.liveSession(client), st.attempts.get(key)) match
        case (Some(session), Some(attempt))
            if env.admission == Admission.Open &&
              !st.localForges.contains(attempt.work.point) &&
              st.ledger.leases.contains(key) &&
              attempt.commitment == Commitment.Uncommitted =>
          change[G](
            _.copy(
              sessions = st.sessions.updated(
                client.peer,
                session.copy(
                  wireQueue = session.wireQueue.enqueue(key),
                  sendQueue = session.sendQueue.enqueue(key)
                )
              ),
              attempts = st.attempts.updated(key, attempt.copy(commitment = Commitment.Committed))
            )
          ).as(true)
        case _ => false.pure[G]
    yield committed

  /** `observeSend` (`Runtime.hs:420-446` at ee9649b0): the send of the client's oldest unsent
    * request returned, behind another reply still due or not; its head may now run.
    */
  def observeSend[G[_]: Monad: Facts: Notices](client: ClientRef[P], at: MonotonicTime): G[Unit] =
    facts.flatMap(st =>
      st.liveSession(client)
        .flatMap(session => session.sendQueue.dequeueOption.tupleLeft(session)) match
        case Some((session, (key, rest))) =>
          val continuous = session.wireQueue.exists(other =>
            other != key && other.peer === key.peer && other.invocation === key.invocation &&
              st.attempts
                .get(other)
                .exists(a =>
                  a.commitment == Commitment.Committed && a.settlement == Settlement.Open &&
                    a.clock.receipt.isEmpty
                )
          )
          val pipelining = if continuous then Pipelining.Continuous else Pipelining.Interrupted
          val next = st.copy(
            sessions = st.sessions.updated(client.peer, session.copy(sendQueue = rest)),
            attempts = st.attempts.updatedWith(key)(
              _.flatMap(a => retained(a.copy(clock = a.clock.sent(at, pipelining))))
            )
          )
          change[G](_ => activateHead(client.peer, next)) >> wake
        case None => Monad[G].unit
    )

  /** `installReceiver` (`Runtime.hs:451-460` at ee9649b0). */
  def installReceiver[G[_]: Monad: Facts: Faults](
      client: ClientRef[P],
      key: AttemptKey[P]
  ): G[Unit] =
    facts.flatMap(st =>
      st.liveSession(client) match
        case Some(session) if st.attempts.contains(key) =>
          change[G](
            _.copy(sessions = st.sessions.updated(client.peer, session.copy(receiver = Some(key))))
          )
        case _ => fail(RuntimeError.ClientClosed)
    )

  /** `receiverAttempt` (`Runtime.hs:465-470` at ee9649b0). */
  def receiverAttempt[G[_]: Monad: Facts: Faults](
      client: ClientRef[P]
  ): G[(AttemptKey[P], Attempt)] =
    facts.flatMap(st =>
      st.liveSession(client)
        .flatMap(_.receiver)
        .flatMap(key => st.attempts.get(key).tupleLeft(key)) match
        case Some(found) => found.pure[G]
        case None        => fail(RuntimeError.ClientClosed)
    )

  /** `publishInput` (`Runtime.hs:476-485` at ee9649b0): wakes the coordinator only when the input
    * is no longer being published.
    */
  def publishInput[G[_]: Monad: Facts: Notices](
      client: ClientRef[P],
      input: InputPublication
  ): G[Unit] =
    facts.flatMap(st =>
      st.liveSession(client) match
        case Some(session) if session.input != input =>
          change[G](
            _.copy(sessions = st.sessions.updated(client.peer, session.copy(input = input)))
          ) >> wakeIf(input == InputPublication.Waiting)
        case _ => Monad[G].unit
    )

  /** `completeWire` (`Runtime.hs:491-507` at ee9649b0): the reply's last byte was read at `at`; its
    * handler now holds the peer's queue.
    */
  def completeWire[G[_]: Monad: Facts: Notices](
      client: ClientRef[P],
      key: AttemptKey[P],
      at: MonotonicTime
  ): G[Unit] =
    facts.flatMap(st =>
      (st.liveSession(client), st.attempts.get(key)) match
        case (Some(session), Some(attempt)) =>
          change[G](
            _.copy(
              sessions = st.sessions.updated(
                client.peer,
                session.copy(
                  localHandler = LocalHandler.Busy,
                  input = InputPublication.Waiting,
                  previousReceipt = Some(at)
                )
              ),
              attempts = st.attempts.updated(key, attempt.copy(clock = attempt.clock.received(at)))
            )
          ) >> wake
        case _ => Monad[G].unit
    )

  /** `finishHandler` (`Runtime.hs:514-541` at ee9649b0): the credit left is released, an unaccepted
    * claim cleared, and the request leaves the reply queue, whose next head may run.
    */
  def finishHandler[G[_]: Monad: Facts: Notices](
      client: ClientRef[P],
      key: AttemptKey[P],
      work: Work[EbPoint],
      at: MonotonicTime
  ): G[Unit] =
    releaseAttempt(key) >> clearUnsubmitted(key, work) >> facts.flatMap(st =>
      st.liveSession(client) match
        case Some(session) =>
          val next = st.copy(
            sessions = st.sessions.updated(
              client.peer,
              session.copy(
                receiver = None,
                localHandler = LocalHandler.Free,
                input = InputPublication.Waiting,
                receiverReady = Some(at),
                wireQueue = session.wireQueue.filterNot(_ == key)
              )
            ),
            attempts = st.attempts.updatedWith(key)(
              _.flatMap(a => retained(a.copy(settlement = Settlement.Settled)))
            )
          )
          change[G](_ => activateHead(client.peer, next)) >> wake
        case None => Monad[G].unit
    )

  /** `retainAttempt` (`Runtime.hs:545-548` at ee9649b0): a settled request whose send returned is
    * done with.
    */
  private def retained(attempt: Attempt): Option[Attempt] =
    (attempt.settlement, attempt.clock.sendReturn) match
      case (Settlement.Settled, Some(_)) => None
      case _                             => Some(attempt)

  /** `claimUseful` (`Runtime.hs:550-561` at ee9649b0): the request, holding its lease, becomes the
    * owner of its work's writing, if nobody is. It wakes nobody.
    */
  def claimUseful[G[_]: Monad: Facts](key: AttemptKey[P]): G[Boolean] =
    facts.flatMap(st =>
      st.attempts.get(key) match
        case Some(attempt)
            if st.ledger.leases.contains(key) && !st.pending.contains(attempt.work) =>
          change[G](
            _.copy(pending =
              st.pending.updated(
                attempt.work,
                PendingClaim(PendingOwner.Network(key), Acceptance.Submitting)
              )
            )
          ).as(true)
        case _ => false.pure[G]
    )

  /** `acceptReply` (`Runtime.hs:567-572` at ee9649b0): the writer accepted the reply; its credit is
    * released and its claim, if it holds one, accepted.
    */
  def acceptReply[G[_]: Monad: Facts: Notices](key: AttemptKey[P], work: Work[EbPoint]): G[Unit] =
    releaseAttempt(key) >> modifyPending(
      work,
      PendingOwner.Network(key),
      _ => Some(Acceptance.Accepted)
    ).void

  /** `clearUnsubmitted` (`Runtime.hs:577-583` at ee9649b0): the request's claim goes unless it was
    * accepted.
    */
  def clearUnsubmitted[G[_]: Monad: Facts: Notices](
      key: AttemptKey[P],
      work: Work[EbPoint]
  ): G[Unit] =
    modifyPending(
      work,
      PendingOwner.Network(key),
      {
        case Acceptance.Accepted   => Some(Acceptance.Accepted)
        case Acceptance.Submitting => None
      }
    ).flatMap(wakeIf(_))

  /** `settleReceipt` (`Runtime.hs:589-594` at ee9649b0): the receipt of the request is done, and
    * its claim goes.
    */
  def settleReceipt[G[_]: Monad: Facts: Notices](key: AttemptKey[P], work: Work[EbPoint]): G[Unit] =
    modifyPending(work, PendingOwner.Network(key), _ => None).flatMap(wakeIf(_))

  /** `modifyPending` (`Runtime.hs:599-617` at ee9649b0): the claim of the work, if `owner` holds
    * it, changed or removed; whether it changed.
    */
  private def modifyPending[G[_]: Monad: Facts](
      work: Work[EbPoint],
      owner: PendingOwner[P],
      update: Acceptance => Option[Acceptance]
  ): G[Boolean] =
    facts.flatMap(st =>
      st.pending.get(work) match
        case Some(claim) if claim.owner == owner =>
          update(claim.acceptance) match
            case None => change[G](_.copy(pending = st.pending - work)).as(true)
            case Some(next) if next != claim.acceptance =>
              change[G](_.copy(pending = st.pending.updated(work, claim.copy(acceptance = next))))
                .as(true)
            case Some(_) => false.pure[G]
        case _ => false.pure[G]
    )

  /** `releaseAttempt` (`Runtime.hs:625-631` at ee9649b0): the request's credit, once; a release of
    * none changes nothing and wakes nobody.
    */
  def releaseAttempt[G[_]: Monad: Facts: Notices](key: AttemptKey[P]): G[Unit] =
    facts.flatMap(st =>
      st.ledger.release(key) match
        case Some(leased) => change[G](_.copy(ledger = leased)) >> wake
        case None         => Monad[G].unit
    )

  /** `discardAttempt` (`Runtime.hs:766-784` at ee9649b0): an uncommitted request, its lease and its
    * queue entry go.
    */
  def discardAttempt[G[_]: Monad: Facts: Notices](key: AttemptKey[P]): G[Unit] =
    facts.flatMap(st =>
      st.attempts.get(key) match
        case Some(attempt) if attempt.commitment == Commitment.Uncommitted =>
          val sessions = st.sessions.get(key.peer) match
            case Some(session) if session.invocation === key.invocation =>
              st.sessions.updated(
                key.peer,
                session.copy(queued = session.queued.filterNot(_ == key.command))
              )
            case _ => st.sessions
          change[G](
            _.copy(
              sessions = sessions,
              attempts = st.attempts - key,
              ledger = st.ledger.release(key).getOrElse(st.ledger)
            )
          ) >> wake
        case _ => Monad[G].unit
    )

  /** `expireHeadsObserved` (`Runtime.hs:670-711` at ee9649b0): every head overdue at `now` is
    * marked so, once, and a still `needed` transaction job of nobody else's charges its peer's
    * closure score; the charges, in peer order. A body head on the same conditions charges its
    * peer's body score, where the reference charges nothing (approved deviation, decisions
    * register, 2026-12-25, #1968).
    */
  def expireHeads[G[_]: Monad: Facts](
      now: MonotonicTime,
      needed: Work[EbPoint] => Boolean
  ): G[List[PenaltyCharge[P]]] =
    facts.flatMap(st =>
      val (expired, charges) =
        st.sessions.foldLeft((st, List.empty[PenaltyCharge[P]])) {
          case ((acc, reports), (peer, session)) =>
            session.wireQueue.headOption
              .filterNot(_ => session.protectsHead)
              .flatMap(key => acc.attempts.get(key).tupleLeft(key)) match
              case None => (acc, reports)
              case Some((key, attempt)) =>
                val (fired, clock) =
                  attempt.clock.expire(now).fold((false, attempt.clock))(fired => (true, fired))
                val work = attempt.work
                val charged = fired && needed(work) && !acc.localForges.contains(work.point) &&
                  !acc.pending.contains(work)
                val clocked =
                  acc.copy(attempts = acc.attempts.updated(key, attempt.copy(clock = clock)))
                // The charge and its report are worked out only for a head that earns one.
                if charged then
                  val previous = session.penaltyOf(work)
                  val following = previous.charge(now)
                  val captured = PenaltyCharge(
                    key,
                    attempt.work,
                    RuntimeState.bytesOf(attempt.request),
                    now,
                    previous.snapshot,
                    previous.effectiveScore(now),
                    following.snapshot
                  )
                  (
                    clocked.copy(sessions =
                      clocked.sessions.updatedWith(peer)(_.map(_.withPenaltyOf(work, following)))
                    ),
                    captured :: reports
                  )
                else (clocked, reports)
        }
      change[G](_ => expired).as(charges.reverse)
    )

  /** `claimLocalForge` (`Runtime.hs:805-810` at ee9649b0): wakes the coordinator only on a change.
    */
  def claimLocalForge[G[_]: Monad: Facts: Notices](point: EbPoint): G[Unit] =
    facts.flatMap(st =>
      change[G](_.copy(localForges = st.localForges + point))
        .whenA(!st.localForges.contains(point)) >> wakeIf(!st.localForges.contains(point))
    )

  /** `releaseLocalForge` (`Runtime.hs:816-821` at ee9649b0): wakes the coordinator only on a
    * change.
    */
  def releaseLocalForge[G[_]: Monad: Facts: Notices](point: EbPoint): G[Unit] =
    facts.flatMap(st =>
      change[G](_.copy(localForges = st.localForges - point))
        .whenA(st.localForges.contains(point)) >> wakeIf(st.localForges.contains(point))
    )

  /** The forge claims all go when the node's fetch workers end, as the kernel writes the facts
    * directly there (`withLeiosFetchWorkers`, `Kernel.hs:656` at ee9649b0): no coordinator is
    * woken, and nothing is written when there are none.
    */
  def clearLocalForges[G[_]: Monad: Facts]: G[Unit] =
    facts.flatMap(st =>
      change[G](_.copy(localForges = st.localForges.empty)).whenA(st.localForges.nonEmpty)
    )

  /** `transferBodyClaim` (`Runtime.hs:827-842` at ee9649b0): the request's unaccepted claim of a
    * body goes to a new local owner, whose token is returned.
    */
  def transferBodyClaim[G[_]: Monad: Facts: Notices](key: AttemptKey[P]): G[Option[LocalToken]] =
    facts.flatMap(st =>
      st.attempts.get(key).map(_.work) match
        case Some(work @ Work.Body(_))
            if st.pending.get(work) ==
              Some(PendingClaim(PendingOwner.Network(key), Acceptance.Submitting)) =>
          val token = st.nextLocalOwner
          change[G](
            _.copy(
              pending = st.pending
                .updated(work, PendingClaim(PendingOwner.Local(token), Acceptance.Submitting)),
              nextLocalOwner = token.next
            )
          ) >> wake.as(Some(token))
        case _ => none[LocalToken].pure[G]
    )

  /** `settleLocalBody` (`Runtime.hs:847-851` at ee9649b0): the local owner's claim goes, if it
    * still holds it.
    */
  def settleLocalBody[G[_]: Monad: Facts: Notices](point: EbPoint, token: LocalToken): G[Unit] =
    modifyPending(Work.Body(point), PendingOwner.Local(token), _ => None).flatMap(wakeIf(_))

  /** `activateHead` (`Runtime.hs:741-754` at ee9649b0): the head's clock gets what was known when
    * it became the head, if no handler holds the queue; a second time changes nothing.
    */
  private def activateHead(peer: P, st: State): State =
    st.sessions.get(peer) match
      case Some(session) if session.localHandler == LocalHandler.Free =>
        session.wireQueue.headOption.fold(st)(key =>
          st.copy(attempts =
            st.attempts.updatedWith(key)(
              _.map(a =>
                a.copy(clock = a.clock.activate(session.previousReceipt, session.receiverReady))
              )
            )
          )
        )
      case _ => st

object FetchRuntime:
  /** A transition that cannot fail, as one run over the state: what the reference does in one
    * transaction.
    */
  type Step[R, P, A] = ReaderWriterState[RuntimeEnv, RuntimeNotice, RuntimeState[R, P], A]

  /** A transition that may fail, as one run over the state. A fault ends the run with no state, so
    * the state it began with stands.
    */
  type Transact[R, P, A] =
    ReaderWriterStateT[
      [x] =>> Either[RuntimeError, x],
      RuntimeEnv,
      RuntimeNotice,
      RuntimeState[R, P],
      A
    ]

  /** A fault raised in a run ends it. */
  given transactFaults[R, P]: Raise[[a] =>> Transact[R, P, a], RuntimeError] =
    Handle.handleForApplicativeError[[a] =>> Transact[R, P, a], RuntimeError]
