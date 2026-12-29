// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{Deferred, IO}
import cats.mtl.Raise
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import fs2.io.file.Files
import scala.collection.immutable.{SortedMap, SortedSet}
import xyz.kd5ujc.scarab.consensus.leios.TxState
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.protocol.{EbPoint, ReferenceBuild, TxLocation}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.storage.{
  LeiosEb,
  LeiosStoreError,
  LeiosStoreLocks,
  LeiosStoreSuite,
  RocksLeiosStore,
  UnexpectedLeiosStore,
  writeEbBody
}

/** The transaction cache retired before a promotion (`testCacheFence` and `testLateCacheReceipt`,
  * `ouroboros-consensus/test/leios-storage-test/Test/Ouroboros/Storage/LeiosDB.hs:1755-1870` of
  * ouroboros-consensus ee9649b0). The reference runs both over its two cache implementations; there
  * is one here, its `newPureLeiosTxCache`.
  */
class LeiosCacheRetirementSuite extends FailsOnUncaught:
  import LeiosStoreSuite.{allowing, attempt, body, ok, slot, tx}

  private val dirs = ResourceFunFixture(Files.forAsync[IO].tempDirectory)

  // an old endorser block, and a newer one that lists the same transaction at its first offset
  private val (oldBody, newBody) = (body(1), body(2))
  private def pointOf(at: Long, eb: LeiosEb): EbPoint =
    EbPoint(slot(at), LeiosEb.hashOf(eb.transactions.toVector))
  private val (old, newer) = (pointOf(1, oldBody), pointOf(10, newBody))
  private val shared = LeiosEb.hashTx(tx(0))

  extension (cache: LeiosTxCache[IO])
    private def land(at: EbPoint): IO[Unit] =
      cache.insertLandedTxs(at, Vector(0 -> shared), TxState.Inserted(()))
    private def retains(at: EbPoint): IO[Boolean] = cache.snapshot.map(_.pointState.contains(at))

    /** Where the newer body's first transaction is held. */
    private def location: IO[Option[TxLocation]] =
      cache.insertBody(newer, newBody).map((_, located) => located.get(0))

  /** A cache that holds both, the transaction at the newer. */
  private val filled: IO[LeiosTxCache[IO]] =
    LeiosTxCache
      .create[IO]
      .flatTap(cache =>
        cache.insertBody(old, oldBody) *> cache.insertBody(newer, newBody) *> cache.land(newer)
      )

  /** Neither the old point nor its place can be restored, though a newer body still lists the same
    * transaction.
    */
  private def checkFence(cache: LeiosTxCache[IO]): IO[Unit] =
    for
      before <- cache.retains(old)
      _ <- cache.insertBody(old, oldBody) *> cache.land(old)
      after <- cache.retains(old)
      located <- cache.location
    yield
      assertEquals((before, after), (false, false))
      assertEquals(located, Some(TxLocation(newer, 0)))

  /** A store whose promotion is `promotion` alone. */
  private final class Promoting(promotion: Raise[IO, LeiosStoreError] ?=> IO[Unit])
      extends UnexpectedLeiosStore("only a promotion is expected"):
    override def promoteToImmutable(slot: Word64, points: Vector[EbPoint])(using
        Raise[IO, LeiosStoreError]
    ): IO[Unit] = promotion

  test("promotion fences cache") {
    def promote(
        cache: LeiosTxCache[IO],
        to: Long
    )(promotion: Raise[IO, LeiosStoreError] ?=> IO[Unit]): IO[Either[LeiosStoreError, Unit]] =
      attempt(
        LeiosCacheRetirement(cache, Promoting(checkFence(cache) *> promotion))
          .promoteToImmutable(slot(to), Vector.empty)
      )
    for
      cache <- filled
      failed <- promote(cache, 5)(LeiosStoreError.Closed.raise[IO, Unit])
      entered <- Deferred[IO, Unit]
      interrupted <- promote(cache, 8)(entered.complete(()) *> IO.never).start
      _ <- entered.get *> interrupted.cancel
      // a point between the two is refused too: a canceled promotion does not move the fence back
      between = pointOf(7, oldBody)
      _ <- cache.insertBody(between, oldBody)
      retained <- cache.retains(between)
      older <- promote(cache, 2)(IO.unit)
      _ <- checkFence(cache)
    yield
      assertEquals(failed, Left(LeiosStoreError.Closed))
      assertEquals(retained, false)
      assertEquals(older, Right(()))
  }

  test("the 12.0 build promotes with its cache as it is, the others retire it first") {
    ReferenceBuild.values.toVector
      .traverse(build =>
        for
          cache <- filled
          promoted <- attempt(
            LeiosCacheRetirement
              .under(build)(cache, Promoting(IO.unit))
              .promoteToImmutable(slot(5), Vector.empty)
          )
          retained <- cache.retains(old)
        yield
          assertEquals(promoted, Right(()))
          (build, retained)
      )
      .assertEquals(
        Vector(
          ReferenceBuild.Release11_1 -> false,
          ReferenceBuild.Release11_2 -> false,
          ReferenceBuild.Leios -> false,
          ReferenceBuild.Release12_0 -> true
        )
      )
  }

  dirs.test("late positive receipt preserves newer cache location") { dir =>
    LeiosStoreLocks
      .resource[IO]
      .flatMap(locks => allowing(RocksLeiosStore.resource[IO](dir / "leios", locks)))
      .use { rocks =>
        for
          cache <- LeiosTxCache.create[IO]
          db = LeiosCacheRetirement(cache, rocks)
          _ <- cache.insertBody(old, oldBody) *> cache.insertBody(newer, newBody)
          receipts <- ok(
            (
              db.writeEbBody(old, oldBody, Vector.empty, SortedMap(0 -> tx(0))),
              db.writeEbBody(newer, newBody, Vector.empty, SortedMap(0 -> tx(0), 1 -> tx(1)))
            ).tupled
          )
          _ <- cache.land(newer)
          _ <- ok(db.promoteToImmutable(slot(5), Vector.empty) *> db.garbageCollect)
          // the old point's receipt is acted on only now
          _ <- cache.land(old)
          located <- cache.location
          retained <- cache.retains(old)
          (gone, held) <- ok(
            (db.lookupEbBody(old), db.batchRetrieveTxs(newer, SortedSet(0))).tupled
          )
        yield
          assertEquals(receipts, (LeiosStoreSuite.present(0), LeiosStoreSuite.present(0, 1)))
          assertEquals(located, Some(TxLocation(newer, 0)))
          assertEquals(retained, false)
          assertEquals(gone, None)
          assertEquals(held, SortedMap(0 -> tx(0)))
      }
  }
