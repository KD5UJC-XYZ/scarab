// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.data.NonEmptyVector
import cats.effect.{IO, Ref}
import cats.effect.std.Queue
import cats.effect.testkit.TestControl
import cats.mtl.Handle
import cats.syntax.all.*
import fs2.Stream
import fs2.concurrent.{Signal, SignallingRef}
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.consensus.leios.{
  AcceptedAnnouncement,
  AcceptedVote,
  AddVoteResult,
  ElId,
  LeiosAcquisition,
  LeiosAnnounceState,
  LeiosNotVotedReason,
  LeiosPeriods,
  LeiosVotingDefect,
  OnTxValidated,
  TipCommittee,
  ValidationInfo,
  ValidationOutcome,
  VoteWindow,
  VoterElection,
  VotingKey,
  WhetherContinue
}
import xyz.kd5ujc.scarab.crypto.bls.{
  BlsError,
  Certificate,
  Committee,
  MinSig,
  RbHash,
  Seat,
  SeatId,
  Vote,
  Weight
}
import xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.{key, rbHash, right}
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint, LeiosTxHash}
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word32, Word64}

/** The voting thread (`runLeiosVoting`, ouroboros-consensus a65b396b
  * `Ouroboros/Consensus/Leios/Voting.hs:212-512`, its votes cast as e77b540d casts them) on the
  * virtual clock: a round kept per acquired closure until its window ends, made current while the
  * tip announces its block, its block validated as soon as it is current and the node accepted its
  * announcement, and its votes cast once its window opens; each reason the node does not vote met
  * on both sides. One-second slots from the epoch, the testnet's periods: a slot's window opens 3 s
  * after its onset, the vote ends 4 s later. Keys are throwaway keys made here.
  */
