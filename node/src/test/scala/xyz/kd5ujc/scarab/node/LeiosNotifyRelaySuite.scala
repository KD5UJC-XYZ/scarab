// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.data.NonEmptyVector
import cats.effect.{IO, Ref, Resource}
import cats.mtl.{Handle, Raise}
import cats.syntax.all.*
import fs2.concurrent.SignallingRef
import fs2.io.file.Files
import java.nio.file.Path
import org.scalacheck.Gen
import org.scalacheck.rng.Seed
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.consensus.leios.{
  AcquiredFrom,
  AddVoteResult,
  AnnouncingHeader,
  BytesSize,
  LeiosAcquisition,
  LeiosNotice,
  LeiosNotifyLog,
  LeiosVoteCheck,
  TipCommittee
}
import xyz.kd5ujc.scarab.consensus.state.{ChainDepState, ProtocolState}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.crypto.bls.{BlsFixtures, Committee, RbHash, Seat, SeatId, Vote, Weight}
import xyz.kd5ujc.scarab.ledger.{LeiosHeader, PeerError}
import xyz.kd5ujc.scarab.ledger.state.{BlockIssuer, KeyHash, SlotNo, WithOrigin}
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.network.{
  Bearer,
  ChainSyncServer,
  DiffTime,
  FailsOnUncaught,
  LeiosFetchClient,
  LeiosNotifyClient,
  LeiosNotifyServer,
  Mux,
  NetworkError,
  NodeToNode,
  Peers,
  Protocols,
  Served,
  ServerHandlers,
  Settled,
  TxSubmissionServer
}
import xyz.kd5ujc.scarab.network.LeiosNotifyServer.{Reply, Requested}
import xyz.kd5ujc.scarab.node.leiosfetch.Readiness
import xyz.kd5ujc.scarab.protocol.{
  ReferenceBuild,
  ChainSync,
  ChainSyncFixtures,
  EbPoint,
  Era,
  HfcHeader,
  LeiosFetch,
  LeiosNotify,
  ReferenceBuild,
  TxSubmission2Fixtures
}
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word32, Word64}
import xyz.kd5ujc.scarab.storage.{LeiosEb, LeiosStoreLocks, LeiosStoreSuite, RocksLeiosStore}

import Peers.*

