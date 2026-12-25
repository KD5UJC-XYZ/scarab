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
import org.scalacheck.Gen
import org.scalacheck.rng.Seed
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
  VoteTally,
  VoterElection,
  VotingKey,
  WhetherContinue
}
import xyz.kd5ujc.scarab.crypto.bls.{Committee, RbHash, Seat, Vote, Weight}
import xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.{key, rbHash, right}
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint, LeiosTxHash}
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word32, Word64}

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

  /** The one transaction each endorser block holds here. */
  private val tx = LeiosTxHash.fromBytes(rbHash(60).bytes)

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

  private def tipOf(rb: RbHash): Tip = Tip.values.find(hashOf(_) == rb).getOrElse(Tip.Parent)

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
  private def scenarioOf(step: Gen[Step], offset: FiniteDuration = Duration.Zero): Gen[Scenario] =
    for
      // most often both competing blocks announced early, and their closures arriving, in any order
      prelude <- Gen.frequency(
        1 -> Gen.const(Vector.empty[Step]),
        4 -> Gen
          .pick(4, Vector(Tip.A, Tip.B).flatMap(t => Vector(Step.Announce(t), Step.Acquire(t))))
          .flatMap(picked => Gen.pick(picked.size, picked).map(_.toVector))
      )
      n <- Gen.choose(4, 24)
      first <- Gen.choose(4, 8).map(q => (q * 250).millis + offset)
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

  /** The restarting scenarios with every step 125 ms off the second, so that no step meets a
    * window's opening or end, at whole seconds, at the same instant: what happens at one instant is
    * then one step or the timers, and the reference's order decides it.
    */
  private val offTheSecond: Gen[Scenario] = scenarioOf(
    Gen.frequency(
      4 -> running,
      1 -> Gen.choose(1, 48).map(q => Step.Restart((q * 250).millis))
    ),
    offset = 125.millis
  )

  /** What became of one vote round: a vote, or the reason none was cast. */
  private enum Outcome derives CanEqual:
    case Voted
    case NotVoted(reason: LeiosNotVotedReason[String])

  /** The reference's keeper and voter (`runLeiosVoting`, ouroboros-consensus a65b396b
    * `Ouroboros/Consensus/Leios/Voting.hs:223-512`) written out over a scenario's timeline, in this
    * test's world: every election seated with both keys, every closure valid, checked at once. At
    * each instant the keeper does what is ready in its transaction's order (`roundConcluded`,
    * `windowEnded`, an acquisition, `currentRoundChanged`, `:259-264`) before the voter takes its
    * next step (`voteIn`, `:372-406`), until neither has anything to do. The votes are cast as
    * rc-2026w50 casts them (ouroboros-consensus e77b540d `attemptToVote`, `castVote`,
    * `Voting.hs:389-406, 471-482`).
    */
  private object Reference:
    /** Where the voter is in its current round: waiting for one, for the announcement to be
      * accepted (`:373-380`), or for the window to open once its block is validated (`:396-400`).
      */
    enum Phase derives CanEqual:
      case Idle
      case Accepting(t: Tip)
      case Opening(t: Tip)

    /** One incarnation: the announcements accepted and when, the vote state's votes by seat and
      * election slot (`slotVotes`, ouroboros-consensus a65b396b `VoteState.hs:129-137`), the rounds
      * and whether each is concluded (`VoteRound`, `:617-623`), the acquisitions not taken yet, the
      * floor, the current round and whether the voter voted in it (`CurrentRound`, `:627-634`), and
      * the voter's phase.
      */
    final case class Node(
        inc: Int,
        accepted: Map[Tip, FiniteDuration],
        votes: Map[(Int, Long), Tip],
        rounds: Map[Tip, Boolean],
        pending: Vector[Tip],
        floor: Long,
        current: Option[(Tip, Option[Boolean])],
        phase: Phase
    )

    final case class World(
        now: FiniteDuration,
        tip: Tip,
        node: Option[Node],
        outcomes: Vector[(Int, Tip, Outcome)]
    )

    private def onset(t: Tip): FiniteDuration = slotOf(t).seconds
    private def opens(t: Tip): FiniteDuration = onset(t) + 3.seconds
    private def ends(t: Tip): FiniteDuration = onset(t) + 7.seconds
    private def until(t: Tip): FiniteDuration = onset(t) + 14.seconds
    private val lHdr = 1.second

    private def announces(w: World): Option[Tip] = Option.when(w.tip != Tip.Parent)(w.tip)

    private def equivocated(n: Node, t: Tip, equivocates: Boolean): Boolean =
      equivocates && n.accepted.contains(t) && n.accepted.keySet.exists(o =>
        o != t && slotOf(o) == slotOf(t) && poolOf(o, true) == poolOf(t, true)
      )

    /** `endedReason` (ouroboros-consensus a65b396b `Voting.hs:308-315`). */
    private def endedReason(w: World, n: Node, t: Tip): LeiosNotVotedReason[String] =
      if slotOf(t) < n.floor then LeiosNotVotedReason.Superseded(Word64.fromUnsigned(n.floor))
      else if !announces(w).contains(t) then LeiosNotVotedReason.TipDoesNotAnnounce
      else if n.accepted.contains(t) then LeiosNotVotedReason.TooLate
      else LeiosNotVotedReason.NotAccepted

    /** The keeper's next step, if one is ready (`go`, ouroboros-consensus a65b396b
      * `Voting.hs:257-287`).
      */
    private def keeper(w: World, n: Node): Option[World] =
      def withNode(m: Node, out: Vector[(Int, Tip, Outcome)] = w.outcomes) =
        w.copy(node = Some(m), outcomes = out)
      n.current match
        // `roundConcluded` (`:266-270, 290-295`)
        case Some((t, Some(voted))) =>
          Some(
            withNode(
              n.copy(
                rounds = n.rounds.updatedWith(t)(_.map(_ => true)),
                floor = if voted then n.floor.max(slotOf(t) + 1) else n.floor,
                current = None
              )
            )
          )
        case _ =>
          // `windowEnded` (`:271-273, 299-306`)
          n.rounds.find((t, _) => ends(t) <= w.now) match
            case Some((t, concluded)) =>
              val out =
                if concluded then w.outcomes
                else w.outcomes :+ ((n.inc, t, Outcome.NotVoted(endedReason(w, n, t))))
              Some(withNode(n.copy(rounds = n.rounds - t), out))
            case None =>
              n.pending match
                // `EbTxsAcquired` (`:274-285`): every election seated here
                case t +: rest =>
                  Some(
                    withNode(
                      if n.rounds.contains(t) then n.copy(pending = rest)
                      else n.copy(pending = rest, rounds = n.rounds.updated(t, false))
                    )
                  )
                case _ =>
                  // `currentRoundChanged` (`:318-330`)
                  val wanted = announces(w).filter(t =>
                    n.rounds.get(t).contains(false) && slotOf(t) >= n.floor
                  )
                  Option.when(wanted != n.current.map(_._1))(
                    withNode(
                      n.copy(
                        current = wanted.map(_ -> None),
                        floor = wanted.fold(n.floor)(t => n.floor.max(slotOf(t)))
                      )
                    )
                  )

    /** The voter's next step, if it can take one (`voteInCurrentRounds`, ouroboros-consensus
      * a65b396b `Voting.hs:346-512`).
      */
    private def voter(w: World, n: Node, equivocates: Boolean): Option[World] =
      def concluded(t: Tip, voted: Boolean, outcome: Outcome, m: Node = n) =
        w.copy(
          node = Some(m.copy(current = Some(t -> Some(voted)), phase = Phase.Idle)),
          outcomes = w.outcomes :+ ((n.inc, t, outcome))
        )
      def notVoted(t: Tip, reason: LeiosNotVotedReason[String]) =
        concluded(t, false, Outcome.NotVoted(reason))
      val isCurrent = (t: Tip) => n.current.map(_._1).contains(t)
      n.phase match
        case Phase.Idle =>
          n.current.collect { case (t, None) =>
            w.copy(node = Some(n.copy(phase = Phase.Accepting(t))))
          }
        case Phase.Accepting(t) if !isCurrent(t) =>
          Some(w.copy(node = Some(n.copy(phase = Phase.Idle))))
        case Phase.Accepting(t) =>
          n.accepted.get(t).map { at =>
            val age = at - onset(t)
            if age > lHdr then notVoted(t, LeiosNotVotedReason.AnnouncedLate(age))
            else if equivocated(n, t, equivocates) then notVoted(t, LeiosNotVotedReason.Equivocated)
            else w.copy(node = Some(n.copy(phase = Phase.Opening(t))))
          }
        case Phase.Opening(t) if !isCurrent(t) =>
          Some(w.copy(node = Some(n.copy(phase = Phase.Idle))))
        case Phase.Opening(t) if w.now < opens(t) => None
        // once the window opens (ouroboros-consensus e77b540d `Voting.hs:471-482`): no look at the
        // tip, which only the round's being current stands for; the votes decided on conclude the
        // round whatever the vote state answers, and each vote not added is a `VoteNotAdded`
        // (`castVote`, `:397-406`)
        case Phase.Opening(t) =>
          if equivocated(n, t, equivocates) then Some(notVoted(t, LeiosNotVotedReason.Equivocated))
          else
            // `addVote` of each seat's vote (ouroboros-consensus a65b396b `VoteState.hs:246-259`)
            val (votes, results) = Vector(0, 1).foldLeft((n.votes, Vector.empty[AddVoteResult])) {
              case ((vs, rs), seat) =>
                if w.now > until(t) then (vs, rs :+ AddVoteResult.ArrivedTooLate)
                else if !n.accepted.contains(t) then (vs, rs :+ AddVoteResult.NotAnnounced)
                else if vs.contains(seat -> slotOf(t)) then (vs, rs :+ AddVoteResult.AlreadyKnown)
                else
                  (
                    vs.updated(seat -> slotOf(t), t),
                    rs :+ AddVoteResult.Added(
                      VoteTally(Weight.zero, Weight.zero, Weight.zero),
                      None
                    )
                  )
            }
            val notAdded = results.collect {
              case r @ (AddVoteResult.NoCommittee | AddVoteResult.Invalid(_) |
                  AddVoteResult.AlreadyKnown | AddVoteResult.NotVotable |
                  AddVoteResult.ArrivedTooLate | AddVoteResult.NotAnnounced) =>
                (n.inc, t, Outcome.NotVoted(LeiosNotVotedReason.VoteNotAdded(r)))
            }
            val voted = concluded(t, true, Outcome.Voted, n.copy(votes = votes))
            Some(voted.copy(outcomes = voted.outcomes ++ notAdded))

    /** Every step, the keeper's first, until neither has one. */
    private def settled(w: World, equivocates: Boolean): World =
      Iterator
        .iterate(Option(w))(
          _.flatMap(v => v.node.flatMap(n => keeper(v, n).orElse(voter(v, n, equivocates))))
        )
        .takeWhile(_.isDefined)
        .flatten
        .toVector
        .last

    /** The timers due after `from` up to `to` (the windows' openings and ends), each in turn. */
    private def until(w: World, to: FiniteDuration, equivocates: Boolean): World =
      val due = Tip.values.toVector
        .filter(_ != Tip.Parent)
        .flatMap(t => Vector(opens(t), ends(t)))
        .distinct
        .filter(at => at > w.now && at <= to)
        .sorted
      settled(
        due.foldLeft(w)((v, at) => settled(v.copy(now = at), equivocates)).copy(now = to),
        equivocates
      )

    /** The outcomes of every round of `s`, as the reference decides them. */
    def outcomes(s: Scenario): Vector[(Int, Tip, Outcome)] =
      val start = World(99.seconds, Tip.Parent, Some(fresh(0)), Vector.empty)
      val end = s.steps.foldLeft(start) { case (w0, (gap, st)) =>
        val w = until(w0, w0.now + gap, s.equivocates)
        val exists = (t: Tip) => w.now >= slotOf(t).seconds
        val accept = (v: World, t: Tip) =>
          v.copy(node =
            v.node.map(n => n.copy(accepted = n.accepted.updatedWith(t)(_.orElse(Some(v.now)))))
          )
        val next = st match
          case Step.Select(t) if !exists(t)   => w
          case Step.Announce(t) if !exists(t) => w
          case Step.Acquire(t) if !exists(t)  => w
          case Step.Select(t) =>
            (if t == Tip.Parent then w else accept(w, t)).copy(tip = t)
          case Step.Announce(t) => accept(w, t)
          case Step.Acquire(t) =>
            w.copy(node = w.node.map(n => n.copy(pending = n.pending :+ t)))
          case Step.Restart(down) =>
            val inc = w.node.fold(0)(_.inc + 1)
            w.copy(node = None).copy(now = w.now + down, node = Some(fresh(inc)))
        settled(next, s.equivocates)
      }
      until(end, end.now + 30.seconds, s.equivocates).outcomes

    private def fresh(inc: Int): Node =
      Node(inc, Map.empty, Map.empty, Map.empty, Vector.empty, 0L, None, Phase.Idle)

  private type Event = LeiosKernelEvent[String]

  /** One incarnation of the node: what it relays, its vote state, its accepted announcements, and
    * the closures it acquires.
    */
  private final case class Incarnation(
      index: Int,
      relayed: LeiosRelayed.Cell[IO],
      votes: LeiosVotes[IO],
      accepted: SignallingRef[IO, LeiosAnnounceState],
      acquired: Queue[IO, LeiosAcquisition]
  )

  /** What a scenario leaves: every vote relayed, every vote the voter signed and offered to its
    * vote state, each closure check with its incarnation, and every trace.
    */
  private final case class Observed(
      relayed: Vector[Vote],
      offered: Vector[Vote],
      validated: Vector[(Int, EbPoint)],
      traces: Vector[(Int, Event)]
  ):
    def notVoted: Vector[(EbPoint, LeiosNotVotedReason[String])] =
      traces.collect { case (_, LeiosKernelEvent.NotVoted(p, r)) => p -> r }

    /** What became of each vote round, by incarnation and block: a vote, or the reason none. */
    def outcomes: Vector[(Int, Tip, Outcome)] =
      traces.collect {
        case (i, LeiosKernelEvent.Voted(_, v)) => (i, tipOf(v.announcingRbHash), Outcome.Voted)
        case (i, LeiosKernelEvent.NotVoted(p, r)) =>
          (
            i,
            Tip.values.find(t => pointOf(t).contains(p)).getOrElse(Tip.Parent),
            Outcome.NotVoted(r)
          )
      }

  /** What every incarnation shares: the selection's tip, and what is observed, with the state each
    * incarnation relays from.
    */
  private final case class World(
      tip: SignallingRef[IO, Option[(EbPoint, RbHash)]],
      relayed: Ref[IO, Vector[LeiosRelayed.Cell[IO]]],
      offered: Ref[IO, Vector[Vote]],
      validated: Ref[IO, Vector[(Int, EbPoint)]],
      traces: Ref[IO, Vector[(Int, Event)]]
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
          onTxValidated: OnTxValidated[IO]
      ): IO[ValidationOutcome[String]] =
        w.tip.get.flatMap {
          case Some(t) if t == (p -> rb) =>
            w.validated.update(_ :+ (n.index -> p)) *> onTxValidated(ValidationInfo.Applied(tx))
              .map {
                case WhetherContinue.StopValidating => ValidationOutcome.NoLongerCurrent
                case WhetherContinue.ContinueValidating =>
                  ValidationOutcome.Valid(0, 1, Duration.Zero)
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
      LeiosRelayed
        .create[IO]
        .flatMap(relayed =>
          LeiosVotesSuite
            .over(
              IO.pure(Right(Some(committee))),
              IO.pure(_ => true),
              relayed = relayed.pure[IO]
            )
            .tupleLeft(relayed)
        ),
      SignallingRef[IO, LeiosAnnounceState](LeiosAnnounceState.empty),
      Queue.unbounded[IO, LeiosAcquisition]
    ).mapN { case ((relayed, votes), accepted, acquired) =>
      Incarnation(index, relayed, votes, accepted, acquired)
    }

  /** The voting thread of one incarnation, whose log of what it relays joins the world's, the
    * incarnation's start read as it starts.
    */
  private def thread(w: World, n: Incarnation): IO[Unit] =
    w.relayed.update(_ :+ n.relayed) *>
      Handle
        .allow[LeiosVotingDefect](
          StartFloor
            .read(IO.realTimeInstant)
            .flatMap(started =>
              LeiosVotingRun.run[IO, String](
                env(w, n),
                NonEmptyVector.fromVector(ours).map(LeiosVotingRun.Voting(_, n.acquired)),
                e => w.traces.update(_ :+ (n.index -> e)),
                started
              )
            )
        )
        .rescue(e => IO.raiseError(new AssertionError(e.toString)))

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
        Ref.of[IO, Vector[LeiosRelayed.Cell[IO]]](Vector.empty),
        Ref.of[IO, Vector[Vote]](Vector.empty),
        Ref.of[IO, Vector[(Int, EbPoint)]](Vector.empty),
        Ref.of[IO, Vector[(Int, Event)]](Vector.empty)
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
            pointOf(t)
              .traverse_(p => current.get.flatMap(_.acquired.offer(LeiosAcquisition.EbTxs(p))))
          case Step.Restart(_) => stop.offer(())) *> control.tick *> (st match
          case Step.Restart(down) => after(control, down) *> start.offer(()) *> control.tick
          case _                  => IO.unit
        ).as(st match
          case Step.Restart(down) => at + down
          case _                  => at)
      }
      _ <- after(control, 130.seconds)
      relayed <- w.relayed.get.flatMap(_.flatTraverse(LeiosVotesSuite.logged))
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

  test(
    "the reason for each round without a vote, and each vote, are the reference's on the same steps"
  ) {
    (1 to 300).toVector.traverse_ { i =>
      val s = offTheSecond.pureApply(Gen.Parameters.default, Seed(1677L * 7000 + i))
      played(s).flatMap { o =>
        // a vote is told per seat, once per round here; a reason once per round already
        val (votes, reasons) = o.outcomes.partition(_._3 == Outcome.Voted)
        val actual = (votes.distinct ++ reasons).sortBy(_.toString)
        val expected = Reference.outcomes(s).sortBy(_.toString)
        IO.raiseWhen(actual != expected)(
          new AssertionError(
            s"scenario $i (equivocates ${s.equivocates}):\n  steps ${s.steps.mkString(", ")}\n" +
              s"  Scarab    ${actual.mkString(", ")}\n  reference ${expected.mkString(", ")}"
          )
        )
      }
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
