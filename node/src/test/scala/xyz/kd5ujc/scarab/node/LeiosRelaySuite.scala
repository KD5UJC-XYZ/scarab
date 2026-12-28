// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.data.NonEmptyVector
import cats.effect.{Deferred, IO, Ref}
import cats.mtl.{Handle, Raise}
import cats.syntax.all.*
import fs2.concurrent.Signal
import org.scalacheck.Gen
import org.scalacheck.rng.Seed
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.consensus.{HeaderRules, Praos2}
import xyz.kd5ujc.scarab.consensus.leios.{
  AcquiredFrom,
  AnnouncingHeader,
  BytesSize,
  LeiosAcquisition,
  LeiosPeriods,
  TipCommittee,
  VoteElection,
  VoteInvalid
}
import xyz.kd5ujc.scarab.crypto.bls.{Certificate, Committee, RbHash, Seat, SeatId, Vote, Weight}
import xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.{key, right}
import xyz.kd5ujc.scarab.ledger.{LeiosHeader, LeiosNotifyFault, PeerError}
import xyz.kd5ujc.scarab.network.{FailsOnUncaught, LeiosNotification, NetworkError, Settled}
import xyz.kd5ujc.scarab.network.LeiosNotifyServer.Reply
import xyz.kd5ujc.scarab.network.selection.PeerPopulation
import xyz.kd5ujc.scarab.node.leiosfetch.MemoryLeiosWriter
import xyz.kd5ujc.scarab.protocol.{HfcHeader, ReferenceBuild}
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word32, Word64}

/** What one node relays between its peers over LeiosNotify, and when: the node's cases of the
  * reference's `Test/Consensus/Leios/Relay.hs` (ouroboros-consensus ee9649b0,
  * `ouroboros-consensus-diffusion/test/consensus-test`), by their names, and the two of
  * `Test/Consensus/Leios/LeiosFetch/Node.hs` about a peer that connects late. The node's own
  * handling of each upstream peer's replies ([[LeiosNotifyHandling]]), its vote state, its threads
  * and pruner, and its server of each peer run on a simulated clock; every reply a peer is sent is
  * held to what its client would check ([[LeiosNotifyClientOracle]]).
  *
  * The cases of the announcement state alone are [[LeiosNotifyRelaySuite]]'s, and those of the log
  * alone `LeiosNotifyLogSuite` 's.
  */
