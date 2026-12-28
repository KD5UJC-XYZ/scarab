# Migration throughput at quantum-dingo's limits: post-quantum migration transactions per block, and outputs per hour

**Status: draft.** The block-limit arithmetic covers every migration route of the earlier reports; four routes were measured on a local network of three Dingo and two Scarab nodes with quantum-dingo's block and transaction limits, on 2026-12-28. Nothing was sent to quantum-dingo for this report. This is an unaudited prototype, run with test funds.

On a migration day, holders move their outputs under post-quantum keys. For each migration route built in the earlier reports, this report asks:
- how many of its transactions fit one block, and which limit binds: body bytes, block memory or block steps;
- how many outputs (or accounts) one block then migrates;
- whether Dingo and Scarab, forging from full mempools, fill blocks to that limit.

It then gives a labelled projection of the time to migrate N outputs, for quantum-dingo's parameters and for mainnet's.

Every number is labelled: **measured** (read from a transaction, a block or a log), **computed** (arithmetic shown, from measured inputs) or **projected** (a formula applied beyond what was run).

## Results

Computed at quantum-dingo's limits (262,144 B of block body, 65,536 B per transaction, block units 62,000,000 memory and 40,000,000,000 steps), except the last column. "Reference rule" and "ledger rule" are the two ways a block is filled, described under [How a block is filled](#how-a-block-is-filled).

| Route | Transaction (sizeTxF) | Units declared per transaction (mem / steps) | Binding limit | Transactions per block | Outputs per block | Local network (measured) |
|---|---|---|---|---|---|---|
| Native ML-DSA-44 sweep: one key witness, many inputs of that key, one output | 3,810 B + 36-38 B per input | - | body bytes | 4 | 6,470-6,829 (reference rule), 6,496-6,856 (ledger rule) | 28 of 28 blocks: 4 sweeps, 6,400 outputs |
| Native ML-DSA-65 sweep | 5,339 B + 36-38 B per input | - | body bytes | 4 | 6,309-6,659; 6,336-6,688 | 2 sweeps of 1,500 inputs, in a Dingo block |
| Native ML-DSA-87 sweep | 7,297 B + 36-38 B per input | - | body bytes | 4 | 6,103-6,442; 6,128-6,468 | 2 sweeps of 1,500 inputs, in the same Dingo block |
| Native SLH-DSA-SHA2-128s sweep | 7,965 B + 36-38 B per input | - | body bytes | 4 | 6,032-6,367; 6,059-6,396 | 25 of 25 blocks: 4 sweeps, 6,000 outputs |
| Native FN-DSA-512 sweep | 1,641 B + 36-38 B per input | - | body bytes | 4 | 6,698-7,070; 6,724-7,096 | 2 sweeps of 1,500 inputs, in a Scarab block |
| Classical guard to post-quantum: Ed25519 script guard spend, one script input ([2026-12-23](../2026-12-23-pq-guard-migration/README.md), stage 0) | 4,954 B (865 B script in the witness set) | 86,000 / 137,000,000 | body bytes | 52 | 52 | not run |
| SLH-DSA-SHA2-128s script guard spend (2026-12-23, stage 1) | 14,690 B | 8,929,000 / 3,907,000,000 | block memory | 6 | 6 | not run |
| ML-DSA-44 script guard, one transaction, the record verifier ([2026-12-24](../2026-12-24-pq-mldsa-guard/README.md), 2026-12-28 section) | 6,558 B; vault 11,145 B by reference | 14,700,000 / 8,600,000,000 | memory and steps | 4 | 4 | not run |
| ML-DSA-44 script guard, one transaction, A1 (2026-12-24) | 6,558 B; vault 11,128 B by reference | 12,600,000 / 7,600,000,000 | memory | 4 (5 if declared at the units used) | 4 | not run |
| Split ML-DSA-44 spend ([2026-12-25](../2026-12-25-pq-mldsa-split/README.md)) | 6,558-6,590 B; vault 7,651 B by reference | 6,000,000-6,100,000 / 4,000,000,000 | memory and steps | 10 | 10 | 58 of 58 blocks: 10 spends, 60,000,000 / 40,000,000,000 declared |
| Split ML-DSA-65 spend (2026-12-25) | 7,593 B; vault 6,255 B by reference | 10,200,000 / 6,900,000,000 | steps | 5 | 5 | not run |
| Whole account in one transaction ([2026-12-28](../2026-12-28-pq-account-migration/README.md), C2) | 13,584 B | 217,250 / 701,572,615 | body bytes | 19 | 19 accounts | not run |
| Whole account in two transactions (2026-12-28, C1: m1 16,633 B, m2 9,482 B) | 26,115 B per account | 216,442 / 612,666,831 per account | body bytes | 9 pairs (reference rule), 10 (ledger rule) | 9-10 accounts | not run |

