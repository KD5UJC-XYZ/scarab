// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network.selection

import munit.FunSuite
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.network.OutboundLimit
import xyz.kd5ujc.scarab.protocol.ConnectionState.Provenance

/** The decision function by example, one reference rule per test. */
class PeerSelectionSuite extends FunSuite:
  private type S = GovernorState[Int]

  private val config =
    RootConfig(false, DiffusionMode.InitiatorAndResponder, Provenance.Outbound, false)
  private val t0: Time = Duration.Zero

  private def group(hot: Int, warm: Int, members: Int*): RootGroupSpec[Int] =
    RootGroupSpec(hot, warm, members.toList.map(_ -> config))

  private def start(
      groups: List[RootGroupSpec[Int]],
      targets: Targets = Targets.relay,
      bootstrap: Boolean = false,
      seed: Long = 1L
  ): S =
    GovernorState
      .initial[Int](
        seed,
        LocalRoots.fromGroups(groups),
        targets,
        Sensitivity.initial(
          if bootstrap then BootstrapPeers.Use(BootstrapSources(BigInt(0)))
          else BootstrapPeers.DontUse
        )
      )

  /** Decide until the governor has nothing to do now; the jobs it started and the final state. */
  private def settle(st0: S, now: Time): (S, List[Job[Int]], List[Trace[Int]]) =
    @scala.annotation.tailrec
    def go(
        st: S,
        jobs: List[Job[Int]],
        traces: List[Trace[Int]],
        fuel: Int
    ): (S, List[Job[Int]], List[Trace[Int]]) =
      require(fuel > 0, "the governor did not settle")
      PeerSelection.decide(st, now) match
        case Step.Act(d)     => go(d.state, jobs ++ d.jobs, traces ++ d.traces, fuel - 1)
        case Step.Idle(s, _) => (s, jobs, traces)
    go(st0, Nil, Nil, 100)

  private def complete(st: S, outcome: Outcome[Int], now: Time): S =
    PeerSelection.apply(st, Event.Completed(outcome), now).state

  private def statusOf(st: S, peer: Int): Status = st.peers(peer).status

  /** The world where every job succeeds at once: settle, complete the jobs, until nothing is left.
    */
  private def autopilot(st0: S, now: Time): (S, List[Trace[Int]]) =
    @scala.annotation.tailrec
    def go(st: S, traces: List[Trace[Int]], fuel: Int): (S, List[Trace[Int]]) =
      require(fuel > 0, "the world did not settle")
      val (settled, jobs, more) = settle(st, now)
      if jobs.isEmpty then (settled, traces ++ more)
      else
        val done = jobs.foldLeft(settled) { (s, job) =>
          val outcome: Option[Outcome[Int]] = job match
            case Job.Connect(p, _, _, generation) => Some(Outcome.Connected(p, generation))
            case Job.Activate(p, _, _)            => Some(Outcome.Activated(p))
            case Job.Deactivate(p)                => Some(Outcome.Deactivated(p))
            case Job.Close(p, _)                  => Some(Outcome.Closed(p))
            case Job.RequestRoots(_, _)           => Some(Outcome.RootsFailed())
            case Job.RequestBigLedger(_)          => Some(Outcome.BigLedgerFailed())
            case Job.Share(id, _, peers) =>
              Some(Outcome.Shared(id, peers.map(_ -> PeerShare.Result.NotRegistered())))
            // the connection manager's business: nothing comes back to the governor
            case Job.Exempt(_) => None
          outcome.fold(s)(complete(s, _, now))
        }
        go(done, traces ++ more, fuel - 1)
    go(st0, Nil, 50)

  test("local roots are connected and activated up to their valencies, in the reference's steps") {
    val (st1, jobs1, _) = settle(start(List(group(2, 3, 1, 2, 3, 4))), t0)
    // the group wants three established: three connects, and not the fourth
    val connects = jobs1.collect { case Job.Connect(p, _, _, _) => p }
    assertEquals(connects.size, 3)
    assert(connects.forall(p => statusOf(st1, p) == Status.Connecting))
    assertEquals(st1.view(t0).counters.coldPromotions, 3)

    val st2 = connects.foldLeft(st1)((s, p) => complete(s, Outcome.Connected(p), t0))
    val (st3, jobs3, _) = settle(st2, t0)
    val activates = jobs3.collect { case Job.Activate(p, _, _) => p }
    assertEquals(activates.size, 2)
    val st4 = activates.foldLeft(st3)((s, p) => complete(s, Outcome.Activated(p), t0))
    val counters = st4.view(t0).counters
    assertEquals((counters.hot, counters.warm, counters.cold), (2, 1, 1))
    // everything is at target: nothing more to do
    assertEquals(settle(st4, t0)._2, Nil)
  }

  test(
    "the governor's dials of its local roots are left out of the outbound limit, the others counted"
  ) {
    val targets = Targets.validated(4, 20, 4, 0, 0, 0, 0).toOption.get
    val (st1, jobs1, _) = settle(start(List(group(1, 2, 1, 2)), targets), t0)
    val st2 =
      complete(st1, Outcome.RootsFound(PublicRoots(Set(11, 12), Set.empty[Int]), 3.minutes), t0)
    val (st3, jobs2, _) = settle(st2, t0)
    val dialled = (jobs1 ++ jobs2).collect { case Job.Connect(p, _, _, _) => p }.toSet
    assertEquals(dialled, Set(1, 2, 11, 12))
    assertEquals(
      dialled.toList.sorted.map(p => p -> st3.dialOf(p)),
      List(
        1 -> OutboundLimit.Dial.LocalRoot,
        2 -> OutboundLimit.Dial.LocalRoot,
        11 -> OutboundLimit.Dial.Counted,
        12 -> OutboundLimit.Dial.Counted
      )
    )
    // the classification follows the state: a public root made a local root is left out from then
    val reloaded = PeerSelection
      .apply(
        st3,
        Event.RootsConfigured(
          LocalRoots.fromGroups(List(group(1, 3, 1, 2, 11))),
          BootstrapPeers.DontUse,
          Some(BigInt(1))
        ),
        t0
      )
      .state
    assertEquals(reloaded.dialOf(11), OutboundLimit.Dial.LocalRoot)
    assertEquals(reloaded.dialOf(12), OutboundLimit.Dial.Counted)
  }

  test("local roots are promoted above the established target, and never demoted") {
    val targets = Targets.validated(60, 150, 1, 1, 0, 0, 0).toOption.get
    val st0 = start(List(group(3, 3, 1, 2, 3)), targets)
    val (st1, jobs1, _) = settle(st0, t0)
    assertEquals(jobs1.collect { case Job.Connect(p, _, _, _) => p }.toSet, Set(1, 2, 3))
    val st2 = Set(1, 2, 3).foldLeft(st1)((s, p) => complete(s, Outcome.Connected(p), t0))
    val (st3, jobs3, _) = settle(st2, t0)
    assertEquals(jobs3.collect { case Job.Activate(p, _, _) => p }.toSet, Set(1, 2, 3))
    assert(!jobs3.exists { case Job.Close(_, _) | Job.Deactivate(_) => true; case _ => false })
    assertEquals(st3.view(t0).established.size, 3)
  }

  test("a failed connect backs off 5, 10, 20, 40, 80, 160 seconds with a fuzz of two seconds") {
    def failures(n: Int): List[FiniteDuration] =
      (1 to n)
        .foldLeft((start(List(group(1, 1, 7)), seed = 3L), List.empty[FiniteDuration], t0)) {
          case ((st, delays, now), _) =>
            val (s1, jobs, _) = settle(st, now)
            assert(
              jobs.contains(
                Job.Connect(7, DiffusionMode.InitiatorAndResponder, Provenance.Outbound)
              )
            )
            val s2 = complete(s1, Outcome.ConnectFailed(7, FailureClass.Transient), now)
            val Status.Cold(Some(at)) = statusOf(s2, 7): @unchecked
            (s2, delays :+ (at - now), at)
        }
        ._2
    val delays = failures(7)
    val bases = List(5, 10, 20, 40, 80, 160, 160)
    delays.zip(bases).foreach { (d, b) =>
      assert(d >= (b - 2).seconds && d <= (b + 2).seconds, s"$d for $b")
    }
  }

  test("a peer is not connected again before its retry time, and the governor says when to look") {
    val st0 = start(List(group(1, 1, 7)))
    val (st1, _, _) = settle(st0, t0)
    val st2 = complete(st1, Outcome.ConnectFailed(7, FailureClass.Transient), t0)
    val Status.Cold(Some(at)) = statusOf(st2, 7): @unchecked
    PeerSelection.decide(st2, 1.second) match
      case Step.Idle(_, wake) => assertEquals(wake, Some(at))
      case other              => fail(s"expected to wait, got $other")
    val (_, later, _) = settle(st2, at)
    assertEquals(later.collect { case Job.Connect(p, _, _, _) => p }, List(7))
  }

  test("a peer that is not a root is forgotten after six failures; a root never is") {
    val roots = settle(start(List(group(1, 1, 7))), t0)._1.withStatus(7, Status.Cold(None))
    val withOther = roots.copy(peers = roots.peers.updated(8, PeerRecord.cold(Origin.Other)))
    def fail(st: S, peer: Int, now: Time): S =
      val connecting = st.withStatus(peer, Status.Connecting)
      complete(connecting, Outcome.ConnectFailed(peer, FailureClass.Transient), now)
    val failed = (1 to 6).foldLeft(withOther)((s, i) => fail(s, 8, i.minutes))
    assert(
      !failed.peers.contains(8),
      "the sixth failure forgets the peer (the count is read before the increment)"
    )
    val rootFailed = (1 to 9).foldLeft(withOther)((s, i) => fail(s, 7, i.minutes))
    assert(rootFailed.peers.contains(7))
    assertEquals(rootFailed.peers(7).failCount, 9)
  }

  // issue 564: the node's own code failed while it answered the peer; nothing is counted
  test("a failure of the node's own code is never counted against the peer nor forgets it") {
    val roots = settle(start(List(group(1, 1, 7))), t0)._1.withStatus(7, Status.Cold(None))
    val withOther = roots.copy(peers = roots.peers.updated(8, PeerRecord.cold(Origin.Other)))
    val ours = (1 to 9).foldLeft(withOther) { (s, i) =>
      complete(
        s.withStatus(8, Status.Connecting),
        Outcome.ConnectFailed(8, FailureClass.NotThePeers),
        i.minutes
      )
    }
    assert(ours.peers.contains(8), "never forgotten")
    assertEquals(ours.peers(8).failCount, 0)
  }

  test(
    "a peer that misbehaved is forgotten, a root that misbehaved waits out the longest backoff"
  ) {
    val roots = settle(start(List(group(1, 1, 7))), t0)._1
    val st = roots.copy(peers = roots.peers.updated(8, PeerRecord.cold(Origin.Public)))
    val bad = (peer: Int) =>
      complete(
        st.withStatus(peer, Status.Connecting),
        Outcome.ConnectFailed(peer, FailureClass.Misbehaved),
        t0
      )
    assert(!bad(8).peers.contains(8))
    assertEquals(statusOf(bad(7), 7), Status.Cold(Some(160.seconds)))
  }

  test("a failed activation leaves the established set for ten seconds, fuzzed") {
    val (st1, _, _) = settle(start(List(group(1, 1, 7))), t0)
    val st2 = complete(st1, Outcome.Connected(7), t0)
    val (st3, jobs, _) = settle(st2, t0)
    assertEquals(jobs, List(Job.Activate(7)))
    val st4 = complete(st3, Outcome.ActivateFailed(7, FailureClass.Transient), 5.seconds)
    val Status.Cold(Some(at)) = statusOf(st4, 7): @unchecked
    assert(at >= 13.seconds && at <= 17.seconds, at.toString)
    assertEquals(st4.peers(7).failCount, 1)
  }

  // `randomR (-2, 2 :: Double)` and `realToFrac` (`ActivePeers.hs` 498-499, ouroboros-network
  // `c45735a5`): one word scaled into the range, floored, where a millisecond draw would round
  test("the fuzz of a failed activation is the reference's Double draw from one word") {
    val (st1, _, _) = settle(start(List(group(1, 1, 7))), t0)
    val st2 = complete(st1, Outcome.Connected(7), t0)
    val (st3, _, _) = settle(st2, t0)
    val (word, advanced) = st3.rng.nextLong
    val st4 = complete(st3, Outcome.ActivateFailed(7, FailureClass.Transient), 5.seconds)
    val Status.Cold(Some(at)) = statusOf(st4, 7): @unchecked
    assertEquals(at, 15.seconds + Events.fromSeconds(Rng.scaleFloating(-2.0, 2.0, word)))
    assertEquals(st4.rng, advanced)
  }

  test("a fuzz of seconds is floored to the nanosecond, toward minus infinity") {
    // 0.1 is 0.1000000000000000055511151231257827... as a Double
    assertEquals(Events.asSeconds(100.millis), 0.1)
    assertEquals(Events.fromSeconds(0.1), 100.millis)
    assertEquals(Events.fromSeconds(-0.1), -(100.millis + 1.nano))
    assertEquals(Events.fromSeconds(-2.0), (-2).seconds)
    assertEquals(Events.fromSeconds(1.9999999999999998), 1999999999.nanos)
  }

  test("a peer that stayed hot loses its fail count after the clearing delay") {
    val (st1, _, _) = settle(start(List(group(1, 1, 7))), t0)
    val st2 = complete(st1, Outcome.Connected(7), t0)
    val (st3, _, _) = settle(st2, t0)
    val hot = complete(st3.updated(7)(_.copy(failCount = 3)), Outcome.Activated(7), 10.seconds)
    assertEquals(hot.peers(7).clearFailAt, Some(130.seconds))
    val Step.Idle(cleared, _) = PeerSelection.decide(hot, 131.seconds): @unchecked
    assertEquals(cleared.peers(7).failCount, 0)
  }

  test("a hot peer whose protocol ends is warm again; a lost connection lingers, then is cold") {
    val (st1, _, _) = settle(start(List(group(2, 2, 7, 8))), t0)
    val st2 = List(7, 8).foldLeft(st1)((s, p) => complete(s, Outcome.Connected(p), t0))
    val (st3, _, _) = settle(st2, t0)
    val hot = List(7, 8).foldLeft(st3)((s, p) => complete(s, Outcome.Activated(p), t0))
    def delays(d: Decision[Int]) = d.traces.collect {
      case Trace.DemoteAsynchronous(_, _, _, _, _, delay) => delay
    }
    val returned = PeerSelection
      .apply(hot, Event.Observed(7, Observation.HotEnded(Some(30.seconds))), 1.minute)
    val ended = returned.state
    val Status.Warm(readyAt) = statusOf(ended, 7): @unchecked
    assert(readyAt >= 90.seconds && readyAt <= 101.seconds, readyAt.toString)
    // the traced delay is the fuzzed wait the peer is warm for (`Governor/Monitor.hs` 149-160)
    assertEquals(delays(returned), List(Some(readyAt - 1.minute)))
    val lingering = PeerSelection
      .apply(
        ended,
        Event.Observed(8, Observation.Lost(FailureClass.Transient, 5.seconds, false, "lost")),
        2.minutes
      )
    val cooling = lingering.state
    assertEquals(statusOf(cooling, 8), Status.Cooling)
    assertEquals(delays(lingering), List(Some(5.seconds)))
    val released = PeerSelection
      .apply(
        cooling,
        Event.Observed(8, Observation.Lost(FailureClass.Transient, 5.seconds, true, "lost")),
        2.minutes + 1.second
      )
    val cold = released.state
    val Status.Cold(Some(retryAt)) = statusOf(cold, 8): @unchecked
    assertEquals(cold.peers(8).failCount, 1)
    assertEquals(delays(released), List(Some(retryAt - (2.minutes + 1.second))))
  }

  // issue 564: a hot session lost to a failure of the node's own code, as `OutboundPeers.lost`
  // reports it: cold again, with the count and the pending reset the peer had
  test("a session lost to the node's own failure keeps the peer's count and pending reset") {
    val (st1, _, _) = settle(start(List(group(1, 1, 7))), t0)
    val st2 = complete(st1, Outcome.Connected(7), t0)
    val (st3, _, _) = settle(st2, t0)
    val hot = complete(st3, Outcome.Activated(7), t0)
    val pending = hot.peers(7).clearFailAt
    assert(pending.isDefined, "activation schedules the reset of the count")
    val failed = hot.copy(peers = hot.peers.updated(7, hot.peers(7).copy(failCount = 2)))
    def lost(st: S, released: Boolean, at: Time) =
      PeerSelection
        .apply(
          st,
          Event
            .Observed(7, Observation.Lost(FailureClass.NotThePeers, 5.seconds, released, "ours")),
          at
        )
        .state
    val cold = lost(lost(failed, released = false, 1.minute), released = true, 1.minute + 1.second)
    assert(statusOf(cold, 7).isInstanceOf[Status.Cold])
    assertEquals(cold.peers(7).failCount, 2)
    assertEquals(cold.peers(7).clearFailAt, pending)
  }

  test("an outcome that arrives after the peer was lost changes nothing and is traced as aborted") {
    val (st1, _, _) = settle(start(List(group(1, 1, 7))), t0)
    val st2 = complete(st1, Outcome.Connected(7), t0)
    val (st3, _, _) = settle(st2, t0)
    val lost = PeerSelection
      .apply(
        st3,
        Event.Observed(7, Observation.Lost(FailureClass.Transient, 1.second, false, "lost")),
        1.second
      )
      .state
    val late = PeerSelection.apply(lost, Event.Completed(Outcome.Activated(7)), 2.seconds)
    assertEquals(late.state, lost)
    assertEquals(late.traces, List(Trace.PromoteAborted(Temperature.Warm, 7)))
  }

  private enum CachedFailure extends xyz.kd5ujc.scarab.codec.DomainError:
    case Invalid
    def message: String = "invalid cached original"

  private given cats.Show[CachedFailure] = cats.Show.show(_.message)
  private val cachedRefusal = SourceRefusal.Typed(CachedFailure.Invalid)

  List(Status.Hot, Status.Connecting, Status.Cold(None)).foreach { status =>
    List(false, true).foreach { wasLive =>
      test(
        s"cached attribution cannot change a replacement peer in $status (source live=$wasLive)"
      ) {
        val base = start(Nil)
        val state = base.copy(peers =
          base.peers.updated(7, PeerRecord.cold(Origin.Public).copy(status = status))
        )
        val rejected = PeerSelection.apply(
          state,
          Event.Observed(
            7,
            Observation.CachedBlockRejected(cachedRefusal, BigInt(4), wasLive)
          ),
          1.minute
        )
        assertEquals(rejected.state, state)
        assertEquals(rejected.jobs, Nil)
        assertEquals(
          rejected.traces,
          List(Trace.CachedBlockRejected(7, cachedRefusal, BigInt(4), wasLive))
        )
      }
    }
  }

  test("closed-source attribution remains observable after its peer is absent") {
    val state = start(Nil)
    val rejected = PeerSelection.apply(
      state,
      Event.Observed(7, Observation.CachedBlockRejected(cachedRefusal, BigInt(4), false)),
      1.minute
    )
    assertEquals(rejected.state, state)
    assertEquals(rejected.jobs, Nil)
    assertEquals(
      rejected.traces,
      List(Trace.CachedBlockRejected(7, cachedRefusal, BigInt(4), false))
    )
  }

  test("retained source evidence survives roots reload without affecting its replacement") {
    val state = start(Nil).copy(rootsGeneration = BigInt(9))
    val rejected = PeerSelection.apply(
      state,
      Event.Observed(
        7,
        Observation.CachedBlockRejected(cachedRefusal, BigInt(4), false),
        Some(BigInt(8))
      ),
      1.minute
    )
    assertEquals(rejected.state, state)
    assertEquals(rejected.jobs, Nil)
    assertEquals(
      rejected.traces,
      List(Trace.CachedBlockRejected(7, cachedRefusal, BigInt(4), false))
    )
  }

  test("ordinary loss cannot schedule a replacement before the old bearer is released") {
    val (base, _, _) = settle(start(List(group(1, 1, 7))), t0)
    val hot = base.updated(7)(_.copy(status = Status.Hot))
    val cooling = PeerSelection
      .apply(
        hot,
        Event.Observed(
          7,
          Observation.Lost(FailureClass.Misbehaved, 1.second, false, "invalid original")
        ),
        1.minute
      )
      .state
    val (waiting, jobs, _) = settle(cooling, 1.minute)
    assertEquals(waiting.peers(7).status, Status.Cooling)
    assertEquals(jobs.collect { case Job.Connect(7, _, _, _) => 7 }, Nil)
    val released = PeerSelection
      .apply(
        waiting,
        Event.Observed(
          7,
          Observation.Lost(FailureClass.Misbehaved, 1.second, true, "invalid original")
        ),
        1.minute
      )
      .state
    assertEquals(released.peers(7).failCount, 1)
    assert(released.peers(7).status.isInstanceOf[Status.Cold])
  }

  test("above the established target the surplus warm peers that are not roots are closed") {
    val targets = Targets.validated(0, 150, 2, 1, 0, 0, 0).toOption.get
    val base = start(Nil, targets)
    val peers = (1 to 5).foldLeft(base.peers)((m, p) =>
      m.updated(p, PeerRecord.cold(Origin.Public).copy(status = Status.Warm(t0)))
    )
    val st = base.copy(peers = peers, targets = targets, requested = targets)
    val (after, jobs, _) = settle(st, t0)
    // one is activated for the active target, then the surplus of the established target is closed
    assertEquals(jobs.count { case Job.Close(_, _) => true; case _ => false }, 3)
    assertEquals(jobs.count { case Job.Activate(_, _, _) => true; case _ => false }, 1)
    assertEquals(after.view(t0).established.size, 5)
  }

  test("above the active target the surplus hot peers that are not roots are deactivated") {
    val targets = Targets.validated(0, 150, 10, 2, 0, 0, 0).toOption.get
    val base = start(Nil, targets)
    val peers = (1 to 5).foldLeft(base.peers)((m, p) =>
      m.updated(p, PeerRecord.cold(Origin.Public).copy(status = Status.Hot))
    )
    val (_, jobs, _) = settle(base.copy(peers = peers, targets = targets), t0)
    assertEquals(jobs.count { case Job.Deactivate(_) => true; case _ => false }, 3)
  }

  test(
    "above the active target the hot peers that were seldom first go first (hotDemotionPolicy)"
  ) {
    val targets = Targets.validated(0, 150, 10, 3, 0, 0, 0).toOption.get
    val base = start(Nil, targets)
    val peers = (1 to 5).foldLeft(base.peers)((m, p) =>
      m.updated(p, PeerRecord.cold(Origin.Public).copy(status = Status.Hot))
    )
    // peers 1 and 2 presented most headers and blocks, 3 one header, 4 and 5 are not on the board:
    // they rank as zero before every peer that is
    val metrics = (10L to 19L)
      .foldLeft(PeerMetrics.empty[Int]())((m, s) =>
        m.reportHeader(if s % 2 == 0 then 1 else 2, s, s.seconds)
          .reportFetch(if s % 2 == 0 then 2 else 1, s, 1000, s.seconds)
      )
      .reportHeader(3, 30, 30.seconds)
    val withMetrics = base.copy(peers = peers, targets = targets)
    PeerSelection.decide(withMetrics, t0, metrics) match
      case Step.Act(d) =>
        // two surplus hot peers: the two lowest scores
        assertEquals(d.jobs.collect { case Job.Deactivate(p) => p }.toSet, Set(4, 5))
        val scores = d.traces.collect {
          case Trace.Demote(Temperature.Hot, _, false, _, _, scores) => scores
        }
        assertEquals(
          scores,
          List(Map(1 -> Some(10L), 2 -> Some(10L), 3 -> Some(1L), 4 -> None, 5 -> None))
        )
      case other => fail(s"expected a demotion, got $other")
  }

  test("above the active target the churn mode decides which score ranks the hot peers") {
    val targets = Targets.validated(0, 150, 10, 1, 0, 0, 0).toOption.get
    val base = start(Nil, targets)
    val peers = (1 to 3).foldLeft(base.peers)((m, p) =>
      m.updated(p, PeerRecord.cold(Origin.Public).copy(status = Status.Hot))
    )
    val st = base.copy(peers = peers, targets = targets)
    def demoted(mode: ChurnMode) =
      PeerSelection.decide(st, t0, PeerMetricsSuite.disagreeing, mode) match
        case Step.Act(d) =>
          (
            d.jobs.collect { case Job.Deactivate(p) => p }.toSet,
            d.traces.collect { case Trace.Demote(Temperature.Hot, _, false, _, _, scores) =>
              scores
            }
          )
        case other => fail(s"expected a demotion in $mode, got $other")
    // deadline: upstreamyness + fetchynessBlocks (cardano-diffusion c5117705 Policies.hs 37-41)
    assertEquals(
      demoted(ChurnMode.Praos(FetchMode.Deadline)),
      (Set(2, 3), List(Map(1 -> Some(5L), 2 -> Some(1L), 3 -> Some(1L))))
    )
    // bulk sync and Genesis: fetchynessBytes (43-51)
    val bytes = (Set(1, 3), List(Map(1 -> Some(300L), 2 -> Some(5000L), 3 -> Some(0L))))
    assertEquals(demoted(ChurnMode.Praos(FetchMode.BulkSync)), bytes)
    assertEquals(demoted(ChurnMode.Genesis), bytes)
    // the mode before the churn governor writes one is deadline
    assertEquals(
      PeerSelection.decide(st, t0, PeerMetricsSuite.disagreeing),
      PeerSelection.decide(st, t0, PeerMetricsSuite.disagreeing, ChurnMode.Initial)
    )
  }

  test(
    "above the known target cold peers that are not roots are forgotten, within the root target"
  ) {
    val targets = Targets.validated(2, 4, 2, 1, 0, 0, 0).toOption.get
    val base = start(Nil, targets)
    val peers = (1 to 10).foldLeft(base.peers)((m, p) =>
      m.updated(p, PeerRecord.cold(if p <= 3 then Origin.Public else Origin.Other))
    )
    val (after, _, traces) =
      settle(base.copy(peers = peers, targets = targets, requested = targets), t0)
    // known 10 > 4: the six non-roots are forgotten first; the roots stay (3 > root target 2, so one may go)
    assert(after.peers.size <= 4)
    assert(traces.exists { case Trace.ForgetCold(_, _, _) => true; case _ => false })
  }

  test(
    "below the root target public roots are requested once, and not again before the retry time"
  ) {
    val targets = Targets.validated(5, 20, 0, 0, 0, 0, 0).toOption.get
    val (st1, jobs, _) = settle(start(Nil, targets), t0)
    assertEquals(jobs, List(Job.RequestRoots(5, bootstrap = false)))
    assert(st1.publicRootsInFlight)
    val found = PublicRoots(Set(11, 12), Set.empty[Int])
    val st2 = complete(st1, Outcome.RootsFound(found, 3.minutes), t0)
    assertEquals(st2.peers.keySet, Set(11, 12))
    assertEquals(st2.publicRootRetryAt, 3.minutes)
    // still below (2 of 5): wait for the retry time
    val Step.Idle(_, wake) = PeerSelection.decide(st2, 1.minute): @unchecked
    assertEquals(wake, Some(3.minutes))
    // a request that finds nothing new backs off 2^1, 2^2 ... seconds
    val st3 = complete(
      st2.copy(publicRootsInFlight = true),
      Outcome.RootsFound(found, 3.minutes),
      4.minutes
    )
    assertEquals((st3.publicRootBackoffs, st3.publicRootRetryAt), (1, 4.minutes + 2.seconds))
    val st4 = complete(
      st3.copy(publicRootsInFlight = true),
      Outcome.RootsFound(found, 3.minutes),
      5.minutes
    )
    assertEquals((st4.publicRootBackoffs, st4.publicRootRetryAt), (2, 5.minutes + 4.seconds))
    // a failure goes the other way
    val st5 = complete(st4.copy(publicRootsInFlight = true), Outcome.RootsFailed(), 6.minutes)
    assertEquals((st5.publicRootBackoffs, st5.publicRootRetryAt), (-1, 6.minutes + 2.seconds))
  }

  test("the same seed and the same events give the same decisions") {
    def run(seed: Long) =
      val roots = (1 to 20).map(p => p -> PeerRecord.cold(Origin.Public)).toMap
      val base = start(Nil, Targets.relay, seed = seed)
      settle(
        base.copy(
          peers = base.peers ++ roots,
          targets = Targets.relay,
          requested = Targets.relay
        ),
        t0
      )
    assertEquals(run(9L), run(9L))
    assertNotEquals(run(9L)._2, run(10L)._2)
  }

  // ------------------------------------------------------------------ the sensitive state

  private val trusted = config.copy(trustable = true)

  private def bootstrapState: S =
    val roots = LocalRoots.fromGroups(List(RootGroupSpec(1, 1, List(1 -> trusted, 2 -> config))))
    val st = GovernorState.initial[Int](
      5L,
      roots,
      Targets.relay,
      Sensitivity.initial(BootstrapPeers.Use(BootstrapSources(BigInt(0))))
    )
    // the local roots are in force and so are the targets
    autopilot(st, t0)._1

  test("too old with bootstrap peers: targets to zero, no local roots, 15 minutes to be clean") {
    val running = bootstrapState
    assertEquals(running.targets, Targets.relay)
    val told = PeerSelection
      .apply(running, Event.JudgementReported(LedgerStateJudgement.TooOld), 10.seconds)
      .state
    val Step.Act(d) = PeerSelection.decide(told, 10.seconds): @unchecked
    assertEquals(d.state.targets, Targets.zero)
    assert(d.state.localRoots.isEmpty)
    assertEquals(d.state.sensitivity.timeout, Some(10.seconds + 15.minutes))
    assert(d.state.sensitivity.sensitive && !d.state.sensitivity.ableToMakeProgress)
    // the former local roots are known, no longer roots
    assertEquals(d.state.peers.values.map(_.origin).toSet, Set(Origin.Other))
  }

  test("the clean state is reached when only trusted peers are known; then the targets return") {
    val running = bootstrapState
    val told =
      PeerSelection.apply(running, Event.JudgementReported(LedgerStateJudgement.TooOld), t0).state
    // peers are demoted and forgotten against the zero targets, then the node is clean
    val (clean, traces) = autopilot(told, t0)
    assert(traces.contains(Trace.OnlyBootstrapPeers()), traces.toString)
    assert(clean.sensitivity.hasOnlyBootstrapPeers)
    assertEquals(clean.sensitivity.timeout, None)
    // the trustable local root is back in force within the regime's targets
    assertEquals(clean.targets, Targets.relay)
    // nothing trustable is left to talk to: the local root 2 is not trustable, and 1 was forgotten
    assert(clean.localRoots.isEmpty || clean.localRoots.keys.toList == List(1))
  }

  test("the node stops when it has not become clean within the timeout") {
    val running = bootstrapState
    val told =
      PeerSelection.apply(running, Event.JudgementReported(LedgerStateJudgement.TooOld), t0).state
    val Step.Act(d) = PeerSelection.decide(told, t0): @unchecked
    // a connection in flight keeps it from being clean
    val stuck = d.state.copy(peers =
      d.state.peers.updated(9, PeerRecord.cold(Origin.Public).copy(status = Status.Connecting))
    )
    assertEquals(PeerSelection.abort(stuck, 14.minutes), None)
    assertEquals(
      PeerSelection.abort(stuck, 15.minutes),
      Some(GovernorError.BootstrapPeersCriticalTimeout)
    )
  }

  test("young enough again: the bootstrap peers we are not connected to are forgotten") {
    val running = bootstrapState
    val withBootstrap = running.copy(peers =
      running.peers ++ Map(
        20 -> PeerRecord.cold(Origin.Bootstrap),
        21 -> PeerRecord.cold(Origin.Bootstrap).copy(status = Status.Hot)
      )
    )
    val told = PeerSelection
      .apply(
        withBootstrap.copy(sensitivity =
          withBootstrap.sensitivity.copy(judgement = LedgerStateJudgement.TooOld)
        ),
        Event.JudgementReported(LedgerStateJudgement.YoungEnough),
        t0
      )
      .state
    val Step.Act(d) = PeerSelection.decide(told, t0): @unchecked
    assert(!d.state.peers.contains(20) && d.state.peers.contains(21))
    assertEquals(d.state.sensitivity.judgement, LedgerStateJudgement.YoungEnough)
    assertEquals(d.state.publicRootRetryAt, t0)
  }

  test("without bootstrap peers the judgement changes nothing") {
    val st = start(List(group(1, 1, 1)))
    val told =
      PeerSelection.apply(st, Event.JudgementReported(LedgerStateJudgement.TooOld), t0).state
    val (after, _, _) = settle(told, t0)
    assert(!after.sensitivity.sensitive)
    assertEquals(after.targets, Targets.relay)
  }

  test("Genesis mode installs sync targets while TooOld and restores requested targets") {
    val sensitivity = Sensitivity.initial(
      bootstrapPeers = BootstrapPeers.DontUse,
      consensusMode = ConsensusMode.GenesisMode,
      syncTargets = Targets.sync
    )
    val initial = GovernorState
      .initial[Int](7L, LocalRoots.empty, Targets.relay, sensitivity)
      .copy(targets = Targets.relay, requested = Targets.relay)
    val reportedOld = PeerSelection
      .apply(
        initial,
        Event.JudgementReported(LedgerStateJudgement.TooOld),
        t0
      )
      .state
    val sync = PeerSelection.decide(reportedOld, t0) match
      case Step.Act(decision)  => decision.state
      case Step.Idle(state, _) => state
    assertEquals(sync.targets, Targets.sync)
    assert(sync.sensitivity.syncingGenesis)
    assert(!sync.sensitivity.sensitive)

    val atGenesisBaseline = PeerSelection
      .apply(
        sync,
        Event.TargetsRequested(Targets.sync),
        t0
      )
      .state
    val reportedYoung = PeerSelection
      .apply(
        atGenesisBaseline.copy(reported = LedgerStateJudgement.YoungEnough),
        Event.JudgementReported(LedgerStateJudgement.YoungEnough),
        t0
      )
      .state
    val steady = PeerSelection.decide(reportedYoung, t0) match
      case Step.Act(decision)  => decision.state
      case Step.Idle(state, _) => state
    assertEquals(steady.targets, Targets.relay)
    assertEquals(steady.sensitivity.judgement, LedgerStateJudgement.YoungEnough)

    val intermediate = Targets.sync.withActive(4).toOption.get
    val inProgress = PeerSelection
      .apply(
        initial.copy(requested = intermediate),
        Event.JudgementReported(LedgerStateJudgement.TooOld),
        t0
      )
      .state
    val preserved = PeerSelection.decide(inProgress, t0) match
      case Step.Act(decision)  => decision.state
      case Step.Idle(state, _) => state
    assertEquals(preserved.targets, intermediate)
  }

  test("Genesis trusted-state output counts active big ledger peers") {
    val sensitivity = Sensitivity.initial(
      bootstrapPeers = BootstrapPeers.DontUse,
      consensusMode = ConsensusMode.GenesisMode,
      minBigLedgerPeersForTrustedState = 2
    )
    val initial = GovernorState.initial[Int](7L, LocalRoots.empty, Targets.relay, sensitivity)
    val one = initial.copy(peers =
      initial.peers.updated(1, PeerRecord.cold(Origin.BigLedger).copy(status = Status.Hot))
    )
    val two = one.copy(peers =
      one.peers.updated(2, PeerRecord.cold(Origin.BigLedger).copy(status = Status.Hot))
    )
    assertEquals(
      GovernorState.outboundConnectionsState(AssociationMode.Unrestricted, one.view(t0)),
      OutboundConnectionsState.UntrustedState
    )
    assertEquals(
      GovernorState.outboundConnectionsState(AssociationMode.Unrestricted, two.view(t0)),
      OutboundConnectionsState.TrustedStateWithExternalPeers
    )
  }

  test("a Genesis threshold of 0 or below is met with no active big ledger peer (#1549)") {
    // `activeNumBigLedgerPeers >= getNumberOfBigLedgerPeers minNumberOfBigLedgerPeers`, a signed
    // `Int` (`cardano-diffusion/lib/Cardano/Network/PeerSelection/Governor/Types.hs:110-116` at
    // ouroboros-network c5117705, 4646039f and 2f1c154f)
    Vector(0L -> true, -1L -> true, Long.MinValue -> true, 1L -> false).foreach {
      (threshold, trusted) =>
        val sensitivity = Sensitivity.initial(
          bootstrapPeers = BootstrapPeers.DontUse,
          consensusMode = ConsensusMode.GenesisMode,
          minBigLedgerPeersForTrustedState = threshold
        )
        val initial = GovernorState.initial[Int](7L, LocalRoots.empty, Targets.relay, sensitivity)
        assertEquals(
          GovernorState.outboundConnectionsState(AssociationMode.Unrestricted, initial.view(t0)),
          if trusted then OutboundConnectionsState.TrustedStateWithExternalPeers
          else OutboundConnectionsState.UntrustedState,
          s"$threshold"
        )
    }
  }

  test("Genesis LocalRootsOnly trust is decided before the big-ledger threshold") {
    val trustable = config.copy(trustable = true)
    val roots = LocalRoots.fromGroups(
      List(RootGroupSpec(1, 1, List(1 -> trustable)))
    )
    val sensitivity = Sensitivity.initial(
      bootstrapPeers = BootstrapPeers.DontUse,
      consensusMode = ConsensusMode.GenesisMode,
      minBigLedgerPeersForTrustedState = 2
    )
    val initial = GovernorState.initial[Int](7L, roots, Targets.relay, sensitivity)
    val established = initial.copy(
      localRoots = roots,
      peers = initial.peers.updated(
        1,
        PeerRecord.cold(Origin.Local).copy(status = Status.Warm(t0))
      )
    )
    assertEquals(
      GovernorState.outboundConnectionsState(AssociationMode.LocalRootsOnly, established.view(t0)),
      OutboundConnectionsState.TrustedStateWithExternalPeers
    )
  }

  /** Issue 810: the reference keeps its public roots across a reconfiguration of the roots. Only
    * the new local roots are taken out of them (`localRoots`, ouroboros-network c45735a5,
    * `cardano-diffusion/lib/Cardano/Network/PeerSelection/Governor/Monitor.hs` 276-282); the
    * configured public roots are read again only by the next request, once the ledger has no peers
    * to give (`requestPublicRootPeersImpl`,
    * `ouroboros-network/lib/Ouroboros/Network/PeerSelection/PeerSelectionActions.hs` 155-184, and
    * `RootPeersDNS/PublicRootPeers.hs` 82).
    */
  test("a roots reload keeps the public, bootstrap and ledger roots, and makes a new local root") {
    val initial = start(Nil)
    val withRoots = initial.copy(
      targets = Targets.relay,
      peers = initial.peers ++ Map(
        1 -> PeerRecord.cold(Origin.Public),
        2 -> PeerRecord.cold(Origin.Bootstrap),
        3 -> PeerRecord.cold(Origin.Ledger),
        4 -> PeerRecord.cold(Origin.BigLedger),
        5 -> PeerRecord.cold(Origin.Public)
      )
    )
    val reloaded = PeerSelection
      .apply(
        withRoots,
        Event.RootsConfigured(LocalRoots.fromGroups(List(group(1, 1, 5))), BootstrapPeers.DontUse),
        t0
      )
      .state

    assertEquals(
      reloaded.peers.view.mapValues(_.origin).toMap,
      Map(
        1 -> Origin.Public,
        2 -> Origin.Bootstrap,
        3 -> Origin.Ledger,
        4 -> Origin.BigLedger,
        5 -> Origin.Local
      )
    )
    assertEquals(GovernorState.invariant(reloaded), Nil)
  }

  /** Issue 810: a reload that changes the bootstrap peers does what the reference's
    * `monitorBootstrapPeersFlag` does when it reads another value (ouroboros-network c45735a5,
    * `cardano-diffusion/lib/Cardano/Network/PeerSelection/Governor/Monitor.hs` 413-455): the
    * bootstrap peers that are neither established nor being connected are forgotten, the judgement
    * becomes `YoungEnough` and the clean state starts again; in Genesis mode it does nothing.
    */
  test("a reload that changes the bootstrap flag does what the flag's monitor does") {
    val sensitive = Sensitivity
      .initial(bootstrapPeers = BootstrapPeers.Use(BootstrapSources(BigInt(0))))
      .copy(
        judgement = LedgerStateJudgement.TooOld,
        hasOnlyBootstrapPeers = true,
        timeout = Some(15.minutes)
      )
    val initial = start(Nil, bootstrap = true)
    val withBootstrap = initial.copy(
      sensitivity = sensitive,
      reported = LedgerStateJudgement.TooOld,
      peers = initial.peers ++ Map(
        1 -> PeerRecord.cold(Origin.Bootstrap),
        2 -> PeerRecord.cold(Origin.Bootstrap).copy(status = Status.Warm(t0)),
        3 -> PeerRecord.cold(Origin.Bootstrap).copy(status = Status.Connecting),
        4 -> PeerRecord.cold(Origin.Public)
      )
    )
    val off = PeerSelection
      .apply(withBootstrap, Event.RootsConfigured(LocalRoots.empty, BootstrapPeers.DontUse), t0)
      .state
    assertEquals(off.peers.keySet, Set(2, 3, 4))
    assertEquals(off.peers(2).origin, Origin.Bootstrap)
    assertEquals(off.peers(3).origin, Origin.Bootstrap)
    assertEquals(
      off.sensitivity,
      sensitive.copy(
        bootstrapPeers = BootstrapPeers.DontUse,
        judgement = LedgerStateJudgement.YoungEnough,
        hasOnlyBootstrapPeers = false,
        timeout = None
      )
    )
    assertEquals(GovernorState.invariant(off), Nil)

    // turned on again while the ledger is too old: the judgement's monitor reads `TooOld` as a
    // change and starts the clean state with its deadline (`Monitor.hs` 541-563)
    val on = PeerSelection
      .apply(
        off.copy(sensitivity = off.sensitivity.copy(judgement = LedgerStateJudgement.TooOld)),
        Event.RootsConfigured(LocalRoots.empty, BootstrapPeers.Use(BootstrapSources(BigInt(0)))),
        t0
      )
      .state
    assertEquals(on.sensitivity.judgement, LedgerStateJudgement.YoungEnough)
    val (settled, _, traces) = settle(on, t0)
    assert(traces.contains(Trace.JudgementChanged(LedgerStateJudgement.TooOld)), traces.toString)
    assertEquals(settled.sensitivity.timeout, Some(t0 + Sensitivity.CleanStateTimeout))

    val genesis =
      withBootstrap.copy(sensitivity = sensitive.copy(consensusMode = ConsensusMode.GenesisMode))
    val unchanged = PeerSelection
      .apply(genesis, Event.RootsConfigured(LocalRoots.empty, BootstrapPeers.DontUse), t0)
      .state
    assertEquals(unchanged.sensitivity, genesis.sensitivity)
    assertEquals(unchanged.peers.keySet, Set(1, 2, 3, 4))
  }

  /** Issue 810: the reference compares its `UseBootstrapPeers` whole, the relay list included
    * (ouroboros-network c45735a5,
    * `cardano-diffusion/api/lib/Cardano/Network/PeerSelection/Bootstrap.hs` 20-22, and
    * `cardano-diffusion/lib/Cardano/Network/PeerSelection/Governor/Monitor.hs` 429): other
    * bootstrap peers, the flag on both times, run the monitor; the same ones do nothing. When it
    * runs, the local roots wait for the guards, which take the judgement first (`Governor/Types.hs`
    * 162-169 and `Governor.hs` 673-691), so an untrustable local root is never installed in the
    * sensitive state.
    */
  test("other bootstrap peers run the flag's monitor, and the local roots wait for the judgement") {
    val first = BootstrapPeers.Use(BootstrapSources(BigInt(0)))
    val second = BootstrapPeers.Use(BootstrapSources(BigInt(1)))
    val untrustable = LocalRoots.fromGroups(List(group(1, 1, 7)))
    val sensitive = Sensitivity
      .initial(bootstrapPeers = first)
      .copy(judgement = LedgerStateJudgement.TooOld, hasOnlyBootstrapPeers = true)
    val initial = start(Nil, bootstrap = true)
    val clean = initial.copy(
      targets = Targets.relay,
      sensitivity = sensitive,
      reported = LedgerStateJudgement.TooOld,
      peers = initial.peers + (1 -> PeerRecord.cold(Origin.Bootstrap))
    )

    val same = PeerSelection
      .apply(clean, Event.RootsConfigured(LocalRoots.empty, first, Some(BigInt(1))), t0)
      .state
    assertEquals(same.sensitivity, clean.sensitivity)
    assertEquals(same.peers.keySet, Set(1))

    val other = PeerSelection
      .apply(clean, Event.RootsConfigured(untrustable, second, Some(BigInt(1))), t0)
    assertEquals(other.state.peers.keySet, Set.empty[Int])
    assertEquals(other.state.sensitivity.bootstrapPeers, second)
    assertEquals(other.state.sensitivity.judgement, LedgerStateJudgement.YoungEnough)
    assertEquals(other.state.configuredRoots, untrustable)
    assertEquals(other.state.localRoots, LocalRoots.empty[Int])
    assertEquals(other.jobs, Nil)
    val (settled, jobs, _) = settle(other.state, t0)
    assertEquals(settled.sensitivity.judgement, LedgerStateJudgement.TooOld)
    assertEquals(settled.localRoots, LocalRoots.empty[Int])
    assertEquals(jobs.collect { case Job.Connect(p, _, _, _) => p }, Nil)
    assertEquals(GovernorState.invariant(settled), Nil)
  }

  test("a local DNS root rotation installs origins and demotions atomically") {
    val oldRoots = LocalRoots.fromGroups(List(group(1, 1, 1)))
    val newRoots = LocalRoots.fromGroups(List(group(1, 1, 2)))
    val original = start(List(group(1, 1, 1)))
    val initial = original.copy(
      targets = Targets.relay,
      configuredRoots = oldRoots,
      localRoots = oldRoots,
      peers = original.peers.updated(
        1,
        PeerRecord.cold(Origin.Local).copy(status = Status.Hot)
      )
    )

    val rotated = PeerSelection.apply(
      initial,
      Event.RootsConfigured(newRoots, BootstrapPeers.DontUse, Some(BigInt(1))),
      t0
    )

    assertEquals(rotated.state.configuredRoots, newRoots)
    assertEquals(rotated.state.localRoots, newRoots)
    assertEquals(rotated.state.peers(1).origin, Origin.Other)
    assertEquals(statusOf(rotated.state, 1), Status.Deactivating)
    assertEquals(rotated.state.peers(2).origin, Origin.Local)
    assertEquals(rotated.jobs, List(Job.Deactivate(1)))
    assertEquals(GovernorState.invariant(rotated.state), Nil)
  }

  test("a DNS rotation at zero targets becomes known when targets and local roots resume") {
    val oldRoots = LocalRoots.fromGroups(List(group(1, 1, 1)))
    val newRoots = LocalRoots.fromGroups(List(group(1, 1, 2)))
    val initial = start(Nil).copy(
      configuredRoots = oldRoots,
      peers = scala.collection.immutable.SortedMap(1 -> PeerRecord.cold(Origin.Other))
    )
    val rotated = PeerSelection.apply(
      initial,
      Event.RootsConfigured(newRoots, BootstrapPeers.DontUse, Some(BigInt(1))),
      t0
    )
    assertEquals(rotated.state.localRoots, LocalRoots.empty[Int])
    assertEquals(GovernorState.invariant(rotated.state), Nil)

    val targetDecision = PeerSelection.decide(rotated.state, t0) match
      case Step.Act(decision) => decision
      case Step.Idle(_, _)    => fail("the configured targets should become active")
    assertEquals(GovernorState.invariant(targetDecision.state), Nil)

    val rootsDecision = PeerSelection.decide(targetDecision.state, t0) match
      case Step.Act(decision) => decision
      case Step.Idle(_, _)    => fail("configured local roots should become effective")
    assertEquals(rootsDecision.state.localRoots, newRoots)
    assertEquals(rootsDecision.state.peers(2).origin, Origin.Local)
    assertEquals(GovernorState.invariant(rootsDecision.state), Nil)
  }

  test("a sensitive DNS rotation installs only trustable local roots") {
    val trustable = config.copy(trustable = true)
    val roots = LocalRoots.fromGroups(
      List(RootGroupSpec(1, 2, List(1 -> trustable, 2 -> config)))
    )
    val sensitive = Sensitivity
      .initial(bootstrapPeers = BootstrapPeers.Use(BootstrapSources(BigInt(0))))
      .copy(
        judgement = LedgerStateJudgement.TooOld
      )
    val initial = start(Nil).copy(targets = Targets.relay, sensitivity = sensitive)

    val rotated = PeerSelection.apply(
      initial,
      Event
        .RootsConfigured(roots, BootstrapPeers.Use(BootstrapSources(BigInt(0))), Some(BigInt(1))),
      t0
    )

    assertEquals(rotated.state.localRoots.keys.toSet, Set(1))
    assertEquals(rotated.state.peers(1).origin, Origin.Local)
    assert(!rotated.state.peers.contains(2))
    assertEquals(GovernorState.invariant(rotated.state), Nil)
  }

  test("a DNS rotation retains addresses that remain in the answer set") {
    val rootsA = LocalRoots.fromGroups(List(group(1, 1, 1)))
    val rootsAB = LocalRoots.fromGroups(List(group(1, 2, 1, 2)))
    val original = start(List(group(1, 1, 1)))
    val initial = original.copy(
      targets = Targets.relay,
      configuredRoots = rootsA,
      localRoots = rootsA,
      peers = original.peers.updated(
        1,
        PeerRecord.cold(Origin.Local).copy(status = Status.Hot)
      )
    )

    val rotated = PeerSelection.apply(
      initial,
      Event.RootsConfigured(rootsAB, BootstrapPeers.DontUse, Some(BigInt(1))),
      t0
    )

    assertEquals(statusOf(rotated.state, 1), Status.Hot)
    assertEquals(rotated.state.peers(1).origin, Origin.Local)
    assertEquals(rotated.state.peers(2).origin, Origin.Local)
    assertEquals(rotated.jobs, Nil)
    assertEquals(GovernorState.invariant(rotated.state), Nil)
  }

  test("a delayed older roots event cannot replace a newer installed generation") {
    val initial = start(Nil)
    val newerRoots = LocalRoots.fromGroups(List(group(1, 1, 22)))
    val installed = PeerSelection
      .apply(
        initial,
        Event.RootsConfigured(newerRoots, BootstrapPeers.DontUse, Some(BigInt(2))),
        t0
      )
      .state
    val delayed = PeerSelection
      .apply(
        installed,
        Event.RootsConfigured(LocalRoots.empty, BootstrapPeers.DontUse, Some(BigInt(1))),
        t0
      )
      .state

    assertEquals(installed.rootsGeneration, BigInt(2))
    assertEquals(delayed.rootsGeneration, BigInt(2))
    assertEquals(delayed.configuredRoots, newerRoots)
  }

  // The reference's reconfiguration of the roots leaves `inProgressPromoteCold` alone
  // (cardano-diffusion `c5117705`, `Cardano/Network/PeerSelection/Governor/Monitor.hs` 197-353),
  // and it applies a connect's completion whatever changed meanwhile (ouroboros-network
  // `c45735a5`, `Governor/EstablishedPeers.hs` 507-557, 563-631): no second connect is started
  // while the first runs, and the connection the first one opened is the governor's.
  test(
    "a root reload keeps a connect in progress, and applies its completion, success or failure"
  ) {
    val (connecting, _, _) = settle(start(List(group(1, 1, 7))), t0)
    assertEquals(statusOf(connecting, 7), Status.Connecting)

    val reloaded = PeerSelection
      .apply(
        connecting,
        Event.RootsConfigured(LocalRoots.empty, BootstrapPeers.DontUse, Some(BigInt(1))),
        t0
      )
      .state
    assertEquals(statusOf(reloaded, 7), Status.Connecting, "the connect is still in progress")
    assertEquals(reloaded.peers(7).origin, Origin.Other, "no longer a local root")
    val (_, again, _) = settle(reloaded, t0)
    assertEquals(again.collect { case Job.Connect(p, _, _, _) => p }, Nil, "no second connect")

    val succeeded = PeerSelection.apply(
      reloaded,
      Event.Completed(Outcome.Connected(7, BigInt(0))),
      t0
    )
    assert(
      succeeded.state.peers(7).status.established,
      s"the connection is the governor's: ${statusOf(succeeded.state, 7)}"
    )
    assertEquals(succeeded.jobs.collect { case c: Job.Close[Int] => c }, Nil, "nothing to close")

    val failed = PeerSelection.apply(
      reloaded,
      Event.Completed(Outcome.ConnectFailed(7, FailureClass.Transient, BigInt(0))),
      t0
    )
    statusOf(failed.state, 7) match
      case Status.Cold(Some(_)) => ()
      case other                => fail(s"the failure is applied, with its backoff: $other")
    assertEquals(failed.state.peers(7).failCount, 1)
  }

  // The reference's completion carries the negotiated peer sharing and sets its activation with
  // the establishment (ouroboros-network `c45735a5`, `Governor/EstablishedPeers.hs` 574-614): a
  // connect kept across a reload keeps them too, and the peer becomes one to ask for peers.
  test("a connect completed after a root reload keeps its negotiated peer sharing") {
    val policy = Policy()
    val (connecting, _, _) = settle(start(List(group(1, 1, 7))), t0)
    val reloaded = PeerSelection
      .apply(
        connecting,
        Event.RootsConfigured(LocalRoots.empty, BootstrapPeers.DontUse, Some(BigInt(1))),
        t0
      )
      .state
    // the report of the negotiation, from the connect started under the old roots, is applied
    val negotiated = PeerSelection
      .apply(reloaded, Event.SharingNegotiated(7, true, Some(BigInt(0))), t0)
      .state
    assertEquals(negotiated.peers(7).sharing, Some(true))
    // the completion carries it as well, whatever the report did
    val connected = PeerSelection
      .apply(reloaded, Event.Completed(Outcome.Connected(7, BigInt(0), Some(true))), t0)
      .state
    assertEquals(connected.peers(7).sharing, Some(true))
    assertEquals(connected.peers(7).shareAt, Some(t0 + policy.peerShareActivationDelay))
    // once its activation delay is over, the established peer is one the governor asks for peers
    val shareable = connected.copy(sharing = PeerShare.Governor[Int](enabled = true))
    val (_, jobs, _) = settle(shareable, t0 + policy.peerShareActivationDelay)
    assert(
      jobs.exists { case Job.Share(_, _, peers) => peers.contains(7); case _ => false },
      jobs.toString
    )
  }

  // a connection kept across a root reload still reports to the governor (`PeerStateActions.hs`
  // 662-776): its hot protocol's end makes it warm, its loss makes it cold
  test("what a connection kept across a root reload observes is still applied") {
    val (st1, _, _) = settle(start(List(group(2, 2, 7, 8))), t0)
    val st2 = List(7, 8).foldLeft(st1)((s, p) => complete(s, Outcome.Connected(p), t0))
    val (st3, _, _) = settle(st2, t0)
    val hot = List(7, 8).foldLeft(st3)((s, p) => complete(s, Outcome.Activated(p), t0))
    val before = hot.rootsGeneration
    val reloaded = PeerSelection
      .apply(hot, Event.RootsConfigured(hot.configuredRoots, BootstrapPeers.DontUse), t0)
      .state
    assert(reloaded.rootsGeneration > before)
    assertEquals(statusOf(reloaded, 7), Status.Hot)
    val returned = PeerSelection
      .apply(
        reloaded,
        Event.Observed(7, Observation.HotEnded(Some(30.seconds)), Some(before), Some(BigInt(1))),
        1.minute
      )
      .state
    statusOf(returned, 7) match
      case Status.Warm(_) => ()
      case other          => fail(s"not warm: $other")
    val lost = PeerSelection
      .apply(
        returned,
        Event.Observed(
          8,
          Observation.Lost(FailureClass.Transient, 5.seconds, true, "lost"),
          Some(before),
          Some(BigInt(2))
        ),
        2.minutes
      )
      .state
    statusOf(lost, 8) match
      case Status.Cold(_) => ()
      case other          => fail(s"not cold: $other")
  }

  /** Issue 810: the reference's reconfiguration of the local roots writes none of the root
    * requests' bookkeeping (`localRoots`, ouroboros-network c45735a5,
    * `cardano-diffusion/lib/Cardano/Network/PeerSelection/Governor/Monitor.hs` 341-353), so a
    * reload asks for roots again only at the retry time, and not while a request is in flight.
    */
  test("a roots reload keeps the root requests' backoffs, retry times and requests in flight") {
    val initial = start(Nil).copy(
      publicRootBackoffs = 3,
      publicRootRetryAt = 5.minutes,
      publicRootsInFlight = true,
      bigLedgerBackoffs = -2,
      bigLedgerRetryAt = 7.minutes,
      bigLedgerInFlight = true
    )
    val reloaded = PeerSelection
      .apply(initial, Event.RootsConfigured(LocalRoots.empty, BootstrapPeers.DontUse), t0)
      .state
    assertEquals(reloaded.rootsGeneration, initial.rootsGeneration + 1)
    assertEquals(
      (reloaded.publicRootBackoffs, reloaded.publicRootRetryAt, reloaded.publicRootsInFlight),
      (3, 5.minutes, true)
    )
    assertEquals(
      (reloaded.bigLedgerBackoffs, reloaded.bigLedgerRetryAt, reloaded.bigLedgerInFlight),
      (-2, 7.minutes, true)
    )
  }

  /** Issue 810: a request in flight completes into the state as it is then, whatever was
    * reconfigured meanwhile, leaving out the local roots of that state (`jobReqPublicRootPeers`,
    * ouroboros-network c45735a5,
    * `ouroboros-network/lib/Ouroboros/Network/PeerSelection/Governor/RootPeers.hs` 157-231, and
    * `jobReqBigLedgerPeers`, `Governor/BigLedgerPeers.hs` 164-225).
    */
  test("a root request completing after a reload is applied to the state as it is then") {
    val initial = start(Nil).copy(
      targets = Targets.relay,
      publicRootsInFlight = true,
      bigLedgerInFlight = true
    )
    val reloaded = PeerSelection
      .apply(
        initial,
        Event.RootsConfigured(LocalRoots.fromGroups(List(group(1, 1, 7))), BootstrapPeers.DontUse),
        t0
      )
      .state
    val roots = complete(
      reloaded,
      Outcome.RootsFound(PublicRoots(Set(7, 8), Set.empty), 5.seconds),
      t0
    )
    val bigLedger = complete(
      roots,
      Outcome.BigLedgerFound(BigLedgerRoots.Ledger(Set(9)), 5.seconds),
      t0
    )

    assertEquals(bigLedger.peers(7).origin, Origin.Local)
    assertEquals(bigLedger.peers.get(8).map(_.origin), Some(Origin.Public))
    assertEquals(bigLedger.peers.get(9).map(_.origin), Some(Origin.BigLedger))
    assert(!bigLedger.publicRootsInFlight && !bigLedger.bigLedgerInFlight)
    assertEquals((bigLedger.publicRootRetryAt, bigLedger.bigLedgerRetryAt), (5.seconds, 5.seconds))
    assertEquals(GovernorState.invariant(bigLedger), Nil)
  }

  test("churn targets computed under an old roots generation are ignored") {
    val initial = start(Nil).copy(rootsGeneration = BigInt(2), requested = Targets.relay)
    val stale = PeerSelection.apply(
      initial,
      Event.TargetsRequested(Targets.sync, Some(BigInt(1))),
      t0
    )
    assertEquals(stale.state.requested, Targets.relay)
  }

  test(
    "the decision, the events and the invariant need no deep stack for thousands of peers (ADR 0011)"
  ) {
    val peers = 4000
    val result =
      new java.util.concurrent.atomic.AtomicReference[Either[Throwable, (Int, List[String])]]
    val worker = new Thread(
      null,
      () =>
        result.set(
          scala.util.Try {
            val st0 = start(List(group(peers, peers, (1 to peers)*)))
            val (settled, jobs, _) = settle(st0, t0)
            val connects = jobs.collect { case Job.Connect(p, _, _, _) => p }
            val connected =
              connects.foldLeft(settled)((s, p) => complete(s, Outcome.Connected(p), t0))
            val (after, _, _) = settle(connected, t0)
            (connects.size, GovernorState.invariant(after).toList.map(_.toString))
          }.toEither
        ),
      "small-stack",
      256L * 1024
    )
    worker.start()
    worker.join()
    result.get match
      case Right((connects, broken)) =>
        assert(connects > 0)
        assertEquals(broken, Nil)
      case Left(e) => fail(s"the governor needs a deep stack: $e")
  }
