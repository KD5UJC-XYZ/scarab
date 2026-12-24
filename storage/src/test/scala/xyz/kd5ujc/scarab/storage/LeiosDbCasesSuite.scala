// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import cats.data.NonEmptyVector
import cats.effect.{IO, Resource}
import cats.mtl.Handle
import cats.syntax.all.*
import fs2.io.file.{Files, Path}
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import org.scalacheck.Gen
import org.scalacheck.rng.Seed
import scala.collection.immutable.{SortedMap, SortedSet}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint, TxLocation}

/** The reference's own LeiosDB test suite against [[RocksLeiosStore]]: every case of
  * ouroboros-consensus ee9649b0
  * `ouroboros-consensus/test/leios-storage-test/Test/Ouroboros/Storage/LeiosDB.hs`, under its name
  * there and in its order. Its in-memory implementation, which that suite holds to agree with
  * SQLite, is [[LeiosDbModel]], and the last case holds the store to agree with it.
  *
  * Three cases are about SQLite's files and have no counterpart here: that both schemas are applied
  * when the handle is made, that a file of zero bytes gets one, and that a truncation runs on the
  * immutable file. [[LeiosStoreSuite]] has the store's own cases of a first open, and the one of a
  * body kept in the bytes it was received in, beside its own of a body's bytes. The reference
  * counts rows in its files where a case here lists a partition's points.
  *
  * Of the receipts' cases, two drive SQLite's transactions from a second connection. A commit that
  * another connection's write lock holds back is adapted in [[LeiosStoreSuite]], where the write
  * itself is held once it has committed, before its receipt is read. A commit that a deferred
  * foreign key refuses has no counterpart: nothing makes a RocksDB batch fail on demand. The two
  * cases of the transaction cache, which the reference runs over each of its two caches, are in the
  * node's `LeiosCacheRetirementSuite`, over the one cache here. Where the reference pauses its
  * tracer inside a promotion or a truncation, a case here runs at the same place.
  */
