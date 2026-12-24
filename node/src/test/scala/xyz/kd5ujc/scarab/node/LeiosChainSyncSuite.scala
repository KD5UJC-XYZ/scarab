// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.node.leiosfetch.{FetchPeer, FetchPeersSuite, FetchShared}
import xyz.kd5ujc.scarab.consensus.leios.TwoCertificationClaims
import xyz.kd5ujc.scarab.consensus.leios.LeiosView
import xyz.kd5ujc.scarab.consensus.leios.EbBounds
import cats.effect.{IO, Resource}
import cats.effect.std.AtomicCell
import cats.mtl.Handle
import cats.syntax.all.*
import java.nio.file.Path
import scala.collection.immutable.SortedMap
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.Praos2
import xyz.kd5ujc.scarab.consensus.leios.fetch.ElectionFocus
import xyz.kd5ujc.scarab.consensus.leios.{BytesSize, ElId, OfferedHalves, PeerOffer}
import xyz.kd5ujc.scarab.consensus.state.{ChainDepState, ProtocolState}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.{EbAnnouncement, LeiosHeader, PeerError}
import xyz.kd5ujc.scarab.ledger.state.{BlockIssuer, KeyHash, SlotNo, WithOrigin}
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.protocol.{ChainSync, EbHash, EbPoint, Era, HfcHeader, ReferenceBuild}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** The Leios build's handling of a ChainSync client's accepted headers ([[LeiosChainSync]]),
  * against `recordLeiosOffer`, `recordLeiosCertOffer`, `noteCertificationClaim` and
  * `recordLeiosJumpOffers` (Leios fetch `Kernel.hs`, lines 296-448 at ouroboros-consensus
  * d6856cd1). Musashi block 24,192 announces an endorser block and block 24,193 certifies it.
  */
