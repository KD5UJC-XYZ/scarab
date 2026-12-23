// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios

import cats.data.NonEmptyMap
import munit.FunSuite
import scala.collection.immutable.{SortedMap, SortedSet}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.fetch.{LeiosTxsReplyFault, ReplyChecks}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.protocol.LeiosTxHash

/** The jobs an endorser block's missing transactions are asked for in ([[LeiosJobPool]]): how the
  * misses are cut into jobs, which job is drawn next, what a job commits to, and the checks of an
  * answer against its jobs ([[fetch.ReplyChecks]]).
  */
class LeiosJobsSuite extends FunSuite:
  private def size(n: Long): BytesSize = BytesSize.wrap(n)

  // the transactions of the reference's invariant fixtures
  private def txBytesOf(i: Int): Bytes = Bytes((i + 1).toByte +: Vector.fill[Byte](31)(0))
  private def txHashOf(i: Int): LeiosTxHash =
    LeiosTxHash.fromBytes(Blake2b.hash256.hash(txBytesOf(i)))
  private def txSizeOf(i: Int): BytesSize = size(txBytesOf(i).size.toLong)
  private def misses(ids: Seq[Int]): SortedMap[Int, (LeiosTxHash, BytesSize)] =
    SortedMap.from(ids.zipWithIndex.map((i, off) => off -> (txHashOf(i), txSizeOf(i))))

  test("job assignment draws within the least-requested bucket, at random, respecting exclusions") {
    // `maxJobTxCount` 1: each transaction is its own job, all at multiplicity 0
    val pool0 = LeiosJobPool.of(size(1000000), 1, misses(0 to 5))
    def pickId(pool: LeiosJobPool, excluded: SortedSet[Int], s: Long): Option[Int] =
      pool.pickLeastRequestedExcept(StdGen.mk(s), excluded).map(_._1.toInt)
    val drawn = (0L to 99L).flatMap(pickId(pool0, SortedSet.empty, _)).toSet
    assert(drawn.sizeIs > 1, "shuffles")
    assert(drawn.subsetOf((0 to 5).toSet))
    assertEquals((0L to 50L).flatMap(pickId(pool0, SortedSet(0, 1, 2, 3, 4), _)).toSet, Set(5))
    val pool1 = pool0
      .pickLeastRequestedExcept(StdGen.mk(0), SortedSet(1, 2, 3, 4, 5))
      .fold(fail("the sole job was not picked"))(_._3)
    val drawn1 = (0L to 50L).flatMap(pickId(pool1, SortedSet.empty, _)).toSet
    assert(!drawn1.contains(0), "the least-requested bucket wins")
    assert(drawn1.sizeIs > 1)
    // every job excluded: nothing, and no draw
    assertEquals(pool0.pickLeastRequestedExcept(StdGen.mk(0), SortedSet.from(0 to 5)), None)
  }

  test("the jobs drawn are the reference's: its StdGen's uniform index into the ascending bucket") {
    // The orders `Picks.hs` (scripts/oracle/leios-stdgen) printed on 2026-11-21 with the Leios
    // build's `random-1.3.1-126384cd` (GHC 9.10.3, the Leios reference image). The program is a
    // transcription of the draw loop of `pickLeastRequestedJobExcept` and `pickJobs`, not the
    // reference's functions: one bucket of ids, `uniformR (0, size - 1)` of the generator the last
    // draw returned picking the id at that index of the ascending list, and that id then excluded.
    val six = LeiosJobPool.of(size(1000000), 1, misses(0 to 5))
    def drawn(gen: StdGen, pool: LeiosJobPool, picks: Vector[Int]): (Vector[Int], LeiosJobPool) =
      pool
        .pickLeastRequestedExcept(gen, SortedSet.from(picks))
        .fold((picks, pool)) { case (id, _, rest, next) => drawn(next, rest, picks :+ id.toInt) }
    def order(seed: Long, n: Int): Vector[Int] =
      drawn(
        StdGen.mk(seed),
        LeiosJobPool.of(size(1000000), 1, misses(0 until n)),
        Vector.empty
      )._1
    assertEquals(order(0, 6), Vector(0, 1, 2, 5, 3, 4))
    assertEquals(order(4, 6), Vector(5, 3, 4, 1, 2, 0))
    assertEquals(order(7, 10), Vector(3, 0, 4, 5, 7, 8, 6, 9, 2, 1))
    assertEquals(
      drawn(StdGen.mk(0), six, Vector.empty)._2.jobs.values.map(_.multiplicity).toSet,
      Set(1)
    )
  }

  test("jobs partition the misses greedily by count and bytes") {
    // 32-byte transactions, at most 64 bytes or 3 transactions a job
    val byBytes = LeiosJobPool.of(size(64), 3, misses(0 to 4))
    assertEquals(
      byBytes.jobs.values.map(_.job.offsets.toSortedSet.toVector).toVector,
      Vector(Vector(0, 1), Vector(2, 3), Vector(4))
    )
    val byCount = LeiosJobPool.of(size(1000), 2, misses(0 to 4))
    assertEquals(
      byCount.jobs.values.map(_.job.bytes).toVector,
      Vector(size(64), size(64), size(32))
    )
    // the commitment covers the hashes and the sizes in offset order
    assertEquals(
      byCount.lookup(LeiosJobId(0)).map(_.commitment),
      Some(JobCommitment.of(Vector(txHashOf(0) -> size(32), txHashOf(1) -> size(32))))
    )
    // an oversized transaction forms a job of its own
    assertEquals(LeiosJobPool.of(size(10), 5, misses(0 to 1)).jobs.size, 2)
    assert(LeiosJobPool.of(size(10), 5, SortedMap.empty).isEmpty)
  }

  test("jobs partition the misses in ascending offset order, whatever the map's own order") {
    // three 30 KiB transactions and 64 KiB jobs: {0, 1} and {2}, as `IntMap.toAscList` walks them
    val big = SortedMap.from((0 to 2).map(off => off -> (txHashOf(off), size(30L * 1024L))))
    val descending = SortedMap.from(big)(using Ordering.Int.reverse)
    val ascendingPool = LeiosJobPool.of(size(64L * 1024L), 20000, big)
    val descendingPool = LeiosJobPool.of(size(64L * 1024L), 20000, descending)
    assertEquals(descendingPool, ascendingPool)
    assertEquals(
      descendingPool.jobs.values.map(_.job.offsets.toSortedSet.toVector).toVector,
      Vector(Vector(0, 1), Vector(2))
    )
    // a correct answer to the job is ingested
    val job = descendingPool.lookup(LeiosJobId(0)).fold(fail("no job"))(identity)
    val sized = SortedMap(0 -> txBytesOf(0), 1 -> txBytesOf(1))
    val small =
      LeiosJobPool.of(size(1000), 10, SortedMap.from(misses(0 to 1))(using Ordering.Int.reverse))
    val smallJob = small.lookup(LeiosJobId(0)).fold(fail("no job"))(identity)
    assertEquals(
      ReplyChecks.checkJobCommitment(sized, LeiosJobId(0), smallJob).map(_.map(_._1)),
      Right(Vector(0, 1))
    )
    assertEquals(
      job.commitment,
      JobCommitment.of(Vector(0, 1).map(i => txHashOf(i) -> size(30L * 1024L)))
    )
  }

  test("a job's commitment hashes each hash followed by its size in four big-endian bytes") {
    val bytes = txHashOf(0).bytes ++ Bytes(Vector[Byte](0, 0, 1, 2)) ++
      txHashOf(1).bytes ++ Bytes(Vector[Byte](-1, -2, -3, -4))
    val sizes = Vector(txHashOf(0) -> size(0x102), txHashOf(1) -> size(0xfffefdfcL))
    assertEquals(JobCommitment.of(sizes).bytes, Blake2b.hash256.hash(bytes))
  }

  test("an answer is checked for its count, and against each job's size and commitment") {
    val id = LeiosJobId(0)
    val pool = LeiosJobPool.of(size(1000), 10, misses(0 to 2))
    val job = pool.lookup(id).fold(fail("no job"))(identity)
    val asked = NonEmptyMap.one(0, job)
    val txs = Vector(0, 1, 2).map(txBytesOf)
    val good = SortedMap.from(txs.zipWithIndex.map(_.swap))
    assertEquals(ReplyChecks.aligned(asked, txs), Right(good))
    assertEquals(
      ReplyChecks.aligned(asked, txs.init),
      Left(LeiosTxsReplyFault.WrongCount(3, 2))
    )
    assertEquals(ReplyChecks.checkJobSize(good, id, job), Right(()))
    assertEquals(
      ReplyChecks.checkJobCommitment(good, id, job).map(_.map(_._1)),
      Right(Vector(0, 1, 2))
    )
    assertEquals(
      ReplyChecks
        .checkJobSize(good.updated(2, txBytesOf(2) ++ Bytes(Vector[Byte](0))), id, job),
      Left(LeiosTxsReplyFault.JobByteSizeMismatch(id))
    )
    // the right sizes, the wrong transaction
    assertEquals(
      ReplyChecks.checkJobCommitment(good.updated(2, txBytesOf(7)), id, job),
      Left(LeiosTxsReplyFault.JobCommitmentMismatch(id))
    )
    // the right transactions, at a size the body does not declare: the total agrees, not the sizes
    val declared = misses(0 to 1)
      .updated(0, (txHashOf(0), size(31)))
      .updated(1, (txHashOf(1), size(33)))
    val odd = LeiosJobPool.of(size(1000), 10, declared).lookup(id).fold(fail("no job"))(identity)
    assertEquals(ReplyChecks.checkJobSize(good, id, odd), Right(()))
    assertEquals(
      ReplyChecks.checkJobCommitment(good, id, odd),
      Left(LeiosTxsReplyFault.JobCommitmentMismatch(id))
    )
  }
