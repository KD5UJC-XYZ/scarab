// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{IO, Ref, Resource}
import cats.effect.std.Queue
import cats.effect.testkit.TestControl
import cats.mtl.Handle
import cats.syntax.all.*
import fs2.Stream
import fs2.concurrent.{Signal, SignallingRef}
import org.scalacheck.Gen
import org.scalacheck.rng.Seed
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.consensus.leios.{
  AcceptedAnnouncement,
  AcceptedVote,
  AddVoteResult,
  ElId,
  LeiosAnnounceState,
  LeiosNotVotedReason,
  LeiosPeriods,
  LeiosVotingDefect,
  TipCommittee,
  ValidationOutcome,
  VoterElection,
  VotingKey,
  WhetherContinue
}
import xyz.kd5ujc.scarab.crypto.bls.{Committee, RbHash, Seat, Vote, Weight}
import xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.{key, rbHash, right}
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint}
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word32, Word64}
import xyz.kd5ujc.scarab.storage.LeiosEbNotification

/** Elections that compete, on the virtual clock: two ranking blocks of slot 100 on competing forks
  * announce two endorser blocks of one election (by two pools, or by one that equivocates), a block
  * of slot 101 announces one of the next, and the selection's tip moves among them, back to their
  * parent (a rollback), and back again, while their announcements are accepted (over ChainSync as
  * the tip moves to a block, or over LeiosNotify before), their closures arrive and arrive again,
  * and the node restarts, in generated orders and at generated times around the window of slot
  * 100's election: it opens 3 s after the slot began and closes 4 s later (the testnet's periods,
  * L_hdr 1 s, L_vote 4 s). The node votes with the keys of two seats, its own votes added to its
  * vote state as a peer's are ([[LeiosVoter.env]]).
  *
  * The properties are the guarantee of the reference's voter (`runLeiosVoting`, ouroboros-consensus
  * a65b396b `Ouroboros/Consensus/Leios/Voting.hs:200-211`): the node votes at most once in an
  * election, so never for competing blocks, which the voter itself keeps, signing and offering at
  * most one vote per seat and election; across a restart too, as an announcement accepted again
  * after it is older than L_hdr (`:381-385`); and the current round's slot never decreases.
  */
