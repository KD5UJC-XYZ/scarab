// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{IO, Resource}
import cats.effect.testkit.TestControl
import cats.mtl.{Handle, Raise}
import cats.syntax.all.*
import fs2.concurrent.SignallingRef
import fs2.io.file.Files
import java.nio.file.Path
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.{AnnouncingHeader, LeiosOutstanding, StdGen, TipCommittee}
import xyz.kd5ujc.scarab.consensus.leios.IsBigLedgerPeer
import xyz.kd5ujc.scarab.consensus.state.{ChainDepState, ProtocolState}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.crypto.bls.{BlsFixtures, RbHash, SeatId, Vote}
import xyz.kd5ujc.scarab.ledger.{LeiosHeader, PeerError}
import xyz.kd5ujc.scarab.ledger.state.{BlockIssuer, KeyHash, SlotNo, WithOrigin}
import xyz.kd5ujc.scarab.network.{
  Bearer,
  ChainSyncServer,
  FailsOnUncaught,
  HotBundle,
  LeiosFetchClient,
  LeiosNotifyClient,
  LeiosNotifyServer,
  NodeToNode,
  NodeToNodeServer,
  Peers,
  Protocols,
  Served,
  ServerHandlers,
  TxSubmissionServer
}
import xyz.kd5ujc.scarab.network.LeiosNotifyServer.{Reply, Requested}
import xyz.kd5ujc.scarab.protocol.{
  ChainSync,
  ChainSyncFixtures,
  EbPoint,
  Era,
  HfcHeader,
  LeiosFetch,
  LeiosNotify,
  TxSubmission2Fixtures
}
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word32, Word64}
import xyz.kd5ujc.scarab.storage.{
  LeiosEbNotification,
  LeiosStore,
  LeiosStoreLocks,
  LeiosStoreSuite,
  RocksLeiosStore
}

import Peers.*

/** The Leios build's LeiosNotify relay ([[NotifyLog]], [[NotifyReader]], [[LeiosNotifyLog]],
  * [[LeiosAnnounceState]], [[LeiosNotifyRelay]]) against rc-2026w49's (ouroboros-consensus a65b396b
  * `Ouroboros/Consensus/Leios/NotifyLog.hs`, `Ouroboros/Consensus/Leios/AnnounceState.hs`,
  * `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Network/NodeToNode/LeiosNotify.hs:191-223`)
  * and its tests
  * (`ouroboros-consensus-diffusion/test/consensus-test/Test/Consensus/Leios/Relay.hs:261-279,
  * 957-1050`, `Test/Consensus/NodeKernel.hs:53-112`), on the public Leios testnet's announcing
  * header 64849 and the header 64850 after it, which announces the next endorser block
  * (`fixtures/leios/testnet/headers-notable.tsv`, provenance in its README). Times are picoseconds
  * since the Unix epoch, as the relay keeps them.
  */