class LeiosRelaySuite extends FailsOnUncaught:
  import LeiosRelaySuite.*

  // --- announcements ---

  test("the node relays an announcement to a peer, but not before its slot begins") {
    // it arrives at 0 s, a second before its slot begins, within the skew the node tolerates
    toOne(0.seconds, Vector(announce(some))).map { down =>
      assertEquals(announcements(down), Vector(some.headerHash))
      assertEquals(down.received.map(_._1), Vector(1.second))
    }
  }

  test("the node relays an announcement it hears from two peers once") {
    toOne(0.seconds, Vector(announce(some)), Vector(announce(some)))
      .map(down => assertEquals(announcements(down), Vector(some.headerHash)))
  }

  test("the node relays both announcements of an election, but no third") {
    relayed(
      20.seconds,
      Vector(
        Upstream(Vector(announce(some), announce(equivocation))),
        Upstream(Vector(announce(third)), after = Vector(some, equivocation))
      ),
      Vector(0.seconds)
    ).map(ran =>
      assertEquals(
        ran.downs.map(announcements),
        Vector(Vector(some.headerHash, equivocation.headerHash))
      )
    )
  }

  test("the node does not relay an announcement too old to relay") {
    relayed(
      400.seconds,
      Vector(
        Upstream(
          Vector(announce(some, 350.seconds), announce(late, 350.seconds)),
          connectAt = 340.seconds
        )
      ),
      Vector(340.seconds)
    ).map(ran => assertEquals(ran.downs.map(announcements), Vector(Vector(late.headerHash))))
  }

  test("the node does not relay an announcement of a revoked operational certificate") {
    // the header's check against the immutable tip answers for the view
    toOne(0.seconds, Vector(announce(revoked))).map(down =>
      assertEquals(announcements(down), Vector.empty)
    )
  }

  test("a peer that connects later receives the announcement, until it is too old to relay") {
    relayed(
      400.seconds,
      Vector(Upstream(Vector(announce(some)))),
      Vector(0.seconds, 10.seconds, 350.seconds)
    ).map(ran =>
      assertEquals(
        ran.downs.map(announcements),
        Vector(Vector(some.headerHash), Vector(some.headerHash), Vector.empty)
      )
    )
  }

  // --- votes ---

  test("the node relays a vote to every other peer, after the announcement it is for") {
    // [[relayed]] refuses a vote sent before its announcement
    relayed(20.seconds, Vector(Upstream(votedFor0)), Vector(0.seconds, 0.seconds))
      .map(ran => assertEquals(ran.downs.map(votes), Vector.fill(2)(Vector(voteOf(some, 0)))))
  }

  test("the node relays a vote promptly") {
    toOne(0.seconds, votedFor0).map { down =>
      assert(voteTimes(down).nonEmpty)
      assert(voteTimes(down).forall(_ <= 6.seconds), clue(voteTimes(down)))
    }
  }

  test("the node relays a vote it hears from two peers once") {
    toOne(0.seconds, votedFor0, Vector(announce(some), vote(5500.millis, voteOf(some, 0))))
      .map(down => assertEquals(votes(down), Vector(voteOf(some, 0))))
  }

  test("the node relays only the first vote of a seat in an election") {
    toOne(
      0.seconds,
      votedFor0,
      Vector(announce(equivocation), vote(5500.millis, voteOf(equivocation, 0)))
    ).map(down => assertEquals(votes(down), Vector(voteOf(some, 0))))
  }

  test(
    "the node disconnects each peer that sends an invalid vote, and relays none of them: badly signed, from a seat outside the committee, or from a seat without a key"
  ) {
    relayed(
      20.seconds,
      withControl(
        Vector(vote(5.seconds, badlySigned(some, 0))),
        Vector(vote(5.seconds, badlySigned(some, SeatOutside))),
        Vector(vote(5.seconds, voteOf(some, SeatNoKey)))
      ),
      Vector(0.seconds)
    ).map { ran =>
      assertEquals(ran.downs.map(votes), Vector(Vector(control)))
      assertEquals(ran.ups.map(_.ended.map(invalidVote)), Vector.fill(3)(Some(true)) :+ None)
    }
  }

  test("the node does not verify a vote of a seat it already has a vote of") {
    relayed(
      20.seconds,
      Vector(
        Upstream(votedFor0),
        Upstream(Vector(announce(some), vote(5500.millis, badlySigned(some, 0))))
      ),
      Vector(0.seconds)
    ).map { ran =>
      assertEquals(ran.downs.map(votes), Vector(Vector(voteOf(some, 0))))
      assertEquals(ran.ups.map(_.ended), Vector(None, None))
    }
  }

  test("the node does not relay a vote for an announcement it did not relay") {
    relayed(
      20.seconds,
      Vector(
        Upstream(Vector(announce(some), announce(equivocation))),
        Upstream(
          Vector(announce(third), vote(5.seconds, voteOf(third, 0))),
          after = Vector(some, equivocation)
        )
      ) ++ withControl(),
      Vector(0.seconds)
    ).map(ran => assertEquals(ran.downs.map(votes), Vector(Vector(control))))
  }

  test(
    "the node relays a vote that arrives after its voting period, within its diffusion period"
  ) {
    // voting ends 8 s in, and diffusion 9 s in
    toOne(0.seconds, Vector(announce(some), vote(8500.millis, voteOf(some, 0))))
      .map(down => assertEquals(votes(down), Vector(voteOf(some, 0))))
  }

  test("the node accepts a vote late within the grace, but does not relay it") {
    // diffusion ends 9 s in; the client accepts the vote until 69 s in
    relayed(
      70.seconds,
      withControl(Vector(vote(68500.millis, voteOf(some, 0)))),
      Vector(0.seconds)
    ).map { ran =>
      assertEquals(ran.downs.map(votes), Vector(Vector(control)))
      assertEquals(ran.ups.map(_.ended), Vector(None, None))
    }
  }

  test("the node does not relay a vote it starts to add only after its deadline") {
    // seat 1 arrives at 8.85 s, but the node starts to add it only at 9.1 s, once done with seat 0
    relayed(
      20.seconds,
      Vector(
        Upstream(
          Vector(
            announce(some),
            vote(8800.millis, voteOf(some, 0)),
            vote(8850.millis, voteOf(some, 1))
          )
        )
      ),
      Vector(0.seconds),
      busy = 300.millis
    ).map(ran => assertEquals(ran.downs.map(votes), Vector(Vector(voteOf(some, 0)))))
  }

  test("the node keeps a certificate until its election slot is before the immutable tip") {
    val slot = some.header.slot
    def prunedAt(state: LeiosVotes[IO], at: BigInt): IO[Boolean] =
      state.pruneCertificates(Word64.clamped(at)) *>
        state.certificate(rbHashOf(some)).map(_.isDefined)
    run(20.seconds, Vector(Upstream(quorumFor)), Vector.empty)(node =>
      (prunedAt(node.votes, slot), prunedAt(node.votes, slot + 1)).tupled
    ).map(ran => assertEquals(ran.after, (true, false)))
  }

  test("the node does not keep a certificate of an election slot it pruned already") {
    run(
      20.seconds,
      Vector(Upstream(quorumFor)),
      Vector.empty,
      before = _.votes.pruneCertificates(Word64.clamped(some.header.slot + 1))
    )(_.votes.certificate(rbHashOf(some))).map(ran => assertEquals(ran.after, None))
  }

  test(
    "the node accepts a vote early within the clock skew, but relays it once its window opens"
  ) {
    // the window opens 4 s in; the client accepts the vote from 2 s in
    relayed(
      20.seconds,
      Vector(Upstream(Vector(announce(some), vote(2500.millis, voteOf(some, 0))))),
      Vector(0.seconds)
    ).map { ran =>
      assertEquals(ran.downs.map(votes), Vector(Vector(voteOf(some, 0))))
      assertEquals(ran.downs.map(voteTimes), Vector(Vector(4.seconds)))
      assertEquals(ran.ups.map(_.ended), Vector(None))
    }
  }

  test("the node relays the early votes of a message once their window opens") {
    val early = (0 to 2).toVector.map(voteOf(some, _))
    toOne(0.seconds, Vector(announce(some), 2500.millis -> LeiosNotification.Votes(early)))
      .map { down =>
        assertEquals(votes(down), early)
        assertEquals(voteTimes(down), Vector.fill(3)(4.seconds))
      }
  }

  test("a peer that connects during a vote's window receives the vote") {
    toOne(6.seconds, votedFor0).map(down => assertEquals(votes(down), Vector(voteOf(some, 0))))
  }

  test("a peer that connects late receives the votes the log holds in one message") {
    toOne(6.seconds, quorumFor).map(down =>
      assertEquals(
        down.received.collect { case (_, Reply.Votes(vs)) => vs.length },
        Vector(3)
      )
    )
  }

  test("a peer that connects once a peer would reject the vote does not receive it") {
    relayed(100.seconds, Vector(Upstream(votedFor0)), Vector(0.seconds, 90.seconds))
      .map(ran => assertEquals(ran.downs.map(votes), Vector(Vector(voteOf(some, 0)), Vector.empty)))
  }

  /** `prop_relay` (`Relay.hs:483-575` at ee9649b0), with its generator and its coverage. The
    * reference's node takes `verifying` to verify a vote before it counts it. Scarab checks a
    * signature within one step of the simulated clock, so its client is busy for as long once it
    * counted the vote instead: a vote is late by when its turn comes, not by when its check ends. A
    * vote whose check ends once the votes were pruned past its deadline is
    * [[LeiosNotifyRelaySuite]]'s.
    */
  test(
    "the node relays the first valid vote of each seat it has by its deadline, no later than the log is pruned past it, only what a peer accepts, and certifies what reaches quorum"
  ) {
    (0 until Schedules).toVector
      .traverse { n =>
        val peers = votingPeers.pureApply(Gen.Parameters.default, Seed(1678L + n))
        checked(peers).adaptError(e => new AssertionError(s"schedule $n, $peers: $e", e))
      }
      .map { covered =>
        def share(of: Covered => Boolean): Int = covered.count(of) * 100 / Schedules
        assert(share(_.missesDeadline) >= 10, "few votes miss their deadline")
        assert(share(_.certified) >= 10, "few announcements are certified")
        assert(share(_.afterQuorum) >= 5, "few votes come after quorum")
        assert(share(_.splitCertified) >= 5, "few split votes certify one announcement")
      }
  }

  private def checked(peers: VotingPeers): IO[Covered] =
    val ups = peers.honest ++ peers.invalid
    val announced = Vector(some, equivocation)
    run(20.seconds, ups.map(Upstream(_)), Vector(0.seconds), busy = peers.verifying)(node =>
      announced
        .flatTraverse(a =>
          node.votes.certificate(rbHashOf(a)).map(_.map(rbHashOf(a) -> _).toVector)
        )
        .product(node.certified.get)
    ).map { ran =>
      val (certificates, traced) = ran.after
      val (honest, invalid) = ran.ups.splitAt(peers.honest.size)
      honest.foreach(up => assertEquals(up.ended, None, "an honest peer was disconnected"))
      invalid.foreach(up =>
        assert(up.ended.forall(invalidVote), s"the invalid peer was disconnected: ${up.ended}")
      )
      (ran.ups ++ ran.downs).foreach { peer =>
        assertEquals(violations(peer), Vector.empty)
        voteTimes(peer).foreach(at =>
          assert(at >= WindowOpens, s"relayed before its window, at $at")
          assert(
            at <= Deadline + LeiosNotifyRelay.DeadlinePrunerInterval,
            s"relayed after its deadline, at $at"
          )
        )
      }
      val sent = ran.downs.flatMap(votes)
      val relayed = sent.map(_.voter.index).toSet
      // both announcements are of one election, so a seat names a vote in it
      def turns(busy: FiniteDuration)(up: Vector[Send]): Vector[(FiniteDuration, Vote)] =
        up.collect { case (at, LeiosNotification.Votes(vs)) => vs.map(at -> _) }
          .flatten
          .mapAccumulate(Duration.Zero: FiniteDuration) { case (free, (at, v)) =>
            val turn = at.max(WindowOpens).max(free)
            (turn + busy, turn -> v)
          }
          ._2
      def inTime(busy: FiniteDuration): Set[Int] =
        ups
          .flatMap(turns(busy))
          .collect { case (turn, v) if turn <= Deadline && valid(v) => v.voter.index }
          .toSet
      val atLatest = inTime(peers.verifying)
      val atEarliest = inTime(Duration.Zero)
      assertEquals(atLatest -- relayed, Set.empty[Int], "not relayed, though in time")
      assertEquals(relayed -- atEarliest, Set.empty[Int], "relayed, though late")
      val tallies = sent.groupBy(_.announcingRbHash).view.mapValues(_.size).toMap
      val quorate = tallies.filter(_._2 >= Quorum).keySet
      assertEquals(
        certificates.map(_._1).toSet,
        quorate,
        "certificates of exactly the announcements for which a quorum of votes was relayed"
      )
      assertEquals(traced.groupBy(identity).view.mapValues(_.size).toMap, quorate.map(_ -> 1).toMap)
      certificates.foreach((rb, certificate) =>
        assert(
          Certificate.verify(committee.committee, committee.threshold, rb, certificate).isRight,
          "a certificate that does not verify"
        )
      )
      val all = ups.flatten
        .collect { case (_, LeiosNotification.Votes(vs)) => vs.filter(valid).map(_.voter.index) }
        .flatten
        .toSet
      Covered(
        missesDeadline = atLatest != all,
        certified = quorate.nonEmpty,
        afterQuorum = tallies.values.exists(_ > Quorum),
        splitCertified = tallies.sizeIs == 2 && quorate.nonEmpty
      )
    }

  // --- a listener that connects late (`Test/Consensus/Leios/LeiosFetch/Node.hs`) ---

  // `nodeAnnouncesToLateListener` (`LeiosFetch/Node.hs:928-953` at ee9649b0)
  test(
    "the node relays an announcement to a peer that connects after it, before offering that peer the endorser block"
  ) {
    relayed(
      20.seconds,
      Vector(Upstream(Vector(announce(some)))),
      Vector(2.seconds),
      acting = node => node.timeline.at(3.seconds) *> node.acquisitions.emit(acquired(some))
    ).map(ran => assertEquals(ran.downs.map(_.received.map(_._2)), Vector(relayedWhole(some))))
  }

  // `prop_listenerReach` (`LeiosFetch/Node.hs:1425-1480` at ee9649b0)
  test(
    "the node relays an announcement, and offers at its point, to a listener that connects before the node stops relaying it, and nothing to one that connects after, whatever the listener's immutable tip and clock"
  ) {
    val onset = onsetOf(inSlot15.header.slot)
    val lastRelayed = 299
    val firstUnrelayed = 302
    val reach = for
      immTip <- Gen.oneOf(BigInt(0), slotAt(5))
      clock <- Gen.oneOf(
        Gen.oneOf(-2, 0, 2).map(_.seconds),
        Gen.choose(-2000, 2000).map(_.millis)
      )
      age <- Gen.oneOf(
        Gen.choose(-15, -1),
        Gen.choose(0, lastRelayed),
        Gen.oneOf(lastRelayed, firstUnrelayed),
        Gen.choose(firstUnrelayed, 2 * firstUnrelayed)
      )
    yield (immTip, clock, age)
    (0 until 50).toVector
      .traverse { n =>
        val (immTip, clock, age) = reach.pureApply(Gen.Parameters.default, Seed(1425L + n))
        relayed(
          onset + age.seconds.max(0.seconds) + 5.seconds,
          Vector(Upstream(Vector(announce(inSlot15, onset)), connectAt = onset)),
          Vector(onset + age.seconds),
          acting = node =>
            node.timeline.at(onset) *> node.accepted(inSlot15) *>
              node.acquisitions.emit(acquired(inSlot15)),
          step = 1.second,
          reader = Reader(immTip, clock)
        ).map { ran =>
          val expected = if age <= lastRelayed then relayedWhole(inSlot15) else Vector.empty
          assertEquals(
            ran.downs.map(_.received.map(_._2)),
            Vector(expected),
            s"connecting at the age $age"
          )
          age
        }
      }
      .map(ages => assert(ages.exists(_ < 0) && ages.exists(_ > firstUnrelayed), ages))
  }

  // --- what the node remembers of its peers ---

  // "the node prunes vote dedup records without advancing its immutable tip" and "an announcement
  // being validated does not restore pruned vote dedup records"
  // (`Test/Consensus/Leios/LeiosNotify/Node.hs:168-179` at ouroboros-consensus ee9649b0)
  test("the node forgets a quiet peer's votes past their time, its immutable tip unmoved") {
    remembered(68.seconds, 71.seconds, votedFor0)
      .map(assertEquals(_, (Vector(Remembered(1, 1)), Vector(Remembered(1, 0)))))
  }

  test("an announcement validated as the votes are pruned does not bring them back") {
    // it arrives in time to wait for its slot to begin, and the pruner's turn is in between
    remembered(69900.millis, 73.seconds, votedFor0 :+ announce(inSlot71, 69500.millis))
      .map(assertEquals(_, (Vector(Remembered(1, 1)), Vector(Remembered(2, 0)))))
  }

  test("the node forgets what a quiet peer sent once its immutable tip is past it") {
    remembered(
      6.seconds,
      8.seconds,
      votedFor0,
      node =>
        node.timeline.at(7.seconds) *>
          node.node.prunedToImmTip(Word64.clamped(some.header.slot + 1))
    ).map(assertEquals(_, (Vector(Remembered(1, 1)), Vector(Remembered(0, 0)))))
  }

  test("the node remembers nothing of a peer whose client ended") {
    val repeat = Vector(announce(some), announce(some, 2.seconds))
    remembered(1.second, 3.seconds, repeat)
      .map(assertEquals(_, (Vector(Remembered(1, 0)), Vector.empty)))
  }

  /** What the node remembers of its clients' peers at `before` and at `end`, one peer sending
    * `sends`.
    */
  private def remembered(
      before: FiniteDuration,
      end: FiniteDuration,
      sends: Vector[Send],
      acting: Running => IO[Unit] = _ => IO.unit
  ): IO[(Vector[Remembered], Vector[Remembered])] =
    def now(node: Running): IO[Vector[Remembered]] =
      node.node.notifyClients.held.map(
        _.map(st =>
          Remembered(st.announcedRbHashes.size, st.votes.toMap.values.map(_.seats.count).sum)
        )
      )
    IO.ref(Vector.empty[Remembered]).flatMap { earlier =>
      run(
        end,
        Vector(Upstream(sends)),
        Vector.empty,
        acting = node =>
          (node.timeline.at(before) *> now(node).flatMap(earlier.set), acting(node)).parTupled.void
      )(now).flatMap(ran => earlier.get.tupleRight(ran.after))
    }

  // --- running a scenario ---

  /** Peers run against one node until `end`, no peer's client refusing what the node sent it. */
  private def relayed(
      end: FiniteDuration,
      ups: Vector[Upstream],
      downs: Vector[FiniteDuration],
      busy: FiniteDuration = Duration.Zero,
      acting: Running => IO[Unit] = _ => IO.unit,
      step: FiniteDuration = Grid,
      reader: Reader = Reader(BigInt(0), Duration.Zero)
  ): IO[Ran[Unit]] =
    run(end, ups, downs, busy, acting = acting, step = step)(_ => IO.unit).flatTap(ran =>
      IO(
        (ran.ups ++ ran.downs).foreach(peer => assertEquals(violations(peer, reader), Vector.empty))
      )
    )

  /** What one peer that connects at `at` is sent within 20 s, past every vote's diffusion. */
  private def toOne(at: FiniteDuration, ups: Vector[Send]*): IO[Outcome] =
    relayed(20.seconds, ups.toVector.map(Upstream(_)), Vector(at)).flatMap(
      _.downs.headOption.liftTo[IO](new AssertionError("one downstream peer"))
    )

  /** Why a peer's client would refuse what the node sent it: each check an rc-2026w51 client makes,
    * with `reader` 's immutable tip and clock, and every vote well signed.
    */
  private def violations(peer: Outcome, reader: Reader = Reader(BigInt(0), Duration.Zero)) =
    val judge = LeiosNotifyClientOracle.judge(raw => headers.find(_.header.raw == raw))
    val checks = peer.received
      .foldLeftM(LeiosNotifyClientOracle.PeerState.empty) { case (state, (at, reply)) =>
        judge(state, reply, reader.arrival(at))
      }
      .swap
      .toOption
      .map(_.toString)
      .toVector
    checks ++ votes(peer).filterNot(valid).map(v => s"an invalid vote: $v")