class LeiosDbCasesSuite extends FailsOnUncaught:
  import LeiosDbCasesSuite.*
  import LeiosStoreSuite.{allowing, attempt, confirmed, eb, entry, ok, point, present, slot, word32}
  import RocksLeiosStore.Partition.{Immutable, Volatile}

  override def munitIOTimeout = scala.concurrent.duration.Duration(180, "s")

  private def store(dir: Path): Resource[IO, RocksLeiosStore[IO]] =
    LeiosStoreLocks
      .resource[IO]
      .flatMap(locks => allowing(RocksLeiosStore.resource[IO](dir, locks)))

  private val fresh: Resource[IO, RocksLeiosStore[IO]] =
    Files.forAsync[IO].tempDirectory.flatMap(dir => store(dir / "leios"))

  private def dbTest(name: String)(
      body: Handle[IO, LeiosStoreError] ?=> RocksLeiosStore[IO] => IO[Unit]
  ): Unit =
    test(name)(fresh.use(s => ok(body(s))))

  private def filesTest(name: String)(body: Resource[IO, RocksLeiosStore[IO]] => IO[Unit]): Unit =
    test(name)(Files.forAsync[IO].tempDirectory.use(dir => body(store(dir / "leios"))))

  /** `check` of each of `n` values of `gen`, whose seeds are fixed. */
  private def property[A](name: String, n: Int, gen: Gen[A])(
      check: Handle[IO, LeiosStoreError] ?=> (RocksLeiosStore[IO], A, String) => IO[Unit]
  ): Unit =
    dbTest(name)(s =>
      (1 to n).toVector.traverse_(i =>
        check(s, gen.pureApply(Gen.Parameters.default, Seed(i.toLong)), s"seed $i")
      )
    )

  // --- points ---

  property("bodies written at several points are each read back", 30, pointsGen) {
    (s, points, seed) =>
      for
        _ <- points.traverse_(s.writeEbBody(_, testEb(1), Vector.empty, SortedMap.empty))
        bodies <- points.traverse(s.lookupEbBody(_))
      yield assertEquals(bodies, points.map(_ => Some(testEb(1).encoded)), seed)
  }

  dbTest("a body write records its point")(s =>
    s.body(point(1, 1), testEb(2)) *>
      s.lookupEbBody(point(1, 1)).map(assertEquals(_, Some(testEb(2).encoded)))
  )

  dbTest("a body write reports the txs the point holds") { s =>
    val eb = testEb(3)
    for
      first <- s.body(point(1, 1), eb)
      _ <- s.writeTxs(point(1, 1), allTxs(eb).take(2))
      again <- s.body(point(1, 1), eb)
      elsewhere <- s.body(point(2, 1), eb)
    yield
      assertEquals(first, SortedSet.empty[Int])
      assertEquals(again, SortedSet(0, 1))
      assertEquals(elsewhere, SortedSet.empty[Int])
  }

  dbTest("a point holds only what is written at it") { s =>
    val eb = testEb(2)
    val other = point(2, 1)
    for
      _ <- s.whole(point(1, 1), eb)
      nothing <- s.read(other, eb)
      _ <- s.body(other, eb)
      bare <- s.lookupEbClosure(other)
      _ <- s.writeTxs(other, allTxs(eb))
      written <- s.closure(other)
    yield
      assertEquals(nothing, Read(None, None, SortedMap.empty))
      assertEquals(bare, None)
      assertEquals(written, Some(allTxs(eb).values.toVector))
  }

  // --- ebs ---

  property("insert then lookup", 30, pointAndEb(50)) { case (s, (at, eb), seed) =>
    s.body(at, eb) *> s.lookupEbBody(at).map(assertEquals(_, Some(eb.encoded), seed))
  }

  property("lookup missing returns empty", 30, pointGen)((s, at, seed) =>
    s.lookupEbBody(at).map(assertEquals(_, None, seed))
  )

  // --- transactions ---

  property("insert then retrieve", 30, pointEbAndSome(50)) { case (s, (at, eb, some), seed) =>
    val written = allTxs(eb).filter((o, _) => some(o))
    for
      _ <- s.body(at, eb)
      _ <- s.writeTxs(at, written)
      read <- s.batchRetrieveTxs(at, SortedSet.from(0 until eb.size))
    yield assertEquals(read, written, seed)
  }

  property("retrieve missing returns empty", 30, pointGen)((s, at, seed) =>
    s.batchRetrieveTxs(at, SortedSet(0, 1, 2))
      .map(assertEquals(_, SortedMap.empty[Int, Bytes], seed))
  )

  dbTest("out of bounds and wrong-sized writes are dropped") { s =>
    val eb = testEb(2)
    val txs = allTxs(eb)
    for
      _ <- s.body(point(1, 1), eb)
      // an offset the body does not declare, and wrong-sized bytes, which alone are reported
      dropped <- s.writeTxs(
        point(1, 1),
        SortedMap(2 -> txs(0), 0 -> Bytes(txs(0).value :+ 0.toByte), 1 -> txs(1).take(1))
      )
      none <- s.batchRetrieveTxs(point(1, 1), SortedSet(0, 1))
      _ <- s.writeTxs(point(1, 1), txs.take(1))
      one <- s.batchRetrieveTxs(point(1, 1), SortedSet(0))
      _ <- s.writeTxs(point(1, 1), txs.drop(1))
      closure <- s.closure(point(1, 1))
    yield
      assertEquals(dropped, confirmed()(0, 1))
      assertEquals(none, SortedMap.empty[Int, Bytes])
      assertEquals(one, txs.take(1))
      assertEquals(closure, Some(txs.values.toVector))
  }

  dbTest("reads a point older than the promoted slot from the immutable partition only") { s =>
    val eb = testEb(2)
    val promoted = point(5, 1)
    val again = point(10, 1)
    for
      _ <- s.whole(promoted, eb)
      _ <- s.promoteToImmutable(slot(6), Vector(promoted))
      _ <- s.garbageCollect
      // fetched again at slot 10, so far one of its transactions
      _ <- s.body(again, eb)
      _ <- s.writeTxs(again, allTxs(eb).take(1))
      (later, earlier) <- (s.read(again, eb), s.read(promoted, eb)).tupled
      complete <- s.scanCompleteEbClosuresNotOlderThanSlot(slot(0))
    yield
      assertEquals(later, Read(Some(eb.encoded), None, allTxs(eb).take(1)))
      assertEquals(
        earlier,
        Read(Some(eb.encoded), Some(allTxs(eb).values.toVector), allTxs(eb))
      )
      assertEquals(complete, Vector(promoted))
  }

  // --- local fills ---

  // two endorser blocks that both list the transaction at offset 1 of `testEb(2)`: that one, and
  // one that lists it at offset 0, then a transaction of its own
  private val (pointA, ebA) = (point(1, 1), testEb(2))
  private val ownTx = testTx(1, 107)
  private val (pointB, ebB) =
    (point(2, 2), eb(NonEmptyVector.of(entry(testTx(1, 101)), entry(ownTx))))

  private def fills(of: (Int, (EbPoint, Int))*): Vector[LocalFill] =
    of.toVector.map { case (o, (from, at)) => LocalFill(o, TxLocation(from, at)) }

  dbTest("a body fills a tx from another endorser block's bytes") { s =>
    for
      _ <- s.whole(pointA, ebA)
      // the second fill's source lists another transaction at its offset
      held <- s.body(pointB, ebB, fills(0 -> (pointA, 1), 1 -> (pointA, 0)))
      read <- s.batchRetrieveTxs(pointB, SortedSet(0, 1))
      _ <- s.writeTxs(pointB, SortedMap(1 -> ownTx))
      complete <- s.scanCompleteEbClosuresNotOlderThanSlot(slot(0))
    yield
      assertEquals(held, SortedSet(0))
      assertEquals(read, SortedMap(0 -> testTx(1, 101)))
      assertEquals(complete, Vector(pointA, pointB))
  }

  dbTest("a fill from a source without the bytes fills nothing")(s =>
    // the first source holds the body but not its transactions; the second is unknown
    s.body(pointA, ebA) *>
      s.body(pointB, ebB, fills(0 -> (pointA, 1), 1 -> (point(1, 9), 0)))
        .map(assertEquals(_, SortedSet.empty[Int]))
  )

  dbTest("a body whose fills complete its closure completes it") { s =>
    for
      _ <- s.whole(pointA, ebA)
      held <- s.body(
        pointB,
        eb(NonEmptyVector.of(entry(testTx(1, 101)))),
        fills(0 -> (pointA, 1))
      )
      complete <- s.scanCompleteEbClosuresNotOlderThanSlot(slot(0))
    yield
      assertEquals(held, SortedSet(0))
      assertEquals(complete, Vector(pointA, pointB))
  }

  dbTest("a body fills its txs from another point of the same endorser block") { s =>
    for
      _ <- s.whole(point(1, 1), ebA)
      held <- s.body(point(2, 1), ebA, fills(0 -> (point(1, 1), 0), 1 -> (point(1, 1), 1)))
      closure <- s.closure(point(2, 1))
    yield
      assertEquals(held, SortedSet(0, 1))
      assertEquals(closure, Some(allTxs(ebA).values.toVector))
  }

  dbTest("a body that misstates a tx's size fills nothing for it") { s =>
    val misstated = eb(NonEmptyVector.of(LeiosEb.hashTx(testTx(1, 101)) -> word32(102)))
    for
      _ <- s.whole(pointA, ebA)
      held <- s.body(pointB, misstated, fills(0 -> (pointA, 1)))
      read <- s.batchRetrieveTxs(pointB, SortedSet(0))
    yield
      assertEquals(held, SortedSet.empty[Int])
      assertEquals(read, SortedMap.empty[Int, Bytes])
  }

  dbTest("a body writes the txs given with it, at the sizes it lists") { s =>
    val txs = allTxs(ebA)
    for
      // the second transaction's bytes are one byte short
      held <- s.body(pointA, ebA, txs = SortedMap(0 -> txs(0), 1 -> txs(1).drop(1)))
      partial <- s.holdsClosure(pointA)
      _ <- s.writeTxs(pointA, txs.drop(1))
      complete <- s.holdsClosure(pointA)
    yield
      assertEquals(held, SortedSet(0))
      assertEquals((partial, complete), (false, true))
  }

  dbTest("a second write of a body reports all txs the point already holds") { s =>
    for
      _ <- s.whole(pointA, ebA)
      filled <- s.body(pointB, ebB, fills(0 -> (pointA, 1)))
      again <- s.body(pointB, ebB)
      _ <- s.writeTxs(pointB, SortedMap(1 -> ownTx))
      all <- s.body(pointB, ebB)
    yield assertEquals(
      Vector(filled, again, all),
      Vector(SortedSet(0), SortedSet(0), SortedSet(0, 1))
    )
  }

  // --- completion ---

  dbTest("a scan finds an EB once each of its txs is written") { s =>
    val txs = allTxs(testEb(3))
    for
      _ <- s.body(point(1, 1), testEb(3))
      _ <- s.body(point(2, 2), testEb(2))
      _ <- s.writeTxs(point(1, 1), txs.take(2))
      before <- s.scanCompleteEbClosuresNotOlderThanSlot(slot(0))
      _ <- s.writeTxs(point(1, 1), txs.drop(2))
      after <- s.scanCompleteEbClosuresNotOlderThanSlot(slot(0))
    yield assertEquals((before, after), (Vector.empty, Vector(point(1, 1))))
  }

  dbTest("a tx whose bytes are zeroes counts once written") { s =>
    val zero = Bytes(Vector(0.toByte))
    val at = point(1, 1)
    for
      _ <- s.body(at, eb(NonEmptyVector.of(entry(zero))))
      before <- (s.scanCompleteEbClosuresNotOlderThanSlot(slot(0)), s.closure(at)).tupled
      _ <- s.writeTxs(at, SortedMap(0 -> zero))
      after <- (s.scanCompleteEbClosuresNotOlderThanSlot(slot(0)), s.closure(at)).tupled
    yield
      assertEquals(before, (Vector.empty, None))
      assertEquals(after, (Vector(at), Some(Vector(zero))))
  }

  dbTest("a scan finds each point of an EB whose closure is complete") { s =>
    val txs = allTxs(testEb(2))
    for
      _ <- Vector(point(1, 1), point(2, 1)).traverse_(s.body(_, testEb(2)))
      _ <- s.writeTxs(point(1, 1), txs)
      one <- s.scanCompleteEbClosuresNotOlderThanSlot(slot(0))
      _ <- s.writeTxs(point(2, 1), txs)
      both <- s.scanCompleteEbClosuresNotOlderThanSlot(slot(0))
    yield assertEquals((one, both), (Vector(point(1, 1)), Vector(point(1, 1), point(2, 1))))
  }

  dbTest("a scan finds a point written after another completed, once complete itself") { s =>
    for
      _ <- s.whole(point(10, 1), testEb(2))
      _ <- s.body(point(30, 1), testEb(2))
      before <- s.scanCompleteEbClosuresNotOlderThanSlot(slot(20))
      _ <- s.writeTxs(point(30, 1), allTxs(testEb(2)))
      after <- s.scanCompleteEbClosuresNotOlderThanSlot(slot(20))
    yield assertEquals((before, after), (Vector.empty, Vector(point(30, 1))))
  }

  // --- garbage collection ---

  dbTest("evicts an EB all of whose points are older, with its txs") { s =>
    for
      // the old one lists transactions 0, 1 and 2, and the other only 0 and 1
      _ <- s.whole(point(5, 1), testEb(3))
      _ <- s.whole(point(10, 2), testEb(2))
      _ <- s.collectBefore(6)
      old <- s.read(point(5, 1), testEb(3))
      complete <- s.scanCompleteEbClosuresNotOlderThanSlot(slot(0))
      _ <- s.body(point(20, 3), testEb(3))
      fresh <- s.holdsClosure(point(20, 3))
    yield
      assertEquals(old, Read(None, None, SortedMap.empty))
      assertEquals(complete, Vector(point(10, 2)))
      assertEquals(fresh, false)
  }

  dbTest("keeps an EB with a point at the slot")(s =>
    Vector(point(5, 1), point(6, 1)).traverse_(s.whole(_, testEb(2))) *> s.collectBefore(6) *>
      s.holdsClosure(point(6, 1)).map(assert(_))
  )

  dbTest("drops its older points and still finds it complete")(s =>
    Vector(point(5, 1), point(10, 1)).traverse_(s.whole(_, testEb(2))) *> s.collectBefore(6) *>
      s.scanCompleteEbClosuresNotOlderThanSlot(slot(0))
        .map(assertEquals(_, Vector(point(10, 1))))
  )

  dbTest("collects more points than one job deletes") { s =>
    val n = 2L * RocksLeiosStore.GcBatch + 1
    for
      _ <- (1L to n).toVector.traverse_(i => s.body(point(i, 1), testEb(2)))
      _ <- s.collectBefore(n)
      left <- s.points(Volatile)
    yield assertEquals(left, Vector(point(n, 1)))
  }

  dbTest("keeps only the newest point of an EB announced again in each round") { s =>
    for
      _ <- s.whole(point(10, 1), testEb(2))
      _ <- (2L to 10L).toVector.traverse_(n =>
        s.body(point(10 * n, 1), testEb(2)) *> s.collectBefore(10 * n)
      )
      left <- s.points(Volatile)
      body <- s.lookupEbBody(point(100, 1))
    yield
      assertEquals(left, Vector(point(100, 1)))
      assertEquals(body, Some(testEb(2).encoded))
  }

  dbTest("drops the writes of a point older than the promoted slot") { s =>
    for
      _ <- s.whole(point(10, 1), testEb(2))
      _ <- s.collectBefore(6) *> s.collectBefore(3)
      held <- Vector(point(5, 2) -> 2, point(5, 3) -> 3, point(4, 1) -> 2).traverse((at, n) =>
        s.body(at, testEb(n), txs = allTxs(testEb(n)))
      )
      left <- s.points(Volatile)
      complete <- s.scanCompleteEbClosuresNotOlderThanSlot(slot(0))
    yield
      assertEquals(held, Vector.fill(3)(SortedSet.empty[Int]))
      assertEquals((left, complete), (Vector(point(10, 1)), Vector(point(10, 1))))
  }

  // --- reads ---

  dbTest("a read a promotion overtook reads the immutable partition") { s =>
    val at = point(5, 1)
    for
      _ <- s.whole(at, testEb(2))
      // a read that looked at the promoted slot before any promotion, and one taken before the
      // promotion finished
      (early, unpassed) <- s.viewingFrom(slot(0))(v =>
        s.promoteToImmutable(slot(5), Vector.empty) *> s.lookupEbBodyIn(v, point(5, 9)) product
          s.lookupEbBodyIn(v, at)
      )
      _ <- s.promoteToImmutable(slot(6), Vector(at))
      _ <- s.garbageCollect
      overtaken <- s.viewingFrom(slot(0))(v =>
        (s.lookupEbBodyIn(v, at), s.lookupEbClosureIn(v, at).map(_.isDefined)).tupled
      )
    yield
      assertEquals((early, unpassed), (None, Some(testEb(2).encoded)))
      assertEquals(overtaken, (Some(testEb(2).encoded), true))
  }

  // --- promotion ---

  dbTest("keeps the closure of a promoted EB its garbage collection evicts")(s =>
    s.whole(point(5, 1), testEb(2)) *> s.promoteToImmutable(slot(6), Vector(point(5, 1))) *>
      s.garbageCollect *> s.holdsClosure(point(5, 1)).map(assert(_))
  )

  dbTest("fails for an EB whose closure is incomplete, copying nothing") { s =>
    val (complete, incomplete) = (point(4, 2), point(5, 1))
    for
      _ <- s.whole(complete, testEb(3))
      _ <- s.body(incomplete, testEb(2), txs = allTxs(testEb(2)).take(1))
      failed <- attempt(s.promoteToImmutable(slot(6), Vector(complete, incomplete)))
      _ <- s.collectBefore(6)
      held <- s.holdsClosure(complete)
    yield
      assertEquals(
        failed,
        Left(LeiosStoreError.IncompleteClosures(NonEmptyVector.one(incomplete)))
      )
      assertEquals(held, false)
  }

  dbTest("fails for an EB none of whose txs is written") { s =>
    for
      _ <- s.body(point(5, 1), testEb(2))
      failed <- attempt(s.promoteToImmutable(slot(6), Vector(point(5, 1))))
      immutable <- s.points(Immutable)
      // the failure kept the old slot and left no lock held: the same one is completed and promoted
      _ <- s.writeTxs(point(5, 1), allTxs(testEb(2)))
      _ <- s.promoteToImmutable(slot(6), Vector(point(5, 1)))
      retried <- s.isImmutable(point(5, 1))
    yield
      assert(retried)
      assertEquals(
        failed,
        Left(LeiosStoreError.IncompleteClosures(NonEmptyVector.one(point(5, 1))))
      )
      assertEquals(immutable, Vector.empty)
  }

  dbTest("promotes an EB promoted at another point") { s =>
    val (earlier, later) = (point(10, 1), point(20, 1))
    for
      _ <- Vector(earlier, later).traverse_(s.whole(_, testEb(2)))
      _ <- s.promoteToImmutable(slot(11), Vector(earlier))
      _ <- s.promoteToImmutable(slot(21), Vector(later))
      _ <- s.garbageCollect
      held <- Vector(earlier, later).traverse(s.holdsClosure(_))
    yield assertEquals(held, Vector(true, true))
  }

  dbTest(
    "a truncation drops the promoted EBs at or after its slot, which can be written again"
  ) { s =>
    val (kept, dropped) = (point(4, 1), point(5, 2))
    val whole = Some(allTxs(testEb(2)).values.toVector)
    for
      _ <- Vector(kept, dropped).traverse_(s.whole(_, testEb(2)))
      _ <- s.promoteToImmutable(slot(6), Vector(kept, dropped))
      _ <- s.garbageCollect
      _ <- s.truncateImmutable(slot(5))
      immutable <- s.points(Immutable)
      closures <- Vector(kept, dropped).traverse(s.closure(_))
      _ <- s.whole(dropped, testEb(2))
      again <- s.closure(dropped)
    yield
      assertEquals(immutable, Vector(kept))
      assertEquals(closures, Vector(whole, None))
      assertEquals(again, whole)
  }

  filesTest("promotes an EB again after a crash lost the volatile txs that completed it") { db =>
    val at = point(5, 1)
    for
      _ <- db.use(s => ok(s.whole(at, testEb(2)) *> s.promoteToImmutable(slot(6), Vector(at))))
      // what the crash leaves of the volatile partition: the body, but no transactions
      _ <- db.use(s =>
        ok(
          s.truncateImmutable(slot(6)) *> s.garbageCollect *>
            s.importEb(Volatile, at, testEb(2), SortedMap.empty)
        )
      )
      (left, closure) <- db.use(s =>
        ok(
          s.stored(Volatile, at) <* s.promoteToImmutable(slot(6), Vector(at)) product s.closure(at)
        )
      )
    yield
      assertEquals(left, Some(testEb(2).encoded -> SortedMap.empty[Int, Bytes]))
      assertEquals(closure, Some(allTxs(testEb(2)).values.toVector))
  }

  dbTest("promotes an EB at the certified point, not at another point of it")(s =>
    Vector(point(10, 1), point(20, 1)).traverse_(s.whole(_, testEb(2))) *>
      s.promoteToImmutable(slot(11), Vector(point(10, 1))) *>
      s.points(Immutable).map(assertEquals(_, Vector(point(10, 1))))
  )

  filesTest(
    "a truncated and reopened database keeps reading a promoted EB from the immutable partition"
  ) { db =>
    val (kept, dropped) = (point(90, 1), point(100, 2))
    val whole = Some(allTxs(testEb(2)).values.toVector)
    for
      _ <- db.use(s =>
        ok(
          Vector(kept, dropped).traverse_(s.whole(_, testEb(2))) *>
            s.promoteToImmutable(slot(110), Vector(kept, dropped)) *> s.garbageCollect *>
            s.truncateImmutable(slot(100))
        )
      )
      (closure, complete, again) <- db.use(s =>
        ok(
          (
            s.closure(kept),
            s.scanCompleteEbClosuresNotOlderThanSlot(slot(0)),
            s.whole(dropped, testEb(2)) *> s.closure(dropped)
          ).tupled
        )
      )
    yield
      assertEquals(closure, whole)
      assertEquals(complete, Vector(kept))
      assertEquals(again, whole)
  }

  // --- deleteEbsFrom, and file initialisation ---

  dbTest("drops the EBs announced after the slot, with their bodies") { s =>
    val (kept, again, dropped) = (point(5, 1), point(15, 1), point(15, 2))
    for
      // the reference truncates its volatile file here, as the store truncates the immutable part
      _ <- Vector(kept, again, dropped).traverse_(
        s.importEb(Immutable, _, testEb(2), allTxs(testEb(2)))
      )
      _ <- s.truncateImmutable(slot(11))
      left <- s.points(Immutable)
      gone <- Vector(again, dropped).traverse(s.stored(Immutable, _))
      read <- s.read(kept, testEb(2))
    yield
      assertEquals(left, Vector(kept))
      assertEquals(gone, Vector(None, None))
      assertEquals(
        read,
        Read(
          Some(testEb(2).encoded),
          Some(allTxs(testEb(2)).values.toVector),
          allTxs(testEb(2))
        )
      )
  }

  filesTest("reopening keeps the data")(db =>
    db.use(s => ok(s.body(point(5, 1), testEb(2)))) *>
      db.use(s => ok(s.lookupEbBody(point(5, 1)))).map(assertEquals(_, Some(testEb(2).encoded)))
  )

  // --- lookupEbClosure ---

  property("complete EB returns its txs", 30, pointAndEb(20)) { case (s, (at, eb), seed) =>
    s.whole(at, eb) *> s.closure(at).map(assertEquals(_, Some(allTxs(eb).values.toVector), seed))
  }

  property("an EB with txs missing returns Nothing", 30, pointEbAndSome(20)) {
    case (s, (at, eb, some), seed) =>
      val all = allTxs(eb)
      for
        _ <- s.body(at, eb)
        _ <- s.writeTxs(at, all.filter((o, _) => some(o)))
        closure <- s.closure(at)
      yield assertEquals(closure, Option.when(some.size == eb.size)(all.values.toVector), seed)
  }

  property("no body returns Nothing", 30, pointGen)((s, at, seed) =>
    s.closure(at).map(assertEquals(_, None, seed))
  )

  // --- confirmed receipts ---

  dbTest("present empty body, absent retired target and complete immutable target differ") { s =>
    val eb = testEb(2)
    val (live, complete) = (point(950, 1), point(940, 2))
    def write(at: EbPoint, txs: SortedMap[Int, Bytes] = SortedMap.empty) =
      s.writeEbBody(at, eb, Vector.empty, txs)
    for
      bare <- write(live)
      whole <- write(complete, allTxs(eb))
      _ <- s.promoteToImmutable(slot(1000), Vector(complete))
      retired <- write(live)
      promoted <- write(complete)
      _ <- s.garbageCollect
      bodies <- (s.lookupEbBody(live), s.lookupEbBody(complete)).tupled
    yield
      assertEquals(bare, present())
      assertEquals(whole, present(0, 1))
      assertEquals(retired, BodyWriteReceipt.BodyUnavailable)
      assertEquals(promoted, present(0, 1))
      assertEquals(bodies, (None, Some(eb.encoded)))
  }

  dbTest("only held submitted txs confirm, with separate wrong-size diagnostics") { s =>
    val eb = testEb(2)
    val txs = allTxs(eb)
    val at = point(5, 1)
    def oversized(o: Int) = o -> (txs(o) ++ Bytes(Vector(0.toByte)))
    def write(of: (Int, Bytes)*) = s.writeTxs(at, SortedMap(of*))
    for
      absent <- write(0 -> txs(0))
      _ <- s.body(at, eb)
      some <- write(0 -> txs(0), oversized(1), -1 -> Bytes.empty, 2 -> Bytes.empty)
      all <- write(0 -> txs(0), 1 -> txs(1))
      // bytes of another size are not confirmed because a valid copy was written before
      replaced <- write(oversized(0))
      _ <- s.promoteToImmutable(slot(6), Vector(at)) *> s.garbageCollect
      promoted <- write(0 -> txs(0))
      _ <- s.truncateImmutable(slot(5)) *> s.promoteToImmutable(slot(6), Vector.empty)
      retired <- write(0 -> txs(0))
    yield
      assertEquals(absent, TxWriteReceipt.BodyUnavailable)
      assertEquals(some, confirmed(0)(1))
      assertEquals(all, confirmed(0, 1)())
      assertEquals(replaced, confirmed()(0))
      assertEquals(promoted, confirmed(0)())
      assertEquals(retired, TxWriteReceipt.BodyUnavailable)
  }

  dbTest("offset spans preserve exact receipts and bytes for variable-sized TXs") { s =>
    val eb = ofSizes(Vector(1, 17, 3, 64, 2, 97, 11, 5, 31))
    val txs = allTxs(eb)
    val offsets = txs.keySet.to(SortedSet)
    val prior = txs.filter((o, _) => Set(0, 4, 8)(o))
    def good(of: Int*) = SortedMap.from(of.map(o => o -> txs(o)))
    def oversized(o: Int) = o -> (txs(o) ++ Bytes(Vector(0.toByte)))
    def empty(of: Int*) = of.map(_ -> Bytes.empty)
    val cases = Vector(
      ("empty", good(), confirmed()()),
      ("all invalid", good() ++ empty(Int.MinValue, -1, 9, Int.MaxValue), confirmed()()),
      ("first", good(0), confirmed(0)()),
      ("last", good(8), confirmed(8)()),
      ("interior", good(3), confirmed(3)()),
      ("contiguous", good(2, 3, 4), confirmed(2, 3, 4)()),
      ("terminal boundary", good(7, 8), confirmed(7, 8)()),
      ("sparse with held gap", good(1, 7), confirmed(1, 7)()),
      ("mixed invalid", good(5) ++ empty(-1, 9), confirmed(5)()),
      ("wrong held size", good(2, 8) ++ empty(4), confirmed(2, 8)(4)),
      ("wrong last size", good(3) + oversized(8), confirmed(3)(8)),
      ("only wrong size", good() + oversized(4), confirmed()(4))
    ).zipWithIndex.map { case ((label, submitted, receipt), i) =>
      (point(5, 10 + i), label, submitted, receipt)
    }
    for
      _ <- cases.traverse_ { (at, label, submitted, receipt) =>
        for
          initial <- s.writeEbBody(at, eb, Vector.empty, prior)
          written <- s.writeTxs(at, submitted)
          read <- s.batchRetrieveTxs(at, offsets)
          complete <- s.writeTxs(at, txs)
        yield
          assertEquals(initial, present(0, 4, 8), label)
          assertEquals(written, receipt, label)
          val landed = submitted.filter((o, tx) => txs.get(o).contains(tx))
          assertEquals(read, prior ++ landed, label)
          assertEquals(complete, TxWriteReceipt.BodyPresent(offsets, SortedSet.empty), label)
      }
      _ <- s.promoteToImmutable(slot(6), cases.map(_._1)) *> s.garbageCollect
      _ <- cases.traverse_ { (at, label, submitted, receipt) =>
        (s.writeTxs(at, submitted), s.batchRetrieveTxs(at, offsets)).mapN { (again, read) =>
          assertEquals(again, receipt, label)
          assertEquals(read, txs, label)
        }
      }
      // without a body there is nothing to judge a size by
      absent <- s.writeTxs(point(1, 200), good(3) + oversized(8))
    yield assertEquals(absent, TxWriteReceipt.BodyUnavailable)
  }

  dbTest("a captured fill remains usable after metadata retirement, until collection") { s =>
    val eb = testEb(1)
    val filled = fills(0 -> (point(1, 1), 0))
    for
      _ <- s.body(point(1, 1), eb, txs = allTxs(eb))
      _ <- s.promoteToImmutable(slot(5), Vector.empty)
      first <- s.writeEbBody(point(10, 1), eb, filled, SortedMap.empty)
      _ <- s.garbageCollect
      next <- s.writeEbBody(point(11, 1), eb, filled, SortedMap.empty)
    yield assertEquals((first, next), (present(0), present()))
  }

  dbTest("write and promotion choose one valid receipt order") { s =>
    val eb = testEb(1)
    val at = point(950, 1)
    for
      (receipt, _) <- IO.both(
        s.writeEbBody(at, eb, Vector.empty, allTxs(eb)),
        s.promoteToImmutable(slot(1000), Vector.empty)
      )
      after <- s.writeTxs(at, allTxs(eb))
      body <- s.lookupEbBody(at)
    yield
      assert(receipt == BodyWriteReceipt.BodyUnavailable || receipt == present(0), s"$receipt")
      assertEquals(after, TxWriteReceipt.BodyUnavailable)
      assertEquals(body, None)
  }

  dbTest("confirmation and truncation choose one valid receipt order") { s =>
    val eb = testEb(1)
    val at = point(5, 1)
    for
      _ <- s.body(at, eb, txs = allTxs(eb))
      _ <- s.promoteToImmutable(slot(6), Vector(at)) *> s.garbageCollect
      (receipt, _) <- IO.both(s.writeTxs(at, allTxs(eb)), s.truncateImmutable(slot(5)))
      gone <- s.lookupEbBody(at)
      bare <- s.writeEbBody(at, eb, Vector.empty, SortedMap.empty)
      again <- s.writeTxs(at, allTxs(eb))
    yield
      assert(receipt == TxWriteReceipt.BodyUnavailable || receipt == confirmed(0)(), s"$receipt")
      assertEquals(gone, None)
      assertEquals(bare, present())
      assertEquals(again, confirmed(0)())
  }

  dbTest("late volatile markers cannot confirm a retired target") { s =>
    val eb = testEb(1)
    val at = point(950, 1)
    for
      _ <- s.promoteToImmutable(slot(1000), Vector.empty)
      // what a write leaves that looked at the slot before that promotion and committed after it
      _ <- s.importEb(Volatile, at, eb, allTxs(eb))
      body <- s.writeEbBody(at, eb, Vector.empty, SortedMap.empty)
      txs <- s.writeTxs(at, allTxs(eb))
    yield
      assertEquals(body, BodyWriteReceipt.BodyUnavailable)
      assertEquals(txs, TxWriteReceipt.BodyUnavailable)
  }

  dbTest("body and TX receipts progress before promotion publishes its boundary") { s =>
    val eb = testEb(2)
    val txs = allTxs(eb)
    val (promoted, live) = (point(5, 1), point(10, 1))
    for
      _ <- s.body(promoted, eb, txs = txs)
      during <- IO.deferred[(BodyWriteReceipt, TxWriteReceipt)]
      _ <- s.promoteToImmutableThen(slot(6), Vector(promoted))(
        (s.writeEbBody(live, eb, Vector.empty, txs.take(1)), s.writeTxs(live, txs.drop(1))).tupled
          .flatMap(during.complete(_).void)
      )
      receipts <- during.get
      _ <- s.garbageCollect
      after <- s.writeEbBody(promoted, eb, Vector.empty, SortedMap.empty)
      read <- s.batchRetrieveTxs(live, SortedSet(0, 1))
    yield
      assertEquals(receipts, (present(0), confirmed(1)()))
      assertEquals(after, present(0, 1))
      assertEquals(read, txs)
  }

  dbTest("receipts progress while truncation tracing is paused") { s =>
    val eb = testEb(1)
    val at = point(5, 1)
    for
      _ <- s.body(at, eb, txs = allTxs(eb))
      _ <- s.promoteToImmutable(slot(6), Vector(at)) *> s.garbageCollect
      during <- IO.deferred[(BodyWriteReceipt, TxWriteReceipt)]
      _ <- s.truncateImmutableThen(slot(5))(
        IO.unit,
        (s.writeEbBody(at, eb, Vector.empty, SortedMap.empty), s.writeTxs(at, allTxs(eb))).tupled
          .flatMap(during.complete(_).void)
      )
      receipts <- during.get
    yield assertEquals(receipts, (present(), confirmed(0)()))
  }

  dbTest("interrupted promotion releases its locks without advancing the boundary") { s =>
    val eb = testEb(1)
    val (promoted, omitted) = (point(5, 1), point(5, 2))
    for
      _ <- s.body(promoted, eb, txs = allTxs(eb))
      copied <- IO.deferred[Unit]
      promotion <- s
        .promoteToImmutableThen(slot(6), Vector(promoted))(copied.complete(()) *> IO.never)
        .start
      _ <- copied.get *> promotion.cancel
      // unavailable, had the canceled promotion moved the slot
      before <- s.writeEbBody(omitted, eb, Vector.empty, allTxs(eb))
      _ <- s.promoteToImmutable(slot(6), Vector(promoted)) *> s.garbageCollect
      held <- s.writeTxs(promoted, allTxs(eb))
      after <- s.writeEbBody(omitted, eb, Vector.empty, SortedMap.empty)
    yield
      assertEquals(before, present(0))
      assertEquals(held, confirmed(0)())
      assertEquals(after, BodyWriteReceipt.BodyUnavailable)
  }

  // --- the two implementations agree ---

  test("the two implementations agree on what a reader sees") {
    // of what the runs did: how many endorser blocks were promoted, and points collected
    (1 to 150).toVector
      .traverse { i =>
        val (pool, ops) = opsGen.pureApply(Gen.Parameters.default, Seed(i.toLong))
        fresh.use(s =>
          ok(
            ops
              .foldLeftM((LeiosDbModel.empty, 0, 0)) { case ((model, promoted, collected), op) =>
                val (next, expected) = run(model, pool, op)
                for
                  seen <- applied(s, pool, op)
                  _ = assertEquals(seen, expected, s"seed $i, at $op of $ops")
                  _ <- agree(s, next, pool, s"seed $i, after $op of $ops")
                yield (
                  next,
                  promoted + (next.immutable.keySet -- model.immutable.keySet).size,
                  collected + (model.volatile.keySet -- next.volatile.keySet).size
                )
              }
              .map((_, promoted, collected) => (promoted, collected))
          )
        )
      }
      .map(_.combineAll)
      .map((promoted, collected) =>
        assert(promoted > 50 && collected > 50, s"promoted $promoted, collected $collected")
      )
  }

  /** `op` on the store: a write's receipt, or the points an incomplete promotion names. */
  private def applied(
      s: RocksLeiosStore[IO],
      pool: Pool,
      op: Op
  )(using
      Handle[IO, LeiosStoreError]
  ): IO[Result] =
    op match
      case Op.Body(at, fills, held) =>
        s.writeEbBody(at, pool.at(at).eb, fills, pool.at(at).txs(held)).map(Result.Body(_))
      case Op.Txs(at, offsets) => s.writeTxs(at, pool.at(at).txs(offsets)).map(Result.Txs(_))
      case Op.Promote(to, points) =>
        attempt(s.promoteToImmutable(slot(to), points)).flatMap {
          case Right(_) => IO.pure(Result.Done)
          case Left(LeiosStoreError.IncompleteClosures(lacking)) =>
            IO.pure(Result.Incomplete(lacking.toVector))
          case Left(other) => IO(fail(other.message))
        }
      case Op.Collect      => s.garbageCollect.as(Result.Done)
      case Op.Truncate(at) => s.truncateImmutable(slot(at)).as(Result.Done)

  /** The store reads as the model does, at every point and of every offset, and in each partition.
    */
  private def agree(
      s: RocksLeiosStore[IO],
      model: LeiosDbModel,
      pool: Pool,
      clue: String
  )(using Handle[IO, LeiosStoreError]): IO[Unit] =
    for
      _ <- pool.points.traverse_(at =>
        s.read(at, pool.at(at).eb).map(assertEquals(_, model.read(at), s"$clue: $at"))
      )
      scans <- Vector(0L, 3L, 6L).traverse(from =>
        s.scanCompleteEbClosuresNotOlderThanSlot(slot(from))
      )
      partitions <- (s.points(Volatile), s.points(Immutable)).tupled
    yield
      assertEquals(scans, Vector(0L, 3L, 6L).map(model.complete), clue)
      assertEquals(
        partitions,
        (model.volatile.keySet.toVector, model.immutable.keySet.toVector),
        clue
      )

