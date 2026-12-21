// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.IO
import cats.syntax.all.*
import com.comcast.ip4s.*
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.consensus.{ChainSelection, HeaderChain, Praos2, SelectView}
import xyz.kd5ujc.scarab.consensus.leios.{
  AnnouncementFields,
  BytesSize,
  CertRb,
  CertRbInfo,
  EbBounds,
  ElId,
  LeiosView
}
import xyz.kd5ujc.scarab.ledger.{Fixtures, Header}
import xyz.kd5ujc.scarab.ledger.state.LeiosCommittee
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.network.selection.FetchGsv
import xyz.kd5ujc.scarab.protocol.{ChainSync, EbHash, ReferenceBuild}
import xyz.kd5ujc.scarab.protocol.ChainSync.Point
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** What validating a header revealed of its block's certificate ([[CertRb]]) is kept with the
  * header from the session's history to the fetch request, as the reference keeps `hwtCertRbInfo`
  * in the candidate's `HeaderWithTime` and its fetch request (ouroboros-consensus ee9649b0
  * `HeaderValidation.hs` 611, `BlockFetch/ClientInterface.hs` 180-188): a block is matched with it
  * however the session's history moves between the decision and the block's arrival (#1688).
  */
class CertRbCarrySuite extends FailsOnUncaught:
  private val chain: Vector[Header] = Fixtures.chain(12)
  private val tip = ChainSync.Tip.Origin

  // a value of its own for each header, so that one header's is never taken for another's
  private def value(h: Header): CertRb =
    val n = h.blockNo.toLong
    if n % 3 == 0 then CertRb.Unrevealed
    else if n % 3 == 1 then CertRb.Revealed(None)
    else
      CertRb.Revealed(
        Some(
          CertRbInfo(
            Word64.fromUnsigned(n),
            AnnouncementFields(
              ElId(Word64.fromUnsigned(n), Bytes(Vector.fill(28)(1.toByte))),
              EbHash.fromBytes(Bytes(Vector.fill(32)(n.toByte))),
              BytesSize.wrap(n)
            ),
            LeiosView.Of(
              EbBounds.zero,
              Praos2.CommitteeSeats.Seated(LeiosCommittee.empty),
              Rational(1, 2)
            )
          )
        )
      )

  // the header gate's history of `headers`, each kept with its value
  private def history(headers: Vector[Header]): HeaderChain[Int] =
    headers.foldLeft(HeaderChain[Int](Point.Origin, Some(0), Vector.empty, Vector.empty, None))(
      (c, h) => c.extend(h, Some(h.blockNo.toInt), value(h)).fold(e => fail(e.message), identity)
    )

  private def carried(index: FetchCandidates.Announced): Map[Bytes, CertRb] =
    index.selected(index.candidate.headers.map(_.hash).toSet)._2
  private def expected(index: FetchCandidates.Announced): Map[Bytes, CertRb] =
    index.candidate.headers.map(h => h.hash -> value(h)).toMap

  test("the history reveals each header's value, and nothing for a point not one of its headers"):
    val held = history(chain.take(5))
    chain.take(5).foreach(h => assertEquals(held.certRbOf(h.hash), value(h), h.point))
    assertEquals(held.certRbOf(chain(5).hash), CertRb.Unrevealed)
    // after a rollback and a trim the history no longer holds the headers it dropped
    val back = held.rollback(chain(1).point).getOrElse(fail("no rollback"))
    assertEquals(back.certRbOf(chain(1).hash), value(chain(1)))
    assertEquals(back.certRbOf(chain(2).hash), CertRb.Unrevealed)
    val trimmed = held.trimmedTo(chain(2).point)
    assertEquals(trimmed.certRbOf(chain(2).hash), CertRb.Unrevealed, "the base is no header")
    assertEquals(trimmed.certRbOf(chain(3).hash), value(chain(3)))
    assertEquals(held.pruned(2).certRbOf(chain(4).hash), value(chain(4)))

  test("the candidate's index keeps each header's value as headers roll forward, back and drop"):
    // every retention, and a rollback and a trim at every point
    for
      retained <- 1 to 6
      back <- 0 until 8
    do
      val headers = chain.take(8)
      val forwarded = headers.foldLeft(
        FetchCandidates.Announced.of(ChainSelection.Candidate(Point.Origin, Vector.empty))
      )((index, h) => index.forward(h, value(h), retained).announced)
      assertEquals(carried(forwarded), expected(forwarded), s"retained $retained")
      assertEquals(forwarded.candidate.headers.size, retained.min(8))
      val rolled = forwarded.backward(headers(back).point).announced
      assertEquals(carried(rolled), expected(rolled), s"back to $back")
      val again =
        chain.drop(8).foldLeft(rolled)((index, h) => index.forward(h, value(h), retained).announced)
      assertEquals(carried(again), expected(again))
      again.candidate.headers.headOption.foreach { first =>
        val trimmed = again.trimmedTo(first.point, again.candidate.tip).announced
        assertEquals(carried(trimmed), expected(trimmed), s"trimmed at ${first.point}")
      }
    // a scan takes the values the history gives
    val scanned = FetchCandidates.Announced.of(
      ChainSelection.Candidate(Point.Origin, chain.take(5)),
      history(chain.take(5)).certRbOf
    )
    assertEquals(carried(scanned), expected(scanned))

  test("a header's value survives the session's rollback, from the batch to the fetch request"):
    // the candidate state after the batch, with the values the history held as it was accepted
    val held = history(chain.take(5))
    val batch = chain.take(5).map(SyncEvent.RollForward(_, tip))
    val (state, _) = CandidateState.initial.recorded(batch, 100, Map.empty, None, held.certRbOf)
    // the session's history then moves on: a late look-up would find nothing
    val moved = held.rollback(chain(0).point).getOrElse(fail("no rollback"))
    chain.slice(1, 5).foreach(h => assertEquals(moved.certRbOf(h.hash), CertRb.Unrevealed))
    val origin =
      ChainSelection.Local(Point.Origin, SelectView(-1, 0, None, 0, None), Vector.empty)
    for
      coordinator <- FetchCoordinator.create[IO](
        selection = Some(IO.pure(origin)),
        build = ReferenceBuild.Leios
      )
      token <- IO.unique
      allocation <- coordinator.session(0).use { session =>
        for
          _ <- session.announce(
            Some(chain(4)),
            FetchGsv.default,
            state.track.announced.getOrElse(fail("no index")),
            FetchCoordinator.Revision(token, state.revision)
          )
          _ <- coordinator.step
          taken <- session.acquire
        yield taken
      }
    yield
      val request = allocation.getOrElse(fail("nothing requested"))
      assertEquals(request.headers, chain.take(5))
      chain.take(5).foreach(h => assertEquals(request.certRbOf(h.hash), value(h), h.point))

  test("under a build without Leios certificates a request holds nothing of its headers"):
    // 11.1 and 11.2 fetch blocks that carry no certificate: the decision selects the headers and
    // builds nothing more, and each block is matched as claiming none
    val origin =
      ChainSelection.Local(Point.Origin, SelectView(-1, 0, None, 0, None), Vector.empty)
    val index = FetchCandidates.Announced.of(
      ChainSelection.Candidate(Point.Origin, chain.take(5)),
      history(chain.take(5)).certRbOf
    )
    List(ReferenceBuild.Release11_1, ReferenceBuild.Release11_2).traverse_ { build =>
      for
        coordinator <- FetchCoordinator.create[IO](
          selection = Some(IO.pure(origin)),
          build = build
        )
        token <- IO.unique
        allocation <- coordinator.session(0).use { session =>
          session.announce(
            Some(chain(4)),
            FetchGsv.default,
            index,
            FetchCoordinator.Revision(token, 1)
          ) *> coordinator.step *> session.acquire
        }
      yield
        val request = allocation.getOrElse(fail(s"${build.name}: nothing requested"))
        assertEquals(request.headers, chain.take(5), build.name)
        assertEquals(request.matching, FetchCoordinator.Matching.Uncertified, build.name)
        chain.take(5).foreach(h => assertEquals(request.certRbOf(h.hash), CertRb.Revealed(None)))
    }

  test("a request merged with one its client has not taken keeps the values of both"):
    // two decisions before the client takes its request: the second request's headers are
    // merged into the first's (`addNewFetchRequest`'s `FetchRequest` semigroup)
    val origin =
      ChainSelection.Local(Point.Origin, SelectView(-1, 0, None, 0, None), Vector.empty)
    def index(n: Int): FetchCandidates.Announced =
      FetchCandidates.Announced.of(
        ChainSelection.Candidate(Point.Origin, chain.take(n)),
        history(chain.take(n)).certRbOf
      )
    for
      coordinator <- FetchCoordinator.create[IO](
        selection = Some(IO.pure(origin)),
        build = ReferenceBuild.Leios
      )
      token <- IO.unique
      allocation <- coordinator.session(0).use { session =>
        for
          _ <- session.announce(
            Some(chain(2)),
            FetchGsv.default,
            index(3),
            FetchCoordinator.Revision(token, 1)
          )
          _ <- coordinator.step
          _ <- session.announce(
            Some(chain(5)),
            FetchGsv.default,
            index(6),
            FetchCoordinator.Revision(token, 2)
          )
          _ <- coordinator.step
          taken <- session.acquire
        yield taken
      }
    yield
      val request = allocation.getOrElse(fail("nothing requested"))
      assertEquals(request.headers, chain.take(6))
      assertEquals(request.requests, 1, "not merged")
      chain.take(6).foreach(h => assertEquals(request.certRbOf(h.hash), value(h), h.point))

  test("a standalone peer's own pool decides under the peer's build"):
    // `Peer.over` given no pool makes its own, whose requests hold what the block each delivers is
    // matched with (`allocation.certRbOf` in the session's request path): under the Leios build the
    // value its header's validation revealed, under 11.1 and 11.2 (and no build named) nothing
    def settings(build: Option[ReferenceBuild]) =
      Peer.Settings(
        SocketAddress[Host](ip"10.4.8.1", port"3001"),
        164,
        byronEpochSlots = 21600,
        referenceBuild = build
      )
    val index = FetchCandidates.Announced.of(
      ChainSelection.Candidate(Point.Origin, chain.take(5)),
      history(chain.take(5)).certRbOf
    )
    def requested(build: Option[ReferenceBuild]): IO[FetchCoordinator.Allocation] =
      for
        pool <- Peer.ownPool[IO](settings(build))
        token <- IO.unique
        allocation <- pool.fetchCoordinator.session(0).use { session =>
          session.announce(
            Some(chain(4)),
            FetchGsv.default,
            index,
            FetchCoordinator.Revision(token, 1)
          ) *> pool.fetchCoordinator.step *> session.acquire
        }
      yield allocation.getOrElse(fail(s"$build: nothing requested"))
    for
      leios <- requested(Some(ReferenceBuild.Leios))
      released <- List(Some(ReferenceBuild.Release11_1), Some(ReferenceBuild.Release11_2), None)
        .traverse(build => requested(build).map(build -> _))
    yield
      assertEquals(leios.headers, chain.take(5))
      chain.take(5).foreach(h => assertEquals(leios.certRbOf(h.hash), value(h), h.point))
      released.foreach((build, request) =>
        assertEquals(request.matching, FetchCoordinator.Matching.Uncertified, build.toString)
      )
