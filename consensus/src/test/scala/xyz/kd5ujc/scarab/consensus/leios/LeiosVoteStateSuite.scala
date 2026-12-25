// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios

import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.forAll
import xyz.kd5ujc.scarab.codec.Rational
import xyz.kd5ujc.scarab.consensus.Praos2
import xyz.kd5ujc.scarab.consensus.state.{ChainDepState, StateGen}
import xyz.kd5ujc.scarab.crypto.bls.{
  Certificate,
  Committee,
  RbHash,
  Seat,
  SeatId,
  SecretKey,
  Vote,
  Weight
}
import xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.{key, rbHash, right}
import xyz.kd5ujc.scarab.crypto.bls.BlsError

/** The pure vote state of `newLeiosVoteState` (ouroboros-consensus 2416493b
  * `LeiosVoteState.hs:146-247`), checked as the reference's own properties check it
  * (`test/consensus-test/Test/LeiosVoteState.hs:70-90`): duplicates, invalid votes, the threshold,
  * the reported tally and the window of announcing blocks; and the certificate it assembles passes
  * the checks of a certifying block.
  */
class LeiosVoteStateSuite extends ScalaCheckSuite:
  override def scalaCheckTestParameters: org.scalacheck.Test.Parameters =
    super.scalaCheckTestParameters.withMinSuccessfulTests(10)

  private val seats = 6
  private lazy val keys = Vector.tabulate(seats)(i => key(500 + i))

  /** Six seats weighing 1/4, 1/4, 1/4, 1/8, 1/16, 1/16 of the stake, the last keyless. */
  private val weights = Vector(
    Rational(1, 4),
    Rational(1, 4),
    Rational(1, 4),
    Rational(1, 8),
    Rational(1, 16),
    Rational(1, 16)
  )
  private lazy val committee: Committee = right(
    Committee.honoured(keys.zip(weights).zipWithIndex.map { case (((_, vk), w), i) =>
      Seat(Weight(w), Option.when(i != seats - 1)(vk))
    })
  )
  private val quorum = Weight(Rational(3, 4))

  private def seat(i: Int): SeatId = right(SeatId.fromInt(i))
  private def vote(i: Int, h: RbHash): Vote = voteWith(keys(i)._1, i, h)
  private def voteWith(sk: SecretKey, i: Int, h: RbHash): Vote = right(Vote.sign(sk, seat(i), h))

  /** Validate, then add, as `addVote` does. */
  private def add(s: LeiosVoteState, v: Vote): (LeiosVoteState, AddVoteResult) =
    if s.seen(v) then (s, AddVoteResult.AlreadyKnown)
    else
      right(VoteInvalid.validate(committee, v)) match
        case Left(reason) => (s, AddVoteResult.Invalid(reason))
        case Right(weight) =>
          s.add(v, weight, committee, quorum) match
            case (next, result, None) => (next, result)
            case (_, _, Some(defect)) => fail(s"no certificate: $defect")

  private def addAll(votes: Seq[Vote]): (LeiosVoteState, Vector[AddVoteResult]) =
    votes.foldLeft((LeiosVoteState.empty, Vector.empty[AddVoteResult])) { case ((s, rs), v) =>
      val (next, r) = add(s, v)
      (next, rs :+ r)
    }

  private val announcing = rbHash(9)

  test("a vote counted already is AlreadyKnown and changes nothing") {
    val (once, _) = addAll(Seq(vote(0, announcing)))
    assertEquals(add(once, vote(0, announcing)), (once, AddVoteResult.AlreadyKnown))
  }

  test("a vote of a keyless seat, past the committee or of the wrong key does not count") {
    val (_, results) = addAll(
      Seq(
        vote(5, announcing),
        right(Vote.sign(keys(0)._1, seat(seats), announcing)),
        voteWith(keys(2)._1, 1, announcing)
      )
    )
    assertEquals(
      results,
      Vector(
        AddVoteResult.Invalid(VoteInvalid.SignerHasNoKey),
        AddVoteResult.Invalid(VoteInvalid.SignerNotInCommittee),
        AddVoteResult.Invalid(VoteInvalid.InvalidSignature)
      )
    )
  }

  test("the quorum is reached at exactly 3/4 of the weight, and not one vote before") {
    // 1/4 + 1/8 + 1/16 < 3/4; with 1/4 more, 1/4 + 1/4 + 1/8 + 1/16 = 11/16 < 3/4; then exactly
    // 1/4 + 1/4 + 1/4 = 3/4 by three seats in another order
    val (below, belowResults) = addAll(Seq(0, 3, 4, 1).map(vote(_, announcing)))
    assert(belowResults.forall {
      case AddVoteResult.Added(_, cert) => cert.isEmpty
      case _                            => false
    })
    assertEquals(below.certificate(announcing), None)
    val (exact, results) = addAll(Seq(0, 1, 2).map(vote(_, announcing)))
    assertEquals(
      results.map {
        case AddVoteResult.Added(tally, cert) => (tally, cert.isDefined)
        case other                            => fail(s"not added: $other")
      },
      Vector(
        (VoteTally(Weight(Rational(1, 4)), Weight(Rational(1, 4)), quorum), false),
        (VoteTally(Weight(Rational(1, 4)), Weight(Rational(1, 2)), quorum), false),
        (VoteTally(Weight(Rational(1, 4)), Weight(Rational(3, 4)), quorum), true)
      )
    )
    val cert = exact.certificate(announcing).get
    assertEquals(
      Certificate.verify(committee, quorum, announcing, cert),
      Right(Weight(Rational(3, 4)))
    )
    assertEquals(exact.voters(announcing).keySet, Set(seat(0), seat(1), seat(2)))
  }

  test("the certificate assembled at the quorum is kept as later votes arrive, told once") {
    val (reached, _) = addAll(Seq(0, 1, 2).map(vote(_, announcing)))
    val first = reached.certificate(announcing)
    val (later, result) = add(reached, vote(3, announcing))
    assertEquals(later.certificate(announcing), first)
    // a later vote records no certificate, so it tells none (`TraceLeiosCertified` only when
    // `recordCertificate` inserted it, ouroboros-consensus a65b396b
    // `Ouroboros/Consensus/Leios/VoteState.hs:269-278`)
    result match
      case AddVoteResult.Added(tally, cert) =>
        assertEquals(tally.tally, Weight(Rational(7, 8)))
        assertEquals(cert, None)
      case other => fail(s"not added: $other")
  }

  property("the reported tally is the sum of the weights reported, per announcing block") {
    forAll(Gen.someOf(0 until seats - 1), Gen.someOf(0 until seats - 1)) { (a, b) =>
      val other = rbHash(10)
      val votes = a.map(vote(_, announcing)) ++ b.map(vote(_, other))
      val (s, results) = addAll(votes.toSeq)
      val added = results.collect { case AddVoteResult.Added(t, _) => t }
      assertEquals(added.size, votes.size)
      def total(h: RbHash) = s.voters(h).values.foldLeft(Weight.zero)(_ + _)
      assertEquals(total(announcing), a.foldLeft(Weight.zero)((w, i) => w + Weight(weights(i))))
      assertEquals(total(other), b.foldLeft(Weight.zero)((w, i) => w + Weight(weights(i))))
    }
  }

  test("past the window of announcing blocks the first seen is forgotten, the latest kept") {
    val hashes = (0 to LeiosVoteState.Window).map(i => rbHash(1000 + i))
    val votes = hashes.map(vote(3, _))
    val (s, _) = addAll(votes)
    assert(add(s, votes.head)._2.isInstanceOf[AddVoteResult.Added])
    assertEquals(add(s, votes.last)._2, AddVoteResult.AlreadyKnown)
    assertEquals(s.voters(hashes.head), Map.empty)
  }

  property("the certificate of the parent's votes certifies the parent's announcement") {
    forAll(StateGen.praosState, StateGen.announcedBy) { (praos, announced) =>
      val (s, _) = addAll(Seq(0, 1, 2, 3).map(vote(_, announcing)))
      val cert = s.certificate(announcing).get
      val tip = TipCommittee(committee, quorum)
      val parent = ChainDepState.Praos2(Praos2.State(praos, Some(announced)))
      LeiosCertification.check(parent, Some(announcing.bytes), Some(tip), cert) match
        case Right(Right(certified)) =>
          assertEquals(certified.rbHash, announcing)
          // assembled when the tally first reached the quorum, by the first three votes
          assertEquals(certified.weight, Weight(Rational(3, 4)))
          assertEquals(Certificate.decode(cert.encode), Right(cert))
        case other => fail(s"not certified: $other")
    }
  }

  test("a seat counted under one committee and keyless under the next is aggregated, as there") {
    // seats 0 and 1 counted under the committee; seat 2 then arrives under a committee in which
    // seat 0 has lost its key: aggregateLeiosCert range-checks the seats only
    val (two, _) = addAll(Seq(0, 1).map(vote(_, announcing)))
    val changed = right(
      Committee.honoured(committee.seats.updated(0, committee.seats(0).copy(key = None)))
    )
    val v = vote(2, announcing)
    val weight = right(right(VoteInvalid.validate(changed, v)))
    two.add(v, weight, changed, quorum) match
      case (after, AddVoteResult.Added(tally, Some(cert)), None) =>
        assertEquals(tally.tally, quorum)
        assertEquals(cert.signers.members(seats).map(_.map(_.index)), Some(Vector(0, 1, 2)))
        assertEquals(after.certificate(announcing), Some(cert))
      case other => fail(s"not certified: $other")
  }

  test("a seat counted under one committee and past the end of the next fails the certificate") {
    // the vote is kept and relayed, the failure told, and the next vote tries again
    // (ouroboros-consensus a65b396b `Ouroboros/Consensus/Leios/VoteState.hs:256-278`)
    val (two, _) = addAll(Seq(0, 4).map(vote(_, announcing)))
    val smaller = right(Committee.honoured(committee.seats.take(4)))
    val v = vote(1, announcing)
    two.add(v, Weight(Rational(1, 2)), smaller, quorum) match
      case (after, AddVoteResult.Added(tally, None), Some(defect)) =>
        assert(defect match
          case VoteAggregationDefect(_, BlsError.SignerNotInCommittee(_)) => true
          case _                                                          => false)
        assertEquals(tally.tally, Weight(Rational(13, 16)))
        assert(after.seen(v))
        assertEquals(after.certificate(announcing), None)
        // the next vote at or above the quorum, under the full committee, assembles it
        val w = right(right(VoteInvalid.validate(committee, vote(2, announcing))))
        after.add(vote(2, announcing), w, committee, quorum) match
          case (_, AddVoteResult.Added(_, Some(_)), None) => ()
          case other                                      => fail(s"not certified: $other")
      case other => fail(s"expected the vote kept and the certificate failed: $other")
  }

  test("a seat's vote counted in an election is known for every announcing block of it") {
    // `hasSeenVote` and `recordVote`'s check again (ouroboros-consensus a65b396b
    // `Ouroboros/Consensus/Leios/VoteState.hs:152-167, 221-224`)
    val election = xyz.kd5ujc.scarab.protocol.LeiosWord.Word64.fromUnsigned(5L)
    val other = xyz.kd5ujc.scarab.protocol.LeiosWord.Word64.fromUnsigned(6L)
    val weight = Weight(Rational(1, 4))
    val (counted, first, _) =
      LeiosVoteState.empty.add(vote(0, rbHash(1)), weight, committee, quorum, Some(election))
    assert(first match
      case AddVoteResult.Added(_, _) => true
      case _                         => false)
    assert(counted.seenIn(election, vote(0, rbHash(2))))
    assert(!counted.seenIn(other, vote(0, rbHash(2))))
    assert(!counted.seenIn(election, vote(1, rbHash(2))))
    assertEquals(
      counted.add(vote(0, rbHash(2)), weight, committee, quorum, Some(election))._2,
      AddVoteResult.AlreadyKnown
    )
    // a vote added without its election is known for its own block only
    val (own, _, _) = LeiosVoteState.empty.add(vote(0, rbHash(1)), weight, committee, quorum)
    assert(own.seenIn(election, vote(0, rbHash(1))))
    assert(!own.seenIn(election, vote(0, rbHash(2))))
  }

  // ---- the deadline pruner and the certificates (ouroboros-consensus a65b396b
  // `Ouroboros/Consensus/Leios/VoteState.hs:346-361, 402-465`) ----------------------------------

  private val slot5 = xyz.kd5ujc.scarab.protocol.LeiosWord.Word64.fromUnsigned(5L)
  private val slot6 = xyz.kd5ujc.scarab.protocol.LeiosWord.Word64.fromUnsigned(6L)

  /** `v` validated and added as a vote of election `e` relayed until `until`. */
  private def addIn(
      s: LeiosVoteState,
      v: Vote,
      e: xyz.kd5ujc.scarab.protocol.LeiosWord.Word64,
      until: BigInt
  ): (LeiosVoteState, AddVoteResult) =
    val weight = right(VoteInvalid.validate(committee, v)).fold(r => fail(r.toString), identity)
    s.add(v, weight, committee, quorum, Some(e), Some(until)) match
      case (next, result, None) => (next, result)
      case (_, _, Some(defect)) => fail(s"no certificate: $defect")

  test(
    "a quorum's certificate is assembled apart from its votes, and kept though they are pruned"
  ) {
    // `addVote` aggregates outside the transaction that recorded the vote (`VoteState.hs:257-295` at
    // ouroboros-consensus ee9649b0): what is pruned meanwhile takes neither the vote nor the certificate
    val (short, _) = Seq(0, 1, 3).foldLeft((LeiosVoteState.empty, AddVoteResult.NoCommittee)) {
      case ((s, _), i) => addIn(s, vote(i, announcing), slot5, 100)
    }
    val last = vote(2, announcing)
    val weight = right(VoteInvalid.validate(committee, last)).fold(r => fail(r.toString), identity)
    val (counted, result, reached) =
      short.record(last, weight, committee, quorum, Some(slot5), Some(100))
    assert(result match
      case AddVoteResult.Added(_, None) => true
      case _                            => false)
    assertEquals(counted.certificate(announcing), None)
    val votes = reached.getOrElse(fail("no quorum"))
    val cert = votes.certificate.fold(e => fail(e.toString), identity)
    val (certified, fresh) = counted.prunedVotes(101).certified(votes, cert)
    assert(fresh)
    assertEquals(certified.certificate(announcing), Some(cert))
    assertEquals(certified.certified(votes, cert), (certified, false))
  }

  test("a vote is recorded until the votes are pruned past its deadline, at its deadline still") {
    val pruned = LeiosVoteState.empty.prunedVotes(100)
    // its deadline at the pruning: recorded (`voteValidUntil < votesPrunedAt`)
    assert(addIn(pruned, vote(0, announcing), slot5, 100)._2 match
      case AddVoteResult.Added(_, _) => true
      case _                         => false)
    // its deadline before it: too late, whatever else
    assertEquals(addIn(pruned, vote(0, announcing), slot5, 99)._2, AddVoteResult.ArrivedTooLate)
    // a pruning at or before the last one forgets nothing
    assertEquals(pruned.prunedVotes(100), pruned)
    assertEquals(pruned.prunedVotes(50), pruned)
  }

  test("pruning forgets the votes of the elections past their deadline, not the others'") {
    val a = rbHash(31)
    val b = rbHash(32)
    val (s1, _) = addIn(LeiosVoteState.empty, vote(0, a), slot5, 100)
    val (s2, _) = addIn(s1, vote(1, b), slot6, 200)
    val pruned = s2.prunedVotes(150)
    assertEquals(pruned.voters(a), Map.empty)
    assertEquals(pruned.voters(b).keySet, Set(seat(1)))
    // the vote of the forgotten election comes again: too late, not counted anew
    assertEquals(addIn(pruned, vote(0, a), slot5, 100)._2, AddVoteResult.ArrivedTooLate)
  }

  test("a tally is kept until its deadline however many announcements are voted for meanwhile") {
    // `recordVote` and `pruneVotes` (ouroboros-consensus a65b396b
    // `Ouroboros/Consensus/Leios/VoteState.hs:346-424`): no count bounds the votes with a deadline
    val (short, _) = Seq(0, 1, 3).foldLeft((LeiosVoteState.empty, AddVoteResult.NoCommittee)) {
      case ((s, _), i) => addIn(s, vote(i, announcing), slot5, 100)
    }
    // 5/8, one vote short of the quorum (3/4), then more announcements voted for than the window
    val crowded = (1 to LeiosVoteState.Window + 1).foldLeft(short)((s, i) =>
      addIn(
        s,
        vote(4, rbHash(300 + i)),
        xyz.kd5ujc.scarab.protocol.LeiosWord.Word64.fromUnsigned(1000L + i),
        10000
      )._1
    )
    assertEquals(crowded.voters(announcing).keySet, Set(seat(0), seat(1), seat(3)))
    // a copy of a seat's vote is still known, and the next seat's completes the quorum
    assertEquals(addIn(crowded, vote(0, announcing), slot5, 100)._2, AddVoteResult.AlreadyKnown)
    addIn(crowded, vote(2, announcing), slot5, 100) match
      case (after, AddVoteResult.Added(tally, Some(cert))) =>
        assertEquals(tally.tally, Weight(Rational(7, 8)))
        assertEquals(after.certificate(announcing), Some(cert))
      case other => fail(s"not the quorum: $other")
  }

  test(
    "the certificate is told once, when recorded, and outlives its votes until the immutable tip"
  ) {
    val results = Seq(0, 1, 2, 3).scanLeft((LeiosVoteState.empty, AddVoteResult.NoCommittee)) {
      case ((s, _), i) => addIn(s, vote(i, announcing), slot5, 100)
    }
    val counted = results.last._1
    val cert = counted.certificate(announcing)
    assert(cert.isDefined)
    // told by the vote that reached the quorum (3/4, the third), not by the one after it
    assertEquals(
      results.drop(1).map(_._2).map {
        case AddVoteResult.Added(_, c) => c.isDefined
        case _                         => false
      },
      Seq(false, false, true, false)
    )
    val after = addIn(counted, vote(4, announcing), slot5, 100)._2
    assert(after match
      case AddVoteResult.Added(_, None) => true
      case _                            => false)
    // the votes forgotten past their deadline: the certificate stays
    val pruned = counted.prunedVotes(101)
    assertEquals(pruned.voters(announcing), Map.empty)
    assertEquals(pruned.certificate(announcing), cert)
    // kept while its election slot is not below the immutable tip, forgotten after; a quorum
    // reached below the pruned slot records and tells none
    assertEquals(pruned.prunedCertificates(slot5).certificate(announcing), cert)
    assertEquals(pruned.prunedCertificates(slot6).certificate(announcing), None)
    // the vote that reaches the quorum (the third) records and tells none
    val late = Seq(0, 1, 2).foldLeft(
      (LeiosVoteState.empty.prunedCertificates(slot6), AddVoteResult.NoCommittee)
    ) { case ((s, _), i) => addIn(s, vote(i, announcing), slot5, 100) }
    assertEquals(late._1.certificate(announcing), None)
    late._2 match
      case AddVoteResult.Added(tally, None) => assertEquals(tally.tally, quorum)
      case other                            => fail(s"not the quorum told of none: $other")
  }

  test("a tally a vote with a deadline counted for leaves the window, whatever votes follow") {
    // a seat's vote without a deadline, then another's with one: the tally stays past the window
    // of votes without a deadline until the pruning passes the deadline
    val (first, _) = add(LeiosVoteState.empty, vote(0, announcing))
    val (both, _) = addIn(first, vote(1, announcing), slot5, 100)
    val crowded =
      (1 to LeiosVoteState.Window + 1).foldLeft(both)((s, i) => add(s, vote(4, rbHash(300 + i)))._1)
    assertEquals(crowded.voters(announcing).keySet, Set(seat(0), seat(1)))
    assertEquals(add(crowded, vote(0, announcing))._2, AddVoteResult.AlreadyKnown)
  }