class LeiosVotingRunSuite extends xyz.kd5ujc.scarab.network.FailsOnUncaught:
  private lazy val keys = Vector.tabulate(4)(i => key(800 + i))

  /** Four equal seats, a quorum of three of them. */
  private lazy val committee = TipCommittee(
    right(Committee.honoured(keys.map(k => Seat(Weight(Rational(1, 4)), Some(k._2))))),
    Weight(Rational(3, 4))
  )

  /** Our keys: the first two seats'. */
  private lazy val ours = keys.take(2).map(k => right(VotingKey.of(k._1)))

  private val periods = LeiosPeriods(Word32.wrap(1000L), Word32.wrap(4000L), Word32.wrap(7000L))
  private val announcing: RbHash = rbHash(31)
  private val rival: RbHash = rbHash(33)
  private val slot = 100L
  private val point = EbPoint(Word64.fromUnsigned(slot), EbHash.fromBytes(rbHash(32).bytes))
  private val later = EbPoint(Word64.fromUnsigned(slot + 1), EbHash.fromBytes(rbHash(34).bytes))
  private val laterAnnouncing: RbHash = rbHash(35)

  /** The `n` th transaction from the last of a closure under check. */
  private def txOf(n: Int): LeiosTxHash = LeiosTxHash.fromBytes(rbHash(40 + n).bytes)

  private def picos(at: FiniteDuration): BigInt = BigInt(at.toNanos) * 1000
  private def onsetOf(s: Word64): FiniteDuration = s.toBigInt.toLong.seconds
  private val opens = 103.seconds
  private val ends = 107.seconds

  private def election(of: Word64, pool: Int): ElId =
    ElId(of, Bytes(Vector.fill(28)(pool.toByte)))

  private type Event = LeiosKernelEvent[String]

  /** A step of casting a vote, in the order the run took them: a vote traced, the vote state asked
    * to add a seat's vote, and a vote it did not add.
    */
  private enum Cast:
    case Voted(seat: Int)
    case Asked(seat: Int)
    case NotAdded(answer: AddVoteResult)

  private object Cast:
    def of(event: Event): Option[Cast] = event match
      case LeiosKernelEvent.Voted(_, vote) => Some(Voted(vote.voter.index))
      case LeiosKernelEvent.NotVoted(_, LeiosNotVotedReason.VoteNotAdded(answer)) =>
        Some(NotAdded(answer))
      case _ => None

  /** What a run is driven by and leaves to look at: its traces, the closures it validated, the vote
    * state, the acquired closures, the tip's announcement, the accepted announcements, the verdict
    * a check reaches and how many transactions it validates first.
    */
  private final case class Run(
      traces: Ref[IO, Vector[Event]],
      casts: Ref[IO, Vector[Cast]],
      validated: Ref[IO, Int],
      votes: LeiosVotes[IO],
      acquisitions: LeiosAcquisitions[IO],
      acquired: Queue[IO, LeiosAcquisition],
      tip: SignallingRef[IO, Option[(EbPoint, RbHash)]],
      accepted: SignallingRef[IO, LeiosAnnounceState],
      verdict: Ref[IO, ValidationOutcome[String]],
      txs: Ref[IO, Int],
      applied: Queue[IO, Unit]
  ):
    def voted: IO[Vector[Vote]] =
      traces.get.map(_.collect { case LeiosKernelEvent.Voted(_, v) => v })
    def notVoted: IO[Vector[(EbPoint, LeiosNotVotedReason[String])]] =
      traces.get.map(_.collect { case LeiosKernelEvent.NotVoted(p, r) => p -> r })
    def accept(rb: RbHash, at: FiniteDuration, pool: Int = 1, of: Word64 = point.slot): IO[Unit] =
      accepted.update(_.accept(AcceptedAnnouncement(election(of, pool), rb, picos(at))))
    def announces(p: EbPoint, rb: RbHash): IO[Unit] = tip.set(Some(p -> rb))
    def acquire(p: EbPoint): IO[Unit] = acquisitions.emit(Vector(LeiosAcquisition.EbTxs(p)))

  private def created: IO[Run] =
    (
      Ref.of[IO, Vector[Event]](Vector.empty),
      Ref.of[IO, Vector[Cast]](Vector.empty),
      Ref.of[IO, Int](0),
      LeiosVotesSuite.over(IO.pure(Right(Some(committee))), IO.pure(_ => true)),
      LeiosAcquisitions.create[IO].flatMap(a => a.subscribed.tupleLeft(a)),
      SignallingRef[IO, Option[(EbPoint, RbHash)]](None),
      SignallingRef[IO, LeiosAnnounceState](LeiosAnnounceState.empty),
      // a valid closure, its check timed at 42 ms by `validate` itself
      Ref.of[IO, ValidationOutcome[String]](ValidationOutcome.Valid(2, 3, 42.millis)),
      Ref.of[IO, Int](0),
      Queue.unbounded[IO, Unit]
    ).mapN {
      case (traces, casts, validated, votes, (all, mine), tip, accepted, verdict, txs, applied) =>
        Run(traces, casts, validated, votes, all, mine, tip, accepted, verdict, txs, applied)
    }

  /** The node over `run`: its elections seated as `seated` says, the tip, the closure check and the
    * vote state the run's.
    */
  private def env(
      run: Run,
      seated: Word64 => Option[VoterElection]
  ): LeiosVoterEnv[IO, String] =
    new LeiosVoterEnv[IO, String]:
      def now: IO[BigInt] = IO.realTime.map(picos)
      def election(s: Word64): IO[Option[VoterElection]] = IO.pure(seated(s))
      def tipAnnouncement: IO[Option[(EbPoint, RbHash)]] = run.tip.get
      def tipChanges: Stream[IO, Unit] = run.tip.discrete.void
      def announcements: Signal[IO, LeiosAnnounceState] = run.accepted
      def validate(
          p: EbPoint,
          rb: RbHash,
          onTxValidated: OnTxValidated[IO]
      ): IO[ValidationOutcome[String]] =
        run.tip.get.flatMap {
          case Some(tip) if tip == (p -> rb) =>
            // each transaction validates once the test says so, and the check tells of it then
            run.validated.update(_ + 1) *> run.txs.get.flatMap(n =>
              cats.Monad[IO].tailRecM(n) { left =>
                if left == 0 then run.verdict.get.map(Right(_))
                else
                  run.applied.take *> onTxValidated(ValidationInfo.Applied(txOf(left))).map {
                    case WhetherContinue.StopValidating =>
                      Right(ValidationOutcome.NoLongerCurrent)
                    case WhetherContinue.ContinueValidating => Left(left - 1)
                  }
              }
            )
          case _ => IO.pure(ValidationOutcome.NoLongerCurrent)
        }
      def addVote(vote: AcceptedVote[TipCommittee]): IO[AddVoteResult] =
        run.casts.update(_ :+ Cast.Asked(vote.vote.voter.index)) *> IO.realTimeInstant.flatMap(
          now =>
            Handle
              .allow[LeiosVotesDefect](
                run.votes.accepted(
                  vote,
                  LeiosVotes.Verified.unread(vote.vote),
                  LeiosNotifyHandling.picos(now),
                  IO.pure(true)
                )
              )
              .rescue(e => IO.raiseError(new AssertionError(e.toString)))
        )

  private val leios: Word64 => Option[VoterElection] =
    s => Some(VoterElection(committee, periods, picos(onsetOf(s))))

  /** The thread over `run` with `keys`, the node's start read as it starts; `over` changes what it
    * reads of the node.
    */
  private def thread(
      run: Run,
      keys: Vector[VotingKey],
      seated: Word64 => Option[VoterElection] = leios,
      over: LeiosVoterEnv[IO, String] => LeiosVoterEnv[IO, String] = identity
  ): IO[Unit] =
    Handle
      .allow[LeiosVotingDefect](
        StartFloor
          .read(IO.realTimeInstant)
          .flatMap(started =>
            LeiosVotingRun.run[IO, String](
              over(env(run, seated)),
              NonEmptyVector.fromVector(keys).map(LeiosVotingRun.Voting(_, run.acquired)),
              e => run.traces.update(_ :+ e) *> run.casts.update(_ ++ Cast.of(e)),
              started
            )
          )
      )
      .rescue(e => IO.raiseError(new AssertionError(e.toString)))

  /** `control` run on by `by`, each timer due meanwhile woken at its own time, in order. */
  private def advance(control: TestControl[Unit], by: FiniteDuration): IO[Unit] =
    control.tick *> control.nextInterval.flatMap { next =>
      if by <= Duration.Zero then IO.unit
      else if next > Duration.Zero && next <= by then
        control.advanceAndTick(next) *> advance(control, by - next)
      else control.advanceAndTick(by)
    }

  /** The usual round: the tip announces the block, the node accepted the announcement half a second
    * after the onset, and the closure is acquired then.
    */
  private def usual(run: Run, acceptedAt: FiniteDuration = 100500.millis): IO[Unit] =
    run.accept(announcing, acceptedAt) *> run.announces(point, announcing) *> run.acquire(point)

  test("validated once current and accepted, a vote per seat when the window opens, not before") {
    for
      run <- created
      control <- TestControl.execute(thread(run, ours))
      _ <- control.tick *> advance(control, 100500.millis)
      _ <- usual(run) *> control.tick
      validatedEarly <- run.validated.get
      _ <- advance(control, opens - 100500.millis - 1.nano)
      early <- run.voted
      _ <- advance(control, 1.nano)
      voted <- run.voted
      voters <- run.votes.voters(announcing)
      traced <- run.traces.get
    yield
      // validated as soon as the round is current, before the window opens
      assertEquals(validatedEarly, 1)
      // `EbValidated` with the duration `validate` timed, not one the loop measures around it
      // (`TraceLeiosEbValidated`, ouroboros-consensus d6856cd1 `Ouroboros/Consensus/Leios/
      // Voting.hs:394-395`)
      assertEquals(
        traced.collect { case LeiosKernelEvent.EbValidated(p, r, a, took) => (p, r, a, took) },
        Vector((point, 2, 3, 42.millis))
      )
      assertEquals(early, Vector.empty)
      assertEquals(
        voted.map(v => (v.voter.index, v.announcingRbHash)),
        Vector(0 -> announcing, 1 -> announcing)
      )
      assertEquals(voters.keySet.map(_.index), Set(0, 1))
  }

  test(
    "AnnouncedLate: accepted past L_hdr after the onset, no vote and no validation; at it, a vote"
  ) {
    for
      late <- created
      control <- TestControl.execute(thread(late, ours))
      _ <- control.tick *> advance(control, 101.seconds)
      _ <- usual(late, acceptedAt = 101.seconds + 1.nano) *> control.tick
      _ <- advance(control, 10.seconds)
      lateNot <- late.notVoted
      lateChecked <- late.validated.get
      atLHdr <- created
      control2 <- TestControl.execute(thread(atLHdr, ours))
      _ <- control2.tick *> advance(control2, 101.seconds)
      _ <- usual(atLHdr, acceptedAt = 101.seconds) *> control2.tick
      _ <- advance(control2, 10.seconds)
      atVoted <- atLHdr.voted
    yield
      assertEquals(lateNot, Vector(point -> LeiosNotVotedReason.AnnouncedLate(1.second + 1.nano)))
      assertEquals(lateChecked, 0)
      assertEquals(atVoted.size, 2)
  }

  test(
    "NotAccepted: the window ends with no announcement accepted; accepted before it ends, votes"
  ) {
    for
      run <- created
      control <- TestControl.execute(thread(run, ours))
      _ <- control.tick *> advance(control, 100500.millis)
      _ <- run.announces(point, announcing) *> run.acquire(point) *> control.tick
      _ <- advance(control, ends - 100500.millis - 1.nano)
      before <- run.notVoted
      _ <- advance(control, 1.nano)
      after <- run.notVoted
      checked <- run.validated.get
      late <- created
      control2 <- TestControl.execute(thread(late, ours))
      _ <- control2.tick *> advance(control2, 100500.millis)
      _ <- late.announces(point, announcing) *> late.acquire(point) *> control2.tick
      // accepted later, but with an age within L_hdr as stamped
      _ <- advance(control2, 2.seconds)
      _ <- late.accept(announcing, 100900.millis) *> control2.tick
      _ <- advance(control2, 5.seconds)
      votedLate <- late.voted
    yield
      assertEquals(before, Vector.empty)
      assertEquals(after, Vector(point -> LeiosNotVotedReason.NotAccepted))
      assertEquals(checked, 0)
      assertEquals(votedLate.size, 2)
  }

  test("Equivocated: another announcement of the election accepted; another election's, a vote") {
    for
      run <- created
      control <- TestControl.execute(thread(run, ours))
      _ <- control.tick *> advance(control, 100500.millis)
      _ <- run.accept(rival, 100400.millis) *> usual(run) *> control.tick
      _ <- advance(control, 10.seconds)
      equivocated <- run.notVoted
      other <- created
      control2 <- TestControl.execute(thread(other, ours))
      _ <- control2.tick *> advance(control2, 100500.millis)
      _ <- other.accept(rival, 100400.millis, pool = 2) *> usual(other) *> control2.tick
      _ <- advance(control2, 10.seconds)
      votedOther <- other.voted
    yield
      assertEquals(equivocated, Vector(point -> LeiosNotVotedReason.Equivocated))
      assertEquals(votedOther.size, 2)
  }

  test(
    "Equivocated at the cast: the second announcement accepted after the check, before the window"
  ) {
    for
      run <- created
      control <- TestControl.execute(thread(run, ours))
      _ <- control.tick *> advance(control, 100500.millis)
      _ <- usual(run) *> control.tick
      validated <- run.validated.get
      _ <- run.accept(rival, 101.seconds) *> control.tick
      _ <- advance(control, 5.seconds)
      reasons <- run.notVoted
      voted <- run.voted
    yield
      assertEquals(validated, 1)
      assertEquals(reasons, Vector(point -> LeiosNotVotedReason.Equivocated))
      assertEquals(voted, Vector.empty)
  }

  test(
    "TipDoesNotAnnounce: a tip that never announces the block, no validation, at the window's end"
  ) {
    for
      run <- created
      control <- TestControl.execute(thread(run, ours))
      _ <- control.tick *> advance(control, 100500.millis)
      _ <- run.accept(announcing, 100500.millis) *> run.acquire(point) *> control.tick
      _ <- advance(control, 10.seconds)
      reasons <- run.notVoted
      checked <- run.validated.get
    yield
      assertEquals(reasons, Vector(point -> LeiosNotVotedReason.TipDoesNotAnnounce))
      assertEquals(checked, 0)
  }

  test("an endorser block acquired before the voting thread starts is voted for") {
    for
      run <- created
      control <- TestControl.execute(thread(run, ours))
      // the thread runs from the first tick
      _ <- control.advance(100500.millis) *> usual(run)
      _ <- advance(control, 3.seconds)
      voted <- run.voted
    yield assertEquals(voted.map(_.announcingRbHash).distinct, Vector(announcing))
  }

  /** A run whose thread starts at `start` (the block announced, accepted and acquired by then, as
    * [[usual]] does), and then runs ten seconds on: its votes, its traces and the closures it
    * checked.
    */
  private def startedAt(start: FiniteDuration): IO[(Vector[Vote], Vector[Event], Int)] =
    for
      run <- created
      gate <- IO.deferred[Unit]
      control <- TestControl.execute(gate.get *> thread(run, ours))
      _ <- control.tick *> advance(control, start)
      _ <- usual(run) *> gate.complete(()) *> control.tick
      _ <- advance(control, 10.seconds)
      voted <- run.voted
      traced <- run.traces.get
      validated <- run.validated.get
    yield (voted, traced, validated)

  test(
    "a thread started once the window opened casts no vote in it and says so once; before, votes"
  ) {
    // seeded start times between the acceptance and the window's end, and both sides of its opening
    val seeded = org.scalacheck.Gen
      .listOfN(10, org.scalacheck.Gen.choose(100600L, 106900L).map(_.millis))
      .apply(org.scalacheck.Gen.Parameters.default, org.scalacheck.rng.Seed(1970L))
      .getOrElse(fail("no start times generated"))
    val starts = seeded ++ Vector(opens - 1.nano, opens, opens + 1.nano)
    starts.traverse(s => startedAt(s).tupleLeft(s)).map { results =>
      results.foreach { case (start, (voted, traced, validated)) =>
        val skipped = traced.collect { case LeiosKernelEvent.WindowOpenAtStart(p, _, _) => p }
        // the block is checked as before: only the signing waits for a window opened later
        assertEquals(validated, 1, s"started at $start")
        if start < opens then
          assertEquals(voted.map(_.voter.index), Vector(0, 1), s"started at $start")
          assertEquals(skipped, Vector.empty, s"started at $start")
        else
          assertEquals(voted, Vector.empty, s"started at $start")
          assertEquals(skipped, Vector(point), s"started at $start")
          // said with the start, as the thread read it at `start` (to the test clock's millisecond),
          // and the clock's reading once the window is open
          traced
            .collect { case LeiosKernelEvent.WindowOpenAtStart(_, started, now) =>
              started -> now
            }
            .foreach { (started, now) =>
              assert(
                started <= picos(start) && picos(start) - started < picos(1.milli),
                s"started at $start: the start said is $started"
              )
              assert(now >= started.max(picos(opens)), s"started at $start: read at $now")
            }
          assertEquals(
            traced.collect { case LeiosKernelEvent.NotVoted(p, r) => p -> r },
            Vector.empty,
            s"started at $start"
          )
      }
      assert(results.exists(_._1 < opens) && results.exists(_._1 >= opens), s"${results.map(_._1)}")
    }
  }

  test("started in one election's open window, the thread votes in the next one's") {
    for
      run <- created
      gate <- IO.deferred[Unit]
      control <- TestControl.execute(gate.get *> thread(run, ours))
      _ <- control.tick *> advance(control, 103500.millis)
      _ <- usual(run) *> gate.complete(()) *> control.tick *> advance(control, 1.second)
      // the next slot's block, announced by the tip next, its window opening at 104 s
      _ <- run.accept(laterAnnouncing, 101500.millis, of = later.slot) *>
        run.announces(later, laterAnnouncing) *> run.acquire(later) *> control.tick
      _ <- advance(control, 10.seconds)
      voted <- run.voted
      traced <- run.traces.get
    yield
      assertEquals(
        traced.collect { case LeiosKernelEvent.WindowOpenAtStart(p, _, _) => p },
        Vector(point)
      )
      assertEquals(
        voted.map(v => (v.voter.index, v.announcingRbHash)),
        Vector(0 -> laterAnnouncing, 1 -> laterAnnouncing)
      )
  }

  /** `env`, whose first read of the accepted announcements once a closure was checked, the voter's
    * last look before it votes, says so on `reached` and waits for `resume`.
    */
  private def heldAtCast(
      armed: Ref[IO, Boolean],
      reached: cats.effect.Deferred[IO, Unit],
      resume: cats.effect.Deferred[IO, Unit]
  )(env: LeiosVoterEnv[IO, String]): LeiosVoterEnv[IO, String] =
    new LeiosVoterEnv[IO, String]:
      def now: IO[BigInt] = env.now
      def election(s: Word64): IO[Option[VoterElection]] = env.election(s)
      def tipAnnouncement: IO[Option[(EbPoint, RbHash)]] = env.tipAnnouncement
      def tipChanges: Stream[IO, Unit] = env.tipChanges
      def announcements: Signal[IO, LeiosAnnounceState] = new Signal[IO, LeiosAnnounceState]:
        def discrete: Stream[IO, LeiosAnnounceState] = env.announcements.discrete
        def continuous: Stream[IO, LeiosAnnounceState] = env.announcements.continuous
        def get: IO[LeiosAnnounceState] =
          armed.getAndSet(false).ifM(reached.complete(()) *> resume.get, IO.unit) *>
            env.announcements.get
      def validate(
          p: EbPoint,
          rb: RbHash,
          onTxValidated: OnTxValidated[IO]
      ): IO[ValidationOutcome[String]] = env.validate(p, rb, onTxValidated) <* armed.set(true)
      def addVote(vote: AcceptedVote[TipCommittee]): IO[AddVoteResult] = env.addVote(vote)

  test("a round the tip left as the voter skips it is neither concluded by it nor said skipped") {
    for
      run <- created
      armed <- Ref.of[IO, Boolean](false)
      reached <- IO.deferred[Unit]
      resume <- IO.deferred[Unit]
      gate <- IO.deferred[Unit]
      control <- TestControl.execute(
        gate.get *> thread(run, ours, over = heldAtCast(armed, reached, resume))
      )
      // started half a second into the window of the tip's block; the next block's round kept too
      _ <- control.tick *> advance(control, 103500.millis)
      _ <- usual(run) *> run.accept(laterAnnouncing, 101500.millis, of = later.slot) *>
        run.acquire(later) *> gate.complete(()) *> control.tick
      atCast <- reached.tryGet
      // while the voter takes its last look, the tip moves on and the keeper makes the next
      // block's round current
      _ <- run.announces(later, laterAnnouncing) *> control.tick
      _ <- resume.complete(()) *> control.tick
      _ <- advance(control, 10.seconds)
      traced <- run.traces.get
      voted <- run.voted
    yield
      assertEquals(atCast, Some(()), "the voter reached its last look")
      assertEquals(
        traced.collect { case LeiosKernelEvent.WindowOpenAtStart(p, _, _) => p },
        Vector.empty,
        "no skip said for a round no longer current"
      )
      // the round's end says why the node did not vote, as the voter did not conclude it
      assert(
        traced.exists {
          case LeiosKernelEvent.NotVoted(p, _) => p == point
          case _                               => false
        },
        traced.mkString("\n")
      )
      // the next block's window opened after the start: voted in, once per seat
      assertEquals(
        voted.map(v => (v.voter.index, v.announcingRbHash)),
        Vector(0 -> laterAnnouncing, 1 -> laterAnnouncing)
      )
  }

  test("an endorser block announced again is voted for only once its closure is acquired there") {
    val again = EbPoint(later.slot, point.hash)
    for
      run <- created
      control <- TestControl.execute(thread(run, ours))
      _ <- control.tick *> advance(control, 100500.millis)
      _ <- usual(run) *> control.tick
      _ <- advance(control, 3.seconds)
      first <- run.voted
      // the next block announces the same endorser block, which no peer offers at its slot yet
      _ <- run.accept(laterAnnouncing, 101500.millis, of = again.slot)
      _ <- run.announces(again, laterAnnouncing) *> control.tick
      _ <- advance(control, 1.second)
      announced <- run.voted
      _ <- run.acquire(again) *> control.tick *> advance(control, 1.second)
      acquired <- run.voted
    yield
      assertEquals(first.map(_.announcingRbHash).distinct, Vector(announcing))
      assertEquals(announced, first, "the announcement alone brings no vote")
      assertEquals(
        acquired.map(_.announcingRbHash).distinct,
        Vector(announcing, laterAnnouncing)
      )
  }

  test("the tip moving off stops the check; back before the window ends, revalidated and voted") {
    for
      run <- created
      _ <- run.txs.set(3)
      control <- TestControl.execute(thread(run, ours))
      _ <- control.tick *> advance(control, 100500.millis)
      _ <- usual(run) *> control.tick
      // the tip moves off during the first transaction: once it validated the check stops
      _ <- advance(control, 500.millis) *> run.tip.set(None) *> control.tick
      _ <- run.applied.offer(()) *> control.tick
      stopped <- run.voted
      // back on the announcing block: the round is current again, and validated again
      _ <- run.announces(point, announcing) *> control.tick
      _ <- List.fill(3)(run.applied.offer(())).sequence_ *> control.tick
      _ <- advance(control, 4.seconds)
      checks <- run.validated.get
      voted <- run.voted
      seen <- run.traces.get
      moved <- created
      _ <- moved.txs.set(3)
      control2 <- TestControl.execute(thread(moved, ours))
      _ <- control2.tick *> advance(control2, 100500.millis)
      _ <- usual(moved) *> control2.tick
      _ <- advance(control2, 500.millis) *> moved.tip.set(None) *> control2.tick
      _ <- moved.applied.offer(()) *> control2.tick
      _ <- advance(control2, 10.seconds)
      gone <- moved.notVoted
      goneVoted <- moved.voted
      goneTold <- moved.traces.get.map(_.collect { case LeiosKernelEvent.EbTxValidated(p, info) =>
        p -> info
      })
    yield
      assertEquals(stopped, Vector.empty)
      assertEquals(checks, 2, seen.mkString("\n"))
      assertEquals(voted.size, 2)
      assertEquals(gone, Vector(point -> LeiosNotVotedReason.TipDoesNotAnnounce))
      assertEquals(goneVoted, Vector.empty)
      // the one transaction that validated is traced, though the round was over by then
      // (`onTxValidated`, ouroboros-consensus ee9649b0 `Ouroboros/Consensus/Leios/Voting.hs:
      // 484-487`)
      assertEquals(goneTold, Vector(point -> ValidationInfo.Applied(txOf(3))))
  }

  test("the tip moving off during the last transaction: no `EbValidated`, though all validated") {
    for
      run <- created
      _ <- run.txs.set(1)
      control <- TestControl.execute(thread(run, ours))
      _ <- control.tick *> advance(control, 100500.millis)
      _ <- usual(run) *> control.tick
      _ <- run.tip.set(None) *> control.tick
      _ <- run.applied.offer(()) *> control.tick
      _ <- advance(control, 10.seconds)
      seen <- run.traces.get
      gone <- run.notVoted
    yield
      assertEquals(
        seen.collect { case LeiosKernelEvent.EbTxValidated(p, i) => p -> i },
        Vector(point -> ValidationInfo.Applied(txOf(1)))
      )
      assertEquals(seen.collect { case e: LeiosKernelEvent.EbValidated[?] => e }, Vector.empty)
      assertEquals(gone, Vector(point -> LeiosNotVotedReason.TipDoesNotAnnounce))
  }

  test(
    "TooLate: a closure acquired after its window's end, unvalidated; just before it, validated"
  ) {
    for
      run <- created
      control <- TestControl.execute(thread(run, ours))
      _ <- control.tick *> advance(control, ends)
      _ <- usual(run) *> control.tick
      reasons <- run.notVoted
      checked <- run.validated.get
      inTime <- created
      control2 <- TestControl.execute(thread(inTime, ours))
      _ <- control2.tick *> advance(control2, ends - 1.nano)
      _ <- usual(inTime) *> control2.tick
      inTimeChecked <- inTime.validated.get
    yield
      assertEquals(reasons, Vector(point -> LeiosNotVotedReason.TooLate))
      assertEquals(checked, 0)
      assertEquals(inTimeChecked, 1)
  }

  test("Superseded: a round below the floor a later current round raised; alone, it is voted in") {
    for
      run <- created
      control <- TestControl.execute(thread(run, ours))
      _ <- control.tick *> advance(control, 101500.millis)
      _ <- run.accept(announcing, 100500.millis) *> run.accept(
        laterAnnouncing,
        101500.millis,
        of = later.slot
      )
      // the later block's round is current first, then the tip goes back to the earlier block's
      _ <- run.verdict
        .set(ValidationOutcome.NotValid(LeiosNotVotedReason.EbInvalid("refused"))) *> run.announces(
        later,
        laterAnnouncing
      )
      _ <- run.acquire(point) *> run.acquire(later) *> control.tick
      _ <- run.verdict
        .set(ValidationOutcome.Valid(0, 0, Duration.Zero)) *> run.announces(
        point,
        announcing
      ) *> control.tick
      _ <- advance(control, 10.seconds)
      reasons <- run.notVoted
      voted <- run.voted
    yield
      assertEquals(
        reasons,
        Vector(
          later -> LeiosNotVotedReason.EbInvalid("refused"),
          point -> LeiosNotVotedReason.Superseded(later.slot)
        )
      )
      assertEquals(voted, Vector.empty)
  }

  test("a vote raises the floor: a competing block of the same election is not voted for") {
    for
      run <- created
      control <- TestControl.execute(thread(run, ours))
      _ <- control.tick *> advance(control, 100500.millis)
      _ <- usual(run) *> control.tick *> advance(control, 3.seconds)
      first <- run.voted
      // another endorser block of the same slot, announced by another block the tip now is
      other = point.copy(hash = EbHash.fromBytes(rbHash(36).bytes))
      _ <- run.accept(rival, 100600.millis, pool = 2) *> run.announces(other, rival)
      _ <- run.acquire(other) *> control.tick *> advance(control, 10.seconds)
      all <- run.voted
      reasons <- run.notVoted
    yield
      assertEquals(first.size, 2)
      assertEquals(all.size, 2)
      assertEquals(
        reasons,
        Vector(other -> LeiosNotVotedReason.Superseded(Word64.fromUnsigned(101)))
      )
  }

  test("NoLeiosLedgerView and NotOnCommittee at the acquisition, before anything else") {
    for
      run <- created
      control <- TestControl.execute(thread(run, ours, _ => None))
      _ <- control.tick *> usual(run) *> control.tick
      noView <- run.notVoted
      seatless <- created
      stranger = Vector(right(VotingKey.of(key(899)._1)))
      control2 <- TestControl.execute(thread(seatless, stranger))
      _ <- control2.tick *> usual(seatless) *> control2.tick
      noSeat <- seatless.notVoted
    yield
      assertEquals(noView, Vector(point -> LeiosNotVotedReason.NoLeiosLedgerView))
      assertEquals(noSeat, Vector(point -> LeiosNotVotedReason.NotOnCommittee))
  }

  test("an invalid closure is EbInvalid, an unavailable one TxsUnavailable: no vote") {
    for
      invalid <- created
      _ <- invalid.verdict.set(ValidationOutcome.NotValid(LeiosNotVotedReason.EbInvalid("spent")))
      control <- TestControl.execute(thread(invalid, ours))
      _ <- control.tick *> advance(control, 100500.millis)
      _ <- usual(invalid) *> control.tick *> advance(control, 10.seconds)
      invalidReasons <- invalid.notVoted
      unreadable <- created
      _ <- unreadable.verdict.set(ValidationOutcome.NotValid(LeiosNotVotedReason.TxsUnavailable))
      control2 <- TestControl.execute(thread(unreadable, ours))
      _ <- control2.tick *> advance(control2, 100500.millis)
      _ <- usual(unreadable) *> control2.tick *> advance(control2, 10.seconds)
      unreadableReasons <- unreadable.notVoted
    yield
      assertEquals(invalidReasons, Vector(point -> LeiosNotVotedReason.EbInvalid("spent")))
      assertEquals(unreadableReasons, Vector(point -> LeiosNotVotedReason.TxsUnavailable))
  }

  /** Our votes of the seats `seats` counted already, before the round. */
  private def known(run: Run, seats: Vector[Int]): IO[Unit] =
    seats.traverse_ { i =>
      val v = right(Vote.sign(ours(i).secret, right(SeatId.fromInt(i)), announcing))
      Handle
        .allow[LeiosVotesDefect](
          run.votes.accepted(
            AcceptedVote(v, point.slot, committee, VoteWindow.of(periods, 0)),
            LeiosVotes.Verified.unread(v),
            0,
            IO.pure(true)
          )
        )
        .rescue(e => IO.raiseError(new AssertionError(e.toString)))
    }

  test(
    "each vote not added is traced, then a VoteNotAdded; the round is concluded all the same"
  ) {
    for
      run <- created
      _ <- known(run, Vector(0, 1))
      control <- TestControl.execute(thread(run, ours))
      _ <- control.tick *> advance(control, 100500.millis)
      _ <- usual(run) *> control.tick *> advance(control, 3.seconds)
      casts <- run.casts.get
      // another endorser block of the same slot, announced by another block the tip now is: the
      // floor is past the slot, though neither vote was added
      other = point.copy(hash = EbHash.fromBytes(rbHash(36).bytes))
      _ <- run.accept(rival, 100600.millis, pool = 2) *> run.announces(other, rival)
      _ <- run.acquire(other) *> control.tick *> advance(control, 10.seconds)
      reasons <- run.notVoted
      validated <- run.validated.get
      partial <- created
      _ <- known(partial, Vector(0))
      control2 <- TestControl.execute(thread(partial, ours))
      _ <- control2.tick *> advance(control2, 100500.millis)
      _ <- usual(partial) *> control2.tick *> advance(control2, 10.seconds)
      partialReasons <- partial.notVoted
      partialCasts <- partial.casts.get
    yield
      // seat by seat, each vote traced, then the vote state asked, then its refusal traced
      // (ouroboros-consensus e77b540d `castVote`, `Voting.hs:397-406`); at rc-2026w49 neither vote
      // was traced, and one `VoteNotAdded` told it
      assertEquals(
        casts,
        Vector(
          Cast.Voted(0),
          Cast.Asked(0),
          Cast.NotAdded(AddVoteResult.AlreadyKnown),
          Cast.Voted(1),
          Cast.Asked(1),
          Cast.NotAdded(AddVoteResult.AlreadyKnown)
        )
      )
      assertEquals(
        reasons,
        Vector(
          point -> LeiosNotVotedReason.VoteNotAdded(AddVoteResult.AlreadyKnown),
          point -> LeiosNotVotedReason.VoteNotAdded(AddVoteResult.AlreadyKnown),
          other -> LeiosNotVotedReason.Superseded(Word64.fromUnsigned(slot + 1))
        )
      )
      // the competing block never became current, so it was never checked
      assertEquals(validated, 1)
      assertEquals(
        partialCasts,
        Vector(
          Cast.Voted(0),
          Cast.Asked(0),
          Cast.NotAdded(AddVoteResult.AlreadyKnown),
          Cast.Voted(1),
          Cast.Asked(1)
        )
      )
      assertEquals(
        partialReasons,
        Vector(point -> LeiosNotVotedReason.VoteNotAdded(AddVoteResult.AlreadyKnown))
      )
  }

  test("a round no longer current when its window opens: no vote, and its end says why") {
    for
      run <- created
      control <- TestControl.execute(thread(run, ours))
      _ <- control.tick *> advance(control, 100500.millis)
      _ <- usual(run) *> control.tick
      validated <- run.validated.get
      // validated, waiting for the window; the tip moves off just before it opens
      _ <- advance(control, opens - 100500.millis - 1.nano) *> run.tip.set(None)
      _ <- advance(control, 1.nano)
      atOpening <- run.notVoted
      _ <- advance(control, 10.seconds)
      reasons <- run.notVoted
      voted <- run.voted
    yield
      assertEquals(validated, 1)
      // nothing when the window opens; the reason comes with the round's end (`endedReason`)
      assertEquals(atOpening, Vector.empty)
      assertEquals(voted, Vector.empty)
      assertEquals(reasons, Vector(point -> LeiosNotVotedReason.TipDoesNotAnnounce))
  }

  test("the thread's copies of the keys sign once the keys they are of are erased, until its end") {
    def signs(k: VotingKey): Boolean = MinSig.sign(k.secret, Bytes.empty).isRight
    // the end of the run, a failure of it, and its cancellation
    List(IO.unit, IO.raiseError(new RuntimeException("the run failed")), IO.canceled).traverse_ {
      end =>
        val fresh = keys.take(2).map(k => right(VotingKey.of(right(k._1.duplicate))))
        for
          held <- Ref.of[IO, Vector[VotingKey]](Vector.empty)
          during <- Ref.of[IO, Vector[Boolean]](Vector.empty)
          scope <- LeiosVotingRun
            .ownKeys[IO](fresh)
            .use { own =>
              val copies = right(own).fold(Vector.empty)(_.toVector)
              held.set(copies) *> IO(fresh.foreach(_.forget())) *>
                IO(copies.map(signs)).flatMap(during.set) *> end
            }
            .start
          _ <- scope.join
          signed <- during.get
          copies <- held.get
        yield
          assertEquals(signed, Vector(true, true), "the copies sign without the keys")
          assertEquals(copies.map(_.secret.isForgotten), Vector(true, true), "erased at the end")
    }
  }

  test("a voting key erased before the thread's copy is made is a typed failure, not a silence") {
    val erased = right(VotingKey.of(right(keys(0)._1.duplicate)))
    erased.forget()
    LeiosVotingRun
      .ownKeys[IO](Vector(ours(1), erased))
      .use(own => IO(assertEquals(own.void, Left(BlsError.KeyForgotten)))) *>
      // the copy made beside it is erased at once, not when the run ends
      IO.defer {
        val made = scala.collection.mutable.ArrayBuffer.empty[VotingKey]
        LeiosVotingRun
          .ownKeysWith[IO](Vector(ours(1), erased))(_.duplicate.map { copy =>
            made += copy
            copy
          })
          .use(_ => IO(assertEquals(made.map(_.secret.isForgotten).toVector, Vector(true))))
      } *>
      LeiosVotingRun
        .ownKeys[IO](Vector.empty)
        .use(own => IO(assertEquals(own.map(_.isEmpty), Right(true))))
  }

  test("a copy made before one whose copying throws is erased") {
    val made = scala.collection.mutable.ArrayBuffer.empty[VotingKey]
    val defect = new RuntimeException("injected")
    LeiosVotingRun
      .ownKeysWith[IO](ours)(key =>
        if made.nonEmpty then throw defect
        else
          key.duplicate.map { copy =>
            made += copy
            copy
          }
      )
      .use(_ => IO.unit)
      .attempt
      .map { ended =>
        assertEquals(ended, Left(defect))
        assertEquals(made.map(_.secret.isForgotten).toVector, Vector(true))
      }
  }

  test("without voting keys the thread says it is disabled and ends, and nothing is voted") {
    for
      run <- created
      control <- TestControl.execute(thread(run, Vector.empty))
      _ <- control.tick *> usual(run) *> advance(control, opens)
      traces <- run.traces.get
      ended <- control.results
      voters <- run.votes.voters(announcing)
    yield
      assertEquals(traces, Vector(LeiosKernelEvent.VotingDisabled))
      assert(ended.exists(_.isSuccess), s"$ended")
      assertEquals(voters, Map.empty)
  }

  test("our votes and a peer's reach the quorum: the certificate verifies against the committee") {
    val peer = right(Vote.sign(keys(3)._1, right(SeatId.fromInt(3)), announcing))
    for
      run <- created
      _ <- Handle
        .allow[LeiosVotesDefect](run.votes.add(peer))
        .rescue(e => IO.raiseError(new AssertionError(e.toString)))
      control <- TestControl.execute(thread(run, ours))
      _ <- control.tick *> advance(control, 100500.millis)
      _ <- usual(run) *> control.tick *> advance(control, opens - 100500.millis)
      traces <- run.traces.get
      cert <- run.votes.certificate(announcing)
    yield
      assertEquals(traces.last, LeiosKernelEvent.Certified(announcing))
      assertEquals(
        cert.map(Certificate.verify(committee.committee, committee.threshold, announcing, _)),
        Some(Right(Weight(Rational(3, 4))))
      )
  }

  /** What [[LeiosVoter.validate]] did, in order. */
  private enum Did derives CanEqual:
    case ReadBody, ReadClosure, ReadTip, Checked, Recorded

  /** [[LeiosVoter.validate]] over fakes on a clock that only they move, each read by `cost` and the
    * check by `checkCost`: the body held or not, the closure held or not, the tip at the announcing
    * block or not, and the check's verdict. What it did, and the outcome.
    */
  private def validating(
      body: Boolean,
      closure: Boolean,
      atTip: Boolean,
      verdict: xyz.kd5ujc.scarab.consensus.leios.EbClosureVerdict[String, Nothing],
      cost: FiniteDuration = 3.millis,
      checkCost: FiniteDuration = 7.millis
  ): IO[(Vector[Did], ValidationOutcome[String])] =
    (Ref.of[IO, FiniteDuration](Duration.Zero), Ref.of[IO, Vector[Did]](Vector.empty)).flatMapN {
      (now, did) =>
        val clock = new cats.effect.Clock[IO]:
          def applicative: cats.Applicative[IO] = cats.Applicative[IO]
          def monotonic: IO[FiniteDuration] = now.get
          def realTime: IO[FiniteDuration] = now.get
        def step[A](what: Did, by: FiniteDuration, a: A): IO[A] =
          did.update(_ :+ what) *> now.update(_ + by).as(a)
        val endorsement = Bytes.wrap(Array[Byte](1))
        val txs =
          Vector(xyz.kd5ujc.scarab.protocol.LeiosTxHash.fromBytes(rbHash(36).bytes) -> endorsement)
        LeiosVoter
          .validate[IO, Unit, String](
            p =>
              IO(assertEquals(p, point)) *> step(
                Did.ReadBody,
                cost,
                Option.when(body)(endorsement)
              ),
            p =>
              IO(assertEquals(p, point)) *> step(
                Did.ReadClosure,
                cost,
                Option.when(closure)(txs)
              ),
            rb =>
              IO(assertEquals(rb, announcing)) *> step(
                Did.ReadTip,
                cost,
                Option.when(atTip)(())
              ),
            (p, refs, closure, _, _) =>
              IO(assertEquals(p, point)) *>
                IO(assertEquals(refs -> closure, endorsement -> txs)) *>
                step(
                  Did.Checked,
                  checkCost,
                  LeiosClosureCheck.Ended(verdict, step(Did.Recorded, cost, ()))
                )
          )(point, announcing, _ => IO.pure(WhetherContinue.ContinueValidating))(using
            cats.Monad[IO],
            clock
          )
          .flatMap(outcome => did.get.map(_ -> outcome))
    }

  test("validate times taking the state and the check, neither the reads before nor the record") {
    import xyz.kd5ujc.scarab.consensus.leios.EbClosureVerdict
    // `lookupEbBody`, `lookupEbClosure`, then `getMonotonicTime` on both sides of the forker and
    // `validateEndorserBlock`, then `recordTxCache` (ouroboros-consensus ee9649b0
    // `Ouroboros/Consensus/Leios/Voting.hs:437-463`): of the 19 ms, the state's 3 and the check's 7
    validating(body = true, closure = true, atTip = true, EbClosureVerdict.Valid(3, 4)).map {
      (did, outcome) =>
        assertEquals(
          did,
          Vector(Did.ReadBody, Did.ReadClosure, Did.ReadTip, Did.Checked, Did.Recorded)
        )
        assertEquals(outcome, ValidationOutcome.Valid(3, 4, 10.millis))
    }
  }

  test("validate: no body or closure is unavailable whatever the tip; no tip, no check") {
    import xyz.kd5ujc.scarab.consensus.leios.EbClosureVerdict
    val valid = EbClosureVerdict.Valid(0, 1)
    (
      validating(body = false, closure = true, atTip = false, valid),
      validating(body = true, closure = false, atTip = false, valid),
      validating(body = true, closure = true, atTip = false, valid)
    ).tupled.map { (noBody, noClosure, moved) =>
      // `lookupEbBody ... ?>= BodyUnavailable` exits before the closure is read, and
      // `lookupEbClosure ... ?>= TxsUnavailable` before the forker is taken (ouroboros-consensus
      // d6856cd1 `Voting.hs:427-431`)
      assertEquals(
        noBody,
        Vector(Did.ReadBody) -> ValidationOutcome.NotValid(LeiosNotVotedReason.BodyUnavailable)
      )
      assertEquals(
        noClosure,
        Vector(Did.ReadBody, Did.ReadClosure) ->
          ValidationOutcome.NotValid(LeiosNotVotedReason.TxsUnavailable)
      )
      // no forker at the announcing block: `NoLongerCurrent`, and nothing checked (`:431`)
      assertEquals(
        moved,
        Vector(Did.ReadBody, Did.ReadClosure, Did.ReadTip) -> ValidationOutcome.NoLongerCurrent
      )
    }
  }

  test("the closure check's verdict as validate's outcome: refused, stopped") {
    import xyz.kd5ujc.scarab.consensus.leios.EbClosureVerdict
    // `Left err -> NotValid (EbInvalid err)`, `Left ValidationStopped -> NoLongerCurrent`
    // (ouroboros-consensus d6856cd1 `Ouroboros/Consensus/Leios/Voting.hs:445-446`)
    (
      validating(body = true, closure = true, atTip = true, EbClosureVerdict.Invalid("refused")),
      validating(body = true, closure = true, atTip = true, EbClosureVerdict.Stopped)
    ).tupled.map { (refused, stopped) =>
      assertEquals(refused._2, ValidationOutcome.NotValid(LeiosNotVotedReason.EbInvalid("refused")))
      assertEquals(stopped._2, ValidationOutcome.NoLongerCurrent)
      assertEquals((refused._1.last, stopped._1.last), (Did.Recorded, Did.Recorded))
    }
  }
