// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

import cats.Order
import cats.effect.kernel.{Deferred, Ref, Resource, Temporal}
import cats.mtl.Raise
import cats.syntax.all.*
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
  InputPublication,
  InvalidFetchSettings,
  LocalToken,
  MonotonicTime,
  PenaltyCharge,
  RttObservation,
  RuntimeEnv,
  RuntimeError,
  RuntimeNotice,
  RuntimeState,
  Work
}
import xyz.kd5ujc.scarab.protocol.EbPoint

import FetchFacts.{Connection, Control, Held, Next, RoundTrips, Waited}
import FetchRuntime.given

/** The facts the fetch clients and the coordinator share, in one `Ref` (`Runtime`,
  * ouroboros-consensus ee9649b0 `MiniProtocol/LeiosFetch/Runtime.hs:101-113`). Each transition of
  * [[FetchRuntime]] is one `modify` of the Ref, published with the coordinator's signal by
  * [[Readiness.publish]]: what the reference does in one transaction, credit, leases, clocks,
  * receipts, queues and teardown together, is done here in one step or not at all. A transition
  * that fails changes nothing.
  *
  * A client that waits for its next request waits on the Ref, as the reference's client retries its
  * transaction: each change to the facts wakes the waiters, which run their transaction again.
  *
  * Two things the reference reads in its transactions are held beside the state: whether the
  * runtime is closing (`runtimeClosing`), and which clients were told to stop (the control message
  * its client waits on). The round trip each connection last measured is held here too, published
  * by its KeepAlive through [[observeRoundTrip]], so that admission reads it in its own step, as
  * the reference reads the connection's `TVar` in the admitting transaction.
  *
  * A caller composes transitions into one transaction with [[atomically]], [[attempt]] and
  * [[awaitAnswer]], as the reference composes them in one `atomically`; the methods named after the
  * reference's transitions run one each. A client is opened only by [[client]], with its control:
  * what a session reads its round trip by is made there and nowhere else, so no composed
  * transaction can open one. What the reference composes with state of its own beside the runtime
  * (the kernel's peers, the bounded node work, the receipt tasks) cannot be one step with these
  * facts until that state is held here too.
  */
