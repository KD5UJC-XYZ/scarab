// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios

import cats.data.{NonEmptyMap, NonEmptySet}
import munit.FunSuite
import scala.collection.immutable.{SortedMap, SortedSet}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint, LeiosTxHash}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** The settlement of transactions by what the store confirmed: the four cases of
  * `Test/Consensus/Leios/LeiosFetch/Decision.hs:50-57,168-246` of ouroboros-consensus ee9649b0,
  * under their names there, and what retires a point the store has nothing at.
  */
class LeiosReceiptSettlementSuite extends FunSuite:
  private type Pid = Int

  private val (peerA, peerB) = (1, 2)
  private def slot(n: Long): Word64 = Word64.fromUnsigned(n)
  private val point = EbPoint(slot(5), EbHash.fromBytes(Bytes(Vector.fill(32)('r'.toByte))))
  private val empty = LeiosOutstanding.empty[Pid](StdGen.mk(0), slot(0))

  /** `settlementBase`: two transactions, in jobs of at most `most`. */
  private def base(most: Int): LeiosJobPool =
    LeiosJobPool.of(
      BytesSize.wrap(1000000),
      most,
      SortedMap.from(Vector(0, 1).map { off =>
        off -> (LeiosTxHash.fromBytes(Bytes(Vector.fill(32)(off.toByte))), BytesSize.wrap(100))
      })
    )

  /** `settlementFixture`: the same request in flight from each peer, for both transactions. */
  private def fixture(
      most: Int,
      peers: Vector[Pid]
  ): (LeiosFetchRequest.BlockTxs, LeiosOutstanding[Pid]) =
    val initial = base(most)
    val jobs = SortedMap.from(
      Vector(0, 1).flatMap(id => initial.lookup(LeiosJobId(id)).map(id -> _))
    )
    val ids = jobs.keySet.to(SortedSet)
    val request = new LeiosFetchRequest.BlockTxs(
      point,
      NonEmptyMap.fromMap(jobs).getOrElse(fail("no job"))
    )
    val picked = peers.foldLeft(initial)((pool, _) =>
      ids.foldLeft(pool)((p, id) =>
        p.pickLeastRequestedExcept(StdGen.mk(0), ids - id)
          .fold(fail("no job to pick"))((_, _, next, _) => next)
      )
    )
    val held = NonEmptySet.fromSet(ids).getOrElse(fail("no job"))
    val points = SortedMap(point -> held)(using LeiosOrders.ebPointOrdering)
    (
      request,
      empty
        .recordReferencedPoint(point, None)
        .acquireEbBody(point, picked)
        .copy(requestedJobsPerPeer = SortedMap.from(peers.map(_ -> points)))
    )

  private def settle(
      peer: Pid,
      request: LeiosFetchRequest.BlockTxs,
      o: LeiosOutstanding[Pid],
      confirmed: Int*
  ): LeiosOutstanding[Pid] =
    LeiosReceiptSettlement.settleTxRequest(peer, request, SortedSet(confirmed*), o)

  private def pool(o: LeiosOutstanding[Pid]): LeiosJobPool =
    o.ebState.get(point).map(_.fetch) match
      case Some(EbFetchState.BodyAcquired(jobs)) => jobs
      case other                                 => fail(s"settlement lost its body: $other")

  test("confirmed jobs complete; missing jobs release only their own picks") {
    val (request, initial) = fixture(1, Vector(peerA))
    val settled = settle(peerA, request, initial, 0)
    assertEquals(pool(settled).lookup(LeiosJobId(0)), None)
    assertEquals(pool(settled), base(1).complete(LeiosJobId(0)))
    assert(settled.requestedJobsPerPeer.isEmpty)
    // settled again, it gives back no pick of another request
    assertEquals(pool(settle(peerA, request, settled)), pool(settled))
  }

  test("partial indivisible job remains requestable in full") {
    val (request, initial) = fixture(2, Vector(peerA))
    val settled = settle(peerA, request, initial, 0)
    assertEquals(pool(settled), base(2))
    assert(settled.requestedJobsPerPeer.isEmpty)
  }

  test("late missing receipt cannot release another peer's pick") {
    val (request, initial) = fixture(1, Vector(peerA, peerB))
    val removed = LeiosFetchLogic.removePeer(peerA, initial)
    val settled = settle(peerA, request, removed)
    assertEquals(pool(settled), pool(removed))
    assertEquals(pool(settled), pool(fixture(1, Vector(peerB))._2))
    assertEquals(settled.requestedJobsPerPeer, removed.requestedJobsPerPeer)
  }

  test("late confirmation completes globally without restoring departed owner") {
    val (request, initial) = fixture(1, Vector(peerA, peerB))
    val settled = settle(peerA, request, LeiosFetchLogic.removePeer(peerA, initial), 0, 1)
    assert(pool(settled).isEmpty)
    assertEquals(settled.requestedJobsPerPeer.keySet.toSet, Set(peerB))
  }

  test("a retired point has nothing to fetch, and one not tracked stays so") {
    val (_, held) = fixture(1, Vector(peerA))
    val waiting = empty.recordReferencedPoint(point, None)
    Vector(held, waiting).foreach(o =>
      assert(pool(LeiosReceiptSettlement.retireUnavailable(point, o)).isEmpty)
    )
    // a closure is abandoned only where the body is held
    assertEquals(LeiosReceiptSettlement.abandonClosure(point, waiting), waiting)
    assertEquals(LeiosReceiptSettlement.retireUnavailable(point, empty), empty)
    // the node's own forge has its point tracked, unless it is pruned
    assert(pool(LeiosReceiptSettlement.retireForged(point, empty)).isEmpty)
    val pruned = empty.prunedToImmTip(slot(6))
    assertEquals(LeiosReceiptSettlement.retireForged(point, pruned), pruned)
  }