- **Sizes and units.** Each size is sizeTxF, the transaction's CBOR without the block's validity flag; it counts key objects and signature objects with their CBOR framing. "Witness" sizes below count a key object plus a signature object without framing, as in the earlier reports: ML-DSA-44 3,740 B, ML-DSA-65 5,269 B, ML-DSA-87 7,227 B, SLH-DSA-SHA2-128s 7,896 B, FN-DSA-512 1,571 B. The script routes' sizes and units are the earlier reports' public transactions; C2 is their local-network transaction, and its declared units are the units used times 1.03, the builder's margin on m1 (52,919 / 51,377), since that report lists only the units used.
- **The sweep rows.** A sweep's size is a fixed part w per algorithm (measured; the witness, the body's other fields and the one output) plus each input's encoding: 36 B when the spent output's index is below 24, 37 B up to 255, 38 B above. The first figure of each range is for inputs at 38 B, the second at 36 B. The local population's inputs were 82.9% at 38 B, 15.5% at 37 B and 1.6% at 36 B, because it came from 1,500-output transactions.
- **Binding limits.** A sweep is bound by body bytes: four sweeps of about 64 KB fill a body. Script spends are bound by units, because the declared units count against the block's limit. Account migrations are bound by bytes. The 1 MiB per-block limit on reference-script bytes is not reached by any route (10 split spends reference 76,510 B).
- **Measured.** In every block of windows W1 to W3, both implementations forged the computed number of transactions: [Local network](#local-network).

## The parameters and their sources

| | quantum-dingo | mainnet |
|---|---|---|
| maxBlockBodySize | 262,144 B | 90,112 B |
| maxTxSize | 65,536 B | 16,384 B |
| maxBlockExUnits (mem / steps) | 62,000,000 / 40,000,000,000 | 72,000,000 / 20,000,000,000 |
| maxTxExUnits (mem / steps) | 16,500,000 / 10,000,000,000 (14,000,000 memory at genesis) | 16,500,000 / 10,000,000,000 |
| activeSlotsCoeff, slotLength | 0.05, 1 s | 0.05, 1 s |
| Native post-quantum key witnesses | yes, from genesis | no |
| Source | genesis files (`shelley-`, `alonzo-`, `conway-`, `dijkstra-genesis.json`); the memory limit 16,500,000 since its enactment in epoch 10 ([2026-12-24 report](../2026-12-24-pq-mldsa-guard/README.md), last section) | Koios `epoch_params` for epoch 676 and `genesis`, read 2026-12-28 (protocol 11) |

quantum-dingo's live parameters were not read for this report. Its other parameters used here are minFeeA 44, minFeeB 155,381, minFeeRefScriptCostPerByte 15 and maxRefScriptSizePerBlock 1,048,576 B.

## How a block is filled

Read in the code; the figures are checked against the measured blocks below.

- **The ledger's limit.** A Dijkstra block body is the array `[transactions, null, null]`, and a header's body size may not exceed maxBlockBodySize (S `node/src/main/scala/xyz/kd5ujc/scarab/node/HeaderValidation.scala:216-226` at e519af4bb). With k transactions the body is 3 B + the array's header (1 B below 24 transactions, 2 B below 256) + the sum of (sizeTxF + 1). Measured: four sweeps of sizeTxF 64,330 B made a body of 3 + 1 + 4 × 64,331 = 257,328 B.
- **The ledger rule.** Dingo 14accd2's forger encodes the candidate body and stops before the first transaction that would take it past maxBlockBodySize (`ledger/forging/builder.go:1137-1169`). It skips a transaction whose declared units would take the block past maxBlockExUnits and tries the next (`:1084-1104`).
- **The reference rule.** Scarab's forger measures a block as the reference's mempool does: maxBlockBodySize − 1,024 B (261,120 B here), each transaction counting sizeTxF + 4 B, with the block's units and its reference-script bytes as further dimensions (S `node/src/main/scala/xyz/kd5ujc/scarab/node/mempool/Capacity.scala:27-45`, citing ouroboros-consensus `txInBlockSize` and `blockCapacityConwayMeasure`; the reference itself was not re-read for this report). Mainnet's producers run the reference node, so mainnet figures use this rule.
- **Units.** A block's units are the sum of its transactions' declared redeemer units, not the units used (S `ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/era/rules/Bbody.scala:237-249`, `validateExUnits`).
- **Mempools.** Scarab's mempool holds two blocks' worth on every dimension (522,240 B, 124,000,000 memory, 80,000,000,000 steps; LocalTxMonitor reported the byte capacity). Dingo's holds 1,048,576 B in Praos mode (`internal/config/config.go:165`). Measured from its log, it charges a transaction's CBOR plus its outputs' bytes again: a 62,309-byte fan-out of 1,500 outputs counted 120,809 B, a sweep with one output 39 B more than its CBOR.

## The arithmetic (computed)

### Native sweeps

- **The fixed part w.** w = sizeTxF at 1,500 inputs − the 1,500 inputs' bytes (24 × 36 + 232 × 37 + 1,244 × 38 = 56,720 B). ML-DSA-44: 60,530 − 56,720 = 3,810 B. ML-DSA-65 5,339 B, ML-DSA-87 7,297 B, SLH-DSA 7,965 B, FN-DSA 1,641 B.
- **The model.** sizeTxF = w + the sum of the inputs' bytes. Sweeps built at the computed per-transaction maximum (1,624 ML-DSA-44 inputs, 1,584 ML-DSA-65, 1,532 ML-DSA-87, 1,515 SLH-DSA, 1,681 FN-DSA, the inputs past 1,500 at 36-37 B) came out at the predicted size to the byte (`measurements/calibration.tsv`).
- **Per transaction.** At most floor((65,536 − w) / b) inputs, for inputs of b bytes. ML-DSA-44 at 38 B: (65,536 − 3,810) / 38 = 1,624; at 36 B: 1,714.
- **Per block, reference rule.** The most inputs n with k(w + 4) + nb ≤ 261,120 and n ≤ k × the per-transaction maximum, over k transactions. ML-DSA-44 at 38 B: k = 4, (261,120 − 4 × 3,814) / 38 = 245,864 / 38 = 6,470. At 36 B: 245,864 / 36 = 6,829. Five transactions would cost a fifth w and leave fewer inputs.
- **Per block, ledger rule.** 3 + 1 + k(w + 1) + nb ≤ 262,144. ML-DSA-44 at 38 B: (262,140 − 4 × 3,811) / 38 = 6,497, above 4 × 1,624 = 6,496, so the per-transaction limit binds at 6,496. At 36 B: 4 × 1,714 = 6,856.
- **Mainnet.** At 16,384 B per transaction and 89,088 B of block capacity, ML-DSA-44 sweeps hold 330-349 inputs; six fill a block with 1,742-1,839 outputs. Mainnet has no native post-quantum witnesses, so this is arithmetic only (`sweeps.tsv`).

### When each key holds few outputs

A sweep shares one witness among the inputs of one key. If each key holds m outputs, one sweep per key moves m outputs at the cost of a whole witness. Sizes measured (built, not sent), counts computed by the reference rule (`measurements/per-key.tsv`):

| Outputs per key | ML-DSA-44 | ML-DSA-65 | ML-DSA-87 | SLH-DSA-SHA2-128s | FN-DSA-512 |
|---|---|---|---|---|---|
| 2 | 3,880 B: 67 txs, 134 outputs | 5,409 B: 48, 96 | 7,367 B: 35, 70 | 8,035 B: 32, 64 | 1,711 B: 152, 304 |
| 10 | 4,168 B: 62, 620 | 5,697 B: 45, 450 | 7,655 B: 34, 340 | 8,323 B: 31, 310 | 1,999 B: 130, 1,300 |
| 100 | 7,485 B: 34, 3,400 | 9,014 B: 28, 2,800 | 10,972 B: 23, 2,300 | 11,640 B: 22, 2,200 | 5,316 B: 49, 4,900 |
| 1,000 | 41,530 B: 6, 6,000 | 43,059 B: 6, 6,000 | 45,017 B: 5, 5,000 | 45,685 B: 5, 5,000 | 39,361 B: 6, 6,000 |

At one or two outputs per key, a block migrates 64-304 outputs, depending on the algorithm's witness size. A sweep of a single 1-ada output could not be built: the fee left less than the minimum output. The [2026-12-23 report](../2026-12-23-pq-guard-migration/README.md)'s native ML-DSA-44 spend of one output was 3,872 B, 67 a block.

### Script and account routes

For each route, the transactions per block are the least of floor(capacity / size) for body bytes, floor(62,000,000 / declared memory), floor(40,000,000,000 / declared steps) and floor(1,048,576 / reference-script bytes). Examples, with the full table in `computed.tsv`:
- **Split ML-DSA-44 spend.** Bytes: 261,120 / 6,594 = 39. Memory: 62,000,000 / 6,100,000 = 10. Steps: 40,000,000,000 / 4,000,000,000 = 10. Ten a block, with both unit limits binding; the body is 25% full.
- **Split ML-DSA-65 spend.** Memory: 62,000,000 / 10,200,000 = 6. Steps: 40,000,000,000 / 6,900,000,000 = 5. Five.
- **ML-DSA-44 record verifier.** Memory: 62,000,000 / 14,700,000 = 4. Steps: 40,000,000,000 / 8,600,000,000 = 4. Four.
- **SLH-DSA script guard.** Memory: 62,000,000 / 8,929,000 = 6; steps 10; bytes 17. Six.
- **Ed25519 script guard.** Bytes: 261,120 / 4,958 = 52; ledger rule 3 + 2 + 52 × 4,955 = 257,665 ≤ 262,144, where 53 would make 262,620. Memory 720, steps 291. Fifty-two.
- **Account, two transactions.** Reference rule: 261,120 / (16,637 + 9,486) = 9 pairs. Ledger rule: 10 pairs make 3 + 1 + 10 × (16,634 + 9,483) = 261,174 B. Nine or ten.
- **Mainnet.** Block steps fall to 20,000,000,000, so the split ML-DSA-44 spend drops to 5 a block and the ML-DSA-44 record verifier and split ML-DSA-65 to 2. m1 (16,633 B) is over mainnet's 16,384-byte transaction limit; C2 (13,584 B) fits, 6 a block. The script routes' transactions carry an ML-DSA-44 witness for the collateral; on mainnet that would be an Ed25519 witness, so these mainnet figures are arithmetic on quantum-dingo's transactions, not mainnet transactions.

## Local network

### Network and load

- **Nodes.** Five nodes on magic 42: three Dingo 14accd2 nodes (a relay and two forging pools) and two Scarab e519af4bb nodes (a forging pool and a follower). Each pool held a third of the stake.
- **Genesis.** quantum-dingo's, with these differences: magic 42; system start 2026-12-28T21:28:37Z; 3,600-slot epochs with k = 10; a 600-slot KES period; maxLovelaceSupply 2,000,000 ada; its own VRF parameter seed; maxTxExUnits memory 16,500,000 (quantum-dingo's value since epoch 10). The block and transaction limits, fees, prices, f = 0.05, 1 s slots, and the post-quantum KES scheme with operational-certificate reuse are quantum-dingo's. No node logged an endorser block, and Dingo reported its Praos-mode mempool capacity.
- **The population.** Before the windows, one chunk transaction and 262 fan-outs (62,307-62,309 B, 1,500 outputs of 1 ada each) made 192,000 outputs for an ML-DSA-44 key, 192,000 for an SLH-DSA-SHA2-128s key, and 3,000 each for ML-DSA-65, ML-DSA-87 and FN-DSA-512 keys. Of those inputs, 82.9% encode in 38 B, 15.5% in 37 B and 1.6% in 36 B.
- **The split guard.** The 2026-12-25 registration policy (9,468 B) and vault (7,651 B), byte for byte, as reference scripts; one lab ML-DSA-44 key registered (21,773 B); 600 outputs of 3 ada locked at the vault in one transaction (51,850 B). One spend was evaluated against the relay before its window: 5,855,197 / 3,821,494,265 used, under the declared 6,000,000 / 4,000,000,000.
- **Submission.** Each window's transactions were built and signed before it. A pusher split them into two queues, one for a Dingo pool and one for the Scarab pool, offered them by local submission, and retried a refused one every 0.5 s; the other three nodes received them from their peers. A window runs from the first submission to the last accepted one; the drain after it, until every mempool was empty, is listed apart.
- **Records.** Each node's adoption log lines; the Scarab pool's leadership checks; a chain-sync follower on the Dingo relay and one on the Scarab follower; every node's tip and mempool once a second (LocalTxMonitor); the host's load and each container's CPU every 15 s.
- **The host.** One laptop-class host with 16 processors and 62 GiB, shared with other work: another local network of the same kind and build containers. In single 15-second samples their CPU use reached 4.2 processors during W1 and 15.4 during W3; no adoption time in those windows shows it. The nodes ran in containers. This is not a benchmark.

