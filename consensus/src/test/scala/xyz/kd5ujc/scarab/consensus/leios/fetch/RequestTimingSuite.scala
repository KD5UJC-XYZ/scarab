// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios.fetch

import cats.syntax.all.*
import munit.ScalaCheckSuite
import org.scalacheck.{Gen, Prop}
import xyz.kd5ujc.scarab.consensus.leios.BytesSize
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word32

import FetchConfigSuite.{bytes, candidate, checked, word32}
import FetchTimes.{at, span}

/** `Test/Consensus/Leios/LeiosFetch/Timing.hs` of ouroboros-consensus ee9649b0 but its first case,
  * which looks for thunks in a stored clock and has no counterpart here: a case class holds values.
  * Then what its arithmetic does at its limits, and what may move a deadline.
  */
class RequestTimingSuite extends ScalaCheckSuite:
  import RequestTimingSuite.*

  private def inputs(size: Long): TimingSnapshot =
    TimingSnapshot.of(
      checked(candidate),
      at(0),
      Some(RttObservation(span(0.1), at(0))),
      bytes(size)
    )
  private def transferOf(size: Long): TimeSpan =
    TimeSpan.picoseconds(BigInt(size) * 8 * BigInt(10).pow(12) / 300000)

  private def allowance(
      now: BigDecimal,
      sample: Option[(BigDecimal, BigDecimal)]
  ): (TimeSpan, RttSource) =
    TimingSnapshot.roundTripAllowance(
      at(now),
      sample.map((roundTrip, completed) => RttObservation(span(roundTrip), at(completed)))
    )

  test("raw RTT freshness, cap and invalid samples") {
    assertEquals(allowance(31, None), (span(0.5), RttSource.MissingRtt))
    assertEquals(allowance(30, Some((0.1, 0))), (span(0.15), RttSource.KeepAliveSample))
    assertEquals(allowance(31, Some((0.1, 0))), (span(0.5), RttSource.StaleRtt))
    assertEquals(allowance(0, Some((1, 0))), (span(0.5), RttSource.KeepAliveSample))
    assertEquals(allowance(0, Some((0, 0))), (span(0.5), RttSource.InvalidRtt))
    assertEquals(allowance(0, Some((0.1, 1))), (span(0.5), RttSource.InvalidRtt))
  }

  // The last line is the reference's `Left "zero initial window"`.
  test("startup cumulative windows and widened maximum payload") {
    val assumed = InitialWindow.assumed
    assertEquals(assumed.roundsFor(bytes(0)), 1)
    assertEquals(assumed.roundsFor(bytes(43800)), 2)
    assertEquals(assumed.roundsFor(bytes(43801)), 3)
    val one = InitialWindow.from(bytes(1)).getOrElse(fail("a window of one byte"))
    assertEquals(one.roundsFor(bytes(Word32.Max.toLong)), 32)
    assertEquals(InitialWindow.from(bytes(0)), None)
  }

  test("actual request transfer and capped startup compete") {
    val s = inputs(65536)
    assertEquals(s.transfer, transferOf(65536))
    assertEquals(s.cold, span(0.45))
    assertEquals(s.source, RttSource.KeepAliveSample)
    val small = inputs(20000)
    assertEquals(small.transfer, transferOf(20000))
    assertEquals(small.cold, span(0.3))
    val solo = inputs(32768)
    assertEquals(solo.transfer, transferOf(32768))
    assertEquals(solo.cold, span(0.3))
    assertEquals(inputs(14600).cold, span(0.15))
    assertEquals(inputs(43800).cold, span(0.3))
    assertEquals(inputs(102200).cold, span(0.45))
    assertEquals(inputs(102201).cold, span(0.5))
  }

  test("unsent and inactive followers have no deadline") {
    val clock = RequestClock.of(inputs(1000))
    assertEquals(clock.deadline, None)
    assertEquals(clock.sent(at(0), Pipelining.Continuous).deadline, None)
  }

  test("FIFO transit is spent once; local handler readiness is separate") {
    val fresh = RequestClock.of(inputs(1000)).sent(at(0), Pipelining.Interrupted)
    assertEquals(fresh.activate(None, None).deadline, Some(at(0.3)))
    assertEquals(fresh.activate(Some(at(0.2)), None).deadline, Some(at(0.35)))
    assertEquals(fresh.activate(Some(at(0.2)), Some(at(0.7))).deadline, Some(at(0.85)))
  }

  test("known terminal wins over late planner observation") {
    val active =
      RequestClock.of(inputs(1000)).sent(at(0), Pipelining.Interrupted).activate(None, None)
    val early = active.received(at(0.1))
    // A timer wake just before the absolute deadline is not a stall.
    assertEquals(active.expire(at(0.2999999)), None)
    assertEquals(early.expire(at(10)), None)
    val once = active.expire(at(1)).getOrElse(fail("the clock did not fire"))
    assertEquals(once.expire(at(2)), None)
    assert(active.received(at(0.4)).lateReply)
  }

  test("fast terminal before send return retains original input time") {
    val clock = RequestClock
      .of(inputs(1000))
      .received(at(0.1))
      .sent(at(0.2), Pipelining.Interrupted)
      .activate(None, None)
    assertEquals(clock.receipt, Some(at(0.1)))
    assert(!clock.lateReply)
    assertEquals(clock.expire(at(10)), None)
  }

  test("later head activation cannot renew a clock") {
    val clock =
      RequestClock.of(inputs(1000)).sent(at(0), Pipelining.Interrupted).activate(None, None)
    assertEquals(clock.activate(Some(at(9)), Some(at(10))), clock)
  }

  test("a request is overdue at its deadline, and a reply read then is not late") {
    val active =
      RequestClock.of(inputs(1000)).sent(at(0), Pipelining.Interrupted).activate(None, None)
    val picosecond = TimeSpan.picoseconds(1)
    assert(active.expire(at(0.3)).isDefined)
    assertEquals(active.expire(at(0.3) + TimeSpan.picoseconds(-1)), None)
    assert(!active.received(at(0.3)).lateReply)
    assert(active.received(at(0.3) + picosecond).lateReply)
  }

  // 43,800 bytes take two round trips to start up from idle, 0.3 s, and one on a busy connection.
  test("only a request sent on an idle connection waits for its start-up") {
    val fast = checked(candidate.copy(serviceRate = word32(Word32.Max.toLong)))
    val snapshot =
      TimingSnapshot.of(fast, at(0), Some(RttObservation(span(0.1), at(0))), bytes(43800))
    def deadline(pipelining: Pipelining): Option[MonotonicTime] =
      RequestClock.of(snapshot).sent(at(0), pipelining).activate(None, None).deadline
    assertEquals(deadline(Pipelining.Interrupted), Some(at(0.45)))
    assertEquals(deadline(Pipelining.Continuous), Some(at(0.3)))
  }

  // A `DiffTime` is a whole number of picoseconds: `1.5 * d` and `fromRational` floor to one.
  test("spans that are not whole picoseconds are floored") {
    val odd = RttObservation(TimeSpan.picoseconds(3), at(0))
    val config = checked(candidate.copy(serviceRate = word32(300007)))
    val snapshot = TimingSnapshot.of(config, at(0), Some(odd), bytes(1))
    assertEquals(snapshot.roundTrip, TimeSpan.picoseconds(4))
    assertEquals(snapshot.transfer, TimeSpan.picoseconds(26666044)) // 26666044.4
    assertEquals(snapshot.cold, TimeSpan.picoseconds(4))
  }

  test("the largest request is timed without wrapping") {
    val slowest = checked(candidate.copy(serviceRate = word32(80673)))
    val snapshot = TimingSnapshot.of(slowest, at(0), None, bytes(Word32.Max.toLong))
    assertEquals(
      snapshot.transfer,
      TimeSpan.picoseconds(Word32.Max * 8 * BigInt(10).pow(12) / 80673)
    )
    // Instants are unbounded too: 2^63 nanoseconds and the 426,000 seconds of the transfer.
    val end = MonotonicTime.of(scala.concurrent.duration.Duration.fromNanos(Long.MaxValue))
    val clock = RequestClock.of(snapshot).sent(end, Pipelining.Continuous).activate(None, None)
    assertEquals(clock.deadline, Some(end + snapshot.roundTrip + snapshot.transfer))
  }

  property("the rounds are the fewest whose windows hold the request") {
    val sizes = Gen.oneOf(Gen.choose(0L, 1L << 20), Gen.choose(0L, Word32.Max.toLong))
    Prop.forAll(Gen.oneOf(Gen.const(14600L), Gen.choose(1L, Word32.Max.toLong)), sizes) {
      (window, size) =>
        val rounds =
          InitialWindow
            .from(bytes(window))
            .fold(fail("a positive window"))(_.roundsFor(bytes(size)))
        def delivered(k: Int): BigInt = BigInt(window) * ((BigInt(1) << k) - 1)
        assert(delivered(rounds) >= size)
        assert(rounds == 1 || delivered(rounds - 1) < size)
    }
  }

  // What the reference lets move a deadline is a second `sent`; its runtime takes each request's
  // send once from the send queue.
  property("no activation, reply or expiry moves a deadline once there is one") {
    Prop.forAll(snapshots, sends, Gen.listOf(observations)) { (snapshot, sent, steps) =>
      val start = RequestClock.of(snapshot).sent(sent.at, sent.pipelining)
      steps.foldLeft(start) { (clock, step) =>
        val after = step.applyTo(clock)
        assertEquals(after.snapshot, clock.snapshot)
        if clock.deadline.isDefined then assertEquals(after.deadline, clock.deadline)
        after
      }: Unit
    }
  }

  property("a clock fires at most once, never before its deadline nor after its reply") {
    Prop.forAll(snapshots, Gen.listOf(Gen.oneOf(observations, sends.map(Observation.Sent(_))))) {
      (snapshot, steps) =>
        val (_, fired) = steps.foldLeft((RequestClock.of(snapshot), 0)) {
          case ((clock, fired), step @ Observation.Expired(now)) =>
            val due = clock.receipt.isEmpty && clock.deadline.exists(now >= _) && fired == 0
            assertEquals(clock.expire(now).isDefined, due)
            (step.applyTo(clock), if due then 1 else fired)
          case ((clock, fired), step) => (step.applyTo(clock), fired)
        }
        assert(fired <= 1)
    }
  }

  property(
    "a deadline is never before the send, its round trip, the reply before it or its handler"
  ) {
    Prop.forAll(snapshots, sends, Gen.option(instants), Gen.option(instants)) {
      (snapshot, sent, predecessor, ready) =>
        val deadline = RequestClock
          .of(snapshot)
          .sent(sent.at, sent.pipelining)
          .activate(predecessor, ready)
          .deadline
          .getOrElse(fail("a sent head has a deadline"))
        val earliest = List(predecessor, ready).flatten :+ (sent.at + snapshot.roundTrip)
        earliest.foreach(from => assert(deadline >= from + snapshot.transfer))
        assert(earliest.exists(from => deadline - from <= snapshot.transfer.max(longest(snapshot))))
    }
  }

