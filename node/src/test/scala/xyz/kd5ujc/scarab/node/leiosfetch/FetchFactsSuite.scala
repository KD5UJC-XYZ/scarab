// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

import cats.effect.{IO, Outcome}
import cats.effect.kernel.Temporal
import cats.effect.testkit.TestControl
import cats.effect.unsafe.IORuntimeConfig
import cats.mtl.{Handle, Raise, Stateful}
import cats.syntax.all.*
import java.nio.charset.StandardCharsets
import java.util.Base64
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.{BytesSize, EbBounds, IsBigLedgerPeer}
import xyz.kd5ujc.scarab.consensus.leios.fetch.{
  Acceptance,
  AdmissionError,
  AdmissionRejection,
  AttemptKey,
  ClientRef,
  Expiry,
  FetchRequest,
  FetchSettings,
  InvalidFetchSettings,
  MonotonicTime,
  PendingClaim,
  PendingOwner,
  Pipelining,
  RequestClock,
  RttObservation,
  RttSource,
  RuntimeError,
  RuntimeState,
  TimeSpan,
  TimingSnapshot,
  Work
}
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint}
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word32, Word64}
import xyz.kd5ujc.scarab.consensus.leios.fetch.FetchRuntime.given

import FetchFacts.Next
import Readiness.WakeReason

/** [[FetchFacts]]: the two cases of `Test/Consensus/Leios/LeiosFetch/Wait.hs` (ouroboros-consensus
  * ee9649b0) that drive the wait through the runtime, on the virtual clock, as `ReadinessSuite`
  * runs the others; and what holding the runtime in one `Ref` must keep: the signal of each
  * transition, a client's wait for its next request, and steps that happen whole or not at all.
  */