class LeiosNotifyRelaySuite extends FailsOnUncaught:
  import LeiosStoreSuite.{ok, allowing, body, tx, word32}

  private val dirs = ResourceFunFixture(Files.forAsync[IO].tempDirectory)
  private val source = Path.of("fixtures/leios/testnet")
  private val setup = RecordedLeiosSetup
    .fromConfigFile(source.resolve("config/config.json"))
    .fold(e => fail(e.message), identity)

  /** The fixture's headers by name, with the envelope the reference sent each in. */
  private val captured: Map[String, (Bytes, LeiosHeader)] = java.nio.file.Files
    .readAllLines(source.resolve("headers-notable.tsv"))
    .asScala
    .filter(l => l.nonEmpty && !l.startsWith("#"))
    .map(_.split('\t'))
    .map { cols =>
      val envelope = Bytes.fromHex(cols(5)).fold(e => fail(e.message), identity)
      cols(0) -> (
        envelope,
        HfcHeader.decode(envelope) match
          case Right(HfcHeader.Dijkstra(raw)) =>
            LeiosHeader.decode(raw).fold(e => fail(e.message), identity)
          case other => fail(s"unexpected header: $other")
      )
    }
    .toMap
  private val notable: Map[String, LeiosHeader] = captured.view.mapValues(_._2).toMap
  private val announcing = notable("announcing")
  private val certifying = notable("certifying")
  private def anc(header: LeiosHeader): AnnouncingHeader =
    AnnouncingHeader.of(header).getOrElse(fail("the header announces nothing"))
  private val first = anc(announcing)
  private val next = anc(certifying)
  private def announcementOf(a: AnnouncingHeader): Reply =
    Reply.Announcement(HfcHeader.Dijkstra(a.header.raw))

  /** Another header of `first` 's election, announcing another endorser block: an equivocation. */
  private val rival: AnnouncingHeader =
    first.copy(
      header = first.header.copy(hash = Bytes(Vector.fill(32)(7.toByte))),
      fields = first.fields.copy(ebHash = next.fields.ebHash)
    )

  private def w64(n: BigInt): Word64 = Word64.clamped(n)

  private def rbOf(a: AnnouncingHeader): RbHash =
    RbHash.fromBytes(a.headerHash).getOrElse(fail("not 32 bytes"))

  /** The vote of seat `seat` for `a` 's announcing block, by fixture key `key`. */
  private def voteFor(a: AnnouncingHeader, seat: Int, key: Int = 960): Vote =
    BlsFixtures.right(
      Vote.sign(BlsFixtures.key(key + seat)._1, BlsFixtures.right(SeatId.fromInt(seat)), rbOf(a))
    )

  /** `seconds` in picoseconds. */
  private def secs(seconds: BigDecimal): BigInt = (seconds * BigDecimal(10).pow(12)).toBigInt

  /** `log` after each of `appends`, in turn, where it takes it. */
  private def appending(
      log: NotifyLog,
      appends: Seq[(NotifyLog.Notification, BigInt)]
  ): NotifyLog =
    appends.foldLeft(log)((l, a) => l.appended(a._1, a._2).getOrElse(l))

  /** The notifications a reader from the start is sent, with as many requests as there are. */
  private def readAll(log: NotifyLog): List[Reply] =
    List
      .unfold(NotifyReader.start.copy(requests = log.entries.size))(r =>
        r.taken(log) match
          case (next, Some(reply)) => Some((reply, next))
          case (_, None)           => None
      )

  // --- the log, `NotifyLog.hs` ---

  test("the log prunes each notification once it is no longer worth relaying") {
    // `notifyLogAt [(9, 'a'), (300, 'b'), (5, 'c')] 6 @?= "ab"` (Relay.hs:270-271 at a65b396b)
    val (a, b, c) = (voteFor(first, 0), voteFor(first, 1), voteFor(first, 2))
    val log = appending(
      NotifyLog.empty,
      Seq(
        NotifyLog.Notification.VoteOf(a) -> secs(9),
        NotifyLog.Notification.VoteOf(b) -> secs(300),
        NotifyLog.Notification.VoteOf(c) -> secs(5)
      )
    ).pruned(secs(6))
    assertEquals(
      log.entries.values.map(_.notification).toList,
      List(NotifyLog.Notification.VoteOf(a), NotifyLog.Notification.VoteOf(b))
    )
    assertEquals(log.prunedAt, secs(6))
    // pruning at an earlier time keeps the later one it was pruned at
    assertEquals(log.pruned(secs(1)).prunedAt, secs(6))
  }

  test("the log does not take a notification it was pruned past already") {
    // `notifyLogPrunedAt 6 [(9, 'a'), (5, 'c'), (6, 'd')] @?= "ad"` (Relay.hs:272-273 at a65b396b)
    val (a, c, d) = (voteFor(first, 0), voteFor(first, 2), voteFor(first, 3))
    val pruned = NotifyLog.empty.pruned(secs(6))
    assertEquals(pruned.appended(NotifyLog.Notification.VoteOf(c), secs(5)), None)
    val log = appending(
      pruned,
      Seq(
        NotifyLog.Notification.VoteOf(a) -> secs(9),
        NotifyLog.Notification.VoteOf(c) -> secs(5),
        NotifyLog.Notification.VoteOf(d) -> secs(6)
      )
    )
    assertEquals(
      log.entries.values.map(_.notification).toList,
      List(NotifyLog.Notification.VoteOf(a), NotifyLog.Notification.VoteOf(d))
    )
  }

  test(
    "the relay offers an acquisition only at its own point, where the log holds its announcement, as long as it"
  ) {
    // `offersRelayed` (Relay.hs:274-277, 1024-1050 at a65b396b): announcements of the endorser block at its
    // point and two others, an acquisition at one point offered there, worth relaying as long as
    // its announcement; an acquisition at a point the log holds no announcement at offers nothing
    val p = first.fields.point
    val elsewhere = EbPoint(w64(p.slot.toBigInt + 1), p.hash)
    val announcedThere = appending(
      NotifyLog.empty,
      Seq(
        NotifyLog.Notification.Announcement(first) -> secs(1000),
        NotifyLog.Notification.Announcement(next) -> secs(1000)
      )
    )
    val offered = Seq(
      LeiosEbNotification.AcquiredEb(p, word32(1000)),
      LeiosEbNotification.AcquiredEbTxs(p),
      LeiosEbNotification.AcquiredEb(elsewhere, word32(1000))
    ).foldLeft(announcedThere)((l, a) => l.offered(a).getOrElse(l))
    assertEquals(
      offered.entries.values.toList.drop(2),
      List(
        NotifyLog.Entry(NotifyLog.Notification.BlockOffer(p, word32(1000)), secs(1000)),
        NotifyLog.Entry(NotifyLog.Notification.BlockTxsOffer(p), secs(1000))
      )
    )
    assertEquals(NotifyLog.empty.offered(LeiosEbNotification.AcquiredEbTxs(p)), None)
  }

  test(
    "offers expire with their announcement, and none is made at a point whose announcement did"
  ) {
    val p = first.fields.point
    val log =
      appending(NotifyLog.empty, Seq(NotifyLog.Notification.Announcement(first) -> secs(300)))
        .offered(LeiosEbNotification.AcquiredEb(p, word32(9)))
        .getOrElse(fail("no offer"))
    val expired = log.pruned(secs(300) + 1)
    assert(expired.entries.isEmpty)
    assertEquals(expired.announcedUntil, Map.empty)
    assertEquals(expired.offered(LeiosEbNotification.AcquiredEbTxs(p)), None)
    // pruned at the expiry itself, both are kept, as the pruner drops only what expired before it
    assertEquals(readAll(log.pruned(secs(300))).size, 2)
  }

  // --- one peer's reading, `leiosNotifyServer` ---

  test("a request is counted, refused where the peer holds the depth's, and a reply spends one") {
    val log = appending(NotifyLog.empty, Seq(NotifyLog.Notification.Announcement(first) -> secs(9)))
    val full = NotifyReader.start.copy(requests = 2)
    assertEquals(NotifyReader.start.requested(2).map(_.requests), Some(1))
    assertEquals(full.requested(2), None)
    val (after, reply) = full.taken(log)
    assertEquals(reply, Some(announcementOf(first)))
    assertEquals(after.requests, 1)
    // nothing more: the cursor stays past what was read
    assertEquals(after.taken(log), (after, None))
  }

  test("a peer that asks later still receives the log's notifications, in the log's order") {
    val p = first.fields.point
    val (v0, v1) = (voteFor(first, 0), voteFor(first, 1))
    val log = appending(
      NotifyLog.empty,
      Seq(
        NotifyLog.Notification.Announcement(first) -> secs(300),
        NotifyLog.Notification.VoteOf(v0) -> secs(2),
        NotifyLog.Notification.Announcement(next) -> secs(301),
        NotifyLog.Notification.VoteOf(v1) -> secs(2)
      )
    ).offered(LeiosEbNotification.AcquiredEb(p, word32(5)))
      .flatMap(_.offered(LeiosEbNotification.AcquiredEbTxs(p)))
      .getOrElse(fail("no offers"))
    assertEquals(
      readAll(log),
      List(
        announcementOf(first),
        Reply.Votes(Vector(v0)),
        announcementOf(next),
        Reply.Votes(Vector(v1)),
        Reply.BlockOffer(p, word32(5)),
        Reply.BlockTxsOffer(p)
      )
    )
  }

  test("a vote goes to a peer only after it was sent the vote's announcing block") {
    val (v0, v1) = (voteFor(first, 0), voteFor(next, 1))
    // a vote of an announcing block whose announcement the log never held, then one of `first`
    // ahead of its announcement, then one after it
    val log = appending(
      NotifyLog.empty,
      Seq(
        NotifyLog.Notification.VoteOf(v1) -> secs(2),
        NotifyLog.Notification.VoteOf(v0) -> secs(2),
        NotifyLog.Notification.Announcement(first) -> secs(300),
        NotifyLog.Notification.VoteOf(v0) -> secs(2)
      )
    )
    assertEquals(readAll(log), List(announcementOf(first), Reply.Votes(Vector(v0))))
    // a vote passed over is passed for good: a reader that found nothing more to send has its cursor
    // past it, at the log's end
    val passed = appending(log, Seq(NotifyLog.Notification.VoteOf(v1) -> secs(2)))
    val (sent, _) = NotifyReader.start.copy(requests = 3).taken(passed)._1.taken(passed)
    assertEquals(sent.taken(passed), (sent.copy(cursor = passed.end), None))
  }

  test("a vote is not sent after its deadline, once the log is pruned past it") {
    val v0 = voteFor(first, 0)
    val log = appending(
      NotifyLog.empty,
      Seq(
        NotifyLog.Notification.Announcement(first) -> secs(300),
        NotifyLog.Notification.VoteOf(v0) -> secs(2)
      )
    )
    // a reader that took the announcement before the deadline, and one that asks after it
    val (early, _) = NotifyReader.start.copy(requests = 2).taken(log)
    val pruned = log.pruned(secs(2) + 1)
    assertEquals(early.taken(pruned)._2, None)
    assertEquals(readAll(pruned), List(announcementOf(first)))
    // the log refuses a vote whose deadline it was pruned past
    assertEquals(pruned.appended(NotifyLog.Notification.VoteOf(v0), secs(2)), None)
  }

  test("an announcement is relayed until maxAnnouncementAgeSend after its onset, if no older") {
    // `relayedWithSendLimit` (Relay.hs:266-269 at a65b396b): an announcement of age 300 s is relayed until its
    // onset plus 300 s, and pruned just after; one older is not relayed at all
    val onset = secs(1)
    def relayed(age: FiniteDuration, now: BigInt): List[Reply] =
      LeiosValidAnnouncement(first, onset, age).relayedUntil
        .flatMap(NotifyLog.empty.appended(NotifyLog.Notification.Announcement(first), _))
        .fold(List.empty[Reply])(log => readAll(log.pruned(now)))
    assertEquals(relayed(300.seconds, secs(301)), List(announcementOf(first)))
    assertEquals(relayed(0.seconds, secs(301) + 1), Nil)
    assertEquals(relayed(300.seconds + 1.nanosecond, secs(0)), Nil)
  }

  // --- the announcement state, `AnnounceState.hs` ---

  /** A state whose slots all began at `onset`, with its log. */
  private def announceState(onset: BigInt = 0): IO[LeiosAnnounceState[IO]] =
    LeiosNotifyLog.create[IO].flatMap(LeiosAnnounceState.create[IO](_, _ => IO.pure(onset)))

  private def valid(a: AnnouncingHeader): LeiosValidAnnouncement =
    LeiosValidAnnouncement(a, secs(1), 0.seconds)

  test("the node relays both announcements of an election, but no third, and no repeat") {
    // "the node relays both announcements of an election, but no third" (Relay.hs:244-251 at
    // a65b396b): the second is new and proves the equivocation, a repeat and a third are not new
    val third = rival.copy(header = rival.header.copy(hash = Bytes(Vector.fill(32)(8.toByte))))
    for
      st <- announceState()
      told <- SignallingRef.of[IO, Vector[WhetherEquivocationProof]](Vector.empty)
      _ <- Vector(first, rival, first, third).traverse_(a =>
        st.onValidAnnouncement(valid(a), proof => told.update(_ :+ proof))
      )
      (log, proofs, accepted) <- (st.relayLog.current, told.get, st.get).tupled
    yield
      assertEquals(readAll(log), List(announcementOf(first), announcementOf(rival)))
      assertEquals(
        proofs,
        Vector(
          WhetherEquivocationProof.NotEquivocationProof,
          WhetherEquivocationProof.EquivocationProof
        )
      )
      assertEquals(accepted.selfPeer.live.size, 1)
  }

  dirs.test(
    "an equivocation a peer relays is relayed on, and not acted on: its point is not written"
  ) {
    // ChainSync's callback and the LeiosNotify client act only on an announcement that proves no
    // equivocation (`NodeToNode.hs:484-490`, `Network/NodeToNode/LeiosNotify.hs:97-99` at a65b396b)
    dir =>
      (store(dir), Resource.eval(LeiosAcquired.create[IO])).tupled.use { (rocks, acquired) =>
        val notifying = acquired.notifying(rocks)
        relaying(acquired).use { central =>
          for
            shared <- LeiosFetchShared.create[IO, Int](
              LeiosOutstanding.empty[Int](StdGen.mk(4), Word64.clamped(0))
            )
            processed = (a: AnnouncingHeader) =>
              LeiosChainSync.processCentrally(
                shared,
                central,
                notifying,
                e => IO.raiseError(new AssertionError(e.toString))
              )(valid(a), None)
            _ <- processed(first) *> processed(rival)
            points <- ok(notifying.scanEbPoints)
            log <- central.relayLog.current
          yield
            assertEquals(readAll(log), List(announcementOf(first), announcementOf(rival)))
            assert(points.contains(first.fields.point))
            assert(!points.contains(rival.fields.point))
        }
      }
  }

  test("an announcement of an election the node pruned is not new, and is not relayed") {
    // `prunedWhileValidating` (Relay.hs:264-265, 955-964 at a65b396b)
    for
      st <- announceState()
      published <- SignallingRef.of[IO, Int](0)
      _ <- st.prunedToImmTip(w64(first.fields.election.slot.toBigInt + 1))
      _ <- st.onValidAnnouncement(valid(first), _ => published.update(_ + 1))
      (log, count) <- (st.relayLog.current, published.get).tupled
      // the immutable tip's own election is kept, and taken
      _ <- st.prunedToImmTip(w64(next.fields.election.slot.toBigInt))
      _ <- st.onValidAnnouncement(valid(next), _ => published.update(_ + 1))
      later <- st.relayLog.current
    yield
      assertEquals(readAll(log), Nil)
      assertEquals(count, 0)
      assertEquals(readAll(later), List(announcementOf(next)))
  }

  test("an announcement too old to relay is accepted and acted on, but not relayed") {
    for
      st <- announceState()
      published <- SignallingRef.of[IO, Int](0)
      _ <- st.onValidAnnouncement(
        LeiosValidAnnouncement(first, secs(1), 300.seconds + 1.nanosecond),
        _ => published.update(_ + 1)
      )
      (log, count, has) <- (
        st.relayLog.current,
        published.get,
        st.hasAnnouncement(first.fields.election.slot, first.headerHash)
      ).tupled
    yield
      assertEquals(readAll(log), Nil)
      assertEquals(count, 1)
      assert(has)
  }

  /** `program`'s outcome under virtual time once the clock reads `at`, run whole. */
  private def at[A](
      at: FiniteDuration
  )(program: IO[A]): IO[Option[cats.effect.Outcome[cats.Id, Throwable, A]]] =
    TestControl
      .execute(program)
      .flatMap(control => control.advance(at) *> control.tickAll *> control.results)

  private def succeeded[A](outcome: Option[cats.effect.Outcome[cats.Id, Throwable, A]]): A =
    outcome match
      case Some(cats.effect.Outcome.Succeeded(a)) => a
      case other                                  => fail(s"the program did not succeed: $other")

  test("a header's announcement is aged from its slot's onset by the clock") {
    // `validHeaderAnnouncement` (Validation.hs:359-379 at a65b396b): under virtual time, the clock reads 400 s
    at(400.seconds)(
      for
        st <- announceState(onset = secs(100))
        aged <- st.validHeaderAnnouncement(first)
        _ <- st.onValidAnnouncement(aged, _ => IO.unit)
        log <- st.relayLog.current
      yield (aged, log.announcedUntil)
    ).map(outcome =>
      assertEquals(
        succeeded(outcome),
        (
          LeiosValidAnnouncement(first, secs(100), 300.seconds),
          Map(first.fields.point -> secs(400))
        )
      )
    )
  }

  // --- the server, the pruner and the vote state over one log ---

  test("a server waits for the log's next notification, and is woken by its append") {
    for
      log <- LeiosNotifyLog.create[IO]
      replies <- LeiosNotifyRelay.server(log).allocated.map(_._1)
      _ <- replies.requested.replicateA_(2)
      empty <- replies.poll
      // the server's next reply, run until it waits for the log
      control <- TestControl.execute(replies.next)
      _ <- control.tick
      waiting <- control.results
      _ <- log.append(NotifyLog.Notification.Announcement(first), secs(300))
      _ <- control.tick
      woken <- control.results
      _ <- log.append(NotifyLog.Notification.Announcement(next), secs(300))
      polled <- replies.poll
    yield
      assertEquals(empty, None)
      assertEquals(waiting, None)
      assertEquals(succeeded(woken), announcementOf(first))
      assertEquals(polled, Some(announcementOf(next)))
  }

  test(
    "the deadline pruner drops a vote at the first run after its deadline, the vote state first"
  ) {
    // `leiosDeadlinePruner` every `leiosDeadlinePrunerInterval` (NodeKernel.hs:1130-1149 at
    // a65b396b), the votes pruned before the log; under virtual time the clock starts at the epoch,
    // and the pruner runs at 0, 1, 2 and 3 s: a vote of deadline 2.5 s is kept at 2 s and gone at 3 s
    val v0 = voteFor(first, 0)
    for
      log <- LeiosNotifyLog.create[IO]
      runs <- cats.effect.Ref.of[IO, Vector[BigInt]](Vector.empty)
      _ <- log.append(NotifyLog.Notification.Announcement(first), secs(300))
      _ <- log.append(NotifyLog.Notification.VoteOf(v0), secs(2.5))
      control <- TestControl.execute(
        LeiosNotifyLog.deadlinePruner[IO](log, now => runs.update(_ :+ now))
      )
      _ <- control.tick
      _ <- control.advanceAndTick(LeiosNotifyLog.PrunerInterval).replicateA_(2)
      atTwo <- log.current
      _ <- control.advanceAndTick(LeiosNotifyLog.PrunerInterval)
      atThree <- log.current
      pruned <- runs.get
    yield
      assertEquals(readAll(atTwo), List(announcementOf(first), Reply.Votes(Vector(v0))))
      assertEquals(readAll(atThree), List(announcementOf(first)))
      assertEquals(pruned, Vector(0, 1, 2, 3).map(secs(_)))
      assertEquals(atThree.prunedAt, secs(3))
  }

  test("the vote state appends each vote it counts to the relay log until its deadline, once") {
    val v0 = voteFor(first, 0)
    for
      log <- LeiosNotifyLog.create[IO]
      votes <- LeiosVotes.create[IO](
        IO.pure(Right(Some(committee))),
        IO.pure(_ => true),
        relayLog = Some(log)
      )
      _ <- log.append(NotifyLog.Notification.Announcement(first), secs(300))
      _ <- allowed(votes.add(v0, Some(first.fields.election.slot), Some(secs(2))))
      _ <- allowed(votes.add(v0, Some(first.fields.election.slot), Some(secs(2))))
      held <- log.current
    yield assertEquals(
      held.entries.values.toList,
      List(
        NotifyLog.Entry(NotifyLog.Notification.Announcement(first), secs(300)),
        NotifyLog.Entry(NotifyLog.Notification.VoteOf(v0), secs(2))
      )
    )
  }

  /** A committee of the fixture keys 960 and 961, the seats `voteFor` signs with. */
  private val committee: TipCommittee =
    TipCommittee(
      BlsFixtures.right(
        xyz.kd5ujc.scarab.crypto.bls.Committee.honoured(
          Vector(960, 961).map(k =>
            xyz.kd5ujc.scarab.crypto.bls.Seat(
              xyz.kd5ujc.scarab.crypto.bls.Weight(xyz.kd5ujc.scarab.codec.Rational(1, 2)),
              Some(BlsFixtures.key(k)._2)
            )
          )
        )
      ),
      xyz.kd5ujc.scarab.crypto.bls.Weight(xyz.kd5ujc.scarab.codec.Rational(3, 4))
    )

  private def allowed[A](body: Raise[IO, LeiosVotesDefect] ?=> IO[A]): IO[A] =
    Handle
      .allow[LeiosVotesDefect](body)
      .rescue(e => IO.raiseError(new AssertionError(e.toString)))

  // --- the relay over the store ---

  private def store(dir: fs2.io.file.Path): Resource[IO, RocksLeiosStore[IO]] =
    LeiosStoreLocks
      .resource[IO]
      .flatMap(locks => allowing(RocksLeiosStore.resource[IO](dir / "leios", locks)))

  /** The relay's log over the notifying `store` 's notifications, its offers relayed for the
    * resource's life, and its announcement state, whose slots all began just now.
    */
  private def relaying(
      acquired: LeiosAcquired[IO]
  ): Resource[IO, LeiosAnnounceState[IO]] =
    for
      log <- Resource.eval(LeiosNotifyLog.create[IO])
      acquisitions <- acquired.notifications.subscribe
      _ <- log.relayOffers(acquisitions).background
      st <- Resource.eval(LeiosAnnounceState.create[IO](log, LeiosNotifyRelaySuite.slotsBeganNow))
    yield st

  /** The header state after `header`, as the gate leaves it ([[LeiosChainSyncSuite]]'s). */
  private def after(header: LeiosHeader): NodeHeaderState =
    val initial = ProtocolState.initial(Era.Conway, setup.identity.shelleyGenesis)
    val praos = initial.dep match
      case ChainDepState.Praos(p) => p
      case other                  => fail(s"unexpected initial protocol: $other")
    val issuer = KeyHash
      .fromBytes[BlockIssuer](Blake2b.hash224.hash(header.issuerVkey))
      .fold(e => fail(e.toString), identity)
    NodeHeaderState.Shelley(
      initial.copy(dep =
        ChainDepState.Praos2(
          xyz.kd5ujc.scarab.consensus.Praos2.State(
            praos.copy(lastSlot = WithOrigin.At(SlotNo.fromUnsigned(header.slot.toLong))),
            header.leios.announcement.map(xyz.kd5ujc.scarab.consensus.Praos2.AnnouncedBy(issuer, _))
          )
        )
      ),
      None,
      None,
      None,
      LeiosViews.bounded(Word32.wrap(260000))
    )

  /** Peer A's ChainSync handling over `central` and `store`, as the node runs it. */
  private def chainSyncOfA(
      central: LeiosChainSync.Central[IO],
      store: LeiosStore[IO]
  ): IO[LeiosChainSync[IO]] =
    (
      LeiosFetchShared.create[IO, Int](
        LeiosOutstanding.empty[Int](StdGen.mk(4), Word64.clamped(0))
      ),
      LeiosPeerVars.create[IO](IsBigLedgerPeer.NotBigLedgerPeer)
    ).mapN((shared, vars) =>
      LeiosChainSync(
        shared,
        vars,
        central,
        store,
        _ => IO.pure(None),
        e => IO.raiseError(new AssertionError(e.toString))
      )
    )

  private def peer[A](run: Raise[IO, PeerError] ?=> IO[A]): IO[A] =
    Handle
      .allow[PeerError](run)
      .rescue(e => IO.raiseError(new AssertionError(e.toString)))

  private def credited(replies: LeiosNotifyServer.Replies[IO], n: Int): IO[Unit] =
    replies.requested
      .flatMap {
        case Requested.NotExcessive => IO.unit
        case other                  => IO.raiseError(new AssertionError(other.toString))
      }
      .replicateA_(n)

  dirs.test(
    "an endorser block announced over A's ChainSync and then acquired is relayed and offered to B"
  ) { dir =>
    val p = first.fields.point
    val eb = body(2)
    (store(dir), Resource.eval(LeiosAcquired.create[IO])).tupled.use { (rocks, acquired) =>
      val notifying = acquired.notifying(rocks)
      relaying(acquired).use { central =>
        for
          a <- chainSyncOfA(central, notifying)
          replies <- LeiosNotifyRelay.server(central.relayLog).use { b =>
            for
              // B's server holds requests: the announcement A's roll-forward brings is relayed to
              // it, then the body and the closure that arrive are offered
              _ <- credited(b, 4)
              _ <- peer(a.rolledForward(announcing.dijkstraView, after(certifying)))
              _ <- ok(notifying.writeEbBody(p, eb, Vector.empty))
              _ <- ok(notifying.writeTxs(p, Vector(0 -> tx(0), 1 -> tx(1))))
              replies <- b.next.replicateA(3)
            yield replies
          }
        yield assertEquals(
          replies,
          List(
            announcementOf(first),
            Reply.BlockOffer(p, word32(eb.encoded.size.toLong)),
            Reply.BlockTxsOffer(p)
          )
        )
      }
    }
  }

  dirs.test(
    "a peer whose server starts after the store acquired receives all, in the log's order"
  ) { dir =>
    val near = first.fields.point
    val later = next.fields.point
    (store(dir), Resource.eval(LeiosAcquired.create[IO])).tupled.use { (rocks, acquired) =>
      val notifying = acquired.notifying(rocks)
      relaying(acquired).use { central =>
        for
          a <- chainSyncOfA(central, notifying)
          _ <- peer(a.rolledForward(announcing.dijkstraView, after(certifying)))
          _ <- peer(a.rolledForward(certifying.dijkstraView, after(announcing)))
          _ <- ok(notifying.writeEbBody(near, body(1), Vector.empty))
          _ <- ok(notifying.writeEbBody(later, body(2), Vector.empty))
          // the offers are relayed by the relay's own fiber: the log holds them before B starts
          _ <- central.relayLog.current.iterateUntil(_.entries.size == 4)
          replies <- LeiosNotifyRelay
            .server(central.relayLog)
            .use(b => credited(b, 4) *> b.next.replicateA(4))
        yield assertEquals(
          replies,
          List(
            announcementOf(first),
            announcementOf(next),
            Reply.BlockOffer(near, word32(body(1).encoded.size.toLong)),
            Reply.BlockOffer(later, word32(body(2).encoded.size.toLong))
          )
        )
      }
    }
  }

  dirs.test("a body already stored is offered for a point announced after it") { dir =>
    val p = first.fields.point
    val earlier = EbPoint(w64(p.slot.toBigInt - 1), p.hash)
    (store(dir), Resource.eval(LeiosAcquired.create[IO])).tupled.use { (rocks, acquired) =>
      val notifying = acquired.notifying(rocks)
      relaying(acquired).use { central =>
        for
          _ <- ok(
            notifying.writeEbPoint(earlier, word32(1)) *>
              notifying.writeEbBody(earlier, body(1), Vector.empty)
          )
          a <- chainSyncOfA(central, notifying)
          replies <- LeiosNotifyRelay.server(central.relayLog).use { b =>
            credited(b, 2) *> peer(a.rolledForward(announcing.dijkstraView, after(certifying))) *>
              b.next.replicateA(2)
          }
        yield assertEquals(
          replies,
          List(announcementOf(first), Reply.BlockOffer(p, word32(body(1).encoded.size.toLong)))
        )
      }
    }
  }

  dirs.test("the store tells each acquisition at a point once, so the log offers it once") {
    // `leiosOfferRelay` relies on the node acquiring a body, and a closure, at most once per point
    // (NotifyLog.hs:184-186 at a65b396b): a body and a closure written again, and the point
    // announced again, tell nothing more
    dir =>
      val p = first.fields.point
      (store(dir), Resource.eval(LeiosAcquired.create[IO])).tupled.use { (rocks, acquired) =>
        val notifying = acquired.notifying(rocks)
        acquired.notifications.subscribe.use { told =>
          for
            _ <- ok(notifying.writeEbPoint(p, word32(1)))
            _ <- ok(notifying.writeEbBody(p, body(1), Vector.empty))
            _ <- ok(notifying.writeTxs(p, Vector(0 -> tx(0))))
            _ <- ok(notifying.writeEbPoint(p, word32(1)))
            _ <- ok(notifying.writeEbBody(p, body(1), Vector.empty))
            _ <- ok(notifying.writeTxs(p, Vector(0 -> tx(0))))
            all <- told.tryTakeN(None)
          yield assertEquals(
            all,
            List(
              LeiosEbNotification.AcquiredEb(p, word32(body(1).encoded.size.toLong)),
              LeiosEbNotification.AcquiredEbTxs(p)
            )
          )
        }
      }
  }

  // --- a round trip with the node's LeiosNotify and LeiosFetch clients ---

  private val magic = 42L
  private val chainSource = new ChainSyncServer.Source[IO, Bytes]:
    def intersect(points: Vector[ChainSync.Point]) = IO.pure(Left(ChainSync.Tip.Origin))
    def poll = IO.pure(None)
    def await = IO.never[ChainSyncServer.Update[Bytes]]

  /** The node's server over `central` 's log and `notifying`, a client connected to it, and `use`
    * of the client's LeiosNotify and LeiosFetch, each request counted in `requests`.
    */
  private def connected[A](
      central: LeiosAnnounceState[IO],
      notifying: LeiosStore[IO],
      requests: SignallingRef[IO, Int]
  )(use: (LeiosNotifyClient[IO], LeiosFetchClient[IO]) => IO[A]): IO[Either[
    xyz.kd5ujc.scarab.network.NetworkError,
    A
  ]] =
    given LeiosNotify.AnnouncementReader = AnnouncedHeaders(BigInt(21600))
    val notifier = LeiosNotifyRelay
      .server(central.relayLog)
      .map(r =>
        new LeiosNotifyServer.Replies[IO]:
          def requested = r.requested <* requests.update(_ + 1)
          def next = r.next
          def poll = r.poll
          def pump = r.pump
      )
    val handlers = ServerHandlers[IO, Bytes](
      ChainSyncFixtures.rawItem,
      Resource.pure(chainSource),
      Peers.blocksOf((_, _) => IO.pure(Peers.unknown)),
      new TxSubmissionServer.Sink[IO]:
        def reader = TxSubmission2Fixtures.structural
        def known(id: Bytes) = IO.pure(false)
        def submit(originals: Vector[xyz.kd5ujc.scarab.protocol.TxSubmission2.EraTx])(using
            Raise[IO, xyz.kd5ujc.scarab.network.NetworkError]
        ) = IO.unit
      ,
      leiosFetch = Some(LeiosFetchStoreHandler(notifying)),
      leiosNotify = Some(notifier)
    )
    Bearer.inMemory[IO](64).flatMap { (x, y) =>
      typed(
        Served
          .accept(y, magic, handlers, NodeToNodeServer.Settings(bundle = HotBundle.Leios))
          .background
          .use(_ =>
            NodeToNode
              .warmOverWithResults[IO, Bytes, Unit](
                x,
                magic,
                ChainSyncFixtures.rawItem,
                (),
                NodeToNode.Settings(bundle = HotBundle.Leios)
              )
              .use { warm =>
                for
                  notify <- warm.mux
                    .channel(Protocols.LeiosNotify, xyz.kd5ujc.scarab.network.Mux.Role.Initiator)
                  fetch <- warm.mux
                    .channel(Protocols.LeiosFetch, xyz.kd5ujc.scarab.network.Mux.Role.Initiator)
                  result <- use(LeiosNotifyClient[IO](notify), LeiosFetchClient[IO](fetch))
                yield result
              }
          )
      )
    }

  dirs.test(
    "the LeiosNotify client is told of an announcement, the body and the closure, and fetches them"
  ) { dir =>
    val p = first.fields.point
    val eb = body(2)
    val txs = Vector(tx(0), tx(1))
    (store(dir), Resource.eval(LeiosAcquired.create[IO])).tupled.use { (rocks, acquired) =>
      val notifying = acquired.notifying(rocks)
      relaying(acquired).use { central =>
        for
          requests <- SignallingRef.of[IO, Int](0)
          a <- chainSyncOfA(central, notifying)
          result <- connected(central, notifying, requests) { (client, fetchClient) =>
            for
              // each request is held before what answers it happens
              announced <- client.requestNext.start
              _ <- requests.waitUntil(_ >= 1)
              _ <- peer(a.rolledForward(announcing.dijkstraView, after(certifying)))
              announcement <- announced.joinWithNever
              offeredBody <- client.requestNext.start
              _ <- requests.waitUntil(_ >= 2)
              _ <- ok(notifying.writeEbBody(p, eb, Vector.empty))
              bodyOffer <- offeredBody.joinWithNever
              offeredClosure <- client.requestNext.start
              _ <- requests.waitUntil(_ >= 3)
              _ <- ok(notifying.writeTxs(p, txs.zipWithIndex.map((t, i) => i -> t)))
              closureOffer <- offeredClosure.joinWithNever
              _ <- client.quit
              fetched <- fetchClient.block(p)
            yield (
              announcement.message,
              bodyOffer.message,
              closureOffer.message,
              fetched.message
            )
          }
        yield
          // the envelope the reference sent the header in, byte for byte
          val envelope = captured("announcing")._1
          assertEquals(
            result,
            Right(
              (
                LeiosNotify.Message.BlockAnnouncement(envelope),
                LeiosNotify.Message.BlockOffer(p, word32(eb.encoded.size.toLong)),
                LeiosNotify.Message.BlockTxsOffer(p),
                LeiosFetch.Message.Block(eb.encoded)
              )
            )
          )
      }
    }
  }

  dirs.test(
    "a LeiosNotify client that connects later receives the announcement, the offer and the vote, in order"
  ) { dir =>
    val p = first.fields.point
    val v0 = voteFor(first, 0)
    (store(dir), Resource.eval(LeiosAcquired.create[IO])).tupled.use { (rocks, acquired) =>
      val notifying = acquired.notifying(rocks)
      relaying(acquired).use { central =>
        for
          requests <- SignallingRef.of[IO, Int](0)
          votes <- LeiosVotes.create[IO](
            IO.pure(Right(Some(committee))),
            IO.pure(_ => true),
            relayLog = Some(central.relayLog)
          )
          a <- chainSyncOfA(central, notifying)
          // everything happens before the client connects
          _ <- peer(a.rolledForward(announcing.dijkstraView, after(certifying)))
          _ <- ok(notifying.writeEbBody(p, body(2), Vector.empty))
          _ <- central.relayLog.current.iterateUntil(_.entries.size == 2)
          deadline <- IO.realTimeInstant.map(LeiosNotifyHandling.picos(_) + secs(60))
          _ <- allowed(votes.add(v0, Some(first.fields.election.slot), Some(deadline)))
          result <- connected(central, notifying, requests) { (client, _) =>
            client.requestNext.replicateA(3).map(_.map(_.message)) <* client.quit
          }
        yield assertEquals(
          result,
          Right(
            List(
              LeiosNotify.Message.BlockAnnouncement(captured("announcing")._1),
              LeiosNotify.Message.BlockOffer(p, word32(body(2).encoded.size.toLong)),
              LeiosNotify.Message.Votes(Vector(v0), Vector(v0.encode))
            )
          )
        )
      }
    }
  }

object LeiosNotifyRelaySuite:
  /** Every slot's onset the clock's now: an announcement as fresh as it can be, which is relayed.
    */
  val slotsBeganNow: BigInt => IO[BigInt] = _ => IO.realTimeInstant.map(LeiosNotifyHandling.picos)

  /** A node's announcement state over a log of its own, whose slots all began just now. */
  def announceState: IO[LeiosAnnounceState[IO]] =
    LeiosNotifyLog.create[IO].flatMap(LeiosAnnounceState.create[IO](_, slotsBeganNow))
