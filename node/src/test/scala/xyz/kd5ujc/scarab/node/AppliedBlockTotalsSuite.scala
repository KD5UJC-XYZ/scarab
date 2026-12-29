// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{IO, Ref}
import cats.kernel.Monoid
import cats.mtl.Handle
import cats.syntax.all.*
import java.nio.file.{Files, Path}
import munit.CatsEffectSuite
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.{BlockRules, FollowerEvent}
import xyz.kd5ujc.scarab.consensus.state.MirrorState
import xyz.kd5ujc.scarab.ledger.{Block, Header, NodeError, Prepared, TxsTotals}
import xyz.kd5ujc.scarab.ledger.era.EraBlockBody
import xyz.kd5ujc.scarab.ledger.state.Word64
import xyz.kd5ujc.scarab.plutus.ExUnits
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild, StateLayout}

/** The totals of the transactions each applied block brings to the ledger ([[AppliedBlockTotals]],
  * `AppliedBlockTotals`, ouroboros-consensus ee9649b0
  * `Ouroboros/Consensus/Storage/LedgerDB/Forker.hs:730-733`): of the recorded blocks of every era,
  * and told as the devnet's chain is applied. Those of a certified endorser block are
  * [[MirrorDijkstraSuite]]'s.
  */
class AppliedBlockTotalsSuite extends CatsEffectSuite:
  private def lines(file: Path): Vector[Bytes] =
    Files
      .readAllLines(file)
      .asScala
      .toVector
      .filter(_.nonEmpty)
      .map(l => Bytes.fromHex(l).fold(e => fail(e.message), identity))

  private def totals(txs: Int, bytes: Long, units: ExUnits): TxsTotals =
    TxsTotals(
      Word64.fromUnsigned(txs.toLong),
      Word64.fromUnsigned(bytes),
      Word64.fromUnsigned(units.mem.longValue),
      Word64.fromUnsigned(units.steps.longValue)
    )

  test("a Conway block's totals are its transactions' count, sizes and declared units") {
    val preview = Files
      .list(Path.of("fixtures", "preview"))
      .iterator
      .asScala
      .toVector
      .filter(_.getFileName.toString.endsWith(".hex"))
      .flatMap(lines)
      .flatMap(raw =>
        Block.decodeShelley(raw).toOption.collect {
          case b: Block.Shelley if b.era == Era.Conway => raw -> b
        }
      )
    val computed = preview.map { (raw, flat) =>
      val prepared = Prepared.decode(raw, StateLayout.Node11_1).getOrElse(fail("not prepared"))
      val units = prepared match
        case Prepared.Conway(read) =>
          read.block.foldMap(b =>
            EraBlockBody.conway
              .txSeqBlockBody(b.blockBody)
              .flatMap(_.wits.redeemers.entries.values.map(_._2))
          )
        case other => fail(s"not Conway's: $other")
      val expected = totals(
        flat.transactions.size,
        flat.transactions.map(_.size).sum,
        units.foldLeft(ExUnits.zero)(_ + _)
      )
      assertEquals(MirrorRules.txsTotals(prepared), expected)
      expected
    }
    // the recorded blocks hold transactions, some with redeemers
    assertEquals(computed.combineAll.txs, Word64.fromUnsigned(76L))
    assert(computed.exists(_.exUnitsMem != Word64.zero))
  }

  test("a block before Conway has no totals, whatever it holds") {
    val before = lines(Path.of("fixtures", "eras", "blocks.hex"))
      .flatMap(raw =>
        Block.decodeShelley(raw).toOption.collect {
          case b: Block.Shelley if b.era != Era.Conway => raw -> b
        }
      )
    assertEquals(
      before.map(_._2.era).toSet,
      Set(Era.Shelley, Era.Allegra, Era.Mary, Era.Alonzo, Era.Babbage)
    )
    assert(before.exists(_._2.transactions.nonEmpty))
    before.foreach { (raw, _) =>
      val prepared = Prepared.decode(raw, StateLayout.Node11_1).getOrElse(fail("not prepared"))
      assertEquals(MirrorRules.txsTotals(prepared), Monoid[TxsTotals].empty)
    }
  }

  private val devnet = Path.of("fixtures", "dijkstra-devnet-w49")

  private lazy val setup =
    NodeSetup
      .fromDirectory(ReferenceBuild.Leios)(devnet.resolve("genesis"))
      .fold(e => fail(e.message), identity)

  /** The devnet's chain from Origin, 36 Conway blocks and 13 Dijkstra blocks, with how many
    * transactions each holds.
    */
  private lazy val chain: Vector[(Header, Bytes, Int)] =
    Files
      .readAllLines(devnet.resolve("blocks.tsv"))
      .asScala
      .toVector
      .drop(1)
      .filter(_.nonEmpty)
      .map { row =>
        val raw = Bytes.fromHex(row.split('\t')(4)).fold(e => fail(e.message), identity)
        Block
          .decode(raw, setup.geometry.byron.epochSlots)
          .fold(e => fail(e.message), identity) match
          case b: Block.Shelley  => (b.header, raw, b.transactions.size)
          case b: Block.Dijkstra => (b.header, raw, b.block.transactions.size)
          case other             => fail(s"a Byron block: $other")
      }

  private def applied(
      rules: BlockRules[IO, MirrorState],
      state: MirrorState,
      header: Header,
      raw: Bytes
  ): IO[Either[NodeError, MirrorState]] =
    Handle
      .allow[NodeError](rules(state, header, raw).map(_.asRight[NodeError]))
      .rescue(e => IO.pure(Left(e)))

  /** What is told while `build` 's chain selection applies the devnet's chain, its last block once
    * more after itself, where it is refused.
    */
  private def told(build: ReferenceBuild): IO[Vector[FollowerEvent]] =
    for
      seen <- Ref[IO].of(Vector.empty[FollowerEvent])
      rules = AppliedBlockTotals.traced[IO](
        build,
        new MirrorRules[IO](
          setup.praos,
          setup.globals,
          setup.byronRules,
          setup.handOver,
          setup.byronHistory,
          xyz.kd5ujc.scarab.plutus.PlutusBackend.default
        ),
        e => seen.update(_ :+ e)
      )
      last <- chain.foldLeftM(setup.mirrorStart) { case (state, (header, raw, _)) =>
        applied(rules, state, header, raw).map(_.fold(e => fail(e.message), identity))
      }
      (header, raw, _) = chain.last
      again <- applied(rules, last, header, raw)
      _ = assert(again.isLeft, "the last block applies once")
      events <- seen.get
    yield events

  test("the Leios build tells each applied block's totals, and nothing of a refused one") {
    told(ReferenceBuild.Leios).map { events =>
      val seen = events.map {
        case FollowerEvent.AppliedBlockTotals(block, totals) => block -> totals.txs
        case other                                           => fail(s"not totals: $other")
      }
      assertEquals(
        seen,
        chain.map((header, _, txs) => header.point -> Word64.fromUnsigned(txs.toLong))
      )
      assert(chain.exists((h, _, txs) => h.era == Era.Dijkstra && txs > 0))
    }
  }

  test("the release builds have no such trace") {
    List(ReferenceBuild.Release11_1, ReferenceBuild.Release11_2)
      .traverse_(told(_).map(assertEquals(_, Vector.empty)))
  }
