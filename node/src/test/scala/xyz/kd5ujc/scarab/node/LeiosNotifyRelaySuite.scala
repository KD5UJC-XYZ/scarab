// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.ledger.OfferedPart
import cats.effect.{Deferred, IO, Resource}
import cats.effect.std.AtomicCell
import cats.mtl.{Handle, Raise}
import cats.syntax.all.*
import fs2.concurrent.SignallingRef
import fs2.io.file.Files
import java.nio.file.Path
import scala.collection.immutable.{Queue as Fifo, SortedMap}
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.{
  AcquiredFrom,
  AnnouncingHeader,
  BytesSize,
  LeiosAcquisition
}
import xyz.kd5ujc.scarab.consensus.leios.LeiosOrders.given
import xyz.kd5ujc.scarab.consensus.state.{ChainDepState, ProtocolState}
import xyz.kd5ujc.scarab.crypto.Blake2b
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
import xyz.kd5ujc.scarab.storage.{LeiosEb, LeiosStoreLocks, LeiosStoreSuite, RocksLeiosStore}

import Peers.*

/** The Leios build's LeiosNotify servers and their relay ([[LeiosNotifyRelay]], [[LeiosCentral]],
  * [[LeiosNotifyOutgoing]]) against `hLeiosNotifyServer` (`NodeToNode.hs` 769-936 at
  * ouroboros-consensus 2416493b), `onAnnouncementCentral` (`LeiosDemoLogic/Announcements.hs`
  * 338-414) and `leiosOfferRelayDecision` (`LeiosDemoLogic.hs` 2353-2363), on the public Leios
  * testnet's announcing header 64849 and the header 64850 after it, which announces the next
  * endorser block (`fixtures/leios/testnet/headers-notable.tsv`, provenance in its README).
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
  private val one = LeiosNotifyOutgoing.empty.copy(credits = 1)

  // --- one peer's queue ---

  test("a request is a credit, refused where the peer holds the depth's") {
    val full = LeiosNotifyOutgoing.empty.copy(credits = 2)
    assertEquals(LeiosNotifyOutgoing.empty.requested(2).map(_.credits), Some(1))
    assertEquals(full.requested(2), None)
  }

  test("an announcement takes a credit and is recorded; with none it is dropped unrecorded") {
    assertEquals(LeiosNotifyOutgoing.empty.announcing(first), None)
    assertEquals(
      one.announcing(first),
      Some(
        LeiosNotifyOutgoing(
          0,
          Fifo(announcementOf(first)),
          SortedMap(first.fields.point -> Set.empty[OfferedPart]),
          Map(first.headerHash -> first.fields.election.slot)
        )
      )
    )
  }

  test("a re-announcement keeps what was offered for the point") {
    val offered = LeiosNotifyOutgoing(
      1,
      Fifo.empty,
      SortedMap(first.fields.point -> Set[OfferedPart](OfferedPart.Body)),
      Map.empty
    )
    assertEquals(
      offered.announcing(first).map(_.announced),
      Some(SortedMap(first.fields.point -> Set[OfferedPart](OfferedPart.Body)))
    )
  }

  test("an offer goes out once per part, only for an announced point, on a credit") {
    val p = first.fields.point
    val offer = Reply.BlockOffer(p, word32(5))
    val announced =
      LeiosNotifyOutgoing(2, Fifo.empty, SortedMap(p -> Set.empty[OfferedPart]), Map.empty)
    val once = announced.offering(p, OfferedPart.Body, offer, ShouldRelay.DoRelay)
    assertEquals(
      once,
      LeiosNotifyOutgoing(
        1,
        Fifo(offer),
        SortedMap(p -> Set[OfferedPart](OfferedPart.Body)),
        Map.empty
      )
    )
    // the announcement at the point relayed no more (`leiosOfferRelay`, ouroboros-consensus
    // a65b396b `Ouroboros/Consensus/Leios/NotifyLog.hs:180-217`), the same part again, the point not
    // announced, or no credit
    assertEquals(announced.offering(p, OfferedPart.Body, offer, ShouldRelay.DoNotRelay), announced)
    assertEquals(once.offering(p, OfferedPart.Body, offer, ShouldRelay.DoRelay), once)
    assertEquals(
      LeiosNotifyOutgoing.empty
        .copy(credits = 1)
        .offering(p, OfferedPart.Body, offer, ShouldRelay.DoRelay),
      LeiosNotifyOutgoing.empty.copy(credits = 1)
    )
    val spent = announced.copy(credits = 0)
    assertEquals(spent.offering(p, OfferedPart.Body, offer, ShouldRelay.DoRelay), spent)
    // the closure is independent of the body
    assertEquals(
      once.offering(p, OfferedPart.Closure, Reply.BlockTxsOffer(p), ShouldRelay.DoRelay).announced,
      SortedMap(p -> Set[OfferedPart](OfferedPart.Body, OfferedPart.Closure))
    )
  }

  test("what a peer was announced is pruned below the immutable tip's slot") {
    val p = first.fields.point
    val held = LeiosNotifyOutgoing(
      0,
      Fifo.empty,
      SortedMap(p -> Set.empty[OfferedPart]),
      Map(first.headerHash -> first.fields.election.slot)
    )
    assertEquals(held.prunedTo(Some(p.slot)).announced.keySet, Set(p))
    assertEquals(held.prunedTo(Some(p.slot)).announcingBlocks.keySet, Set(first.headerHash))
    assertEquals(held.prunedTo(Some(w64(p.slot.toBigInt + 1))).announced.isEmpty, true)
    assertEquals(held.prunedTo(Some(w64(p.slot.toBigInt + 1))).announcingBlocks.isEmpty, true)
    assertEquals(held.prunedTo(None).announced.keySet, Set(p))
  }

  private def rbOf(a: AnnouncingHeader): xyz.kd5ujc.scarab.crypto.bls.RbHash =
    xyz.kd5ujc.scarab.crypto.bls.RbHash.fromBytes(a.headerHash).getOrElse(fail("not 32 bytes"))

  test("a vote goes only to a peer that was sent its announcing block, as the reference's log") {
    // a w49 client disconnects a peer whose vote's announcing block it never sent
    // (`ExnLeiosVoteWithoutAnnouncement`, ouroboros-consensus a65b396b
    // `MiniProtocol/LeiosNotify/Client/State.hs:474-477`): a queue that dropped the announcement
    // for want of a credit drops the vote too
    val vote = xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.right(
      xyz.kd5ujc.scarab.crypto.bls.Vote.sign(
        xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.key(967)._1,
        xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.right(
          xyz.kd5ujc.scarab.crypto.bls.SeatId.fromInt(0)
        ),
        rbOf(first)
      )
    )
    val credited = LeiosNotifyOutgoing.empty.copy(credits = 2)
    assertEquals(credited.voting(vote, ShouldRelay.DoRelay), credited)
    val sent = credited.announcing(first).getOrElse(fail("no credit"))
    assertEquals(
      sent.voting(vote, ShouldRelay.DoRelay).messages.toList.lastOption,
      Some(Reply.Vote(vote))
    )
    // nor past its deadline (`recordVote`, a65b396b `Ouroboros/Consensus/Leios/VoteState.hs:349-364`)
    assertEquals(sent.voting(vote, ShouldRelay.DoNotRelay), sent)
    // nor for a block announced to the peer but pruned since
    val pruned = sent.prunedTo(Some(w64(first.fields.point.slot.toBigInt + 1)))
    assertEquals(pruned.voting(vote, ShouldRelay.DoRelay), pruned)
  }

  test("a wake left by a reply already taken does not hide a reply queued after it") {
    // `next` retries until a reply is queued (`NodeToNode.hs` 830-836 at ouroboros-consensus
    // 2416493b): the first reply is taken without a wait, leaving its wake; a later `next` finds the
    // queue empty, takes that wake, looks again and waits, and the second reply still reaches it
    val p = first.fields.point
    val queued =
      (o: LeiosNotifyOutgoing, r: Reply) => (o.copy(messages = o.messages.enqueue(r)), ())
    for
      release <- Deferred[IO, Unit]
      program = for
        cell <- LeiosNotifyOutgoing.Cell.of[IO](one)
        _ <- cell.modify(queued(_, Reply.BlockOffer(p, word32(5))))
        taken <- cell.poll
        waiting <- cell.next.start
        _ <- release.get
        _ <- cell.modify(queued(_, Reply.BlockTxsOffer(p)))
        second <- waiting.joinWithNever
        empty <- cell.poll
      yield (taken, second, empty)
      control <- cats.effect.testkit.TestControl.execute(program)
      // every fiber runs to where it waits: `next` past the stale wake, at an empty queue
      _ <- control.tick
      _ <- release.complete(())
      _ <- control.tick
      result <- control.results
    yield result match
      case Some(cats.effect.Outcome.Succeeded((taken, second, empty))) =>
        assertEquals(taken, Some(Reply.BlockOffer(p, word32(5))))
        assertEquals(second, Reply.BlockTxsOffer(p))
        assertEquals(empty, None)
      case other => fail(s"the program did not end: $other")
  }

  // --- the central relay ---

  private def queue(credits: Int): IO[LeiosNotifyOutgoing.Cell[IO]] =
    LeiosNotifyOutgoing.Cell.of[IO](LeiosNotifyOutgoing.empty.copy(credits = credits))

  test("an election's first announcement goes to every peer with a credit, its second to those") {
    for
      (a, b) <- (queue(2), queue(0)).tupled
      (ta, tb) <- (IO.unique, IO.unique).tupled
      central <- AtomicCell[IO].of(LeiosCentral.empty[IO].inserted(ta, a).inserted(tb, b))
      published <- SignallingRef.of[IO, Int](0)
      // the relay comes first, then what is published locally
      seen <- SignallingRef.of[IO, Vector[Reply]](Vector.empty)
      local = a.get.flatMap(o => seen.set(o.messages.toVector)) *> published.update(_ + 1)
      _ <- LeiosFetchRig.announced(central, ShouldRelay.DoRelay, first, local)
      // a peer with no credit missed the first; given one now, it is not sent the equivocation
      _ <- b.update(_.copy(credits = 1))
      _ <- LeiosFetchRig.announced(central, ShouldRelay.DoRelay, rival, local)
      // a repeat and a third change nothing, and publish nothing
      _ <- LeiosFetchRig.announced(central, ShouldRelay.DoRelay, first, local)
      third = rival.copy(header = rival.header.copy(hash = Bytes(Vector.fill(32)(8.toByte))))
      _ <- LeiosFetchRig.announced(central, ShouldRelay.DoRelay, third, local)
      (sa, sb, count, before, st) <- (a.get, b.get, published.get, seen.get, central.get).tupled
    yield
      assertEquals(sa.messages.toVector, Vector(announcementOf(first), announcementOf(rival)))
      assertEquals(sb.messages.toVector, Vector.empty)
      assertEquals(count, 2)
      assertEquals(before, Vector(announcementOf(first), announcementOf(rival)))
      assertEquals(st.gate, SortedMap(first.fields.election -> Set(ta)))
  }

  test("an announcement not to be relayed is counted and published, and sent to nobody") {
    for
      a <- queue(1)
      ta <- IO.unique
      central <- AtomicCell[IO].of(LeiosCentral.empty[IO].inserted(ta, a))
      published <- SignallingRef.of[IO, Int](0)
      _ <- LeiosFetchRig.announced(
        central,
        ShouldRelay.DoNotRelay,
        first,
        published.update(_ + 1)
      )
      (sa, count, st) <- (a.get, published.get, central.get).tupled
    yield
      assertEquals(sa, LeiosNotifyOutgoing.empty.copy(credits = 1))
      assertEquals(count, 1)
      assertEquals(st.selfPeer.live.keySet, Set(first.fields.election))
      assertEquals(st.gate.isEmpty, true)
  }

  test("a peer leaves the central state and the gate; the immutable tip prunes the gate") {
    for
      a <- queue(1)
      ta <- IO.unique
      central <- AtomicCell[IO].of(LeiosCentral.empty[IO].inserted(ta, a))
      _ <- LeiosFetchRig.announced(central, ShouldRelay.DoRelay, first)
      st <- central.get
    yield
      assertEquals(st.deleted(ta).queues.keySet, Set.empty)
      assertEquals(st.deleted(ta).gate.isEmpty, true)
      assertEquals(st.prunedToImmTip(first.fields.election.slot).gate.keySet, st.gate.keySet)
      val past = w64(first.fields.election.slot.toBigInt + 1)
      assertEquals(st.prunedToImmTip(past).gate.isEmpty, true)
      assertEquals(st.prunedToImmTip(past).selfPeer.live.isEmpty, true)
  }

  // --- the servers over the store ---

  private def store(dir: fs2.io.file.Path): Resource[IO, RocksLeiosStore[IO]] =
    LeiosStoreLocks
      .resource[IO]
      .flatMap(locks => allowing(RocksLeiosStore.resource[IO](dir / "leios", locks)))

  /** A peer's server over `central`, what `acquisitions` broadcasts, the immutable tip at `tip` and
    * the default lead, its pump running for the resource's life.
    */
  private def served(
      central: LeiosChainSync.Central[IO],
      acquisitions: LeiosAcquisitions[IO],
      tip: Option[Word64],
      slotOnset: BigInt => IO[BigInt] = LeiosNotifyRelaySuite.justBegun,
      limits: LeiosAnnouncementAgeLimits = LeiosAnnouncementAgeLimits.Default
  ): Resource[IO, LeiosNotifyServer.Replies[IO]] =
    LeiosNotifyRelay
      .server(
        central,
        acquisitions.subscribe,
        LeiosVotesSuite.noVotes,
        IO.pure(tip),
        slotOnset,
        LeiosNotifyRelaySuite.neverDue,
        limits
      )
      .flatTap(replies => replies.pump.background)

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
        central <- AtomicCell[IO].of(LeiosCentral.empty[IO])
        a <- chainSyncOfA(central)
        replies <- served(central, acquisitions, None).use { b =>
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
        central <- AtomicCell[IO].of(LeiosCentral.empty[IO])
        a <- chainSyncOfA(central, onsets)
        replies <- served(central, acquisitions, None).use { b =>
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
    def replies(relaying: LeiosAnnouncementAgeLimits, offering: LeiosAnnouncementAgeLimits) =
      LeiosAcquisitions.create[IO].flatMap { acquisitions =>
        for
          central <- AtomicCell[IO].of(LeiosCentral.empty[IO])
          a <- chainSyncOfA(central, onsets, relaying)
          replies <- served(central, acquisitions, None, onsets, offering).use { b =>
            for
              _ <- credited(b, 5)
              _ <- peer(a.rolledForward(announcing.dijkstraView, after(certifying)))
              _ <- peer(a.rolledForward(certifying.dijkstraView, after(announcing)))
              // an offer is relayed until it is pruned
              now <- IO.realTimeInstant.map(LeiosNotifyHandling.picos)
              _ <- central.update(_.relayPruned(now))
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
    (
      replies(LeiosAnnouncementAgeLimits.Default, LeiosAnnouncementAgeLimits.Default),
      replies(tight, LeiosAnnouncementAgeLimits.Default),
      replies(LeiosAnnouncementAgeLimits.Default, tight)
    ).flatMapN { (untouched, notRelayed, notOffered) =>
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
        assertEquals(
          notOffered,
          (Vector(announcementOf(first), announcementOf(next), freshOffer), None)
        )
      }
    }
  }

  test("every endorser block announced is offered, one slot past the immutable tip too") {
    // rc-2026w49 offers what the node acquires wherever its announcement is still relayed, with no
    // lead from the immutable tip (`leiosOfferRelay`, ouroboros-consensus a65b396b
    // `Ouroboros/Consensus/Leios/NotifyLog.hs:180-217`)
    val near = first.fields.point
    val later = next.fields.point
    val tip = Some(w64(near.slot.toBigInt - 1))
    LeiosAcquisitions.create[IO].flatMap { acquisitions =>
      for
        central <- AtomicCell[IO].of(LeiosCentral.empty[IO])
        a <- chainSyncOfA(central)
        replies <- served(central, acquisitions, tip).use { b =>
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
    // next endorser block's body is offered after both announcements: the pump takes the
    // acquisitions in order, so nothing for `p` comes before or after it.
    val p = first.fields.point
    val earlier = EbPoint(w64(p.slot.toBigInt - 1), p.hash)
    val later = next.fields.point
    LeiosAcquisitions.create[IO].flatMap { acquisitions =>
      for
        central <- AtomicCell[IO].of(LeiosCentral.empty[IO])
        a <- chainSyncOfA(central)
        replies <- served(central, acquisitions, None).use { b =>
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

  test("the pump takes every offer and every vote, neither lost to the other") {
    val p = first.fields.point
    val eb = body(2)
    val keys = Vector.tabulate(2)(i => xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.key(960 + i))
    val votes = keys.zipWithIndex.map { case ((sk, _), i) =>
      xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.right(
        xyz.kd5ujc.scarab.crypto.bls.Vote.sign(
          sk,
          xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.right(
            xyz.kd5ujc.scarab.crypto.bls.SeatId.fromInt(i)
          ),
          rbOf(first)
        )
      )
    }
    LeiosAcquisitions.create[IO].flatMap { acquisitions =>
      for
        central <- AtomicCell[IO].of(LeiosCentral.empty[IO])
        voted <- cats.effect.std.Queue.unbounded[IO, xyz.kd5ujc.scarab.crypto.bls.Vote]
        a <- chainSyncOfA(central)
        replies <- LeiosNotifyRelay
          .server(
            central,
            acquisitions.subscribe,
            Resource.pure(voted),
            IO.pure(None),
            LeiosNotifyRelaySuite.justBegun,
            LeiosNotifyRelaySuite.neverDue,
            LeiosAnnouncementAgeLimits.Default
          )
          .use { b =>
            for
              _ <- credited(b, 5)
              _ <- peer(a.rolledForward(announcing.dijkstraView, after(certifying)))
              // both sources hold what to send before the pump takes any
              _ <- votes.traverse_(voted.offer)
              _ <- acquisitions.emit(Vector(acquiredBody(p, eb)))
              _ <- acquisitions.emit(Vector(LeiosAcquisition.EbTxs(p)))
              replies <- b.pump.background.surround(b.next.replicateA(5))
            yield replies
          }
      yield
        assertEquals(replies.head, announcementOf(first))
        assertEquals(
          replies.tail.toSet,
          Set(
            Reply.BlockOffer(p, word32(eb.encoded.size.toLong)),
            Reply.BlockTxsOffer(p),
            Reply.Vote(votes(0)),
            Reply.Vote(votes(1))
          )
        )
    }
  }

  test("with one credit left, a pending offer goes before a pending vote, as <|> prefers it") {
    val p = first.fields.point
    val vote = xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.right(
      xyz.kd5ujc.scarab.crypto.bls.Vote.sign(
        xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.key(965)._1,
        xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.right(
          xyz.kd5ujc.scarab.crypto.bls.SeatId.fromInt(0)
        ),
        rbOf(first)
      )
    )
    // `pumpNext`'s `readTChan chan <|> getNextVote` (NodeToNode.hs 838-859 at ouroboros-consensus
    // 2416493b): both sources hold one before the pump starts, and the store's is taken first
    val program =
      for
        central <- AtomicCell[IO].of(LeiosCentral.empty[IO])
        notified <- cats.effect.std.Queue.unbounded[IO, LeiosAcquisition]
        voted <- cats.effect.std.Queue.unbounded[IO, xyz.kd5ujc.scarab.crypto.bls.Vote]
        replies <- LeiosNotifyRelay
          .server(
            central,
            Resource.pure(notified),
            Resource.pure(voted),
            IO.pure(None),
            LeiosNotifyRelaySuite.justBegun,
            LeiosNotifyRelaySuite.neverDue,
            LeiosAnnouncementAgeLimits.Default
          )
          .use { b =>
            for
              _ <- credited(b, 2)
              // the announcement takes one credit, leaving the last
              _ <- LeiosFetchRig.announced(central, ShouldRelay.DoRelay, first)
              // the votes queued first, and more of them
              _ <- voted.offer(vote).replicateA_(3)
              _ <- notified.offer(acquiredBody(p, body(1)))
              replies <- b.pump.background.surround(b.next.replicateA(2))
            yield replies
          }
      yield replies
    cats.effect.testkit.TestControl
      .executeEmbed(program)
      .map(replies =>
        assertEquals(
          replies,
          List(announcementOf(first), Reply.BlockOffer(p, word32(body(1).encoded.size.toLong)))
        )
      )
  }

  /** The replies of a server whose pump starts with both sources empty, then, once it waits, is
    * given a body offer and a closure offer, as one store write publishes them, and then a vote,
    * before it runs again; the peer has `credits` after the announcement takes one, and `n` replies
    * are taken.
    */
  private def arrivingWhileWaiting(credits: Int, n: Int) =
    val p = first.fields.point
    val vote = xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.right(
      xyz.kd5ujc.scarab.crypto.bls.Vote.sign(
        xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.key(966)._1,
        xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.right(
          xyz.kd5ujc.scarab.crypto.bls.SeatId.fromInt(1)
        ),
        rbOf(first)
      )
    )
    for
      notified <- cats.effect.std.Queue.unbounded[IO, LeiosAcquisition]
      voted <- cats.effect.std.Queue.unbounded[IO, xyz.kd5ujc.scarab.crypto.bls.Vote]
      waiting <- cats.effect.Deferred[IO, Unit]
      program = for
        central <- AtomicCell[IO].of(LeiosCentral.empty[IO])
        replies <- LeiosNotifyRelay
          .server(
            central,
            Resource.pure(notified),
            Resource.pure(voted),
            IO.pure(None),
            LeiosNotifyRelaySuite.justBegun,
            LeiosNotifyRelaySuite.neverDue,
            LeiosAnnouncementAgeLimits.Default
          )
          .use { b =>
            credited(b, credits + 1) *>
              LeiosFetchRig.announced(central, ShouldRelay.DoRelay, first) *>
              b.pump.background.surround(waiting.get *> b.next.replicateA(n))
          }
      yield replies
      control <- cats.effect.testkit.TestControl.execute(program)
      // every fiber runs to where it waits: the pump on both sources, the test on `waiting`
      _ <- control.tick
      _ <- notified.offer(acquiredBody(p, body(1)))
      _ <- notified.offer(LeiosAcquisition.EbTxs(p))
      _ <- voted.offer(vote)
      _ <- waiting.complete(())
      _ <- control.tick
      result <- control.results
    yield (result, p, vote)

  test("offers that arrive while the pump waits, with a vote after them, go before the vote") {
    // the two credits go to the body and the closure, as the left-biased choice gives them
    arrivingWhileWaiting(credits = 2, n = 3).map { (result, p, _) =>
      result match
        case Some(cats.effect.Outcome.Succeeded(replies)) =>
          assertEquals(
            replies,
            List(
              announcementOf(first),
              Reply.BlockOffer(p, word32(body(1).encoded.size.toLong)),
              Reply.BlockTxsOffer(p)
            )
          )
        case other => fail(s"the replies are not all in: $other")
    }
  }

  test("a vote held while offers go first is not lost: it takes the next credit") {
    arrivingWhileWaiting(credits = 3, n = 4).map { (result, p, vote) =>
      result match
        case Some(cats.effect.Outcome.Succeeded(replies)) =>
          assertEquals(
            replies,
            List(
              announcementOf(first),
              Reply.BlockOffer(p, word32(body(1).encoded.size.toLong)),
              Reply.BlockTxsOffer(p),
              Reply.Vote(vote)
            )
          )
        case other => fail(s"the replies are not all in: $other")
    }
  }

  // `leiosDeadlinePruner` (`NodeKernel.hs:1072-1097`) and `appendNotifyLog`
  // (`Leios/NotifyLog.hs:129-138`) at ouroboros-consensus ee9649b0
  test("an offer and a vote are relayed until they are pruned at a time past theirs") {
    val p = first.fields.point
    val vote = xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.right(
      xyz.kd5ujc.scarab.crypto.bls.Vote.sign(
        xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.key(967)._1,
        xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.right(
          xyz.kd5ujc.scarab.crypto.bls.SeatId.fromInt(0)
        ),
        rbOf(first)
      )
    )
    val until = LeiosAnnouncementAgeLimits.Default.relayedUntil(BigInt(0))
    def relayed(prunedAt: BigInt): IO[Vector[Reply]] = Settled(settle =>
      def queued(b: LeiosNotifyServer.Replies[IO]): IO[Vector[Reply]] =
        b.poll.flatMap(_.fold(IO.pure(Vector.empty))(r => queued(b).map(r +: _)))
      for
        central <- AtomicCell[IO].of(LeiosCentral.empty[IO])
        notified <- cats.effect.std.Queue.unbounded[IO, LeiosAcquisition]
        voted <- cats.effect.std.Queue.unbounded[IO, xyz.kd5ujc.scarab.crypto.bls.Vote]
        replies <- LeiosNotifyRelay
          .server(
            central,
            Resource.pure(notified),
            Resource.pure(voted),
            IO.pure(None),
            _ => IO.pure(BigInt(0)),
            _ => IO.pure(Some(until)),
            LeiosAnnouncementAgeLimits.Default
          )
          .use(b =>
            credited(b, 4) *>
              LeiosFetchRig.announced(central, ShouldRelay.DoRelay, first) *>
              central.update(_.relayPruned(prunedAt)) *>
              notified.offer(acquiredBody(p, body(1))) *> voted.offer(vote) *>
              b.pump.background.surround(settle *> queued(b))
          )
      yield replies
    )
    (relayed(until), relayed(until + 1)).mapN { (at, past) =>
      assertEquals(at, Vector(announcementOf(first), offerOf(p, body(1)), Reply.Vote(vote)))
      assertEquals(past, Vector(announcementOf(first)))
    }
  }

  test("the deadline pruner prunes votes first, then what is relayed, at one time every second") {
    val seconds = (n: Int) => BigInt(10).pow(12) * n
    Settled.advanced((_, advance) =>
      for
        central <- AtomicCell[IO].of(LeiosCentral.empty[IO])
        // each time votes are pruned at, with the time what is relayed was pruned at by then
        seen <- IO.ref(Vector.empty[(BigInt, BigInt)])
        votes = (now: BigInt) =>
          central.get.flatMap(held => seen.update(_ :+ (now -> held.relayPrunedAt)))
        _ <- LeiosNotifyRelay
          .deadlinePruner(central, votes)
          .background
          .surround(advance(2500.millis))
        pruned <- seen.get
        last <- central.get.map(_.relayPrunedAt)
        // a clock set back prunes nothing less
        back <- central.updateAndGet(_.relayPruned(BigInt(1))).map(_.relayPrunedAt)
      yield
        assertEquals(
          pruned,
          Vector(
            seconds(0) -> BigInt(0),
            seconds(1) -> seconds(0),
            seconds(2) -> seconds(1)
          )
        )
        assertEquals((last, back), (seconds(2), seconds(2)))
    )
  }

  test("a server's run registers it with the central state for the run's life") {
    LeiosAcquisitions.create[IO].flatMap { acquisitions =>
      for
        central <- AtomicCell[IO].of(LeiosCentral.empty[IO])
        during <- served(central, acquisitions, None).use(_ => central.get.map(_.queues.size))
        afterwards <- central.get.map(_.queues.size)
      yield assertEquals((during, afterwards), (1, 0))
    }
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
    given LeiosNotify.AnnouncementReader = AnnouncedHeaders(BigInt(21600))
    (store(dir), Resource.eval(LeiosAcquisitions.create[IO])).tupled.use { (rocks, acquisitions) =>
      for
        central <- AtomicCell[IO].of(LeiosCentral.empty[IO])
        requests <- SignallingRef.of[IO, Int](0)
        a <- chainSyncOfA(central)
        // the replies of each run, the requests they count observed
        notifier = LeiosNotifyRelay
          .server(
            central,
            acquisitions.subscribe,
            LeiosVotesSuite.noVotes,
            IO.pure(None),
            LeiosNotifyRelaySuite.justBegun,
            LeiosNotifyRelaySuite.neverDue,
            LeiosAnnouncementAgeLimits.Default
          )
          .map(r =>
            new LeiosNotifyServer.Replies[IO]:
              def requested = r.requested <* requests.update(_ + 1)
              def next = r.next
              def poll = r.poll
              def pump = r.pump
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

  /** The deadline of every vote: every vote is relayed by its time. */
  val neverDue: xyz.kd5ujc.scarab.protocol.LeiosWord.Word64 => IO[Option[BigInt]] =
    _ => IO.pure(never)
