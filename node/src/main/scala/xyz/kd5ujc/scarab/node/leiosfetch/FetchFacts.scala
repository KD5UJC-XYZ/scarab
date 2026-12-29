// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

import cats.Order
import cats.effect.kernel.{Deferred, Resource, Temporal}
import cats.mtl.Raise
import cats.syntax.all.*
import monocle.Lens
import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.consensus.leios.IsBigLedgerPeer
import xyz.kd5ujc.scarab.consensus.leios.fetch.{
  Admission,
  AdmissionRejection,
  Attempt,
  AttemptKey,
  ClientRef,
  FetchConfig,
  FetchRequest,
  FetchRuntime,
  FetchSettings,
  FetchTransactions,
  InputPublication,
  InvalidFetchSettings,
  LocalToken,
  MonotonicTime,
  PenaltyCharge,
  RttObservation,
  RuntimeEnv,
  RuntimeError,
  RuntimeNotice,
  OwnedWork,
  RuntimeState,
  Work,
  WorkAdmission,
  WorkCapacities,
  WorkClosed
}
import xyz.kd5ujc.scarab.crypto.bls.RbHash
import xyz.kd5ujc.scarab.protocol.EbPoint
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

import FetchFacts.{BodyAdmission, BodyWork, Connection, Control, ForgedWork, Held, Next, RoundTrips}
import ReceiptTasks.ReceiptState
import FetchRuntime.given

/** The facts the fetch clients and the coordinator share, in one [[Shared]] state (`Runtime`,
  * ouroboros-consensus ee9649b0 `MiniProtocol/LeiosFetch/Runtime.hs:101-113`). Each transition of
  * [[FetchRuntime]] is one `modify` of its Ref, published with the coordinator's signal by
  * [[Readiness.publish]]: what the reference does in one transaction, credit, leases, clocks,
  * receipts, queues and teardown together, is done here in one step or not at all. A transition
  * that fails changes nothing.
  *
  * A client that waits for its next request waits on the state, as the reference's client retries
  * its transaction: each change wakes the waiters, which run their transaction again.
  *
  * What the reference reads or writes in the same transactions as the runtime's facts is held in
  * the same state: whether the kernel closes the fetch's work (`lfkWorkClosing`); which clients
  * were told to stop (the control message its client waits on); the round trip each connection last
  * measured, published by its KeepAlive through [[observeRoundTrip]], so that admission reads it in
  * its own step, as the reference reads the connection's `TVar` in the admitting transaction; the
  * node's three queues of owned work, [[metadata]], [[bodies]] and [[forged]], whose admissions the
  * kernel and the reply handlers compose with the facts (`Kernel.hs:620-633`, `Client/Replies.hs:
  * 553-579` at ee9649b0); and the node's [[receipts]], whose failure is recorded with the claim it
  * releases (`ReceiptTasks.hs:96-99`). The runtime closes when the kernel closes it or the receipts
  * close (`runtimeClosing`, the kernel's `workClosing`, `Kernel.hs:281-283`), and so do the queues.
  *
  * A caller composes transitions into one transaction with [[atomically]], [[attempt]] and
  * [[awaitAnswer]], as the reference composes them in one `atomically`; the methods named after the
  * reference's transitions run one each. A client is opened only by [[client]], with its control:
  * what a session reads its round trip by is made there and nowhere else, so no composed
  * transaction can open one. What the reference composes with state of its own beside these (the
  * announcement state, the outstanding work) cannot be one step with them until that state is held
  * here too. The kernel's peers are ([[FetchPeerTable]]), as their offers are published with the
  * signal, unregistered with their session and pruned with the forged work.
  *
  * `A` is an accepted announcement, the metadata queue's payload; `G` a forged endorser block; `E`
  * a receipt's fault.
  */