/** The Leios build's LeiosNotify servers over the node's log of what it relays
  * ([[LeiosNotifyRelay]], [[LeiosCentral]], [[LeiosRelayed]]) against `leiosNotifyServer`
  * (`Network/NodeToNode/LeiosNotify.hs:189-225` at ouroboros-consensus ee9649b0),
  * `onValidAnnouncement` (`Leios/AnnounceState.hs:111-144`), `recordVote`
  * (`Leios/VoteState.hs:351-372`) and `leiosOfferRelay` (`Leios/NotifyLog.hs:229-246`), on the
  * public Leios testnet's announcing header 64849 and the header 64850 after it, which announces
  * the next endorser block (`fixtures/leios/testnet/headers-notable.tsv`, provenance in its
  * README).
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

  /** Another header of `a` 's election, announcing another endorser block: an equivocation. */
  private val rival: AnnouncingHeader =
    first.copy(
      header = first.header.copy(hash = Bytes(Vector.fill(32)(7.toByte))),
      fields = first.fields.copy(ebHash = next.fields.ebHash)
    )

  private def w64(n: BigInt): Word64 = Word64.clamped(n)
  private def picos(d: FiniteDuration): BigInt = BigInt(d.toNanos) * 1000

  private lazy val keys = Vector.tabulate(20)(i => BlsFixtures.key(960 + i))

  /** Twenty seats, whose votes never reach the quorum. */
  private lazy val committee = TipCommittee(
    BlsFixtures.right(
      Committee.honoured(keys.map((_, vk) => Seat(Weight(Rational(1, 40)), Some(vk))))
    ),
    Weight(Rational(3, 4))
  )

  /** Seat `i` 's vote for `a` 's block. */
  private def voteOf(i: Int, a: AnnouncingHeader = first): Vote = BlsFixtures.right(
    Vote.sign(
      keys(i)._1,
      BlsFixtures.right(SeatId.fromInt(i)),
      RbHash.fromBytes(a.headerHash).getOrElse(fail("not 32 bytes"))
    )
  )
  private def votes(first: Vote, more: Vote*): Reply =
    Reply.Votes(NonEmptyVector(first, more.toVector))

  /** `vote` recorded as the vote state records a vote it validated, relayed until `until`. */
  private def recorded(
      relayed: LeiosRelayed.Cell[IO],
      vote: Vote,
      until: BigInt = BigInt(10).pow(30)
  ): IO[AddVoteResult] =
    relayed.commit { held =>
      val (next, result, _) = held.recorded(
        vote,
        Weight(Rational(1, 40)),
        committee,
        first.fields.election.slot,
        until
      )
      (next, result, Readiness.Notice.Quiet)
    }

  /** Every reply `replies` has now, in order. */
  private def ready(replies: LeiosNotifyServer.Replies[IO]): IO[Vector[Reply]] =
    replies.poll.flatMap(_.fold(IO.pure(Vector.empty))(r => ready(replies).map(r +: _)))

  /** What a peer that connects now is served. */
  private def connecting(relayed: LeiosRelayed.Cell[IO]): IO[Vector[Reply]] =
    LeiosNotifyRelay.server(relayed).flatMap(ready)

  // --- one peer's server ---

  test("a peer's requests are bounded by those not answered yet, and only by them") {
    // `increment` (`LeiosNotify.hs:201-207` at ouroboros-consensus ee9649b0)
    for
      central <- LeiosCentral.create[IO]
      replies <- LeiosNotifyRelay.server(central.relayed, depth = 2)
      two <- replies.requested.replicateA(2)
      third <- replies.requested
      _ <- LeiosFetchRig.announced(central, ShouldRelay.DoRelay, first)
      _ <- replies.next
      again <- replies.requested.replicateA(2)
    yield
      assertEquals(two, List.fill(2)(Requested.NotExcessive))
      assertEquals(third, Requested.Excessive(2))
      assertEquals(again, List(Requested.NotExcessive, Requested.Excessive(2)))
  }

  test("a peer that connects later is served all that is still relayed, in its order") {
    val p = first.fields.point
    for
      central <- LeiosCentral.create[IO]
      relayed = central.relayed
      early <- LeiosNotifyRelay.server(relayed)
      _ <- LeiosFetchRig.announcedUntil(central, Some(picos(9.seconds)), first)
      _ <- recorded(relayed, voteOf(0), picos(5.seconds))
      _ <- LeiosNotifyRelay.appended(relayed)(_.offer(LeiosAcquisition.EbTxs(p)))
      _ <- recorded(relayed, voteOf(1), picos(9.seconds))
      before <- connecting(relayed)
      _ <- LeiosNotifyRelay.pruned(relayed, picos(6.seconds))
      after <- connecting(relayed)
      // one connected from the start, reading only now, misses what was pruned and nothing else
      slow <- ready(early)
      _ <- LeiosNotifyRelay.pruned(relayed, picos(10.seconds))
      late <- connecting(relayed)
    yield
      assertEquals(
        before,
        Vector(announcementOf(first), votes(voteOf(0)), Reply.BlockTxsOffer(p), votes(voteOf(1)))
      )
      assertEquals(
        after,
        Vector(announcementOf(first), Reply.BlockTxsOffer(p), votes(voteOf(1)))
      )
      assertEquals(slow, after)
      assertEquals(late, Vector.empty)
  }

  test("votes that follow one another go in one message, at most maxLeiosVotesPerMessage") {
    // `serveNext` (`LeiosNotify.hs:209-225` at ouroboros-consensus ee9649b0)
    val p = first.fields.point
    for
      central <- LeiosCentral.create[IO]
      relayed = central.relayed
      _ <- LeiosFetchRig.announced(central, ShouldRelay.DoRelay, first)
      _ <- (0 until 18).toVector.traverse_(i => recorded(relayed, voteOf(i)))
      _ <- LeiosNotifyRelay.appended(relayed)(_.offer(LeiosAcquisition.EbTxs(p)))
      _ <- recorded(relayed, voteOf(18))
      served <- connecting(relayed)
    yield assertEquals(
      served,
      Vector(
        announcementOf(first),
        votes(voteOf(0), (1 until 16).map(voteOf(_))*),
        votes(voteOf(16), voteOf(17)),
        Reply.BlockTxsOffer(p),
        votes(voteOf(18))
      )
    )
  }

  test("a server waits for what comes next, over a pruning, and misses none of it") {
    Settled(settle =>
      for
        central <- LeiosCentral.create[IO]
        relayed = central.relayed
        replies <- LeiosNotifyRelay.server(relayed)
        got <- IO.ref(Vector.empty[Reply])
        _ <- replies.next
          .flatMap(r => got.update(_ :+ r))
          .foreverM
          .background
          .surround(
            for
              _ <- settle *> LeiosNotifyRelay.pruned(relayed, BigInt(1)) *> settle
              none <- got.get
              _ <- LeiosFetchRig.announced(central, ShouldRelay.DoRelay, first) *> settle
              one <- got.get
              _ <- recorded(relayed, voteOf(0)) *> settle
              _ <- recorded(relayed, voteOf(1)) *> settle
              all <- got.get
            yield
              assertEquals(none, Vector.empty)
              assertEquals(one, Vector(announcementOf(first)))
              assertEquals(
                all,
                Vector(announcementOf(first), votes(voteOf(0)), votes(voteOf(1)))
              )
          )
      yield ()
    )
  }

  // --- what is appended to the log ---

  test("both announcements of an election are relayed, no repeat and no third, each once logged") {
    for
      central <- LeiosCentral.create[IO]
      // what a peer would be served as each is published locally, and the elections counted then
      seen <- IO.ref(Vector.empty[Vector[Reply]])
      local = connecting(central.relayed).flatMap(r => seen.update(_ :+ r))
      third = rival.copy(header = rival.header.copy(hash = Bytes(Vector.fill(32)(8.toByte))))
      _ <- Vector(first, rival, first, third).traverse_(
        LeiosFetchRig.announced(central, ShouldRelay.DoRelay, _, local)
      )
      served <- connecting(central.relayed)
      published <- seen.get
    yield
      val both = Vector(announcementOf(first), announcementOf(rival))
      assertEquals(served, both)
      assertEquals(published, Vector(both.take(1), both))
  }

  test("an announcement not to be relayed is counted and published, and sent to nobody") {
    for
      central <- LeiosCentral.create[IO]
      published <- SignallingRef.of[IO, Int](0)
      _ <- LeiosFetchRig.announced(
        central,
        ShouldRelay.DoNotRelay,
        first,
        published.update(_ + 1)
      )
      (served, count, st) <- (connecting(central.relayed), published.get, central.get).tupled
    yield
      assertEquals(served, Vector.empty)
      assertEquals(count, 1)
      assertEquals(st.selfPeer.live.keySet, Set(first.fields.election))
  }

  // `prunedWhileValidating` (`Relay.hs:968-975` at ouroboros-consensus ee9649b0)
  test("the node does not relay an announcement of an election pruned while validating it") {
    for
      central <- LeiosCentral.create[IO]
      _ <- central.update(_.prunedToImmTip(w64(first.fields.election.slot.toBigInt + 1)))
      _ <- LeiosFetchRig.announced(central, ShouldRelay.DoRelay, first)
      (served, st) <- (connecting(central.relayed), central.get).tupled
    yield
      assertEquals(served, Vector.empty)
      assert(st.selfPeer.live.isEmpty)
  }

  /** `relayedWithSendLimit` (`Relay.hs:977-995` at ouroboros-consensus ee9649b0): what is relayed
    * of a new announcement `age` old, its slot begun 1 s in, once the log is pruned at `now`.
    */
  private def relayedWithSendLimit(
      send: Int,
      age: FiniteDuration,
      now: FiniteDuration
  ): IO[Vector[Reply]] =
    val onset = picos(1.second)
    for
      central <- LeiosCentral.create[IO]
      until = ShouldRelay.until(
        LeiosNotifyRelaySuite.limits(send, 600),
        onset,
        onset + picos(age)
      )
      _ <- LeiosFetchRig.announcedUntil(central, until, first)
      _ <- LeiosNotifyRelay.pruned(central.relayed, picos(now))
      served <- connecting(central.relayed)
    yield served

  test("the node relays no announcement older than its configured limit") {
    Vector(5, 20)
      .traverse(relayedWithSendLimit(_, 10.seconds, 0.seconds))
      .map(assertEquals(_, Vector(Vector.empty, Vector(announcementOf(first)))))
  }

  test("the node relays an announcement until its configured limit after its slot began") {
    Vector(21.seconds, 21.seconds + 1.milli)
      .traverse(relayedWithSendLimit(20, 0.seconds, _))
      .map(assertEquals(_, Vector(Vector(announcementOf(first)), Vector.empty)))
  }

  test("acquisition after subscription survives relay worker startup") {
    // `offersRelayedWhen True` (`Relay.hs:1043-1066` at ouroboros-consensus ee9649b0): acquired
    // before the relay runs, and offered once it does
    val p = first.fields.point
    Settled(settle =>
      for
        central <- LeiosCentral.create[IO]
        acquisitions <- LeiosAcquisitions.create[IO]
        acquired <- acquisitions.subscribed
        _ <- LeiosFetchRig.announced(central, ShouldRelay.DoRelay, first)
        _ <- acquisitions.emit(Vector(acquiredBody(p, body(1)), LeiosAcquisition.EbTxs(p)))
        served <- LeiosNotifyRelay
          .offerRelay(acquired, central.relayed)
          .background
          .surround(settle *> connecting(central.relayed))
      yield assertEquals(
        served,
        Vector(announcementOf(first), offerOf(p, body(1)), Reply.BlockTxsOffer(p))
      )
    )
  }

  // --- the servers over the store ---

  private def store(dir: fs2.io.file.Path): Resource[IO, RocksLeiosStore[IO]] =
    LeiosStoreLocks
      .resource[IO]
      .flatMap(locks => allowing(RocksLeiosStore.resource[IO](dir / "leios", locks)))

  /** A peer's server over `central`, and the relay of the offers of what `acquisitions` broadcasts
    * running for the resource's life.
    */
  private def served(
      central: LeiosChainSync.Central[IO],
      acquisitions: LeiosAcquisitions[IO]
  ): Resource[IO, LeiosNotifyServer.Replies[IO]] =
    Resource
      .eval(acquisitions.subscribed)
      .flatMap(LeiosNotifyRelay.offerRelay(_, central.relayed).background)
      .evalMap(_ => LeiosNotifyRelay.server(central.relayed))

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

  /** `eb` 's body acquired at `point` from a peer, as the fetch logic emits it. */
  private def acquiredBody(point: EbPoint, eb: LeiosEb): LeiosAcquisition =
    LeiosAcquisition.Eb(
      point,
      BytesSize.wrap(eb.encoded.size.toLong),
      eb.transactions.toVector.map((_, size) => BigInt(size.toLong)).sum,
      AcquiredFrom.Fetched(None)
    )

  /** Peer A's ChainSync handling over `central`, as the node runs it, each slot beginning where
    * `slotOnset` places it (by default as the clock reads).
    */
  private def chainSyncOfA(
      central: LeiosChainSync.Central[IO],
      slotOnset: BigInt => IO[BigInt] = LeiosNotifyRelaySuite.justBegun,
      limits: LeiosAnnouncementAgeLimits = LeiosAnnouncementAgeLimits.Default
  ): IO[LeiosChainSync[IO]] =
    LeiosFetchRig.shared.map(
      LeiosChainSync(
        _,
        LeiosPeerLifetimeId(1, 0),
        central,
        _ => IO.pure(None),
        slotOnset,
        limits
      )
    )

  private def peer[A](run: Raise[IO, PeerError] ?=> IO[A]): IO[A] =
    Handle
      .allow[PeerError](run)
      .rescue(e => IO.raiseError(new AssertionError(e.toString)))

  private def offerOf(point: EbPoint, eb: LeiosEb): Reply =
    Reply.BlockOffer(point, word32(eb.encoded.size.toLong))

  /** The replies up to `last`, with it. */
  private def upToReply(replies: LeiosNotifyServer.Replies[IO], last: Reply): IO[Vector[Reply]] =
    replies.next.flatMap(r =>
      if r == last then IO.pure(Vector(r)) else upToReply(replies, last).map(r +: _)
    )

  private def credited(replies: LeiosNotifyServer.Replies[IO], n: Int): IO[Unit] =
    replies.requested
      .flatMap {
        case Requested.NotExcessive => IO.unit
        case other                  => IO.raiseError(new AssertionError(other.toString))
      }
      .replicateA_(n)

  test(
    "an endorser block announced over A's ChainSync and then acquired is relayed and offered to B"
  ) {
    val p = first.fields.point
    val eb = body(2)
    LeiosAcquisitions.create[IO].flatMap { acquisitions =>
      for
        central <- LeiosCentral.create[IO]
        a <- chainSyncOfA(central)
        replies <- served(central, acquisitions).use { b =>
          for
            // B's server runs and holds requests: the announcement A's roll-forward brings is
            // relayed to it, then the body and the closure that arrive are offered
            _ <- credited(b, 4)
            _ <- peer(a.rolledForward(announcing.dijkstraView, after(certifying)))
            _ <- acquisitions.emit(Vector(acquiredBody(p, eb)))
            _ <- acquisitions.emit(Vector(LeiosAcquisition.EbTxs(p)))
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

  test(
    "an announcement over ChainSync older than maxAnnouncementAgeSend is counted but not relayed, nor offered"
  ) {
    // rc-2026w49 accepts the announcement of a header ChainSync validated as one from a LeiosNotify
    // peer, relayed only while at most `maxAnnouncementAgeSend` old (ouroboros-consensus a65b396b
    // `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Network/NodeToNode.hs:479-490`,
    // `Ouroboros/Consensus/Leios/AnnounceState.hs:117-131`), as a catching-up node's roll-forwards
    // are not: a downstream rc-2026w49 client disconnects a peer that relays one older than its
    // `maxAnnouncementAgeRecv` or before its immutable tip. The announcing header's slot began at
    // the Unix epoch, the certifying header's now. An announcement relayed is queued before the
    // roll-forward returns, and an offer only follows an announcement queued to the peer, so the
    // replies after both roll-forwards and acquisitions are the whole answer.
    val old = first.fields.point
    val fresh = next.fields.point
    LeiosAcquisitions.create[IO].flatMap { acquisitions =>
      val onsets = (slot: BigInt) =>
        if slot == announcing.slot then IO.pure(BigInt(0))
        else LeiosNotifyRelaySuite.justBegun(slot)
      for
        central <- LeiosCentral.create[IO]
        a <- chainSyncOfA(central, onsets)
        replies <- served(central, acquisitions).use { b =>
          for
            _ <- credited(b, 4)
            _ <- peer(a.rolledForward(announcing.dijkstraView, after(certifying)))
            _ <- peer(a.rolledForward(certifying.dijkstraView, after(announcing)))
            _ <- acquisitions.emit(Vector(acquiredBody(old, body(1))))
            _ <- acquisitions.emit(Vector(acquiredBody(fresh, body(2))))
            replies <- b.next.replicateA(2)
            rest <- b.poll
          yield (replies, rest)
        }
        counted <- central.get
      yield
        assertEquals(
          replies,
          (
            List(
              announcementOf(next),
              Reply.BlockOffer(fresh, word32(body(2).encoded.size.toLong))
            ),
            None
          )
        )
        // counted as the node's own, so a repeat is no news, and published locally
        assert(counted.selfPeer.extendLive(first.fields.election, first).isLeft)
    }
  }

  test("configured age limits decide what ChainSync's announcements relay, and what is offered") {
    // the announcing header's slot began eleven seconds ago, which the default limits relay and
    // offer at, and these do not; the certifying header's began now
    val tight = LeiosNotifyRelaySuite.limits(10, 20)
    val old = first.fields.point
    val fresh = next.fields.point
    val onsets = (slot: BigInt) =>
      LeiosNotifyRelaySuite
        .justBegun(slot)
        .map(now => if slot == announcing.slot then now - BigInt(10).pow(12) * 11 else now)
    def replies(limits: LeiosAnnouncementAgeLimits) =
      LeiosAcquisitions.create[IO].flatMap { acquisitions =>
        for
          central <- LeiosCentral.create[IO]
          a <- chainSyncOfA(central, onsets, limits)
          replies <- served(central, acquisitions).use { b =>
            for
              _ <- credited(b, 5)
              _ <- peer(a.rolledForward(announcing.dijkstraView, after(certifying)))
              _ <- peer(a.rolledForward(certifying.dijkstraView, after(announcing)))
              _ <- acquisitions.emit(Vector(acquiredBody(old, body(1))))
              _ <- acquisitions.emit(Vector(acquiredBody(fresh, body(2))))
              // the fresh offer is the last reply, whatever came before it
              upTo <- upToReply(b, offerOf(fresh, body(2)))
              rest <- b.poll
            yield (upTo, rest)
          }
        yield replies
      }
    val freshOffer = offerOf(fresh, body(2))
    (replies(LeiosAnnouncementAgeLimits.Default), replies(tight)).flatMapN {
      (untouched, notRelayed) =>
        IO {
          assertEquals(
            untouched,
            (
              Vector(
                announcementOf(first),
                announcementOf(next),
                offerOf(old, body(1)),
                freshOffer
              ),
              None
            )
          )
          assertEquals(notRelayed, (Vector(announcementOf(next), freshOffer), None))
        }
    }
  }

  test("every endorser block announced is offered, one slot past the immutable tip too") {
    // rc-2026w49 offers what the node acquires wherever its announcement is still relayed, with no
    // lead from the immutable tip (`leiosOfferRelay`, ouroboros-consensus a65b396b
    // `Ouroboros/Consensus/Leios/NotifyLog.hs:180-217`)
    val near = first.fields.point
    val later = next.fields.point
    val tip = w64(near.slot.toBigInt - 1)
    LeiosAcquisitions.create[IO].flatMap { acquisitions =>
      for
        central <- LeiosCentral.create[IO]
        _ <- central.update(_.prunedToImmTip(tip))
        a <- chainSyncOfA(central)
        replies <- served(central, acquisitions).use { b =>
          for
            _ <- credited(b, 4)
            _ <- peer(a.rolledForward(announcing.dijkstraView, after(certifying)))
            _ <- peer(a.rolledForward(certifying.dijkstraView, after(announcing)))
            _ <- acquisitions.emit(Vector(acquiredBody(near, body(1))))
            _ <- acquisitions.emit(Vector(acquiredBody(later, body(2))))
            replies <- b.next.replicateA(4)
          yield replies
        }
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

  test("what is acquired at one point of a hash is offered at no other point of it") {
    // rc-2026w49 fetches each point on its own, so that a point is held to its own slot's bounds,
    // and offers only what it acquired at a point (`LeiosOutstanding`'s `ebState`,
    // ouroboros-consensus d6856cd1 `Ouroboros/Consensus/MiniProtocol/LeiosFetch/Decision.hs:
    // 382-390`; `leiosOfferRelay`, `Ouroboros/Consensus/Leios/NotifyLog.hs:200-217`): the endorser
    // block acquired at `earlier` is never offered at `p`, a slot whose bound may be lower. The
    // next endorser block's body is offered after both announcements: the relay takes the
    // acquisitions in order, so nothing for `p` comes before or after it.
    val p = first.fields.point
    val earlier = EbPoint(w64(p.slot.toBigInt - 1), p.hash)
    val later = next.fields.point
    LeiosAcquisitions.create[IO].flatMap { acquisitions =>
      for
        central <- LeiosCentral.create[IO]
        a <- chainSyncOfA(central)
        replies <- served(central, acquisitions).use { b =>
          for
            _ <- credited(b, 4)
            _ <- peer(a.rolledForward(announcing.dijkstraView, after(certifying)))
            _ <- peer(a.rolledForward(certifying.dijkstraView, after(announcing)))
            _ <- acquisitions.emit(
              Vector(acquiredBody(earlier, body(1)), LeiosAcquisition.EbTxs(earlier))
            )
            _ <- acquisitions.emit(Vector(acquiredBody(later, body(2))))
            replies <- b.next.replicateA(3)
            rest <- b.poll
          yield (replies, rest)
        }
      yield assertEquals(
        replies,
        (
          List(
            announcementOf(first),
            announcementOf(next),
            Reply.BlockOffer(later, word32(body(2).encoded.size.toLong))
          ),
          None
        )
      )
    }
  }

  // `leiosDeadlinePruner` (`NodeKernel.hs:1072-1097`) and `appendNotifyLog`
  // (`Leios/NotifyLog.hs:129-138`) at ouroboros-consensus ee9649b0
  test("an offer and a vote are relayed until they are pruned at a time past theirs") {
    val p = first.fields.point
    val until = LeiosAnnouncementAgeLimits.Default.relayedUntil(BigInt(0))
    def relayed(prunedAt: BigInt): IO[Vector[Reply]] =
      for
        central <- LeiosCentral.create[IO]
        _ <- LeiosFetchRig.announcedUntil(central, Some(until), first)
        _ <- LeiosNotifyRelay.pruned(central.relayed, prunedAt)
        _ <- LeiosNotifyRelay.appended(central.relayed)(_.offer(acquiredBody(p, body(1))))
        _ <- recorded(central.relayed, voteOf(0), until)
        served <- connecting(central.relayed)
      yield served
    (relayed(until), relayed(until + 1)).mapN { (at, past) =>
      assertEquals(at, Vector(announcementOf(first), offerOf(p, body(1)), votes(voteOf(0))))
      assertEquals(past, Vector.empty)
    }
  }

  test("the deadline pruner prunes votes, then the log, then the peers, every second") {
    Settled.advanced((_, advance) =>
      for
        relayed <- LeiosRelayed.create[IO]
        // a notification that expires at each second's half, so that the log says when it was pruned
        _ <- (0 to 2).toVector.traverse_(i =>
          LeiosNotifyRelay.appended(relayed)(
            _.append(LeiosNotice.Voted(voteOf(i)), picos(i.seconds + 500.millis))
          )
        )
        // each time votes are pruned at, with what the log held then
        seen <- IO.ref(Vector.empty[(BigInt, Int)])
        peers <- IO.ref(Vector.empty[(BigInt, Int)])
        told = (to: Ref[IO, Vector[(BigInt, Int)]]) =>
          (now: BigInt) => relayed.get.flatMap(held => to.update(_ :+ (now -> held.log.size)))
        _ <- LeiosNotifyRelay
          .deadlinePruner(relayed, told(seen), told(peers))
          .background
          .surround(advance(2700.millis))
        pruned <- seen.get
        after <- peers.get
        last <- relayed.get.map(_.log.size)
      yield
        assertEquals(
          after,
          Vector(picos(0.seconds) -> 3, picos(1.second) -> 2, picos(2.seconds) -> 1)
        )
        assertEquals(
          pruned,
          Vector(picos(0.seconds) -> 3, picos(1.second) -> 3, picos(2.seconds) -> 2)
        )
        assertEquals(last, 1)
    )
  }

  // `prop_leiosDeadlinePrunerRace` (`Test/Consensus/NodeKernel.hs` at ouroboros-consensus
  // ee9649b0): each step is one change of one state, so these are every interleaving
  test("a vote recorded as the pruner runs is refused, or is in the log until the pruner's turn") {
    val until = picos(9.seconds)
    val now = until + 1
    val prunings: Vector[LeiosRelayed => LeiosRelayed] = Vector(
      held => held.copy(votes = held.votes.prunedVotes(now)),
      _.logging(_.pruned(now))
    )
    def outcome(at: Int): (AddVoteResult, Int, Int) =
      val before = prunings.take(at).foldLeft(LeiosRelayed.empty)((held, prune) => prune(held))
      val (next, result, _) =
        before.recorded(
          voteOf(0),
          Weight(Rational(1, 40)),
          committee,
          first.fields.election.slot,
          until
        )
      val after = prunings.drop(at).foldLeft(next)((held, prune) => prune(held))
      (result, next.log.size, after.log.size)
    outcome(0) match
      case (AddVoteResult.Added(_, _), logged, left) => assertEquals((logged, left), (1, 0))
      case other                                     => fail(s"not counted: $other")
    assertEquals(outcome(1), (AddVoteResult.ArrivedTooLate, 0, 0))
    assertEquals(outcome(2), (AddVoteResult.ArrivedTooLate, 0, 0))
  }

  // `prop_keepsUnexpired` (`Test/Consensus/Leios/VoteState.hs` at ouroboros-consensus ee9649b0):
  // votes that arrive over time, each for a slot begun at most two windows before, the votes pruned
  // as each arrives; an announcing block is of one slot here, as on a chain
  test("the node keeps the first vote of each seat in every election still worth relaying") {
    val window = 10.seconds
    def until(slot: Int): BigInt = picos(slot.seconds + window)
    val arrivals = Gen.listOf(
      for
        gap <- Gen.choose(0, 2000)
        age <- Gen.choose(0, 2 * window.toMillis.toInt)
        tag <- Gen.choose(0, 3)
        seat <- Gen.choose(0, 2)
      yield (gap, age, tag, seat)
    )
    (0 until 100).foreach { n =>
      val votes = arrivals
        .pureApply(Gen.Parameters.default, Seed(1812L + n))
        .toVector
        .mapAccumulate(0) { case (before, (gap, age, tag, seat)) =>
          val at = before + gap
          val slot = (at - age).max(0) / 1000
          val vote = voteOf(seat).copy(announcingRbHash =
            RbHash
              .fromBytes(LeiosSyntheticHeaders.tagged(tag, slot))
              .getOrElse(fail("not 32 bytes"))
          )
          (at, (picos(at.millis), slot, vote))
        }
        ._2
      val (held, recorded) = votes.mapAccumulate(LeiosRelayed.empty) {
        case (held, (at, slot, vote)) =>
          val (next, result, _) = held
            .copy(votes = held.votes.prunedVotes(at))
            .recorded(vote, Weight.zero, committee, w64(slot), until(slot))
          result match
            case AddVoteResult.Added(_, _) => (next, Some(slot -> vote))
            case _                         => (next, None)
      }
      val lastPruned = votes.lastOption.fold(BigInt(0))(_._1)
      val first = votes
        .collect { case (at, slot, vote) if at <= until(slot) => (slot, vote) }
        .distinctBy((slot, vote) => (slot, vote.voter))
      // recorded once each, the first of each seat, and each appended to the log as it was
      assertEquals(recorded.flatten, first, s"schedule $n")
      assertEquals(
        Vector.unfold(LeiosNotifyLog.Start)(held.log.next),
        first.map((_, vote) => LeiosNotice.Voted(vote)),
        s"schedule $n"
      )
      // and kept while the last pruning left it worth relaying
      assertEquals(
        first.filter((slot, vote) => held.votes.seenIn(w64(slot), vote)),
        first.filter((slot, _) => until(slot) >= lastPruned),
        s"schedule $n"
      )
    }
  }

  // `prop_leiosDeadlinePrunerInterval` (`Test/Consensus/NodeKernel.hs` at ouroboros-consensus
  // ee9649b0)
  test("the pruner's interval is a small part of the grace a peer allows what it is sent") {
    val tenfold = picos(LeiosNotifyRelay.DeadlinePrunerInterval) * 10
    val limits = LeiosAnnouncementAgeLimits.Default
    assert(tenfold <= picos(LeiosVoteCheck.VoteLateGrace))
    assert(limits.accepts(300.seconds + LeiosNotifyRelay.DeadlinePrunerInterval * 10))
  }

  test("what a node keeps for its peers is a count and a place in the log, whatever they do") {
    for
      central <- LeiosCentral.create[IO]
      relayed = central.relayed
      _ <- LeiosFetchRig.announcedUntil(central, Some(picos(9.seconds)), first)
      _ <- recorded(relayed, voteOf(0), picos(9.seconds))
      // peers that request nothing, all they may, and that read half
      servers <- LeiosNotifyRelay.server(relayed).replicateA(30)
      _ <- servers.drop(10).traverse_(credited(_, LeiosNotifyServer.PipelineDepth))
      _ <- servers.drop(20).traverse_(_.next)
      held <- relayed.get.map(_.log.size)
      _ <- LeiosNotifyRelay.pruned(relayed, picos(10.seconds))
      left <- relayed.get.map(_.log.size)
    yield assertEquals((held, left), (2, 0))
  }

  // --- a round trip with the node's LeiosNotify and LeiosFetch clients ---

  private val magic = 42L
  private val chainSource = new ChainSyncServer.Source[IO, Bytes]:
    def intersect(points: Vector[ChainSync.Point]) = IO.pure(Left(ChainSync.Tip.Origin))
    def poll = IO.pure(None)
    def await = IO.never[ChainSyncServer.Update[Bytes]]

  dirs.test(
    "the LeiosNotify client is told of an announcement, the body and the closure, and fetches them"
  ) { dir =>
    val p = first.fields.point
    val eb = body(2)
    val txs = Vector(tx(0), tx(1))
    given LeiosNotify.AnnouncementReader = AnnouncedHeaders(BigInt(21600), ReferenceBuild.Leios)
    (store(dir), Resource.eval(LeiosAcquisitions.create[IO])).tupled.use { (rocks, acquisitions) =>
      for
        central <- LeiosCentral.create[IO]
        requests <- SignallingRef.of[IO, Int](0)
        a <- chainSyncOfA(central)
        // the replies of each run, the requests they count observed
        relaying <- acquisitions.subscribed
        notifier = LeiosNotifyRelay
          .server(central.relayed)
          .map(r =>
            new LeiosNotifyServer.Replies[IO]:
              def requested = r.requested <* requests.update(_ + 1)
              def next = r.next
              def poll = r.poll
          )
        handlers = ServerHandlers[IO, Bytes](
          ChainSyncFixtures.rawItem,
          Resource.pure(chainSource),
          Peers.blocksOf((_, _) => IO.pure(Peers.unknown)),
          new TxSubmissionServer.Sink[IO]:
            def reader = TxSubmission2Fixtures.structural
            def known(id: Bytes) = IO.pure(false)
            def submit(originals: Vector[xyz.kd5ujc.scarab.protocol.TxSubmission2.EraTx])(using
                Raise[IO, NetworkError]
            ) = IO.pure(0)
          ,
          leiosFetch = Some(LeiosFetchStoreHandler(rocks)),
          leiosNotify = Some(notifier)
        )
        (x, y) <- Bearer.inMemory[IO](64)
        result <- typed(
          Served
            .accept(y, magic, handlers, LeiosFetchRig.accepting)
            .background
            .both(LeiosNotifyRelay.offerRelay(relaying, central.relayed).background)
            .use(_ =>
              NodeToNode
                .warmOverWithResults[IO, Bytes, Unit](
                  x,
                  magic,
                  ChainSyncFixtures.rawItem,
                  (),
                  LeiosFetchRig.dialling
                )
                .use { warm =>
                  for
                    notify <- warm.mux.channel(Protocols.LeiosNotify, Mux.Role.Initiator)
                    fetch <- warm.mux.channel(Protocols.LeiosFetch, Mux.Role.Initiator)
                    client = LeiosNotifyClient[IO](notify)
                    // each request is held before what answers it happens
                    announced <- client.requestNext.start
                    _ <- requests.waitUntil(_ >= 1)
                    _ <- peer(a.rolledForward(announcing.dijkstraView, after(certifying)))
                    announcement <- announced.joinWithNever
                    offeredBody <- client.requestNext.start
                    _ <- requests.waitUntil(_ >= 2)
                    _ <- ok(
                      LeiosFetchRig.write(rocks, p, eb, txs.zipWithIndex.map((t, i) => i -> t))
                    ) *>
                      acquisitions.emit(Vector(acquiredBody(p, eb)))
                    bodyOffer <- offeredBody.joinWithNever
                    offeredClosure <- client.requestNext.start
                    _ <- requests.waitUntil(_ >= 3)
                    _ <- acquisitions.emit(Vector(LeiosAcquisition.EbTxs(p)))
                    closureOffer <- offeredClosure.joinWithNever
                    _ <- client.quit
                    fetched <- LeiosFetchClient[IO](fetch).block(p)
                  yield (
                    announcement.message,
                    bodyOffer.message,
                    closureOffer.message,
                    fetched.message
                  )
                }
            )
        )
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

object LeiosNotifyRelaySuite:
  /** The limits of `send` and `receive` seconds. */
  def limits(send: Int, receive: Int): LeiosAnnouncementAgeLimits =
    LeiosAnnouncementAgeLimits
      .of(
        DiffTime.picoseconds(BigInt(10).pow(12) * send),
        DiffTime.picoseconds(BigInt(10).pow(12) * receive)
      )
      .fold(e => throw new AssertionError(e.message), identity)

  /** The onset of every slot, in picoseconds since the Unix epoch, as the clock reads now: every
    * announcement and offer is as young as it can be, and relayed ([[ShouldRelay.ofAge]]).
    */
  val justBegun: BigInt => IO[BigInt] = _ => IO.realTimeInstant.map(LeiosNotifyHandling.picos)

  /** Until when what is never pruned is relayed: past the year 10,000. */
  val never: Option[BigInt] = Some(BigInt(10).pow(30))