class FetchFactsSuite extends FailsOnUncaught:
  import FetchFactsSuite.*

  test("no-op runtime release floods do not create planning wakeups") {
    def loop(
        facts: FetchFacts[IO, Int],
        clock: RequestClock,
        wakes: Int
    ): IO[(FiniteDuration, Int)] =
      facts.readiness.waitForWakeup(deadlineOf(clock)) >> IO.monotonic.flatMap(now =>
        clock.expire(MonotonicTime.of(now)) match
          case Some(_) => IO.pure((now, wakes + 1))
          case None    => loop(facts, clock, wakes + 1)
      )
    runtimeFixture.use((facts, key) =>
      for
        _ <- facts.releaseAttempt(key) >> facts.readiness.await
        control <- TestControl.execute(loop(facts, initialClock, 0))
        _ <- control.tick
        _ <- (control.advanceAndTick(5.millis) >> facts.releaseAttempt(key) >> control.tick)
          .replicateA_(100)
        result <- ended(control)
      yield assertEquals(result, (200.millis, 1))
    )
  }

  test("real runtime credit release wakes before the fixed deadline") {
    runtimeFixture.use((facts, key) =>
      for
        control <- TestControl.execute(
          for
            first <- observedWait(facts.readiness, Some(200.millis))
            _ <- facts.releaseAttempt(key)
            second <- observedWait(facts.readiness, Some(200.millis))
          yield (first, second)
        )
        _ <- control.tick
        _ <- control.advanceAndTick(100.millis)
        _ <- facts.releaseAttempt(key)
        _ <- run(control)
        result <- ended(control)
      yield assertEquals(
        result,
        ((100.millis, WakeReason.Signalled), (200.millis, WakeReason.DeadlineDue))
      )
    )
  }

  // Beyond the reference's cases: what one Ref must keep of its transactions.

  test("a transition's notice is the coordinator's signal, and a quiet one gives none") {
    withClient((facts, client) =>
      for
        _ <- takeReady(facts)
        key <- admit(facts, client, 0)
        admitted <- takeReady(facts)
        _ <- facts.releaseAttempt(stale)
        afterStale <- takeReady(facts)
        _ <- facts.releaseAttempt(key)
        afterRelease <- takeReady(facts)
        _ <- facts.claimLocalForge(point(0)) >> takeReady(facts) >> facts.claimLocalForge(point(0))
        again <- takeReady(facts)
      yield assertEquals(
        List(admitted, afterStale, afterRelease, again),
        List(false, false, true, false)
      )
    )
  }

  test("a stop goes before a queued request, which stays queued") {
    withClient((facts, client) =>
      for
        key <- admit(facts, client, 0)
        _ <- facts.stop(client)
        first <- need(facts.next(client)(asRequest))
        second <- need(facts.next(client)(asRequest))
        queued <- need(facts.takeRequest(client))
      yield
        assertEquals(List(first, second), List(Next.Stop[Request](), Next.Stop[Request]()))
        assertEquals(queued.map(_._1), Some(key))
    )
  }

  test("a client that is gone and was not stopped is told so") {
    for
      facts <- created
      client <- need(clientOf(facts, 0).use(IO.pure))
      gone <- faults(facts.next(client)(asRequest))
    yield assertEquals(gone, Left(RuntimeError.ClientClosed))
  }

  test("a stopped client whose session is gone is told to stop") {
    withClient((facts, client) =>
      for
        _ <- facts.closePeer(0)
        _ <- facts.stop(client)
        stopped <- need(facts.next(client)(asRequest))
      yield assertEquals(stopped, Next.Stop[Request]())
    )
  }

  // A client opened in a composed transaction would have no control, and `stop` could not reach it:
  // a client is opened only through `client`, which gives it its control in the same step. What
  // its session reads the round trip by is made only there.
  test("a client cannot be opened in a composed transaction") {
    assertEquals(
      compileErrors(
        "created.flatMap(facts => facts.connection.use(connection => facts.client(0, IsBigLedgerPeer.NotBigLedgerPeer, connection)(using failing).use(client => facts.attempt(facts.runtime.takeRequest[Transaction](client))(using failing))))"
      ),
      ""
    )
    assertNotEquals(
      compileErrors(
        "created.flatMap(facts => facts.connection.use(connection => facts.attempt(facts.runtime.openClient[Transaction](0, IsBigLedgerPeer.NotBigLedgerPeer, connection))(using failing)))"
      ),
      ""
    )
    assertNotEquals(
      compileErrors(
        "created.flatMap(facts => facts.connection.use(connection => facts.attempt(facts.runtime.openClient[Transaction](0, IsBigLedgerPeer.NotBigLedgerPeer, FetchFacts.RoundTrips(connection)))(using failing)))"
      ),
      ""
    )
  }

  // A stop can come just after its client was torn down; it must not stay for the runtime's life.
  test("a stop that comes after its client's teardown leaves nothing behind") {
    for
      facts <- created
      client <- need(clientOf(facts, 0).use(IO.pure))
      _ <- facts.stop(client)
      held <- facts.controlled
    yield assertEquals(held, Set.empty[ClientRef[Int]])
  }

  // The reference's client retries its transaction on any change to what it read, signal or not.
  List[(String, (FetchFacts[IO, Int], ClientRef[Int]) => IO[Either[RuntimeError, Next[Request]]])](
    "a request admitted without a signal" -> ((facts, client) =>
      admit(facts, client, 0).map(k => Next.Job((k, body(0))).asRight)
    ),
    "its stop" -> ((facts, client) => facts.stop(client).as(Next.Stop[Request]().asRight)),
    "its peer's removal" -> ((facts, _) => facts.closePeer(0).as(RuntimeError.ClientClosed.asLeft))
  ).foreach((name, wake) =>
    test(s"a waiting client is woken by $name") {
      withClient((facts, client) =>
        for
          control <- TestControl.execute(faults(facts.next(client)(asRequest)))
          _ <- control.tick
          waiting <- control.results
          expected <- wake(facts, client)
          _ <- control.tick
          result <- control.results
        yield
          assertEquals(waiting, None)
          assertEquals(
            result,
            Some(
              Outcome.Succeeded[cats.Id, Throwable, Either[RuntimeError, Next[Request]]](expected)
            )
          )
      )
    }
  )

  // The reference's waiting client is retried by a write of what it read; a lookup or a release of
  // nothing writes nothing (`receiverAttempt`, `releaseAttempt`, `Runtime.hs:465-470, 625-631` at
  // ee9649b0).
  test("a waiting client is not woken by a step that changes nothing") {
    withClient((facts, client) =>
      for
        key <- admit(facts, client, 0)
        _ <- need(facts.takeRequest(client))
        _ <- facts.commitRequest(client, key)
        _ <- need(facts.installReceiver(client, key))
        control <- TestControl.execute(faults(facts.next(client)(asRequest)))
        _ <- control.tick
        parked <- facts.watcher
        _ <- need(facts.receiverAttempt(client))
        _ <- facts.releaseAttempt(stale)
        _ <- control.tick
        woken <- parked.traverse(_.tryGet)
        waiting <- control.results
      yield
        assertEquals(woken, Some(None))
        assertEquals(waiting, None)
    )
  }

  /** Whether `step` leaves a parked client waiting: a client of peer 0 parks in `next` after
    * `setup`, and the watcher it waits on must stay uncompleted through the step.
    */
  def leavesParked[S](setup: FetchFacts[IO, Int] => IO[S])(
      step: (FetchFacts[IO, Int], S) => IO[Unit]
  ): IO[Unit] =
    withClient((facts, client) =>
      for
        prepared <- setup(facts)
        control <- TestControl.execute(faults(facts.next(client)(asRequest)))
        _ <- control.tick
        parked <- facts.watcher
        _ <- step(facts, prepared)
        _ <- control.tick
        woken <- parked.traverse(_.tryGet)
        waiting <- control.results
      yield
        assertEquals(woken, Some(None))
        assertEquals(waiting, None)
    )

  // `takeRequest` on an empty queue writes nothing (`Runtime.hs:375-380` at ee9649b0).
  test("a waiting client is not woken by another's take from an empty queue") {
    leavesParked(facts => need(clientOf(facts, 1).allocated).map(_._1))((facts, other) =>
      need(facts.takeRequest(other)).void
    )
  }

  // What a stop or a close changes is read by the waiting clients; one that changes nothing is not.
  test("a waiting client is not woken by a stop for a client gone or already stopping") {
    leavesParked(facts =>
      for
        gone <- need(clientOf(facts, 1).use(IO.pure))
        stopping <- need(clientOf(facts, 2).allocated).map(_._1)
        _ <- facts.stop(stopping)
      yield (gone, stopping)
    )((facts, clients) => facts.stop(clients._1) >> facts.stop(clients._2))
  }

  test("a waiting client is not woken by a second close") {
    leavesParked(_.close)((facts, _) => facts.close)
  }

  test("a composed wait is woken by a change that gives no signal") {
    withClient((facts, client) =>
      for
        key <- admit(facts, client, 0)
        control <- TestControl.execute(
          need(
            facts.awaitAnswer(
              Stateful[Transaction, RuntimeState[FetchFacts.RoundTrips, Int]]
                .inspect(_.pending.get(Work.Body(point(0))))
            )
          )
        )
        _ <- control.tick
        waiting <- control.results
        claimed <- facts.claimUseful(key)
        _ <- control.tick
        result <- control.results
      yield
        assert(claimed)
        assertEquals(waiting, None)
        assertEquals(
          result,
          Some(
            Outcome.Succeeded[cats.Id, Throwable, PendingClaim[Int]](
              PendingClaim(PendingOwner.Network(key), Acceptance.Submitting)
            )
          )
        )
    )
  }

  // The reference's transaction returns the request it takes: a client cancelled at any step either
  // has the request or left it queued, whether the request was queued before it looked or came
  // while it waited; and so does a client that takes a queued request without waiting. The fiber's
  // body is the call alone: what the caller does with the request after it returns is the caller's
  // (a request lost after that goes with the client's session).
  test("a client cancelled while it takes its next request has it or left it queued") {
    type Taking = (FetchFacts[IO, Int], ClientRef[Int]) => IO[Option[Next[Request]]]
    val next: Taking =
      (facts, client) => facts.next(client)(asRequest)(using failing, failing).map(Some(_))
    val take: Taking =
      (facts, client) => facts.takeRequest(client)(using failing).map(_.map(Next.Job(_)))
    def cancelled(facts: FetchFacts[IO, Int], taking: Taking, before: Boolean) =
      need(clientOf(facts, 0).allocated).flatMap((client, _) =>
        for
          early <- admit(facts, client, 0).whenA(before).as(before)
          waiter <- taking(facts, client).start
          key <- if early then facts.facts.map(_.attempts.firstKey) else admit(facts, client, 0)
          _ <- waiter.cancel
          outcome <- waiter.join
          returned <- outcome.fold(IO.none, IO.raiseError, identity)
          queued <- need(facts.takeRequest(client))
        yield (key, returned, queued.map(_._1))
      )
    val instances = List[(String, IO[Temporal[IO]])](
      "IO" -> IO.pure(Temporal[IO]),
      "map as flatMap" -> TimerCounter.create.widen
    )
    val takers = List[(String, Taking, List[Boolean])](
      ("next", next, List(true, false)),
      ("takeRequest", take, List(true))
    )
    (for
      (instance, made) <- instances
      (name, taking, befores) <- takers
      before <- befores
      seed <- 1L to 200L
    yield (s"$name on $instance", made, taking, before, seed))
      .traverse((instance, made, taking, before, seed) =>
        for
          temporal <- made
          facts <- created(using temporal)
          control <- TestControl
            .execute(cancelled(facts, taking, before), EveryStep, Some(seedOf(seed)))
          _ <- control.tick
          result <- control.results
          (key, returned, queued) <- result match
            case Some(Outcome.Succeeded(value)) => IO.pure(value)
            case other => IO.raiseError(new AssertionError(s"the test did not end: $other"))
        yield
          assert(
            (returned, queued) == (Some(Next.Job((key, body(0)))), None) ||
              (returned, queued) == (None, Some(key)),
            s"$instance, seed $seed, queued before it looked: $before: $returned, $queued"
          )
          ((instance, before), returned.isDefined)
      )
      .map(outcomes =>
        outcomes
          .groupMap(_._1)(_._2)
          .foreach((group, returned) => assertEquals(returned.toSet, Set(true, false), group))
      )
  }

  // The reference builds the wire job in the transaction that takes the request
  // (`nextLeiosFetchJob`, `Client/Replies.hs:397-451` at ee9649b0): a job that cannot be built
  // throws, and the request stays queued.
  test("a request whose job cannot be built stays queued") {
    withClient((facts, client) =>
      for
        key <- admit(facts, client, 0)
        built <- faults(
          facts.next(client)((_, _) => RuntimeError.InvalidRequestGeometry.asLeft[Unit])
        )
        queued <- need(facts.takeRequest(client))
      yield
        assertEquals(built, Left(RuntimeError.InvalidRequestGeometry))
        assertEquals(queued.map(_._1), Some(key))
    )
  }

  test("a closing runtime admits no client and no request") {
    withClient((facts, client) =>
      for
        _ <- facts.close
        refused <- need(facts.enqueue(client, MonotonicTime.of(Duration.Zero), body(0)))
        opened <- faults(clientOf(facts, 1).use(IO.pure))
        stillOpen <- facts.facts.map(_.sessions.keySet)
      yield
        assertEquals(refused, Left(AdmissionRejection.SourceClosed))
        assertEquals(opened, Left(RuntimeError.ClientClosed))
        assertEquals(stillOpen, Set(0))
    )
  }

  // Default settings with 40 bodies need 60,267,344 bytes unread, more than the 60,000,000 the mux
  // admits, though within 64,000,000.
  test("settings beyond what the mux admits unread start no runtime") {
    val settings = FetchSettings.default.copy(bodies = Word32.wrap(40L))
    Handle
      .allow[InvalidFetchSettings](
        FetchFacts.create[IO, Int](settings).as(none[InvalidFetchSettings])
      )
      .rescue(e => IO.some(e))
      .map(refusal => assertEquals(refusal, Some(InvalidFetchSettings.IngressLimitExceeded)))
  }

  test("a replacement client's admission reads its own session's round trip") {
    val sample = RttObservation(TimeSpan.of(100.millis), MonotonicTime.of(Duration.Zero))
    def admitted(facts: FetchFacts[IO, Int], measured: Option[RttObservation]) =
      need(
        clientOf(facts, 0, measured)
          .use(client =>
            admit(facts, client, 0)
              .flatMap(k => facts.facts.map(_.attempts.get(k).map(_.clock.snapshot.source)))
          )
      )
    for
      facts <- created
      first <- admitted(facts, sample.some)
      replacement <- admitted(facts, None)
    yield assertEquals(
      List(first, replacement),
      List(Some(RttSource.KeepAliveSample), Some(RttSource.MissingRtt))
    )
  }

  // The reference reads the connection's round trip in the transaction that admits: with the body
  // credit full, a new sample published and then a release, an admission either comes before the
  // release and is refused, or after both and freezes the new sample.
  test("an admission freezes the round trip of the step that admits it") {
    val old = RttObservation(TimeSpan.of(100.millis), MonotonicTime.of(Duration.Zero))
    val fresh = RttObservation(TimeSpan.of(200.millis), MonotonicTime.of(Duration.Zero))
    def raced(facts: FetchFacts[IO, Int]) =
      for
        connection <- facts.connection.allocated.map(_._1)
        _ <- facts.observeRoundTrip(connection, old)
        allocated <- need(facts.client(0, IsBigLedgerPeer.NotBigLedgerPeer, connection).allocated)
        client = allocated._1
        held <- (0L to 3L).toList.traverse(admit(facts, client, _))
        publisher <- (facts.observeRoundTrip(connection, fresh) >> facts.releaseAttempt(
          held.head
        )).start
        admitted <- need(facts.enqueue(client, MonotonicTime.of(Duration.Zero), body(4)))
        _ <- publisher.join
        clock <- admitted.traverse(k => facts.facts.map(_.attempts.get(k).map(_.clock.snapshot)))
      yield clock.map(_.map(_.roundTrip))
    (1L to 200L).toList
      .traverse(seed =>
        for
          facts <- created
          control <- TestControl.execute(raced(facts), EveryStep, Some(seedOf(seed)))
          _ <- control.tick
          result <- control.results
          outcome <- result match
            case Some(Outcome.Succeeded(value)) => IO.pure(value)
            case other => IO.raiseError(new AssertionError(s"the test did not end: $other"))
        yield
          assert(
            outcome == Left(
              AdmissionRejection.ReservationRejected(AdmissionError.BodyCountLimit)
            ) || outcome == Right(Some(TimeSpan.of(300.millis))),
            s"seed $seed: $outcome"
          )
          outcome.isRight
      )
      .map(admitted => assertEquals(admitted.toSet, Set(true, false)))
  }

  // As the reference's connection takes its round-trip variable with it.
  test("a connection's round trip goes with the connection") {
    val sample = RttObservation(TimeSpan.of(100.millis), MonotonicTime.of(Duration.Zero))
    for
      facts <- created
      gone <- facts.connection.use(c => facts.observeRoundTrip(c, sample).as(c))
      _ <- facts.observeRoundTrip(gone, sample)
      source <- need(
        facts
          .client(0, IsBigLedgerPeer.NotBigLedgerPeer, gone)
          .use(client =>
            admit(facts, client, 0)
              .flatMap(k => facts.facts.map(_.attempts.get(k).map(_.clock.snapshot.source)))
          )
      )
    yield assertEquals(source, Some(RttSource.MissingRtt))
  }

  test("an admitted request's clock has its session's round trip") {
    val sample = RttObservation(TimeSpan.of(100.millis), MonotonicTime.of(Duration.Zero))
    for
      facts <- created
      snapshot <- need(
        clientOf(facts, 0, sample.some)
          .use(client =>
            admit(facts, client, 0)
              .flatMap(k => facts.facts.map(_.attempts.get(k).map(_.clock.snapshot)))
          )
      )
    yield
      assertEquals(snapshot.map(_.roundTrip), Some(TimeSpan.of(150.millis)))
      assertEquals(snapshot.map(_.source), Some(RttSource.KeepAliveSample))
  }

  test("a composed transaction that fails changes nothing and gives no signal") {
    withClient((facts, client) =>
      for
        key <- admit(facts, client, 0)
        _ <- takeReady(facts)
        before <- facts.facts
        failed <- faults(
          facts.attempt(
            facts.runtime.releaseAttempt[Transaction](key) >>
              facts.runtime.installReceiver[Transaction](client, stale)
          )
        )
        after <- facts.facts
        signalled <- takeReady(facts)
      yield
        assertEquals(failed, Left(RuntimeError.ClientClosed))
        assertEquals(after.ledger, before.ledger)
        assertEquals(after.sessions.keySet, before.sessions.keySet)
        assert(!signalled)
    )
  }

  test("a composed transaction is one step") {
    withClient((facts, client) =>
      for
        key <- admit(facts, client, 0)
        token <- facts.atomically(
          facts.runtime
            .claimUseful[Total](key)
            .flatMap(claimed =>
              if claimed then facts.runtime.transferBodyClaim[Total](key) else none.pure[Total]
            )
        )
        after <- facts.facts
      yield
        val local = token.getOrElse(fail("no token"))
        assertEquals(
          after.pending.get(Work.Body(point(0))),
          Some(PendingClaim(PendingOwner.Local(local), Acceptance.Submitting))
        )
    )
  }