### Windows

Per-block rows are in `measurements/blocks.tsv`, the sums in `measurements/windows.tsv` (measured).

| Window | Route | Seconds | Blocks: Dingo / Scarab | Route transactions | Outputs migrated | Per block | Body, % of 262,144 B | Declared units, % of the block's | Transactions / s | Outputs / s |
|---|---|---|---|---|---|---|---|---|---|---|
| W1 | ML-DSA-44 sweeps of 1,600 inputs (64,206-64,330 B) | 531 | 28: 17 / 11 | 112 | 179,200 | 4 in every block | 98.08-98.16 | - | 0.211 | 337.3 |
| W1 drain | | 54 | 2: 2 / 0 | 8 | 12,800 | 4 | 98.1 | - | | |
| W2 | SLH-DSA-SHA2-128s sweeps of 1,500 inputs (64,685 B) | 394 | 25: 16 / 9 | 100 | 150,000 | 4 in every block | 98.70 | - | 0.254 | 381.2 |
| W2 drain | | 138 | 5: 2 / 3 | 18 | 27,000 | 4; the last block 2 | 49.4-98.7 | - | | |
| W3 | split ML-DSA-44 spends (6,558-6,560 B) | 1,275 | 58: 45 / 13 | 580 | 580 | 10 in every block | 25.02-25.03 | memory 96.77, steps 100.00 | 0.455 | 0.455 |
| W3 drain | | 97 | 2: 2 / 0 | 20 | 20 | 10 | 25.03 | as W3 | | |
| W4 | 2 sweeps each of ML-DSA-65 (62,059 B), ML-DSA-87 (64,017 B) and FN-DSA-512 (58,361 B), 1,500 inputs each | 30 | 2: 1 / 1 | 6 | 9,000 | Dingo: the four ML-DSA sweeps (252,160 B); Scarab: the two FN-DSA sweeps (116,728 B) | | - | | |

