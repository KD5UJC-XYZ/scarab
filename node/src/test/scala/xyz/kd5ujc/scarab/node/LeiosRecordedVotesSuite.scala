// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.Id
import java.nio.file.{Files, Path}
import java.time.Instant
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.{
  LeiosNotifyPeerState,
  LeiosPeriods,
  LeiosVoteCheck,
  VoteElection
}
import xyz.kd5ujc.scarab.crypto.bls.{Committee, RbHash, Seat, SeatId, Vote, Weight}
import xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.{key, right}
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word32, Word64}

/** The negative space of `checkLeiosVotes` (ouroboros-consensus a65b396b
  * `Ouroboros/Consensus/MiniProtocol/LeiosNotify/Client/State.hs:449-525`): every vote an
  * rc-2026w49 reference node accepted and counted in a recorded devnet run
  * (`fixtures/leios/votes-w49`, provenance in its README) passes the node's check, from the same
  * peer in the same order, with the node's skew of 2 s, at the instant the reference traced it, and
  * arrived by its deadline, so that the node's `addVote` would not call it late
  * (`VoteState.hs:247`). The trace comes after the reference's own check and its wait for the
  * window, so its instant is no earlier than the vote's arrival: a vote the node took at that
  * instant it takes at its arrival too, unless it came more than the skew before its window opened,
  * which the reference refuses as well. The signatures are not in the trace; the votes carry a
  * throwaway key's, which the check does not read.
  */
class LeiosRecordedVotesSuite extends FailsOnUncaught:
  private val corpus = Path.of("fixtures", "leios", "votes-w49", "accepted.jsonl")

  private val lines = Files.readAllLines(corpus).asScala.toVector.filter(_.nonEmpty)
  private def parsed(line: String): io.circe.ACursor =
    io.circe.parser.parse(line).fold(e => fail(e.message), identity).hcursor
  private def field[A: io.circe.Decoder](c: io.circe.ACursor, name: String): A =
    c.get[A](name).fold(e => fail(s"$name: ${e.message}"), identity)

  private val cluster = parsed(lines.head).downField("cluster")
  private val systemStart = Instant.parse(field[String](cluster, "systemStart"))
  private val slotMillis = field[Long](cluster, "slotLengthMillis")
  private val periods = LeiosPeriods(
    Word32.wrap(field[Long](cluster, "leiosAnnouncementPeriodLength")),
    Word32.wrap(field[Long](cluster, "leiosVotePeriodLength")),
    Word32.wrap(field[Long](cluster, "leiosDiffusionPeriodLength"))
  )

  /** One recorded vote: the counting node, its peer, the vote, its election slot and the instant.
    */
  private final case class Recorded(node: Int, peer: Int, vote: Vote, slot: Word64, at: Instant)

  private lazy val signer = key(991)._1
  private lazy val recorded: Vector[Recorded] = lines.tail.map { line =>
    val c = parsed(line)
    val rb = Bytes
      .fromHex(field[String](c, "rbHash"))
      .toOption
      .flatMap(RbHash.fromBytes)
      .getOrElse(fail(s"not a block hash: $line"))
    val seat = right(SeatId.fromInt(field[Int](c, "seat")))
    Recorded(
      field[Int](c, "node"),
      field[Int](c, "peer"),
      right(Vote.sign(signer, seat, rb)),
      Word64.fromUnsigned(field[Long](c, "slot")),
      Instant.parse(field[String](c, "at"))
    )
  }

  /** `slotToWallclock` of the cluster's genesis. */
  private def onsetOf(slot: Word64): BigInt =
    LeiosNotifyHandling.picos(systemStart) + slot.toBigInt * BigInt(
      slotMillis
    ) * LeiosVoteCheck.PicosPerMilli

  /** The immutable tip of a cluster in Dijkstra from its first epoch, at the origin: every slot
    * placed and forecast, with Leios.
    */
  private val tip = new LeiosVoteCheck.ImmutableTip[Id, Unit]:
    val slot = None
    def onset(at: Word64): Option[BigInt] = Some(onsetOf(at))
    def election(at: Word64): VoteElection[Unit] = VoteElection.Leios((), periods)
    def seats(committee: Unit): Committee = corpusSeats

  /** Every vote of the corpus was counted, so its seat was in the committee: a seat for each index
    * up to the highest the corpus names.
    */
  private lazy val corpusSeats: Committee =
    val seats = recorded.map(_.vote.voter.index).max + 1
    right(Committee.honoured(Vector.fill(seats)(Seat(Weight.zero, None))))

  test("the corpus holds the votes of every announcement, from more than one peer of each node") {
    assertEquals(recorded.size, 48)
    assert(recorded.groupBy(_.node).values.forall(_.map(_.peer).distinct.sizeIs > 1))
  }

  test("every vote a reference node counted passes the check, peer by peer, in the order it came") {
    recorded.groupBy(r => (r.node, r.peer)).foreach { case (from, votes) =>
      val inOrder = votes.sortBy(_.at)
      // the peer sent every announcing block it voted for before the vote
      val sent = inOrder.foldLeft(LeiosNotifyPeerState.empty)((st, r) =>
        st.announcedBlock(r.vote.announcingRbHash.bytes, r.slot)
      )
      inOrder.foldLeft(sent) { (st, r) =>
        LeiosVoteCheck.check[Id, Unit, Recorded](
          tip,
          HeaderEligibility.DefaultSkew,
          LeiosNotifyHandling.picos(r.at),
          Vector(r),
          st
        )(_.vote) match
          case Right((next, Vector((_, accepted)))) =>
            // not after its deadline: `addVote` would add it, not call it late
            assert(
              LeiosNotifyHandling.picos(r.at) <= accepted.window.untilPicos,
              s"$from: ${r.at} after the deadline of slot ${r.slot.toBigInt}"
            )
            next
          case other => fail(s"$from refused a vote the reference counted: $r -> $other")
      }
    }
  }

  test("each vote came after its window opened less the skew, and well before the grace ran out") {
    val ages =
      recorded.map(r => LeiosVoteCheck.ageOf(LeiosNotifyHandling.picos(r.at), onsetOf(r.slot)))
    val opens = 3 * periods.announcementMillis.toLong
    val closes = opens + periods.voteMillis.toLong + periods.diffusionMillis.toLong
    assert(ages.forall(_ >= (opens.millis - HeaderEligibility.DefaultSkew)), ages)
    assert(ages.forall(_ <= closes.millis), ages)
  }
