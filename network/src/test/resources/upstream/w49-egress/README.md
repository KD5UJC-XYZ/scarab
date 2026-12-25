<!-- SPDX-License-Identifier: Apache-2.0 -->
# W49 egress scheduler observations

The [native observer](../../../../../../scripts/oracle/network-mux/w49-egress/Main.hs) generated
[cases.tsv](cases.tsv) from public, synthetic inputs. It links the original `network-mux`
library at ouroboros-network `7732e7ec55aebe14248b4958fd58050a7d723d71`.
The six workloads run its STM bucket and timers under IOSim. Four use two bearers and two use one.
All six disable rotation. The 21 rank-key cases test rotation separately. Each worker makes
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
source hashes before projecting those definitions. The IOSim traces cover node policy and bucket scheduling.

## The floor of rc-2026w51

ouroboros-network `b658ab887dc2f852b71521b53a3aa92d2c8ff3b6` lets a class of the floor that was
idle come back up to one capacity behind the latest grant. The
[floor observer](../../../../../../scripts/oracle/network-mux/w49-egress/FloorCases.hs) runs that
revision's complete `Egress/Floor.hs` on 24 generated workloads of 40 grants, with banks of 0, 1,
65,536 and 262,144 bytes, and records each pick and the virtual time after it. Only the tier
definitions it imports are cut out of `Mux/Types.hs`, verbatim.
[Its preparer](../../../../../../scripts/oracle/network-mux/w49-egress/floor.py) checks both source
hashes and says how to build it with GHC 9.10.3 and `containers` alone.
[Native results](floor-w51.tsv) · [Input hashes](floor-w51.tsv.manifest.json)

The workloads of `cases.tsv`, recorded at `7732e7ec`, have no class that returns from being idle.

## Pool credit, eligibility and reindexing

The [pool-rule observer](../../../../../../scripts/oracle/network-mux/w49-egress/PoolRule.hs) compiled
the original W49 `PoolAllowances.hs` and `RelayAccessPoint.hs` alongside `network-mux`.
The 16 native rows include all 18 combinations of standing, connection credit and pool credit,
the 887-second connection lock, a reconnect, shared credit, and the free quota across KeepAlive
and LeiosNotify. One pool initially earned 150 bytes of credit. After the free 200,000-byte
burst and a second's 5,000-byte refill, the next mixed batch left the pool one byte of credit.
A final one-byte write moved both of that pool's bearers from tier 2 to tier 4. Reordering
the pools retained both credit buckets. [Native results](pool-rule.tsv) · [Input and build hashes](pool-rule.tsv.manifest.json)

