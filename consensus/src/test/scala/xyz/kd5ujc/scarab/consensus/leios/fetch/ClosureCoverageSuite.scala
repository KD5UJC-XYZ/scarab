// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios.fetch

import munit.ScalaCheckSuite
import org.scalacheck.{Gen, Prop}
import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.consensus.leios.BytesSize
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word32, Word64}

import FetchConfigSuite.bytes

/** `Test/Consensus/Leios/LeiosFetch/Coverage.hs` of ouroboros-consensus ee9649b0, and the sums at
  * their limits.
  */
class ClosureCoverageSuite extends ScalaCheckSuite:
  import ClosureCompletion.{Fetched, Forged}

  private def size(n: Long): Word64 = Word64.fromUnsigned(n)
  private def stored(sizes: (Int, Long)*): SortedMap[Int, BytesSize] =
    SortedMap.from(sizes.map((offset, n) => offset -> bytes(n)))

  private def summary(
      total: Long,
      local: Long,
      network: Long,
      transactions: Int,
      missing: Option[Long],
      completion: ClosureCompletion
  ): ClosureSummary =
    ClosureSummary(
      size(total),
      size(local),
      size(network),
      transactions,
      missing.map(size),
      completion
    )

  test("local fills and repeated network offsets are disjoint") {
    val second = for
      initial <- ClosureCoverage.begin(size(100), size(40))
      first <- initial.confirm(stored(0 -> 20))
      second <- first.confirm(stored(0 -> 20, 1 -> 40))
    yield second
    val (result, done) = second.flatMap(_.finish(Fetched)).getOrElse(fail("no summary"))
    assertEquals(result, summary(100, 40, 60, 2, Some(60), Fetched))
    assertEquals(done.finish(Fetched), None)
    assertEquals(done.confirm(stored(2 -> 100)), Some(done))
  }

  test("all local includes empty closures") {
    List(0L, 100L).foreach(n =>
      assertEquals(
        ClosureCoverage.begin(size(n), size(n)).flatMap(_.finish(Fetched)).map(_._1),
        Some(summary(n, n, 0, 0, Some(0), Fetched))
      )
    )
  }

  test("forge preserves earlier network evidence without crediting its own bytes") {
    val value = ClosureCoverage.begin(size(100), size(20)).flatMap(_.confirm(stored(0 -> 30)))
    assertEquals(
      value.flatMap(_.finish(Forged)).map(_._1),
      Some(summary(100, 70, 30, 1, Some(80), Forged))
    )
    assertEquals(
      ClosureCoverage.beginForged(size(100)).finish(Forged).map(_._1),
      Some(summary(100, 100, 0, 0, None, Forged))
    )
  }

  test("invalid or unconfirmed origins are not invented") {
    assertEquals(ClosureCoverage.begin(size(50), size(51)), None)
    assertEquals(
      ClosureCoverage.begin(size(50), size(0)).flatMap(_.confirm(stored(0 -> 51))),
      None
    )
  }

  // -1 is the largest `Word64`. The sum passes a `Word32` without wrapping, and wraps a `Word64`.
  test("the sums are Word64s") {
    val largest = Word32.Max.toLong
    val wide = ClosureCoverage.beginForged(size(-1L)).confirm(stored(0 -> largest, 1 -> largest))
    assertEquals(
      wide.flatMap(_.finish(Fetched)).map(_._1),
      Some(summary(-1L, -1L - 2 * largest, 2 * largest, 2, None, Fetched))
    )
    val nearlyAll = ClosureCoverage.Receiving(size(-1L), None, stored(0 -> 0).keySet, size(-10L))
    assertEquals(
      nearlyAll.confirm(stored(1 -> 30)),
      Some(ClosureCoverage.Receiving(size(-1L), None, stored(0 -> 0, 1 -> 0).keySet, size(20L)))
    )
    assertEquals(
      ClosureCoverage.begin(size(-1L), size(0)).flatMap(_.finish(Fetched)).map(_._1),
      Some(summary(-1L, -1L, 0, 0, Some(-1L), Fetched))
    )
  }

  property("the network's share is the first confirmed size of each offset, never over the whole") {
    val replies = Gen.listOf(
      Gen.mapOf(Gen.zip(Gen.choose(0, 12), Gen.choose(0L, 40L)))
    )
    Prop.forAll(Gen.choose(0L, 400L), Gen.choose(0L, 400L), replies) { (total, held, all) =>
      val begun = ClosureCoverage.begin(size(total), size(held))
      assertEquals(begun.isDefined, held <= total)
      val (end, model) = all.foldLeft((begun, Map.empty[Int, Long])) {
        case ((coverage, known), reply) =>
          val merged = reply ++ known
          (coverage.flatMap(_.confirm(stored(reply.toSeq*))), merged)
      }
      begun.foreach { _ =>
        val sum = model.values.sum
        assertEquals(end.isDefined, sum <= total)
        end
          .flatMap(_.finish(Fetched))
          .foreach((result, _) =>
            assertEquals(
              result,
              summary(total, total - sum, sum, model.size, Some(total - held), Fetched)
            )
          )
      }
    }
  }
