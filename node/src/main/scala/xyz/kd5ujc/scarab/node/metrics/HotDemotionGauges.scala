// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.metrics

import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** The gauges of a hot demotion decision, which cardano-node 11.2.4 derives from the scores of the
  * peers available to demote and the set picked (`hotDemotionMetrics`, ouroboros-network f4bf3dd0
  * `ouroboros-network/tracing/Ouroboros/Network/Tracing/PeerSelection/Governor/TracePeerSelection.hs`
  * 771-866), set on each `TraceDemoteHotPeers` under `peerSelection.churn.hot.` and on each
  * `TraceDemoteHotBigLedgerPeers` under `peerSelection.churn.bigLedger.` (`asMetrics` 397-400).
  * Each is an `IntM`, so its name is the one the `PrometheusSimple suffix` backend gives such a
  * metric: the prefix `cardano_node_metrics_`, the dots as underscores and the suffix `_int`. The
  * help is the reference's documentation of each (`hotDemotionMetricsDoc` 868-904).
  */
object HotDemotionGauges:

  /** Whether `build`'s network sets the gauges (REF-9). */
  enum Rule derives CanEqual:
    /** No gauge: ouroboros-network c45735a5, which cardano-node 11.1.3 links, has none. */
    case Unexported

    /** Every gauge of a family set on each of its decisions. */
    case Exported

  object Rule:
    /** The rule of `build` 's network: 11.2.4's ouroboros-network f4bf3dd0 sets the gauges,
      * 11.1.3's c45735a5 has none. The Leios build's reference sets them too (rc-2026w49's 7732e7ec
      * has 307f92b9), but Scarab's Leios network mirrors 11.1.3's here, a gap of its re-pin
      * (#1573).
      */
    def of(build: ReferenceBuild): Rule = build match
      case ReferenceBuild.Release11_1 => Unexported
      case ReferenceBuild.Release11_2 => Exported
      case ReferenceBuild.Release12_0 => Exported
      case ReferenceBuild.Leios       => Unexported

  /** The nine gauges of one kind of hot demotion, in the order the reference lists them. */
  final case class Family(
      demotedTopScore: GaugeDef[Unit],
      retainedBottomScore: GaugeDef[Unit],
      retainedMedianScore: GaugeDef[Unit],
      retainedTopScore: GaugeDef[Unit],
      zeroScorers: GaugeDef[Unit],
      scoreSum: GaugeDef[Unit],
      eligiblePeers: GaugeDef[Unit],
      retainedGiniPermille: GaugeDef[Unit],
      topDSharePermille: GaugeDef[Unit]
  ):
    def all: List[GaugeDef[Unit]] =
      List(
        demotedTopScore,
        retainedBottomScore,
        retainedMedianScore,
        retainedTopScore,
        zeroScorers,
        scoreSum,
        eligiblePeers,
        retainedGiniPermille,
        topDSharePermille
      )

    /** Each gauge with its value for a decision that demoted `demoted` among the peers `scores`
      * holds, as `hotDemotionMetrics` computes it: every gauge, so that a decision refreshes them
      * all.
      */
    def values[A](demoted: Set[A], scores: Map[A, Option[Long]]): List[(GaugeDef[Unit], Long)] =
      all.zip(HotDemotionGauges.values(demoted, scores))

  /** A statistic with no value: no score or per-mille value can be negative. */
  val Undefined: Long = -1L

  /** The nine values of `hotDemotionMetrics`, in its order. A peer without a score counts as 0, as
    * the policy ranks it; an order statistic of an empty set, the top share when no peer was
    * demoted or none had a score, and the Gini coefficient when no peer stayed hot are
    * [[Undefined]].
    */
  def values[A](demoted: Set[A], scores: Map[A, Option[Long]]): List[Long] =
    val scored = scores.view.mapValues(_.getOrElse(0L)).toMap
    val (demotedScores, retainedScores) = scored.partition((peer, _) => demoted(peer))
    val retained = retainedScores.values.toList
    List(
      demotedScores.values.maxOption.getOrElse(Undefined),
      retained.minOption.getOrElse(Undefined),
      lowerMedian(retained).getOrElse(Undefined),
      retained.maxOption.getOrElse(Undefined),
      scores.count((_, score) => score.isEmpty).toLong,
      scored.values.sum,
      scores.size.toLong,
      giniPermille(retained),
      topSharePermille(demoted.size, scored.values.toList)
    )

  /** The lower median: of an even count, the smaller of the two middle values. */
  private def lowerMedian(xs: List[Long]): Option[Long] =
    xs.sorted.lift((xs.size - 1) / 2)

  /** The Gini coefficient in per-mille, by the sorted-order formula, in the reference's `Double`
    * arithmetic and rounded half to even as its `round`; 0 for an all-zero set.
    */
  private def giniPermille(xs: List[Long]): Long =
    val n = xs.size
    val total = xs.sum.toDouble
    if xs.isEmpty then Undefined
    else if total == 0 then 0L
    else
      val num = xs.sorted.zipWithIndex.foldLeft(0.0) { case (acc, (x, at)) =>
        acc + ((2L * (at + 1) - n - 1) * x).toDouble
      }
      math.rint(1000 * num / (n.toDouble * total)).toLong

  /** The share in per-mille of the total held by the `d` highest values, rounded as the reference
    * rounds.
    */
  private def topSharePermille(d: Int, xs: List[Long]): Long =
    val total = xs.sum.toDouble
    if d <= 0 || xs.isEmpty || total == 0 then Undefined
    else math.rint(1000 * xs.sortBy(-_).take(d).sum.toDouble / total).toLong

  /** The nine gauges of a family, named in the reference's order and described for the peers `what`
    * names.
    */
  private def family(what: String)(
      demotedTopScore: MetricName,
      retainedBottomScore: MetricName,
      retainedMedianScore: MetricName,
      retainedTopScore: MetricName,
      zeroScorers: MetricName,
      scoreSum: MetricName,
      eligiblePeers: MetricName,
      retainedGiniPermille: MetricName,
      topDSharePermille: MetricName
  ): Family =
    Family(
      GaugeDef(
        demotedTopScore,
        s"highest demotion score among the $what demoted to warm; the score a peer had to beat to stay hot; -1 when no peer was demoted"
      ),
      GaugeDef(
        retainedBottomScore,
        s"lowest demotion score among the $what which stayed hot; -1 when none stayed hot"
      ),
      GaugeDef(
        retainedMedianScore,
        s"median demotion score among the $what which stayed hot; -1 when none stayed hot"
      ),
      GaugeDef(
        retainedTopScore,
        s"highest demotion score among the $what which stayed hot; the incumbent an attacker would have to out-score; -1 when none stayed hot"
      ),
      GaugeDef(zeroScorers, s"number of $what without any demotion score"),
      GaugeDef(scoreSum, s"sum of the demotion scores of all $what"),
      GaugeDef(eligiblePeers, s"number of $what which were available to demote"),
      GaugeDef(
        retainedGiniPermille,
        s"Gini coefficient, in per-mille, of the demotion scores of the $what which stayed hot; 0 when they are all equal, -1 when none stayed hot"
      ),
      GaugeDef(
        topDSharePermille,
        s"share, in per-mille, of all demotion scores held by as many of the strongest $what as were demoted; -1 when no peer was demoted or no peer had a score"
      )
    )

  /** The gauges of `TraceDemoteHotPeers`. */
  val hot: Family = family("hot peers")(
    MetricName("cardano_node_metrics_peerSelection_churn_hot_demotedTopScore_int"),
    MetricName("cardano_node_metrics_peerSelection_churn_hot_retainedBottomScore_int"),
    MetricName("cardano_node_metrics_peerSelection_churn_hot_retainedMedianScore_int"),
    MetricName("cardano_node_metrics_peerSelection_churn_hot_retainedTopScore_int"),
    MetricName("cardano_node_metrics_peerSelection_churn_hot_zeroScorers_int"),
    MetricName("cardano_node_metrics_peerSelection_churn_hot_scoreSum_int"),
    MetricName("cardano_node_metrics_peerSelection_churn_hot_eligiblePeers_int"),
    MetricName("cardano_node_metrics_peerSelection_churn_hot_retainedGiniPermille_int"),
    MetricName("cardano_node_metrics_peerSelection_churn_hot_topDSharePermille_int")
  )

  /** The gauges of `TraceDemoteHotBigLedgerPeers`. */
  val bigLedger: Family = family("hot big ledger peers")(
    MetricName("cardano_node_metrics_peerSelection_churn_bigLedger_demotedTopScore_int"),
    MetricName("cardano_node_metrics_peerSelection_churn_bigLedger_retainedBottomScore_int"),
    MetricName("cardano_node_metrics_peerSelection_churn_bigLedger_retainedMedianScore_int"),
    MetricName("cardano_node_metrics_peerSelection_churn_bigLedger_retainedTopScore_int"),
    MetricName("cardano_node_metrics_peerSelection_churn_bigLedger_zeroScorers_int"),
    MetricName("cardano_node_metrics_peerSelection_churn_bigLedger_scoreSum_int"),
    MetricName("cardano_node_metrics_peerSelection_churn_bigLedger_eligiblePeers_int"),
    MetricName("cardano_node_metrics_peerSelection_churn_bigLedger_retainedGiniPermille_int"),
    MetricName("cardano_node_metrics_peerSelection_churn_bigLedger_topDSharePermille_int")
  )

  /** Every gauge, the hot peers' first. */
  val all: List[GaugeDef[Unit]] = hot.all ++ bigLedger.all