object LeiosRelaySuite:
  /** The steps the clock moves by: every time of a scenario is a whole number of them. */
  val Grid: FiniteDuration = 50.millis

  /** The schedules of the property: QuickCheck's default. */
  val Schedules: Int = 100

  // --- the peers ---

  /** What an upstream peer sends, and when since the run began. */
  type Send = (FiniteDuration, LeiosNotification)

  /** A peer that connects at `connectAt` and sends `sends`, once the node accepted the
    * announcements `after`, however late that makes it (`PeerSpec`).
    */
  final case class Upstream(
      sends: Vector[Send],
      connectAt: FiniteDuration = Duration.Zero,
      after: Vector[AnnouncingHeader] = Vector.empty
  )

  /** What the node sent a peer, and when, and how the node's client of it ended, if it did. */
  final case class Outcome(received: Vector[(FiniteDuration, Reply)], ended: Option[PeerError])

  final case class Ran[A](ups: Vector[Outcome], downs: Vector[Outcome], after: A)

  /** The immutable tip a peer's client reads, and how far its clock is ahead of the node's. */
  final case class Reader(immTip: BigInt, clock: FiniteDuration):
    def arrival(at: FiniteDuration): LeiosNotifyClientOracle.Arrival =
      LeiosNotifyClientOracle.Arrival(
        picos(at + clock),
        immTip,
        slotAt(100000),
        slot => picos(onsetOf(slot)),
        _ => Some(BigInt(5000)),
        slot =>
          (
            picos(onsetOf(slot) + 3.seconds),
            picos(onsetOf(slot) + 8.seconds)
          ),
        picos(2.seconds)
      )

  /** The clock as the peers of a scenario wait on it: the scenario moves it, a step at a time, and
    * wakes who waited for the time reached.
    */
  final class Timeline(
      advance: FiniteDuration => IO[Unit],
      step: FiniteDuration,
      waiting: Ref[IO, Vector[(FiniteDuration, Deferred[IO, Unit])]]
  ):
    /** Returns at `time`, or at once where it is past. */
    def at(time: FiniteDuration): IO[Unit] =
      (IO.monotonic, IO.deferred[Unit]).flatMapN((now, reached) =>
        (waiting.update(_ :+ (time -> reached)) *> reached.get).whenA(time > now)
      )

    def after(delay: FiniteDuration): IO[Unit] = IO.monotonic.flatMap(now => at(now + delay))

    /** Moves the clock to `end`, everything due by then done. */
    def runTo(end: FiniteDuration): IO[Unit] =
      IO.monotonic.map(_ >= end).ifM(advance(Duration.Zero), advance(step) *> wake *> runTo(end))

    private val wake: IO[Unit] =
      IO.monotonic.flatMap(now =>
        waiting.modify(_.partition(_._1 > now)).flatMap(_.traverse_(_._2.complete(())))
      )

  /** The node of a scenario while it runs. */
  final case class Running(
      node: LeiosFetchNode[IO],
      votes: LeiosVotes[IO],
      acquisitions: LeiosAcquisitions[IO],
      timeline: Timeline,
      certified: Ref[IO, Vector[RbHash]]
  ):
    /** Returns once the node accepted `a`. */
    def accepted(a: AnnouncingHeader): IO[Unit] =
      node.shared.announcements.waitUntil(_.isAccepted(rbHashOf(a)))

    /** What the node serves a peer that keeps a request outstanding, recorded with its time. */
    def serving(received: Ref[IO, Vector[(FiniteDuration, Reply)]]): IO[Nothing] =
      node.notifier.flatMap(replies =>
        (replies.requested *> replies.next, IO.monotonic)
          .flatMapN((reply, at) => received.update(_ :+ (at -> reply)))
          .foreverM
      )

    /** The node's client of the peer `id` over what it sends, busy for `busy` after each vote it
      * counts, until the peer is refused or the run ends.
      */
    def client(id: Int, peer: Upstream, busy: FiniteDuration): IO[PeerError] =
      given Raise[IO, NetworkError] = LeiosFetchRig.failing
      val context = LeiosNotifyContext[IO](
        votes,
        View,
        SlotClock.system(IO.raiseError(new AssertionError("the history is not read"))),
        {
          case LeiosNotifyEvent.VoteAcquired(_, _, _) => timeline.after(busy)
          case LeiosNotifyEvent.Certified(rb)         => certified.update(_ :+ rb)
          case _                                      => IO.unit
        },
        AnnouncedHeaders(BigInt(21600), ReferenceBuild.Leios)
      )
      node.registered(LeiosPeer(id.toLong, None), PeerPopulation.Ordinary).use { registered =>
        node.notifyClients.client.use { state =>
          val handling = node.notifyHandling(registered, context, state)
          Handle
            .allow[PeerError](
              peer.sends.traverse_((at, sent) => timeline.at(at) *> handling.handle(sent)) *>
                IO.never[PeerError]
            )
            .rescue(IO.pure)
        }
      }

  /** Runs a node with its threads and its pruner, and its peers, until `end`, then `after`
    * (`runRelayThen`).
    */
  def run[A](
      end: FiniteDuration,
      ups: Vector[Upstream],
      downs: Vector[FiniteDuration],
      busy: FiniteDuration = Duration.Zero,
      before: Running => IO[Unit] = _ => IO.unit,
      acting: Running => IO[Unit] = _ => IO.unit,
      step: FiniteDuration = Grid
  )(after: Running => IO[A]): IO[Ran[A]] =
    Settled.advanced((_, advance) =>
      for
        writer <- MemoryLeiosWriter.create()
        acquisitions <- LeiosAcquisitions.create[IO]
        node <- LeiosFetchRig.node(
          writer,
          acquisitions,
          slotOnset = slot => IO.pure(picos(onsetOf(slot)))
        )
        votes <- LeiosVotesSuite.over(
          IO.pure(Right(Some(committee))),
          IO.pure(_ => true),
          relayed = node.relayed.pure[IO]
        )
        timeline <- IO
          .ref(Vector.empty[(FiniteDuration, Deferred[IO, Unit])])
          .map(new Timeline(advance, step, _))
        certified <- IO.ref(Vector.empty[RbHash])
        running = Running(node, votes, acquisitions, timeline, certified)
        _ <- before(running)
        peers <- (ups ++ downs.map(Upstream(Vector.empty, _))).zipWithIndex.traverse((peer, id) =>
          (IO.ref(Vector.empty[(FiniteDuration, Reply)]), IO.ref(Option.empty[PeerError])).mapN(
            (received, ended) =>
              val connected = timeline.at(peer.connectAt) *> (
                running.serving(received),
                peer.after.traverse_(running.accepted) *>
                  running.client(id, peer, busy).flatMap(e => ended.set(Some(e)))
              ).parTupled.void
              (connected, (received.get, ended.get).mapN(Outcome(_, _)))
          )
        )
        ran <- (
          LeiosFetchRig.running(node, None),
          node.deadlinePruner(votes).background,
          (acting(running) +: peers.map(_._1)).traverse(_.background)
        ).tupled.surround(
          timeline.runTo(end) *> (peers.traverse(_._2), after(running)).tupled
        )
      yield
        val (outcomes, a) = ran
        val (up, down) = outcomes.splitAt(ups.size)
        Ran(up, down, a)
    )

  // --- what a peer was sent ---

  def announcements(peer: Outcome): Vector[Bytes] =
    peer.received.collect { case (_, Reply.Announcement(HfcHeader.Dijkstra(raw))) =>
      headers.find(_.header.raw == raw).fold(raw)(_.headerHash)
    }
  def votes(peer: Outcome): Vector[Vote] =
    peer.received.collect { case (_, Reply.Votes(vs)) => vs.toVector }.flatten
  def voteTimes(peer: Outcome): Vector[FiniteDuration] =
    peer.received.collect { case (at, Reply.Votes(vs)) => vs.toVector.as(at) }.flatten
  def invalidVote(ended: PeerError): Boolean = ended match
    case PeerError.LeiosNotify(LeiosNotifyFault.InvalidVote(_, _, _, _)) => true
    case _                                                               => false

  // --- the fixtures ---

  /** The slot that begins `seconds` into the run: the fixture header's begins a second in. */
  def slotAt(seconds: Int): BigInt = LeiosSyntheticHeaders.base.slot + seconds - 1
  def onsetOf(slot: BigInt): FiniteDuration =
    (slot - LeiosSyntheticHeaders.base.slot + 1).toLong.seconds
  def picos(d: FiniteDuration): BigInt = BigInt(d.toNanos) * 1000

  /** The testnet's announcing header 64849 with another endorser block, `eb`, announced, and in the
    * slot that begins `seconds` in: bytes a client decodes, whose signatures nothing here checks.
    */
  private def announcing(eb: Int, seconds: Int = 1): AnnouncingHeader =
    val base = LeiosSyntheticHeaders.base
    def slot(n: BigInt): String = f"1a${n.toInt}%08x"
    val raw = base.leios.announcement
      .map(_.hash.bytes.hex)
      .map(hash => base.raw.hex.replace(hash, f"$eb%064x"))
      .map(_.replaceFirst(slot(base.slot), slot(slotAt(seconds))))
      .flatMap(Bytes.fromHex(_).toOption)
    raw
      .flatMap(LeiosHeader.decode(_).toOption)
      .flatMap(AnnouncingHeader.of)
      .getOrElse(throw new AssertionError("no announcing header"))

  /** `someAnnouncingBlock`, `equivocation`, `thirdAnnouncement` and `lateAnnouncingBlock`; one
    * whose operational certificate the immutable tip has revoked; and `announcingLater`.
    */
  lazy val some: AnnouncingHeader = announcing(1)
  lazy val equivocation: AnnouncingHeader = announcing(2)
  lazy val third: AnnouncingHeader = announcing(3)
  lazy val late: AnnouncingHeader = announcing(4, seconds = 349)
  lazy val revoked: AnnouncingHeader = announcing(5)
  lazy val inSlot15: AnnouncingHeader = announcing(6, seconds = 15)
  lazy val inSlot71: AnnouncingHeader = announcing(7, seconds = 71)
  lazy val headers: Vector[AnnouncingHeader] =
    Vector(some, equivocation, third, late, revoked, inSlot15, inSlot71)

  /** How many announcing blocks and votes the node remembers of a peer. */
  final case class Remembered(announced: Int, votes: Int)

  def rbHashOf(a: AnnouncingHeader): RbHash =
    RbHash.fromBytes(a.headerHash).getOrElse(throw new AssertionError("not 32 bytes"))

  /** What the fetch acquires of `a` 's endorser block, and what a peer is then sent of it. */
  private def acquired(a: AnnouncingHeader): Vector[LeiosAcquisition] =
    Vector(
      LeiosAcquisition.Eb(
        a.fields.point,
        BytesSize.wrap(1000),
        BigInt(0),
        AcquiredFrom.Fetched(None)
      ),
      LeiosAcquisition.EbTxs(a.fields.point)
    )
  private def relayedWhole(a: AnnouncingHeader): Vector[Reply] =
    Vector(
      Reply.Announcement(HfcHeader.Dijkstra(a.header.raw)),
      Reply.BlockOffer(a.fields.point, Word32.wrap(1000)),
      Reply.BlockTxsOffer(a.fields.point)
    )

  /** The periods of `leiosLedgerView`: a vote for a block of the slot a second in is relayed from 4
    * s in, and its deadline is 9 s in.
    */
  private val periods = LeiosPeriods(Word32.wrap(1000L), Word32.wrap(4000L), Word32.wrap(1000L))
  val WindowOpens: FiniteDuration = 4.seconds
  val Deadline: FiniteDuration = 9.seconds

  /** Five seats with keys and one without, of a seventh each; three certify. */
  val SeatNoKey: Int = 5
  val SeatOutside: Int = 6
  val Quorum: Int = 3
  private lazy val keys = Vector.tabulate(SeatOutside + 1)(i => key(970 + i))
  private lazy val wrongKey = key(980)
  lazy val committee: TipCommittee = TipCommittee(
    right(
      Committee.honoured(
        (0 to SeatNoKey).toVector.map(i =>
          Seat(Weight(Rational(1, 7)), Option.when(i != SeatNoKey)(keys(i)._2))
        )
      )
    ),
    Weight(Rational(3, 7))
  )

  def voteOf(a: AnnouncingHeader, seat: Int): Vote =
    right(Vote.sign(keys(seat)._1, right(SeatId.fromInt(seat)), rbHashOf(a)))
  def badlySigned(a: AnnouncingHeader, seat: Int): Vote =
    right(Vote.sign(wrongKey._1, right(SeatId.fromInt(seat)), rbHashOf(a)))
  def valid(v: Vote): Boolean =
    VoteInvalid.validate(committee.committee, v).exists(_.isRight)

  def announce(a: AnnouncingHeader, at: FiniteDuration = Duration.Zero): Send =
    at -> LeiosNotification.Announcement(
      HfcHeader
        .encode(HfcHeader.Dijkstra(a.header.raw))
        .fold(e => throw new AssertionError(e.toString), identity)
    )
  def vote(at: FiniteDuration, v: Vote): Send = at -> LeiosNotification.Votes(Vector(v))

  /** Seat 0 votes 5 s in, a second into the window. */
  def votedFor0: Vector[Send] = Vector(announce(some), vote(5.seconds, voteOf(some, 0)))

  /** Seats 0 to 2 vote, which reaches the quorum. */
  def quorumFor: Vector[Send] =
    announce(some) +: (0 to 2).toVector.map(seat => vote(5.seconds, voteOf(some, seat)))

  /** Peers that announce `some` and send what the node is to hold back, and a last one that sends a
    * valid vote, so that a test cannot pass merely because the node relays nothing.
    */
  def withControl(peers: Vector[Send]*): Vector[Upstream] =
    (peers.toVector :+ Vector(vote(6.seconds, control))).map(sends =>
      Upstream(announce(some) +: sends)
    )
  def control: Vote = voteOf(some, 1)

  /** The immutable tip of the scenarios: every slot forecast, with Leios and [[committee]], and
    * every header valid, [[revoked]] 's counter alone stale.
    */
  private object View extends LeiosNotifyView[IO]:
    def immutable: IO[LeiosImmutableTip] = IO.pure(new LeiosImmutableTip:
      val slot = None
      def onset(header: LeiosHeader) = slotOnset(Word64.clamped(header.slot))
      def validate(header: LeiosHeader) = AnnouncementCheck.Checked(
        Right(
          if header.hash == revoked.headerHash then Praos2.OcinStaleness.Stale
          else Praos2.OcinStaleness.Fresh
        )
      )
      def slotOnset(at: Word64) =
        HeaderRules.TimeForecast.Known(picos(onsetOf(at.toBigInt)))
      // the view's own election below is what the client reads
      def election(at: Word64) = Right(VoteElection.OutsideHorizon))
    def election(imm: LeiosImmutableTip, at: Word64): IO[LeiosVoteElections.Read] =
      IO.pure(Right(VoteElection.Leios(committee, periods)))
    def gate: Signal[IO, Boolean] = Signal.constant[IO, Boolean](true)

  // --- the property's peers ---

  /** Upstream peers that announce, then vote, as their client requires: only for what they
    * announced, once per seat, within the window; the honest ones validly, and perhaps one never.
    */
  final case class VotingPeers(
      honest: Vector[Vector[Send]],
      invalid: Option[Vector[Send]],
      verifying: FiniteDuration
  ):
    override def toString: String =
      def shown(peer: Vector[Send]): String = peer
        .map {
          case (at, LeiosNotification.Votes(vs)) => s"$at:votes ${vs.map(_.voter.index)}"
          case (at, _)                           => s"$at:announce"
        }
        .mkString(" ")
      s"honest ${honest.map(shown)}, invalid ${invalid.map(shown)}, verifying $verifying"

  final case class Covered(
      missesDeadline: Boolean,
      certified: Boolean,
      afterQuorum: Boolean,
      splitCertified: Boolean
  )

  /** `genVotingPeers`, its times on [[Grid]]. */
  val votingPeers: Gen[VotingPeers] =
    def onGrid(from: FiniteDuration, to: FiniteDuration): Gen[FiniteDuration] =
      Gen.choose(from.toMillis / Grid.toMillis, to.toMillis / Grid.toMillis).map(Grid * _)
    def peer(seats: Range, signed: (AnnouncingHeader, Int) => Vote): Gen[Vector[Send]] =
      for
        blocks <- Gen.oneOf(
          NonEmptyVector.one(some),
          NonEmptyVector.one(equivocation),
          NonEmptyVector.of(some, equivocation)
        )
        voters <- Gen.someOf(seats)
        sent <- Gen.sequence[Vector[Send], Send](
          voters.toVector.sorted.map(seat =>
            for
              block <- Gen.oneOf(blocks.toVector)
              at <- Gen.frequency(
                3 -> onGrid(2100.millis, 8950.millis),
                1 -> onGrid(8.seconds, 8950.millis)
              )
            yield vote(at, signed(block, seat))
          )
        )
      yield blocks.toVector.map(announce(_)) ++ sent.sortBy(_._1)
    // a seat without a key cannot sign validly, and the others sign with a wrong key
    def invalidly(a: AnnouncingHeader, seat: Int): Vote =
      if seat == SeatNoKey then voteOf(a, seat) else badlySigned(a, seat)
    for
      n <- Gen.choose(1, 3)
      honest <- Gen.containerOfN[Vector, Vector[Send]](n, peer(0 until SeatNoKey, voteOf))
      invalid <- Gen.oneOf(
        Gen.const(None),
        peer(0 to SeatOutside, invalidly).map(Some(_))
      )
      verifying <- onGrid(Duration.Zero, 1.second)
    yield VotingPeers(honest, invalid, verifying)
