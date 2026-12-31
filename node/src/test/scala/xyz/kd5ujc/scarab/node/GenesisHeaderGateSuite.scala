// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{Deferred, IO, Ref}
import fs2.concurrent.SignallingRef
import cats.effect.testkit.TestControl
import cats.mtl.{Ask, Stateful, Tell}
import cats.syntax.all.*
import scala.annotation.unused
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.{
  BlockRef,
  ChainSelection,
  Compute,
  HeaderRules,
  SelectView,
  VolatileChain
}
import xyz.kd5ujc.scarab.consensus.HeaderRules.Outcome
import xyz.kd5ujc.scarab.consensus.state.ProtocolState
import xyz.kd5ujc.scarab.ledger.{Fixtures, GenesisInternalProblem, Header}
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.network.genesis.{LeakyBucket, LimitOnPatience}
import xyz.kd5ujc.scarab.protocol.{ChainSync, Era}

class GenesisHeaderGateSuite extends FailsOnUncaught:
  private given Tell[IO, GenesisInternalProblem] with
    val functor = summon[cats.Functor[IO]]
    def tell(problem: GenesisInternalProblem): IO[Unit] =
      IO.raiseError(new AssertionError(problem.message))
  private def at(height: BigInt): NodeHeaderState = NodeHeaderState.Shelley(
    ProtocolState.initial(Era.Babbage, Bytes.empty),
    Era.Babbage,
    None,
    Some(height)
  )
  private def model(
      horizon: Int,
      timeHorizon: Option[Int] = None
  ): HeaderRules[BigInt, NodeHeaderState] & HeaderRules.Timing[BigInt, NodeHeaderState] =
    new HeaderRules[BigInt, NodeHeaderState] with HeaderRules.Timing[BigInt, NodeHeaderState]:
      def tiebreaker(@unused anchor: BigInt): ChainSelection.Tiebreaker =
        ChainSelection.Tiebreaker.Unrestricted
      def prepareValidation(
          anchor: BigInt,
          tip: Option[BlockRef],
          previous: NodeHeaderState,
          header: Header
      ): HeaderRules.Prepared[NodeHeaderState] =
        if header.blockNo > anchor + horizon then
          HeaderRules.Prepared.Unknown(HeaderRules.ForecastReason.Horizon(header.slot, anchor))
        else HeaderRules.Prepared.Check(() => validate(anchor, tip, previous, header))
      def forecastTime(
          anchor: BigInt,
          @unused tip: Option[BlockRef],
          @unused previous: NodeHeaderState,
          header: Header
      ): HeaderRules.TimeForecast =
        if timeHorizon.exists(window => header.blockNo > anchor + window) then
          HeaderRules.TimeForecast.Unknown(HeaderRules.ForecastReason.Horizon(header.slot, anchor))
        else HeaderRules.TimeForecast.Known(header.slot * BigInt(10).pow(12))
      def at(state: BigInt): NodeHeaderState = GenesisHeaderGateSuite.this.at(state)
      def validate(
          anchor: BigInt,
          @unused tip: Option[BlockRef],
          @unused previous: NodeHeaderState,
          header: Header
      ): Outcome[NodeHeaderState] =
        if header.blockNo > anchor + horizon then
          Outcome.Later(HeaderRules.ForecastReason.Horizon(header.slot, anchor))
        else Outcome.Valid(at(header.blockNo))
  private def selected(
      state: Ref[IO, VolatileChain[BigInt]],
      headers: Vector[Header]
  ): Ask[IO, ChainSelection.Local] =
    new Ask[IO, ChainSelection.Local]:
      val applicative = summon[cats.Applicative[IO]]
      def ask[E2 >: ChainSelection.Local]: IO[E2] = state.get.map { c =>
        def view(ref: BlockRef): SelectView = headers
          .find(_.point == ref.point)
          .fold(fail(s"missing selection fixture ${ref.point}"))(SelectView.of)
        ChainSelection.Local(
          c.anchor.point,
          c.anchor.block.fold(SelectView(-1, 0, None, 0, None))(view),
          c.blocks.map((ref, _) => ChainSelection.LocalBlock(ref.point, view(ref)))
        )
      }

  private def chain(headers: Vector[Header], k: Int): IO[VolatileChain[BigInt]] =
    headers.foldLeftM(VolatileChain.genesis[BigInt](k, -1)) { (before, header) =>
      IO.fromEither(
        before.extend(header, header.blockNo).leftMap(e => new AssertionError(e.message))
      ).map(_._1)
    }

  // issue 567 (H7): the session's own channel, which ends that connection; the suite's node-wide
  // channel fails the test if it is told
  test("an invariant met on a session's chain is told to that connection, not to the node") {
    val headers = Fixtures.chain(3)
    for
      applied <- chain(headers, 50)
      state <- Ref.of[IO, VolatileChain[BigInt]](applied)
      given Stateful[IO, VolatileChain[BigInt]] = RefStateful(state)
      given Ask[IO, ChainSelection.Local] = selected(state, headers)
      told <- Deferred[IO, GenesisInternalProblem]
      check = HeaderCheck
        .forGenesisChain[IO, BigInt](model(100), Compute.inline[IO], 100)
        .withInvariant(problem => told.complete(problem).void)
      off = Fixtures.chain(1, salt = 9).head.point
      problem <- check.start(off).background.use(_ => told.get.timeout(5.seconds))
    yield assertEquals(problem, GenesisInternalProblem.HeaderSelectionUnavailable(off))
  }

  // #54: the Leios build's ChainSync handling is given each validated header with the header
  // state as of its predecessor (`leiosMsgRollForwardCallback`, ouroboros-consensus 2416493b
  // `MiniProtocol/ChainSync/Client.hs` 1576-1586)
  test("each validated header goes to the Leios handling with its predecessor's header state") {
    val headers = Fixtures.chain(4)
    for
      applied <- chain(headers.take(2), 50)
      state <- Ref.of[IO, VolatileChain[BigInt]](applied)
      given Stateful[IO, VolatileChain[BigInt]] = RefStateful(state)
      given Ask[IO, ChainSelection.Local] = selected(state, headers)
      seen <- Ref.of[IO, Vector[(BigInt, NodeHeaderState)]](Vector.empty)
      leios = new LeiosChainSync[IO]:
        def rolledForwardLeios(
            header: xyz.kd5ujc.scarab.ledger.LeiosHeader,
            predecessor: NodeHeaderState
        )(using cats.mtl.Raise[IO, xyz.kd5ujc.scarab.ledger.PeerError]): IO[Unit] = IO.unit
        override def rolledForward(header: Header, predecessor: NodeHeaderState)(using
            cats.mtl.Raise[IO, xyz.kd5ujc.scarab.ledger.PeerError]
        ): IO[Unit] = seen.update(_ :+ (header.blockNo -> predecessor))
        def jumped(
            anchor: ChainSync.Point,
            batch: Vector[(Header, Option[NodeHeaderState])]
        )(using cats.mtl.Raise[IO, xyz.kd5ujc.scarab.ledger.PeerError]): IO[Unit] = IO.unit
      clock = new SlotClock[IO]:
        def now = IO.pure(java.time.Instant.parse("2100-01-01T00:00:00Z"))
        def geometry = IO.raiseError(new AssertionError("canonical timing reads no geometry"))
      // composed as the node composes it: the clock's wrapper, the connection's invariant, then the
      // connection's Leios handling (`Main`, `OutboundPeers`)
      gate <- HeaderClock
        .grafting[IO](
          clock,
          HeaderCheck.forNodeChain[IO, BigInt](model(100), Compute.inline[IO], 100)
        )
        .withInvariant(problem => IO.raiseError(new AssertionError(problem.message)))
        .withLeios(leios)
        .start(applied.tip)
      accepted <- Fault.fiber(
        gate.accept(headers.drop(2).map(SyncEvent.RollForward(_, ChainSync.Tip.Origin)))
      )
      calls <- seen.get
    yield
      assertEquals(accepted, Right(()))
      assertEquals(
        calls,
        Vector(
          headers(2).blockNo -> at(headers(1).blockNo),
          headers(3).blockNo -> at(headers(2).blockNo)
        )
      )
  }

  test("canonical snapshots include and can graft the local immutable-to-intersection prefix") {
    val headers = Fixtures.chain(5)
    for
      applied <- chain(headers.take(4), 50)
      state <- Ref.of[IO, VolatileChain[BigInt]](applied)
      given Stateful[IO, VolatileChain[BigInt]] = RefStateful(state)
      given Ask[IO, ChainSelection.Local] = selected(state, headers)
      gate <- HeaderCheck
        .forGenesisChain[IO, BigInt](model(100), Compute.inline[IO], 100)
        .startGrafting(applied.tip)
      original <- gate.snapshot
      snapshot <- IO.fromOption(original)(new AssertionError("canonical snapshot missing"))
      _ <- IO(assertEquals(snapshot.points, ChainSync.Point.Origin +: headers.take(4).map(_.point)))
      // a snapshot is the gate's own history, not a copy of it, so a second one is the same value
      // (issue 810: each snapshot copied every entry)
      again <- gate.snapshot
      _ <- IO(assert(again.exists(_ eq snapshot), "a second snapshot copied the history"))
      local <- summon[Ask[IO, ChainSelection.Local]].ask[ChainSelection.Local]
      result <- gate.graft(snapshot, headers(1).point, local)
      _ <- IO(assertEquals(result, Right(())))
      restored <- gate.snapshot
      _ <- IO {
        assertEquals(
          restored.map(_.points),
          Some(ChainSync.Point.Origin +: headers.take(2).map(_.point))
        )
        assertEquals(restored.flatMap(_.tipState), Some(at(headers(1).blockNo)))
      }
      accepted <- Fault.fiber(
        gate.acceptOrRestart(Vector(SyncEvent.RollForward(headers(2), ChainSync.Tip.Origin)))
      )
      _ <- IO(assertEquals(accepted, Right(HeaderGate.Acceptance.Accepted)))
      counts <- gate.counts
      _ <- IO(assertEquals(counts, HeaderGate.Counts(1, 0, 0)))
      missing = Fixtures.chain(1, salt = 9).head.point
      refused <- gate.graft(snapshot, missing, local)
      _ <- IO(assertEquals(refused, Left(HeaderCheck.GraftError.MissingPoint(missing))))
      noState <- gate.graft(snapshot.copy(baseState = None), snapshot.base, local)
      _ <- IO(assertEquals(noState, Left(HeaderCheck.GraftError.MissingState(snapshot.base))))
      noView <- gate.graft(snapshot.copy(baseView = None), snapshot.base, local)
      _ <- IO(assertEquals(noView, Left(HeaderCheck.GraftError.MissingSelection(snapshot.base))))
    yield ()
  }

  test(
    "a forecast wait ends with typed reintersection when the retained common ledger disappears"
  ) {
    TestControl.executeEmbed {
      val headers = Fixtures.chain(4)
      for
        applied <- chain(headers.take(2), 50)
        replacement <- chain(Fixtures.chain(5, salt = 9), 2)
        state <- Ref.of[IO, VolatileChain[BigInt]](applied)
        given Stateful[IO, VolatileChain[BigInt]] = RefStateful(state)
        given Ask[IO, ChainSelection.Local] = selected(
          state,
          headers ++ Fixtures.chain(5, salt = 9)
        )
        _ <- LimitOnPatience
          .resource[IO](LeakyBucket.Config.disabled, IO.unit, error => IO(fail(error.message)))
          .use { patience =>
            val check = HeaderCheck
              .forGenesisChain[IO, BigInt](model(1), Compute.inline[IO], 100, poll = 1.millis)
              .withPatience(patience)
            for
              gate <- check.start(applied.tip)
              _ <- Fault.fiber(
                gate.accept(Vector(SyncEvent.RollForward(headers(2), ChainSync.Tip.Origin)))
              )
              waiting <- Fault
                .fiber(
                  gate
                    .acceptOrRestart(
                      Vector(SyncEvent.RollForward(headers(3), ChainSync.Tip.Origin))
                    )
                )
                .start
              _ <- IO.sleep(2.millis)
              _ <- state.set(replacement)
              outcome <- waiting.joinWithNever
              _ <- IO(assertEquals(outcome, Right(HeaderGate.Acceptance.Restart(headers(2).point))))
              bucket <- patience.snapshot
              _ <- IO(assert(!bucket.paused))
              counts <- gate.counts
              _ <- IO(assertEquals(counts.validated, 1L))
            yield ()
          }
      yield ()
    }
  }

  test("disabled patience parks forecasts on publication without polling and remains cancelable") {
    TestControl.executeEmbed {
      val headers = Fixtures.chain(4)
      for
        applied <- chain(headers.take(2), 50)
        advanced <- chain(headers.take(3), 50)
        state <- Ref.of[IO, VolatileChain[BigInt]](applied)
        versions <- SignallingRef[IO, Long](0L)
        reads <- Ref.of[IO, Int](0)
        given Stateful[IO, VolatileChain[BigInt]] = RefStateful(state)
        base = selected(state, headers)
        given Ask[IO, ChainSelection.Local] = new Ask[IO, ChainSelection.Local]:
          val applicative = summon[cats.Applicative[IO]]
          def ask[E2 >: ChainSelection.Local]: IO[E2] = reads.update(_ + 1) *> base.ask[E2]
        changes = new HeaderCheck.Changes[IO]:
          def revision = versions.get
          def changed(after: Long) =
            versions.discrete.filter(_ != after).take(1).compile.lastOrError
        check = HeaderCheck.forGenesisChain[IO, BigInt](
          model(1, Some(1)),
          Compute.inline[IO],
          100,
          changes = Some(changes)
        )
        gate <- check.start(applied.tip)
        _ <- Fault.fiber(
          gate.accept(Vector(SyncEvent.RollForward(headers(2), ChainSync.Tip.Origin)))
        )
        waiting <- gate.forecastTime(headers(3)).start
        _ <- IO.sleep(1.millis)
        before <- reads.get
        _ <- IO.sleep(100.millis)
        after <- reads.get
        _ = assertEquals(after, before)
        _ <- waiting.cancel
        resumed <- gate.forecastTime(headers(3)).start
        _ <- IO.sleep(1.millis)
        _ <- state.set(advanced) *> versions.update(_ + 1)
        outcome <- resumed.joinWithNever
      yield assertEquals(
        outcome,
        Some(HeaderGate.TimeForecast.Known(headers(3).slot * BigInt(10).pow(12)))
      )
    }
  }

  test("forecast refusal compares the validated candidate, excluding the incoming header") {
    TestControl.executeEmbed {
      val headers = Fixtures.chain(4)
      for
        applied <- chain(headers.take(2), 50)
        state <- Ref.of[IO, VolatileChain[BigInt]](applied)
        given Stateful[IO, VolatileChain[BigInt]] = RefStateful(state)
        given Ask[IO, ChainSelection.Local] = selected(state, headers)
        gate <- HeaderCheck
          .forGenesisChain[IO, BigInt](model(0), Compute.inline[IO], 100)
          .start(applied.tip)
        result <- Fault.fiber(
          gate.acceptOrRestart(Vector(SyncEvent.RollForward(headers(2), ChainSync.Tip.Origin)))
        )
        _ <- IO(
          assertEquals(
            result,
            Left(
              Fault.Failed(
                xyz.kd5ujc.scarab.ledger.PeerError.Genesis(
                  xyz.kd5ujc.scarab.ledger.PeerError.GenesisProblem
                    .CandidateTooSparse(applied.tip, applied.tip, applied.tip)
                )
              )
            )
          )
        )
      yield ()
    }
  }

  test("an unavailable time forecast applies the same native sparse-candidate refusal") {
    TestControl.executeEmbed {
      val headers = Fixtures.chain(4)
      for
        applied <- chain(headers.take(2), 50)
        state <- Ref.of[IO, VolatileChain[BigInt]](applied)
        given Stateful[IO, VolatileChain[BigInt]] = RefStateful(state)
        given Ask[IO, ChainSelection.Local] = selected(state, headers)
        gate <- HeaderCheck
          .forGenesisChain[IO, BigInt](model(100, Some(0)), Compute.inline[IO], 100)
          .start(applied.tip)
        result <- gate.forecastTime(headers(2))
        _ <- IO(
          assertEquals(
            result,
            Some(
              HeaderGate.TimeForecast.Refused(
                xyz.kd5ujc.scarab.ledger.PeerError.GenesisProblem
                  .CandidateTooSparse(applied.tip, applied.tip, applied.tip)
              )
            )
          )
        )
      yield ()
    }
  }

  test(
    "FindIntersect uses the fragment and exact selection views captured before the local chain switches forks"
  ) {
    val offered = Fixtures.chain(5)
    val replacement = Fixtures.chain(5, salt = 19)
    for
      original <- chain(offered.take(4), 50)
      state <- Ref.of[IO, VolatileChain[BigInt]](original)
      given Stateful[IO, VolatileChain[BigInt]] = RefStateful(state)
      given Ask[IO, ChainSelection.Local] = selected(state, offered ++ replacement)
      check = HeaderCheck.forGenesisChain[IO, BigInt](model(100), Compute.inline[IO], 100)
      captured <- check.capture.flatMap(c =>
        IO.fromOption(c)(new AssertionError("missing canonical capture"))
      )
      _ = assertEquals(
        captured.points,
        offered.take(4).reverse.map(_.point) :+ ChainSync.Point.Origin
      )
      switched <- chain(replacement.take(4), 50)
      _ <- state.set(switched)
      gate <- captured.start(offered(1).point)
      snapshot <- gate.snapshot.flatMap(c =>
        IO.fromOption(c)(new AssertionError("missing snapshot"))
      )
      _ = assertEquals(snapshot.points, ChainSync.Point.Origin +: offered.take(2).map(_.point))
      _ = assertEquals(snapshot.baseView.map(_.value), Some(SelectView.of(offered(1))))
      _ = assert(snapshot.prefix.forall(_.view.nonEmpty))
      capturedSelection <- gate.intersectionSelection
      _ = assert(capturedSelection.exists(_.contains(offered(3).point)))
      _ = assert(!capturedSelection.exists(_.contains(replacement(3).point)))
      accepted <- Fault.fiber(
        gate.acceptOrRestart(Vector(SyncEvent.RollForward(offered(2), ChainSync.Tip.Origin)))
      )
      _ = assertEquals(accepted, Right(HeaderGate.Acceptance.Accepted))
      refreshed <- gate.intersectionSelection
      _ = assert(refreshed.exists(_.contains(replacement(3).point)))
    yield ()
  }

  test(
    "rollback outside the captured candidate ends normally even if the new local fork contains it"
  ) {
    val offered = Fixtures.chain(5)
    val replacement = Fixtures.chain(5, salt = 19)
    for
      original <- chain(offered.take(4), 50)
      state <- Ref.of[IO, VolatileChain[BigInt]](original)
      given Stateful[IO, VolatileChain[BigInt]] = RefStateful(state)
      given Ask[IO, ChainSelection.Local] = selected(state, offered ++ replacement)
      check = HeaderCheck.forGenesisChain[IO, BigInt](model(100), Compute.inline[IO], 100)
      captured <- check.capture.flatMap(c =>
        IO.fromOption(c)(new AssertionError("missing canonical capture"))
      )
      switched <- chain(replacement.take(4), 50)
      _ <- state.set(switched)
      gate <- captured.start(offered(1).point)
      outcome <- Fault.fiber(
        gate.acceptOrRestart(
          Vector(SyncEvent.RollBackward(replacement(1).point, ChainSync.Tip.Origin))
        )
      )
      _ = assertEquals(outcome, Right(HeaderGate.Acceptance.End(replacement(1).point)))
      snapshot <- gate.snapshot
      _ = assertEquals(snapshot.map(_.tipPoint), Some(offered(1).point))
    yield ()
  }

  // issue 810: while a session waits for local capacity no header is recorded, so the gate follows
  // our chain itself, as the reference's client does whenever our chain changes
  // (`intersectsWithCurrentChain`, ouroboros-consensus 82ecba329 MiniProtocol/ChainSync/Client.hs
  // 942-992)
  test("a gate follows our chain between headers: trimmed to its anchor, or no longer through it") {
    val headers = Fixtures.chain(10)
    val fork = Fixtures.chain(6, salt = 7, from = Some(headers(1)))
    for
      applied <- chain(headers.take(2), 2)
      state <- Ref.of[IO, VolatileChain[BigInt]](applied)
      given Stateful[IO, VolatileChain[BigInt]] = RefStateful(state)
      given Ask[IO, ChainSelection.Local] = selected(state, headers ++ fork)
      gate <- HeaderCheck
        .forNodeChain[IO, BigInt](model(100), Compute.inline[IO], 100)
        .start(applied.tip)
      accepted <- Fault.fiber(
        gate.accept(headers.slice(2, 8).map(SyncEvent.RollForward(_, ChainSync.Tip.Origin)))
      )
      before <- gate.snapshot
      // our chain adopts the peer's headers; with k = 2 its anchor moves to the sixth
      adopted <- chain(headers.take(8), 2)
      _ <- state.set(adopted)
      trimmed <- gate.followOurChain
      after <- gate.snapshot
      known <- gate.intersectionSelection
      again <- gate.followOurChain
      // our chain leaves the peer's for a fork after the second header, its anchor off the history
      forked <- chain(headers.take(2) ++ fork, 2)
      _ <- state.set(forked)
      lost <- gate.followOurChain
      kept <- gate.snapshot
    yield
      assertEquals(accepted, Right(()))
      assertEquals(before.map(_.base), Some(applied.tip))
      assertEquals(trimmed, HeaderGate.Following.Trimmed)
      assertEquals(after.map(_.base), Some(adopted.anchor.point))
      assertEquals(after.map(_.tipPoint), Some(headers(7).point))
      assertEquals(known.map(_.anchor), Some(adopted.anchor.point))
      assertEquals(again, HeaderGate.Following.Unchanged)
      assertEquals(lost, HeaderGate.Following.NoLongerIntersects(headers(7).point))
      // the history is left as it was, for the next header to find a new intersection
      assertEquals(kept.map(_.base), Some(adopted.anchor.point))
  }

  test("a gate's wait for our chain's change completes at the change after it was taken") {
    val headers = Fixtures.chain(3)
    (Deferred[IO, Unit], Ref.of[IO, Boolean](false)).flatMapN { (release, finished) =>
      val program =
        for
          applied <- chain(headers, 50)
          state <- Ref.of[IO, VolatileChain[BigInt]](applied)
          given Stateful[IO, VolatileChain[BigInt]] = RefStateful(state)
          given Ask[IO, ChainSelection.Local] = selected(state, headers)
          revisions <- SignallingRef.of[IO, Long](0L)
          changes = new HeaderCheck.Changes[IO]:
            def revision: IO[Long] = revisions.get
            def changed(after: Long): IO[Long] =
              revisions.discrete.dropWhile(_ <= after).head.compile.lastOrError
          gate <- HeaderCheck
            .forNodeChain[IO, BigInt](model(100), Compute.inline[IO], 100, changes = Some(changes))
            .start(applied.tip)
          // the wait is taken first; our chain changes only once it is parked
          waiting <- gate.ourChainChanged.flatMap(IO.fromOption(_)(new AssertionError("no wait")))
          _ <- (waiting *> finished.set(true)).start
          _ <- release.get
          _ <- revisions.update(_ + 1)
          // without a change source the gate waits by its poll, as its forecast waits do
          polled <- HeaderCheck
            .forNodeChain[IO, BigInt](model(100), Compute.inline[IO], 100)
            .start(applied.tip)
            .flatMap(_.ourChainChanged)
        yield polled.isDefined
      TestControl.execute(program).flatMap { control =>
        for
          // every fiber runs to its wait at the same instant: the wait is still pending
          _ <- control.tick
          early <- finished.get
          _ <- release.complete(())
          _ <- control.tick
          late <- finished.get
          result <- control.results
        yield
          assertEquals(early, false)
          assertEquals(late, true)
          assertEquals(result, Some(cats.effect.kernel.Outcome.succeeded(cats.Id(true))))
      }
    }
  }

  test("a gate's wait counts our chain's changes from when it was taken, not from when it runs") {
    val headers = Fixtures.chain(3)
    TestControl.executeEmbed {
      for
        applied <- chain(headers, 50)
        state <- Ref.of[IO, VolatileChain[BigInt]](applied)
        given Stateful[IO, VolatileChain[BigInt]] = RefStateful(state)
        given Ask[IO, ChainSelection.Local] = selected(state, headers)
        revisions <- SignallingRef.of[IO, Long](0L)
        changes = new HeaderCheck.Changes[IO]:
          def revision: IO[Long] = revisions.get
          def changed(after: Long): IO[Long] =
            revisions.discrete.dropWhile(_ <= after).head.compile.lastOrError
        gate <- HeaderCheck
          .forNodeChain[IO, BigInt](model(100), Compute.inline[IO], 100, changes = Some(changes))
          .start(applied.tip)
        // taken, then our chain changes, and only then is the wait run: it has already seen the
        // change (a wait that read the revision when run would never end here)
        waiting <- gate.ourChainChanged.flatMap(IO.fromOption(_)(new AssertionError("no wait")))
        _ <- revisions.update(_ + 1)
        _ <- waiting
      yield ()
    }
  }