final class FetchFacts[F[_], P] private (
    cell: Ref[F, Held[F, P]],
    val readiness: Readiness[F],
    config: FetchConfig
)(using F: Temporal[F], order: Order[P]):
  private type Tx[A] = FetchRuntime.Transact[RoundTrips, P, A]
  private type Step[A] = FetchRuntime.Step[RoundTrips, P, A]

  /** The transitions, for a composed transaction; all but `openClient`, which takes what only
    * [[client]] makes.
    */
  val runtime: FetchRuntime[RoundTrips, P] = FetchRuntime[RoundTrips, P]

  /** Runs a composed transaction that cannot fail as one step, with its signal. */
  def atomically[A](transaction: FetchRuntime.Step[RoundTrips, P, A]): F[A] =
    commit(run(_, transaction))

  /** Runs a composed transaction that may fail as one step, with its signal; a fault changes
    * nothing and is raised.
    */
  def attempt[A](transaction: FetchRuntime.Transact[RoundTrips, P, A])(using
      Raise[F, RuntimeError]
  ): F[A] = commitOrRaise(tryRun(_, transaction))

  /** Runs a composed transaction until it answers, as STM retries one: a run with no answer changes
    * nothing and waits for the next change. Only that wait can be cancelled; an answer is returned.
    */
  def awaitAnswer[A](transaction: FetchRuntime.Transact[RoundTrips, P, Option[A]])(using
      Raise[F, RuntimeError]
  ): F[A] = await[Nothing, A](_ => transaction.map(_.map(_.asRight[Nothing])), absurd => absurd)

  /** Runs a composed transaction that may fail, given the round trip the client's live session
    * reads now (`connectionRtt`), as one step: to admit a request as the reference admits it, with
    * the sample read in the same transaction.
    */
  def withRoundTrip[A](client: ClientRef[P])(
      transaction: Option[RttObservation] => FetchRuntime.Transact[RoundTrips, P, A]
  )(using Raise[F, RuntimeError]): F[A] =
    commitOrRaise(held => tryRun(held, transaction(sampleOf(held, client))))

  /** A connection whose round trip the facts hold while the resource is in use: what its KeepAlive
    * measures, published with [[observeRoundTrip]], none until its first sample.
    */
  def connection: Resource[F, Connection] =
    Resource.make(
      commit(held =>
        val opened = Connection(held.nextConnection)
        (
          held.copy(
            samples = held.samples.updated(opened, None),
            nextConnection = held.nextConnection + 1
          ),
          ((opened, None), Readiness.Notice.Quiet)
        )
      )
    )(opened =>
      commit(held =>
        (held.copy(samples = held.samples - opened), (((), None), Readiness.Notice.Quiet))
      )
    )

  /** The connection's latest round trip, as its KeepAlive writes it; nothing reads it but an
    * admission, so it wakes no one. A connection no longer in use has no sample to replace.
    */
  def observeRoundTrip(connection: Connection, sample: RttObservation): F[Unit] =
    commit(held =>
      (
        held.copy(samples = held.samples.updatedWith(connection)(_.as(sample.some))),
        (((), None), Readiness.Notice.Quiet)
      )
    )

  /** What the facts are now. */
  def facts: F[RuntimeState[RoundTrips, P]] = cell.get.map(_.state)

  /** The clients whose control is held here, for a test of their teardown. */
  private[leiosfetch] def controlled: F[Set[ClientRef[P]]] = cell.get.map(_.clients.keySet)

  /** What the waiting clients wait on, for a test of when they are woken. */
  private[leiosfetch] def watcher: F[Option[Deferred[F, Unit]]] = cell.get.map(_.watching)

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
        val (after, ((opened, woken), notice)) =
          tryRun(held, runtime.openClient[Tx](peer, peerSize, RoundTrips(connection)))
        (
          opened.fold(
            _ => after,
            client => after.copy(clients = after.clients.updated(client, Control.Running))
          ),
          ((opened, woken), notice)
        )
      )
    )(opened =>
      commit(held =>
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
    withRoundTrip(client)(runtime.enqueueRequest[Tx](client, now, _, request))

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
  def next[E, J](client: ClientRef[P])(job: (AttemptKey[P], FetchRequest) => Either[E, J])(using
      Raise[F, RuntimeError],
      Raise[F, E]
  ): F[Next[J]] =
    await[E, Next[J]](
      held =>
        if held.clients.get(client).contains(Control.Stopping) then
          Next.Stop[J]().asRight[E].some.pure[Tx]
        else runtime.takeRequest[Tx](client).map(_.map(job(_, _).map(Next.Job(_)))),
      Raise[F, E].raise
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

  /** The runtime is closing: no new client or request is admitted (`runtimeClosing`,
    * `Runtime.hs:107-108` at ee9649b0). Waiting clients look again.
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

  /** `transferBodyClaim` (`Runtime.hs:827-842` at ee9649b0). */
  def transferBodyClaim(key: AttemptKey[P]): F[Option[LocalToken]] =
    step(runtime.transferBodyClaim[Step](key))

  /** `settleLocalBody` (`Runtime.hs:847-851` at ee9649b0). */
  def settleLocalBody(point: EbPoint, token: LocalToken): F[Unit] =
    step(runtime.settleLocalBody[Step](point, token))

  private def env(held: Held[F, P]): RuntimeEnv = RuntimeEnv(config, held.admission)

  private def sampleOf(held: Held[F, P], client: ClientRef[P]): Option[RttObservation] =
    held.state
      .liveSession(client)
      .flatMap(session => held.samples.get(session.roundTrips.connection))
      .flatten

  private def notice(told: RuntimeNotice): Readiness.Notice = told match
    case RuntimeNotice.Notify => Readiness.Notice.Notify
    case RuntimeNotice.Quiet  => Readiness.Notice.Quiet

  /** The facts after a change, its result with the waiters it wakes, and its notice. */
  private type Change[A] = (Held[F, P], ((A, Option[Deferred[F, Unit]]), Readiness.Notice))

  /** A run of a transition that cannot fail. */
  private def run[A](held: Held[F, P], transition: Step[A]): Change[A] =
    val (told, state, value) = transition.run(env(held), held.state).value
    changed(held, state, value, told)

  /** The facts after a run, which wakes the waiters only if it changed them: a transition leaves
    * the very state it was given where the reference writes nothing, and a waiter's transaction is
    * retried, as STM retries one, only on a write.
    */
  private def changed[A](
      held: Held[F, P],
      state: RuntimeState[RoundTrips, P],
      value: A,
      told: RuntimeNotice
  ): Change[A] =
    if state eq held.state then (held, ((value, None), notice(told)))
    else (held.copy(state = state, watching = None), ((value, held.watching), notice(told)))

  /** A run of a transition that may fail: on a fault the facts stay as they were. */
  private def tryRun[A](held: Held[F, P], transition: Tx[A]): Change[Either[RuntimeError, A]] =
    transition.run(env(held), held.state) match
      case Left(error)                 => (held, ((error.asLeft, None), Readiness.Notice.Quiet))
      case Right((told, state, value)) => changed(held, state, value.asRight, told)

  /** The change and its signal, then the waiters it woke, with nothing between that can be
    * cancelled.
    */
  private def commit[A](change: Held[F, P] => Change[A]): F[A] =
    F.uncancelable(_ =>
      readiness
        .publish(cell)(change)
        .flatMap((result, woken) => woken.traverse_(_.complete(())).as(result))
    )

  /** As [[commit]], raising a fault before anything can be cancelled. */
  private def commitOrRaise[A](change: Held[F, P] => Change[Either[RuntimeError, A]])(using
      Raise[F, RuntimeError]
  ): F[A] = F.uncancelable(_ => commit(change).flatMap(raised))

  private def raised[A](result: Either[RuntimeError, A])(using Raise[F, RuntimeError]): F[A] =
    result.fold(Raise[F, RuntimeError].raise, F.pure)

  private def step[A](transition: Step[A]): F[A] = atomically(transition)

  /** A change of what is held beside the state, if there is one: it wakes the waiters, not the
    * coordinator; none wakes nobody.
    */
  private def beside(change: Held[F, P] => Option[Held[F, P]]): F[Unit] =
    commit(held =>
      change(held).fold((held, (((), None), Readiness.Notice.Quiet)))(after =>
        (after.copy(watching = None), (((), held.watching), Readiness.Notice.Quiet))
      )
    )

  /** Runs the transaction, built from what is held, until it answers; see [[awaitAnswer]]. An
    * answer that is refused changes nothing, and the refusal is raised.
    */
  private def await[E, A](
      transaction: Held[F, P] => Tx[Option[Either[E, A]]],
      refused: E => F[A]
  )(using Raise[F, RuntimeError]): F[A] =
    F.uncancelable(poll =>
      F.untilDefinedM(
        F.deferred[Unit]
          .flatMap(fresh =>
            readiness.publish(cell)(held =>
              transaction(held).run(env(held), held.state) match
                case Left(error) =>
                  (held, (Waited.Done(error.asLeft, None), Readiness.Notice.Quiet))
                case Right((_, _, None)) =>
                  val watcher = held.watching.getOrElse(fresh)
                  (
                    held.copy(watching = Some(watcher)),
                    (Waited.Retry(watcher), Readiness.Notice.Quiet)
                  )
                case Right((_, _, Some(Left(refusal)))) =>
                  (held, (Waited.Done(refusal.asLeft.asRight, None), Readiness.Notice.Quiet))
                case Right((told, state, Some(Right(value)))) =>
                  val (after, ((answer, woken), notice)) = changed(held, state, value, told)
                  (after, (Waited.Done(answer.asRight.asRight, woken), notice))
            )
          )
          .flatMap {
            case Waited.Done(result, woken) =>
              woken.traverse_(_.complete(())) >>
                raised(result).flatMap(_.fold(refused, F.pure)).map(Some(_))
            case Waited.Retry(watcher) => poll(watcher.get).as(None)
          }
      )
    )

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

  /** The state, what is read beside it, and the waiters to wake at its next change. */
  final case class Held[F[_], P](
      state: RuntimeState[RoundTrips, P],
      admission: Admission,
      clients: Map[ClientRef[P], Control],
      samples: Map[Connection, Option[RttObservation]],
      nextConnection: BigInt,
      watching: Option[Deferred[F, Unit]]
  )

  /** Whether a client in use was told to stop (the control message its client waits on). */
  enum Control derives CanEqual:
    case Running, Stopping

  private enum Waited[F[_], E, A]:
    case Done(result: Either[RuntimeError, Either[E, A]], woken: Option[Deferred[F, Unit]])
    case Retry(watcher: Deferred[F, Unit])

  /** Empty facts and their signal, for settings checked against what the mux admits unread, or
    * their refusal (`newRuntime`, `Runtime.hs:209-213` at ee9649b0, which throws `InvalidConfig`).
    */
  def create[F[_], P: Order](settings: FetchSettings)(using
      F: Temporal[F],
      refused: Raise[F, InvalidFetchSettings]
  ): F[FetchFacts[F, P]] =
    FetchConfig
      .from(FetchConfig.MaxIngressBytes, settings)
      .fold(
        refused.raise,
        config =>
          (
            F.ref(
              Held[F, P](RuntimeState.empty, Admission.Open, Map.empty, Map.empty, BigInt(0), None)
            ),
            Readiness.create[F]
          ).mapN(new FetchFacts(_, _, config))
      )