The final two cases run native `awaitGrantCharged` against a ten-byte batch and a bearer
moving from pool A to pool B. Granting before the reindex exhausted A and left B at tier 2.
Reindexing before the grant exhausted B and left A at tier 2. The Scala replay checks both
serializations. A separate deterministic test suspends a Scala grant after reading the rank
and checks that a concurrent reindex waits for the charge. The observer supplies standing
and pool addresses as inputs. Producing those inputs from a live governor and DNS resolver
has separate Scala tests and remains outside this native comparison.
[Native rule](https://github.com/IntersectMBO/ouroboros-network/blob/7732e7ec55aebe14248b4958fd58050a7d723d71/ouroboros-network/lib/Ouroboros/Network/Diffusion/PoolAllowances.hs#L259-L356)

## Fresh bytes

The W49 scheduler refills pool allowances from two sources. A fresh adopted header credits the
block-fetch size estimate plus the advertised EB size. A newly held EB body credits the sum of
the transaction sizes it declares, even if its transactions have yet to arrive. Both stop
contributing after 20 seconds from the slot onset. A local forge always qualifies and a
certificate alone supplies no onset. Startup and same-slot forks add no historical block credit.
[Reference definitions](https://github.com/IntersectMBO/ouroboros-consensus/blob/d6856cd1ef9bf303cd73798f5aff6032f555c5d6/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Leios/FreshBytes.hs#L49-L147)

The observer checks the complete source hashes of `FreshBytes.hs` and `Acquisitions.hs` and
compiles their original decision functions with the pinned build's slotting and strict-container
packages. With GHC 9.10.3 and those packages exposed, reproduce the two rows with

```sh
python3 scripts/oracle/network-mux/w49-egress/fresh.py "$CONSENSUS_SOURCE" > FreshObserver.hs
runghc FreshObserver.hs
```

| Observation | Native bytes in test order |
| --- | --- |
| Adopt a fragment crossing the 20-second boundary, switch fork at the same slot, roll back, extend, then adopt stale work | 50, 50, 50, 90, 90 cumulative |
| Forge, fetch without onset, fetch at exactly 20 seconds, fetch one nanosecond later, fetch with a future onset | 33, 0, 33, 0, 33 per acquisition |

Scarab replays both rows. Local integration tests separately drive a selected chain, a durable
fetched body awaiting transactions and a durable local forge. Both implementations identify
a fresh-byte acquisition by EB point. Scarab's fetch planner still tracks jobs by EB hash,
so a repeated announcement of the same body in another slot can suppress a new network fetch.
The comparative timing of that workload has no end-to-end measurement.
[Scala replay](../../../../../../node/src/test/scala/xyz/kd5ujc/scarab/node/W49FreshBytesSuite.scala) ·
[Native fetch decisions](https://github.com/IntersectMBO/ouroboros-consensus/blob/d6856cd1ef9bf303cd73798f5aff6032f555c5d6/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/LeiosFetch/Decision.hs#L353-L435)

## Socket readiness and batching on Musashi

The W49 node defaults to `EgressBudgetMbps = 250` and `EgressPollInterval = 0` seconds.
The Musashi respin configuration (SHA-256 `b5ed14be3a7347a52c8e509bd9a75601c404826807e7537090d7b7bee5c31457`)
explicitly sets the same budget and inherits the interval. A positive budget enables scheduling.
For node-to-node connections, the reference clamps a configured interval to 0–200 ms. After a
batch finishes with its lane queue empty, it waits out any remaining interval measured from the
start of the batch attempt. The default therefore inserts zero idle time.
[Node defaults](https://github.com/IntersectMBO/cardano-node/blob/2d43d1c55d653dcdea665f638d24bc5a5349391a/cardano-node/src/Cardano/Node/Configuration/POM.hs#L821-L823) ·
[Diffusion defaults](https://github.com/IntersectMBO/ouroboros-network/blob/7732e7ec55aebe14248b4958fd58050a7d723d71/ouroboros-network/lib/Ouroboros/Network/Diffusion/Configuration.hs#L119-L140) ·
[Bearer selection](https://github.com/IntersectMBO/ouroboros-network/blob/7732e7ec55aebe14248b4958fd58050a7d723d71/ouroboros-network/lib/Ouroboros/Network/Diffusion.hs#L1062-L1080) ·
[Batch completion](https://github.com/IntersectMBO/ouroboros-network/blob/7732e7ec55aebe14248b4958fd58050a7d723d71/network-mux/src/Network/Mux/Egress.hs#L404-L471)

With scheduling enabled, W49 requests `TCP_NOTSENT_LOWAT = 131072` bytes (128 KiB) on each
Linux and macOS TCP bearer. The option limits unsent data queued in the kernel and affects
when a stalled socket reports writable. The reference continues on an OS refusal. A fresh Linux
socket on the test host accepted the reference setting and returned 131072 on readback.
[Reference socket implementation](https://github.com/IntersectMBO/ouroboros-network/blob/7732e7ec55aebe14248b4958fd58050a7d723d71/network-mux/src/Network/Mux/Bearer.hs#L89-L125)

**[Approved W49 transport deviation](../../../../../../docs/decisions/networking-and-local-clients.md).** Scarab uses NIO `OP_WRITE` with the platform's send-queue threshold.
On the repository's Linux Temurin 25.0.4.1+1 build, `SocketChannel.open(INET).supportedOptions()`
omits `TCP_NOTSENT_LOWAT`. The channel exposes no public file descriptor that a foreign-function
call could pass to `setsockopt`. A stalled peer may therefore consume more grants before its
socket stops reporting writable. The loopback test observes a real non-writable socket receiving
zero grants while a second peer receives a grant and transfers its frame. It then verifies
that draining the first peer permits its frame through. The byte count at which the two
implementations first report backpressure remains unverified.
[Loopback suite](../../../scala/xyz/kd5ujc/scarab/network/W49EgressTcpSuite.scala)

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


To reproduce the pool-allowance rows, prepare a fresh directory with the same three sources.
The additional flag copies the two complete modules after checking their SHA-256 digests.

```sh
python3 scripts/oracle/network-mux/w49-egress/prepare.py --pool-rule \
  --network "$NETWORK_SOURCE" --node "$NODE_SOURCE" \
  --consensus "$CONSENSUS_SOURCE" --output "$POOL_BUILD"
(cd "$POOL_BUILD" && cabal build exe:pool-rule-oracle)
(cd "$POOL_BUILD" && "$(cabal list-bin exe:pool-rule-oracle)") > pool-rule.tsv
cmp pool-rule.tsv network/src/test/resources/upstream/w49-egress/pool-rule.tsv
```
