// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios

import cats.data.Writer
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{
  AnnouncementError,
  AnnouncementInvalidity,
  EbAnnouncement,
  Header,
  HeaderVersionInfo,
  InvalidOffer,
  LeiosHeader,
  LeiosHeaderFields,
  OfferedPart,
  VrfCert
}
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint}
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word32, Word64}

/** What a LeiosNotify client remembers of its upstream peer ([[LeiosNotifyPeerState]]) against
  * `LeiosNotifyPeerState`, `checkLeiosBlockOffer`, `checkLeiosClosureOffer`, `announcedIt` and
  * `pruneLeiosNotifyPeerState` (ouroboros-consensus d6856cd1
  * `MiniProtocol/LeiosNotify/Client/State.hs:109-279`), and the per-peer announcement checks.
  */
class LeiosNotifyPeerStateSuite extends munit.FunSuite:
  private def bytes(n: Int, b: Int): Bytes = Bytes(Vector.fill(n)(b.toByte))
  private def eb(b: Int): EbHash = EbHash.fromBytes(bytes(32, b))
  private def w64(n: Long): Word64 = Word64.fromUnsigned(n)

  /** A header of `pool` at `slot` announcing `ebHash`, told apart by `hash`. */
  private def announcing(slot: Long, ebHash: Int, hash: Int = 1, pool: Int = 7): AnnouncingHeader =
    val header = LeiosHeader(
      bytes(8, hash),
      bytes(32, hash),
      bytes(32, hash),
      BigInt(1),
      BigInt(slot),
      None,
      bytes(32, pool),
      bytes(32, 3),
      VrfCert(bytes(64, 4), bytes(80, 5)),
      BigInt(0),
      bytes(32, 6),
      Header.OpCert(bytes(32, 8), BigInt(0), BigInt(0), bytes(64, 9)),
      LeiosHeaderFields(
        HeaderVersionInfo(BigInt(12), BigInt(0)),
        false,
        Some(EbAnnouncement(eb(ebHash), 1234L))
      ),
      bytes(448, 10)
    )
    AnnouncingHeader.of(header).getOrElse(fail("announces nothing"))

  private val a = announcing(100, ebHash = 1)
  private val point = a.fields.point
  private val size = BytesSize.wrap(1234L)

  /** The state with `anc` counted as the peer's. */
  private def withAnnounced(anc: AnnouncingHeader*): LeiosNotifyPeerState =
    anc.foldLeft(LeiosNotifyPeerState.empty) { (st, x) =>
      st.copy(announcements =
        st.announcements.extendLive(x.fields.election, x).fold(e => fail(e.toString), _._2)
      )
    }

  test("a peer announced a point when one of its announcements in the point's slot names it") {
    val st = withAnnounced(a, announcing(101, ebHash = 2, hash = 2))
    assert(st.announcedIt(point))
    assert(!st.announcedIt(EbPoint(point.slot, eb(2))))
    assert(st.announcedIt(EbPoint(w64(101), eb(2))))
    // an equivocation's second announcement counts too
    val second = announcing(100, ebHash = 3, hash = 3)
    assert(withAnnounced(a, second).announcedIt(EbPoint(point.slot, eb(3))))
    // another pool's announcement in the slot counts
    val other = announcing(100, ebHash = 4, hash = 4, pool = 9)
    assert(withAnnounced(other).announcedIt(EbPoint(point.slot, eb(4))))
  }

  private val forecastLimit = Right(Some(Word32.wrap(40000)))

  test(
    "a body offer is held to the announcement, offered once, and of 1 to the slot's forecast size bound"
  ) {
    val st = withAnnounced(a)
    val offered = st.blockOffer(point, size)(forecastLimit).fold(e => fail(e.toString), identity)
    assertEquals(
      offered.offers(point),
      PeerOffer(None, OfferedHalves.Body(size))
    )
    assertEquals(
      offered.blockOffer(point, size)(forecastLimit),
      Left(InvalidOffer.RepeatedOffer(point, OfferedPart.Body))
    )
    assertEquals(
      st.blockOffer(point, BytesSize.zero)(forecastLimit),
      Left(InvalidOffer.BlockOfferTooBig(point, Word32.wrap(0), Word32.wrap(40000)))
    )
    assert(st.blockOffer(point, BytesSize.wrap(40000))(forecastLimit).isRight)
    assertEquals(
      st.blockOffer(point, BytesSize.wrap(40001))(forecastLimit),
      Left(InvalidOffer.BlockOfferTooBig(point, Word32.wrap(40001), Word32.wrap(40000)))
    )
    // the size need not be the announced one
    assert(st.blockOffer(point, BytesSize.wrap(99))(forecastLimit).isRight)
    assertEquals(
      LeiosNotifyPeerState.empty.blockOffer(point, size)(forecastLimit),
      Left(InvalidOffer.BlockOfferWithoutAnnouncement(point, Word32.wrap(1234)))
    )
  }

  test("a body offer's guards run in the reference's order") {
    // Too old, repeated and unannounced offers are rejected before reading the ledger view.
    val pruned = withAnnounced(a).copy(pruneSlot = w64(101))
    assertEquals(
      pruned.blockOffer(point, BytesSize.zero)(fail("pruned offer forecast")),
      Left(InvalidOffer.OfferTooOld(point, w64(101)))
    )
    val offered =
      withAnnounced(a).blockOffer(point, size)(forecastLimit).fold(e => fail(e.toString), identity)
    assertEquals(
      offered.blockOffer(point, BytesSize.zero)(fail("repeated offer forecast")),
      Left(InvalidOffer.RepeatedOffer(point, OfferedPart.Body))
    )
    assertEquals(
      LeiosNotifyPeerState.empty.blockOffer(point, BytesSize.zero)(
        fail("unannounced offer forecast")
      ),
      Left(InvalidOffer.BlockOfferWithoutAnnouncement(point, Word32.wrap(0)))
    )
  }

  test(
    "the offered slot's immutable forecast distinguishes horizon, no Leios and its own size limit"
  ) {
    val st = withAnnounced(a)
    assertEquals(
      st.blockOffer(point, BytesSize.zero)(Right(None)),
      Left(InvalidOffer.BlockOfferOutsideHorizon(point))
    )
    assertEquals(
      st.blockOffer(point, size)(Right(Some(Word32.wrap(0)))),
      Left(InvalidOffer.BlockOfferTooBig(point, Word32.wrap(size.toLong), Word32.wrap(0)))
    )
    val raised = Word32.wrap(650000)
    assert(st.blockOffer(point, BytesSize.wrap(raised.toLong))(Right(Some(raised))).isRight)
  }

  test("a closure offer is held to the announcement and offered once, the body's aside") {
    val st = withAnnounced(a)
    val closure = st.closureOffer(point).fold(e => fail(e.toString), identity)
    assert(closure.offers(point).offered.offersClosure)
    assertEquals(
      closure.closureOffer(point),
      Left(InvalidOffer.RepeatedOffer(point, OfferedPart.Closure))
    )
    // either may come first
    assert(closure.blockOffer(point, size)(forecastLimit).isRight)
    assertEquals(
      LeiosNotifyPeerState.empty.closureOffer(point),
      Left(InvalidOffer.ClosureOfferWithoutAnnouncement(point))
    )
    assertEquals(
      st.copy(pruneSlot = w64(101)).closureOffer(point),
      Left(InvalidOffer.OfferTooOld(point, w64(101)))
    )
  }

  test("the state is pruned to an immutable tip above its slot, the tip's own slot kept") {
    val st = withAnnounced(a, announcing(101, ebHash = 2, hash = 2))
      .blockOffer(point, size)(forecastLimit)
      .fold(e => fail(e.toString), identity)
    assertEquals(st.prunedToImmTip(None), st)
    val atTip = st.prunedToImmTip(Some(w64(100)))
    assertEquals(atTip.pruneSlot, w64(100))
    assert(atTip.announcedIt(point))
    val past = st.prunedToImmTip(Some(w64(101)))
    assertEquals(past.pruneSlot, w64(101))
    assert(!past.announcedIt(point))
    assertEquals(past.offers.get(point), None)
    // a tip not above the slot pruned to changes nothing
    assertEquals(past.prunedToImmTip(Some(w64(50))), past)
  }

  // --- onAnnouncement ---

  private def on(
      verdict: AnnouncementVerdict[Int],
      st: LeiosAnnouncements[AnnouncingHeader],
      anc: AnnouncingHeader
  ): (Either[AnnouncementError, AnnouncementOutcome], Vector[Int]) =
    // what `process` ran, written as it runs
    type Ran[A] = Writer[Vector[Int], A]
    val (processed, result) = LeiosNotifyPeerState
      .onAnnouncement[Ran, Int](
        _ => Writer.value(verdict),
        (_, v) => Writer.tell(Vector(v)),
        st,
        anc
      )
      .value
      .run
    (result, processed)

  test("a repeat or a third announcement is refused before it is validated") {
    val one = withAnnounced(a).announcements
    val (repeat, _) = on(AnnouncementVerdict.Process(1), one, a)
    assertEquals(repeat, Left(AnnouncementError.Repeat))
    val two = withAnnounced(a, announcing(100, ebHash = 3, hash = 3)).announcements
    val (third, processed) = on(AnnouncementVerdict.Process(1), two, announcing(100, 4, hash = 4))
    assertEquals(third, Left(AnnouncementError.Third))
    assertEquals(processed, Vector.empty)
  }

  test("a verdict that rejects refuses; one that ignores counts; one that processes runs it") {
    val empty = LeiosAnnouncements.empty[AnnouncingHeader]
    assertEquals(on(AnnouncementVerdict.TooOld, empty, a)._1, Left(AnnouncementError.TooOld))
    assertEquals(
      on(AnnouncementVerdict.Invalid(AnnouncementInvalidity.OutsideHorizon), empty, a)._1,
      Left(AnnouncementError.Invalid(AnnouncementInvalidity.OutsideHorizon))
    )
    val (ignored, none) = on(AnnouncementVerdict.Ignore, empty, a)
    assertEquals(none, Vector.empty)
    assert(recorded(ignored).exists(_.live.contains(a.fields.election)))
    val (processed, ran) = on(AnnouncementVerdict.Process(5), empty, a)
    assertEquals(ran, Vector(5))
    assert(recorded(processed).exists(_.live.contains(a.fields.election)))
  }

  private def recorded(
      outcome: Either[AnnouncementError, AnnouncementOutcome]
  ): Option[LeiosAnnouncements[AnnouncingHeader]] = outcome.toOption.collect {
    case AnnouncementOutcome.Recorded(announcements) => announcements
  }

  test("a verdict put off counts the announcement and runs nothing: the peer's offer is no fault") {
    val empty = LeiosAnnouncements.empty[AnnouncingHeader]
    val (deferred, ran) = on(AnnouncementVerdict.Defer, empty, a)
    assertEquals(ran, Vector.empty)
    val kept = deferred.toOption.collect { case AnnouncementOutcome.Deferred(counted) => counted }
    assert(kept.exists(_.live.contains(a.fields.election)), "the deferred announcement is counted")
    // the peer's body offer of the endorser block it announced is held to that announcement
    val st = LeiosNotifyPeerState.empty.copy(announcements = kept.getOrElse(empty))
    val bound: Either[Nothing, Option[Word32]] = Right(Some(Word32.wrap(40000L)))
    assert(st.blockOffer(point, size)(bound).isRight)
    // and an offer of one it never announced is refused all the same
    val other = EbPoint(point.slot, eb(9))
    assertEquals(
      st.blockOffer(other, size)(bound),
      Left(InvalidOffer.BlockOfferWithoutAnnouncement(other, Word32.wrap(1234L)))
    )
    // where the peer had announced it before, the repeat is refused before any verdict
    val one = withAnnounced(a).announcements
    assertEquals(on(AnnouncementVerdict.Defer, one, a)._1, Left(AnnouncementError.Repeat))
  }

  private def again(
      verdict: AnnouncementVerdict[Int],
      st: LeiosNotifyPeerState
  ): (Either[(AnnouncingHeader, AnnouncementError), LeiosNotifyPeerState], Vector[Int]) =
    type Ran[A] = Writer[Vector[Int], A]
    val (processed, result) = LeiosNotifyPeerState
      .rejudged[Ran, Int](_ => Writer.value(verdict), (_, v) => Writer.tell(Vector(v)), st)
      .value
      .run
    (result, processed)

  test("a deferred announcement judged again: kept, run once processed, or dropped") {
    val st = withAnnounced(a).deferring(a)
    assertEquals(st.deferred.keySet, Set(a.headerHash))
    assertEquals(again(AnnouncementVerdict.Defer, st), (Right(st), Vector.empty))
    val settled = st.copy(deferred = Map.empty)
    assertEquals(again(AnnouncementVerdict.Process(3), st), (Right(settled), Vector(3)))
    assertEquals(again(AnnouncementVerdict.Ignore, st), (Right(settled), Vector.empty))
    // too old by now is no fault of the peer's: it arrived in time
    assertEquals(again(AnnouncementVerdict.TooOld, st), (Right(settled), Vector.empty))
    assertEquals(
      again(AnnouncementVerdict.Invalid(AnnouncementInvalidity.OutsideHorizon), st)._1,
      Left((a, AnnouncementError.Invalid(AnnouncementInvalidity.OutsideHorizon)))
    )
    // it stays counted whatever the verdict
    assert(again(AnnouncementVerdict.Process(3), st)._1.exists(_.announcedIt(point)))
  }

  test("a peer's deferred announcements are bounded, and pruned with the immutable tip") {
    val bound = LeiosNotifyPeerState.maxDeferred
    val many = (1 to bound + 4).map(i => announcing(100 + i, ebHash = i, hash = 40 + i))
    val st = many.foldLeft(LeiosNotifyPeerState.empty)(_.deferring(_))
    assertEquals(st.deferred.size, bound)
    assertEquals(st.deferred.keySet, many.take(bound).map(_.headerHash).toSet)
    assertEquals(st.prunedToImmTip(Some(w64(110))).deferred.size, bound - 9)
  }
