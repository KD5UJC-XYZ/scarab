// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{IO, Ref, Resource}
import cats.effect.std.Queue
import cats.effect.testkit.TestControl
import cats.mtl.Handle
import cats.syntax.all.*
import org.scalacheck.Gen
import org.scalacheck.rng.Seed
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Rational
import xyz.kd5ujc.scarab.consensus.Praos2
import xyz.kd5ujc.scarab.consensus.leios.{
  AddVoteResult,
  EbClosureVerdict,
  LeiosVoteTiming,
  LeiosVotingDefect,
  LeiosVotingEnv,
  SelectionView,
  TipCommittee,
  VotingKey
}
import xyz.kd5ujc.scarab.consensus.state.{ChainDepState, StateGen}
import xyz.kd5ujc.scarab.crypto.bls.{Committee, RbHash, Seat, SeatId, Vote, Weight}
import xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.{key, rbHash, right}
import xyz.kd5ujc.scarab.ledger.state.{SlotNo, WithOrigin}
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.storage.LeiosEbNotification

/** Elections that compete, on the virtual clock: two ranking blocks of slot 100 on competing forks
  * announce two endorser blocks of one election, a block of slot 101 announces one of the next, and
  * the selection's tip moves among them, back to their parent (a rollback), and back again, while
  * the closures arrive, arrive again, and the node restarts, in generated orders and at generated
  * times around the window of slot 100's election (it opens 3 s after the slot began and closes 4 s
  * later). The node votes with the keys of two seats, through its one vote state, as the node wires
  * it ([[LeiosVoter.env]]: each vote with its election slot).
  *
  * The properties, the guarantee of the reference's voter (`runLeiosVoting`, ouroboros-consensus
  * a65b396b `Ouroboros/Consensus/Leios/Voting.hs:200-211`): no seat's vote is relayed twice in an
  * election, so never for competing blocks; and the voter signs and offers at most one vote per
  * seat and election, never leaning on the vote state to refuse a second.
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

  /** A block the selection's tip may be: its slot, its hash, and the endorser block it announces. */
  private enum Tip derives CanEqual:
    case Parent, A, B, C

  private def slotOf(tip: Tip): Long = tip match
    case Tip.Parent      => 99L
    case Tip.A | Tip.B   => 100L
    case Tip.C           => 101L
  private def hashOf(tip: Tip): RbHash = rbHash(40 + tip.ordinal)
  private def ebOf(tip: Tip): Option[EbHash] = tip match
    case Tip.Parent              => None
    case other @ (Tip.A | Tip.B | Tip.C) => Some(EbHash.fromBytes(rbHash(50 + other.ordinal).bytes))
  private def pointOf(tip: Tip): Option[EbPoint] =
    ebOf(tip).map(EbPoint(Word64.fromUnsigned(slotOf(tip)), _))

  /** The election slot of each announcing block's votes. */
  private val electionOf: Map[RbHash, Long] =
    Tip.values.toVector.map(t => hashOf(t) -> slotOf(t)).toMap

  /** The chain-dependent state of a tip: its last slot, and the announcement it retains. */
  private def chainDep(tip: Tip): ChainDepState =
    val fixed = Seed(1677L)
    val praos = StateGen.praosState
      .pureApply(Gen.Parameters.default, fixed)
      .copy(lastSlot = WithOrigin.At(SlotNo.fromUnsigned(slotOf(tip))))
    val announced = StateGen.announcedBy.pureApply(Gen.Parameters.default, fixed)
    ChainDepState.Praos2(
      Praos2.State(
        praos,
        ebOf(tip).map(eb => announced.copy(announcement = announced.announcement.copy(hash = eb)))
      )
    )

  /** What happens at one moment of a scenario. */
  private enum Step derives CanEqual:
    /** The selection's tip becomes this block. */
    case Select(tip: Tip)

    /** The closure of the endorser block this block announces is acquired. */
    case Acquire(tip: Tip)

    /** The node stops and starts again after this long down, its vote state empty, as it is held
      * in memory only; a closure acquired while it is down is lost to it.
      */
    case Restart(down: FiniteDuration)

  /** A scenario: from 99 s, each step after its gap. */
  private final case class Scenario(steps: Vector[(FiniteDuration, Step)])

  private val tips: Gen[Tip] = Gen.oneOf(Tip.values.toSeq)
  private val announcing: Gen[Tip] = Gen.oneOf(Tip.A, Tip.B, Tip.C)

  private val running: Gen[Step] = Gen.frequency(
    6 -> tips.map(Step.Select(_)),
    5 -> announcing.map(Step.Acquire(_))
  )

  private def scenarioOf(step: Gen[Step]): Gen[Scenario] =
    for
      n <- Gen.choose(3, 16)
      steps <- Gen.listOfN(n, Gen.zip(Gen.choose(0, 8).map(q => (q * 250).millis), step))
    yield Scenario(steps.toVector)

  /** The node running throughout. */
  private val scenario: Gen[Scenario] = scenarioOf(running)

  /** The node restarting too, down from 1 s to 12 s, within the window or past it. */
  private val restarting: Gen[Scenario] = scenarioOf(
    Gen.frequency(5 -> running, 1 -> Gen.choose(1, 12).map(s => Step.Restart(s.seconds)))
  )

  /** One-second slots from the system start at the epoch; the window opens 3 s after the onset and
    * closes 4 s later (testnet periods: L_hdr 1 s, L_vote 4 s).
    */
  private val schedule = LeiosVoteSchedule[IO](
    s => IO.pure(Some(s.toLong.seconds)),
    IO.pure(LeiosVoteTiming(3.seconds, 4.seconds))
  )

  private type Event = LeiosKernelEvent[String, Int]

  /** The node as one incarnation runs it: its vote state, what it relays, and its queue. */
  private final case class Incarnation(
      votes: LeiosVotes[IO],
      acquired: Queue[IO, LeiosEbNotification]
  )

  /** What the scenario leaves: every vote relayed, every vote the voter signed and offered. */
  private final case class Observed(relayed: Vector[Vote], offered: Vector[Vote])

  private def env(
      tip: Ref[IO, Tip],
      votes: LeiosVotes[IO]
  ): LeiosVotingEnv[IO, Unit, String, Int] =
    new LeiosVotingEnv[IO, Unit, String, Int]:
      def now: IO[FiniteDuration] = IO.realTime
      def selection: IO[Option[SelectionView[Unit]]] =
        tip.get.map(t => Some(SelectionView(chainDep(t), Some(hashOf(t)), Some(committee), ())))
      def validateClosure(p: EbPoint, ledger: Unit): IO[EbClosureVerdict[String, Int]] =
        IO.pure(EbClosureVerdict.Valid(0, 0))
      def addVote(vote: Vote, election: Word64): IO[AddVoteResult] =
        Handle
          .allow[LeiosVotesDefect](votes.add(vote, Some(election)))
          .rescue(e => IO.raiseError(new AssertionError(e.toString)))

  private def incarnation: IO[Incarnation] =
    (
      LeiosVotes.create[IO](IO.pure(Right(Some(committee))), IO.pure(_ => true)),
      Queue.unbounded[IO, LeiosEbNotification]
    ).mapN(Incarnation.apply)

  /** The voting thread of one incarnation, its votes relayed into `relayed`. */
  private def thread(
      tip: Ref[IO, Tip],
      node: Incarnation,
      traces: Ref[IO, Vector[Event]],
      relayed: Ref[IO, Vector[Vote]]
  ): IO[Unit] =
    node.votes
      .subscribeWith(v => relayed.update(_ :+ v))
      .surround(
        Handle
          .allow[LeiosVotingDefect](
            LeiosVotingRun.run[IO, Unit, String, Int](
              env(tip, node.votes),
              schedule,
              ours,
              Resource.pure(node.acquired),
              e => traces.update(_ :+ e)
            )
          )
          .rescue(e => IO.raiseError(new AssertionError(e.toString)))
      )

  /** The node, one incarnation after another: each votes until `stop` restarts the node, and the
    * next, its vote state empty, starts once `start` says it is up again.
    */
  private def node(
      tip: Ref[IO, Tip],
      current: Ref[IO, Incarnation],
      stop: Queue[IO, Unit],
      start: Queue[IO, Unit],
      traces: Ref[IO, Vector[Event]],
      relayed: Ref[IO, Vector[Vote]]
  ): IO[Unit] =
    (incarnation.flatTap(current.set).flatMap(n => IO.race(thread(tip, n, traces, relayed), stop.take))
      *> start.take).foreverM

  /** `s` played on the virtual clock from 99 s, then on until 130 s, every window long closed. */
  private def played(s: Scenario): IO[Observed] =
    for
      tip <- Ref.of[IO, Tip](Tip.Parent)
      traces <- Ref.of[IO, Vector[Event]](Vector.empty)
      relayed <- Ref.of[IO, Vector[Vote]](Vector.empty)
      current <- incarnation.flatMap(Ref.of[IO, Incarnation](_))
      stop <- Queue.unbounded[IO, Unit]
      start <- Queue.unbounded[IO, Unit]
      control <- TestControl.execute(node(tip, current, stop, start, traces, relayed))
      _ <- control.tick *> control.advanceAndTick(99.seconds)
      _ <- s.steps.traverse_ { (gap, st) =>
        after(control, gap) *> (st match
          case Step.Select(t) => tip.set(t)
          case Step.Acquire(t) =>
            pointOf(t).traverse_(p =>
              current.get.flatMap(_.acquired.offer(LeiosEbNotification.AcquiredEbTxs(p)))
            )
          case Step.Restart(down) =>
            stop.offer(()) *> control.tick *> after(control, down) *> start.offer(())
        ) *> control.tick
      }
      _ <- control.advanceAndTick(130.seconds)
      offered <- traces.get.map(_.collect {
        case LeiosKernelEvent.Voted(v, _)           => v
        case LeiosKernelEvent.SeatNotVoted(_, v, _) => v
      })
      cast <- relayed.get
    yield Observed(cast, offered)

  /** The virtual clock moved on by `gap`, and every fiber run that it wakes. */
  private def after(control: TestControl[Unit], gap: FiniteDuration): IO[Unit] =
    if gap > Duration.Zero then control.advanceAndTick(gap) else control.tick

  /** The votes of one seat in one election, for each seat and election with more than one. */
  private def repeated(votes: Vector[Vote]): Map[(Int, Long), Vector[RbHash]] =
    votes
      .groupBy(v => (v.voter.index, electionOf(v.announcingRbHash)))
      .view
      .mapValues(_.map(_.announcingRbHash))
      .filter(_._2.sizeIs > 1)
      .toMap

  /** Each of `n` scenarios, generated from its own seed, played; the first that breaks `holds`
    * fails the test with its seed and steps.
    */
  private def forScenarios(n: Int, gen: Gen[Scenario] = scenario)(
      holds: Observed => Option[String]
  ): IO[Unit] =
    (1 to n).toVector.traverse_ { i =>
      val s = gen.pureApply(Gen.Parameters.default, Seed(1677L * 1000 + i))
      played(s).map(holds).flatMap {
        case None => IO.unit
        case Some(broken) =>
          IO.raiseError(new AssertionError(s"scenario $i: $broken\n  ${s.steps.mkString("\n  ")}"))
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

  test("two competing blocks of one election, the tip switching between them: one vote per seat") {
    // the closure of A, then of B once the window opened, the tip on B by then
    val s = Scenario(
      Vector(
        0.millis -> Step.Select(Tip.A),
        0.millis -> Step.Acquire(Tip.A),
        4.seconds -> Step.Select(Tip.B),
        500.millis -> Step.Acquire(Tip.B)
      )
    )
    played(s).map { o =>
      // the votes for A, one per seat, relayed: the scenario is not vacuous
      assertEquals(o.relayed.map(v => (v.voter.index, v.announcingRbHash)), Vector(0, 1).map(_ -> hashOf(Tip.A)))
      assertEquals(repeated(o.relayed), Map.empty, "relayed")
      assertEquals(repeated(o.offered), Map.empty, "offered")
    }
  }

  test("voted for A, restarted within the window, B acquired with the tip on it: no second vote") {
    val s = Scenario(
      Vector(
        0.millis -> Step.Select(Tip.A),
        0.millis -> Step.Acquire(Tip.A),
        4500.millis -> Step.Restart(1.second),
        0.millis -> Step.Select(Tip.B),
        0.millis -> Step.Acquire(Tip.B)
      )
    )
    played(s).map { o =>
      assert(o.relayed.exists(_.announcingRbHash == hashOf(Tip.A)), "A voted before the restart")
      assertEquals(repeated(o.relayed), Map.empty, "relayed")
    }
  }

  test("a restart within the window: no seat's vote is relayed twice in an election") {
    forScenarios(300, restarting)(o =>
      Option.when(repeated(o.relayed).nonEmpty)(s"relayed twice: ${repeated(o.relayed)}")
    )
  }
