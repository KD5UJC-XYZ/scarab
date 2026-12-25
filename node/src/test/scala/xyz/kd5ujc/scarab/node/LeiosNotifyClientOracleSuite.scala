// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.data.NonEmptyVector
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.AnnouncingHeader
import xyz.kd5ujc.scarab.crypto.bls.{BlsFixtures, RbHash, SeatId, Vote}
import xyz.kd5ujc.scarab.network.LeiosNotifyServer.Reply
import xyz.kd5ujc.scarab.protocol.{EbPoint, HfcHeader}
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word32, Word64}

import LeiosNotifyClientOracle.{Arrival, PeerState, Violation}
import LeiosSyntheticHeaders.{Announced, announcing, ebHash, header, tagged}

/** The model of an rc-2026w49 LeiosNotify client's checks ([[LeiosNotifyClientOracle]]) refuses
  * each reply the reference refuses, at the reference's bounds, and takes the reply just inside
  * each (ouroboros-consensus a65b396b
  * `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/LeiosNotify/Client/State.hs`,
  * `Client/Announcements.hs`, `Client/Announcements/Validation.hs`). Slots are one second from the
  * Unix epoch; the peer's immutable tip is at slot 1,000 and forecasts up to slot 7,480.
  */
class LeiosNotifyClientOracleSuite extends FunSuite:
  private val Picos = BigInt(10).pow(12)
  private val ImmTip = BigInt(1000)

  /** A reply arriving at slot `at` 's onset plus `extra` picoseconds. */
  private def arrival(at: BigInt, extra: BigInt = 0, immTip: BigInt = ImmTip): Arrival =
    Arrival(
      at * Picos + extra,
      immTip,
      immTip + 6480,
      _ * Picos,
      _ => Some(BigInt(512000)),
      slot => ((slot + 3) * Picos, (slot + 14) * Picos),
      2 * Picos
    )

  private val a = Announced(1, 1200, 0, 10, 4000)
  private val equivocation = Announced(2, 1200, 0, 11, 4000)
  private val third = Announced(3, 1200, 0, 12, 4000)
  private val table: Map[Bytes, AnnouncingHeader] =
    Vector(a, equivocation, third).map(x => header(x).raw -> announcing(x)).toMap
  private val judge = LeiosNotifyClientOracle.judge(table.get)

  private def announcement(x: Announced): Reply =
    Reply.Announcement(HfcHeader.Dijkstra(header(x).raw))
  private def point(x: Announced): EbPoint = EbPoint(Word64.clamped(x.slot), ebHash(x.eb))
  private def offer(x: Announced, size: Long): Reply =
    Reply.BlockOffer(point(x), Word32.wrap(size))

  private val vote: Vote = BlsFixtures.right(
    Vote.sign(
      BlsFixtures.key(966)._1,
      BlsFixtures.right(SeatId.fromInt(1)),
      RbHash.fromBytes(tagged(0x20, a.id)).getOrElse(fail("not 32 bytes"))
    )
  )

  /** The replies in turn, each at its arrival; the state they leave, or the first refusal. */
  private def run(replies: (Reply, Arrival)*): Either[Violation, PeerState] =
    replies.foldLeft[Either[Violation, PeerState]](Right(PeerState.empty))((st, r) =>
      st.flatMap(judge(_, r._1, r._2))
    )

  private def refusal(replies: (Reply, Arrival)*): Option[Violation] = run(replies*).left.toOption

  private val announced = announcement(a) -> arrival(1201)

  test(
    "an election is announced at most twice, each announcement once (Announcements.hs:123-144)"
  ) {
    assert(run(announced, announcement(equivocation) -> arrival(1201)).isRight)
    assertEquals(
      refusal(announced, announcement(a) -> arrival(1202)),
      Some(Violation.AnnouncementRepeat(announcing(a).fields.election))
    )
    assertEquals(
      refusal(
        announced,
        announcement(equivocation) -> arrival(1201),
        announcement(third) -> arrival(1201)
      ),
      Some(Violation.AnnouncementThird(announcing(a).fields.election))
    )
    // a header that carries no announcement
    assertEquals(
      refusal(Reply.Announcement(HfcHeader.Dijkstra(Bytes(Vector(1, 2, 3)))) -> arrival(1201)),
      Some(Violation.AnnouncementMissing)
    )
  }

  test(
    "an announcement up to maxAnnouncementAgeRecv old is taken, older refused (Validation.hs:335-338)"
  ) {
    assert(run(announcement(a) -> arrival(1800)).isRight)
    assertEquals(
      refusal(announcement(a) -> arrival(1800, 1)),
      Some(Violation.AnnouncementTooOld(announcing(a).fields.election, 600 * Picos + 1))
    )
  }

  test(
    "an announcement before the immutable tip, beyond its horizon or in the far future is refused"
  ) {
    // `SlotBeforeImmutableTip` and `OutsideHorizon` (Validation.hs:254-263 at a65b396b), the
    // in-future check (`:319-331`)
    assertEquals(
      refusal(announcement(a) -> arrival(1201, immTip = 1201)),
      Some(Violation.AnnouncementSlotBeforeImmutableTip(announcing(a).fields.election))
    )
    assert(run(announcement(a) -> arrival(1201, immTip = 1200)).isRight)
    assertEquals(
      refusal(announcement(a) -> arrival(1201, immTip = 1200 - 6480)),
      Some(Violation.AnnouncementOutsideHorizon(announcing(a).fields.election))
    )
    assert(run(announcement(a) -> arrival(1198)).isRight)
    assertEquals(
      refusal(announcement(a) -> arrival(1198, -1)),
      Some(Violation.AnnouncementFarFuture(announcing(a).fields.election))
    )
  }

  test(
    "a body offer follows its announcement once, at a size within the ledger's bound (State.hs:224-250)"
  ) {
    assert(run(announced, offer(a, 512000) -> arrival(1202)).isRight)
    assertEquals(
      refusal(offer(a, 4000) -> arrival(1202)),
      Some(Violation.BlockOfferWithoutAnnouncement(point(a)))
    )
    assertEquals(
      refusal(announced, offer(a, 4000) -> arrival(1202), offer(a, 4000) -> arrival(1203)),
      Some(Violation.RepeatedBlockOffer(point(a)))
    )
    assertEquals(
      refusal(announced, offer(a, 0) -> arrival(1202)),
      Some(Violation.BlockOfferBadSize(point(a), 0, 512000))
    )
    assertEquals(
      refusal(announced, offer(a, 512001) -> arrival(1202)),
      Some(Violation.BlockOfferBadSize(point(a), 512001, 512000))
    )
  }

  test(
    "an offer below the slot the peer's state was pruned to is refused (State.hs:195-205, 235-236)"
  ) {
    // the immutable tip passed the announcement's slot: the state is pruned, and the offer too old
    assertEquals(
      refusal(announced, offer(a, 4000) -> arrival(1900, immTip = 1201)),
      Some(Violation.OfferTooOld(point(a), 1201))
    )
    assertEquals(
      refusal(announced, Reply.BlockTxsOffer(point(a)) -> arrival(1900, immTip = 1201)),
      Some(Violation.OfferTooOld(point(a), 1201))
    )
    assert(run(announced, offer(a, 4000) -> arrival(1900, immTip = 1200)).isRight)
  }

  test(
    "a closure offer follows its announcement once, independent of the body's (State.hs:258-270)"
  ) {
    assert(run(announced, Reply.BlockTxsOffer(point(a)) -> arrival(1202)).isRight)
    assertEquals(
      refusal(Reply.BlockTxsOffer(point(a)) -> arrival(1202)),
      Some(Violation.ClosureOfferWithoutAnnouncement(point(a)))
    )
    assertEquals(
      refusal(
        announced,
        Reply.BlockTxsOffer(point(a)) -> arrival(1202),
        Reply.BlockTxsOffer(point(a)) -> arrival(1202)
      ),
      Some(Violation.RepeatedClosureOffer(point(a)))
    )
  }

  test(
    "a vote is for an announcing block the peer sent, once per seat, within its window (State.hs:471-516)"
  ) {
    val rb = vote.announcingRbHash.bytes
    val votes = Reply.Votes(NonEmptyVector.one(vote))
    assertEquals(refusal(votes -> arrival(1205)), Some(Violation.VoteWithoutAnnouncement(rb)))
    assert(run(announced, votes -> arrival(1205)).isRight)
    assertEquals(
      refusal(announced, votes -> arrival(1205), votes -> arrival(1206)),
      Some(Violation.RepeatedVote(1200, 1))
    )
    // the window opens 3 s after the slot began, less the 2 s skew, and closes 14 s after, plus
    // the 60 s of `voteLateGrace`
    assert(run(announced, votes -> arrival(1201)).isRight)
    assertEquals(
      refusal(announced, votes -> arrival(1201, -1)),
      Some(Violation.VoteTooEarly(rb, 1200))
    )
    assert(run(announced, votes -> arrival(1274)).isRight)
    assertEquals(
      refusal(announced, votes -> arrival(1274, 1)),
      Some(Violation.VoteTooLate(rb, 1200))
    )
  }
