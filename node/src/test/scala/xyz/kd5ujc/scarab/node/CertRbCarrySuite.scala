// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.IO
import cats.syntax.all.*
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
    index.selected(index.candidate.headers.map(_.hash).toSet)._2 match
      case FetchCoordinator.Matching.Validated(held) => held
      case FetchCoordinator.Matching.Uncertified     => fail("the index keeps no values")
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
        FetchCandidates.Announced
          .of(ChainSelection.Candidate(Point.Origin, Vector.empty), ReferenceBuild.Leios)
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
      ReferenceBuild.Leios,
      history(chain.take(5)).certRbOf
    )
    assertEquals(carried(scanned), expected(scanned))

  test("a header's value survives the session's rollback, from the batch to the fetch request"):
    // the candidate state after the batch, with the values the history held as it was accepted
    val held = history(chain.take(5))
    val batch = chain.take(5).map(SyncEvent.RollForward(_, tip))
    val (state, _) = CandidateState
      .initial(ReferenceBuild.Leios)
      .recorded(batch, 100, Map.empty, None, held.certRbOf)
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
      chain
        .take(5)
        .foreach(h =>
          assertEquals(request.certRbOf(h.hash, ReferenceBuild.Leios), value(h), h.point)
        )

  test("under a build without Leios certificates a request holds nothing of its headers"):
    // 11.1 and 11.2 fetch blocks that carry no certificate: the decision selects the headers and
    // builds nothing more, and each block is matched as claiming none
    val origin =
      ChainSelection.Local(Point.Origin, SelectView(-1, 0, None, 0, None), Vector.empty)
    val index = FetchCandidates.Announced.of(
      ChainSelection.Candidate(Point.Origin, chain.take(5)),
      ReferenceBuild.Leios,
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
        // a header read under the build is matched as claiming none; one read under the Leios
        // build, of which the request holds nothing, as unrevealed
        chain.take(5).foreach { h =>
          assertEquals(request.certRbOf(h.hash, build), CertRb.Revealed(None), build.name)
          assertEquals(request.certRbOf(h.hash, ReferenceBuild.Leios), CertRb.Unrevealed)
        }
    }

  test("under 11.1 and 11.2 a session's candidate neither looks up nor keeps any header's value"):
    // the reference's candidate headers of those releases hold no such value (`HeaderWithTime`):
    // the candidate's index is built without one, through every step a batch takes, so the
    // look-up the session hands it is never called
    def unread(build: ReferenceBuild): Bytes => CertRb =
      hash => fail(s"${build.name}: the value of ${hash.hex} was looked up")
    val batch: Vector[SyncEvent] =
      chain.take(6).map(SyncEvent.RollForward(_, tip)) ++
        Vector(SyncEvent.RollBackward(chain(2).point, tip)) ++
        chain.slice(3, 9).map(SyncEvent.RollForward(_, tip)) ++
        // a point the candidate does not hold: it starts again there
        Vector(SyncEvent.RollBackward(chain(10).point, tip))
    List(ReferenceBuild.Release11_1, ReferenceBuild.Release11_2).foreach { build =>
      val (state, moved) =
        CandidateState.initial(build).recorded(batch.take(13), 4, Map.empty, None, unread(build))
      val index = state.track.announced.getOrElse(fail("no index"))
      assertEquals(index.candidate.headers, chain.slice(5, 9), build.name)
      assertEquals(moved.start, FetchCandidates.Derivation.Scanned)
      val hashes = index.candidate.headers.map(_.hash).toSet
      assertEquals(
        index.selected(hashes),
        (chain.slice(5, 9), FetchCoordinator.Matching.Uncertified),
        build.name
      )
      // carried on through a trim, a rollback to a point it does not hold, and a scan
      val trimmed = index.trimmedTo(chain(6).point, chain(8).point).announced
      assertEquals(trimmed.selected(hashes)._2, FetchCoordinator.Matching.Uncertified)
      val (reset, _) = state.recorded(batch.drop(13), 4, Map.empty, None, unread(build))
      val restarted = reset.track.announced.getOrElse(fail("no index"))
      assertEquals(restarted.candidate, ChainSelection.Candidate(chain(10).point, Vector.empty))
      val after = restarted.forward(chain(11), fail("read"), 4).announced
      assertEquals(after.selected(Set(chain(11).hash))._2, FetchCoordinator.Matching.Uncertified)
      // a candidate put in place from outside the batches is scanned under the session's build
      val grafted = state
        .replaced(ChainSelection.Candidate(Point.Origin, chain.take(5)), unread(build), tip)
        .track
        .announced
        .getOrElse(fail("no index"))
      assertEquals(
        grafted.selected(chain.take(5).map(_.hash).toSet)._2,
        FetchCoordinator.Matching.Uncertified
      )
    }

  test("under the Leios build a session's candidate keeps each header's value through every step"):
    // the same batch as the release builds' case, under the Leios build: each header kept with
    // the value the session's history gives, after the rollbacks and the restart as before them
    val batch: Vector[SyncEvent] =
      chain.take(6).map(SyncEvent.RollForward(_, tip)) ++
        Vector(SyncEvent.RollBackward(chain(2).point, tip)) ++
        chain.slice(3, 9).map(SyncEvent.RollForward(_, tip))
    val looked = history(chain.take(9)).certRbOf
    val (state, _) =
      CandidateState.initial(ReferenceBuild.Leios).recorded(batch, 4, Map.empty, None, looked)
    val index = state.track.announced.getOrElse(fail("no index"))
    assertEquals(index.candidate.headers, chain.slice(5, 9))
    assertEquals(carried(index), expected(index))
    val (reset, _) = state.recorded(
      Vector(SyncEvent.RollBackward(chain(10).point, tip)),
      4,
      Map.empty,
      None,
      looked
    )
    val restarted = reset.track.announced.getOrElse(fail("no index"))
    assertEquals(carried(restarted), Map.empty[Bytes, CertRb])
    val after = restarted.forward(chain(11), value(chain(11)), 4).announced
    assertEquals(carried(after), Map(chain(11).hash -> value(chain(11))))
    val grafted = state
      .replaced(ChainSelection.Candidate(Point.Origin, chain.take(5)), looked, tip)
      .track
      .announced
      .getOrElse(fail("no index"))
    assertEquals(carried(grafted), expected(grafted))

  test("a request merged with one its client has not taken keeps the values of both"):
    // two decisions before the client takes its request: the second request's headers are
    // merged into the first's (`addNewFetchRequest`'s `FetchRequest` semigroup)
    val origin =
      ChainSelection.Local(Point.Origin, SelectView(-1, 0, None, 0, None), Vector.empty)
    def index(n: Int): FetchCandidates.Announced =
      FetchCandidates.Announced.of(
        ChainSelection.Candidate(Point.Origin, chain.take(n)),
        ReferenceBuild.Leios,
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
      chain
        .take(6)
        .foreach(h =>
          assertEquals(request.certRbOf(h.hash, ReferenceBuild.Leios), value(h), h.point)
        )

  test(
    "a session's index is taken as its coordinator's build keeps it, whatever build it came under"
  ):
    // the decisions read the index the session announces under the coordinator's build: an index
    // that keeps no values, given to the Leios build's decisions, holds each header as unrevealed,
    // never as claiming no certificate; one that keeps them, given to 11.1's or 11.2's, holds
    // nothing, as their decisions hold nothing
    val origin =
      ChainSelection.Local(Point.Origin, SelectView(-1, 0, None, 0, None), Vector.empty)
    val candidate = ChainSelection.Candidate(Point.Origin, chain.take(5))
    def requested(
        decisions: ReferenceBuild,
        index: FetchCandidates.Announced
    ): IO[FetchCoordinator.Allocation] =
      for
        coordinator <- FetchCoordinator.create[IO](
          selection = Some(IO.pure(origin)),
          build = decisions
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
      yield allocation.getOrElse(fail(s"${decisions.name}: nothing requested"))
    val releases = List(ReferenceBuild.Release11_1, ReferenceBuild.Release11_2)
    for
      leios <- releases.traverse(build =>
        requested(
          ReferenceBuild.Leios,
          FetchCandidates.Announced.of(candidate, build, _ => fail("a value looked up"))
        )
      )
      released <- releases.traverse(build =>
        requested(
          build,
          FetchCandidates.Announced
            .of(candidate, ReferenceBuild.Leios, history(chain.take(5)).certRbOf)
        ).map(build -> _)
      )
    yield
      leios.foreach(request =>
        assertEquals(
          request.matching,
          FetchCoordinator.Matching.Validated(
            chain.take(5).map(h => h.hash -> CertRb.Unrevealed).toMap
          )
        )
      )
      released.foreach((build, request) =>
        assertEquals(request.matching, FetchCoordinator.Matching.Uncertified, build.name)
      )