- **Before each slot.** In W1 to W3 the forger's mempool, sampled in the second before its slot, always held at least a block's worth: 8 sweeps (Scarab) or 11-16 (Dingo) in W1 and W2, and 20 spends (Scarab) or 20-158 (Dingo) in W3.
- **W2's last sweeps.** 118 of the 128 built sweeps were offered. At 22:17:28Z the harness's submission to the Scarab pool waited on a full mempool while no block came for 111 slots (none of which any pool led); the harness's client gave up after 120 s and the harness did not reconnect. Ten sweeps were never offered, and W2 ends at the last accepted submission.
- **W3's admission.** The Dingo pool accepted its 300 spends in 7 min 39 s; its mempool held up to 158 spends (1 MiB). Scarab's mempool holds two blocks' units, 20 spends. It admitted its local submissions only as blocks freed room, competing with spends relayed from the Dingo nodes, and its 300 took 21 min 13 s. From 22:37Z every mempool held 10 to 20 spends (two blocks' units on the Scarab nodes), and every block was still full.
- **W4** shows only that both implementations forged and adopted blocks of these sweeps; six sweeps cannot fill blocks for a window.

### Against the computed limits

- **Transactions per block.** Every block of W1 to W3 held the computed number: 4 sweeps, or 10 split spends. Both implementations forged such blocks: Scarab 11, 9 and 13 of them, Dingo 17, 16 and 45.
- **Outputs per block.** The sweeps built, not the block, set 6,400 and 6,000: they had 1,600 and 1,500 inputs, where the computed maximum for this population's inputs is about 6,470-6,496 (ML-DSA-44) and 6,032-6,059 (SLH-DSA). A fifth sweep never fits: five sweeps of over 64,000 B exceed 262,144 B.
- **The rate.** Outputs per second = outputs per block × blocks per second. Blocks came at 0.0527 a second in W1, 0.0635 in W2 and 0.0455 in W3, against f = 0.05: the leader schedule's chance. At exactly f the computed rates are 320 outputs a second for W1's sweeps, 300 for W2's and 0.5 spends a second for W3; measured 337, 381 and 0.455.
- **Mempool admission** never left a forger short (above). In W3 it set how fast the Scarab pool's queue entered the network, not what the blocks held.
- **Block building.** The Dingo pools forged 0.13-0.39 s after the slot's start (2.70 s at most, during the leader-schedule computation below). The Scarab pool prepares its block before the slot and forged 0.005-0.055 s after it.
- **Validation and propagation** lost no block (below). Blocks were adopted within 1 s of their slot except during the leader-schedule computation.

