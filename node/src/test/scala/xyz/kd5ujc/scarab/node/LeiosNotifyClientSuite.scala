// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.network.selection.PeerPopulation
import xyz.kd5ujc.scarab.node.leiosfetch.FetchFacts
import xyz.kd5ujc.scarab.node.leiosfetch.RepliesFixture.needed
import xyz.kd5ujc.scarab.consensus.leios.fetch.{FetchRequest, RuntimeError}
import xyz.kd5ujc.scarab.consensus.leios.EbBounds
import cats.data.NonEmptyVector
import cats.effect.{IO, Ref, Resource}
import cats.effect.testkit.TestControl
import cats.mtl.{Handle, Raise}
import cats.syntax.all.*
import fs2.concurrent.{Signal, SignallingRef}
import fs2.io.file.{Files, Path}
import java.time.Instant
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.consensus.HeaderRules
import xyz.kd5ujc.scarab.consensus.Praos2
import xyz.kd5ujc.scarab.consensus.leios.fetch.ElectionFocus
import xyz.kd5ujc.scarab.consensus.leios.{
  AcceptedVote,
  AnnouncingHeader,
  BytesSize,
  IsBigLedgerPeer,
  LeiosNotifyPeerState,
  LeiosPeriods,
  OfferedHalves,
  PeerOffer,
  TipCommittee,
  VoteElection,
  VoteWindow
}
import xyz.kd5ujc.scarab.crypto.bls.{Committee, Seat, SeatId, Vote, Weight}
import xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.{key, rbHash, right}
import xyz.kd5ujc.scarab.ledger.{
  AnnouncementError,
  AnnouncementInvalidity,
  HeaderDefect,
  HeaderError,
  InvalidOffer,
  LeiosHeader,
  LeiosNotifyFault,
  PeerError
}
import xyz.kd5ujc.scarab.network.{
  Bearer,
  ChainSyncServer,
  ChainSyncTimeouts,
  FailsOnUncaught,
  LeiosNotification,
  LeiosNotifyServer,
  NetworkError,
  NodeToNode,
  Peers,
  Protocols,
  ProtocolResults,
  Served,
  ServerHandlers,
  TxSubmissionServer
}
import xyz.kd5ujc.scarab.network.LeiosNotifyServer.Reply
import xyz.kd5ujc.scarab.protocol.{
  ChainSyncFixtures,
  EbPoint,
  HfcHeader,
  ReferenceBuild,
  TxSubmission2Fixtures
}
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word32, Word64}
import xyz.kd5ujc.scarab.storage.{LeiosStoreLocks, LeiosStoreSuite, RocksLeiosStore}

import Peers.*

/** The Leios build's LeiosNotify client ([[LeiosNotifyHandling]],
  * [[LeiosFetchNode.notifyInitiator]]) against `hLeiosNotifyClient`
  * (`Ouroboros/Consensus/Network/NodeToNode.hs` 615-768 at ouroboros-consensus 2416493b) and
  * `announcementValidity` (`LeiosDemoLogic.hs` 2048-2093): a peer's announcement counted and
  * relayed through the central state and recorded in the fetch state, its age held to
  * `maxAnnouncementAgeSend` and `maxAnnouncementAgeRecv`; its offers checked and recorded, so that
  * the decision fetches; its votes counted to the quorum; and the client run by a hot activation
  * against the node's own server. The announcing header is the public Leios testnet's 64849, and
  * the header after it, which announces the next endorser block
  * (`fixtures/leios/testnet/headers-notable.tsv`, provenance in its README). The check of an
  * announcing header against the immutable tip is [[Praos2ReferenceSuite]]'s; here it is given.
  */
