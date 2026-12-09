// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{IO, Ref, Resource}
import cats.effect.std.{AtomicCell, Queue}
import cats.effect.testkit.TestControl
import cats.mtl.{Handle, Raise}
import cats.syntax.all.*
import java.nio.file.Path
import org.scalacheck.Gen
import org.scalacheck.rng.Seed
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.{
  AnnouncingHeader,
  IsBigLedgerPeer,
  LeiosOutstanding,
  StdGen
}
import xyz.kd5ujc.scarab.consensus.state.{ChainDepState, ProtocolState}
import xyz.kd5ujc.scarab.crypto.bls.{BlsFixtures, RbHash, SeatId, Vote}
import xyz.kd5ujc.scarab.ledger.PeerError
import xyz.kd5ujc.scarab.ledger.state.{SlotNo, WithOrigin}
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.network.LeiosNotifyServer.{Reply, Requested}
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint, Era}
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word32, Word64}
import xyz.kd5ujc.scarab.storage.{
  BodyWritten,
  LeiosEb,
  LeiosEbNotification,
  LeiosStore,
  LeiosStoreError,
  LocalFill,
  PointWritten
}

import LeiosNotifyClientOracle.{Arrival, PeerState, Violation}
import LeiosSyntheticHeaders.{Announced, announcing, base, ebHash, header, tagged}

/** Every reply the Leios build's LeiosNotify servers send passes the checks an rc-2026w49 client
  * makes of its upstream peer ([[LeiosNotifyClientOracle]]), whose failure disconnects the node.
  * Seeded schedules drive the node's own code: the announcements of headers its ChainSync accepts
  * (a catching-up node's among them, far older than a downstream peer takes), forges and receives
  * over LeiosNotify, each by the relay rule of its path; the bodies and closures its store acquires
  * at any time after; the votes its vote state counts within their windows; the downstream peers'
  * requests, their reconnections, and both its own and the peers' immutable tips moving, each
  * peer's at least `maxAnnouncementAgeSend` and the margin of `LeiosAnnouncementAgeLimits` behind
  * the clock, as the reference requires of a network's configuration (ouroboros-consensus a65b396b
  * `Ouroboros/Consensus/MiniProtocol/LeiosNotify/Client/Announcements/Validation.hs:401-440`). Time
  * is `TestControl` 's, one-second slots from the Unix epoch. Every server's pump runs, and every
  * reply is judged at the time it is queued, a peer holding requests outstanding receiving it then.
  */
