<!-- SPDX-License-Identifier: Apache-2.0 -->
# W49 egress scheduler observations

The [native observer](../../../../../../scripts/oracle/network-mux/w49-egress/Main.hs) generated
[cases.tsv](cases.tsv) from public, synthetic inputs. It links the original `network-mux`
library at ouroboros-network `7732e7ec55aebe14248b4958fd58050a7d723d71`.
The six concurrent workloads run its STM bucket and timers under IOSim. Each worker makes
its next request immediately after its previous grant. Start offsets break ties between
workers. Direct byte charges create the specified initial debt. The trace records the worker,
simulated time in picoseconds, batch bytes and the source returned by `awaitGrantWaited`.

| Cases | Compared results |
| --- | --- |
| 10 token transitions | Grant or wait, its exact instant, the rounded wake-up, charging on credit, and changing the rate while preserving debt. |
| 21 rank keys | Seeded order within a tier, the rotation boundary, local-root and rest turns, an unranked bearer and a disabled rotation. |
| 6 workloads, 24 grants | Refill after an oversized write, FIFO between local roots, a credited bearer overtaking a rest bearer, floor service during debt, and slice borrowing with and without a queued budget bearer. |
| 18 direction cases | Initiator and responder for nine node-to-node protocol numbers, with the lane and eligibility for the connection's uncharged credit quota recorded separately. |

The rate-change case at 31,250,000 bytes/s found a one-picosecond difference during
the initial replay. The reference converts the remaining time to seconds before
multiplying by the old rate. After correcting the operation order, the Scala replay
matched all 55 rows, including the grant time and source of every batch.

The direction observer compiles the three `laneOf` clauses from Cardano diffusion, linked
to `Network.Mux.directionSplit`. It extracts the uncharged protocol list from the W49
node's actual startup override and its protocol numbers from their definitions.
The [preparer](../../../../../../scripts/oracle/network-mux/w49-egress/prepare.py) checks the
source hashes before projecting those definitions. These observations cover node policy
and bucket scheduling. Socket writability, TCP throughput, selection of live peer ranks
and release-mode dispatch need separate integration tests.

## Reproduce

Use GHC 9.10.3 and cabal-install 3.14.1.1 with clean source trees at the following revisions.
The network package and source-derived policy are Apache-2.0.
[Network source](https://github.com/IntersectMBO/ouroboros-network/tree/7732e7ec55aebe14248b4958fd58050a7d723d71) ·
[Node startup](https://github.com/IntersectMBO/cardano-node/blob/2d43d1c55d653dcdea665f638d24bc5a5349391a/cardano-node/src/Cardano/Node/Run.hs#L1036-L1044) ·
[Consensus protocol numbering](https://github.com/IntersectMBO/ouroboros-consensus/tree/d6856cd1ef9bf303cd73798f5aff6032f555c5d6) ·
[Upstream notice](../../../../../../fixtures/licenses/network-mux-NOTICE)

Pass the three checkout directories and a fresh output directory to the preparer.
The Cabal project retains the pinned network repository's Hackage and CHaP index states and package flags, including the upstream assertions.
Run Cabal in the same filesystem namespace so it can read the source locations in that project.

```sh
python3 scripts/oracle/network-mux/w49-egress/prepare.py \
  --network "$NETWORK_SOURCE" --node "$NODE_SOURCE" \
  --consensus "$CONSENSUS_SOURCE" --output "$ORACLE_BUILD"
(cd "$ORACLE_BUILD" && cabal build exe:egress-oracle)
(cd "$ORACLE_BUILD" && "$(cabal list-bin exe:egress-oracle)") > egress.tsv
cmp egress.tsv network/src/test/resources/upstream/w49-egress/cases.tsv
```

The recorded run used `io-sim` and `io-classes` 1.8.0.1. The builder ran without a
network interface after fetching missing tarballs and verifying their SHA-256 values
against the secure Cabal plan. Two executions produced the same
[fixture digest](cases.tsv.manifest.json). Build-plan and executable digests identify
the recorded build and can vary with the local package store and source locations.
