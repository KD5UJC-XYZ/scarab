// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios

import cats.data.Writer
import java.time.Instant
import org.scalacheck.Gen
import org.scalacheck.Prop.forAll
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.crypto.bls.{Committee, RbHash, Seat, SeatId, Vote, Weight}
import xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.{key, rbHash, right}
import xyz.kd5ujc.scarab.ledger.{InvalidVoteReason, LeiosNotifyFault}
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word32, Word64}

/** `checkLeiosVotes` ([[LeiosVoteCheck.check]]) against ouroboros-consensus ee9649b0
  * `Ouroboros/Consensus/MiniProtocol/LeiosNotify/Client/State.hs:560-634`: one case per branch, in
  * the reference's order, with each boundary from both sides, on the reference's own constants: the
  * clock's skew of the node (`defaultClockSkew = clockSkewInSeconds 2`,
  * `MiniProtocol/ChainSync/Client/InFutureCheck.hs:206-207`, which cardano-node passes as
  * `llrnMaxClockSkew`, `ouroboros-consensus-diffusion/.../Consensus/Node.hs:1381-1382`),
  * `voteLateGrace = 60` (`State.hs:642-643`), and the window of `leiosVoteWindow`
  * (`State.hs:536-546`) on the periods of the reference cluster's genesis
  * (`fixtures/dijkstra-devnet/genesis/dijkstra-genesis.json`: `L_hdr` 1000 ms, `L_vote` 4000 ms,
  * `L_diff` 7000 ms; slots of 0.1 s from 2026-11-04T21:52:02Z).
  */