class LeiosNotifyRelayPropertySuite extends FailsOnUncaught:
  import LeiosNotifyRelayPropertySuite.*

  private val source = Path.of("fixtures/leios/testnet")
  private val setup = RecordedLeiosSetup
    .fromConfigFile(source.resolve("config/config.json"))
    .fold(e => fail(e.message), identity)

  /** The header state a header is rolled forward over: the fixture's, which certifies nothing for
    * the copies, whose bodies hold no certificate.
    */
  private val predecessor: NodeHeaderState =
    val initial = ProtocolState.initial(Era.Conway, setup.identity.shelleyGenesis)
    val praos = initial.dep match
      case ChainDepState.Praos(p) => p
      case other                  => fail(s"unexpected initial protocol: $other")
    NodeHeaderState.Shelley(
      initial.copy(dep =
        ChainDepState.Praos2(
          xyz.kd5ujc.scarab.consensus.Praos2.State(
            praos.copy(lastSlot = WithOrigin.At(SlotNo.fromUnsigned(base.slot.toLong))),
            None
          )
        )
      ),
      None,
      None,
      None,
      LeiosViews.bounded(Word32.wrap(260000))
    )

  private val signed: Vote = BlsFixtures.right(
    Vote.sign(
      BlsFixtures.key(966)._1,
      BlsFixtures.right(SeatId.fromInt(1)),
      RbHash.fromBytes(tagged(0x20, 0)).getOrElse(fail("not 32 bytes"))
    )
  )

  /** A downstream peer as the schedule leaves it: its client's state, its immutable tip's slot, and
    * how far that tip trails the clock, in slots.
    */
  private final case class Downstream(state: PeerState, immTip: BigInt, lag: BigInt)

  private val fresh: Downstream = Downstream(PeerState.empty, BigInt(0), BigInt(LagFloor))

  /** What the downstream peers were sent, judged as each arrives. */
  private final case class Judged(
      peers: Map[Int, Downstream],
      replies: Int,
      offers: Int,
      votes: Int,
      violations: Vector[(Int, Reply, Violation)]
  )

  /** One schedule run against the node's servers, `relayRule` relaying its roll-forwards and the
    * servers hearing of the store's writes as `offers` says, every reply judged by the client
    * checks, with the announcement each header carries read from the schedule.
    */
  private def run(relayRule: RelayRule, offers: Offers = Offers.AtPoint)(
      schedule: Vector[Step]
  ): IO[Judged] =
    val anc: Map[Bytes, AnnouncingHeader] =
      schedule
        .collect {
          case Step.RolledForward(a) => a
          case Step.Forged(a)        => a
          case Step.Notified(a)      => a
        }
        .map(a => header(a).raw -> announcing(a))
        .toMap
    val oracle = LeiosNotifyClientOracle.judge(anc.get)
    def judged(acc: Judged, peer: Int, now: BigInt, reply: Reply): Judged =
      val down = acc.peers.getOrElse(peer, fresh)
      // the peer's immutable tip: as far behind the clock as its lag, never moving back
      val immTip = down.immTip.max(now / Picos - down.lag)
      val counted = acc.copy(
        replies = acc.replies + 1,
        offers = acc.offers + (reply match
          case _: Reply.BlockOffer | _: Reply.BlockTxsOffer => 1
          case _: Reply.Announcement | _: Reply.Vote        => 0),
        votes = acc.votes + (reply match
          case _: Reply.Vote                                                        => 1
          case _: Reply.Announcement | _: Reply.BlockOffer | _: Reply.BlockTxsOffer => 0)
      )
      oracle(down.state, reply, arrival(now, immTip)).fold(
        v =>
          counted.copy(
            peers = acc.peers.updated(peer, down.copy(immTip = immTip)),
            violations = acc.violations :+ ((peer, reply, v))
          ),
        next =>
          counted.copy(peers = acc.peers.updated(peer, down.copy(state = next, immTip = immTip)))
      )
    for
      inbox <- Queue.unbounded[IO, Step]
      outbox <- Queue.unbounded[IO, Vector[(Int, BigInt, Reply)]]
      control <- TestControl.execute(node(relayRule, offers, inbox, outbox))
      _ <- control.advanceAndTick(Start)
      result <- schedule.foldLeftM(Judged(Map.empty, 0, 0, 0, Vector.empty)) { (j, step) =>
        val moved = step match
          case Step.Advance(by) => control.advanceAndTick(by)
          case other            => inbox.offer(other) *> control.tick
        val reset = step match
          case Step.Reconnect(peer, lag) =>
            j.copy(peers =
              j.peers.updated(peer, Downstream(PeerState.empty, BigInt(0), BigInt(lag)))
            )
          case _ => j
        (moved *> inbox.offer(Step.Drain) *> control.tick *> outbox.tryTake).map {
          case None       => fail(s"the node did not answer the drain after $step")
          case Some(sent) => sent.foldLeft(reset)((acc, s) => judged(acc, s._1, s._2, s._3))
        }
      }
    yield result

  /** The node: its central announcement state, its ChainSync handling of one upstream peer, and a
    * LeiosNotify server for each downstream peer, each with its pump, fed as `inbox` says; at each
    * drain, what the servers queued, by peer, with the time.
    */
  private def node(
      relayRule: RelayRule,
      offers: Offers,
      inbox: Queue[IO, Step],
      outbox: Queue[IO, Vector[(Int, BigInt, Reply)]]
  ): IO[Unit] =
    for
      central <- AtomicCell[IO].of(LeiosCentral.empty[IO])
      immutable <- Ref.of[IO, Option[Word64]](None)
      shared <- LeiosFetchShared.create[IO, Int](
        LeiosOutstanding.empty[Int](StdGen.mk(4), Word64.clamped(0))
      )
      vars <- LeiosPeerVars.create[IO](IsBigLedgerPeer.NotBigLedgerPeer)
      chainSync = LeiosChainSync(
        shared,
        vars,
        central,
        pointsOnly,
        _ => IO.pure(None),
        onset,
        e => IO.raiseError(new AssertionError(e.toString))
      )
      servers <- Ref.of[IO, Map[Int, Server]](Map.empty)
      _ <- (Peers.traverse_(open(central, immutable, servers, _)) *>
        served(relayRule, offers, inbox, outbox, central, immutable, chainSync, servers))
        .guarantee(servers.get.flatMap(_.values.toVector.traverse_(_.release)))
    yield ()

  /** One downstream peer's server: its replies, the queues of acquisitions and votes it is
    * subscribed by, and its release.
    */
  private final case class Server(
      replies: xyz.kd5ujc.scarab.network.LeiosNotifyServer.Replies[IO],
      acquired: Queue[IO, LeiosEbNotification],
      voted: Queue[IO, Vote],
      release: IO[Unit]
  )

  private def open(
      central: AtomicCell[IO, LeiosCentral[IO]],
      immutable: Ref[IO, Option[Word64]],
      servers: Ref[IO, Map[Int, Server]],
      peer: Int
  ): IO[Unit] =
    (Queue.unbounded[IO, LeiosEbNotification], Queue.unbounded[IO, Vote]).flatMapN(
      (acquired, voted) =>
        LeiosNotifyRelay
          .server(
            central,
            Resource.pure(acquired),
            Resource.pure(voted),
            immutable.get,
            onset,
            deadline
          )
          .flatTap(_.pump.background)
          .allocated
          .flatMap((replies, release) =>
            servers.update(_.updated(peer, Server(replies, acquired, voted, release)))
          )
    )

  private def served(
      relayRule: RelayRule,
      offers: Offers,
      inbox: Queue[IO, Step],
      outbox: Queue[IO, Vector[(Int, BigInt, Reply)]],
      central: AtomicCell[IO, LeiosCentral[IO]],
      immutable: Ref[IO, Option[Word64]],
      chainSync: LeiosChainSync[IO],
      servers: Ref[IO, Map[Int, Server]]
  ): IO[Unit] =
    inbox.take.flatMap {
      case Step.Drain =>
        (IO.realTimeInstant.map(LeiosNotifyHandling.picos), servers.get).flatMapN((now, all) =>
          all.toVector
            .sortBy(_._1)
            .flatTraverse((peer, s) => drained(s).map(_.map(r => (peer, now, r))))
            .flatMap(outbox.offer)
        )
      case Step.RolledForward(a) =>
        relayRule match
          case RelayRule.Node =>
            peerError(chainSync.rolledForwardLeios(header(a), predecessor))
          // rc-2026w47's rule, which relays the announcement of every roll-forward
          case RelayRule.Always =>
            LeiosCentral.announced(central, ShouldRelay.DoRelay, announcing(a), IO.unit)
      case Step.Forged(a) =>
        // the forge's rule, as `LeiosFetchNode` applies it to the header it built
        relayedNow(a).flatMap(LeiosCentral.announced(central, _, announcing(a), IO.unit))
      case Step.Notified(a) =>
        // the rule of an announcement a LeiosNotify peer sent: accepted up to
        // `maxAnnouncementAgeRecv`, relayed up to `maxAnnouncementAgeSend`
        (onset(a.slot), IO.realTimeInstant).flatMapN((at, now) =>
          LeiosNotifyHandling
            .ageVerdict(LeiosNotifyHandling.age(at, now))
            .traverse_(LeiosCentral.announced(central, _, announcing(a), IO.unit))
        )
      case Step.Wrote(point, size, sharing, kind) =>
        // the store keeps one body and one closure per hash: a write gives them to every point of
        // the hash announced so far, `sharing`; the servers hear what the node's own channel
        // publishes ([[LeiosAcquired.fetched]]), or, under rc-2026w47's sharing, every point's
        val written = kind match
          case WriteKind.Body =>
            BodyWritten(sharing, Vector.empty, Vector.empty)
          case WriteKind.Txs => BodyWritten(Vector.empty, sharing, Vector.empty)
        val heard = offers match
          case Offers.AtPoint =>
            kind match
              case WriteKind.Body => LeiosAcquired.atPoint(point, Word32.wrap(size.toLong), written)
              case WriteKind.Txs  => LeiosAcquired.closedAt(point, sharing)
          case Offers.EveryPoint =>
            LeiosEbNotification.of(Word32.wrap(size.toLong), written)
        servers.get.flatMap(_.values.toVector.traverse_(s => heard.traverse_(s.acquired.offer)))
      case Step.Voted(rb, seat) =>
        val vote = signed.copy(
          announcingRbHash = RbHash.fromBytes(tagged(0x20, rb)).getOrElse(fail("not 32 bytes")),
          voter = BlsFixtures.right(SeatId.fromInt(seat))
        )
        servers.get.flatMap(_.values.toVector.traverse_(_.voted.offer(vote)))
      case Step.Requests(peer, n) =>
        servers.get.flatMap(
          _.get(peer).traverse_(s =>
            s.replies.requested
              .flatMap {
                case Requested.NotExcessive => IO.unit
                case other                  => IO.raiseError(new AssertionError(other.toString))
              }
              .replicateA_(n)
          )
        )
      case Step.Reconnect(peer, _) =>
        servers
          .modify(all => (all - peer, all.get(peer)))
          .flatMap(_.traverse_(_.release)) *> open(central, immutable, servers, peer)
      case Step.ImmutableTip(slot) =>
        immutable.update(old =>
          Some(old.fold(Word64.clamped(slot))(o => Word64.clamped(o.toBigInt.max(slot))))
        )
      case Step.Advance(_) => IO.unit
    }.foreverM

  /** Every reply a server queued, oldest first. */
  private def drained(s: Server): IO[Vector[Reply]] =
    s.replies.poll.flatMap {
      case None        => IO.pure(Vector.empty)
      case Some(reply) => drained(s).map(reply +: _)
    }

  private def relayedNow(a: Announced): IO[ShouldRelay] =
    (onset(a.slot), IO.realTimeInstant).mapN((at, now) =>
      ShouldRelay.ofAge(LeiosNotifyHandling.age(at, now))
    )

  private def peerError(run: Raise[IO, PeerError] ?=> IO[Unit]): IO[Unit] =
    Handle.allow[PeerError](run).rescue(e => IO.raiseError(new AssertionError(e.toString)))

  /** A store that keeps nothing: the ChainSync handling writes only an announced point. */
  private val pointsOnly: LeiosStore[IO] = new LeiosStore[IO]:
    private def unused[A]: IO[A] = IO.raiseError(new AssertionError("the store is not read"))
    def writeEbPoint(point: EbPoint, announced: Word32)(using Raise[IO, LeiosStoreError]) =
      IO.pure(PointWritten(None, Vector.empty))
    def writeEbBody(point: EbPoint, eb: LeiosEb, fills: Vector[LocalFill])(using
        Raise[IO, LeiosStoreError]
    ) = unused
    def writeTxs(point: EbPoint, txs: Vector[(Int, Bytes)])(using Raise[IO, LeiosStoreError]) =
      unused
    def lookupEbBody(hash: EbHash)(using Raise[IO, LeiosStoreError]) = unused
    def lookupEbClosure(hash: EbHash)(using Raise[IO, LeiosStoreError]) = unused
    def lookupDownloadedEbClosure(hash: EbHash)(using Raise[IO, LeiosStoreError]) = unused
    def batchRetrieveTxs(hash: EbHash, offsets: Vector[Int])(using Raise[IO, LeiosStoreError]) =
      unused
    def scanEbPoints(using Raise[IO, LeiosStoreError]) = unused
    def scanCompleteEbClosuresNotOlderThanSlot(slot: Word64)(using Raise[IO, LeiosStoreError]) =
      unused
    def garbageCollect(slot: Word64)(using Raise[IO, LeiosStoreError]) = unused
    def promoteToImmutable(points: Vector[EbPoint])(using Raise[IO, LeiosStoreError]) = unused

  private def generated(gen: Gen[Vector[Step]], from: Long): Vector[Vector[Step]] =
    (0 until Schedules).toVector.map(n =>
      gen
        .apply(Gen.Parameters.default.withSize(Steps), Seed(from + n))
        .getOrElse(fail(s"schedule $n was not generated"))
    )

  private val schedules: Vector[Vector[Step]] = generated(scheduleGen(Requests.Ample), 0)

  /** Schedules whose peers hold few requests, so that the servers drop announcements, offers and
    * votes for want of one.
    */
  private val scarce: Vector[Vector[Step]] = generated(scheduleGen(Requests.Scarce), 1000)

  test("every reply the servers send passes an rc-2026w49 client's checks, over seeded schedules") {
    schedules.traverse(run(RelayRule.Node)).map { results =>
      val violations = results.zipWithIndex.flatMap((j, n) => j.violations.map(n -> _))
      assertEquals(violations.take(5), Vector.empty)
      // the schedules exercise what they are for: offers and votes reach the peers
      assert(results.map(_.offers).sum > 0, "no schedule offered anything")
      assert(results.map(_.votes).sum > 0, "no schedule relayed a vote")
    }
  }

  test(
    "a peer holding few requests is sent what it can take, nothing an rc-2026w49 client refuses"
  ) {
    // an announcement dropped for want of a request leaves its offers and votes unsent too: none
    // reaches the peer without its announcement (`ExnLeiosBlockOfferWithoutAnnouncement`,
    // `ExnLeiosVoteWithoutAnnouncement`)
    scarce.traverse(run(RelayRule.Node)).map { results =>
      val violations = results.zipWithIndex.flatMap((j, n) => j.violations.map(n -> _))
      assertEquals(violations.take(5), Vector.empty)
      assert(results.map(_.offers).sum > 0, "no schedule offered anything")
    }
  }

  test(
    "a body offered at every point of its hash, as the store shares it, is refused by the checks"
  ) {
    // the evasion of #1678's review: an endorser block announced at two slots, its body fetched for
    // one and offered at the other, is held there to the other slot's bound, which fell
    // (`ExnLeiosBlockOfferBadSize`); rc-2026w49 fetches and offers each point on its own
    // (`LeiosOutstanding`'s `ebState`, ouroboros-consensus a65b396b
    // `Ouroboros/Consensus/MiniProtocol/LeiosFetch/Decision.hs:238-251`)
    schedules.traverse(run(RelayRule.Node, Offers.EveryPoint)).map { results =>
      val refused = results.flatMap(_.violations).map(_._3).collect {
        case v: Violation.BlockOfferBadSize => v
      }
      assert(refused.nonEmpty, "no body was offered at another point of its hash and refused")
    }
  }

  test(
    "rc-2026w47's relay of every roll-forward, as a catching-up node's, is refused by the checks"
  ) {
    // the evasion the checks must catch: an announcement relayed at any age is older than a
    // downstream peer takes, or before its immutable tip
    schedules.traverse(run(RelayRule.Always)).map { results =>
      val refused = results.flatMap(_.violations).map(_._3).collect {
        case v: Violation.AnnouncementTooOld                 => v
        case v: Violation.AnnouncementSlotBeforeImmutableTip => v
      }
      assert(refused.nonEmpty, "no stale announcement was relayed and refused")
    }
  }

