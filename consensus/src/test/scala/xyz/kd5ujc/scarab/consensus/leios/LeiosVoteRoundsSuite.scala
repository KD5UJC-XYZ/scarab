// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios

import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.crypto.bls.{Committee, RbHash, Seat, Weight}
import xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.{key, rbHash, right}
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint}
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word32, Word64}

/** The keeper's vote rounds and the announcements the voter reads, as rc-2026w49 keeps them
  * (ouroboros-consensus a65b396b `Ouroboros/Consensus/Leios/Voting.hs:233-330, 381-389, 548-560`,
  * `Ouroboros/Consensus/Leios/AnnounceState.hs:112-201`): each reason the node does not vote, on
  * both sides of its boundary.
  */
class LeiosVoteRoundsSuite extends munit.FunSuite:
  private lazy val keys = Vector.tabulate(2)(i => key(710 + i))
  private lazy val ours = right(VotingKey.of(keys(0)._1))
  private lazy val stranger = right(VotingKey.of(keys(1)._1))

  /** One seat, the first key's. */
  private lazy val committee = TipCommittee(
    right(Committee.honoured(Vector(Seat(Weight(Rational(1, 1)), Some(keys(0)._2))))),
    Weight(Rational(3, 4))
  )

  /** The testnet's periods, in milliseconds: `L_hdr` 1000, `L_vote` 4000, `L_diff` 7000. */
  private val periods = LeiosPeriods(Word32.wrap(1000L), Word32.wrap(4000L), Word32.wrap(7000L))
  private val picosPerMilli = LeiosVoteCheck.PicosPerMilli
  private val onset = BigInt(1_000_000) * picosPerMilli
  private lazy val view = VoterElection(committee, periods, onset)
  private lazy val election =
    Election.seated(Vector(ours), Some(view)).fold(r => fail(r.toString), identity)

  private def point(slot: Long, eb: Int = 4): EbPoint =
    EbPoint(Word64.fromUnsigned(slot), EbHash.fromBytes(rbHash(eb).bytes))
  private val announcing: RbHash = rbHash(3)
  private val other: RbHash = rbHash(5)

  private def elId(slot: Long, pool: Int): ElId =
    ElId(Word64.fromUnsigned(slot), Bytes(Vector.fill(28)(pool.toByte)))

  test("the election: its window opens 3 L_hdr after the onset and its vote ends L_vote later") {
    assertEquals(election.window.fromPicos, onset + 3000 * picosPerMilli)
    assertEquals(election.endsPicos, onset + 7000 * picosPerMilli)
    assertEquals(election.window.untilPicos, onset + 14000 * picosPerMilli)
    assertEquals(election.lHdr, 1.second)
  }

  test("seatedElection: no Leios view is NoLeiosLedgerView, no seat NotOnCommittee, else seated") {
    assertEquals(Election.seated(Vector(ours), None), Left(LeiosNotVotedReason.NoLeiosLedgerView))
    assertEquals(
      Election.seated(Vector(stranger), Some(view)),
      Left(LeiosNotVotedReason.NotOnCommittee)
    )
    assertEquals(Election.seated(Vector(stranger, ours), Some(view)).map(_.seats.length), Right(1))
  }

  test("AnnouncedLate past L_hdr, and not at it; Equivocated after that, and not without") {
    assertEquals(LeiosVoteRounds.announcementCheck(1.second, 1.second, false), None)
    assertEquals(
      LeiosVoteRounds.announcementCheck(1.second + 1.nano, 1.second, false),
      Some(LeiosNotVotedReason.AnnouncedLate(1.second + 1.nano))
    )
    assertEquals(
      LeiosVoteRounds.announcementCheck(1.second, 1.second, true),
      Some(LeiosNotVotedReason.Equivocated)
    )
    // late comes first, as `voteIn` checks the age first
    assertEquals(
      LeiosVoteRounds.announcementCheck(2.seconds, 1.second, true),
      Some(LeiosNotVotedReason.AnnouncedLate(2.seconds))
    )
  }

  test("the announce state: the first acceptance kept, its age from the onset, its equivocation") {
    val first = AcceptedAnnouncement(elId(100, 1), announcing, onset + 500 * picosPerMilli)
    val st = LeiosAnnounceState.empty
      .accept(first)
      .accept(first.copy(acceptedAtPicos = onset + 900 * picosPerMilli))
    assertEquals(st.acceptedAge(announcing, onset), Some(500.millis))
    assertEquals(st.acceptedAge(other, onset), None)
    assertEquals(st.isAccepted(announcing), true)
    assert(!st.isEquivocated(announcing), "one announcement of the election")
    // another issuer's announcement in the same slot is another election
    val elsewhere = st.accept(AcceptedAnnouncement(elId(100, 2), other, onset))
    assert(!elsewhere.isEquivocated(announcing), "another election")
    // a second of the same election equivocates both
    val equivocated = st.accept(AcceptedAnnouncement(elId(100, 1), other, onset))
    assert(equivocated.isEquivocated(announcing) && equivocated.isEquivocated(other))
    assert(!equivocated.isEquivocated(rbHash(9)), "an announcement not accepted is not")
    // pruned below the immutable tip's slot, its own kept; one of an election pruned already is
    // not accepted again, as `onValidAnnouncement` refuses it
    assertEquals(equivocated.pruned(Word64.fromUnsigned(100)).accepted.size, 2)
    val gone = equivocated.pruned(Word64.fromUnsigned(101))
    assertEquals(gone.accepted.size, 0)
    assertEquals(gone.accept(first).isAccepted(announcing), false)
    assertEquals(gone.pruned(Word64.fromUnsigned(50)).prunedTo.toBigInt, BigInt(101))
  }

  test("wanted: the tip's round, if kept, not concluded, and not below the floor") {
    val p = point(100)
    val kept = LeiosVoteRounds.empty.acquired(p, election, closed = false)
    assertEquals(kept.wanted(Some(p -> announcing)).map(_.key), Some(p -> announcing))
    assertEquals(kept.wanted(None), None)
    assertEquals(LeiosVoteRounds.empty.wanted(Some(p -> announcing)), None)
    assertEquals(kept.concluded(p, voted = false).wanted(Some(p -> announcing)), None)
    // at the floor it is current, below it not
    assertEquals(
      kept.copy(floor = Word64.fromUnsigned(100)).wanted(Some(p -> announcing)).map(_.key),
      Some(p -> announcing)
    )
    assertEquals(kept.copy(floor = Word64.fromUnsigned(101)).wanted(Some(p -> announcing)), None)
  }

  test("the floor: raised past a voted round's slot, not by one not voted in; by a current round") {
    val p = point(100)
    val kept = LeiosVoteRounds.empty.acquired(p, election, closed = false)
    assertEquals(kept.concluded(p, voted = true).floor.toBigInt, BigInt(101))
    assertEquals(kept.concluded(p, voted = false).floor.toBigInt, BigInt(0))
    val current = kept.wanted(Some(p -> announcing))
    assertEquals(kept.changedTo(current).floor.toBigInt, BigInt(100))
    assertEquals(kept.changedTo(None).floor.toBigInt, BigInt(0))
    // the floor never decreases
    assertEquals(
      kept.copy(floor = Word64.fromUnsigned(200)).changedTo(current).floor.toBigInt,
      BigInt(200)
    )
  }

  test("endedReason: Superseded below the floor, TipDoesNotAnnounce, NotAccepted, else TooLate") {
    val p = point(100)
    val kept = LeiosVoteRounds.empty.acquired(p, election, closed = true)
    val accepted = (rb: RbHash) => rb == announcing
    val nothing = (_: RbHash) => false
    assertEquals(
      kept.copy(floor = Word64.fromUnsigned(101)).endedReason(p, Some(announcing), accepted),
      LeiosNotVotedReason.Superseded(Word64.fromUnsigned(101))
    )
    assertEquals(
      kept.copy(floor = Word64.fromUnsigned(100)).endedReason(p, Some(announcing), accepted),
      LeiosNotVotedReason.TooLate
    )
    assertEquals(kept.endedReason(p, None, accepted), LeiosNotVotedReason.TipDoesNotAnnounce)
    assertEquals(kept.endedReason(p, Some(announcing), nothing), LeiosNotVotedReason.NotAccepted)
  }

  test("a closed round is the one ended, and gone once removed") {
    val p = point(100)
    val q = point(101, 6)
    val two = LeiosVoteRounds.empty
      .acquired(p, election, closed = false)
      .acquired(q, election, closed = false)
    assertEquals(two.ended, None)
    assertEquals(two.closing(q).ended.map(_._1), Some(q))
    assertEquals(two.closing(q).removed(q).has(q), false)
    // a closed round is never wanted, even before it is ended
    assertEquals(two.closing(q).wanted(Some(q -> announcing)), None)
    // closing a round not kept changes nothing
    assertEquals(two.closing(point(7)), two)
  }