object RequestTimingSuite:
  /** One observation of a clock, or a look at whether it is overdue. */
  enum Observation:
    case Sent(observed: SendReturn)
    case Activated(predecessor: Option[MonotonicTime], ready: Option[MonotonicTime])
    case Received(at: MonotonicTime)
    case Expired(now: MonotonicTime)

    def applyTo(clock: RequestClock): RequestClock = this match
      case Sent(SendReturn(at, pipelining)) => clock.sent(at, pipelining)
      case Activated(predecessor, ready)    => clock.activate(predecessor, ready)
      case Received(at)                     => clock.received(at)
      case Expired(now)                     => clock.expire(now).getOrElse(clock)

  val instants: Gen[MonotonicTime] = Gen.choose(0, 3000).map(ms => at(BigDecimal(ms) / 1000))

  val snapshots: Gen[TimingSnapshot] = for
    now <- instants
    roundTrip <- Gen.choose(-10, 600).map(ms => span(BigDecimal(ms) / 1000))
    sample <- Gen.option(instants.map(RttObservation(roundTrip, _)))
    size <- Gen.oneOf(Gen.choose(0L, 600000L), Gen.choose(0L, Word32.Max.toLong))
  yield TimingSnapshot.of(checked(candidate), now, sample, BytesSize.wrap(size))

  val sends: Gen[SendReturn] =
    Gen.zip(instants, Gen.oneOf(Pipelining.values.toSeq)).map(SendReturn.apply.tupled)

  val observations: Gen[Observation] = Gen.frequency(
    2 -> Gen
      .zip(Gen.option(instants), Gen.option(instants))
      .map(Observation.Activated.apply.tupled),
    1 -> instants.map(Observation.Received(_)),
    4 -> instants.map(Observation.Expired(_))
  )

  private def longest(snapshot: TimingSnapshot): TimeSpan = snapshot.roundTrip.max(snapshot.cold)