### Time from slot start to adoption

Seconds from the slot's start to each node's adoption log line, p50 / p90 / max over the window's blocks (measured). All nodes ran on one host, so their clocks agree; the figures include the issuer's adoption of its own block. A shared laptop-class host and containers: not a benchmark.

| Window (blocks, body) | Dingo relay | Dingo pool1 | Dingo pool2 | Scarab pool | Scarab follower |
|---|---|---|---|---|---|
| W1 (28, 257 KB) | 0.83 / 0.88 / 0.90 | 0.54 / 0.89 / 0.91 | 0.53 / 0.83 / 0.89 | 0.76 / 0.81 / 0.87 | 0.76 / 0.82 / 0.96 |
| W2 (25, 259 KB) | 0.80 / 4.35 / 5.19 | 0.51 / 3.03 / 6.41 | 0.79 / 3.99 / 5.23 | 0.72 / 3.81 / 4.78 | 0.73 / 3.70 / 4.99 |
| W3 (58, 66 KB) | 0.35 / 0.44 / 0.51 | 0.26 / 0.42 / 0.52 | 0.28 / 0.42 / 0.50 | 0.32 / 0.43 / 0.55 | 0.37 / 0.47 / 0.56 |

- **W2's tail.** Six of W2's blocks (slots 2806-2888) were forged and adopted while the nodes computed the next epoch's leader schedule, one post-quantum VRF proof per slot of the 3,600-slot epoch; the two Dingo pools logged it from 22:15:18Z to 22:16:53Z. Meanwhile the Dingo nodes' container used about 13 of the 16 processors and the host's load average reached 31. Nodes other than the issuer adopted those six blocks 1.6-6.4 s after their slot. An offline transaction build of this run, about 0.6 of a processor, overlapped it.
- **The Scarab pool's leadership checks** (`measurements/scarab-timing.tsv`). In every window it checked every slot. Lateness was 1 ms at p50 and 2-7 ms at p99, with a maximum of 53-109 ms; the run's maximum, 580 ms, was outside the windows. Its one starvation line in the windows was at 22:16:24Z, during the leader-schedule computation (the follower logged two, at 22:15:58Z and 22:16:36Z); its other line in the run was in the setup. Scarab issue #1971 (open) reports, for a 4-hour run on 2026-12-24 at an earlier build (35c62b467) with blocks 85% full on average, lateness up to 1,348 ms (p99 115 ms) and 86 starvation lines; these windows were 0.5-21 minutes long.