class LeiosChainSyncSuite extends FailsOnUncaught:
  private val source = Path.of("fixtures/leios/testnet-w49")
  private val setup = NodeSetup
    .fromConfigFile(ReferenceBuild.Leios)(source.resolve("config/config.json"))
    .fold(e => fail(e.message), identity)

  private val headers: Map[BigInt, LeiosHeader] = java.nio.file.Files
    .readAllLines(source.resolve("headers-after-505431.tsv"))
    .asScala
    .filter(l => l.nonEmpty && !l.startsWith("#"))
    .map(_.split('\t'))
    .map { cols =>
      val envelope = Bytes.fromHex(cols(4)).fold(e => fail(e.message), identity)
      BigInt(cols(1)) -> (HfcHeader.decode(envelope) match
        case Right(HfcHeader.Dijkstra(raw)) =>
          LeiosHeader.decode(raw).fold(e => fail(e.message), identity)
        case other => fail(s"unexpected header: $other"))
    }
    .toMap
  private val announcing = headers(BigInt(24192))
  private val certifying = headers(BigInt(24193))
  private val announcement: EbAnnouncement =
    announcing.leios.announcement.getOrElse(fail("the announcing header announces nothing"))
  private val bound = EbBounds(
    BytesSize.wrap(40000),
    BytesSize.wrap(260000),
    xyz.kd5ujc.scarab.protocol.LeiosWord.Word64.fromUnsigned(16547L)
  )

  /** The header state after `header`, as the gate leaves it: Praos2's state with the header's slot
    * last and its announcement, if it has one, by the hash of its issuer's key (`Praos2.reupdate`),
    * and the view it was validated against.
    */
  private def after(
      header: LeiosHeader,
      bound: LeiosView =
        LeiosViews.bounded(xyz.kd5ujc.scarab.protocol.LeiosWord.Word32.wrap(260000))
  ): NodeHeaderState =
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
          Praos2.State(
            praos.copy(lastSlot = WithOrigin.At(SlotNo.fromUnsigned(header.slot.toLong))),
            header.leios.announcement.map(Praos2.AnnouncedBy(issuer, _))
          )
        )
      ),
      None,
      None,
      None,
      bound
    )

  private val election =
    ElId(Word64.clamped(announcing.slot), Blake2b.hash224.hash(announcing.issuerVkey))
  private val point = EbPoint(Word64.clamped(announcing.slot), announcement.hash)

  /** The certifying header's own election, and the endorser block it announces. */
  private val ownElection =
    ElId(Word64.clamped(certifying.slot), Blake2b.hash224.hash(certifying.issuerVkey))
  private val ownPoint = EbPoint(
    Word64.clamped(certifying.slot),
    certifying.leios.announcement.getOrElse(fail("the certifying header announces nothing")).hash
  )

  private final case class Fixture(
      shared: FetchShared[IO, Int],
      id: LeiosPeerLifetimeId[Int],
      central: LeiosChainSync.Central[IO],
      handling: LeiosChainSync[IO]
  ):
    /** What the fetch holds of the peer. */
    def held: IO[FetchPeer] = LeiosFetchRig.held(shared, id)

  private val fixture: Resource[IO, Fixture] =
    for
      shared <- Resource.eval(LeiosFetchRig.shared)
      id <- LeiosFetchRig.registered(shared, 1)
      central <- Resource.eval(AtomicCell[IO].of(LeiosCentral.empty[IO]))
      handling = LeiosChainSync(
        shared,
        id,
        central,
        _ => IO.pure(None),
        LeiosNotifyRelaySuite.justBegun,
        LeiosAnnouncementAgeLimits.Default
      )
    yield Fixture(shared, id, central, handling)

  /** `eb` claimed certified for the election by a header the peer rolled forward to before. */
  private def claimed(f: Fixture, eb: EbHash): IO[Unit] =
    Handle
      .allow[TwoCertificationClaims](f.shared.peers.noteClaim(f.id, election, eb))
      .rescue(e => IO.raiseError(new AssertionError(e.toString)))

  private def peer[A](run: cats.mtl.Raise[IO, PeerError] ?=> IO[A]): IO[Either[PeerError, A]] =
    Handle.allow[PeerError](run.map(_.asRight[PeerError])).rescue(e => IO.pure(e.asLeft[A]))

  test("the notable headers are an announcement and the header that certifies it") {
    assert(!announcing.leios.blockBodyContainsLeiosCert)
    assert(certifying.leios.blockBodyContainsLeiosCert)
    assertEquals(certifying.prevHash, Some(announcing.hash))
  }

  test("a certifying roll-forward claims, offers the body and closure at the view's bound") {
    fixture.use { f =>
      for
        result <- peer(f.handling.rolledForward(certifying.dijkstraView, after(announcing)))
        offers <- f.held.map(_.offerings)
        claims <- f.held.map(_.certificationClaims)
        wake <- LeiosFetchRig.woken(f.shared)
        _ <- LeiosFetchRig.drained(f.shared)
        outstanding <- f.shared.outstanding.read
      yield
        assertEquals(result, Right(()))
        assertEquals(
          offers,
          SortedMap(
            point -> PeerOffer(
              Some(bound),
              OfferedHalves.BodyAndClosure(BytesSize.wrap(announcement.size))
            )
          )(using xyz.kd5ujc.scarab.consensus.leios.LeiosOrders.ebPointOrdering)
        )
        assertEquals(claims, SortedMap(election -> announcement.hash))
        assert(wake)
        // an offer never makes the fetch logic track an endorser block: what it tracks is the
        // certifying header's own announcement, of the next endorser block
        assertEquals(
          outstanding.ebState.keySet.toSet,
          certifying.leios.announcement
            .map(a => EbPoint(Word64.clamped(certifying.slot), a.hash))
            .toSet
        )
    }
  }

  test(
    "a certifying roll-forward whose predecessor's view is unknown records neither claim nor offer"
  ) {
    fixture.use { f =>
      for
        result <- peer(
          f.handling.rolledForward(certifying.dijkstraView, after(announcing, LeiosView.Unknown))
        )
        offers <- f.held.map(_.offerings)
        claims <- f.held.map(_.certificationClaims)
      yield
        assertEquals(result, Right(()))
        assertEquals(offers.size, 0)
        assertEquals(claims.size, 0)
    }
  }

  test("a second endorser block claimed certified for the election costs the connection") {
    fixture.use { f =>
      val rival = EbHash.fromBytes(Bytes(Vector.fill(32)(9.toByte)))
      for
        _ <- claimed(f, rival)
        result <- peer(f.handling.rolledForward(certifying.dijkstraView, after(announcing)))
        offers <- f.held.map(_.offerings)
      yield
        assertEquals(
          result,
          Left(
            PeerError.LeiosTwoCertificationClaims(
              election.slot,
              election.pool,
              rival,
              announcement.hash
            )
          )
        )
        assertEquals(offers.size, 0)
    }
  }

  // the callback's order (`Ouroboros/Consensus/Network/NodeToNode.hs:481-494` at
  // ouroboros-consensus ee9649b0): `enqueueLeiosAnnouncement`, then `recordLeiosCertOffer`
  test("a refused certification claim leaves the header's own announcement accepted") {
    fixture.use { f =>
      val rival = EbHash.fromBytes(Bytes(Vector.fill(32)(9.toByte)))
      for
        _ <- claimed(f, rival)
        result <- peer(f.handling.rolledForward(certifying.dijkstraView, after(announcing)))
        _ <- LeiosFetchRig.drained(f.shared)
        outstanding <- f.shared.outstanding.read
        counted <- f.central.get
      yield
        assertEquals(
          result,
          Left(
            PeerError.LeiosTwoCertificationClaims(
              election.slot,
              election.pool,
              rival,
              announcement.hash
            )
          )
        )
        assertEquals(outstanding.ebState.keySet.toSet, Set(ownPoint))
        assertEquals(counted.selfPeer.live.keySet, Set(ownElection))
    }
  }

  test("a header whose announcement the fetch no longer takes offers nothing") {
    fixture.use { f =>
      for
        _ <- LeiosFetchRig.drained(f.shared)
        result <- peer(f.handling.rolledForward(certifying.dijkstraView, after(announcing)))
        held <- f.held
      yield
        assertEquals(
          result,
          Left(PeerError.LeiosAnnouncementUnadmitted(certifying.dijkstraView.point))
        )
        assertEquals(held.offerings.size, 0)
        assertEquals(held.certificationClaims.size, 0)
    }
  }

  test("an announcing roll-forward queues its endorser block once to be focused") {
    fixture.use { f =>
      for
        first <- peer(f.handling.rolledForward(announcing.dijkstraView, after(certifying)))
        wakeFirst <- LeiosFetchRig.woken(f.shared)
        again <- peer(f.handling.rolledForward(announcing.dijkstraView, after(certifying)))
        wakeAgain <- LeiosFetchRig.woken(f.shared)
        _ <- LeiosFetchRig.drained(f.shared)
        outstanding <- f.shared.outstanding.read
        counted <- f.central.get
        offers <- f.held.map(_.offerings)
      yield
        assertEquals((first, again), (Right(()), Right(())))
        assert(wakeFirst)
        assert(!wakeAgain)
        assertEquals(
          outstanding.elFocus.get(election),
          Some(ElectionFocus.Announced(announcement.hash))
        )
        assertEquals(outstanding.ebState.keySet.toSet, Set(point))
        assertEquals(counted.selfPeer.live.keySet, Set(election))
        // an announcement is not this peer's offer: the roll-forward is not LeiosNotify
        assertEquals(offers.size, 0)
    }
  }

  /** A point at `slot` of a chain the notable headers are not on. */
  private def elsewhere(slot: BigInt): ChainSync.Point =
    ChainSync.Point.Block(
      ChainSync.UInt64.saturating(slot),
      Bytes.wrap(Array.fill(32)(0x5a.toByte))
    )

  private val jumpHeaders = Vector(
    announcing.dijkstraView -> Some(after(certifying)),
    certifying.dijkstraView -> Some(after(announcing))
  )
  private val jumpAnchor = elsewhere(announcing.slot - 1)

  // `past` of `headersWithPredecessorStates` (`Kernel.hs:437-448` at d6856cd1): split after the
  // anchor or the header the last jump ended at, or not at all where neither is there
  test("a jump's fragment is split at the last jump's head, after its anchor, or kept whole") {
    def past(through: ChainSync.Point) =
      LeiosChainSync.pastJumped(through, jumpAnchor, jumpHeaders).map((h, _) => h.slot)
    val all = Vector(announcing.slot, certifying.slot)
    assertEquals(past(ChainSync.Point.Origin), all)
    assertEquals(past(jumpAnchor), all)
    assertEquals(past(announcing.dijkstraView.point), Vector(certifying.slot))
    assertEquals(past(certifying.dijkstraView.point), Vector.empty)
    // another chain's header, even in the slot of one of these: the whole fragment is walked
    assertEquals(past(elsewhere(certifying.slot)), all)
    assertEquals(past(elsewhere(announcing.slot)), all)
  }

  test("a jump onto a fork of the last jump's chain offers its older headers") {
    fixture.use { f =>
      val elsewhereThen = elsewhere(certifying.slot)
      for
        // a first jump to a header on another chain, in the certifying header's slot
        _ <- peer(f.handling.jumped(elsewhereThen, Vector.empty))
        first <- f.held.map(_.jumpedThrough)
        // then a jump onto a fork that has another header in that slot
        second <- peer(f.handling.jumped(jumpAnchor, jumpHeaders))
        offers <- f.held.map(_.offerings)
        through <- f.held.map(_.jumpedThrough)
      yield
        assertEquals(first, elsewhereThen)
        assertEquals(second, Right(()))
        // the whole fragment is walked: the certifying header's offer is recorded
        assertEquals(offers.keySet.toSet, Set(point))
        assertEquals(through, certifying.dijkstraView.point)
    }
  }

  test("an accepted jump offers what its headers past the last jump would have, once") {
    fixture.use { f =>
      val headers = jumpHeaders
      for
        _ <- peer(f.handling.jumped(jumpAnchor, headers))
        offers <- f.held.map(_.offerings)
        through <- f.held.map(_.jumpedThrough)
        _ <- FetchPeersSuite.forgottenOffers(f.shared, f.id)
        _ <- peer(f.handling.jumped(jumpAnchor, headers))
        again <- f.held.map(_.offerings)
        _ <- LeiosFetchRig.drained(f.shared)
        outstanding <- f.shared.outstanding.read
      yield
        assertEquals(offers.keySet.toSet, Set(point))
        assertEquals(through, certifying.dijkstraView.point)
        // the jump announces nothing, and its headers are not offered twice
        assertEquals(outstanding.ebState.size, 0)
        assertEquals(again.size, 0)
    }
  }
