// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import cats.data.NonEmptyVector
import cats.effect.{IO, Resource}
import cats.syntax.all.*
import fs2.io.file.{Files, Path}
import munit.CatsEffectSuite
import scala.collection.immutable.{SortedMap, SortedSet}
import scala.util.Using
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.EbPoint
import xyz.kd5ujc.scarab.storage.leios.{LeiosReferenceDb, LeiosReferenceDbSuite}

/** The import of a reference database in which one endorser block is announced at several slots,
  * each row in a state of its own, as the W49 schema keeps them (ouroboros-consensus d6856cd1
  * `Storage/LeiosDB/Impl/SQLite/Schema.hs:24-47`): the store reads each point as the reference
  * reads it. The layout by hash refused such a database.
  */
class LeiosImportByPointSuite extends CatsEffectSuite:
  import LeiosReferenceDbSuite.{Read, imported, insertMarked, open, w49Schema}
  import LeiosStoreSuite.{allowing, entry, ok, slot, tx}
  import RocksLeiosStore.Partition.{Immutable, Volatile}

  private val dirs = ResourceFunFixture(Files.forAsync[IO].tempDirectory)

  private def store(dir: Path): Resource[IO, RocksLeiosStore[IO]] =
    LeiosStoreLocks
      .resource[IO]
      .flatMap(locks => allowing(RocksLeiosStore.resource[IO](dir, locks)))

  private val txs = Vector(tx(0), tx(1))
  private val eb = LeiosStoreSuite.eb(NonEmptyVector.fromVectorUnsafe(txs.map(entry)))
  private val hash = LeiosEb.hashOf(eb.transactions.toVector)

  /** The closure's bytes with those of the transactions `marks` does not mark zeroed. */
  private def closure(marks: Array[Byte]): Array[Byte] =
    txs.zip(marks).flatMap((t, m) => if m == 1 then t.toArray else new Array[Byte](t.size)).toArray

  dirs.test(
    "one endorser block at five points, each in a state of its own, is read point by point"
  ) { dir =>
    val from = dir / "reference"
    // the slot, the partition and the written marks of each row; the last is as a collection that had
    // not run yet leaves a promoted row
    val rows = Vector(
      (3L, Immutable, Array[Byte](1, 1)),
      (7L, Immutable, Array[Byte](1, 1)),
      (12L, Volatile, Array[Byte](1, 0)),
      (18L, Volatile, Array[Byte](1, 1)),
      (21L, Volatile, Array[Byte](0, 0)),
      (7L, Volatile, Array[Byte](0, 1))
    )
    val points = Vector(3L, 7L, 12L, 18L, 21L).map(n => EbPoint(slot(n), hash))
    for
      _ <- IO.blocking(
        Vector("leios.vol.db" -> Volatile, "leios.imm.db" -> Immutable).foreach { (file, within) =>
          Using.resource(open(from / file)) { c =>
            w49Schema(c)
            rows.foreach { (at, partition, marks) =>
              if partition == within then insertMarked(c, at, eb, marks, closure(marks))
            }
          }
        }
      )
      counts <- store(dir / "leios").use(imported(from, _))
      (reads, complete, beside) <- store(dir / "leios").use(s =>
        ok(
          (
            points.traverse(p =>
              (
                s.lookupEbBody(p),
                s.lookupEbClosure(p).map(_.map(_.map(_._2))),
                s.batchRetrieveTxs(p, SortedSet(0, 1))
              ).mapN(Read.apply)
            ),
            s.scanCompleteEbClosuresNotOlderThanSlot(slot(0)),
            s.stored(Volatile, points(1)).map(_.map(_._2))
          ).tupled
        )
      )
    yield
      val body = Some(eb.encoded)
      val whole = Read(body, Some(txs), SortedMap(0 -> txs(0), 1 -> txs(1)))
      assertEquals(counts, LeiosReferenceDb.Counts(6, 6, 8))
      assertEquals(
        reads,
        Vector(
          whole,
          whole,
          Read(body, None, SortedMap(0 -> txs(0))),
          whole,
          Read(body, None, SortedMap.empty[Int, Bytes])
        )
      )
      assertEquals(complete, Vector(points(0), points(1), points(3)))
      assertEquals(beside, Some(SortedMap(1 -> txs(1))), "kept as it was, and not read")
  }