class LeiosNotifyClientSuite extends FailsOnUncaught:
  import LeiosStoreSuite.allowing

  private val dirs = ResourceFunFixture(Files.forAsync[IO].tempDirectory)
  private val connection = 7L
  private val upstream = LeiosPeer(connection, None)
  private val magic = 42L

  private val captured: Map[String, (Bytes, LeiosHeader)] = java.nio.file.Files
    .readAllLines(java.nio.file.Path.of("fixtures/leios/testnet/headers-notable.tsv"))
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
  private def anc(name: String): AnnouncingHeader =
    AnnouncingHeader.of(captured(name)._2).getOrElse(fail("the header announces nothing"))
  private val first = anc("announcing")
  private val next = anc("certifying")
  private def announcement(name: String): LeiosNotification =
    LeiosNotification.Announcement(captured(name)._1)
  private def relayed(a: AnnouncingHeader): Reply =
    Reply.Announcement(HfcHeader.Dijkstra(a.header.raw))

  // --- the node's view, its clock and the votes ---

  private val now = Instant.parse("2026-11-21T12:00:00Z")
  private def picos(i: Instant): BigInt =
    BigInt(i.getEpochSecond) * BigInt(10).pow(12) + BigInt(i.getNano) * 1000
  private val clock = new SlotClock[IO]:
    def now = IO.pure(LeiosNotifyClientSuite.this.now)
    def geometry = IO.raiseError(new AssertionError("the clock's history is not read"))

  /** The Leios periods of the devnet the reference cluster runs, in milliseconds:
    * `leiosAnnouncementPeriodLength`, `leiosVotePeriodLength` and `leiosDiffusionPeriodLength` of
    * `fixtures/dijkstra-devnet/genesis/dijkstra-genesis.json`. A vote's window is from 3 s to 14 s
    * after its election slot began.
    */
  private val periods = LeiosPeriods(Word32.wrap(1000L), Word32.wrap(4000L), Word32.wrap(7000L))

  /** A view whose every announced slot began `age` before `now` and whose check of an announcing
    * header answers `check`, the immutable tip at `immTip`; every vote's election slot began
    * `voteAge` before `now`, within its window, with Leios and `committee`.
    */
  private def view(
      age: FiniteDuration,
      check: AnnouncementCheck = AnnouncementCheck.Checked(Right(Praos2.OcinStaleness.Fresh)),
      immTip: Option[Word64] = None,
      voteAge: FiniteDuration = 5.seconds,
      bodyLimit: Word64 => Either[HeaderDefect | HeaderError, Option[Word32]] = _ =>
        Right(Some(Word32.wrap(40000)))
  ): LeiosNotifyView[IO] = new LeiosNotifyView[IO]:
    def immutable = IO.pure(new LeiosImmutableTip:
      val slot = immTip
      def onset(header: LeiosHeader) =
        HeaderRules.TimeForecast.Known(picos(now) - BigInt(age.toNanos) * 1000)
      def validate(header: LeiosHeader) = check
      def slotOnset(at: Word64) =
        HeaderRules.TimeForecast.Known(picos(now) - BigInt(voteAge.toNanos) * 1000)
      override def bodySizeLimit(at: Word64) = bodyLimit(at)
      // the view's own election below is what the client reads
      def election(at: Word64) = Right(VoteElection.OutsideHorizon))
    def election(imm: LeiosImmutableTip, at: Word64) =
      IO.pure(Right(VoteElection.Leios(committee, periods)))
    def gate = Signal.constant[IO, Boolean](true)

  private lazy val keys = Vector.tabulate(4)(i => key(950 + i))
  private lazy val committee = TipCommittee(
    right(Committee.honoured(keys.map(k => Seat(Weight(Rational(1, 4)), Some(k._2))))),
    Weight(Rational(3, 4))
  )
  // the votes are for `first`'s block: a vote for a block the peer never sent ends the connection
  private val voted =
    xyz.kd5ujc.scarab.crypto.bls.RbHash.fromBytes(first.headerHash).getOrElse(rbHash(33))
  private def vote(i: Int): Vote = right(Vote.sign(keys(i)._1, right(SeatId.fromInt(i)), voted))

  private def store(dir: Path): Resource[IO, RocksLeiosStore[IO]] =
    LeiosStoreLocks
      .resource[IO]
      .flatMap(locks => allowing(RocksLeiosStore.resource[IO](dir, locks)))

  /** A node over a store of its own, with no offer lead. */
  private def node(
      dir: Path,
      limits: LeiosAnnouncementAgeLimits = LeiosAnnouncementAgeLimits.Default
  ): Resource[IO, (LeiosFetchNode[IO], RocksLeiosStore[IO])] =
    store(dir)
      .evalMap { rocks =>
        LeiosAcquisitions
          .create[IO]
          .flatMap(LeiosFetchRig.node(rocks, _, limits = limits))
          .map(_ -> rocks)
      }

  /** The handling of one peer's replies on `fetch`, its events in `events`, inside its bracket. */
  private def handling[A](
      fetch: LeiosFetchNode[IO],
      v: LeiosNotifyView[IO],
      votes: LeiosVotes[IO],
      events: Ref[IO, Vector[LeiosNotifyEvent]],
      initial: LeiosNotifyPeerState = LeiosNotifyPeerState.empty
  )(use: (LeiosNotifyHandling[IO], LeiosPeerLifetimeId[LeiosPeer]) => IO[A]): IO[A] =
    registered(fetch) { id =>
      Ref.of[IO, LeiosNotifyPeerState](initial).flatMap { st =>
        use(fetch.notifyHandling(id, context(v, votes, events), st), id)
      }
    }

  private def context(
      v: LeiosNotifyView[IO],
      votes: LeiosVotes[IO],
      events: Ref[IO, Vector[LeiosNotifyEvent]]
  ): LeiosNotifyContext[IO] =
    LeiosNotifyContext[IO](
      votes,
      v,
      clock,
      e => events.update(_ :+ e),
      AnnouncedHeaders(BigInt(21600), ReferenceBuild.Leios)
    )

  /** `use` with `upstream` registered as a peer of `fetch`. */
  private def registered[A](fetch: LeiosFetchNode[IO])(
      use: LeiosPeerLifetimeId[LeiosPeer] => IO[A]
  ): IO[A] =
    typed(fetch.registered(upstream, PeerPopulation.Ordinary).use(use)).flatMap(
      _.leftMap(e => new AssertionError(e.message)).liftTo[IO]
    )

  private def peer[A](run: Raise[IO, PeerError] ?=> IO[A]): IO[Either[PeerError, A]] =
    Handle.allow[PeerError](run.map(_.asRight[PeerError])).rescue(e => IO.pure(Left(e)))

  private val noCommittee: IO[LeiosVotes[IO]] =
    LeiosVotesSuite.over(IO.pure(Right(None)), IO.pure(_ => true))

  /** `downstream`, a peer's server on `fetch`, given `n` credits. */
  private def credited(downstream: LeiosNotifyServer.Replies[IO], n: Int): IO[Unit] =
    downstream.requested.replicateA_(n)

  /** Every announcement queued for its election's focus acted on, as the node's worker does. */
  private def focused(fetch: LeiosFetchNode[IO]): IO[Unit] = LeiosFetchRig.drained(fetch.shared)

  // --- announcements ---

  dirs.test("an announcement over LeiosNotify is counted, relayed and recorded for the fetch") {
    dir =>
      node(dir).use { (fetch, _) =>
        for
          votes <- noCommittee
          events <- Ref.of[IO, Vector[LeiosNotifyEvent]](Vector.empty)
          result <- fetch.notifier.flatMap { downstream =>
            credited(downstream, 2) *>
              handling(fetch, view(1.second), votes, events)((h, _) =>
                peer(h.handle(announcement("announcing")))
              ) *> downstream.next
          }
          _ <- focused(fetch)
          outstanding <- fetch.shared.outstanding.read
          told <- events.get
          accepted <- fetch.shared.announcements.get
        yield
          assertEquals(result, relayed(first))
          assertEquals(
            outstanding.elFocus.get(first.fields.election),
            Some(ElectionFocus.Announced(first.fields.ebHash))
          )
          // accepted at the time its age was read, before its header was validated, so the voter
          // reads the age the client did (`announcementValidity`, ouroboros-consensus a65b396b
          // `Ouroboros/Consensus/MiniProtocol/LeiosNotify/Client/Announcements/Validation.hs:335-346`)
          assertEquals(
            accepted.acceptedAge(voted, picos(now) - BigInt(1.second.toNanos) * 1000),
            Some(1.second)
          )
          assertEquals(
            told,
            Vector(
              LeiosNotifyEvent.Announced(
                connection,
                first.fields.point,
                ShouldRelay.DoRelay,
                1.second
              )
            )
          )
      }
  }

  dirs.test("an announcement is relayed up to 300 s old, and recorded but not relayed past it") {
    dir =>
      node(dir).use { (fetch, _) =>
        for
          votes <- noCommittee
          events <- Ref.of[IO, Vector[LeiosNotifyEvent]](Vector.empty)
          result <- fetch.notifier.flatMap { downstream =>
            for
              _ <- credited(downstream, 3)
              // past the sending bound: counted and recorded, not relayed
              late <- handling(fetch, view(300.seconds + 1.nano), votes, events)((h, _) =>
                peer(h.handle(announcement("announcing")))
              )
              // at it: relayed, and the first reply, so the late one was not queued
              atBound <- handling(fetch, view(300.seconds), votes, events)((h, _) =>
                peer(h.handle(announcement("certifying")))
              )
              reply <- downstream.next
            yield (late, atBound, reply)
          }
          _ <- focused(fetch)
          outstanding <- fetch.shared.outstanding.read
          told <- events.get
        yield
          assertEquals(result, (Right(()), Right(()), relayed(next)))
          assert(outstanding.elFocus.contains(first.fields.election))
          assertEquals(
            told.collect { case LeiosNotifyEvent.Announced(_, p, relay, _) => p -> relay },
            Vector(
              first.fields.point -> ShouldRelay.DoNotRelay,
              next.fields.point -> ShouldRelay.DoRelay
            )
          )
      }
  }

  dirs.test("an announcement 600 s old is accepted, and one older disconnects the peer") { dir =>
    node(dir).use { (fetch, _) =>
      for
        votes <- noCommittee
        events <- Ref.of[IO, Vector[LeiosNotifyEvent]](Vector.empty)
        atBound <- handling(fetch, view(600.seconds), votes, events)((h, _) =>
          peer(h.handle(announcement("announcing")))
        )
        past <- handling(fetch, view(600.seconds + 1.nano), votes, events)((h, _) =>
          peer(h.handle(announcement("certifying")))
        )
        _ <- focused(fetch)
        outstanding <- fetch.shared.outstanding.read
      yield
        assertEquals(atBound, Right(()))
        assertEquals(
          past,
          Left(
            PeerError.LeiosNotify(
              LeiosNotifyFault.Announcement(
                next.header.slot,
                next.headerHash,
                AnnouncementError.TooOld
              )
            )
          )
        )
        // the refused one is not recorded
        assert(!outstanding.elFocus.contains(next.fields.election))
    }
  }

  dirs.test(
    "configured age limits bound what a peer's announcement relays and what ends the peer"
  ) { dir =>
    def at(age: FiniteDuration, name: String) =
      node(dir / s"$name-${age.toNanos}", LeiosNotifyRelaySuite.limits(10, 20)).use { (fetch, _) =>
        for
          votes <- noCommittee
          events <- Ref.of[IO, Vector[LeiosNotifyEvent]](Vector.empty)
          result <- handling(fetch, view(age), votes, events)((h, _) =>
            peer(h.handle(announcement(name)))
          )
          told <- events.get
        yield result.map(_ =>
          told.collect { case LeiosNotifyEvent.Announced(_, _, relay, _) => relay }
        )
      }
    (
      at(10.seconds, "announcing"),
      at(10.seconds + 1.nano, "announcing"),
      at(20.seconds, "announcing"),
      at(20.seconds + 1.nano, "announcing")
    ).mapN { (relayed, late, last, past) =>
      assertEquals(relayed, Right(Vector(ShouldRelay.DoRelay)))
      assertEquals(late, Right(Vector(ShouldRelay.DoNotRelay)))
      assertEquals(last, Right(Vector(ShouldRelay.DoNotRelay)))
      assertEquals(
        past,
        Left(
          PeerError.LeiosNotify(
            LeiosNotifyFault
              .Announcement(first.header.slot, first.headerHash, AnnouncementError.TooOld)
          )
        )
      )
    }
  }

  dirs.test(
    "a repeated announcement, one without an announcement, and an invalid one end the peer"
  ) { dir =>
    node(dir).use { (fetch, _) =>
      val invalid = AnnouncementCheck.Checked(Left(AnnouncementInvalidity.OutsideHorizon))
      // an envelope of an era the build does not know announces nothing
      val unknownEra =
        LeiosNotification.Announcement(Bytes(Vector(0x82, 0x09, 0x41, 0x00).map(_.toByte)))
      for
        votes <- noCommittee
        events <- Ref.of[IO, Vector[LeiosNotifyEvent]](Vector.empty)
        repeated <- handling(fetch, view(1.second), votes, events)((h, _) =>
          peer(h.handle(announcement("announcing"))) *> peer(h.handle(announcement("announcing")))
        )
        missing <- handling(fetch, view(1.second), votes, events)((h, _) =>
          peer(h.handle(unknownEra))
        )
        refused <- handling(fetch, view(1.second, invalid), votes, events)((h, _) =>
          peer(h.handle(announcement("certifying")))
        )
      yield
        assertEquals(
          repeated,
          Left(
            PeerError.LeiosNotify(
              LeiosNotifyFault.Announcement(
                first.header.slot,
                first.headerHash,
                AnnouncementError.Repeat
              )
            )
          )
        )
        assertEquals(missing, Left(PeerError.LeiosNotify(LeiosNotifyFault.AnnouncementMissing)))
        assertEquals(
          refused,
          Left(
            PeerError.LeiosNotify(
              LeiosNotifyFault.Announcement(
                next.header.slot,
                next.headerHash,
                AnnouncementError.Invalid(AnnouncementInvalidity.OutsideHorizon)
              )
            )
          )
        )
    }
  }

  dirs.test("an announcement our own immutable tip cannot check ends the connection, uncharged") {
    dir =>
      node(dir).use { (fetch, _) =>
        val cause = xyz.kd5ujc.scarab.ledger.HeaderError.Structure(
          xyz.kd5ujc.scarab.ledger.HeaderStructureProblem.MissingByronLedger
        )
        for
          votes <- noCommittee
          events <- Ref.of[IO, Vector[LeiosNotifyEvent]](Vector.empty)
          ended <- handling(
            fetch,
            view(1.second, AnnouncementCheck.Unreadable(cause)),
            votes,
            events
          )((h, _) => peer(h.handle(announcement("announcing"))))
          _ <- focused(fetch)
          outstanding <- fetch.shared.outstanding.read
        yield
          val undecided = PeerError.LeiosAnnouncementUndecided(first.header.point, cause)
          assertEquals(ended, Left(undecided))
          assertEquals(
            FailurePolicy.classify(undecided),
            xyz.kd5ujc.scarab.network.selection.FailureClass.NotThePeers
          )
          assert(!outstanding.elFocus.contains(first.fields.election))
      }
  }

  dirs.test("a stale counter's announcement is counted from the peer, not processed or relayed") {
    dir =>
      node(dir).use { (fetch, _) =>
        val stale = AnnouncementCheck.Checked(Right(Praos2.OcinStaleness.Stale))
        for
          votes <- noCommittee
          events <- Ref.of[IO, Vector[LeiosNotifyEvent]](Vector.empty)
          again <- handling(fetch, view(1.second, stale), votes, events)((h, _) =>
            peer(h.handle(announcement("announcing"))) *> peer(h.handle(announcement("announcing")))
          )
          _ <- focused(fetch)
          outstanding <- fetch.shared.outstanding.read
          told <- events.get
        yield
          assertEquals(
            again.left.toOption.collect {
              case PeerError.LeiosNotify(LeiosNotifyFault.Announcement(_, _, e)) => e
            },
            Some(AnnouncementError.Repeat)
          )
          assert(!outstanding.elFocus.contains(first.fields.election))
          assertEquals(told, Vector.empty)
      }
  }

  dirs.test(
    "an announcement whose slot begins within the skew is waited for; one beyond it ends the peer"
  ) { dir =>
    node(dir).use { (fetch, _) =>
      // the system clock, which the in-future check reads and waits on
      val system = SlotClock.system[IO](IO.raiseError(new AssertionError("no history read")))
      def ahead(by: FiniteDuration): IO[(LeiosNotifyView[IO], Instant)] =
        IO.realTimeInstant.map(at =>
          (
            new LeiosNotifyView[IO]:
              def immutable = IO.pure(new LeiosImmutableTip:
                val slot = None
                def onset(header: LeiosHeader) =
                  HeaderRules.TimeForecast.Known(picos(at) + BigInt(by.toNanos) * 1000)
                def validate(header: LeiosHeader) =
                  AnnouncementCheck.Checked(Right(Praos2.OcinStaleness.Fresh))
                // no vote is sent here
                def slotOnset(slot: Word64) = onset(first.header)
                def election(slot: Word64) = Right(VoteElection.OutsideHorizon))
              def election(imm: LeiosImmutableTip, slot: Word64) =
                IO.pure(Right(VoteElection.OutsideHorizon))
              def gate = Signal.constant[IO, Boolean](true)
            ,
            at.plusNanos(by.toNanos)
          )
        )
      def handled(v: LeiosNotifyView[IO], name: String) =
        for
          votes <- noCommittee
          events <- Ref.of[IO, Vector[LeiosNotifyEvent]](Vector.empty)
          ended <- registered(fetch) { id =>
            Ref.of[IO, LeiosNotifyPeerState](LeiosNotifyPeerState.empty).flatMap { st =>
              val context = LeiosNotifyContext[IO](
                votes,
                v,
                system,
                e => events.update(_ :+ e),
                AnnouncedHeaders(BigInt(21600), ReferenceBuild.Leios)
              )
              peer(fetch.notifyHandling(id, context, st).handle(announcement(name)))
            }
          }
          told <- events.get
          finished <- IO.realTimeInstant
        yield (ended, told, finished)
      for
        nearAhead <- ahead(200.millis)
        near <- handled(nearAhead._1, "announcing")
        far <- ahead(30.seconds).flatMap((v, _) => handled(v, "certifying"))
      yield
        // processed only once its onset came: the wait is the in-future check's
        assertEquals(near._1, Right(()))
        assert(!near._3.isBefore(nearAhead._2), (near._3, nearAhead._2))
        assertEquals(
          near._2.collect { case LeiosNotifyEvent.Announced(_, p, r, _) => (p, r) },
          Vector((first.fields.point, ShouldRelay.DoRelay))
        )
        far._1 match
          case Left(
                PeerError.InvalidHeader(point, _: xyz.kd5ujc.scarab.ledger.HeaderError.FarFuture)
              ) =>
            assertEquals(point, next.header.point)
          case other => fail(s"expected the far future refused, got $other")
        assertEquals(far._2, Vector.empty)
    }
  }

  // --- offers ---

  /** The request the decision assigns the LeiosFetch client of `peer`. */
  private def assigned(
      fetch: LeiosFetchNode[IO],
      peer: LeiosPeerLifetimeId[LeiosPeer]
  ): IO[Option[FetchRequest]] =
    val facts = fetch.shared.facts
    needed(
      facts.connection
        .flatMap(facts.client(peer, IsBigLedgerPeer.NotBigLedgerPeer, _))
        .use(client => facts.next(client)((_, request) => request.asRight[RuntimeError]))
    ).map {
      case FetchFacts.Next.Job(request) => Some(request)
      case FetchFacts.Next.Stop()       => None
    }

  dirs.test(
    "a body offer of an announced endorser block is recorded, and the decision fetches it"
  ) { dir =>
    node(dir).use { (fetch, _) =>
      val p = first.fields.point
      val size = BytesSize.wrap(2000L)
      val bounds = EbBounds(
        BytesSize.wrap(40000L),
        BytesSize.wrap(260000L),
        Word64.fromUnsigned(16547L)
      )
      for
        votes <- noCommittee
        events <- Ref.of[IO, Vector[LeiosNotifyEvent]](Vector.empty)
        result <- handling(fetch, view(1.second), votes, events) { (h, id) =>
          for
            early <- peer(h.handle(LeiosNotification.BlockOffer(p, Word32.wrap(2000))))
            _ <- peer(h.handle(announcement("announcing")))
            offered <- peer(h.handle(LeiosNotification.BlockOffer(p, Word32.wrap(2000))))
            closure <- peer(h.handle(LeiosNotification.BlockTxsOffer(p)))
            again <- peer(h.handle(LeiosNotification.BlockTxsOffer(p)))
            offers <- LeiosFetchRig.held(fetch.shared, id).map(_.offerings)
            // the decision, the closure's bound forecast, assigns the body to this peer
            taken <- LeiosFetchRig
              .running(fetch, Some(p.slot), LeiosFetchRig.bounded(bounds))
              .surround(
                assigned(fetch, id).timeout(30.seconds)
              )
          yield (early, offered, closure, again, offers.get(p), taken)
        }
        told <- events.get
      yield
        val (early, offered, closure, again, offer, taken) = result
        assertEquals(
          early,
          Left(
            PeerError.LeiosNotify(
              LeiosNotifyFault.Offer(
                InvalidOffer.BlockOfferWithoutAnnouncement(p, Word32.wrap(2000))
              )
            )
          )
        )
        assertEquals((offered, closure), (Right(()), Right(())))
        assertEquals(
          again,
          Left(
            PeerError.LeiosNotify(
              LeiosNotifyFault.Offer(
                InvalidOffer.RepeatedOffer(p, xyz.kd5ujc.scarab.ledger.OfferedPart.Closure)
              )
            )
          )
        )
        assertEquals(offer, Some(PeerOffer(None, OfferedHalves.BodyAndClosure(size))))
        assertEquals(taken, Some(FetchRequest.Body(p, size, bounds)))
        assert(told.contains(LeiosNotifyEvent.BlockOffered(connection, p, size)))
        assert(told.contains(LeiosNotifyEvent.BlockTxsOffered(connection, p)))
    }
  }

  dirs.test("a refused body offer is never advertised to the fetch decision") { dir =>
    node(dir).use { (fetch, _) =>
      val point = first.fields.point
      val claimed = Word32.wrap(2000)
      val limit = Word32.wrap(1999)
      val defect =
        HeaderError.Structure(xyz.kd5ujc.scarab.ledger.HeaderStructureProblem.MissingByronLedger)
      val local = PeerError.LeiosOfferUndecided(point, defect)
      val cases: List[(Either[HeaderDefect | HeaderError, Option[Word32]], PeerError)] = List(
        Right(Some(limit)) -> PeerError.LeiosNotify(
          LeiosNotifyFault.Offer(InvalidOffer.BlockOfferTooBig(point, claimed, limit))
        ),
        Right(None) -> PeerError.LeiosNotify(
          LeiosNotifyFault.Offer(InvalidOffer.BlockOfferOutsideHorizon(point))
        ),
        Left(defect) -> local
      )
      assertEquals(
        FailurePolicy.classify(local),
        xyz.kd5ujc.scarab.network.selection.FailureClass.NotThePeers
      )
      cases.traverse_ { (answer, expected) =>
        val immutableView = view(
          1.second,
          bodyLimit = slot => {
            assertEquals(slot, point.slot)
            answer
          }
        )
        for
          votes <- noCommittee
          events <- Ref.of[IO, Vector[LeiosNotifyEvent]](Vector.empty)
          _ <- handling(fetch, immutableView, votes, events) { (h, id) =>
            for
              announced <- peer(h.handle(announcement("announcing")))
              result <- peer(h.handle(LeiosNotification.BlockOffer(point, claimed)))
              offers <- LeiosFetchRig.held(fetch.shared, id).map(_.offerings)
              told <- events.get
            yield
              assertEquals(announced, Right(()))
              assertEquals(result, Left(expected))
              assert(!offers.get(point).exists(_.offered.offersBody))
              assert(!told.exists(_.isInstanceOf[LeiosNotifyEvent.BlockOffered]))
          }
        yield ()
      }
    }
  }

  dirs.test("a cancellation before the client quit ends the peer") { dir =>
    node(dir).use { (fetch, _) =>
      for
        votes <- noCommittee
        events <- Ref.of[IO, Vector[LeiosNotifyEvent]](Vector.empty)
        ended <- handling(fetch, view(1.second), votes, events)((h, _) =>
          peer(h.handle(LeiosNotification.Canceled))
        )
      yield assertEquals(ended, Left(PeerError.LeiosNotify(LeiosNotifyFault.UnexpectedCancel)))
    }
  }

  // --- votes ---

  dirs.test("a peer's votes reach the vote state, and the one that reaches the quorum certifies") {
    dir =>
      node(dir).use { (fetch, _) =>
        for
          votes <- LeiosVotesSuite.over(IO.pure(Right(Some(committee))), IO.pure(_ => true))
          events <- Ref.of[IO, Vector[LeiosNotifyEvent]](Vector.empty)
          // the peer sent the announcing block first, and the node accepted it
          handled <- handling(fetch, view(1.second), votes, events)((h, _) =>
            peer(
              h.handle(announcement("announcing")) *>
                h.handle(LeiosNotification.Votes(Vector(vote(0), vote(1)))) *>
                h.handle(LeiosNotification.Votes(Vector(vote(2), vote(3))))
            )
          )
          cert <- votes.certificate(voted)
          told <- events.get
        yield
          assertEquals(handled, Right(()))
          assert(cert.isDefined)
          // each vote counted once; the third completes the certificate
          assertEquals(
            told.collect { case LeiosNotifyEvent.VoteAcquired(_, v, _) => v.voter.index },
            Vector(0, 1, 2, 3)
          )
          // traced once, when the vote state records the certificate (`TraceLeiosCertified` when
          // `recordCertificate` inserted it, ouroboros-consensus a65b396b
          // `Ouroboros/Consensus/Leios/VoteState.hs:269-278`)
          assertEquals(told.count(_ == LeiosNotifyEvent.Certified(voted)), 1)
          assertEquals(
            told.indexOf(LeiosNotifyEvent.Certified(voted)),
            told.indexWhere {
              case LeiosNotifyEvent.VoteAcquired(_, v, _) => v.voter.index == 2
              case _                                      => false
            } + 1
          )
      }
  }

  dirs.test("a vote for an announcing block the peer never sent ends the connection") { dir =>
    // `ExnLeiosVoteWithoutAnnouncement` (ouroboros-consensus a65b396b
    // `MiniProtocol/LeiosNotify/Client/State.hs:474-477`), which rc-2026w48 ignored only to stay
    // compatible with the Leios prototype (consensus 966b2c856)
    node(dir).use { (fetch, _) =>
      for
        votes <- LeiosVotesSuite.over(IO.pure(Right(Some(committee))), IO.pure(_ => true))
        events <- Ref.of[IO, Vector[LeiosNotifyEvent]](Vector.empty)
        handled <- handling(fetch, view(1.second), votes, events)((h, _) =>
          peer(h.handle(LeiosNotification.Votes(Vector(vote(0)))))
        )
        counted <- votes.voters(voted)
      yield
        assertEquals(
          handled,
          Left(PeerError.LeiosNotify(LeiosNotifyFault.VoteWithoutAnnouncement(voted)))
        )
        assert(counted.isEmpty)
    }
  }

  dirs.test("a message with one vote for a block the peer never sent counts none of its votes") {
    dir =>
      // `checkLeiosVotes` runs over the whole message before the first `addVote`
      // (ouroboros-consensus a65b396b `Network/NodeToNode/LeiosNotify.hs:157-171`)
      node(dir).use { (fetch, _) =>
        val stray = rbHash(44)
        val other = right(Vote.sign(keys(1)._1, right(SeatId.fromInt(1)), stray))
        for
          votes <- LeiosVotesSuite.over(IO.pure(Right(Some(committee))), IO.pure(_ => true))
          events <- Ref.of[IO, Vector[LeiosNotifyEvent]](Vector.empty)
          sent = LeiosNotifyPeerState.empty
            .announcedBlock(first.headerHash, first.fields.election.slot)
          handled <- handling(fetch, view(1.second), votes, events, sent)((h, _) =>
            peer(h.handle(LeiosNotification.Votes(Vector(vote(0), other))))
          )
          counted <- votes.voters(voted)
        yield
          assertEquals(
            handled,
            Left(PeerError.LeiosNotify(LeiosNotifyFault.VoteWithoutAnnouncement(stray)))
          )
          assert(counted.isEmpty)
      }
  }

  /** The peer's messages of votes, after it sent `first` 's block and the node accepted it, handled
    * with the clock at `now` and every vote's election slot begun `voteAge` before it; the outcome,
    * and the seats the vote state counted.
    */
  private def votedAt(dir: Path, voteAge: FiniteDuration, messages: Vector[Vote]*)(
      v: LeiosNotifyView[IO] = view(1.second, voteAge = voteAge)
  ): IO[(Either[PeerError, Unit], Set[Int])] =
    node(dir).use { (fetch, _) =>
      for
        votes <- LeiosVotesSuite.over(IO.pure(Right(Some(committee))), IO.pure(_ => true))
        events <- Ref.of[IO, Vector[LeiosNotifyEvent]](Vector.empty)
        handled <- handling(fetch, v, votes, events)((h, _) =>
          peer(
            h.handle(announcement("announcing")) *>
              messages.toVector.traverse_(m => h.handle(LeiosNotification.Votes(m)))
          )
        )
        counted <- votes.voters(voted)
      yield (handled, counted.keySet.map(_.index))
    }

  private val election = first.fields.election.slot

  dirs.test("a peer's second vote of a seat in an election ends the connection (RepeatedVote)") {
    dir =>
      // `ExnLeiosRepeatedVote` (ouroboros-consensus a65b396b
      // `MiniProtocol/LeiosNotify/Client/State.hs:350-354, 478-479`), also across messages
      votedAt(dir, 5.seconds, Vector(vote(0), vote(1)), Vector(vote(1)))().map {
        (handled, counted) =>
          assertEquals(
            handled,
            Left(
              PeerError.LeiosNotify(
                LeiosNotifyFault.RepeatedVote(election, right(SeatId.fromInt(1)))
              )
            )
          )
          assertEquals(counted, Set(0, 1))
      }
  }

  dirs.test(
    "a vote 1 s after its slot began, voteFrom less the 2 s skew, counts; 1 ns sooner ends"
  ) { dir =>
    // the window opens 3 L_hdr = 3 s after the onset; `now < voteFrom - skew` refuses
    // (`State.hs:500-501` at ouroboros-consensus a65b396b), on the client's one reading of the
    // clock for the message; the vote accepted 2 s before its window opens is added once it opens
    // (`VoteState.hs:231-237`), here on virtual time
    for
      atBound <- TestControl.executeEmbed(
        IO.monotonic.flatMap(t0 =>
          votedAt(dir, 1.second, Vector(vote(0)))().flatMap(r =>
            IO.monotonic.map(t1 => (r, t1 - t0))
          )
        )
      )
      early <- votedAt(dir, 1.second - 1.nano, Vector(vote(0)))()
    yield
      assertEquals(atBound._1, (Right(()), Set(0)))
      assert(atBound._2 >= 2.seconds, atBound._2)
      assertEquals(
        early,
        (
          Left(
            PeerError.LeiosNotify(
              LeiosNotifyFault.VoteTooEarly(voted, election, 1.second - 1.nano)
            )
          ),
          Set.empty[Int]
        )
      )
  }

  dirs.test(
    "a vote 74 s after its slot began, voteUntil plus 60 s grace, is taken; 1 ns later ends"
  ) { dir =>
    // the deadline is 3 L_hdr + L_vote + L_diff = 14 s after the onset; `now > voteUntil +
    // voteLateGrace` refuses (`State.hs:502-503, 524-525` at ouroboros-consensus a65b396b)
    for
      atBound <- votedAt(dir, 74.seconds, Vector(vote(0)))()
      late <- votedAt(dir, 74.seconds + 1.nano, Vector(vote(0)))()
    yield
      // the peer keeps its connection, and the vote state has the vote only after its deadline
      // (`ArrivedTooLate`, `Ouroboros/Consensus/Leios/VoteState.hs:247` at a65b396b)
      assertEquals(atBound, (Right(()), Set.empty[Int]))
      assertEquals(
        late,
        (
          Left(
            PeerError.LeiosNotify(
              LeiosNotifyFault.VoteTooLate(voted, election, 74.seconds + 1.nano)
            )
          ),
          Set.empty[Int]
        )
      )
  }

  dirs.test("a vote whose slot is behind the immutable tip ends the connection (TooLate)") { dir =>
    // the peer's state still holds the announcing block, the immutable tip having passed its slot
    // since: no pruner has run yet (`Client/State.hs:486-488` at ouroboros-consensus a65b396b)
    val tip = Word64.clamped(election.toBigInt + 1)
    node(dir).use { (fetch, _) =>
      for
        votes <- LeiosVotesSuite.over(IO.pure(Right(Some(committee))), IO.pure(_ => true))
        events <- Ref.of[IO, Vector[LeiosNotifyEvent]](Vector.empty)
        sent = LeiosNotifyPeerState.empty.announcedBlock(first.headerHash, election)
        handled <- handling(fetch, view(1.second, immTip = Some(tip)), votes, events, sent)(
          (h, _) => peer(h.handle(LeiosNotification.Votes(Vector(vote(0)))))
        )
        counted <- votes.voters(voted)
      yield
        assertEquals(
          handled,
          Left(PeerError.LeiosNotify(LeiosNotifyFault.VoteTooLate(voted, election, 5.seconds)))
        )
        assert(counted.isEmpty)
    }
  }

  /** `v`, each of whose reads of an election `meanwhile` precedes. */
  private def during(v: LeiosNotifyView[IO], meanwhile: IO[Unit]): LeiosNotifyView[IO] =
    new LeiosNotifyView[IO]:
      def immutable = v.immutable
      def election(imm: LeiosImmutableTip, at: Word64) = meanwhile *> v.election(imm, at)
      def gate = v.gate

  dirs.test("a vote whose slot's votes are pruned as it is checked is judged again, and too late") {
    dir =>
      node(dir).use { (fetch, _) =>
        val deadline = picos(now) + BigInt(1)
        for
          votes <- LeiosVotesSuite.over(IO.pure(Right(Some(committee))), IO.pure(_ => true))
          events <- Ref.of[IO, Vector[LeiosNotifyEvent]](Vector.empty)
          st <- Ref.of[IO, LeiosNotifyPeerState](
            LeiosNotifyPeerState.empty.announcedBlock(first.headerHash, election)
          )
          // received at its slot's last time, 74 s in, and the pruner's turn comes a picosecond on
          atDeadline = during(
            view(1.second, voteAge = 74.seconds),
            st.update(_.prunedVotes(deadline))
          )
          handled <- registered(fetch) { id =>
            peer(
              fetch
                .notifyHandling(id, context(atDeadline, votes, events), st)
                .handle(LeiosNotification.Votes(Vector(vote(0))))
            )
          }
          counted <- votes.voters(voted)
          left <- st.get
        yield
          assertEquals(
            handled,
            Left(PeerError.LeiosNotify(LeiosNotifyFault.VoteTooLate(voted, election, 74.seconds)))
          )
          assert(counted.isEmpty)
          assert(left.votes.toMap.isEmpty)
      }
  }

  dirs.test("a vote early by its arrival is taken where the votes were pruned later meanwhile") {
    dir =>
      node(dir).use { (fetch, _) =>
        // the window opens 3 s in, less the 2 s skew
        val early = 1.second - 1.milli
        for
          votes <- LeiosVotesSuite.over(IO.pure(Right(Some(committee))), IO.pure(_ => true))
          events <- Ref.of[IO, Vector[LeiosNotifyEvent]](Vector.empty)
          sent = LeiosNotifyPeerState.empty.announcedBlock(first.headerHash, election)
          results <- Vector(BigInt(0), BigInt(2.millis.toNanos) * 1000).traverse(later =>
            Ref.of[IO, LeiosNotifyPeerState](sent).flatMap { st =>
              val pruned = st.update(_.prunedVotes(picos(now) + later))
              registered(fetch)(id =>
                peer(
                  fetch
                    .notifyHandling(
                      id,
                      context(during(view(1.second, voteAge = early), pruned), votes, events),
                      st
                    )
                    .handle(LeiosNotification.Votes(Vector(vote(0))))
                )
              ).product(st.get.map(_.votedIn(election, right(SeatId.fromInt(0)))))
            }
          )
        yield assertEquals(
          results,
          Vector(
            (
              Left(PeerError.LeiosNotify(LeiosNotifyFault.VoteTooEarly(voted, election, early))),
              false
            ),
            (Right(()), true)
          )
        )
      }
  }

  dirs.test("an announcement repeated as the immutable tip passes it is not taken again") { dir =>
    node(dir).use { (fetch, _) =>
      val past = Word64.clamped(election.toBigInt + 1)
      for
        votes <- noCommittee
        events <- Ref.of[IO, Vector[LeiosNotifyEvent]](Vector.empty)
        st <- Ref.of[IO, LeiosNotifyPeerState](LeiosNotifyPeerState.empty)
        // the tip is read behind the announcement, and passes it before anything else is done
        still = view(1.second)
        moving = new LeiosNotifyView[IO]:
          def immutable = still.immutable <* st.update(_.prunedToImmTip(Some(past)))
          def election(imm: LeiosImmutableTip, at: Word64) = still.election(imm, at)
          def gate = still.gate
        result <- registered(fetch) { id =>
          def handle(v: LeiosNotifyView[IO]) = peer(
            fetch
              .notifyHandling(id, context(v, votes, events), st)
              .handle(announcement("announcing"))
          )
          (handle(still), handle(moving)).tupled
        }
        left <- st.get
      yield
        assertEquals(result._1, Right(()))
        assertEquals(
          result._2,
          Left(
            PeerError.LeiosNotify(
              LeiosNotifyFault
                .Announcement(first.header.slot, first.headerHash, AnnouncementError.Repeat)
            )
          )
        )
        assert(left.announcements.inSlot(election).isEmpty)
    }
  }

  dirs.test("an offer behind the immutable tip is taken until the peer's state is pruned to it") {
    dir =>
      node(dir).use { (fetch, _) =>
        val point = first.fields.point
        val past = Word64.clamped(election.toBigInt + 1)
        for
          votes <- noCommittee
          events <- Ref.of[IO, Vector[LeiosNotifyEvent]](Vector.empty)
          st <- Ref.of[IO, LeiosNotifyPeerState](LeiosNotifyPeerState.empty)
          result <- registered(fetch) { id =>
            def handle(v: LeiosNotifyView[IO], n: LeiosNotification) =
              peer(fetch.notifyHandling(id, context(v, votes, events), st).handle(n))
            val behind = view(1.second, immTip = Some(past))
            for
              announced <- handle(view(1.second), announcement("announcing"))
              body <- handle(behind, LeiosNotification.BlockOffer(point, Word32.wrap(2000)))
              _ <- st.update(_.prunedToImmTip(Some(past)))
              closure <- handle(behind, LeiosNotification.BlockTxsOffer(point))
            yield (announced, body, closure)
          }
        yield assertEquals(
          result,
          (
            Right(()),
            Right(()),
            Left(
              PeerError.LeiosNotify(
                LeiosNotifyFault.Offer(InvalidOffer.OfferTooOld(point, past))
              )
            )
          )
        )
      }
  }

  dirs.test("a vote for an announcement the node did not accept is dropped, its peer kept") { dir =>
    // `NotAnnounced` (ouroboros-consensus a65b396b `Ouroboros/Consensus/Leios/VoteState.hs:248`):
    // the peer sent the block, but the node's central state holds no announcement of it, so a badly
    // signed vote for it is not validated and costs the peer nothing
    val forged = right(Vote.sign(keys(1)._1, right(SeatId.fromInt(0)), voted))
    node(dir).use { (fetch, _) =>
      for
        votes <- LeiosVotesSuite.over(IO.pure(Right(Some(committee))), IO.pure(_ => true))
        events <- Ref.of[IO, Vector[LeiosNotifyEvent]](Vector.empty)
        sent = LeiosNotifyPeerState.empty.announcedBlock(first.headerHash, election)
        handled <- handling(fetch, view(1.second), votes, events, sent)((h, _) =>
          peer(
            h.handle(
              LeiosNotification.Votes(
                Vector(vote(0), forged.copy(voter = right(SeatId.fromInt(2))))
              )
            )
          )
        )
        counted <- votes.voters(voted)
      yield
        assertEquals(handled, Right(()))
        assert(counted.isEmpty)
    }
  }

  dirs.test("a vote of a seat the committee has not ends the connection, its block not accepted") {
    dir =>
      // "the node's client rejects nonexistent seats even for an announcement the node ignores"
      // (`Test/Consensus/Leios/LeiosNotify/Node.hs:256-271` at ouroboros-consensus ee9649b0)
      val none = right(SeatId.fromInt(SeatId.maxIndex))
      node(dir).use { (fetch, _) =>
        for
          votes <- LeiosVotesSuite.over(IO.pure(Right(Some(committee))), IO.pure(_ => true))
          events <- Ref.of[IO, Vector[LeiosNotifyEvent]](Vector.empty)
          sent = LeiosNotifyPeerState.empty.announcedBlock(first.headerHash, election)
          handled <- handling(fetch, view(1.second), votes, events, sent)((h, _) =>
            peer(h.handle(LeiosNotification.Votes(Vector(vote(0).copy(voter = none)))))
          )
        yield assertEquals(
          handled,
          Left(
            PeerError.LeiosNotify(
              LeiosNotifyFault
                .InvalidVote(
                  voted,
                  none,
                  election,
                  xyz.kd5ujc.scarab.ledger.InvalidVoteReason.SeatNotResolvable
                )
            )
          )
        )
      }
  }

  dirs.test(
    "a vote whose signature decodes but does not verify ends the connection (InvalidVote)"
  ) { dir =>
    // `VoteInvalid` (`BadSignature`) thrown as `ExnLeiosInvalidVote` (ouroboros-consensus a65b396b
    // `Ouroboros/Consensus/Network/NodeToNode/LeiosNotify.hs:166-167`,
    // `Ouroboros/Consensus/Leios/VoteState.hs:318-327`): seat 0's vote signed with seat 1's key,
    // a signature on the curve that verifies under no key of seat 0's; the votes before it count
    val forged = right(Vote.sign(keys(1)._1, right(SeatId.fromInt(0)), voted))
    votedAt(dir, 5.seconds, Vector(vote(1)), Vector(forged, vote(2)))().map { (handled, counted) =>
      assertEquals(
        handled,
        Left(
          PeerError.LeiosNotify(
            LeiosNotifyFault.InvalidVote(
              voted,
              right(SeatId.fromInt(0)),
              election,
              xyz.kd5ujc.scarab.ledger.InvalidVoteReason.BadSignature
            )
          )
        )
      )
      assertEquals(counted, Set(1))
    }
  }

  dirs.test("a seat past the committee or without a key ends the connection (InvalidVote)") { dir =>
    // `SeatNotResolvable` and `SeatHasNoKey` (`VoteState.hs:321-323` at ouroboros-consensus
    // a65b396b), against the election's committee the client's view gives
    val keyless = TipCommittee(
      right(Committee.honoured(Vector(Seat(Weight(Rational(1, 1)), None)))),
      Weight(Rational(3, 4))
    )
    val noKey = new LeiosNotifyView[IO]:
      private val base = view(1.second)
      def immutable = base.immutable
      def election(imm: LeiosImmutableTip, at: Word64) =
        IO.pure(Right(VoteElection.Leios(keyless, periods)))
      def gate = base.gate
    for
      past <- votedAt(dir, 5.seconds, Vector(vote(1)))(noKey)
      none <- votedAt(dir, 5.seconds, Vector(vote(0)))(noKey)
    yield
      def invalid(seat: Int, reason: xyz.kd5ujc.scarab.ledger.InvalidVoteReason) =
        Left(
          PeerError.LeiosNotify(
            LeiosNotifyFault.InvalidVote(voted, right(SeatId.fromInt(seat)), election, reason)
          )
        )
      assertEquals(
        past._1,
        invalid(1, xyz.kd5ujc.scarab.ledger.InvalidVoteReason.SeatNotResolvable)
      )
      assertEquals(none._1, invalid(0, xyz.kd5ujc.scarab.ledger.InvalidVoteReason.SeatHasNoKey))
  }

  dirs.test(
    "a badly signed vote after its deadline, or of a seat counted already, keeps its peer"
  ) { dir =>
    // `ArrivedTooLate` and `AlreadyKnown` come before the validation
    // (`VoteState.hs:246-253` at ouroboros-consensus a65b396b): neither is validated
    val forged = right(Vote.sign(keys(1)._1, right(SeatId.fromInt(0)), voted))
    for
      late <- votedAt(dir, 20.seconds, Vector(forged))()
      known <- node(dir).use { (fetch, _) =>
        for
          votes <- LeiosVotesSuite.over(IO.pure(Right(Some(committee))), IO.pure(_ => true))
          events <- Ref.of[IO, Vector[LeiosNotifyEvent]](Vector.empty)
          // one peer counts seat 0's vote; another sends a forged one of seat 0's
          _ <- handling(fetch, view(1.second), votes, events)((h, _) =>
            peer(
              h.handle(announcement("announcing")) *> h.handle(
                LeiosNotification.Votes(Vector(vote(0)))
              )
            )
          )
          other <- handling(fetch, view(1.second), votes, events)((h, _) =>
            peer(
              h.handle(announcement("announcing")) *> h.handle(
                LeiosNotification.Votes(Vector(forged))
              )
            )
          )
        yield other
      }
    yield
      assertEquals(late, (Right(()), Set.empty[Int]))
      assertEquals(known, Right(()))
  }

  dirs.test(
    "an election the node cannot read of its immutable tip ends the connection, uncharged"
  ) { dir =>
    val defect = xyz.kd5ujc.scarab.ledger.LeiosCertificationDefect.CommitteeOfNode11_1
    val unread = new LeiosNotifyView[IO]:
      private val base = view(1.second)
      def immutable = base.immutable
      def election(imm: LeiosImmutableTip, at: Word64) = IO.pure(Left(defect))
      def gate = base.gate
    votedAt(dir, 5.seconds, Vector(vote(0)))(unread).map { (handled, counted) =>
      assertEquals(handled, Left(PeerError.LeiosVoteElectionUndecided(election, defect)))
      assertEquals(
        FailurePolicy.classify(PeerError.LeiosVoteElectionUndecided(election, defect)),
        xyz.kd5ujc.scarab.network.selection.FailureClass.NotThePeers
      )
      assert(counted.isEmpty)
    }
  }

  // --- a round trip: the node's client against the node's server ---

  private val chainSource = new ChainSyncServer.Source[IO, Bytes]:
    def intersect(points: Vector[xyz.kd5ujc.scarab.protocol.ChainSync.Point]) =
      IO.pure(Left(xyz.kd5ujc.scarab.protocol.ChainSync.Tip.Origin))
    def poll = IO.pure(None)
    def await = IO.never[ChainSyncServer.Update[Bytes]]

  dirs.test(
    "a hot activation's LeiosNotify client takes the votes sent before it came in one message, and one after, then quits"
  ) { dir =>
    (node(dir / "a"), node(dir / "b")).tupled.use { case ((server, served), (client, _)) =>
      for
        serverVotes <- LeiosVotesSuite.over(
          IO.pure(Right(Some(committee))),
          IO.pure(_ => true),
          relayed = server.relayed.pure[IO]
        )
        clientVotes <- LeiosVotesSuite.over(IO.pure(Right(Some(committee))), IO.pure(_ => true))
        events <- SignallingRef.of[IO, Vector[LeiosNotifyEvent]](Vector.empty)
        sent <- Ref.of[IO, Vector[Reply]](Vector.empty)
        notifier = server.notifier
          .map(r =>
            new LeiosNotifyServer.Replies[IO]:
              def requested = r.requested
              def next = r.next.flatTap(reply => sent.update(_ :+ reply))
              def poll = r.poll.flatTap(_.traverse_(reply => sent.update(_ :+ reply)))
          )
        relay = (v: Vote) =>
          Handle
            .allow[LeiosVotesDefect](
              serverVotes
                .accepted(
                  AcceptedVote(
                    v,
                    first.fields.election.slot,
                    committee,
                    VoteWindow(BigInt(0), BigInt(10).pow(30))
                  ),
                  LeiosVotes.Verified.unread(v),
                  BigInt(0),
                  IO.pure(true)
                )
                .void
            )
            .rescue(e => IO.raiseError(new AssertionError(e.toString)))
        acquired = (n: Int) =>
          events.waitUntil(_.count {
            case LeiosNotifyEvent.VoteAcquired(_, _, _) => true
            case _                                      => false
          } >= n)
        // the server's node relayed these before the client's connection
        _ <- LeiosFetchRig.announced(server.central, ShouldRelay.DoRelay, first)
        _ <- Vector(1, 2, 3).traverse_(i => relay(vote(i)))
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
          leiosFetch = Some(LeiosFetchStoreHandler(served)),
          leiosNotify = Some(notifier)
        )
        context = LeiosNotifyContext[IO](
          clientVotes,
          view(1.second),
          clock,
          e => events.update(_ :+ e),
          AnnouncedHeaders(BigInt(21600), ReferenceBuild.Leios)
        )
        (a, b) <- Bearer.inMemory[IO](64)
        result <- typed(
          Served
            .accept(b, magic, handlers, LeiosFetchRig.accepting)
            .background
            .surround(
              NodeToNode
                .warmOverWithResults[IO, Bytes, Unit](
                  a,
                  magic,
                  ChainSyncFixtures.rawItem,
                  (),
                  LeiosFetchRig.dialling
                )
                .use { warm =>
                  (warm.applications.activateHot *>
                    warm.applications.startHot(false, leiosNotify = true)).flatMap { results =>
                    warm
                      .startHotProtocols(
                        results,
                        None,
                        None,
                        ChainSyncTimeouts.PeerTrust.Untrustable,
                        None,
                        leiosNotify =
                          Some(client.notifyInitiator(upstream, PeerPopulation.Ordinary, context))
                      )
                      .use(connection =>
                        acquired(3) *> relay(vote(0)) *> acquired(4) *>
                          // the clean end: the client quits, drains and has the server's MsgDone
                          connection.finishGracefully(false)
                      ) *> warm.applications.terminateHot *>
                      warm.applications.awaitAll(Set(ProtocolResults.Temperature.Hot))
                  }
                }
            )
        )
        told <- events.get
        replies <- sent.get
        counted <- clientVotes.voters(voted)
        left <- client.shared.facts.peers.map(_.registered)
      yield
        assertEquals(
          result,
          Right(
            ProtocolResults.LastToFinish.AllSucceeded(
              Map(
                Protocols.ChainSync -> (),
                Protocols.BlockFetch -> (),
                Protocols.LeiosNotify -> ()
              )
            )
          )
        )
        assertEquals(
          told.collect { case LeiosNotifyEvent.Announced(_, p, _, _) =>
            p
          },
          Vector(first.fields.point)
        )
        assertEquals(
          replies,
          Vector(
            relayed(first),
            Reply.Votes(NonEmptyVector.of(vote(1), vote(2), vote(3))),
            Reply.Votes(NonEmptyVector.one(vote(0)))
          )
        )
        assertEquals(counted.keySet.map(_.index), Set(0, 1, 2, 3))
        assert(left.isEmpty)
    }
  }

  dirs.test(
    "a refused reply ends the activation's LeiosNotify client as the peer's fault, tried again later"
  ) { dir =>
    (node(dir / "a"), node(dir / "b")).tupled.use { case ((_, served), (client, _)) =>
      val unannounced = next.fields.point
      for
        votes <- noCommittee
        // a server that answers each request with an offer of what it never announced
        offering = IO.pure[LeiosNotifyServer.Replies[IO]](
          new LeiosNotifyServer.Replies[IO]:
            def requested = IO.pure(LeiosNotifyServer.Requested.NotExcessive)
            def next = IO.pure(Reply.BlockOffer(unannounced, Word32.wrap(2000)))
            def poll = next.map(Some(_))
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
          leiosFetch = Some(LeiosFetchStoreHandler(served)),
          leiosNotify = Some(offering)
        )
        context = LeiosNotifyContext[IO](
          votes,
          view(1.second),
          clock,
          _ => IO.unit,
          AnnouncedHeaders(BigInt(21600), ReferenceBuild.Leios)
        )
        (a, b) <- Bearer.inMemory[IO](64)
        ended <- typed(
          Served
            .accept(b, magic, handlers, LeiosFetchRig.accepting)
            .background
            .surround(
              NodeToNode
                .warmOverWithResults[IO, Bytes, Unit](
                  a,
                  magic,
                  ChainSyncFixtures.rawItem,
                  (),
                  LeiosFetchRig.dialling
                )
                .use { warm =>
                  def notifyEnded: IO[NetworkError] =
                    warm.applications.snapshot.flatMap(s =>
                      s.entries.get(Protocols.LeiosNotify).map(_.result) match
                        case Some(ProtocolResults.Result.Errored(e: NetworkError)) => IO.pure(e)
                        case _ => s.changed *> notifyEnded
                    )
                  (warm.applications.activateHot *>
                    warm.applications.startHot(false, leiosNotify = true)).flatMap { results =>
                    warm
                      .startHotProtocols(
                        results,
                        None,
                        None,
                        ChainSyncTimeouts.PeerTrust.Untrustable,
                        None,
                        leiosNotify =
                          Some(client.notifyInitiator(upstream, PeerPopulation.Ordinary, context))
                      )
                      .surround(notifyEnded)
                  }
                }
            )
        )
      yield
        val fault = PeerError.LeiosNotify(
          LeiosNotifyFault.Offer(
            InvalidOffer.BlockOfferWithoutAnnouncement(unannounced, Word32.wrap(2000))
          )
        )
        assertEquals(
          ended,
          Right(NetworkError.BearerClosed(NetworkError.Closure.AbortedBy(fault)))
        )
        assertEquals(
          ended.map(Peer.networkFault),
          Right(Fault.Failed(fault))
        )
        assertEquals(
          FailurePolicy.classify(fault),
          xyz.kd5ujc.scarab.network.selection.FailureClass.Transient
        )
    }
  }