class LeiosVoteCheckSuite extends munit.ScalaCheckSuite:
  private val skew = 2.seconds
  private val periods = LeiosPeriods(Word32.wrap(1000L), Word32.wrap(4000L), Word32.wrap(7000L))
  private val systemStart = Instant.parse("2026-11-04T21:52:02Z")
  private val picosPerSecond = BigInt(10).pow(12)
  private def picos(i: Instant): BigInt =
    BigInt(i.getEpochSecond) * picosPerSecond + BigInt(i.getNano) * 1000
  private def w64(n: Long): Word64 = Word64.fromUnsigned(n)

  /** The onset of `slot` on the cluster's clock: 0.1 s a slot from the system start. */
  private def onsetOf(slot: Word64): BigInt =
    picos(systemStart) + slot.toBigInt * picosPerSecond / 10

  private val slot = w64(1202)
  private val onset = onsetOf(slot)
  private val window = VoteWindow.of(periods, onset)
  private val skewPicos = BigInt(skew.toNanos) * 1000
  private val gracePicos = BigInt(60) * picosPerSecond

  /** Within the window: the vote's own instant, `3 L_hdr` after the onset. */
  private val inWindow = window.fromPicos

  /** What the check read of the immutable tip, in its order. */
  private enum Read derives CanEqual:
    case Onset(slot: Word64)
    case Election(slot: Word64)

  private type Logged[A] = Writer[Vector[Read], A]

  /** An immutable tip at `tipSlot` whose slots begin as the cluster's, none past `horizon`, with
    * `election` for each slot, the committee a name.
    */
  private def tip(
      tipSlot: Option[Word64] = Some(w64(1190)),
      horizon: Word64 = w64(2000),
      elect: Word64 => VoteElection[Int] = _ => VoteElection.Leios(7, periods)
  ): LeiosVoteCheck.ImmutableTip[Logged, Int] =
    new LeiosVoteCheck.ImmutableTip[Logged, Int]:
      val slot = tipSlot
      def onset(at: Word64) =
        Writer(Vector(Read.Onset(at)), Option.when(at.toBigInt <= horizon.toBigInt)(onsetOf(at)))
      def election(at: Word64) = Writer(Vector(Read.Election(at)), elect(at))
      def seats(committee: Int) = keyless(committee)

  /** A committee of `n` seats, here named by its size: the check reads only which seats it has. */
  private def keyless(n: Int): Committee =
    right(Committee.honoured(Vector.fill(n)(Seat(Weight.zero, None))))

  private lazy val keys = Vector.tabulate(3)(i => key(700 + i))
  private def seat(i: Int): SeatId = right(SeatId.fromInt(i))
  private def vote(i: Int, rb: RbHash): Vote = right(Vote.sign(keys(i)._1, seat(i), rb))

  /** The election of `slot` as `immutable` forecasts it, by default with a committee of seven. */
  private def electionOf(
      slot: Word64,
      immutable: LeiosVoteCheck.ImmutableTip[Logged, Int] = tip()
  ): ElectionCommittee[Int] =
    ElectionCommittee.forecast(immutable, slot).value match
      case VoteElection.Leios(committee, _) => committee
      case other                            => fail(s"no Leios election at $slot: $other")

  /** Seat `i` resolved in the election of `slot`, whose committee has seven seats. */
  private def resolved(slot: Word64, i: Int): ResolvedSeat =
    ResolvedSeat.resolve(electionOf(slot), seat(i)).getOrElse(fail(s"seat $i is not one of seven"))

  private val announced = rbHash(41)
  private val other = rbHash(42)

  /** A peer that sent the announcing blocks `rbs` of `slot`. */
  private def peer(rbs: (RbHash, Word64)*): LeiosNotifyPeerState =
    rbs.foldLeft(LeiosNotifyPeerState.empty)((st, x) => st.announcedBlock(x._1.bytes, x._2))

  private val sent = peer(announced -> slot)

  private def check(
      votes: Vector[Vote],
      now: BigInt = inWindow,
      st: LeiosNotifyPeerState = sent,
      immutable: LeiosVoteCheck.ImmutableTip[Logged, Int] = tip()
  ): (Vector[Read], Either[LeiosNotifyFault, (LeiosNotifyPeerState, Vector[AcceptedVote[Int]])]) =
    val (reads, out) = LeiosVoteCheck.check(immutable, skew, now, votes, st)(identity).run
    (reads, out.map((next, accepted) => (next, accepted.map(_._2))))

  private def refused(
      votes: Vector[Vote],
      now: BigInt = inWindow,
      st: LeiosNotifyPeerState = sent,
      immutable: LeiosVoteCheck.ImmutableTip[Logged, Int] = tip()
  ): LeiosNotifyFault =
    check(votes, now, st, immutable)._2.fold(identity, a => fail(s"accepted: $a"))

  private def accepted(
      votes: Vector[Vote],
      now: BigInt = inWindow,
      st: LeiosNotifyPeerState = sent,
      immutable: LeiosVoteCheck.ImmutableTip[Logged, Int] = tip()
  ): (LeiosNotifyPeerState, Vector[AcceptedVote[Int]]) =
    check(votes, now, st, immutable)._2.fold(f => fail(s"refused: ${f.message}"), identity)

  private def ageAt(now: BigInt): FiniteDuration = LeiosVoteCheck.ageOf(now, onset)

  test("the window is 3 L_hdr to 3 L_hdr + L_vote + L_diff after the onset, to the picosecond") {
    assertEquals(window.fromPicos - onset, BigInt(3) * picosPerSecond)
    assertEquals(window.untilPicos - onset, BigInt(14) * picosPerSecond)
    assertEquals(LeiosVoteCheck.VoteLateGrace, 60.seconds)
  }

  test("an accepted vote names its slot, the election's committee and window, and is recorded") {
    val v = vote(0, announced)
    val (next, out) = accepted(Vector(v))
    assertEquals(out, Vector(AcceptedVote(v, slot, 7, window)))
    assert(next.votedIn(slot, seat(0)))
    assert(!sent.votedIn(slot, seat(0)))
  }

  test("WithoutAnnouncement: a vote for a block the peer never sent, before anything is read") {
    val (reads, out) = check(Vector(vote(0, other)))
    assertEquals(out, Left(LeiosNotifyFault.VoteWithoutAnnouncement(other)))
    assertEquals(reads, Vector.empty)
    // the same vote once the peer sent its block passes this step
    accepted(Vector(vote(0, other)), st = peer(other -> slot))
  }

  test("RepeatedVote: a second vote of a seat in an election, before the clock is read") {
    val st = accepted(Vector(vote(0, announced)))._1
    val (reads, out) = check(Vector(vote(0, announced)), st = st)
    assertEquals(out, Left(LeiosNotifyFault.RepeatedVote(slot, seat(0))))
    assertEquals(reads, Vector.empty)
    // another seat, or the same seat in another election, is not a repeat
    accepted(Vector(vote(1, announced)), st = st)
    accepted(
      Vector(vote(0, other)),
      st = st.announcedBlock(other.bytes, w64(1203)),
      now = VoteWindow.of(periods, onsetOf(w64(1203))).fromPicos
    )
  }

  test("RepeatedVote: within one message the second vote of a seat refuses the whole message") {
    val second = vote(0, other)
    val st = peer(announced -> slot, other -> slot)
    assertEquals(
      refused(Vector(vote(0, announced), second), st = st),
      LeiosNotifyFault.RepeatedVote(slot, seat(0))
    )
  }

  test("OutsideHorizon: a slot the era history cannot place, after the repeat check") {
    val far = w64(2001)
    val st = peer(announced -> far)
    val (reads, out) = check(Vector(vote(0, announced)), st = st)
    assertEquals(out, Left(LeiosNotifyFault.VoteOutsideHorizon(announced, far)))
    assertEquals(reads, Vector(Read.Onset(far)))
    // the horizon's own slot is placed, and the check goes on: the vote is far too early for it
    val edge = w64(2000)
    assertEquals(
      refused(Vector(vote(0, announced)), st = peer(announced -> edge)),
      LeiosNotifyFault.VoteTooEarly(announced, edge, LeiosVoteCheck.ageOf(inWindow, onsetOf(edge)))
    )
  }

  test(
    "TooLate: a slot behind the immutable tip, before the election is read; the tip's own passes"
  ) {
    val behind = w64(1189)
    val (reads, out) = check(Vector(vote(0, announced)), st = peer(announced -> behind))
    assertEquals(
      out,
      Left(
        LeiosNotifyFault.VoteTooLate(
          announced,
          behind,
          LeiosVoteCheck.ageOf(inWindow, onsetOf(behind))
        )
      )
    )
    assertEquals(reads, Vector(Read.Onset(behind)))
    val atTip = w64(1190)
    accepted(
      Vector(vote(0, announced)),
      st = peer(announced -> atTip),
      now = VoteWindow.of(periods, onsetOf(atTip)).fromPicos
    )
  }

  test("TooLate by the immutable tip: never at the origin, slot 0 included") {
    val zero = w64(0)
    accepted(
      Vector(vote(0, announced)),
      st = peer(announced -> zero),
      now = VoteWindow.of(periods, onsetOf(zero)).fromPicos,
      immutable = tip(tipSlot = None)
    )
  }

  test("OutsideHorizon: a slot past the forecast's range, read after the immutable tip's check") {
    val (reads, out) =
      check(Vector(vote(0, announced)), immutable = tip(elect = _ => VoteElection.OutsideHorizon))
    assertEquals(out, Left(LeiosNotifyFault.VoteOutsideHorizon(announced, slot)))
    assertEquals(reads, Vector(Read.Onset(slot), Read.Election(slot)))
  }

  test("WithoutAnnouncement: a slot whose view has no Leios, after the forecast") {
    val (reads, out) =
      check(Vector(vote(0, announced)), immutable = tip(elect = _ => VoteElection.WithoutLeios))
    assertEquals(out, Left(LeiosNotifyFault.VoteWithoutAnnouncement(announced)))
    assertEquals(reads, Vector(Read.Onset(slot), Read.Election(slot)))
  }

  test("TooEarly: before voteFrom - skew by a picosecond is refused, at it accepted") {
    val opens = window.fromPicos - skewPicos
    assertEquals(
      refused(Vector(vote(0, announced)), now = opens - 1),
      LeiosNotifyFault.VoteTooEarly(announced, slot, ageAt(opens - 1))
    )
    accepted(Vector(vote(0, announced)), now = opens)
    // the age reported is the arrival's after the onset, here 1 s
    assertEquals(ageAt(opens), 1.second)
  }

  test("TooEarly: the age of a vote before its slot began is negative") {
    assertEquals(
      refused(Vector(vote(0, announced)), now = onset - picosPerSecond),
      LeiosNotifyFault.VoteTooEarly(announced, slot, (-1).seconds)
    )
  }

  test("TooLate: after voteUntil + voteLateGrace by a picosecond is refused, at it accepted") {
    val closes = window.untilPicos + gracePicos
    accepted(Vector(vote(0, announced)), now = closes)
    assertEquals(
      refused(Vector(vote(0, announced)), now = closes + 1),
      LeiosNotifyFault.VoteTooLate(announced, slot, ageAt(closes + 1))
    )
    assertEquals(ageAt(closes), 74.seconds)
  }

  test("TooEarly is judged before TooLate, after the election: a window is never both") {
    // a slot whose view has no Leios is WithoutAnnouncement even when the vote is too early
    assertEquals(
      refused(
        Vector(vote(0, announced)),
        now = onset - picosPerSecond,
        immutable = tip(elect = _ => VoteElection.WithoutLeios)
      ),
      LeiosNotifyFault.VoteWithoutAnnouncement(announced)
    )
  }

  test("the first vote that fails decides, and the votes after it are not read") {
    val late = w64(1189)
    val st = peer(announced -> slot, other -> late)
    val (reads, out) = check(Vector(vote(0, other), vote(1, announced)), st = st)
    assertEquals(
      out,
      Left(LeiosNotifyFault.VoteTooLate(other, late, LeiosVoteCheck.ageOf(inWindow, onsetOf(late))))
    )
    assertEquals(reads, Vector(Read.Onset(late)))
  }

  test("a message whose last vote fails leaves nothing recorded of its first") {
    val st = peer(announced -> slot)
    assert(check(Vector(vote(0, announced), vote(1, other)), st = st)._2.isLeft)
    // the caller keeps its state: the first vote, sent again alone, is no repeat
    accepted(Vector(vote(0, announced)), st = st)
  }

  test("every vote of a message that passes is accepted in its order") {
    val vs = Vector(vote(2, announced), vote(0, announced), vote(1, announced))
    val (next, out) = accepted(vs)
    assertEquals(out.map(_.vote), vs)
    assert((0 until 3).forall(i => next.votedIn(slot, seat(i))))
  }

  // "the node's client rejects nonexistent seats even for an announcement the node ignores"
  // (`Test/Consensus/Leios/LeiosNotify/Node.hs:261-276` at ouroboros-consensus ee9649b0)
  test("InvalidVote: a seat the committee has not, after the window, and nothing is recorded") {
    def of(seat: Int): Vote = vote(0, announced).copy(voter = right(SeatId.fromInt(seat)))
    accepted(Vector(of(6)))
    Vector(7, SeatId.maxIndex).foreach { i =>
      val invalid = LeiosNotifyFault.InvalidVote(
        announced,
        right(SeatId.fromInt(i)),
        slot,
        InvalidVoteReason.SeatNotResolvable
      )
      assertEquals(refused(Vector(of(i))), invalid)
      // the whole message goes, the committee's seat before it too
      assertEquals(refused(Vector(of(0), of(i))), invalid)
      assertEquals(
        refused(Vector(of(i)), now = onset - picosPerSecond),
        LeiosNotifyFault.VoteTooEarly(announced, slot, (-1).seconds)
      )
    }
  }

  // "the node's client accepts a vote from every committee seat in one slot"
  // (`Test/Consensus/Leios/LeiosNotify/Node.hs:252-260` at ouroboros-consensus ee9649b0)
  test("every seat of the committee votes, and then the record holds the committee and no more") {
    val all = Vector.tabulate(7)(i => vote(0, announced).copy(voter = seat(i)))
    val (full, out) = accepted(all)
    assertEquals(out.map(_.vote), all)
    assertEquals(full.votes.get(slot).map(_.seats.count), Some(7))
    assertEquals(
      refused(Vector(vote(0, announced).copy(voter = seat(7))), st = full),
      LeiosNotifyFault.InvalidVote(announced, seat(7), slot, InvalidVoteReason.SeatNotResolvable)
    )
    assertEquals(refused(Vector(all(3)), st = full), LeiosNotifyFault.RepeatedVote(slot, seat(3)))
  }

  test("a seat resolves only where its committee has it, and is recorded in its own election") {
    assertEquals(
      ResolvedSeat.resolve(electionOf(slot), seat(6)).map(r => (r.slot, r.seat)),
      Some((slot, seat(6)))
    )
    assertEquals(ResolvedSeat.resolve(electionOf(slot), seat(7)), None)
    assertEquals(ResolvedSeat.resolve(electionOf(slot), seat(SeatId.maxIndex)), None)
    val none = tip(elect = _ => VoteElection.Leios(0, periods))
    assertEquals(ResolvedSeat.resolve(electionOf(slot, none), seat(0)), None)
    val st = LeiosNotifyPeerState.empty.voted(resolved(w64(1203), 2), BigInt(0))
    assertEquals(st.votes.toMap.keySet, Set(w64(1203)))
    assert(st.votedIn(w64(1203), seat(2)))
  }

  test("a resolved seat is made by resolution alone: no constructor or product mirror reaches it") {
    val constructed = compileErrors(
      "new ResolvedSeat(xyz.kd5ujc.scarab.protocol.LeiosWord.Word64.fromUnsigned(0L), seat(0))"
    )
    val applied = compileErrors(
      "ResolvedSeat(xyz.kd5ujc.scarab.protocol.LeiosWord.Word64.fromUnsigned(0L), seat(0))"
    )
    val mirrored = compileErrors("summon[scala.deriving.Mirror.ProductOf[ResolvedSeat]]")
    assert(mirrored.contains("No given instance"), mirrored)
    assert(constructed.contains("cannot be accessed"), constructed)
    assert(applied.contains("does not take parameters"), applied)
  }

  test("an election's committee is the forecast of its own slot, the one a seat resolves in") {
    val (one, seven) = (w64(1203), slot)
    val immutable = tip(elect = s => VoteElection.Leios(if s == one then 1 else 7, periods))
    val (inOne, inSeven) = (electionOf(one, immutable), electionOf(seven, immutable))
    assertEquals((inOne.slot, inOne.committee), (one, 1))
    assertEquals((inSeven.slot, inSeven.committee), (seven, 7))
    assertEquals(ResolvedSeat.resolve(inSeven, seat(6)).map(_.slot), Some(seven))
    assertEquals(ResolvedSeat.resolve(inOne, seat(6)), None)
    assertEquals(
      ElectionCommittee.forecast(tip(elect = _ => VoteElection.WithoutLeios), one).value,
      VoteElection.WithoutLeios
    )
    assertEquals(
      ElectionCommittee.forecast(tip(elect = _ => VoteElection.OutsideHorizon), one).value,
      VoteElection.OutsideHorizon
    )
  }

  test(
    "an election's committee is made by the forecast alone, and resolution takes no other pair"
  ) {
    val constructed = compileErrors("new ElectionCommittee(slot, 7, keyless(7))")
    val mirrored = compileErrors("summon[scala.deriving.Mirror.ProductOf[ElectionCommittee[Int]]]")
    val paired = compileErrors("ResolvedSeat.resolve(slot, keyless(7), seat(0))")
    assert(mirrored.contains("No given instance"), mirrored)
    assert(constructed.contains("cannot be accessed"), constructed)
    assert(paired.contains("too many arguments"), paired)
  }

  test("a peer's record of votes takes a seat only resolved, and files no slot's votes elsewhere") {
    val replaced = compileErrors(
      "LeiosNotifyPeerState.empty.copy(votes = Map(slot -> LeiosSlotVotes(0, LeiosSeatSet.empty)))"
    )
    val refiled = compileErrors(
      "LeiosNotifyPeerState.empty.votes.updated(slot, LeiosSlotVotes(0, LeiosSeatSet.empty))"
    )
    val widened = compileErrors("val votes: LeiosPeerVotes = Map.empty[Word64, LeiosSlotVotes]")
    assert(refiled.contains("value updated is not a member"), refiled)
    assert(replaced.contains("Found:"), replaced)
    assert(widened.contains("Found:"), widened)
  }

  test("a peer's state rebuilt through its product mirror takes no raw map for its record") {
    val mirror = summon[scala.deriving.Mirror.ProductOf[LeiosNotifyPeerState]]
    val st = accepted(Vector(vote(0, announced)))._1
    assertEquals(mirror.fromProduct(Tuple.fromProductTyped(st)), st)
    // the record of one election refiled under another, as a raw map
    val raw: Map[Word64, LeiosSlotVotes] = st.votes.toMap.map((_, v) => w64(1203) -> v)
    val fields =
      (st.pruneSlot, st.announcements, st.offers, st.announcedRbHashes, raw, st.votesPrunedAt)
    intercept[ClassCastException](mirror.fromProduct(fields))
  }

  test("a record and a seat set take a resolved seat, and neither takes a bare seat id") {
    val one = resolved(slot, 3)
    assert(LeiosSeatSet.empty.including(one).has(seat(3)))
    assert(LeiosPeerVotes.empty.voted(one, BigInt(0)).get(slot).exists(_.seats.has(seat(3))))
    assert(LeiosNotifyPeerState.empty.voted(one, BigInt(0)).votedIn(slot, seat(3)))
    assertEquals(compileErrors("LeiosSeatSet.empty.including(resolved(slot, 3))"), "")
    assertEquals(compileErrors("LeiosPeerVotes.empty.voted(resolved(slot, 3), BigInt(0))"), "")
    assertEquals(
      compileErrors("LeiosNotifyPeerState.empty.voted(resolved(slot, 3), BigInt(0))"),
      ""
    )
    val bareSet = compileErrors("LeiosSeatSet.empty.including(seat(3))")
    val bareRecord = compileErrors("LeiosPeerVotes.empty.voted(slot, seat(3), BigInt(0))")
    val bareState = compileErrors("LeiosNotifyPeerState.empty.voted(slot, seat(3), BigInt(0))")
    assert(bareSet.contains("Required: xyz.kd5ujc.scarab.consensus.leios.ResolvedSeat"), bareSet)
    assert(bareRecord.contains("too many arguments for method voted"), bareRecord)
    assert(bareState.contains("too many arguments for method voted"), bareState)
  }

  /** What a peer sends in the property below: a message of votes, each a block of `blockVotes` and
    * any seat, received some milliseconds after the onset of slot 1202; or nothing until its votes
    * are pruned at such a time.
    */
  private enum Step:
    case Votes(votes: Vector[(Int, Int)], atMillis: Long)
    case Prune(atMillis: Long)

  /** Three blocks the peer announced, in three elections, and a fourth it did not. */
  private val elections = Vector(w64(1202), w64(1203), w64(1250))
  private lazy val blockVotes = Vector(51, 52, 53, 54).map(n => vote(0, rbHash(n)))

  private def at(millis: Long): BigInt = onset + BigInt(millis) * LeiosVoteCheck.PicosPerMilli

  /** Mostly within the windows, else from before them to past their grace; seats in the committees
    * and past them, to the highest seat id.
    */
  private val step: Gen[Step] =
    val millis = Gen.frequency(3 -> Gen.choose(1000L, 16000L), 1 -> Gen.choose(-3000L, 90000L))
    val seatIndex = Gen.frequency(8 -> Gen.choose(0, 8), 1 -> Gen.const(SeatId.maxIndex))
    val one = Gen.zip(Gen.choose(0, blockVotes.size - 1), seatIndex)
    val votes = Gen.choose(1, 4).flatMap(Gen.listOfN(_, one)).map(_.toVector)
    Gen.frequency(
      4 -> Gen.zip(votes, millis).map((vs, t) => Step.Votes(vs, t)),
      1 -> millis.map(Step.Prune(_))
    )

  property("a peer's record of an election holds only its committee's seats, whatever it sends") {
    forAll(Gen.listOfN(elections.size, Gen.choose(0, 6)), Gen.listOf(step)) { (sizes, steps) =>
      val sizeOf = elections.zip(sizes).toMap
      val immutable = tip(elect = s => VoteElection.Leios(sizeOf(s), periods))
      val start = peer(blockVotes.map(_.announcingRbHash).zip(elections)*)
      val states = steps.scanLeft(start) { (st, sent) =>
        sent match
          case Step.Prune(millis) => st.prunedVotes(at(millis))
          case Step.Votes(vs, millis) =>
            val votes = vs.map((b, s) => blockVotes(b).copy(voter = seat(s)))
            check(votes, at(millis), st, immutable)._2.fold(_ => st, _._1)
      }
      states.foreach(_.votes.toMap.foreach { (election, recorded) =>
        val n = sizeOf(election)
        val of = s"election ${election.toBigInt}, a committee of $n"
        assert(recorded.seats.count <= n, s"$of: ${recorded.seats.count} seats recorded")
        assertEquals((0 until n).count(i => recorded.seats.has(seat(i))), recorded.seats.count, of)
      })
    }
  }

  // `voteDedupDeadline` (`Test/Consensus/Leios/LeiosNotify/Node.hs:610-667` at ouroboros-consensus
  // ee9649b0)
  test("the record of a peer's votes lasts through the last time to receive one, grace included") {
    val seen = accepted(Vector(vote(0, announced)))._1
    val deadline = LeiosVoteCheck.receiveUntil(window)
    val atDeadline = seen.prunedVotes(deadline)
    val past = deadline + 1
    val expired = atDeadline.prunedVotes(past)
    assertEquals(atDeadline.votes, seen.votes)
    assertEquals(expired.votes, LeiosPeerVotes.empty)
    val repeat = LeiosNotifyFault.RepeatedVote(slot, seat(0))
    assertEquals(refused(Vector(vote(0, announced)), now = deadline, st = atDeadline), repeat)
    accepted(Vector(vote(1, announced)), now = deadline, st = atDeadline)
    // a forgotten vote and one never seen are too late, however early the clock was read
    val late = LeiosNotifyFault.VoteTooLate(announced, slot, ageAt(past))
    for at <- Vector(past, inWindow); i <- Vector(0, 1) do
      assertEquals(refused(Vector(vote(i, announced)), now = at, st = expired), late)
    assertEquals(expired.prunedVotes(deadline), expired)
  }

  test("each slot's votes are forgotten at that slot's own deadline, whatever the slots' order") {
    val (sooner, later) = (BigInt(10), BigInt(20))
    val st = LeiosNotifyPeerState.empty
      .voted(resolved(w64(1), 0), later)
      .voted(resolved(w64(2), 0), sooner)
      .prunedVotes(sooner + 1)
    assertEquals(st.votes.toMap.keySet, Set(w64(1)))
  }

  test("a state a reply led to is pruned as the peer's state was meanwhile") {
    val before = accepted(Vector(vote(0, announced)))._1
    val next = before.announcedBlock(other.bytes, w64(1203))
    val past = LeiosVoteCheck.receiveUntil(window) + 1
    val votesGone = next.prunedAs(before.prunedVotes(past))
    assertEquals((votesGone.votes.toMap.size, votesGone.votesPrunedAt), (0, past))
    assertEquals(votesGone.announcedRbHashes, next.announcedRbHashes)
    val tipMoved = next.prunedAs(before.prunedToImmTip(Some(w64(1203))))
    assertEquals(tipMoved.announcedRbHashes.keySet, Set(other.bytes))
    assertEquals(next.prunedAs(before), next)
  }

  test("the record of a peer's votes is pruned with the immutable tip, its tip's slot kept") {
    val st = accepted(Vector(vote(0, announced)))._1
    assert(st.prunedToImmTip(Some(slot)).votedIn(slot, seat(0)))
    assert(!st.prunedToImmTip(Some(w64(1203))).votedIn(slot, seat(0)))
  }