final class FetchFacts[F[_], P, A, G, E] private (
    shared: Shared[F, Held[F, P, A, G, E]],
    config: FetchConfig,
    faults: Faults[E]
)(using F: Temporal[F], order: Order[P]):
  private type Tx[X] = FetchRuntime.Transact[RoundTrips, P, X]
  private type Step[X] = FetchRuntime.Step[RoundTrips, P, X]
  private type State = Held[F, P, A, G, E]

  /** The coordinator's signal, which every change here publishes to. */
  val readiness: Readiness[F] = shared.readiness

  /** The accepted announcements whose bookkeeping the node owns (`lfkAnnouncements`,
    * `Kernel.hs:181` at ee9649b0).
    */
  val metadata: OwnedWorkers[F, State, RbHash, A] =
    OwnedWorkers(
      shared,
      Lens[State, OwnedWork[RbHash, A]](_.metadata)(q => _.copy(metadata = q)),
      _.closing
    )

  /** The bodies the node prepares and writes (`lfcBodyWork`, `Client/Replies.hs:273` at ee9649b0).
    */
  val bodies: OwnedWorkers[F, State, EbPoint, BodyWork[F, P, E]] =
    OwnedWorkers(
      shared,
      Lens[State, OwnedWork[EbPoint, BodyWork[F, P, E]]](_.bodies)(q => _.copy(bodies = q)),
      _.closing
    )

  /** The endorser blocks forged here, to be stored (`lfkForged`, `Kernel.hs:183` at ee9649b0). */
  val forged: OwnedWorkers[F, State, EbPoint, ForgedWork[G]] =
    OwnedWorkers(
      shared,
      Lens[State, OwnedWork[EbPoint, ForgedWork[G]]](_.forged)(q => _.copy(forged = q)),
      _.closing
    )

  /** The node's owners of accepted writes (`lfcReceiptTasks`, `Client/Replies.hs:268` at ee9649b0).
    */
  val receipts: ReceiptTasks[F, State, E] =
    ReceiptTasks(
      shared,
      Lens[State, ReceiptState[F, E]](_.receipts)(r => _.copy(receipts = r)),
      faults
    )

  /** A body's abandonment, for [[bodies]]' abort: its exact local claim released
    * (`abandonBodyWork`, `Client/Replies.hs:621-633` at ee9649b0).
    */
  def abandonBody(work: BodyWork[F, P, E])(held: State): (State, Readiness.Notice) =
    abandoning(work.abandon)(held)

  /** A transition that gives a claim up, as part of a transaction of the owned work or of the
    * receipts.
    */
  def abandoning(release: Step[Unit])(held: State): (State, Readiness.Notice) =
    val (after, (), notice) = run(held, release)
    (after, notice)

  /** `withBodyWorkers` (`Client/Replies.hs:627-633` at ee9649b0): the two workers that prepare and
    * write the bodies admitted, while `action` runs.
    */
  def withBodyWorkers[X](action: F[X])(using Raise[F, E]): F[X] =
    bodies.withOwnedWorkN(
      OwnedWorkers.Workers.Bodies,
      faults,
      (_, work) => abandonBody(work)
    )((_, work) => work.run.as(F.pure(false)))(action)

  /** The admission of a received body, where the fetch still wants it (`processDecodedLeiosBlock`,
    * `Client/Replies.hs:553-593` at ee9649b0), as one step: whether it is still wanted, room in the
    * queue, the claim made local by `claim` and the work queued stand or fall together.
    */
  def admitBody(
      point: EbPoint,
      claim: Step[Option[LocalToken]],
      work: LocalToken => BodyWork[F, P, E]
  ): F[BodyAdmission] =
    shared.commit(held =>
      def left(admission: BodyAdmission) = (held, admission, Readiness.Notice.Quiet)
      if held.closing || held.retired(point) then left(BodyAdmission.Retired)
      else if held.owned(point) then left(BodyAdmission.Owned)
      else
        bodies.canSubmitIn(held, point) match
          case Left(WorkClosed) => left(BodyAdmission.Closed)
          case Right(false)     => left(BodyAdmission.Full)
          case Right(true) =>
            val (claimed, token, told) = run(held, claim)
            token match
              case None => (claimed, BodyAdmission.Owned, told)
              case Some(local) =>
                bodies.submitIn(claimed, point, work(local)) match
                  case Right(Some((after, _))) => (after, BodyAdmission.Queued, told)
                  case Right(None)             => left(BodyAdmission.Full)
                  case Left(WorkClosed)        => left(BodyAdmission.Closed)
    )

  /** `waitForBodyCapacity` (`Client/Replies.hs:603-615` at ee9649b0), for a body [[admitBody]]
    * found no room for: ends once there is room, or once there is nothing to wait for, the point
    * retired or its body another's. The caller holds no lock and asks for its admission again.
    */
  def awaitBodyCapacity(point: EbPoint)(using
      region: Masked[F]
  ): F[Either[WorkClosed.type, Unit]] =
    region.atomically(shared)(held =>
      bodies
        .canSubmitIn(held, point)
        .traverse(room => Option.when(room || held.retired(point) || held.owned(point))(()))
        .map((held, _, Readiness.Notice.Quiet))
    )

  /** The transaction of `pruneLeiosFetchToImmTip` over the facts (`Kernel.hs:814-826` at ee9649b0):
    * the slot the fetch is pruned to, which a body waiting for room looks at, the completed forged
    * work before it forgotten, and the registered peers' offers and claims.
    */
  def pruneTo(slot: Word64): F[Unit] =
    shared.commit(held =>
      (
        forged.pruneIn(
          held.copy(prunedSlot = slot, peers = held.peers.prunedTo(slot)),
          point => point.slot.toBigInt >= slot.toBigInt
        ),
        (),
        Readiness.Notice.Notify
      )
    )

  /** The registered peers now. */
  def peers: F[FetchPeerTable[P]] = shared.get.map(_.peers)

  /** [[PeerTable.register]] as one step. */
  private[leiosfetch] def register(
      existing: SortedMap[P, FetchPeer] => Option[P],
      key: Long => P,
      isBig: IsBigLedgerPeer
  )(using Raise[F, RuntimeError]): F[P] =
    F.uncancelable(_ =>
      shared
        .write(held =>
          held.peers
            .register(existing, key, FetchPeer.fresh(isBig))
            .fold(
              error => (held, error.asLeft),
              (table, id) => (held.copy(peers = table), id.asRight)
            )
        )
        .flatMap(raised)
    )

  /** The peer's mini-protocol over, and with it its registration and its session (`unregister`,
    * `Kernel.hs:357-373` at ee9649b0). The caller holds the outstanding work.
    */
  private[leiosfetch] def unregister(peer: P): F[Unit] =
    shared.commit(held =>
      run(held.copy(peers = held.peers.unregister(peer)), runtime.closePeer[Step](peer))
    )

  /** What is held of the peer changed, given the slot the fetch is pruned to; none where nothing is
    * held of it. No client waits on it.
    */
  private[leiosfetch] def changePeer[X](peer: P)(
      change: (FetchPeer, Word64) => (FetchPeer, X, Readiness.Notice)
  ): F[Option[X]] =
    shared.announce(held =>
      held.peers.get(peer) match
        case None => (held, None, Readiness.Notice.Quiet)
        case Some(known) =>
          val (next, value, notice) = change(known, held.prunedSlot)
          (held.copy(peers = held.peers.replaced(peer, next)), value.some, notice)
    )

  /** One run of an admission to the queues, for the kernel: its answer, or the wait for the next
    * change (`submitWork`, retried).
    */
  private[leiosfetch] def attempted[X](
      admission: State => Option[(State, X, Readiness.Notice)]
  ): F[Either[F[Unit], X]] = shared.attempted(admission)

  /** `runtimeClosing` (`Kernel.hs:281-283` at ee9649b0). */
  def closing: F[Boolean] = shared.get.map(_.closing)

  /** Waits until the fetch closes. */
  def awaitClosing: F[Unit] =
    shared.await[Unit, Unit](held => Option.when(held.closing)((held, (), Readiness.Notice.Quiet)))(
      F.pure
    )

  /** The transitions, for a composed transaction; all but `openClient`, which takes what only
    * [[client]] makes.
    */
  val runtime: FetchRuntime[RoundTrips, P] = FetchRuntime[RoundTrips, P]

  /** Runs a composed transaction that cannot fail as one step, with its signal. */
  def atomically[X](transaction: FetchRuntime.Step[RoundTrips, P, X]): F[X] =
    shared.commit(run(_, transaction))

  /** Runs a composed transaction that may fail as one step, with its signal; a fault changes
    * nothing and is raised.
    */
  def attempt[X](transaction: FetchRuntime.Transact[RoundTrips, P, X])(using
      Raise[F, RuntimeError]
  ): F[X] = commitOrRaise(tryRun(_, transaction))

  /** Runs a composed transaction until it answers, as STM retries one: a run with no answer changes
    * nothing and waits for the next change. Only that wait can be cancelled; an answer is returned.
    */
  def awaitAnswer[X](transaction: FetchRuntime.Transact[RoundTrips, P, Option[X]])(using
      Raise[F, RuntimeError]
  ): F[X] = await[Nothing, X](_ => transaction.map(_.map(_.asRight[Nothing])), absurd => absurd)

  /** Runs a composed transaction that may fail, given what a session's connection last measured
    * (`connectionRtt`), as one step: to admit a request as the reference admits it, with the sample
    * read in the same transaction.
    */
  def withRoundTrips[X](
      transaction: (RoundTrips => Option[RttObservation]) => FetchRuntime.Transact[RoundTrips, P, X]
  )(using Raise[F, RuntimeError]): F[X] =
    commitOrRaise(held => tryRun(held, transaction(sampleOf(held))))

  /** The transactions of the decision over these facts. */
  def transactions(using Raise[F, RuntimeError]): FetchTransactions[F, RoundTrips, P] =
    new FetchTransactions[F, RoundTrips, P]:
      def atomically[X](transaction: FetchRuntime.Step[RoundTrips, P, X]): F[X] =
        FetchFacts.this.atomically(transaction)
      def withRoundTrips[X](
          transaction: (RoundTrips => Option[RttObservation]) => FetchRuntime.Transact[
            RoundTrips,
            P,
            X
          ]
      ): F[X] = FetchFacts.this.withRoundTrips(transaction)

  /** A connection whose round trip the facts hold while the resource is in use: what its KeepAlive
    * measures, published with [[observeRoundTrip]], none until its first sample.
    */
  def connection: Resource[F, Connection] =
    Resource.make(
      shared.write(held =>
        val opened = Connection(held.nextConnection)
        (
          held.copy(
            samples = held.samples.updated(opened, None),
            nextConnection = held.nextConnection + 1
          ),
          opened
        )
      )
    )(opened => shared.write(held => (held.copy(samples = held.samples - opened), ())))

  /** The connection's latest round trip, as its KeepAlive has it, none once that ended; nothing
    * reads it but an admission, so it wakes no one. A connection no longer in use has no sample to
    * replace.
    */
  def observeRoundTrip(connection: Connection, sample: Option[RttObservation]): F[Unit] =
    shared.write(held =>
      (held.copy(samples = held.samples.updatedWith(connection)(_.as(sample))), ())
    )

  /** What the facts are now. */
  def facts: F[RuntimeState[RoundTrips, P]] = shared.get.map(_.state)

  /** The clients whose control is held here, for a test of their teardown. */
  private[leiosfetch] def controlled: F[Set[ClientRef[P]]] = shared.get.map(_.clients.keySet)

  /** What the waiting clients wait on, for a test of when they are woken. */
  private[leiosfetch] def watcher: F[Option[Deferred[F, Unit]]] = shared.watcher

  /** The earliest deadline of a head (`nextDeadline`, `Runtime.hs:633-643` at ee9649b0). */
  def nextDeadline: F[Option[MonotonicTime]] = facts.map(_.nextDeadline)

  /** A client of `peer` while the resource is in use (`openClient` and `closeClient`,
    * `Runtime.hs:215-250` and `789-794` at ee9649b0), with its control: whether it was told to stop
    * is kept while the resource is in use and goes with it, as the reference's control message goes
    * with its connection. It is the only way to open a client.
    */
  def client(peer: P, peerSize: IsBigLedgerPeer, connection: Connection)(using
      Raise[F, RuntimeError]
  ): Resource[F, ClientRef[P]] =
    Resource.make(
      commitOrRaise(held =>
        val (after, opened, notice) =
          tryRun(held, runtime.openClient[Tx](peer, peerSize, RoundTrips(connection)))
        (
          opened.fold(
            _ => after,
            client => after.copy(clients = after.clients.updated(client, Control.Running))
          ),
          opened,
          notice
        )
      )
    )(opened =>
      shared.commit(held =>
        run(held.copy(clients = held.clients - opened), runtime.closeClient[Step](opened))
      )
    )

  /** `closePeer` (`Runtime.hs:256-270` at ee9649b0). */
  def closePeer(peer: P): F[Unit] = step(runtime.closePeer[Step](peer))

  /** `closeClient` (`Runtime.hs:789-794` at ee9649b0). */
  def closeClient(client: ClientRef[P]): F[Unit] = step(runtime.closeClient[Step](client))

  /** `enqueueRequest` (`Runtime.hs:314-366` at ee9649b0), with the round trip its session's
    * connection holds in the same step.
    */
  def enqueue(client: ClientRef[P], now: MonotonicTime, request: FetchRequest)(using
      Raise[F, RuntimeError]
  ): F[Either[AdmissionRejection, AttemptKey[P]]] =
    withRoundTrips(runtime.enqueueRequest[Tx](client, now, _, request))

  /** `takeRequest` (`Runtime.hs:372-386` at ee9649b0). */
  def takeRequest(client: ClientRef[P])(using
      Raise[F, RuntimeError]
  ): F[Option[(AttemptKey[P], FetchRequest)]] =
    attempt(runtime.takeRequest[Tx](client))

  /** The client's next step: told to stop, or the job of its next request, waiting for one (`next`,
    * `Client.hs:102-103` at ee9649b0: `awaitStop` or else `nextLeiosFetchJob`). A stop goes first.
    * The job is built from the request in the step that takes it, as the reference builds it in
    * that transaction (`Client/Replies.hs:397-451`): a request whose job cannot be built stays
    * queued, and the fault is raised. Only the wait can be cancelled: a job taken is returned. A
    * caller cancelled after `next` returns loses the request, as the reference's client does when
    * it is killed after its transaction; its lease goes when the client's session closes.
    */
  def next[R, J](client: ClientRef[P])(job: (AttemptKey[P], FetchRequest) => Either[R, J])(using
      Raise[F, RuntimeError],
      Raise[F, R]
  ): F[Next[J]] =
    await[R, Next[J]](
      held =>
        if held.clients.get(client).contains(Control.Stopping) then
          Next.Stop[J]().asRight[R].some.pure[Tx]
        else runtime.takeRequest[Tx](client).map(_.map(job(_, _).map(Next.Job(_)))),
      Raise[F, R].raise
    )

  /** Tells the client to stop: its waiting [[next]] returns, and the next one at once. A client
    * whose resource was released has no control left to tell.
    */
  def stop(client: ClientRef[P]): F[Unit] =
    beside(held =>
      Option.when(held.clients.get(client).contains(Control.Running))(
        held.copy(clients = held.clients.updated(client, Control.Stopping))
      )
    )

  /** The kernel closes the fetch's work: no new client, request or owned work is admitted
    * (`lfkWorkClosing`, read through `runtimeClosing`, `Runtime.hs:107-108` and `Kernel.hs:281-283`
    * at ee9649b0). Waiting clients look again.
    */
  def close: F[Unit] =
    beside(held =>
      Option.when(held.admission == Admission.Open)(held.copy(admission = Admission.Closing))
    )

  /** `commitRequest` (`Runtime.hs:392-413` at ee9649b0). */
  def commitRequest(client: ClientRef[P], key: AttemptKey[P]): F[Boolean] =
    step(runtime.commitRequest[Step](client, key))

  /** `observeSend` (`Runtime.hs:420-446` at ee9649b0). */
  def observeSend(client: ClientRef[P], at: MonotonicTime): F[Unit] =
    step(runtime.observeSend[Step](client, at))

  /** `installReceiver` (`Runtime.hs:451-460` at ee9649b0). */
  def installReceiver(client: ClientRef[P], key: AttemptKey[P])(using
      Raise[F, RuntimeError]
  ): F[Unit] = attempt(runtime.installReceiver[Tx](client, key))

  /** `receiverAttempt` (`Runtime.hs:465-470` at ee9649b0). */
  def receiverAttempt(client: ClientRef[P])(using
      Raise[F, RuntimeError]
  ): F[(AttemptKey[P], Attempt)] = attempt(runtime.receiverAttempt[Tx](client))

  /** `publishInput` (`Runtime.hs:476-485` at ee9649b0). */
  def publishInput(client: ClientRef[P], input: InputPublication): F[Unit] =
    step(runtime.publishInput[Step](client, input))

  /** `completeWire` (`Runtime.hs:491-507` at ee9649b0). */
  def completeWire(client: ClientRef[P], key: AttemptKey[P], at: MonotonicTime): F[Unit] =
    step(runtime.completeWire[Step](client, key, at))

  /** `finishHandler` (`Runtime.hs:514-541` at ee9649b0). */
  def finishHandler(
      client: ClientRef[P],
      key: AttemptKey[P],
      work: Work[EbPoint],
      at: MonotonicTime
  ): F[Unit] = step(runtime.finishHandler[Step](client, key, work, at))

  /** `claimUseful` (`Runtime.hs:550-561` at ee9649b0). */
  def claimUseful(key: AttemptKey[P]): F[Boolean] = step(runtime.claimUseful[Step](key))

  /** `acceptReply` (`Runtime.hs:567-572` at ee9649b0). */
  def acceptReply(key: AttemptKey[P], work: Work[EbPoint]): F[Unit] =
    step(runtime.acceptReply[Step](key, work))

  /** `clearUnsubmitted` (`Runtime.hs:577-583` at ee9649b0). */
  def clearUnsubmitted(key: AttemptKey[P], work: Work[EbPoint]): F[Unit] =
    step(runtime.clearUnsubmitted[Step](key, work))

  /** `settleReceipt` (`Runtime.hs:589-594` at ee9649b0). */
  def settleReceipt(key: AttemptKey[P], work: Work[EbPoint]): F[Unit] =
    step(runtime.settleReceipt[Step](key, work))

  /** `releaseAttempt` (`Runtime.hs:625-631` at ee9649b0). */
  def releaseAttempt(key: AttemptKey[P]): F[Unit] = step(runtime.releaseAttempt[Step](key))

  /** `discardAttempt` (`Runtime.hs:766-784` at ee9649b0). */
  def discardAttempt(key: AttemptKey[P]): F[Unit] = step(runtime.discardAttempt[Step](key))

  /** `expireHeadsObserved` (`Runtime.hs:670-711` at ee9649b0), written back as the coordinator
    * does.
    */
  def expireHeads(now: MonotonicTime, needed: Work[EbPoint] => Boolean): F[List[PenaltyCharge[P]]] =
    step(runtime.expireHeads[Step](now, needed))

  /** `claimLocalForge` (`Runtime.hs:805-810` at ee9649b0). */
  def claimLocalForge(point: EbPoint): F[Unit] = step(runtime.claimLocalForge[Step](point))

  /** `releaseLocalForge` (`Runtime.hs:816-821` at ee9649b0). */
  def releaseLocalForge(point: EbPoint): F[Unit] = step(runtime.releaseLocalForge[Step](point))

  /** The forge claims all cleared, as the kernel does when its workers end (`Kernel.hs:656` at
    * ee9649b0).
    */
  def clearLocalForges: F[Unit] = step(runtime.clearLocalForges[Step])

  /** `transferBodyClaim` (`Runtime.hs:827-842` at ee9649b0). */
  def transferBodyClaim(key: AttemptKey[P]): F[Option[LocalToken]] =
    step(runtime.transferBodyClaim[Step](key))

  /** `settleLocalBody` (`Runtime.hs:847-851` at ee9649b0). */
  def settleLocalBody(point: EbPoint, token: LocalToken): F[Unit] =
    step(runtime.settleLocalBody[Step](point, token))

  private def env(held: State): RuntimeEnv =
    RuntimeEnv(config, if held.closing then Admission.Closing else Admission.Open)

  private def sampleOf(held: State)(roundTrips: RoundTrips): Option[RttObservation] =
    held.samples.get(roundTrips.connection).flatten

  private def notice(told: RuntimeNotice): Readiness.Notice = told match
    case RuntimeNotice.Notify => Readiness.Notice.Notify
    case RuntimeNotice.Quiet  => Readiness.Notice.Quiet

  /** The facts after a change, its result and its notice. */
  private type Change[X] = (State, X, Readiness.Notice)

  /** A run of a transition that cannot fail. */
  private def run[X](held: State, transition: Step[X]): Change[X] =
    val (told, state, value) = transition.run(env(held), held.state).value
    changed(held, state, value, told)

  /** The facts after a run: the very facts it was given where the transition leaves the very state
    * it was given, so that a run where the reference writes nothing wakes no waiter.
    */
  private def changed[X](
      held: State,
      state: RuntimeState[RoundTrips, P],
      value: X,
      told: RuntimeNotice
  ): Change[X] =
    if state eq held.state then (held, value, notice(told))
    else (held.copy(state = state), value, notice(told))

  /** A run of a transition that may fail: on a fault the facts stay as they were. */
  private def tryRun[X](held: State, transition: Tx[X]): Change[Either[RuntimeError, X]] =
    transition.run(env(held), held.state) match
      case Left(error)                 => (held, error.asLeft, Readiness.Notice.Quiet)
      case Right((told, state, value)) => changed(held, state, value.asRight, told)

  /** As [[Shared.commit]], raising a fault before anything can be cancelled. */
  private def commitOrRaise[X](change: State => Change[Either[RuntimeError, X]])(using
      Raise[F, RuntimeError]
  ): F[X] = F.uncancelable(_ => shared.commit(change).flatMap(raised))

  private def raised[X](result: Either[RuntimeError, X])(using Raise[F, RuntimeError]): F[X] =
    result.fold(Raise[F, RuntimeError].raise, F.pure)

  private def step[X](transition: Step[X]): F[X] = atomically(transition)

  /** A change of what is held beside the state, if there is one: it wakes the waiters, not the
    * coordinator; none wakes nobody.
    */
  private def beside(change: State => Option[State]): F[Unit] =
    shared.commit(held => (change(held).getOrElse(held), (), Readiness.Notice.Quiet))

  /** Runs the transaction, built from what is held, until it answers; see [[awaitAnswer]]. An
    * answer that is refused changes nothing, and the refusal is raised.
    */
  private def await[R, X](
      transaction: State => Tx[Option[Either[R, X]]],
      refused: R => F[X]
  )(using Raise[F, RuntimeError]): F[X] =
    shared.await[Either[RuntimeError, Either[R, X]], X](held =>
      transaction(held).run(env(held), held.state) match
        case Left(error)         => Some((held, error.asLeft, Readiness.Notice.Quiet))
        case Right((_, _, None)) => None
        case Right((_, _, Some(Left(no)))) =>
          Some((held, no.asLeft.asRight, Readiness.Notice.Quiet))
        case Right((told, state, Some(Right(value)))) =>
          val (after, answer, said) = changed(held, state, value, told)
          Some((after, answer.asRight.asRight, said))
    )(result => raised(result).flatMap(_.fold(refused, F.pure)))