object LeiosNotifyRelayPropertySuite:
  val Picos: BigInt = BigInt(10).pow(12)

  /** Where each schedule's clock starts: slot 10,000. */
  val Start: FiniteDuration = 10000.seconds

  val Schedules: Int = 60

  /** The steps of each schedule. */
  val Steps: Int = 60

  /** How many requests a downstream peer holds: plenty, as a client keeps its pipeline full, or
    * few.
    */
  enum Requests:
    case Ample, Scarce

  /** How the announcement of a roll-forward is relayed: by the node's ChainSync handling, or by
    * rc-2026w47's rule, which relays it whatever its age.
    */
  enum RelayRule:
    case Node, Always

  /** The downstream peers. */
  val Peers: Vector[Int] = Vector(0, 1)

  /** The onset of a slot, one second each from the Unix epoch, in picoseconds. */
  val onset: BigInt => IO[BigInt] = slot => IO.pure(slot * Picos)

  /** The end of a slot's vote window, as the immutable tip places it ([[WindowUntil]]). */
  val deadline: Word64 => IO[Option[BigInt]] = slot =>
    IO.pure(Some((slot.toBigInt + WindowUntil) * Picos))

  /** The most bytes an endorser block of `slot` may have, the bound a client holds an offer to
    * (`llvMaxEbBodySize` of the slot's ledger view): it falls at [[BoundFalls]], so that an
    * endorser block announced on both sides of it is held to two bounds.
    */
  def maxEbBodySize(slot: BigInt): BigInt = if slot < BoundFalls then 512000 else 40000

  /** The slot from which the endorser-block bound is the lower one. */
  val BoundFalls: BigInt = Start.toSeconds + 300

  /** What the servers hear of a store write: what it acquired at the point it was written for
    * ([[LeiosAcquired.fetched]]), or what it gave every point of the hash, as the store's channel
    * publishes it and as the servers offered before #1678's review.
    */
  enum Offers:
    case AtPoint, EveryPoint

  /** A store write: a body's, or the transactions' that complete a closure. */
  enum WriteKind:
    case Body, Txs

  /** How many slots the peers' immutable tips forecast past themselves: the stability window. */
  val Horizon: BigInt = 6480

  /** The vote window: from 3 L_hdr after the slot's onset until 3 L_hdr + L_vote + L_diff after,
    * with L_hdr 1 s, L_vote 4 s and L_diff 7 s.
    */
  val WindowFrom: BigInt = 3
  val WindowUntil: BigInt = 14

  /** The clock skew the peers allow. */
  val Skew: BigInt = 2

  /** How far each peer's immutable tip may trail the clock: never less than
    * `maxAnnouncementAgeSend` and a minute's margin, at most a little more than a k of 108 blocks
    * of 20-second slots trails on the public testnet.
    */
  val LagFloor: Int = 360
  val LagCeiling: Int = 2400

  /** The arrival of a reply at `now`, at a peer whose immutable tip is at `immTip`. */
  def arrival(now: BigInt, immTip: BigInt): Arrival =
    Arrival(
      now,
      immTip,
      immTip + Horizon,
      _ * Picos,
      slot => Some(maxEbBodySize(slot)),
      slot => ((slot + WindowFrom) * Picos, (slot + WindowUntil) * Picos),
      Skew * Picos
    )

  enum Step:
    case Advance(by: FiniteDuration)
    case RolledForward(a: Announced)
    case Forged(a: Announced)
    case Notified(a: Announced)
    case Wrote(point: EbPoint, size: BigInt, sharing: Vector[EbPoint], kind: WriteKind)
    case Voted(rb: Int, seat: Int)
    case Requests(peer: Int, n: Int)
    case Reconnect(peer: Int, lag: Int)
    case ImmutableTip(slot: BigInt)
    case Drain

  /** A schedule: its steps, built with the clock they will run at, from slot `Start`. */
  def scheduleGen(requests: Requests): Gen[Vector[Step]] =
    final case class Built(
        now: BigInt,
        next: Int,
        announced: Vector[Announced],
        seats: Set[(BigInt, Int)],
        steps: Vector[Step]
    ):
      def and(step: Step): Built = copy(steps = steps :+ step)
      def advanced(by: Int): Built = copy(now = now + by).and(Step.Advance(by.seconds))
    def some[A](as: Vector[A]): Gen[Option[A]] =
      if as.isEmpty then Gen.const(None) else Gen.oneOf(as).map(Some(_))
    // a new announcement, up to `oldest` slots old; one of an earlier announcement's election
    // with another endorser block, an equivocation; or an earlier announcement's endorser block
    // announced again at another slot, in another election, its body of the same size
    def announcement(b: Built, oldest: Int): Gen[Announced] =
      for
        slot <- Gen.frequency(
          4 -> Gen.choose(b.now - 2, b.now),
          1 -> Gen.choose(b.now - oldest, b.now)
        )
        twin <- Gen.frequency(5 -> Gen.const(Option.empty[Announced]), 1 -> some(b.announced))
        same <- Gen.frequency(5 -> Gen.const(Option.empty[Announced]), 2 -> some(b.announced))
        pool <- Gen.choose(0, 3)
        eb <- Gen.choose(0, 1000000)
        size <- Gen.choose(BigInt(1), maxEbBodySize(slot))
      yield (twin, same) match
        case (Some(t), _)                      => Announced(b.next, t.slot, t.pool, eb, size)
        case (None, Some(o)) if o.slot != slot => Announced(b.next, slot, pool, o.eb, o.size)
        case (None, _)                         => Announced(b.next, slot, pool, eb, size)
    def announced(b: Built, a: Announced, as: Announced => Step): Built =
      b.copy(next = b.next + 1, announced = b.announced :+ a).and(as(a))
    def voted(b: Built, open: Announced => Boolean): Gen[Built] =
      some(b.announced.filter(open)).flatMap(
        _.fold(Gen.const(b))(a =>
          Gen
            .choose(0, 40)
            .map(seat =>
              if b.seats.contains(a.slot -> seat) then b
              else b.copy(seats = b.seats + (a.slot -> seat)).and(Step.Voted(a.id, seat))
            )
        )
      )
    def step(b: Built): Gen[Built] =
      // an announcement again, by any path: the node's own relayed back to it, or a peer's twice
      val again = some(b.announced).flatMap(
        _.fold(Gen.const(b))(a =>
          Gen
            .oneOf[Announced => Step](Step.RolledForward(_), Step.Forged(_), Step.Notified(_))
            .map(as => b.and(as(a)))
        )
      )
      // what the store writes for a point it fetched, at any time after the announcement, once or
      // again: a body of the size the point's slot allows, as the fetch holds it to its offer, or
      // the transactions that complete its closure; the store gives them to every point of the
      // hash announced so far
      val acquired = some(b.announced.filter(a => a.size <= maxEbBodySize(a.slot))).flatMap(
        _.fold(Gen.const(b)) { a =>
          val point = EbPoint(Word64.clamped(a.slot), ebHash(a.eb))
          val sharing = b.announced
            .filter(_.eb == a.eb)
            .map(o => EbPoint(Word64.clamped(o.slot), ebHash(o.eb)))
            .distinct
          Gen
            .oneOf(WriteKind.Body, WriteKind.Txs)
            .map(kind => b.and(Step.Wrote(point, a.size, sharing, kind)))
        }
      )
      // a vote the vote state counted: for an announcement the node accepted, within its window,
      // once per seat and slot
      val timely = voted(b, a => b.now >= a.slot + WindowFrom && b.now <= a.slot + WindowUntil)
      // a vote counted, or cast, late: after its window opened, at any time since, as a vote whose
      // verification was slow, or the node's own cast late
      val late = voted(b, a => b.now >= a.slot + WindowFrom)
      // a vote is cast 3 L_hdr after its slot began: the clock moved into the window
      val intoWindow = Gen.choose(3, 12).map(b.advanced)
      val (requestWeight, requested) = requests match
        case Requests.Ample  => (3, Gen.choose(1, 8))
        case Requests.Scarce => (2, Gen.choose(1, 2))
      Gen.frequency(
        3 -> Gen.choose(1, 20).map(b.advanced),
        1 -> Gen.choose(250, 700).map(b.advanced),
        3 -> announcement(b, 3000).map(announced(b, _, Step.RolledForward(_))),
        2 -> announcement(b, 0).map(announced(b, _, Step.Forged(_))),
        2 -> announcement(b, 700).map(announced(b, _, Step.Notified(_))),
        1 -> again,
        4 -> acquired,
        3 -> timely,
        1 -> late,
        2 -> intoWindow,
        requestWeight -> Gen
          .zip(Gen.oneOf(Peers), requested)
          .map((p, n) => b.and(Step.Requests(p, n))),
        1 -> Gen
          .zip(Gen.oneOf(Peers), Gen.choose(LagFloor, LagCeiling))
          .map((p, lag) => b.and(Step.Reconnect(p, lag))),
        1 -> Gen.choose(b.now - 3000, b.now).map(s => b.and(Step.ImmutableTip(s)))
      )
    val initial = requests match
      case Requests.Ample  => 8
      case Requests.Scarce => 2
    // every peer holds requests from the start, as a client keeps them outstanding
    val start = Built(BigInt(Start.toSeconds), 1, Vector.empty, Set.empty, Vector.empty)
      .and(Step.Requests(0, initial))
      .and(Step.Requests(1, initial))
    Gen.sized(n =>
      (1 to n)
        .foldLeft(
          Gen.const(start)
        )((acc, _) => acc.flatMap(step))
        .map(_.steps)
    )
