// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios

import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.forAll
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.bls.{RbHash, SeatId, Vote}
import xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.{key, rbHash, right}
import xyz.kd5ujc.scarab.ledger.{
  EbAnnouncement,
  Header,
  HeaderVersionInfo,
  LeiosHeader,
  LeiosHeaderFields,
  VrfCert
}
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint}

/** The log of what the node relays ([[LeiosNotifyLog]]): the reference's own cases of it
  * (`Test/Consensus/Leios/Relay.hs` of `ouroboros-consensus-diffusion/test/consensus-test` at
  * ouroboros-consensus ee9649b0), by the names they have there, and its laws against a model that
  * keeps every notification appended.
  */
class LeiosNotifyLogSuite extends ScalaCheckSuite:
  import LeiosNotifyLogSuite.*

  /** `notifyLogAt` (`Relay.hs:1004-1016` at ee9649b0): each entry a vote of the seat its name
    * stands for.
    */
  private def named(log: LeiosNotifyLog, entries: (Int, Char)*): LeiosNotifyLog =
    entries.foldLeft(log) { case (held, (expires, name)) =>
      held.append(LeiosNotice.Voted(voteOf(name)), seconds(expires))
    }

  private def names(log: LeiosNotifyLog): String =
    held(log).collect { case LeiosNotice.Voted(vote) => ('a' + vote.voter.index).toChar }.mkString

  test("the log prunes each notification once it is no longer worth relaying") {
    val log = named(LeiosNotifyLog.empty, 9 -> 'a', 300 -> 'b', 5 -> 'c')
    assertEquals(names(log.pruned(seconds(6))), "ab")
  }

  test("the log does not take a notification it was pruned past already") {
    val log = named(LeiosNotifyLog.empty.pruned(seconds(6)), 9 -> 'a', 5 -> 'c', 6 -> 'd')
    assertEquals(names(log), "ad")
  }

  private val body = LeiosAcquisition.Eb(
    somePoint,
    BytesSize.wrap(1000),
    BigInt(0),
    AcquiredFrom.Fetched(None)
  )
  private val closure = LeiosAcquisition.EbTxs(somePoint)
  private val bothOffers = Vector(
    LeiosNotice.BlockOffer(somePoint, BytesSize.wrap(1000)),
    LeiosNotice.BlockTxsOffer(somePoint)
  )

  private def offers(log: LeiosNotifyLog): Vector[LeiosNotice] = held(log).filter {
    case LeiosNotice.BlockOffer(_, _) | LeiosNotice.BlockTxsOffer(_) => true
    case LeiosNotice.Announcement(_) | LeiosNotice.Voted(_)          => false
  }

  test(
    "the relay offers an acquisition only at its own point, though the log holds announcements of the endorser block at others"
  ) {
    val log = Vector(1L, 2L, 3L).foldLeft(LeiosNotifyLog.empty)((l, slot) =>
      l.append(LeiosNotice.Announcement(announcing(slot, hash = slot.toInt)), seconds(1000))
    )
    assertEquals(offers(log.offer(body).offer(closure)), bothOffers)
  }

  /** `offersAfterExpiry` (`Relay.hs:1068-1093` at ee9649b0): the offers of what is acquired once
    * the log was pruned at 6, then those left once it is pruned at 11.
    */
  private def offersAfterExpiry(
      later: Option[AnnouncingHeader],
      stale: Option[AnnouncingHeader]
  ): (Vector[LeiosNotice], Vector[LeiosNotice]) =
    def announced(log: LeiosNotifyLog, anc: Option[AnnouncingHeader], until: Int) =
      anc.fold(log)(a => log.append(LeiosNotice.Announcement(a), seconds(until)))
    val first = announced(LeiosNotifyLog.empty, Some(some), 5)
    val pruned = announced(first, later, 10).pruned(seconds(6))
    val log = announced(pruned, stale, 5).offer(body).offer(closure)
    (offers(log), offers(log.pruned(seconds(11))))

  test("a later same-point announcement preserves offer expiry after the first expires") {
    assertEquals(
      offersAfterExpiry(Some(announcing(1, hash = 2)), None),
      (bothOffers, Vector.empty)
    )
  }

  test("fully expired point announcements authorize no offer") {
    assertEquals(offersAfterExpiry(None, None), (Vector.empty, Vector.empty))
  }

  test("a late expired announcement cannot restore point offer authorization") {
    assertEquals(offersAfterExpiry(None, Some(some)), (Vector.empty, Vector.empty))
  }

  // --- laws ---

  /** A change of the log. */
  private enum Step:
    case Announce(slot: Long, hash: Int, until: BigInt)
    case Votes(name: Char, until: BigInt)
    case Acquire(acquired: LeiosAcquisition)
    case Prune(now: BigInt)

  private val time: Gen[BigInt] = Gen.choose(0, 12).map(BigInt(_))
  private val step: Gen[Step] =
    val at = Gen.choose(1L, 3L)
    Gen.frequency(
      3 -> Gen.zip(at, Gen.choose(1, 4), time).map(Step.Announce(_, _, _)),
      4 -> Gen.zip(Gen.choose('a', 'e'), time).map(Step.Votes(_, _)),
      3 -> Gen
        .zip(at, Gen.oneOf(true, false))
        .map((slot, whole) =>
          val point = announcing(slot).fields.point
          Step.Acquire(
            if whole then LeiosAcquisition.EbTxs(point)
            else LeiosAcquisition.Eb(point, BytesSize.wrap(7), BigInt(0), AcquiredFrom.Forged)
          )
        ),
      2 -> time.map(Step.Prune(_))
    )
  private val steps: Gen[List[Step]] = Gen.listOf(step)

  /** Every notification ever taken, with its time, and when the log was last pruned. */
  private final case class Model(taken: Vector[(LeiosNotice, BigInt)], prunedAt: BigInt):
    def live: Vector[LeiosNotice] = from(0)

    /** What a reader who read the first `position` still has before it. */
    def from(position: Int): Vector[LeiosNotice] =
      taken.drop(position).collect { case (n, until) if until >= prunedAt => n }

    def append(n: LeiosNotice, until: BigInt): Model =
      if until < prunedAt then this else copy(taken = taken :+ (n -> until))

    def announcedUntil(point: EbPoint): Option[BigInt] =
      taken.collect {
        case (LeiosNotice.Announcement(a), until) if a.fields.point == point && until >= prunedAt =>
          until
      }.maxOption

  private def applied(log: LeiosNotifyLog, model: Model, step: Step): (LeiosNotifyLog, Model) =
    step match
      case Step.Announce(slot, hash, until) =>
        val n = LeiosNotice.Announcement(announcing(slot, hash))
        (log.append(n, until), model.append(n, until))
      case Step.Votes(name, until) =>
        val n = LeiosNotice.Voted(voteOf(name))
        (log.append(n, until), model.append(n, until))
      case Step.Acquire(acquired) =>
        val (point, n) = acquired match
          case LeiosAcquisition.Eb(at, size, _, _) => (at, LeiosNotice.BlockOffer(at, size))
          case LeiosAcquisition.EbTxs(at)          => (at, LeiosNotice.BlockTxsOffer(at))
        (log.offer(acquired), model.announcedUntil(point).fold(model)(model.append(n, _)))
      case Step.Prune(now) =>
        (log.pruned(now), model.copy(prunedAt = model.prunedAt.max(now)))

  private def run(steps: List[Step]): (LeiosNotifyLog, Model) =
    steps.foldLeft((LeiosNotifyLog.empty, Model(Vector.empty, BigInt(0)))) {
      case ((log, model), step) => applied(log, model, step)
    }

  property("the log holds what it took and was not pruned past, in the order it took it") {
    forAll(steps) { taken =>
      val (log, model) = run(taken)
      assertEquals(held(log), model.live)
      assertEquals(log.size, model.live.size)
    }
  }

  property("a reader is given each notification once, in order, and misses only what is pruned") {
    forAll(steps, steps) { (before, after) =>
      val (log, model) = run(before)
      // it reads what there is, waits, and reads on after the log moved
      val (_, cursor) = readFrom(log, LeiosNotifyLog.Start)
      val (later, moved) = after.foldLeft((log, model)) { case ((l, m), s) => applied(l, m, s) }
      // every notification the pruning had left was read, so the rest is what came later
      assertEquals(readFrom(later, cursor)._1, moved.from(model.taken.size))
    }
  }

  property("an offer comes after an announcement of its point, and goes with the last of them") {
    forAll(steps) { taken =>
      val (log, _) = run(taken)
      held(log).zipWithIndex.foreach {
        case (LeiosNotice.BlockOffer(point, _), at) => assert(announcedBefore(log, point, at))
        case (LeiosNotice.BlockTxsOffer(point), at) => assert(announcedBefore(log, point, at))
        case (LeiosNotice.Announcement(_) | LeiosNotice.Voted(_), _) => ()
      }
    }
  }

  private def announcedBefore(log: LeiosNotifyLog, point: EbPoint, at: Int): Boolean =
    held(log).take(at).exists {
      case LeiosNotice.Announcement(a) => a.fields.point == point
      case LeiosNotice.Voted(_) | LeiosNotice.BlockOffer(_, _) | LeiosNotice.BlockTxsOffer(_) =>
        false
    }

  property("flushed votes are the run of votes at the cursor, and the cursor goes past them") {
    forAll(steps, Gen.choose(-1, 6), Gen.choose(0, 8)) { (taken, limit, skipped) =>
      val (log, _) = run(taken)
      val (_, cursor) = readFrom(log, LeiosNotifyLog.Start, skipped)
      val (votes, past) = log.flushVotes(limit, cursor)
      val before = readFrom(log, cursor)._1
      val expected = before.map {
        case LeiosNotice.Voted(vote) => Some(vote)
        case LeiosNotice.Announcement(_) | LeiosNotice.BlockOffer(_, _) |
            LeiosNotice.BlockTxsOffer(_) =>
          None
      }
      assertEquals(votes, expected.takeWhile(_.isDefined).flatten.take(limit))
      assertEquals(readFrom(log, past)._1, before.drop(votes.size))
    }
  }

  property("a refused notification or offer leaves the very log, so that no reader wakes for it") {
    forAll(steps, step) { (taken, last) =>
      val (log, model) = run(taken)
      val (next, moved) = applied(log, model, last)
      last match
        case Step.Prune(_) => ()
        case Step.Announce(_, _, _) | Step.Votes(_, _) | Step.Acquire(_) =>
          assertEquals(next eq log, moved.taken.size == model.taken.size)
    }
  }

  property("pruning at a time the log was pruned past changes nothing a reader or a writer sees") {
    forAll(steps, time, time, time) { (taken, a, b, until) =>
      val once = run(taken)._1.pruned(a.max(b))
      val again = once.pruned(a.min(b))
      assertEquals(held(again), held(once))
      val vote = LeiosNotice.Voted(voteOf('a'))
      assertEquals(held(again.append(vote, until)), held(once.append(vote, until)))
    }
  }