object FetchFacts:
  /** A connection whose last round trip the facts hold: what a session reads it by
    * (`connectionRtt`).
    */
  final case class Connection private[FetchFacts] (number: BigInt) derives CanEqual

  /** What a session reads its round trip by: its connection. Made only when [[FetchFacts.client]]
    * opens the session, so that no client is opened without its control.
    */
  final case class RoundTrips private[FetchFacts] (connection: Connection) derives CanEqual

  /** The client's next step (`next`, `Client.hs:102-103` at ee9649b0): stop, or a job. */
  enum Next[J] derives CanEqual:
    case Stop()
    case Job(job: J)

  /** A body admitted to be prepared and written, and its abandonment: its exact local claim
    * released, whether shutdown wins before a worker starts it or not (`BodyWork`,
    * `Client/Replies.hs:245-253` at ee9649b0). The body runs in the worker that takes it, and its
    * fault is raised through that worker's capability, given when it runs, never through one of the
    * client that submitted it, whose scope it outlives.
    */
  final class BodyWork[F[_], P, E](
      val run: Raise[F, E] ?=> F[Unit],
      val abandon: FetchRuntime.Step[RoundTrips, P, Unit]
  )

  /** An endorser block forged here, and the admission of its announcement's metadata, which its
    * storage waits for (the forged queue's payload, `Kernel.hs:632` at ee9649b0).
    */
  final case class ForgedWork[G](block: G, metadata: WorkAdmission[RbHash])

  /** What came of asking for a received body's admission (`BodyDelivery`,
    * `Client/Replies.hs:617-620` at ee9649b0, with why a body is discarded).
    */
  enum BodyAdmission derives CanEqual:
    /** Its preparation and write are the node's. */
    case Queued

    /** The two entries are taken; nothing changed. */
    case Full

    /** Not wanted any more: the point is pruned, or the fetch closes. */
    case Retired

    /** The body is another answer's, or the node's own forge's. */
    case Owned

    /** The queue admits nothing (`WorkClosed`): a failure of the node's, not of the peer's. */
    case Closed

  /** The state, what is read with it in the same transactions, and the node's owned work. */
  final case class Held[F[_], P, A, G, E](
      state: RuntimeState[RoundTrips, P],
      admission: Admission,
      clients: Map[ClientRef[P], Control],
      samples: Map[Connection, Option[RttObservation]],
      nextConnection: BigInt,
      metadata: OwnedWork[RbHash, A],
      bodies: OwnedWork[EbPoint, BodyWork[F, P, E]],
      forged: OwnedWork[EbPoint, ForgedWork[G]],
      receipts: ReceiptState[F, E],
      prunedSlot: Word64,
      peers: FetchPeerTable[P]
  ):
    /** `lfcBodyRetired` (`Kernel.hs:298` at ee9649b0). */
    def retired(point: EbPoint): Boolean = point.slot.toBigInt < prunedSlot.toBigInt

    /** Whether the body at this point is being submitted or written already, or is the node's own
      * forge's (`Client/Replies.hs:561,613-614` at ee9649b0).
      */
    def owned(point: EbPoint): Boolean =
      state.pending.contains(Work.Body(point)) || state.localForges.contains(point)

    /** `workClosing` (`Kernel.hs:281-283` at ee9649b0): the kernel closes the work, or the receipts
      * close.
      */
    def closing: Boolean =
      admission == Admission.Closing || receipts.phase != ReceiptTasks.Phase.Open

  /** Whether a client in use was told to stop (the control message its client waits on). */
  enum Control derives CanEqual:
    case Running, Stopping

  /** Empty facts and their signal, for settings checked against what the mux admits unread, or
    * their refusal (`newRuntime`, `Runtime.hs:209-213` at ee9649b0, which throws `InvalidConfig`);
    * as [[of]] makes them.
    */
  def create[F[_], P: Order, A, G, E](
      settings: FetchSettings,
      capacities: WorkCapacities,
      faults: Faults[E],
      prunedSlot: Word64 = Word64.fromUnsigned(0L)
  )(using
      F: Temporal[F],
      refused: Raise[F, InvalidFetchSettings]
  ): F[FetchFacts[F, P, A, G, E]] =
    FetchConfig
      .from(FetchConfig.MaxIngressBytes, settings)
      .fold(refused.raise, of(_, capacities, faults, prunedSlot))

  /** Empty facts and their signal, with empty queues of the capacities given (`Kernel.hs:284-286`
    * at ee9649b0) and no receipt; `faults` gives a receipt's unexpected exception and cancellation
    * their type, and `prunedSlot` is the slot the outstanding work given with them is pruned to
    * (`Kernel.hs:289`).
    */
  def of[F[_]: Temporal, P: Order, A, G, E](
      config: FetchConfig,
      capacities: WorkCapacities,
      faults: Faults[E],
      prunedSlot: Word64
  ): F[FetchFacts[F, P, A, G, E]] =
    Readiness
      .create[F]
      .flatMap(readiness =>
        Shared.create(
          Held[F, P, A, G, E](
            RuntimeState.empty,
            Admission.Open,
            Map.empty,
            Map.empty,
            BigInt(0),
            OwnedWork.empty(capacities.metadata),
            OwnedWork.empty(capacities.bodies),
            OwnedWork.empty(capacities.forged),
            ReceiptState.empty,
            prunedSlot,
            PeerTable.empty
          ),
          readiness
        )
      )
      .map(new FetchFacts(_, config, faults))
