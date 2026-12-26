// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.Id
import cats.effect.IO
import cats.effect.testkit.TestControl
import java.nio.file.{Files, Path}
import java.time.Instant
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.consensus.{Anchor, BlockRef, HeaderRules}
import xyz.kd5ujc.scarab.consensus.leios.{
  AcceptedVote,
  LeiosCertification,
  LeiosNotifyPeerState,
  LeiosPeriods,
  LeiosVoteCheck,
  TipCommittee,
  VoteElection,
  VoteWindow
}
import xyz.kd5ujc.scarab.consensus.state.MirrorState
import xyz.kd5ujc.scarab.crypto.bls.{Committee, RbHash, Seat, SeatId, Vote, Weight}
import xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.{key, right}
import xyz.kd5ujc.scarab.ledger.{Block, LeiosHeader, LeiosNotifyFault}
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.node.read.ChainRead.given
import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word32, Word64}

/** The clock and the slots of `checkLeiosVotes` against the reference's (ouroboros-consensus
  * a65b396b `Ouroboros/Consensus/MiniProtocol/LeiosNotify/Client/State.hs:474-516` and
  * `Ouroboros/Consensus/Network/NodeToNode/LeiosNotify.hs:157-161`), on the reference cluster's
  * chain of `fixtures/dijkstra-devnet` (provenance in its README), which forks into Dijkstra at
  * slot 200: the immutable tip is the state after the last Conway block, slot 199. The reference
  * reads `now` from its system time and a slot's onset from the immutable ledger's era history
  * (`slotToWallclock` of `hardForkSummary`), both since the system start; the node reads both since
  * the Unix epoch ([[LeiosImmutableTip.slotOnset]] of the immutable anchor, the client's
  * [[SlotClock]]), which every comparison of the two leaves as it is. The election is the ledger
  * view forecast from the immutable tip (`forecastFor`), never the selection's.
  */