object LeiosNotifyLogSuite:
  /** Seconds in the log's picoseconds. */
  private def seconds(n: Int): BigInt = BigInt(n) * BigInt(10).pow(12)

  private lazy val voter = key(700)._1
  private lazy val block: RbHash = rbHash(70)
  private lazy val votes: Map[Char, Vote] = ('a' to 'e')
    .map(name => name -> right(Vote.sign(voter, right(SeatId.fromInt(name - 'a')), block)))
    .toMap

  /** The vote of the seat `name` stands for, 'a' for seat 0. */
  private def voteOf(name: Char): Vote = votes(name)

  private def bytes(n: Int, b: Int): Bytes = Bytes(Vector.fill(n)(b.toByte))

  /** A header at `slot` announcing the one endorser block, told apart by `hash`. */
  private def announcing(slot: Long, hash: Int = 1): AnnouncingHeader =
    val header = LeiosHeader(
      bytes(8, hash),
      bytes(32, hash),
      bytes(32, hash),
      BigInt(1),
      BigInt(slot),
      None,
      bytes(32, 7),
      bytes(32, 3),
      VrfCert(bytes(64, 4), bytes(80, 5)),
      BigInt(0),
      bytes(32, 6),
      Header.OpCert(bytes(32, 8), BigInt(0), BigInt(0), bytes(64, 9)),
      LeiosHeaderFields(
        HeaderVersionInfo(BigInt(12), BigInt(0)),
        false,
        Some(EbAnnouncement(EbHash.fromBytes(bytes(32, 0x40)), 1000L))
      ),
      bytes(448, 10)
    )
    AnnouncingHeader.of(header).getOrElse(throw new AssertionError("announces nothing"))

  private val some: AnnouncingHeader = announcing(1)
  private val somePoint: EbPoint = some.fields.point

  /** What a reader at `cursor` is given, at most `limit`, and where it is then. */
  private def readFrom(
      log: LeiosNotifyLog,
      cursor: LeiosNotifyLog.Cursor,
      limit: Int = Int.MaxValue
  ): (Vector[LeiosNotice], LeiosNotifyLog.Cursor) =
    val all = Vector.unfold(cursor)(at => log.next(at).map((n, past) => ((n, past), past)))
    val taken = all.take(limit)
    (taken.map(_._1), taken.lastOption.fold(cursor)(_._2))

  /** Every notification in the log (`notifyLogNotifications`, `Relay.hs:1107-1112` at ee9649b0). */
  private def held(log: LeiosNotifyLog): Vector[LeiosNotice] =
    readFrom(log, LeiosNotifyLog.Start)._1