### Forks, led slots and refusals

- **The final chain.** 230 blocks to slot 4756 (`04075c00…`), the same hash for hash, transaction ids included, on the Dingo relay and the Scarab follower; all five tips were equal at the end.
- **In the windows and drains.** No node rolled back (both chain-sync followers and the Scarab nodes' logs), and no node refused a block (each node's log searched). The pools led 122 slots, and the chain holds a block in each. One of them, slot 4480 in W3, was led by a Dingo pool and by the Scarab pool: one block, the Scarab pool's, was adopted by every node, and no fork followed. Rows: `measurements/led-slots.tsv`.
- **In the setup.** Four slots had two blocks (707, 772, 1198, 1685), and each was settled at depth 1 by the next block. Three led slots, at slots 8 and 9, came before the Dingo pools had computed their first leader schedule (ready at slot 53) and were not forged.
- **Transactions.** Every refusal of a window's transaction was mempool back-pressure, or, five times on a Dingo pool, a transient refusal because its ledger moved on during validation (`ledger moved since pending transactions were validated`); each was retried until accepted. Besides those, the nodes refused only re-offers of transactions already in a block.

## Time to migrate N outputs (projected)

T(N) = N / (n × f / L) seconds, where n is the outputs (or accounts) per block from the tables above, f the active-slot coefficient and L the slot length. With a share s of every block given to migration, T = N / (s × n × f / L).