object FetchFactsSuite:
  /** A request taken, as the job the tests build from it. */
  type Request = (AttemptKey[Int], FetchRequest)
  val asRequest: (AttemptKey[Int], FetchRequest) => Either[RuntimeError, Request] =
    (key, request) => (key, request).asRight

  type Transaction[A] =
    xyz.kd5ujc.scarab.consensus.leios.fetch.FetchRuntime.Transact[FetchFacts.RoundTrips, Int, A]
  type Total[A] =
    xyz.kd5ujc.scarab.consensus.leios.fetch.FetchRuntime.Step[FetchFacts.RoundTrips, Int, A]

  /** A runtime whose fibers yield every other step, the most often there is. */
  private val EveryStep: IORuntimeConfig = IORuntimeConfig(1, 2)

  private def seedOf(n: Long): String =
    Base64.getEncoder.encodeToString(n.toString.getBytes(StandardCharsets.UTF_8))

  /** Facts for the default settings, on the instance given. */
  def created(using Temporal[IO]): IO[FetchFacts[IO, Int]] =
    Handle
      .allow[InvalidFetchSettings](FetchFacts.create[IO, Int](FetchSettings.default))
      .rescue(e => IO.raiseError(new AssertionError(s"settings refused: $e")))

  /** The result of a fault-free program, or its fault. */
  def faults[A](body: Raise[IO, RuntimeError] ?=> IO[A]): IO[Either[RuntimeError, A]] =
    Handle.allow[RuntimeError](body.map(_.asRight[RuntimeError])).rescue(e => IO.pure(e.asLeft[A]))

  /** A fault fails the test, with nothing after the step that raised it: for a fiber whose body
    * must end where the transition does.
    */
  val failing: Raise[IO, RuntimeError] = new Raise[IO, RuntimeError]:
    def functor: cats.Functor[IO] = cats.Functor[IO]
    def raise[E2 <: RuntimeError, A](e: E2): IO[A] =
      IO.raiseError(new AssertionError(s"runtime fault: $e"))

  def need[A](body: Raise[IO, RuntimeError] ?=> IO[A]): IO[A] =
    faults(body).flatMap(
      _.fold(e => IO.raiseError(new AssertionError(s"runtime fault: $e")), IO.pure)
    )

  /** `takeRuntimeReady`: takes the signal if it is given, with no timer. */
  def takeReady(facts: FetchFacts[IO, Int]): IO[Boolean] =
    facts.readiness
      .waitForWakeup(Some(MonotonicTime.of(Duration.Zero)))
      .map(_ == WakeReason.Signalled)

  def withClient[A](test: (FetchFacts[IO, Int], ClientRef[Int]) => IO[A]): IO[A] =
    created
      .flatMap(facts => need(clientOf(facts, 0).use(test(facts, _))))

  /** A client of `peer` on a connection of its own, which measured `measured` if anything. */
  def clientOf(facts: FetchFacts[IO, Int], peer: Int, measured: Option[RttObservation] = None)(using
      Raise[IO, RuntimeError]
  ): cats.effect.Resource[IO, ClientRef[Int]] =
    facts.connection.flatMap(connection =>
      cats.effect.Resource.eval(measured.traverse_(facts.observeRoundTrip(connection, _))) >>
        facts.client(peer, IsBigLedgerPeer.NotBigLedgerPeer, connection)
    )

  /** `runtimeFixture`: a client of peer 0 with a body of 1000 bytes admitted, and the signal taken.
    */
  def runtimeFixture: cats.effect.Resource[IO, (FetchFacts[IO, Int], AttemptKey[Int])] =
    for
      facts <- cats.effect.Resource.eval(created)
      client <- cats.effect.Resource
        .eval(
          need(clientOf(facts, 0).allocated)
        )
        .flatMap((client, release) => cats.effect.Resource.make(IO.pure(client))(_ => release))
      key <- cats.effect.Resource.eval(admit(facts, client, 0) <* facts.readiness.await)
    yield (facts, key)

  def admit(facts: FetchFacts[IO, Int], client: ClientRef[Int], slot: Long): IO[AttemptKey[Int]] =
    need(facts.enqueue(client, MonotonicTime.of(Duration.Zero), body(slot))).flatMap(
      _.fold(reason => IO.raiseError(new AssertionError(s"admission rejected: $reason")), IO.pure)
    )

  private val hash: EbHash = EbHash.fromBytes(Bytes(Vector.fill(32)(0.toByte)))
  def point(slot: Long): EbPoint = EbPoint(Word64.fromUnsigned(slot), hash)
  def body(slot: Long): FetchRequest =
    FetchRequest.Body(point(slot), BytesSize.wrap(1000L), EbBounds.zero)

  /** A request no client made. */
  val stale: AttemptKey[Int] =
    AttemptKey(
      99,
      xyz.kd5ujc.scarab.consensus.leios.fetch.Invocation.first,
      xyz.kd5ujc.scarab.consensus.leios.fetch.Ordinal.first
    )

  /** `observedWait`: what ended the wait, and when. */
  def observedWait(
      ready: Readiness[IO],
      deadline: Option[FiniteDuration]
  ): IO[(FiniteDuration, WakeReason)] =
    ready.waitForWakeup(deadline.map(MonotonicTime.of)).flatMap(r => IO.monotonic.tupleRight(r))

  /** `clockDeadline`. */
  def deadlineOf(clock: RequestClock): Option[MonotonicTime] = clock.expiry match
    case Expiry.Fired   => None
    case Expiry.Pending => clock.deadline

  /** `initialClock`: overdue at 200 ms. */
  val initialClock: RequestClock = RequestClock
    .of(
      TimingSnapshot(
        TimeSpan.of(100.millis),
        TimeSpan.of(50.millis),
        TimeSpan.of(100.millis),
        RttSource.KeepAliveSample
      )
    )
    .sent(MonotonicTime.of(Duration.Zero), Pipelining.Continuous)
    .activate(None, None)

  /** The result of a program that has ended, with no timer of its left. */
  def ended[A](control: TestControl[A])(using munit.Location): IO[A] =
    for
      result <- control.results
      left <- control.nextInterval
      value <- result match
        case Some(Outcome.Succeeded(value)) => IO.pure(value)
        case other => IO.raiseError(new AssertionError(s"the wait did not end: $other"))
    yield
      munit.Assertions.assertEquals(left, Duration.Zero, "a timer outlives the wait")
      value

  /** Moves the clock from timer to timer until the program ends. */
  def run(control: TestControl[?]): IO[Unit] =
    control.tick >> control.results
      .map(_.isEmpty)
      .ifM(
        control.nextInterval.flatMap(next =>
          IO.raiseWhen(next == Duration.Zero)(new AssertionError("the wait never ends")) >>
            control.advance(next) >> run(control)
        ),
        IO.unit
      )