class LeiosVoteElectionsSuite extends FailsOnUncaught:
  private val devnet = Path.of("fixtures", "dijkstra-devnet")
  private val setup = RecordedLeiosSetup
    .fromConfigFile(devnet.resolve("genesis/config.json"))
    .fold(e => fail(e.message), identity)
  private val praos = setup.praos.copy(forks = setup.praos.forks.copy(maxMajorProtVer = 12))
  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.message), identity)

  private val blocks = Files
    .readAllLines(devnet.resolve("blocks.tsv"))
    .asScala
    .toVector
    .filter(l => l.nonEmpty && !l.startsWith("tag"))
    .map(_.split('\t'))
    .map { r =>
      val raw = hex(r(4))
      (
        r(0),
        Block.decode(raw, setup.geometry.byron.epochSlots).fold(e => fail(e.message), identity),
        raw
      )
    }

  /** The state after the last Conway block, slot 199, and its tip. */
  private lazy val immutable: Anchor[MirrorState] =
    val conway = blocks.filter(_._1 == "7")
    val state = conway.foldLeft(setup.mirrorStart) { case (state, (_, block, raw)) =>
      MirrorSteps
        .block(setup, state, block.header, raw, Some(praos))
        .fold(f => fail(s"block ${block.header.blockNo} refused: ${f.reason}"), identity)
    }
    val last = conway.last._2.header
    Anchor(Some(BlockRef(last.slot, last.hash, last.blockNo)), state)

  private lazy val dijkstra: LeiosHeader = blocks
    .find(_._1 == "8")
    .flatMap(b => LeiosChainSync.leiosHeader(b._2.header))
    .getOrElse(fail("no Leios header"))

  private lazy val rules =
    given HeaderTimeRead[MirrorState] = HeaderTimeRead.mirror(setup.byronHistory)
    NodeHeaderRules[MirrorState](praos, setup.globals.copy(referenceBuild = ReferenceBuild.Leios))

  private def w64(n: Long): Word64 = Word64.fromUnsigned(n)

  /** `slotToWallclock` of the cluster's genesis: 0.1 s a slot from 2026-11-04T21:52:02Z. */
  private val systemStart = Instant.parse("2026-11-04T21:52:02Z")
  private def onsetOf(slot: Long): BigInt =
    LeiosNotifyHandling.picos(systemStart) + BigInt(slot) * BigInt(10).pow(11)

  private lazy val views =
    rules.leiosViews.getOrElse(fail("the Leios build forecasts Leios views"))

  private def onsetRead(slot: Long): HeaderRules.TimeForecast =
    rules.slotOnset(immutable.state, immutable.block, BigInt(slot))

  private def electionRead(slot: Long): LeiosVoteElections.Read =
    LeiosVoteElections.seat[Id](
      LeiosVoteElections.ofView(views(immutable.state, immutable.block, BigInt(slot))),
      (c, q) => LeiosCertification.tipCommittee(c, q)
    )

  /** The immutable tip as the client reads it ([[LeiosNotifyHandling]]): a slot's onset, none past
    * the horizon, and its election, seated.
    */
  private lazy val immutableTip: LeiosVoteCheck.ImmutableTip[Id, TipCommittee] =
    new LeiosVoteCheck.ImmutableTip[Id, TipCommittee]:
      val slot = immutable.block.map(b => Word64.clamped(b.slot))
      def onset(at: Word64): Option[BigInt] = onsetRead(at.toBigInt.toLong) match
        case HeaderRules.TimeForecast.Known(p) => Some(p)
        case _                                 => None
      def election(at: Word64): VoteElection[TipCommittee] =
        electionRead(at.toBigInt.toLong).fold(d => fail(s"the election is unread: $d"), identity)
      // no pool of this chain has a seat, and these cases are about the slot and the clock: the
      // vote's seat is the one seat of a committee
      def seats(committee: TipCommittee) = oneSeat

  private lazy val oneSeat: Committee =
    right(Committee.honoured(Vector(Seat(Weight.zero, None))))

  private val periods = LeiosPeriods(Word32.wrap(1000L), Word32.wrap(4000L), Word32.wrap(7000L))

  test("a slot's onset is the system start plus its slots, read of the immutable tip") {
    assertEquals(immutable.block.map(_.slot), Some(BigInt(199)))
    assertEquals(dijkstra.slot, BigInt(202))
    assertEquals(onsetRead(202), HeaderRules.TimeForecast.Known(onsetOf(202)))
    assertEquals(onsetRead(150), HeaderRules.TimeForecast.Known(onsetOf(150)))
  }

  test("past the era history's horizon a slot has no onset") {
    onsetRead(1000000) match
      case HeaderRules.TimeForecast.Unknown(_) => ()
      case other                               => fail(s"expected no onset, got $other")
  }

  test("the offer limit comes from the offered slot's EB references forecast across the fork") {
    val check = rules.announcementRules.getOrElse(fail("the Leios build checks announcements"))
    val tip = LeiosImmutableTip.of(rules, check, views)(immutable.state, immutable.block)
    assertEquals(tip.bodySizeLimit(w64(199)), Right(Some(Word32.wrap(0))))
    assertEquals(tip.bodySizeLimit(w64(202)), Right(Some(Word32.wrap(40000))))
    assertEquals(tip.bodySizeLimit(w64(1000000)), Right(None))
  }

  test("a Dijkstra slot's election has the genesis's periods, committee and quorum") {
    electionRead(202) match
      case Right(VoteElection.Leios(committee, p)) =>
        assertEquals(p, periods)
        assertEquals(committee.threshold, Weight(Rational(3, 4)))
      case other => fail(s"expected a Leios election, got $other")
  }

  test("the election's committee is the one the ledger seats in its epoch, seat for seat") {
    // the view forecast from the Conway tip across the fork (`forecastFor`) against the ledger
    // state after the chain's first Dijkstra block, of the same epoch (`committeeBasis`)
    val (_, first, raw) = blocks.find(_._1 == "8").getOrElse(fail("no Dijkstra block"))
    val after = MirrorSteps
      .block(setup, immutable.state, first.header, raw, Some(praos))
      .fold(f => fail(s"block ${first.header.blockNo} refused: ${f.reason}"), identity)
    val seated = xyz.kd5ujc.scarab.consensus.state.MirrorStep
      .nesOf(after)
      .map(MirrorDijkstra.committeeBasis) match
      case Some(Right(Some((committee, quorum)))) =>
        LeiosCertification.tipCommittee(committee, quorum).fold(d => fail(d.message), identity)
      case other => fail(s"no committee after the first Dijkstra block: $other")
    def seats(t: TipCommittee) = t.committee.seats.map(s => (s.weight, s.key.map(_.bytes)))
    electionRead(202) match
      case Right(VoteElection.Leios(committee, _)) =>
        // this chain's pools register no voting key before its first Dijkstra epoch, so both seat
        // no one here; the seats of a committee that has them are the vote state's suites' and
        // the live gates'
        assertEquals(seats(committee), seats(seated))
        assertEquals(committee.threshold, seated.threshold)
      case other => fail(s"expected a Leios election, got $other")
  }

  test("the tip's own Conway slot has no Leios, and a slot past the forecast none at all") {
    assertEquals(electionRead(199), Right(VoteElection.WithoutLeios))
    assertEquals(electionRead(1000000), Right(VoteElection.OutsideHorizon))
  }

  private lazy val rb: RbHash = RbHash.fromBytes(dijkstra.hash).getOrElse(fail("not a hash"))
  private lazy val vote: Vote = right(Vote.sign(key(990)._1, right(SeatId.fromInt(0)), rb))
  private def sentAt(slot: Long): LeiosNotifyPeerState =
    LeiosNotifyPeerState.empty.announcedBlock(rb.bytes, w64(slot))

  private def checked(slot: Long, now: BigInt) =
    LeiosVoteCheck
      .check[Id, TipCommittee, Vote](immutableTip, 2.seconds, now, Vector(vote), sentAt(slot))(
        identity
      )

  private def accepted(slot: Long, now: BigInt): AcceptedVote[TipCommittee] =
    checked(slot, now).fold(f => fail(s"refused: ${f.message}"), _._2.head._2)

  test(
    "a vote of the chain's first Dijkstra slot: accepted from voteFrom - 2 s to voteUntil + 60 s"
  ) {
    val onset = onsetOf(202)
    val second = BigInt(10).pow(12)
    val opens = onset + 3 * second - 2 * second
    val closes = onset + 14 * second + 60 * second
    assertEquals(accepted(202, opens).window, VoteWindow(onset + 3 * second, onset + 14 * second))
    accepted(202, closes)
    assertEquals(
      checked(202, opens - 1000).left.toOption,
      Some(LeiosNotifyFault.VoteTooEarly(rb, w64(202), 1.second - 1.nano))
    )
    assertEquals(
      checked(202, closes + 1000).left.toOption,
      Some(LeiosNotifyFault.VoteTooLate(rb, w64(202), 74.seconds + 1.nano))
    )
  }

  test(
    "a vote of a slot behind the immutable tip is too late; one in the tip's slot has no Leios"
  ) {
    val now = onsetOf(202)
    assertEquals(
      checked(150, now).left.toOption,
      Some(LeiosNotifyFault.VoteTooLate(rb, w64(150), 5200.millis))
    )
    assertEquals(
      checked(199, now).left.toOption,
      Some(LeiosNotifyFault.VoteWithoutAnnouncement(rb))
    )
    assertEquals(
      checked(1000000, now).left.toOption,
      Some(LeiosNotifyFault.VoteOutsideHorizon(rb, w64(1000000)))
    )
  }

  test("the elections are kept for one immutable tip, up to the bound, and read again past it") {
    val read: LeiosVoteElections.Read = Right(VoteElection.WithoutLeios)
    val held = LeiosVoteElections.Held(None, Map.empty).kept(Some(w64(10)), w64(12), read)
    assertEquals(held.at(Some(w64(10)), w64(12)), Some(read))
    // another tip, the origin among them, reads again, and keeping its read forgets the old tip's
    assertEquals(held.at(Some(w64(11)), w64(12)), None)
    assertEquals(held.at(None, w64(12)), None)
    assertEquals(held.kept(Some(w64(11)), w64(13), read).at(Some(w64(10)), w64(12)), None)
    // at the bound the slots kept so far are forgotten, the new one kept
    val full = (0 until LeiosVoteElections.Bound).foldLeft(held)((h, i) =>
      h.kept(Some(w64(10)), w64(100L + i), read)
    )
    assertEquals(full.at(Some(w64(10)), w64(12)), None)
    assertEquals(full.at(Some(w64(10)), w64(100L + LeiosVoteElections.Bound - 1)), Some(read))
  }

  test("a vote accepted before its window opens waits until it opens, to the nanosecond up, once") {
    // `addVote`'s wait (ouroboros-consensus a65b396b `Ouroboros/Consensus/Leios/VoteState.hs:231-237`)
    val second = BigInt(10).pow(12)
    val window = VoteWindow(5 * second + 1, 9 * second)
    def waited(received: Instant): IO[FiniteDuration] =
      TestControl.executeEmbed(
        IO.monotonic.flatMap(t0 =>
          LeiosNotifyHandling.awaitWindow[IO](window, received) *> IO.monotonic.map(_ - t0)
        )
      )
    for
      early <- waited(Instant.ofEpochSecond(3))
      within <- waited(Instant.ofEpochSecond(6))
    yield
      assertEquals(early, 2.seconds + 1.nano)
      assertEquals(within, Duration.Zero)
  }