class LeiosVotingElectionSuite extends xyz.kd5ujc.scarab.network.FailsOnUncaught:
  private lazy val keys = Vector.tabulate(4)(i => key(800 + i))

  /** Four equal seats, a quorum of three of them. */
  private lazy val committee = TipCommittee(
    right(Committee.honoured(keys.map(k => Seat(Weight(Rational(1, 4)), Some(k._2))))),
    Weight(Rational(3, 4))
  )

  /** Our keys: the first two seats'. */
  private lazy val ours = keys.take(2).map(k => right(VotingKey.of(k._1)))

  private val periods = LeiosPeriods(Word32.wrap(1000L), Word32.wrap(4000L), Word32.wrap(7000L))

  /** A block the selection's tip may be: their parent, which announces nothing, the two competing
    * blocks of slot 100, and a block of slot 101.
    */
  private enum Tip derives CanEqual:
    case Parent, A, B, C

  private def slotOf(tip: Tip): Long = tip match
    case Tip.Parent    => 99L
    case Tip.A | Tip.B => 100L
    case Tip.C         => 101L
  private def hashOf(tip: Tip): RbHash = rbHash(40 + tip.ordinal)
  private def pointOf(tip: Tip): Option[EbPoint] = tip match
    case Tip.Parent => None
    case other @ (Tip.A | Tip.B | Tip.C) =>
      Some(
        EbPoint(
          Word64.fromUnsigned(slotOf(other)),
          EbHash.fromBytes(rbHash(50 + other.ordinal).bytes)
        )
      )

  /** What the tip announces: the endorser block, and the tip's hash. */
  private def announcementOf(tip: Tip): Option[(EbPoint, RbHash)] =
    pointOf(tip).map(_ -> hashOf(tip))

  /** The election slot of each announcing block's votes. */
  private val electionOf: Map[RbHash, Long] =
    Tip.values.toVector.map(t => hashOf(t) -> slotOf(t)).toMap

  private def picos(at: FiniteDuration): BigInt = BigInt(at.toNanos) * 1000

  /** What happens at one moment of a scenario. */
  private enum Step derives CanEqual:
    /** The selection's tip becomes this block, whose announcement ChainSync accepted. */
    case Select(tip: Tip)

    /** A LeiosNotify peer's announcement of this block is accepted. */
    case Announce(tip: Tip)

    /** The closure of the endorser block this block announces is acquired. */
    case Acquire(tip: Tip)

    /** The node stops and starts again after this long down, its vote state and its accepted
      * announcements empty, as they are held in memory only; the selection is kept, and a closure
      * acquired while it is down is lost to it.
      */
    case Restart(down: FiniteDuration)

  /** A scenario: from 99 s, each step after its gap, a step on a block before its slot began doing
    * nothing; `equivocates` whether one pool announces both A and B, else two pools do.
    */
  private final case class Scenario(steps: Vector[(FiniteDuration, Step)], equivocates: Boolean)

  private def poolOf(tip: Tip, equivocates: Boolean): Int = tip match
    case Tip.B if !equivocates => 2
    case Tip.C                 => 3
    case _                     => 1

  private val announcing: Gen[Tip] = Gen.oneOf(Tip.A, Tip.B, Tip.C)

  private val running: Gen[Step] = Gen.frequency(
    6 -> Gen.frequency(1 -> Tip.Parent, 3 -> Tip.A, 3 -> Tip.B, 1 -> Tip.C).map(Step.Select(_)),
    2 -> announcing.map(Step.Announce(_)),
    5 -> announcing.map(Step.Acquire(_))
  )

  /** From 99 s: up to a second to the first step, then up to a second between steps, so that most
    * announcements are accepted within L_hdr of their slot's onset and the window of slot 100's
    * election, from 103 s to 107 s, is reached.
    */
  private def scenarioOf(step: Gen[Step]): Gen[Scenario] =
    for
      // most often both competing blocks announced early, and their closures arriving, in any order
      prelude <- Gen.frequency(
        1 -> Gen.const(Vector.empty[Step]),
        4 -> Gen
          .pick(4, Vector(Tip.A, Tip.B).flatMap(t => Vector(Step.Announce(t), Step.Acquire(t))))
          .flatMap(picked => Gen.pick(picked.size, picked).map(_.toVector))
      )
      n <- Gen.choose(4, 24)
      first <- Gen.choose(4, 8).map(q => (q * 250).millis)
      steps <- Gen.listOfN(
        prelude.size + n,
        Gen.choose(0, 4).map(q => (q * 250).millis)
      )
      rest <- Gen.listOfN(n, step)
      equivocates <- Gen.frequency(4 -> false, 1 -> true)
    yield Scenario(
      steps.toVector.zip(prelude ++ rest) match
        case (_, st) +: more => (first, st) +: more
        case empty           => empty
      ,
      equivocates
    )

  /** The node running throughout. */
  private val scenario: Gen[Scenario] = scenarioOf(running)

  /** The node restarting too, down from 250 ms to 12 s, within the window or past it. */
  private val restarting: Gen[Scenario] = scenarioOf(
    Gen.frequency(
      4 -> running,
      1 -> Gen.choose(1, 48).map(q => Step.Restart((q * 250).millis))
    )
  )

  private type Event = LeiosKernelEvent[String]

  /** One incarnation of the node: its vote state, its accepted announcements, and the closures it
    * acquires.
    */
  private final case class Incarnation(
      index: Int,
      votes: LeiosVotes[IO],
      accepted: SignallingRef[IO, LeiosAnnounceState],
      acquired: Queue[IO, LeiosEbNotification]
  )

  /** What a scenario leaves: every vote relayed, every vote the voter signed and offered to its
    * vote state, each closure check with its incarnation, and every trace.
    */
  private final case class Observed(
      relayed: Vector[Vote],
      offered: Vector[Vote],
      validated: Vector[(Int, EbPoint)],
      traces: Vector[Event]
  ):
    def notVoted: Vector[(EbPoint, LeiosNotVotedReason[String])] =
      traces.collect { case LeiosKernelEvent.NotVoted(p, r) => p -> r }

  /** What every incarnation shares: the selection's tip, and what is observed. */
  private final case class World(
      tip: SignallingRef[IO, Option[(EbPoint, RbHash)]],
      relayed: Ref[IO, Vector[Vote]],
      offered: Ref[IO, Vector[Vote]],
      validated: Ref[IO, Vector[(Int, EbPoint)]],
      traces: Ref[IO, Vector[Event]]
  )

  private def env(w: World, n: Incarnation): LeiosVoterEnv[IO, String] =
    new LeiosVoterEnv[IO, String]:
      def now: IO[BigInt] = IO.realTime.map(picos)
      def election(s: Word64): IO[Option[VoterElection]] =
        IO.pure(Some(VoterElection(committee, periods, picos(s.toBigInt.toLong.seconds))))
      def tipAnnouncement: IO[Option[(EbPoint, RbHash)]] = w.tip.get
      def tipChanges: Stream[IO, Unit] = w.tip.discrete.void
      def announcements: Signal[IO, LeiosAnnounceState] = n.accepted
      // the check of one transaction, on the announcing block while the tip is it
      def validate(
          p: EbPoint,
          rb: RbHash,
          whetherContinue: IO[WhetherContinue]
      ): IO[ValidationOutcome[String]] =
        w.tip.get.flatMap {
          case Some(t) if t == (p -> rb) =>
            w.validated.update(_ :+ (n.index -> p)) *> whetherContinue.map {
              case WhetherContinue.StopValidating     => ValidationOutcome.NoLongerCurrent
              case WhetherContinue.ContinueValidating => ValidationOutcome.Valid(0, 1)
            }
          case _ => IO.pure(ValidationOutcome.NoLongerCurrent)
        }
      def addVote(vote: AcceptedVote[TipCommittee]): IO[AddVoteResult] =
        w.offered.update(_ :+ vote.vote) *> IO.realTimeInstant.flatMap(now =>
          Handle
            .allow[LeiosVotesDefect](
              n.votes.accepted(
                vote,
                LeiosVotes.Verified.unread(vote.vote),
                LeiosNotifyHandling.picos(now),
                n.accepted.get.map(_.isAccepted(vote.vote.announcingRbHash))
              )
            )
            .rescue(e => IO.raiseError(new AssertionError(e.toString)))
        )

  private def incarnation(index: Int): IO[Incarnation] =
    (
      LeiosVotes.create[IO](IO.pure(Right(Some(committee))), IO.pure(_ => true)),
      SignallingRef[IO, LeiosAnnounceState](LeiosAnnounceState.empty),
      Queue.unbounded[IO, LeiosEbNotification]
    ).mapN(Incarnation(index, _, _, _))

  /** The voting thread of one incarnation, its votes relayed into the world's. */
  private def thread(w: World, n: Incarnation): IO[Unit] =
    n.votes
      .subscribeWith(v => w.relayed.update(_ :+ v))
      .surround(
        Handle
          .allow[LeiosVotingDefect](
            LeiosVotingRun.run[IO, String](
              env(w, n),
              ours,
              Resource.pure(n.acquired),
              e => w.traces.update(_ :+ e)
            )
          )
          .rescue(e => IO.raiseError(new AssertionError(e.toString)))
      )

  /** The node, one incarnation after another: each votes until `stop` restarts the node, and the
    * next starts once `start` says it is up again.
    */
  private def node(
      w: World,
      current: Ref[IO, Incarnation],
      stop: Queue[IO, Unit],
      start: Queue[IO, Unit]
  ): IO[Unit] =
    current.get
      .flatMap(n => IO.race(thread(w, n), stop.take) *> start.take *> incarnation(n.index + 1))
      .flatMap(current.set)
      .foreverM

  /** The virtual clock moved on by `gap`, each timer due meanwhile woken at its own time. */
  private def after(control: TestControl[Unit], gap: FiniteDuration): IO[Unit] =
    control.tick *> control.nextInterval.flatMap { next =>
      if gap <= Duration.Zero then IO.unit
      else if next > Duration.Zero && next <= gap then
        control.advanceAndTick(next) *> after(control, gap - next)
      else control.advanceAndTick(gap)
    }

  /** `s` played on the virtual clock from 99 s, then on until 130 s, every window long closed. */
  private def played(s: Scenario): IO[Observed] =
    for
      w <- (
        SignallingRef[IO, Option[(EbPoint, RbHash)]](None),
        Ref.of[IO, Vector[Vote]](Vector.empty),
        Ref.of[IO, Vector[Vote]](Vector.empty),
        Ref.of[IO, Vector[(Int, EbPoint)]](Vector.empty),
        Ref.of[IO, Vector[Event]](Vector.empty)
      ).mapN(World.apply)
      current <- incarnation(0).flatMap(Ref.of[IO, Incarnation](_))
      stop <- Queue.unbounded[IO, Unit]
      start <- Queue.unbounded[IO, Unit]
      control <- TestControl.execute(node(w, current, stop, start))
      _ <- after(control, 99.seconds)
      // an announcement accepted now, by the incarnation running
      accept = (t: Tip, now: FiniteDuration) =>
        current.get.flatMap(n =>
          n.accepted.update(
            _.accept(
              AcceptedAnnouncement(
                ElId(
                  Word64.fromUnsigned(slotOf(t)),
                  Bytes(Vector.fill(28)(poolOf(t, s.equivocates).toByte))
                ),
                hashOf(t),
                picos(now)
              )
            )
          )
        )
      _ <- s.steps.foldLeftM(99.seconds) { case (now, (gap, st)) =>
        val at = now + gap
        // no block exists before its slot began: a step on one does nothing then
        val exists = (t: Tip) => at >= slotOf(t).seconds
        after(control, gap) *> (st match
          case Step.Select(t) if !exists(t)   => IO.unit
          case Step.Announce(t) if !exists(t) => IO.unit
          case Step.Acquire(t) if !exists(t)  => IO.unit
          case Step.Select(t) =>
            (if t == Tip.Parent then IO.unit else accept(t, at)) *> w.tip.set(announcementOf(t))
          case Step.Announce(t) => accept(t, at)
          case Step.Acquire(t) =>
            pointOf(t).traverse_(p =>
              current.get.flatMap(_.acquired.offer(LeiosEbNotification.AcquiredEbTxs(p)))
            )
          case Step.Restart(_) => stop.offer(())) *> control.tick *> (st match
          case Step.Restart(down) => after(control, down) *> start.offer(()) *> control.tick
          case _                  => IO.unit
        ).as(st match
          case Step.Restart(down) => at + down
          case _                  => at)
      }
      _ <- after(control, 130.seconds)
      relayed <- w.relayed.get
      offered <- w.offered.get
      validated <- w.validated.get
      traces <- w.traces.get
    yield Observed(relayed, offered, validated, traces)

  /** The votes of one seat in one election, for each seat and election with more than one. */
  private def repeated(votes: Vector[Vote]): Map[(Int, Long), Vector[RbHash]] =
    votes
      .groupBy(v => (v.voter.index, electionOf(v.announcingRbHash)))
      .view
      .mapValues(_.map(_.announcingRbHash))
      .filter(_._2.sizeIs > 1)
      .toMap

  /** Each of `n` scenarios of `gen`, generated from its own seed, played; the first that breaks
    * `holds` fails the test with its seed and steps.
    */
  private def forScenarios(n: Int, gen: Gen[Scenario] = scenario)(
      holds: Observed => Option[String]
  ): IO[Unit] =
    (1 to n).toVector.traverse_ { i =>
      val s = gen.pureApply(Gen.Parameters.default, Seed(1677L * 1000 + i))
      played(s).map(holds).flatMap {
        case None => IO.unit
        case Some(broken) =>
          IO.raiseError(
            new AssertionError(
              s"scenario $i (equivocates ${s.equivocates}): $broken\n  ${s.steps.mkString("\n  ")}"
            )
          )
      }
    }

  test("no seat's vote is relayed twice in an election, so never for competing blocks") {
    forScenarios(300)(o =>
      Option.when(repeated(o.relayed).nonEmpty)(s"relayed twice: ${repeated(o.relayed)}")
    )
  }

  test("the voter signs and offers at most one vote per seat and election") {
    forScenarios(300)(o =>
      Option.when(repeated(o.offered).nonEmpty)(s"offered twice: ${repeated(o.offered)}")
    )
  }

  test("restarts within the window or past it: no seat's vote is relayed twice in an election") {
    forScenarios(300, restarting)(o =>
      Option.when(repeated(o.relayed).nonEmpty)(s"relayed twice: ${repeated(o.relayed)}")
    )
  }

  test("the current round's slot never decreases: the blocks checked, in order, within a run") {
    forScenarios(300, restarting) { o =>
      val decreasing = o.validated.groupBy(_._1).values.toVector.flatMap { checks =>
        checks.map(_._2.slot.toBigInt).sliding(2).collect {
          case Seq(a, b) if b < a => (a, b)
        }
      }
      Option.when(decreasing.nonEmpty)(s"checked a lower slot after a higher: $decreasing")
    }
  }

  test(
    "every vote relayed is for a block the tip announced, in an election the node was seated in"
  ) {
    forScenarios(300, restarting) { o =>
      val stray = o.relayed.filterNot(v => electionOf.contains(v.announcingRbHash))
      Option.when(stray.nonEmpty)(s"relayed for unknown blocks: $stray")
    }
  }

  test("the scenarios are not vacuous: votes relayed, and competing blocks superseded or refused") {
    val superseded100 = (o: Observed) =>
      o.notVoted.exists {
        case (p, LeiosNotVotedReason.Superseded(_)) => p.slot.toBigInt == 100
        case _                                      => false
      }
    // the restarting scenarios lose a vote to a restart now and then: lower floors there
    List((scenario, "running", 100, 50), (restarting, "restarting", 40, 20))
      .traverse { (gen, name, votedAtLeast, blockedAtLeast) =>
        (1 to 300).toVector
          .traverse(i => played(gen.pureApply(Gen.Parameters.default, Seed(1677L * 1000 + i))))
          .map { os =>
            val voted = os.count(_.relayed.exists(v => electionOf(v.announcingRbHash) == 100L))
            val blocked = os.count(superseded100)
            val reasons = os.flatMap(_.notVoted.map(_._2.ordinal)).toSet.size
            (name, voted, blocked, reasons, votedAtLeast, blockedAtLeast)
          }
      }
      .map(_.foreach { (name, voted, blocked, reasons, votedAtLeast, blockedAtLeast) =>
        // a vote in slot 100's election in many scenarios, a competing block of it superseded
        // after a vote in some, and most of the reasons met
        assert(voted >= votedAtLeast, s"$name: votes in slot 100's election in only $voted of 300")
        assert(blocked >= blockedAtLeast, s"$name: a competing block superseded in only $blocked")
        assert(reasons >= 5, s"$name: only $reasons distinct reasons")
      })
  }

  test("two competing blocks of one election, the tip switching between them: one vote per seat") {
    // the closure of A, then of B once the window opened, the tip on B by then
    val s = Scenario(
      Vector(
        1.second -> Step.Select(Tip.A),
        0.millis -> Step.Acquire(Tip.A),
        4.seconds -> Step.Select(Tip.B),
        500.millis -> Step.Acquire(Tip.B)
      ),
      equivocates = false
    )
    played(s).map { o =>
      // the votes for A, one per seat, relayed: the scenario is not vacuous
      assertEquals(
        o.relayed.map(v => (v.voter.index, v.announcingRbHash)),
        Vector(0, 1).map(_ -> hashOf(Tip.A))
      )
      assertEquals(repeated(o.relayed), Map.empty, "relayed")
      assertEquals(repeated(o.offered), Map.empty, "offered")
      // B's round ends with the reason the reference gives: the node had voted in its election
      assertEquals(
        o.notVoted,
        Vector(pointOf(Tip.B).get -> LeiosNotVotedReason.Superseded(Word64.fromUnsigned(101L)))
      )
    }
  }

  test("voted for A, restarted within the window, B acquired with the tip on it: no second vote") {
    val s = Scenario(
      Vector(
        1.second -> Step.Select(Tip.A),
        0.millis -> Step.Acquire(Tip.A),
        4500.millis -> Step.Restart(1.second),
        0.millis -> Step.Select(Tip.B),
        0.millis -> Step.Acquire(Tip.B)
      ),
      equivocates = false
    )
    played(s).map { o =>
      assert(o.relayed.exists(_.announcingRbHash == hashOf(Tip.A)), "A voted before the restart")
      assertEquals(repeated(o.relayed), Map.empty, "relayed")
      // B's announcement accepted again after the restart, 5.5 s into its slot, past L_hdr
      assertEquals(
        o.notVoted,
        Vector(pointOf(Tip.B).get -> LeiosNotVotedReason.AnnouncedLate(5500.millis))
      )
    }
  }