This assumes that every slot with a leader adds a block holding only migration transactions, and that enough of them wait in every producer's mempool. Forks and missed slots lower the block rate below f per slot, and sweeps only reach the tabled n when each key holds hundreds of outputs. It is arithmetic, not a measurement; mainnet has no native post-quantum witnesses, so its sweep rows are not a mainnet capability.

At f = 0.05 and L = 1 s, a chain adds 180 blocks an hour (computed), and T per million = 10^6 / (180 n) hours.

| Route | quantum-dingo: n | hours per million | mainnet parameters: n | hours per million |
|---|---|---|---|---|
| ML-DSA-44 sweep, inputs 38 B / 36 B | 6,470 / 6,829 | 0.86 / 0.81 | 1,742 / 1,839 | 3.19 / 3.02 |
| SLH-DSA-SHA2-128s sweep | 6,032 / 6,367 | 0.92 / 0.87 | 1,105 / 1,165 | 5.03 / 4.77 |
| FN-DSA-512 sweep | 6,698 / 7,070 | 0.83 / 0.79 | 2,084 / 2,200 | 2.67 / 2.53 |
| ML-DSA-44 sweep, 2 outputs per key | 134 | 41.5 | 44 | 126 |
| Ed25519 script guard spend | 52 | 107 | 17 | 327 |
| Split ML-DSA-44 spend | 10 | 556 (23.1 days) | 5 | 1,111 (46.3 days) |
| ML-DSA-44 record verifier | 4 | 1,389 (57.9 days) | 2 | 2,778 (115.7 days) |
| Accounts, one transaction each (C2) | 19 | 292 (12.2 days) per million accounts | 6 | 926 (38.6 days) |

Counts of mainnet UTxOs or accounts are not given here; the table is per million. Measured on the local network, the ML-DSA-44 window moved 179,200 outputs in 531 s: 337 a second, or 1.21 million an hour (measured; 320 a second computed at exactly f).

## Compared with Dingo's post-quantum devnet measurement

