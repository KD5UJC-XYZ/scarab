// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import cats.effect.IO
import cats.syntax.all.*
import fs2.io.file.Path
import java.nio.file.Files as JFiles
import org.rocksdb.{
  ColumnFamilyDescriptor,
  ColumnFamilyHandle,
  ColumnFamilyOptions,
  DBOptions,
  Options,
  RocksDB
}
import scala.collection.immutable.SortedMap
import scala.jdk.CollectionConverters.*
import scala.util.Using
import munit.CatsEffectSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.BlockRef
import xyz.kd5ujc.scarab.ledger.{TxIn, TxOut}
import xyz.kd5ujc.scarab.ledger.testByteStrings
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

import StorageTestKit.*

/** Whole persisted files and directories as the stores write them, and hand-made ones as they read
  * them. The expected bytes are computed with Python `struct`, `zlib` and `hashlib`.
  */
class PersistedLayoutGoldenSuite extends CatsEffectSuite:
  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.toString), identity)
  private def h(b: Int): Bytes = Bytes.fromArray(Array.fill[Byte](32)(b.toByte))

  private def files(dir: Path): IO[Map[String, String]] = IO.blocking {
    Using
      .resource(JFiles.list(dir.toNioPath))(
        _.iterator.asScala.toList
          .map(f => f.getFileName.toString -> Bytes.wrap(JFiles.readAllBytes(f)).hex)
      )
      .toMap
  }
  private def put(dir: Path, all: Map[String, String]): IO[Unit] = IO.blocking {
    JFiles.createDirectories(dir.toNioPath)
    all.foreach((n, b) => JFiles.write(dir.toNioPath.resolve(n), hex(b).toArray))
  }

  private val one = BlockRef(BigInt(21599), h(0x11), BigInt(7)) -> hex("a10203")
  private val two = BlockRef(BigInt(21600), h(0x22), BigInt(8)) -> hex("0405")
  private val three = BlockRef(BigInt(21601), h(0x33), BigInt(9)) -> hex("a10203")

  private val immutable = Map(
    "format" -> "73636172616220696d6d757461626c652073746f7265207632206368756e6b536c6f74733d32313630300a",
    "00000.chunk" -> "a10203",
    "00000.index" -> "53435242494458320000000000000000000000038cc4dd7d000000000000545f0000000000000007111111111111111111111111111111111111111111111111111111111111111100000000",
    "00001.chunk" -> "0405a10203",
    "00001.index" -> ("534352424944583200000000000000000000000255df237400000000000054600000000000000008222222222222222222222222222222222222222222222222222222222222222200000000" +
      "0000000000000002000000038cc4dd7d00000000000054610000000000000009333333333333333333333333333333333333333333333333333333333333333300000000")
  )

  test("immutable store: a new directory, by default 21600 slots a chunk") {
    tempDir.use { dir =>
      ok(FileImmutableStore.open[IO](dir).use { (s, _) =>
        List(one, two, three).traverse_((ref, raw) => s.append(ref, raw))
      }) *> files(dir).map(assertEquals(_, immutable))
    }
  }

  test("immutable store: a hand-made directory reads") {
    tempDir.use { dir =>
      put(dir, immutable) *> ok(FileImmutableStore.open[IO](dir).use { (s, report) =>
        List(one, two, three).traverse((ref, _) => s.get(ref.point)).map(_ -> report.tip)
      }).map(assertEquals(_, List(one, two, three).map(b => Some(b._2)) -> Some(three._1)))
    }
  }

  private val log = Map(
    "00000000.log" -> "9bd142f9010000000003000000000000545f00000000000000071111111111111111111111111111111111111111111111111111111111111111a102031cf8dfa20100000000020000000000005460000000000000000822222222222222222222222222222222222222222222222222222222222222220405",
    "00000001.log" -> "da0eaa1d010000000003000000000000546100000000000000093333333333333333333333333333333333333333333333333333333333333333a1020314d29186020000000000000000000000546000000000000000002222222222222222222222222222222222222222222222222222222222222222"
  )

  test("volatile log: blocks, the roll to a second file and a rollback") {
    tempDir.use { dir =>
      ok(VolatileStore.open[IO](dir, 2).use { (s, _) =>
        List(one, two, three).traverse_((ref, raw) => s.append(ref, raw)) *>
          s.rollback(two._1.point)
      }) *> files(dir).map(assertEquals(_, log))
    }
  }

  test("volatile log: a hand-made directory reads") {
    tempDir.use { dir =>
      // the second file's records leave the chain as it was: that they were read, and none cut, shows
      // in where every block is and in the files
      put(dir, log) *> ok(
        VolatileStore
          .open[IO](dir, 2)
          .use((_, opened) => IO(opened.chain -> opened.located))
      ).map(
        assertEquals(
          _,
          Vector(one, two) -> Vector(
            one._1 -> VolatileStore.Location(0, 0, 61),
            two._1 -> VolatileStore.Location(0, 61, 60),
            three._1 -> VolatileStore.Location(1, 0, 61)
          )
        )
      ) *> files(dir).map(assertEquals(_, log))
    }
  }

  test("volatile log: 512 blocks a file by default") {
    tempDir.use { dir =>
      ok(VolatileStore.open[IO](dir).use { (s, _) =>
        (0 until 513).toList
          .traverse_(i => s.append(BlockRef(BigInt(i), h(0x11), BigInt(i)), hex("0405")))
      }) *> files(dir).map(f =>
        assertEquals(
          f.view.mapValues(_.length / 2 / 60).toMap,
          Map("00000000.log" -> 512, "00000001.log" -> 1)
        )
      )
    }
  }

  // ---- the RocksDB UTxO store, read and written with RocksDB itself

  private val txid = "%02x".format(0xab) * 32
  private val outHex = "82581d61" + "07" * 28 + "1a000f4240"
  private val in = TxIn(hex(txid), BigInt(258))
  private val out = TxOut.fromBytes(hex(outHex)).fold(e => fail(e.toString), identity)
  private val rows = List("00" -> "0000000000001092", txid + "0102" -> ("01" + outHex))

  private def raw(dir: Path): IO[(List[String], List[(String, String)])] = IO.blocking {
    RocksDB.loadLibrary()
    Using.resource(new Options()) { o =>
      val families =
        RocksDB.listColumnFamilies(o, dir.toString).asScala.toList.map(new String(_, "US-ASCII"))
      val found = Using.resource(RocksDB.openReadOnly(o, dir.toString)) { db =>
        Using.resource(db.newIterator()) { it =>
          it.seekToFirst()
          val found = Iterator
            .continually(it)
            .takeWhile(_.isValid)
            .map { i =>
              val kv = Bytes.wrap(i.key()).hex -> Bytes.wrap(i.value()).hex
              i.next()
              kv
            }
            .toList
          it.status() // an iterator that failed ends as one that has no more
          found
        }
      }
      families -> found
    }
  }

  test("UTxO store: the families, keys and values of a checkpoint, as RocksDB reads them") {
    tempDir.use { dir =>
      ok(RocksUtxoStore.resource[IO](dir / "live", 8L << 20).use { s =>
        s.write(List(in -> Some(out)), 4242L) *> s.checkpoint(dir / "cp")
      }) *> raw(dir / "cp").map(assertEquals(_, List("default") -> rows))
    }
  }

  test("UTxO store: a database RocksDB wrote restores, and reads offline") {
    tempDir.use { dir =>
      val made = dir / "made"
      IO.blocking {
        RocksDB.loadLibrary()
        Using.resource(new Options().setCreateIfMissing(true)) { o =>
          Using.resource(RocksDB.open(o, made.toString))(db =>
            rows.foreach((k, v) => db.put(hex(k).toArray, hex(v).toArray))
          )
        }
        JFiles.createDirectories((dir / "logs").toNioPath)
      } *> ok(RocksUtxoCheckpoint.resource[IO](made, dir / "logs").use { c =>
        (c.flushed, c.entries.compile.toList).tupled
      }).map(assertEquals(_, 4242L -> List(in -> out))) *>
        ok(RocksUtxoStore.resource[IO](dir / "live", 8L << 20).use { s =>
          s.restore(made) *> (s.flushed, s.all).tupled
        }).map(assertEquals(_, 4242L -> Map(in -> out)))
    }
  }

  test("Leios store: every family's rows after a promotion and the mark, as RocksDB reads them") {
    import LeiosStoreSuite.{allowing, ok as leiosOk, point, slot}
    val txs = cats.data.NonEmptyVector.of(hex("8401020304"), hex("8405"))
    val key = "00000000000000140202020202020202020202020202020202020202020202020202020202020202"
    val later = "000000000000001e0303030303030303030303030303030303030303030303030303030303030303"
    def closure(at: String) =
      List((at + "00000000") -> "8401020304", (at + "00000001") -> "8405")
    val body =
      "a25820ee97a73198145d2784785da42669fe519f74d972d00c6a19a7acacf274b8555f05582098fe8cc1ebfb708e96fdd9db27e0de429223523c6192a2ac4228e22a14f1809502"
    tempDir.use { dir =>
      LeiosStoreLocks
        .resource[IO]
        .flatMap(locks => allowing(RocksLeiosStore.resource[IO](dir / "leios", locks)))
        .use(s =>
          leiosOk(
            List(point(20, 1), point(30, 2)).traverse_(
              s.writeEbBody(
                _,
                LeiosEb.of(txs),
                Vector.empty,
                SortedMap.from(txs.toVector.zipWithIndex.map(_.swap))
              )
            ) *> s.flush *> s.promoteToImmutable(slot(21), Vector(point(20, 1))) *>
              s.markChain(LeiosStore.ChainMark.Checked)
          )
        ) *> families(dir / "leios").map(
        assertEquals(
          _,
          Map(
            "default" -> Nil,
            "meta" -> List(
              "636861696e436865636b6564" -> "",
              "666f726d6174" -> "534352424c45494f00000002"
            ),
            "vol.ebs" -> List(key -> body, later -> body),
            "vol.txs" -> List(key, later).flatMap(closure),
            "imm.ebs" -> List(key -> body),
            "imm.txs" -> closure(key)
          )
        )
      )
    }
  }

  /** The rows of every column family of the database in `dir`. */
  private def families(dir: Path): IO[Map[String, List[(String, String)]]] = IO.blocking {
    RocksDB.loadLibrary()
    val names = Using.resource(new Options())(RocksDB.listColumnFamilies(_, dir.toString))
    val handles = new java.util.ArrayList[ColumnFamilyHandle]()
    Using.resources(new DBOptions(), new ColumnFamilyOptions()) { (o, f) =>
      Using.resource(
        RocksDB.openReadOnly(
          o,
          dir.toString,
          names.asScala.map(new ColumnFamilyDescriptor(_, f)).asJava,
          handles
        )
      ) { db =>
        val found = handles.asScala.toList.map { f =>
          val rows = Using.resource(db.newIterator(f)) { it =>
            it.seekToFirst()
            val found = Iterator
              .continually(it)
              .takeWhile(_.isValid)
              .map { i =>
                val kv = Bytes.wrap(i.key()).hex -> Bytes.wrap(i.value()).hex
                i.next()
                kv
              }
              .toList
            it.status()
            found
          }
          new String(f.getName, "US-ASCII") -> rows
        }.toMap
        handles.forEach(_.close())
        found
      }
    }
  }

  test("checkpoint digest of a hand-made directory") {
    tempDir.use { dir =>
      put(
        dir,
        Map(
          "CURRENT" -> "4d414e49464553542d3030303030350a",
          "MANIFEST-000005" -> "0102",
          "000004.sst" -> "78797a",
          "LOG" -> "00",
          "LOCK" -> ""
        )
      ) *> IO
        .blocking(CheckpointDigest.of(dir.toNioPath).hex)
        .map(assertEquals(_, "b60246270e9c9cf334e4008fe47f1f5d525b078cb9f418bd10239447d3940231"))
    }
  }

  test("the names a file records its reference build by still read as the builds they name") {
    // a new build adds a name and changes none of these; a name whose layout is gone leaves the list
    assertEquals(
      List(
        "11.1",
        "11.2",
        "12.0",
        "leios-rc-2026w49",
        "leios-rc-2026w50",
        "leios-rc-2026w51"
      ).map(ReferenceBuild.recorded),
      List(
        ReferenceBuild.Release11_1,
        ReferenceBuild.Release11_2,
        ReferenceBuild.Release12_0,
        ReferenceBuild.Leios,
        ReferenceBuild.Leios,
        ReferenceBuild.Leios
      ).map(Right(_))
    )
  }
