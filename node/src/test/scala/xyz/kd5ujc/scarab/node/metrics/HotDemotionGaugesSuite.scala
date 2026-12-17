// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.metrics

import cats.effect.IO
import cats.syntax.all.*
import com.comcast.ip4s.SocketAddress
import munit.CatsEffectSuite
import xyz.kd5ujc.scarab.network.selection.{Temperature, Trace}
import xyz.kd5ujc.scarab.node.{Output, PeerNetwork}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** The gauges of a hot demotion, against `hotDemotionMetrics` of ouroboros-network f4bf3dd0
  * (`ouroboros-network/tracing/Ouroboros/Network/Tracing/PeerSelection/Governor/TracePeerSelection.hs`
  * 771-866), each case worked by hand from its definitions.
  */
class HotDemotionGaugesSuite extends CatsEffectSuite:
  private val u = HotDemotionGauges.Undefined

  test("the values of a decision, in the reference's order"):
    // scored 0 (none), 0, 10, 20, 30, 40; demoted a (none) and d (20); retained 0, 10, 30, 40
    val scores = Map(
      "a" -> None,
      "b" -> Some(0L),
      "c" -> Some(10L),
      "d" -> Some(20L),
      "e" -> Some(30L),
      "f" -> Some(40L)
    )
    // retained sorted 0, 10, 30, 40: Gini numerator -3*0 - 1*10 + 1*30 + 3*40 = 140, over
    // 4 * 80, 437.5 per mille, rounded half to even to 438; top 2 of 100: 70, 700 per mille
    assertEquals(
      HotDemotionGauges.values(Set("a", "d"), scores),
      List(20L, 0L, 10L, 40L, 1L, 100L, 6L, 438L, 700L)
    )

  test("an undefined statistic is -1, the Gini coefficient of an all-zero set 0"):
    // every peer demoted: nothing retained
    assertEquals(
      HotDemotionGauges.values(Set("a", "b"), Map("a" -> Some(5L), "b" -> Some(7L))),
      List(7L, u, u, u, 0L, 12L, 2L, u, 1000L)
    )
    // nothing scored: the top share is undefined, the retained all zero
    assertEquals(
      HotDemotionGauges.values(Set("a"), Map("a" -> None, "b" -> None, "c" -> Some(0L))),
      List(0L, 0L, 0L, 0L, 2L, 0L, 3L, 0L, u)
    )
    // no peer demoted
    assertEquals(
      HotDemotionGauges.values(Set.empty[String], Map("a" -> Some(3L))),
      List(u, 3L, 3L, 3L, 0L, 3L, 1L, 0L, u)
    )

  test("the median is the lower one, and a half per mille rounds to even, as Haskell's round"):
    // retained 1, 2, 3, 4: lower median 2
    assertEquals(
      HotDemotionGauges.values(
        Set.empty[String],
        Map("a" -> Some(1L), "b" -> Some(2L), "c" -> Some(3L), "d" -> Some(4L))
      )(2),
      2L
    )
    // the share of the top one of a and b, b the higher: 1000 b / (a + b); of 1 and 7, 875; of 3
    // and 13, 812.5, rounded to 812; of 1 and 15, 937.5, rounded to 938
    def share(a: Long, b: Long) =
      HotDemotionGauges.values(Set("a"), Map("a" -> Some(a), "b" -> Some(b)))(8)
    assertEquals(List(share(1, 7), share(3, 13), share(1, 15)), List(875L, 812L, 938L))

  private val peers: List[PeerNetwork.Addr] =
    List("10.0.0.1", "10.0.0.2", "10.0.0.3").flatMap(a => SocketAddress.fromString(s"$a:3001"))
  private val scored = peers.zip(List(Some(5L), None, Some(9L))).toMap

  private def gauges(rule: HotDemotionGauges.Rule, trace: Trace[PeerNetwork.Addr]) =
    for
      metrics <- Metrics.create[IO](Catalogue.registered)
      measured <- EventMetrics.create[IO](rule)(using summon, metrics)
      before <- metrics.snapshot
      _ <- measured.peerSelection(Output.Traced(trace))
      after <- metrics.snapshot
    yield
      def set(s: Snapshot) =
        HotDemotionGauges.all.flatMap(g =>
          s.families.get(g.name).collect { case f: Family.Gauge =>
            g.name.value -> f.series.values.toList
          }
        )
      (set(before), set(after))

  private def demotion(from: Temperature, local: Boolean): Trace[PeerNetwork.Addr] =
    Trace.Demote(from, peers.take(1), local, 2, 3, scored)

  test(
    "under the 11.2 build a hot demotion sets its family's nine gauges, registered when first set"
  ):
    gauges(HotDemotionGauges.Rule.of(ReferenceBuild.Release11_2), demotion(Temperature.Hot, false))
      .map { (before, after) =>
        assertEquals(before, Nil)
        assertEquals(
          after,
          HotDemotionGauges.hot.all
            .map(_.name.value)
            // demoted the one scored 5; retained 0 (no score) and 9: Gini 9000 / 18 = 500, and the
            // top one's share of 14, 9000 / 14, rounded to 643
            .zip(List(5L, 0L, 0L, 9L, 1L, 14L, 3L, 500L, 643L).map(n => List(n.toDouble)))
        )
      }

  test("a big ledger hot demotion sets the bigLedger family"):
    gauges(
      HotDemotionGauges.Rule.Exported,
      Trace.DemoteBigLedger(Temperature.Hot, peers.take(1), 2, 3, scored)
    ).map((_, after) =>
      assertEquals(after.map(_._1), HotDemotionGauges.bigLedger.all.map(_.name.value))
    )

  test("no gauge for a local roots' demotion, a warm one, or under the 11.1 and Leios builds"):
    List(
      gauges(HotDemotionGauges.Rule.Exported, demotion(Temperature.Hot, local = true)),
      gauges(HotDemotionGauges.Rule.Exported, demotion(Temperature.Warm, local = false)),
      gauges(
        HotDemotionGauges.Rule.of(ReferenceBuild.Release11_1),
        demotion(Temperature.Hot, false)
      ),
      gauges(HotDemotionGauges.Rule.of(ReferenceBuild.Leios), demotion(Temperature.Hot, false))
    ).sequence.map(results => assertEquals(results, List.fill(4)((Nil, Nil))))