Dingo issue [blinklabs-io/dingo#7792](https://github.com/blinklabs-io/dingo/issues/7792) (opened 2026-12-15 by wolf31o2, last updated 2026-12-26, read 2026-12-28) measured Dingo-only classical and post-quantum devnets: 3 pools and a relay on one 128-core host, 1 s slots, 30 minutes, a transaction pump at 5 tx/s.
- **Praos, f = 0.3, Dingo 8ba8b5f4e.** Header 24,757 B (853 B classical), block mean 95.7 KB (p95 210 KB), transaction 3,849 B (97% witness); 8,565 of 8,816 submitted transactions included; adoption on another node 76 ms p50 after the producer's.
- **Leios, f = 0.05, Dingo 477c743a5.** An endorser block holds about 67 post-quantum transactions under maxEndorserBlockTxsSize 260,000 B; 845 of 8,578 transactions were included, about 0.5 tx/s.

What differs here:
- **Header.** Headers measured here were 22,161-22,208 B, and 23,723-23,774 B on each issuer's first block, which carries its operational certificate. This network copied quantum-dingo's KES scheme (`hashed-compact-sum6-fn-dsa-512`) and operational-certificate reuse; the issue's configuration was not compared.
- **Load.** The issue's Praos blocks were not full at 5 tx/s; here every block of a window was at the limit. Transactions per second are not the measure for a sweep: one witness covers 1,500-1,600 inputs, so 0.2 tx/s moved 337 outputs a second.
- **Leios.** quantum-dingo's public configuration bundle says its endorser blocks are off; none were made here.
- **Adoption.** The issue measures adoption on another node from the producer's adoption; this report measures it from the slot's start, forging included. The two are not compared.

## Reproduce

- **From the published files.** `computed.tsv`, `sweeps.tsv` and `measurements/per-key.tsv` follow from the inputs listed in each row by the arithmetic above; `measurements/calibration.tsv` gives the measured sizes they start from. `measurements/blocks.tsv` has one row per block of the local run's final chain, keyed by block hash; the window figures in `measurements/windows.tsv` are sums and quantiles over those rows, which a reader can recompute.
- **The scripts.** The split, record-verifier and account scripts are published with their reports; this run used the 2026-12-25 split policy and vault byte for byte (hashes `d56f83d1…` and `1fa7b62f…`).
- **What is not published.** The transaction builder and harness, the keys, the local run's transactions and its logs. The transactions were built from a fan-out population (1,500 outputs of 1 ada per fan-out transaction) and swept offline before each window.

## What this does not show

- **A wide-area network.** All five nodes ran in containers on one shared laptop-class host (16 processors), with another local network running beside them; propagation here is between processes on one machine. Adoption times are not a benchmark.
- **The Haskell node.** It was not run; the reference rule is Scarab's mirror of it. Where agreement between implementations is stated, it is between Dingo 14accd2 and Scarab e519af4bb, and only for what both did on this network. Dingo's evaluator and the transaction builder share plutigo.
- **Devnet parameters.** The local network used quantum-dingo's block and transaction limits but a 3,600-slot epoch and k = 10, so the next epoch's leader schedule was computed every hour here (once a day on quantum-dingo).
- **Mainnet.** Mainnet has no native post-quantum witnesses and protocol 11. Its rows are arithmetic with its public parameters on this network's transactions.
- **Routes not run.** The Ed25519 and SLH-DSA script guards, the one-transaction ML-DSA-44 guard, the split ML-DSA-65 spend and the account routes were not run under load; their rows are computed from the earlier reports' transactions.
- **Wallet behaviour.** A real population has many keys with few outputs each and mixed output indexes; the measured windows used keys holding 3,000 to 192,000 outputs each.
- **Other traffic.** Blocks held only migration transactions.
- **Not reviewed or audited.** The scripts are unaudited, and everything ran with test funds.

## Files

- `computed.tsv`: per script and account route and network: size, declared and used units, the per-limit counts, the binding limit, transactions per block, per hour and hours per million; with each row's source.
- `sweeps.tsv`: native sweeps per algorithm, network, rule and input size: w, the per-transaction and per-block maxima.
- `measurements/per-key.tsv`: outputs per block when each key holds m outputs.
- `measurements/calibration.tsv`: sweeps built offline at 1 to 1,681 inputs: size, fee, witness bytes.
- `measurements/blocks.tsv`: every block of the local run's final chain: window, slot, hash, issuer and implementation, transactions, route, inputs, body and header bytes, declared units, the issuer's mempool before the slot, the issuer's forge time and the adoption time on each node after the slot's start.
- `measurements/windows.tsv`: per window: blocks by implementation, route transactions and inputs, rates, fill, adoption quantiles per node.
- `measurements/led-slots.tsv`: every led slot up to the tip: forge outcome and whether the block is on the final chain.
- `measurements/scarab-timing.tsv`: the Scarab producer's leadership-check lateness, slots without a check, and starvation lines, per window.
