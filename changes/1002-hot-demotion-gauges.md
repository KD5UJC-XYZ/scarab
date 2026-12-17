### Added (reference build 11.2, #1002)

- Under `--reference-build 11.2` the node exports the gauges cardano-node 11.2.4 derives from each hot demotion
  decision, `cardano_node_metrics_peerSelection_churn_hot_*_int` for peers that are not local roots and
  `cardano_node_metrics_peerSelection_churn_bigLedger_*_int` for big ledger peers: the scores of the demoted and the
  retained peers, how many peers were eligible or had no score, the Gini coefficient of the retained scores and the
  demoted count's top share, in per-mille. They appear from the first decision. The `11.1` and Leios builds export
  none.