object LeiosDbCasesSuite:
  import LeiosStoreSuite.{eb, entry, hash, slot, word32}

  private given Ordering[EbPoint] =
    Ordering.by((p: EbPoint) => (p.slot.toBigInt, p.hash.bytes.hex))

  /** The bytes of the test transaction at this offset: of this size, and distinct per offset
    * (`testTxBytes`).
    */
  def testTx(offset: Int, size: Int): Bytes =
    Bytes(Vector.fill(size)(((offset % 255) + 1).toByte))

  private def ofSizes(sizes: Vector[Int]): LeiosEb =
    eb(
      NonEmptyVector.fromVectorUnsafe(sizes.zipWithIndex.map((size, o) => entry(testTx(o, size))))
    )

  /** An endorser block of `n` transactions (`mkTestEb`). */
  def testEb(n: Int): LeiosEb = ofSizes(Vector.tabulate(n)(100 + _))

  /** Every transaction of an endorser block of test transactions (`allTxsFor`). */
  def allTxs(eb: LeiosEb): SortedMap[Int, Bytes] =
    SortedMap.from(
      eb.transactions.toVector.zipWithIndex.map { case ((_, size), o) =>
        o -> testTx(o, size.toLong.toInt)
      }
    )

  /** What a reader sees at a point: the body, the whole closure and the transactions written. */
  final case class Read(
      body: Option[Bytes],
      closure: Option[Vector[Bytes]],
      txs: SortedMap[Int, Bytes]
  )

  extension (s: RocksLeiosStore[IO])
    /** A body's write, and the offsets its receipt holds, none without a body (`heldOffsets`). */
    private def body(
        at: EbPoint,
        eb: LeiosEb,
        fills: Vector[LocalFill] = Vector.empty,
        txs: SortedMap[Int, Bytes] = SortedMap.empty
    )(using Handle[IO, LeiosStoreError]): IO[SortedSet[Int]] =
      s.writeEbBody(at, eb, fills, txs).map {
        case BodyWriteReceipt.BodyPresent(held) => held
        case BodyWriteReceipt.BodyUnavailable   => SortedSet.empty[Int]
      }

    private def whole(at: EbPoint, eb: LeiosEb)(using Handle[IO, LeiosStoreError]): IO[Unit] =
      s.writeEbBody(at, eb, Vector.empty, SortedMap.empty) *> s.writeTxs(at, allTxs(eb)).void

    private def closure(at: EbPoint)(using
        Handle[IO, LeiosStoreError]
    ): IO[Option[Vector[Bytes]]] = s.lookupEbClosure(at).map(_.map(_.map(_._2)))

    private def holdsClosure(at: EbPoint)(using Handle[IO, LeiosStoreError]): IO[Boolean] =
      s.lookupEbClosure(at).map(_.isDefined)

    private def read(at: EbPoint, eb: LeiosEb)(using Handle[IO, LeiosStoreError]): IO[Read] =
      (
        s.lookupEbBody(at),
        s.closure(at),
        s.batchRetrieveTxs(at, SortedSet.from(0 to eb.size))
      ).mapN(Read.apply)

    /** Advance the promoted slot without promoting anything, as for blocks that certify nothing,
      * then collect.
      */
    private def collectBefore(to: Long)(using Handle[IO, LeiosStoreError]): IO[Unit] =
      s.promoteToImmutable(slot(to), Vector.empty) *> s.garbageCollect

  private val pointGen: Gen[EbPoint] =
    for
      at <- Gen.chooseNum(0L, Long.MaxValue)
      raw <- Gen.listOfN(32, Gen.choose(-128, 127).map(_.toByte))
    yield EbPoint(slot(at), EbHash.fromBytes(Bytes(raw.toVector)))

  private val pointsGen: Gen[Vector[EbPoint]] =
    Gen.choose(1, 10).flatMap(Gen.listOfN(_, pointGen)).map(_.toVector)

  private def pointAndEb(most: Int): Gen[(EbPoint, LeiosEb)] =
    for
      at <- pointGen
      n <- Gen.choose(1, most)
      sizes <- Gen.listOfN(n, Gen.choose(50, 500))
    yield at -> ofSizes(sizes.toVector)

  private def pointEbAndSome(most: Int): Gen[(EbPoint, LeiosEb, Set[Int])] =
    for
      (at, eb) <- pointAndEb(most)
      // all of them, at times, and any part of them otherwise
      some <- Gen.oneOf(Gen.const(0 until eb.size), Gen.someOf(0 until eb.size))
    yield (at, eb, some.toSet)

  // --- the operations of the agreement ---

  /** A write, or what the chain database has the store do as blocks become immutable. */
  enum Op:
    /** A body, with the fills and the offsets of the transactions given with it. */
    case Body(at: EbPoint, fills: Vector[LocalFill], held: Vector[Int])
    case Txs(at: EbPoint, offsets: Vector[Int])
    case Promote(to: Long, points: Vector[EbPoint])
    case Collect
    case Truncate(at: Long)

  /** What an operation answers. */
  enum Result derives CanEqual:
    case Done
    case Body(receipt: BodyWriteReceipt)
    case Txs(receipt: TxWriteReceipt)
    case Incomplete(points: Vector[EbPoint])

  private val slots = Vector(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L)

  /** An endorser block of the operations: its hash, its body, and the index in the pool of each
    * transaction it lists (`Bodies`). The same hash always names the same body, as on the wire.
    */
  final case class Pooled(hash: EbHash, eb: LeiosEb, indices: Vector[Int]):
    /** Each offset's bytes, as the body lists them there; past its end, those of transaction 1. */
    def txs(offsets: Vector[Int]): SortedMap[Int, Bytes] =
      SortedMap.from(offsets.map(o => o -> poolTx(indices.lift(o).getOrElse(1))))

  /** The endorser blocks the operations name. */
  final case class Pool(bodies: Vector[Pooled]):
    val points: Vector[EbPoint] = (slots, bodies).mapN((at, b) => EbPoint(slot(at), b.hash))
    def at(point: EbPoint): Pooled =
      bodies.find(_.hash == point.hash).getOrElse(throw new AssertionError(point.toString))

  /** A transaction's bytes, by its index in the pool (`poolTxBytes`). */
  private def poolTx(i: Int): Bytes = Bytes(Vector.fill(10 + i)(i.toByte))

  private def listUpTo[A](most: Int, gen: Gen[A]): Gen[Vector[A]] =
    Gen.choose(0, most).flatMap(Gen.listOfN(_, gen)).map(_.toVector)

  /** An endorser block over a pool of eight transactions, a reference misstating its transaction's
    * size at times (`genBodies`).
    */
  private def pooledGen(seed: Int): Gen[Pooled] =
    for
      n <- Gen.choose(1, 4)
      indices <- Gen.pick(n, 1 to 8).map(_.toVector)
      misstated <- Gen.listOfN(n, Gen.frequency(9 -> false, 1 -> true))
      refs = indices.zip(misstated).map { (i, wrong) =>
        val tx = poolTx(i)
        LeiosEb.hashTx(tx) -> word32(tx.size.toLong + (if wrong then 1 else 0))
      }
    yield Pooled(hash(seed), eb(NonEmptyVector.fromVectorUnsafe(refs)), indices)

  /** A fill of the body at `point`: mostly from a source that lists the same transaction, which is
    * the only kind that can land, another point of the same endorser block included; otherwise from
    * anywhere (`genFill`).
    */
  private def fillGen(pool: Pool, point: EbPoint): Gen[LocalFill] =
    val anywhere =
      for
        o <- Gen.choose(0, 4)
        from <- Gen.oneOf(pool.points)
        there <- Gen.choose(0, 4)
      yield LocalFill(o, TxLocation(from, there))
    val matching =
      for
        (i, o) <- pool.at(point).indices.zipWithIndex
        from <- pool.points
        there = pool.at(from).indices.indexOf(i)
        if there >= 0
      yield LocalFill(o, TxLocation(from, there))
    Gen.frequency(1 -> anywhere, 3 -> Gen.oneOf(matching))

  /** The next operation, on `model`: a promotion is mostly of points the volatile partition holds
    * whole, up to the slot after one of them.
    */
  private def opGen(pool: Pool, model: LeiosDbModel): Gen[Op] =
    val point = Gen.oneOf(pool.points)
    val some = Gen.someOf(0 to 4).map(_.toVector.sorted)
    val body =
      for
        at <- point
        fills <- listUpTo(4, fillGen(pool, at))
        held <- Gen.oneOf(Gen.const(Vector.empty), some)
      yield Op.Body(at, fills.distinctBy(_.offset), held)
    val txs =
      for
        at <- point
        offsets <- Gen.oneOf(some, Gen.const(Vector(0, 1, 2, 3)))
      yield Op.Txs(at, offsets)
    val whole =
      model.volatile.filter((at, row) => row.complete && !model.isPromoted(at)).keys.toVector
    val promotable =
      if whole.isEmpty then point else Gen.frequency(9 -> Gen.oneOf(whole), 1 -> point)
    val promote =
      for
        points <- listUpTo(2, promotable)
        past <- Gen.choose(0L, 1L)
        to = points
          .map(_.slot.toBigInt.toLong + past)
          .minOption
          .getOrElse(model.promotedSlot + past)
      yield Op.Promote(to, points)
    Gen.frequency(
      5 -> body,
      5 -> txs,
      3 -> promote,
      2 -> Gen.const(Op.Collect),
      1 -> Gen.choose(0L, 8L).map(Op.Truncate(_))
    )

  /** Three endorser blocks, and operations on them (`genOps`).
    *
    * The reference's operations keep to what its node asks for: a body once per point, and a
    * promotion once per endorser block, of a closure it holds. Those here also write a body again,
    * promote any points, whole or not and again, and truncate, as the model answers for each.
    */
  private val opsGen: Gen[(Pool, Vector[Op])] =
    for
      first <- pooledGen(1)
      second <- pooledGen(2)
      third <- pooledGen(3)
      pool = Pool(Vector(first, second, third))
      n <- Gen.choose(10, 40)
      (_, ops) <- (1 to n).foldLeft(Gen.const((LeiosDbModel.empty, Vector.empty[Op])))(
        (before, _) =>
          for
            (model, ops) <- before
            op <- opGen(pool, model)
          yield (run(model, pool, op)._1, ops :+ op)
      )
    yield (pool, ops)

  /** `op` on the model. */
  private def run(
      model: LeiosDbModel,
      pool: Pool,
      op: Op
  ): (LeiosDbModel, Result) =
    op match
      case Op.Body(at, fills, held) =>
        model
          .writeEbBody(at, pool.at(at).eb, fills, pool.at(at).txs(held))
          .map(Result.Body(_))
      case Op.Txs(at, offsets) =>
        model.writeTxs(at, pool.at(at).txs(offsets)).map(Result.Txs(_))
      case Op.Promote(to, points) =>
        model
          .promoteToImmutable(to, points)
          .fold(lacking => model -> Result.Incomplete(lacking), _ -> Result.Done)
      case Op.Collect      => model.garbageCollect -> Result.Done
      case Op.Truncate(at) => model.truncateImmutable(at) -> Result.Done

  /** The reference's in-memory LeiosDB (ouroboros-consensus ee9649b0
    * `Storage/LeiosDB/Impl/InMemory.hs:69-380`): a row per point in each partition, and the
    * promoted slot.
    */
  final case class LeiosDbModel(
      volatile: SortedMap[EbPoint, LeiosDbModel.Row],
      immutable: SortedMap[EbPoint, LeiosDbModel.Row],
      promotedSlot: Long
  ):
    import LeiosDbModel.Row

    def isPromoted(at: EbPoint): Boolean = at.slot.toBigInt < promotedSlot

    private def rowAt(at: EbPoint): Option[Row] =
      if isPromoted(at) then immutable.get(at) else volatile.get(at)

    def read(at: EbPoint): Read =
      val row = rowAt(at)
      Read(
        row.map(_.eb.encoded),
        row.filter(_.complete).map(_.txs.values.toVector),
        row.fold(SortedMap.empty[Int, Bytes])(_.txs)
      )

    def complete(since: Long): Vector[EbPoint] =
      (volatile.filter((at, row) => !isPromoted(at) && row.complete).keySet ++
        immutable.keySet.filter(isPromoted)).toVector.filter(_.slot.toBigInt >= since)

    def writeEbBody(
        at: EbPoint,
        eb: LeiosEb,
        fills: Vector[LocalFill],
        held: SortedMap[Int, Bytes]
    ): (LeiosDbModel, BodyWriteReceipt) =
      def receipt(row: Row) = BodyWriteReceipt.BodyPresent(row.txs.keySet.to(SortedSet))
      if isPromoted(at) then this -> rowAt(at).fold(BodyWriteReceipt.BodyUnavailable)(receipt)
      else
        val row = volatile.getOrElse(at, Row(eb, SortedMap.empty))
        val filled = SortedMap.from(for
          LocalFill(o, source) <- fills
          (listed, size) <- eb.transactions.get(o)
          tx <- volatile.get(source.point).flatMap(_.txs.get(source.offset))
          if LeiosEb.hashTx(tx) == listed && tx.size.toLong == size.toLong
        yield o -> tx)
        val written = row.copy(txs = filled ++ Row(eb, SortedMap.empty).sized(held) ++ row.txs)
        copy(volatile = volatile.updated(at, written)) -> receipt(written)

    def writeTxs(at: EbPoint, txs: SortedMap[Int, Bytes]): (LeiosDbModel, TxWriteReceipt) =
      val next = volatile
        .get(at)
        .filterNot(_ => isPromoted(at))
        .fold(this)(row =>
          copy(volatile = volatile.updated(at, row.copy(txs = row.txs ++ row.sized(txs))))
        )
      next -> next
        .rowAt(at)
        .fold(TxWriteReceipt.BodyUnavailable)(row =>
          val (sized, others) = txs.partition((o, tx) => row.sized(SortedMap(o -> tx)).nonEmpty)
          TxWriteReceipt.BodyPresent(
            sized.keySet.filter(row.txs.contains).to(SortedSet),
            others.keySet.filter(row.eb.declared(_).isDefined).to(SortedSet)
          )
        )

    def promoteToImmutable(
        to: Long,
        points: Vector[EbPoint]
    ): Either[Vector[EbPoint], LeiosDbModel] =
      val (lacking, rows) = points.distinct
        .filterNot(immutable.contains)
        .partitionMap(at => volatile.get(at).filter(_.complete).map(at -> _).toRight(at))
      Either.cond(
        lacking.isEmpty,
        copy(immutable = immutable ++ rows, promotedSlot = promotedSlot.max(to)),
        lacking
      )

    def garbageCollect: LeiosDbModel =
      copy(volatile = volatile.filterNot((at, _) => isPromoted(at)))

    def truncateImmutable(at: Long): LeiosDbModel =
      copy(immutable = immutable.filter((p, _) => p.slot.toBigInt < at), promotedSlot = at)

  object LeiosDbModel:
    val empty: LeiosDbModel = LeiosDbModel(SortedMap.empty, SortedMap.empty, 0)

    /** A body and the transactions written, by offset (`EbRow`). */
    final case class Row(eb: LeiosEb, txs: SortedMap[Int, Bytes]):
      def complete: Boolean = txs.size == eb.size
      def sized(of: SortedMap[Int, Bytes]): SortedMap[Int, Bytes] =
        of.filter((o, tx) => eb.declared(o).contains(tx.size.toLong))
