# Block capacity for the post-quantum migration routes at quantum-dingo's limits: transactions per block, and three routes under saturation

**Status: draft.** Two parts:
- **Computed.** For the per-output and per-account routes of the five earlier reports, how many of each route's transactions fit a block at quantum-dingo's limits and with mainnet's parameters. Left out:
  - one-time setup transactions, such as script publications and key registrations;
  - the account report's committee and pool credential changes;
  - the 2026-12-24 report's stage-0 spend, the same Ed25519 guard as 2026-12-23's in a larger transaction.
- **Measured.** On a local network of three Dingo and two Scarab nodes with quantum-dingo's block and transaction limits, run on 2026-12-28:
  - three routes under saturation: native ML-DSA-44 sweeps, native SLH-DSA-SHA2-128s sweeps and split ML-DSA-44 vault spends;
  - a six-transaction mixed window.

Nothing was sent to quantum-dingo for this report. This is an unaudited prototype, run with test funds.

The routes are of two kinds, and the difference matters for reading every rate below:
- **Leaving a classical credential.** These transactions move value or credentials away from a classical key:
  - the Ed25519 script guard spend;
  - the whole-account transactions.

  quantum-dingo accepts no Ed25519 key witness, so the earlier reports emulate a classical key with a Plutus script that checks an Ed25519 signature.
- **Spending an output already under a post-quantum key.** These transactions spend outputs that some earlier transaction already placed under a post-quantum key:
  - the native sweeps;
  - the post-quantum script guards (SLH-DSA, ML-DSA-44, FN-DSA-512 and the split ML-DSA vault).

**All three saturated routes are of the second kind.** The figures measured there, such as 337 a second in the ML-DSA-44 window, count source outputs consumed. They are not a rate of moving outputs out of classical credentials. No route of the first kind was run under load.

For each route this report gives:
- which limit binds: body bytes, block memory or block steps;
- how many transactions and outputs (or accounts) a block holds;
- whether Dingo and Scarab, forging from full mempools, fill blocks to that limit;
- a labelled projection of the time to process N outputs.

Every number is labelled: **measured** (read from a transaction, a block or a log), **computed** (arithmetic shown, from measured inputs) or **projected** (a formula applied beyond what was run).

## Results

Computed at quantum-dingo's limits (262,144 B of block body, 65,536 B per transaction, block units 62,000,000 memory and 40,000,000,000 steps), except the last column. "Reference rule" and "ledger rule" are the two ways a block is filled, described under [How a block is filled](#how-a-block-is-filled).

### Routes that spend an output already under a post-quantum key

| Route | Transaction (sizeTxF) | Declared units per transaction (mem / steps) | Binding limit | Transactions per block | Outputs per block | Local network (measured) |
|---|---|---|---|---|---|---|
| Native ML-DSA-44 sweep: one key witness, many inputs of that key, one output | 3,810 B + 36-38 B per input (from 256 inputs) | - | body bytes | 4, the packing with the most inputs per block | reference rule 6,470 (every input 38 B) to 6,829 (every input 36 B); ledger rule 6,496 to 6,856 | W1: 28 of 28 blocks, 4 sweeps of 1,600 inputs each (6,400 source outputs) |
| Native ML-DSA-65 sweep | 5,339 B + 36-38 B per input | - | body bytes | 4 | 6,309 to 6,659; 6,336 to 6,688 | W4: 2 sweeps of 1,500 inputs, in a Dingo block |
| Native ML-DSA-87 sweep | 7,297 B + 36-38 B per input | - | body bytes | 4 | 6,103 to 6,442; 6,128 to 6,468 | W4: 2 sweeps of 1,500 inputs, in the same Dingo block |
| Native SLH-DSA-SHA2-128s sweep | 7,965 B + 36-38 B per input | - | body bytes | 4 | 6,032 to 6,367; 6,059 to 6,396 | W2: 25 of 25 blocks, 4 sweeps of 1,500 inputs each (6,000 source outputs) |
| Native FN-DSA-512 sweep | 1,641 B + 36-38 B per input | - | body bytes | 4 | 6,698 to 7,070; 6,724 to 7,096 | W4: 2 sweeps of 1,500 inputs, in a Scarab block |
| SLH-DSA-SHA2-128s script guard spend ([2026-12-23](../2026-12-23-pq-guard-migration/README.md), stage 1) | 14,690 B | 8,929,000 / 3,907,000,000 | block memory | 6 (7 if declared at the units used) | 6 | not run |
| ML-DSA-44 script guard, one transaction, the record verifier ([2026-12-24](../2026-12-24-pq-mldsa-guard/README.md), 2026-12-28 section) | 6,558 B; vault 11,145 B by reference | 14,700,000 / 8,600,000,000 | memory and steps | 4 | 4 | not run |
| ML-DSA-44 script guard, one transaction, A1 (2026-12-24) | 6,558 B; vault 11,128 B by reference | 12,600,000 / 7,600,000,000 | memory | 4 (5 if declared at the units used) | 4 | not run |
| FN-DSA-512 script guard, one transaction ([2026-12-28](../2026-12-28-pq-fndsa-plutus/README.md), public vault spend 1) | 4,750 B; vault 14,180 B by reference | 13,300,000 / 8,200,000,000 | memory and steps | 4 | 4 | not run |
| Split ML-DSA-44 spend ([2026-12-25](../2026-12-25-pq-mldsa-split/README.md)) | 6,558-6,590 B; vault 7,651 B by reference | 6,000,000-6,100,000 / 4,000,000,000 | memory and steps | 10 | 10 | W3: 58 of 58 blocks, 10 spends (60,000,000 / 40,000,000,000 declared) |
| Split ML-DSA-65 spend (2026-12-25) | 7,593 B; vault 6,255 B by reference | 10,200,000 / 6,900,000,000 | steps | 5 | 5 | not run |

### Routes that leave a classical credential

| Route | Transaction (sizeTxF) | Declared units per transaction (mem / steps) | Binding limit | Transactions per block | Moved per block | Local network |
|---|---|---|---|---|---|---|
| Ed25519 script guard spend: one output guarded by an Ed25519 key, moved to a post-quantum guard (2026-12-23, stage 0) | 4,954 B (865 B script in the witness set) | 86,000 / 137,000,000 | body bytes | 52 | 52 outputs | not run |
| Whole account in one transaction: funds, stake credential and DRep to native post-quantum keys ([2026-12-28](../2026-12-28-pq-account-migration/README.md), C2) | 13,584 B | 217,250 / 701,572,615, **estimated** (used × 1.03) | body bytes | 19 | 19 accounts | not run |
| Whole account in two transactions (2026-12-28, C1: m1 16,633 B, m2 9,482 B) | 26,115 B per account | 216,442 / 612,666,831 per account | body bytes | 9 complete pairs in one block (reference rule), 10 (ledger rule) | 9-10 accounts | not run |

- **Sizes and units.** Each size is sizeTxF: the transaction's CBOR without the block's validity flag, counting key objects and signature objects with their CBOR framing.
  - "Witness" sizes below count a key object plus a signature object without framing, as in the earlier reports: ML-DSA-44 3,740 B, ML-DSA-65 5,269 B, ML-DSA-87 7,227 B, SLH-DSA-SHA2-128s 7,896 B, FN-DSA-512 1,571 B.
  - The script and account routes' sizes and declared units are the earlier reports' public transactions.
  - C2 is the exception: it is that report's local-network transaction, which lists only the units used. The declared units here are an estimate: the units used times 1.03, the margin the same builder put on m1 (52,919 / 51,377). Its count, 19, is set by bytes and does not depend on that estimate.
- **The sweep rows.** A sweep's size is a fixed part w per algorithm plus each input's encoding: 36 B when the spent output's index is below 24, 37 B up to 255, 38 B above.
  - w is measured; it covers the witness, the body's other fields and the one output.
  - The first figure of each range assumes every input is 38 B, the second every input 36 B.
  - The local population's inputs averaged 37.81 B (56,720 B per 1,500 inputs), because it came from 1,500-output transactions.
- **Binding limits.** Most routes are bound by body bytes:
  - Sweeps packed for the most inputs per block: four sweeps of about 64 KB fill a body.
  - The Ed25519 guard spend: its script is small.
  - The account transactions.

  The post-quantum script spends are bound by units, because a block's units are the sum of its transactions' declared units. No route reaches the 1 MiB per-block limit on reference-script bytes; 10 split spends reference 76,510 B.
- **Four sweeps is the packing with the most inputs per block**, not four sweeps each at the per-transaction maximum. Four 1,624-input ML-DSA-44 sweeps at 38 B charge 4 × (3,810 + 1,624 × 38 + 4) = 262,104 B, over 261,120 B. The reference rule's 6,470 inputs are spread over four sweeps of 1,617-1,618 inputs. Smaller sweeps fit more transactions and fewer outputs ([When each key holds few outputs](#when-each-key-holds-few-outputs)).
- **FN-DSA-512 verification cost depends on the signature.** Both public vault spends give 4 a block. The 2026-12-28 report derives up to 16,181,814 / 9,852,931,649 for a signature needing 13 HashToPoint blocks; declared at that, a block would hold 3, by memory (computed).
- **C1's pairs.** Nine is the number of complete m1 + m2 pairs that fit one block together. If an account's m2 may follow its m1 in a later block, two blocks hold 19 accounts: 10 m1 + 9 m2 (251,744 charged bytes), then 9 m1 + 10 m2 (244,593).
- **Measured.** In every block of windows W1 to W3 (not their drains), both implementations forged the computed number of transactions: [Local network](#local-network).

## The parameters and their sources

| | quantum-dingo | mainnet |
|---|---|---|
| maxBlockBodySize | 262,144 B | 90,112 B |
| maxTxSize | 65,536 B | 16,384 B |
| maxBlockExUnits (mem / steps) | 62,000,000 / 40,000,000,000 | 72,000,000 / 20,000,000,000 |
| maxTxExUnits (mem / steps) | 16,500,000 / 10,000,000,000 (14,000,000 memory at genesis) | 16,500,000 / 10,000,000,000 |
| activeSlotsCoeff, slotLength | 0.05, 1 s | 0.05, 1 s |
| Native post-quantum key witnesses | yes, from genesis | no |
| Source | the network's public configuration bundle: genesis files (`shelley-`, `alonzo-`, `conway-`, `dijkstra-genesis.json`) and README, downloaded 2026-12-18 (network site [quantum-dingo.uplc.dev](https://quantum-dingo.uplc.dev/)); the memory limit 16,500,000 since its enactment in epoch 10 ([2026-12-24 report](../2026-12-24-pq-mldsa-guard/README.md), last section) | Koios, read 2026-12-28: [`epoch_params` for epoch 676](https://api.koios.rest/api/v1/epoch_params?_epoch_no=676) (protocol 11) and [`genesis`](https://api.koios.rest/api/v1/genesis) |

quantum-dingo's live parameters were not read for this report. The other parameters used here are its minFeeA 44, minFeeB 155,381, minFeeRefScriptCostPerByte 15 and maxRefScriptSizePerBlock 1,048,576 B.

## How a block is filled

Read in the code; the figures are checked against the measured blocks below.

- **The ledger's limit.** A Dijkstra block body is the array `[transactions, null, null]`. A header's body size may not exceed maxBlockBodySize (S `node/src/main/scala/xyz/kd5ujc/scarab/node/HeaderValidation.scala:216-226` at e519af4bb).
  - With k transactions the body is 3 B + the array's header (1 B below 24 transactions, 2 B below 256) + the sum of (sizeTxF + 1).
  - Measured: four sweeps of sizeTxF 64,330 B made a body of 3 + 1 + 4 × 64,331 = 257,328 B.
- **The ledger rule.** Dingo 14accd2's forger takes mempool transactions in order, with three checks that skip a transaction and go on to the next one:
  - its raw CBOR is over maxTxSize (`ledger/forging/builder.go:936-943`);
  - its own bytes would overflow the remaining body (`:1009-1024`);
  - its declared units would take the block past maxBlockExUnits (`:1086-1104`).

  A transaction that passes those checks but whose exact encoding takes the body past maxBlockBodySize ends the selection (`:1158-1167`). So a smaller transaction later in the mempool can still enter after a larger one is skipped by the early byte check, but not after a transaction ends the selection.
- **The reference rule.** Scarab's forger measures a block as the reference's mempool does. Each step cites the reference's `fixedBlockBodyOverhead`, `perTxOverhead` and `txInBlockSize` in ouroboros-consensus 2416493b (`ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Mempool.hs:205-212, 443-458, 978-986`).
  - **Block capacity:** maxBlockBodySize − 1,024 B (261,120 B here), with the block's units and reference-script bytes as further dimensions (S `node/src/main/scala/xyz/kd5ujc/scarab/node/mempool/Capacity.scala:88-95` at e519af4bb).
  - **Charge per transaction:** sizeTxF + 4 B (`:181-188`).
  - **Selection:** the longest prefix of the mempool, oldest first, that fits (S `node/src/main/scala/xyz/kd5ujc/scarab/node/forge/BlockBuilder.scala:465-467`).

  Mainnet's producers run the reference node, so the mainnet figures use this rule.
- **Units.** A block's units are the sum of its transactions' declared redeemer units, not the units used (S `ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/era/rules/Bbody.scala:237-249`, `validateExUnits`).
- **Mempools.**
  - Scarab's mempool holds two blocks' worth on every dimension: 522,240 B, 124,000,000 memory and 80,000,000,000 steps. LocalTxMonitor reported the byte capacity.
  - Dingo's holds 1,048,576 B in Praos mode (`internal/config/config.go:165`). LocalTxMonitor reported that capacity.

## The arithmetic (computed)

### Native sweeps

- **The fixed part w.** w = sizeTxF at 1,500 inputs − those inputs' bytes. The 1,500 inputs (24 × 36 + 232 × 37 + 1,244 × 38) are 56,720 B.
  - ML-DSA-44: 60,530 − 56,720 = 3,810 B.
  - ML-DSA-65 5,339 B, ML-DSA-87 7,297 B, SLH-DSA 7,965 B, FN-DSA 1,641 B.
- **The model.** sizeTxF = w + the sum of the inputs' bytes. It is exact for sweeps of 256 inputs or more.
  - Measured at 1,000 and 1,500 inputs, and at the counts below: model and build agree to the byte (`measurements/calibration.tsv`).
  - Below 256 inputs it overstates by 1 B, and below 24 inputs by 2 B: 3,882 B predicted against 3,880 B measured for two ML-DSA-44 inputs. This is consistent with the input set's CBOR length header being 2 B or 1 B shorter there.
- **Size checks near the transaction limit.** Sweeps were built at the input counts that are the per-transaction maximum for 38-byte inputs: 1,624 ML-DSA-44, 1,584 ML-DSA-65, 1,532 ML-DSA-87, 1,515 SLH-DSA and 1,681 FN-DSA inputs.
  - Their inputs past 1,500 were 36-37 B, so they came out under the limit. The ML-DSA-44 sweep was 65,094 B, 442 B short.
  - They check the size model at those points. They are not the most inputs this population's mix allows.
- **Per transaction.** At most floor((65,536 − w) / b) inputs, for inputs of b bytes. ML-DSA-44 at 38 B: (65,536 − 3,810) / 38 = 1,624; at 36 B: 1,714.
- **Per block, reference rule.** The most inputs n with k(w + 4) + nb ≤ 261,120 and n ≤ k × the per-transaction maximum, over k transactions.
  - ML-DSA-44 at 38 B: k = 4, (261,120 − 4 × 3,814) / 38 = 245,864 / 38 = 6,470, as two sweeps of 1,618 inputs and two of 1,617.
  - At 36 B: 245,864 / 36 = 6,829.
  - Five transactions would cost a fifth w and leave room for fewer inputs.
- **Per block, ledger rule.** 3 + 1 + k(w + 1) + nb ≤ 262,144.
  - ML-DSA-44 at 38 B: (262,140 − 4 × 3,811) / 38 = 6,497. That is above 4 × 1,624 = 6,496, so the per-transaction limit binds at 6,496.
  - At 36 B: 4 × 1,714 = 6,856.
- **At the measured population's average input.** At 37.81 B per input the same formulas give, approximately: ML-DSA-44 about 6,502 (reference rule) or 6,528 (ledger rule); SLH-DSA about 6,062 or 6,088.
- **Mainnet.** At 16,384 B per transaction and 89,088 B of block capacity, ML-DSA-44 sweeps hold 330 to 349 inputs. Six fill a block with 1,742 (every input 38 B) to 1,839 (every input 36 B) outputs. Mainnet has no native post-quantum witnesses, so this is arithmetic only (`sweeps.tsv`).

### When each key holds few outputs

A sweep shares one witness among the inputs of one key. If each key holds m outputs, one sweep per key moves m outputs at the cost of a whole witness. Sizes were measured (built, not sent); the counts are computed by the reference rule (`measurements/per-key.tsv`):

| Outputs per key | ML-DSA-44 | ML-DSA-65 | ML-DSA-87 | SLH-DSA-SHA2-128s | FN-DSA-512 |
|---|---|---|---|---|---|
| 2 | 3,880 B: 67 txs, 134 outputs | 5,409 B: 48, 96 | 7,367 B: 35, 70 | 8,035 B: 32, 64 | 1,711 B: 152, 304 |
| 10 | 4,168 B: 62, 620 | 5,697 B: 45, 450 | 7,655 B: 34, 340 | 8,323 B: 31, 310 | 1,999 B: 130, 1,300 |
| 100 | 7,485 B: 34, 3,400 | 9,014 B: 28, 2,800 | 10,972 B: 23, 2,300 | 11,640 B: 22, 2,200 | 5,316 B: 49, 4,900 |
| 1,000 | 41,530 B: 6, 6,000 | 43,059 B: 6, 6,000 | 45,017 B: 5, 5,000 | 45,685 B: 5, 5,000 | 39,361 B: 6, 6,000 |

- **Two outputs per key.** A block takes 64 to 304 outputs, depending on the algorithm's witness size.
- **One output per key.**
  - A sweep of a single 1-ada output could not be built here: the fee left less than the minimum output.
  - The [2026-12-23 report](../2026-12-23-pq-guard-migration/README.md)'s native ML-DSA-44 spend of one output was 3,872 B: 67 a block.

### Script and account routes

For each route, the transactions per block are the least of:
- floor(capacity / size) for body bytes;
- floor(62,000,000 / declared memory);
- floor(40,000,000,000 / declared steps);
- floor(1,048,576 / reference-script bytes).

Examples, with the full table in `computed.tsv` (each row also says what the route moves):
- **Split ML-DSA-44 spend.** Bytes: 261,120 / 6,594 = 39. Memory: 62,000,000 / 6,100,000 = 10. Steps: 40,000,000,000 / 4,000,000,000 = 10. Ten a block, with both unit limits binding; the body is 25% full.
- **Split ML-DSA-65 spend.** Memory: 62,000,000 / 10,200,000 = 6. Steps: 40,000,000,000 / 6,900,000,000 = 5. Five.
- **ML-DSA-44 record verifier.** Memory: 62,000,000 / 14,700,000 = 4. Steps: 40,000,000,000 / 8,600,000,000 = 4. Four.
- **FN-DSA-512 script guard.** Memory: 62,000,000 / 13,300,000 = 4. Steps: 40,000,000,000 / 8,200,000,000 = 4. Bytes: 261,120 / 4,754 = 54. Four.
- **SLH-DSA script guard.** Memory: 62,000,000 / 8,929,000 = 6; steps 10; bytes 17. Six.
- **Ed25519 script guard.** Bytes: 261,120 / 4,958 = 52. By the ledger rule, 3 + 2 + 52 × 4,955 = 257,665 ≤ 262,144, where 53 would make 262,620. Memory 720, steps 291. Fifty-two.
- **Account, two transactions.** Reference rule: 261,120 / (16,637 + 9,486) = 9 pairs. Ledger rule: 10 pairs make 3 + 1 + 10 × (16,634 + 9,483) = 261,174 B. Nine or ten in one block; across blocks, see C1's pairs above.
- **Mainnet.**
  - Block steps fall to 20,000,000,000. The split ML-DSA-44 spend drops to 5 a block; the ML-DSA-44 record verifier, A1, the FN-DSA-512 guard and the split ML-DSA-65 spend drop to 2.
  - m1 (16,633 B) is over mainnet's 16,384-byte transaction limit. C2 (13,584 B) fits, 6 a block.
  - The script routes' transactions carry an ML-DSA-44 witness for the collateral; on mainnet that would be an Ed25519 witness. These mainnet figures are arithmetic on quantum-dingo's transactions, not mainnet transactions.

## Local network

### Network and load

- **Nodes.** Five nodes on magic 42. Each pool held a third of the stake.
  - Three Dingo 14accd2 nodes: a relay and two forging pools.
  - Two Scarab e519af4bb nodes: a forging pool and a follower.
- **Genesis.** quantum-dingo's, with these differences:
  - magic 42;
  - system start 2026-12-28T21:28:37Z;
  - 3,600-slot epochs with k = 10;
  - a 600-slot KES period;
  - maxLovelaceSupply 2,000,000 ada;
  - its own VRF parameter seed;
  - maxTxExUnits memory 16,500,000 (quantum-dingo's value since epoch 10).

  The block and transaction limits, fees, prices, f = 0.05, 1 s slots, and the post-quantum KES scheme with operational-certificate reuse are quantum-dingo's. No node logged an endorser block (operator's log search).
- **The population.** Before the windows, one chunk transaction and 262 fan-outs (62,307-62,309 B, 1,500 outputs of 1 ada each) placed outputs at native post-quantum keys:
  - 192,000 at an ML-DSA-44 key;
  - 192,000 at an SLH-DSA-SHA2-128s key;
  - 3,000 each at ML-DSA-65, ML-DSA-87 and FN-DSA-512 keys.

  The sweeps spent these outputs and paid one output each to another native key.
- **The split guard.**
  - The 2026-12-25 registration policy (9,468 B) and vault (7,651 B), byte for byte, as reference scripts.
  - One lab ML-DSA-44 key registered (21,773 B).
  - 600 outputs of 3 ada locked at the vault in one transaction (51,850 B).
  - One spend was evaluated against the relay before its window: 5,855,197 / 3,821,494,265 used, under the declared 6,000,000 / 4,000,000,000. Each spend paid its output to a native post-quantum key.
- **Submission.** Each window's transactions were built and signed before it.
  - A pusher sent them in two queues, alternately one for a Dingo pool and one for the Scarab pool, by local submission.
  - Each queue sent one transaction at a time and tried a refused one again after 0.5 s.
  - The other three nodes received them from their peers.
- **Records.** None of these logs or streams is published; the tables below are drawn from them.
  - Each node's adoption log records, and each producer's forge records and leader schedule.
  - The Scarab pool's leadership checks.
  - A chain-sync follower on the Dingo relay and one on the Scarab follower.
  - Every node's tip and mempool once a second (LocalTxMonitor).
  - The host's load and each container's CPU every 15 s.
- **The host.** One laptop-class host with 16 processors and 62 GiB, shared with other work: another local network of the same kind, and build containers.
  - In single 15-second samples their CPU use reached 4.2 processors during W1 and 15.4 during W3. No adoption time in those windows shows it.
  - The nodes ran in containers. This is not a benchmark.

### Windows

- **Window bounds.** Each window starts when the harness started its pusher. They end as follows (`measurements/window-bounds.tsv`):
  - W1 and W3: when the pusher exited after its last acceptance.
  - W2: at its last accepted submission.
  - W4 (six transactions offered at once): when the harness saw every node's mempool empty. W4 has no separate drain.
- **Drains.** Each drain runs from its window's end to the harness's first sight of every mempool empty.
- **Block membership.** A block belongs to a window when its slot starts in the half-open interval [start, end).
- **Files.** Per-block rows are in `measurements/blocks.tsv`. The sums, recomputable with `aggregate.py`, are in `measurements/windows.tsv`, and the submission counts in `measurements/submissions.tsv` (all measured).

| Window | Route | Seconds | Blocks: Dingo / Scarab | Route transactions | Source outputs consumed | Per block | Body, % of 262,144 B | Declared units, % of the block's | Transactions / s | Source outputs / s |
|---|---|---|---|---|---|---|---|---|---|---|
| W1 | ML-DSA-44 sweeps of 1,600 inputs (64,206-64,330 B) | 531.296 | 28: 17 / 11 | 112 | 179,200 | 4 in every block | 98.08-98.16 | - | 0.2108 | 337.29 |
| W1 drain | | 54.488 | 2: 2 / 0 | 8 | 12,800 | 4 | 98.09-98.16 | - | | |
| W2 | SLH-DSA-SHA2-128s sweeps of 1,500 inputs (64,685 B) | 393.539 | 25: 16 / 9 | 100 | 150,000 | 4 in every block | 98.70 | - | 0.2541 | 381.16 |
| W2 drain | | 138.092 | 5: 2 / 3 | 18 | 27,000 | 4; the last block 2 | 49.35-98.70 | - | | |
| W3 | split ML-DSA-44 spends (6,558-6,560 B) | 1,274.505 | 58: 45 / 13 | 580 | 580 | 10 in every block | 25.02-25.03 | memory 96.77, steps 100.00 | 0.4551 | 0.4551 |
| W3 drain | | 96.800 | 2: 2 / 0 | 20 | 20 | 10 | 25.03 | as W3 | | |
| W4 | mixed: 2 sweeps each of ML-DSA-65 (62,059 B), ML-DSA-87 (64,017 B) and FN-DSA-512 (58,361 B), 1,500 inputs each | 29.555 | 2: 1 / 1 | 6 | 9,000 | Dingo: the four ML-DSA sweeps (252,160 B, 96.19%); Scarab: the two FN-DSA sweeps (116,728 B, 44.53%) | | - | | |

- **Before each slot.** In W1 to W3 the forger's mempool, at its last sample before the slot, always held at least a block's worth:
  - W1 and W2: 8 sweeps on the Scarab pool, 11-16 on the Dingo pools.
  - W3: 20 spends on the Scarab pool, 20-158 on the Dingo pools.
- **Admission.** Per queue (`measurements/submissions.tsv`):
  - The Dingo pool refused 902, 659 and 904 attempts in W1 to W3, and accepted every one of those transactions on a later attempt.
  - Every submission to the Scarab pool that was answered was accepted at its first attempt, some after a wait.
- **W2's last sweeps.** Of the 128 sweeps built, the pusher attempted 119 and 118 were accepted.
  - The 119th, the 55th of the Scarab pool's queue, was still waiting for an answer when the harness's client timed out after 120 s. The timeout fell in a 111-second gap between the blocks at slots 2943 and 3054; no pool led any of the 110 slots between them.
  - The harness did not reconnect, and its later attempts on that connection failed at once.
  - The queue's last nine sweeps were never attempted. W2 ends at the last accepted submission.
- **W3's admission.** The two queues took very different times to be admitted:
  - The Dingo pool accepted its 300 spends in 7 min 39 s; its mempool held up to 158 spends.
  - Scarab's mempool holds two blocks' units, 20 spends. Its 300 local submissions took 21 min 13 s, while its mempool also held spends relayed from the Dingo nodes.
  - From 22:37:06Z every node's mempool held 10 to 20 spends, and every block was still full.
- **W4** shows only that both implementations forged and adopted blocks of these sweeps. Six sweeps cannot keep blocks full for a window.

### Against the computed limits

- **Transactions per block.** Every block of W1 to W3 held the computed number for its transactions: 4 sweeps at their input count, or 10 split spends. Both implementations forged such blocks: Scarab 11, 9 and 13 of them, Dingo 17, 16 and 45. The drains and W4 were not at the limit throughout.
- **Outputs per block.** The sweeps built, not the block, set 6,400 and 6,000 source outputs a block: the sweeps had 1,600 and 1,500 inputs.
  - With every input at 38 B, the computed maximum is 6,470 (reference rule) or 6,496 (ledger rule) for ML-DSA-44, and 6,032 or 6,059 for SLH-DSA.
  - At this population's average input it is about 6,502 or 6,528, and 6,062 or 6,088.
  - A fifth sweep of these sizes does not fit: five sweeps of over 64,000 B exceed 262,144 B.
- **The rate.** Source outputs consumed per second = outputs per block × blocks per second.
  - Blocks came at 0.0527, 0.0635 and 0.0455 a second in W1 to W3, against f = 0.05 a slot: the leader schedule's chance over windows of 531.296, 393.539 and 1,274.505 s.
  - At exactly f the computed rates are 320 and 300 source outputs a second for W1 and W2, and 0.5 spends a second for W3. Measured: 337.29, 381.16 and 0.4551.
- **Mempool admission** never left a forger short (above). In W3 it set how fast the Scarab pool's queue entered the network, not what the blocks held.
- **Forge records.** Each issuer's own forge record came after the slot's start:
  - Dingo pools: 0.13-0.39 s; at most 2.70 s, for one of the six W2 blocks noted below.
  - Scarab pool: 0.005-0.055 s.

  The two implementations log different events, so these figures do not compare forging speed.

### Time from slot start to adoption

Seconds from the slot's start to each node's adoption log record, p50 / p90 / max over the window's blocks (measured). Some notes on the measure:
- All nodes ran on one host, so their clocks agree.
- The figures include forging and the issuer's adoption of its own block.
- Quantiles are taken as `aggregate.py` says.
- A shared laptop-class host and containers: not a benchmark.

| Window (blocks, body) | Dingo relay | Dingo pool1 | Dingo pool2 | Scarab pool | Scarab follower |
|---|---|---|---|---|---|
| W1 (28, 257 KB) | 0.83 / 0.88 / 0.90 | 0.54 / 0.89 / 0.91 | 0.53 / 0.83 / 0.89 | 0.76 / 0.81 / 0.87 | 0.76 / 0.82 / 0.96 |
| W2 (25, 259 KB) | 0.80 / 4.35 / 5.19 | 0.51 / 3.03 / 6.41 | 0.79 / 3.99 / 5.23 | 0.72 / 3.81 / 4.78 | 0.73 / 3.70 / 4.99 |
| W3 (58, 66 KB) | 0.35 / 0.44 / 0.51 | 0.26 / 0.42 / 0.52 | 0.28 / 0.42 / 0.50 | 0.32 / 0.43 / 0.55 | 0.37 / 0.47 / 0.56 |

- **Six W2 blocks adopted later.** Six of W2's blocks (slots 2806-2888) were adopted by nodes other than their issuer 1.623-6.413 s after their slot. Adoptions of the other 19 blocks came within 0.97 s. The host was shared (above).
- **The Scarab pool's leadership checks** (`measurements/scarab-timing.tsv`, summary rows only).
  - In every window and drain it checked every slot.
  - In W1 to W3, lateness was 1 ms at p50 and 2-7 ms at p99, with a maximum of 53-109 ms (W4: 4 ms; the drains: 2-59 ms). The run's maximum, 580 ms, was outside the windows.
  - It logged one starvation line in the windows, at 22:16:24Z, within the span of those six blocks; the follower logged two (22:15:58Z, 22:16:36Z).
  - For comparison, Scarab issue #1971 (open) reports a 4-hour run on 2026-12-24, at an earlier build (35c62b467), with blocks 85% full on average. It saw lateness up to 1,348 ms (p99 115 ms) and 86 starvation lines. These windows were 0.5-21 minutes long.

### Leader slots and the exported chain

- **The exported chain.** The chain exports from the Dingo relay and the Scarab follower agree hash for hash, transaction ids included: 230 blocks, `measurements/blocks.tsv`.
  - They were taken when the tip was at slot 4756 (block 229).
  - The network went on. At the last tip sample (22:49:26Z) all five nodes were at slot 4817 on one hash.
- **Leader slots in the windows and drains** (`measurements/led-slots.tsv`, from the producers' log records).
  - All 122 distinct slots with a producer's forge record are represented on the exported chain.
  - Slot 4480 (W3) has two producer records, a Dingo pool's and the Scarab pool's. The exported chain holds one block at that slot, the Scarab pool's, and all five nodes logged adopting that hash.
- **Rollbacks and refusals.** These are operator observations from the unpublished follower streams and logs:
  - The two chain-sync followers recorded no rollback in any window or drain, and none deeper than one block outside them.
  - A search of every node's log found no refused block.

## Time for one route to process N outputs or accounts (projected)

T(N) = N / (n × f / L) seconds, where n is the outputs or accounts per block from the tables above, f the active-slot coefficient and L the slot length. If a share s of whole blocks over time holds only the route's transactions, T = N / (s × n × f / L). A fixed share of every block's capacity can give less, because transactions are indivisible: 10% of the reference rule's 261,120 B is 26,112 B, too little for one W1 sweep.

This assumes:
- every slot with a leader adds a block holding only that route's transactions, and enough of them wait in every producer's mempool;
- the block rate is f per slot: forks and missed slots lower it;
- for sweeps, each key holds hundreds of outputs, which is what the tabled n needs.

It is arithmetic, not a measurement. Mainnet has no native post-quantum witnesses, so its sweep rows are not a mainnet capability.

At f = 0.05 and L = 1 s, a chain adds 180 blocks an hour (computed), and T per million = 10^6 / (180 n) hours. The second column says what N counts.

| Route | N counts | quantum-dingo: n | hours per million | mainnet parameters: n | hours per million |
|---|---|---|---|---|---|
| ML-DSA-44 sweep, every input 38 B / 36 B | outputs already under a native post-quantum key, consumed | 6,470 / 6,829 | 0.86 / 0.81 | 1,742 / 1,839 | 3.19 / 3.02 |
| SLH-DSA-SHA2-128s sweep | the same | 6,032 / 6,367 | 0.92 / 0.87 | 1,105 / 1,165 | 5.03 / 4.77 |
| FN-DSA-512 sweep | the same | 6,698 / 7,070 | 0.83 / 0.79 | 2,084 / 2,200 | 2.67 / 2.53 |
| ML-DSA-44 sweep, 2 outputs per key | the same | 134 | 41.5 | 44 | 126 |
| Split ML-DSA-44 spend | outputs under a post-quantum script guard, spent | 10 | 556 (23.1 days) | 5 | 1,111 (46.3 days) |
| ML-DSA-44 record verifier | the same | 4 | 1,389 (57.9 days) | 2 | 2,778 (115.7 days) |
| FN-DSA-512 script guard | the same | 4 | 1,389 (57.9 days) | 2 | 2,778 (115.7 days) |
| Ed25519 script guard spend | outputs leaving a classical (Ed25519) guard for a post-quantum one | 52 | 107 | 17 | 327 |
| Accounts, one transaction each (C2) | classical accounts moved to post-quantum keys | 19 | 292 (12.2 days) | 6 | 926 (38.6 days) |

- **The rows of the first kind.** Only the Ed25519 guard and C2 rows count something leaving a classical credential.
- **Mainnet guard spends.** On mainnet a classical output would reach a post-quantum script guard through an ordinary transaction witnessed by an Ed25519 key. That transaction is not computed here. The split ML-DSA-44, record-verifier and FN-DSA-512 rows count spends of outputs already under a post-quantum guard.
- **Counts.** Counts of mainnet UTxOs or accounts are not given here; the table is per million.
- **The measured window.** On the local network the ML-DSA-44 window consumed 179,200 source outputs in 531.296 s: 337.29 a second, the hourly equivalent of 1.21 million (measured; 320 a second computed at exactly f).

## Compared with Dingo's post-quantum devnet measurement

Dingo issue [blinklabs-io/dingo#7792](https://github.com/blinklabs-io/dingo/issues/7792) (opened 2026-12-15 by wolf31o2, last updated 2026-12-26, read 2026-12-28) measured Dingo-only classical and post-quantum devnets. Each had 3 pools and a relay on one 128-core host, 1 s slots, 30 minutes, and a transaction pump at 5 tx/s.
- **Praos, f = 0.3, Dingo 8ba8b5f4e.**
  - Header 24,757 B (853 B classical).
  - Block mean 95.7 KB (p95 210 KB); transaction 3,849 B (97% witness).
  - 8,565 of 8,816 submitted transactions included.
  - Adoption on another node 76 ms p50 after the producer's.
- **Leios, f = 0.05, Dingo 477c743a5.** An endorser block holds about 67 post-quantum transactions under maxEndorserBlockTxsSize 260,000 B; 845 of 8,578 transactions were included, about 0.5 tx/s.

What differs here:
- **Header.** Headers measured here were 22,161-22,208 B, and 23,723-23,774 B on each issuer's first block, which carries its operational certificate. This network copied quantum-dingo's KES scheme (`hashed-compact-sum6-fn-dsa-512`) and operational-certificate reuse; the issue's configuration was not compared.
- **Load.** The issue's Praos blocks were not full at 5 tx/s; here every block of W1 to W3 (drains excluded) was at the computed limit. Transactions per second are not the measure for a sweep: one witness covers 1,500-1,600 inputs, so 0.21 tx/s consumed 337 source outputs a second.
- **Leios.** quantum-dingo's public configuration bundle says its endorser blocks are off; none were made here.
- **Adoption.** The issue measures adoption on another node from the producer's adoption; this report measures it from the slot's start, forging included. The two are not compared.

## Reproduce

- **The computed tables.** `computed.tsv`, `sweeps.tsv` and `measurements/per-key.tsv` follow by the arithmetic above from the inputs listed in each row. `measurements/calibration.tsv` gives the measured sizes they start from, with the size model beside each.
- **The window figures.** `python3 aggregate.py` recomputes `measurements/windows.tsv` from `measurements/blocks.tsv` and `measurements/window-bounds.tsv`. It reads only and prints the table, by these rules:
  - half-open intervals by slot start;
  - unrounded elapsed seconds;
  - quantiles at zero-based index round(p × (N − 1)), halves to even.
- **What each measured column is.**
  - `forged_s`: the issuer's own forge log record (Dingo `block produced successfully`, Scarab `forged`) minus the slot's start.
  - `adopt_s_*`: the node's adoption log record (Dingo `chain extended, new tip`, Scarab `extended` or `adopted`) minus the slot's start.
  - `issuer_mempool_*`: the issuer's last LocalTxMonitor sample before the slot.
- **The scripts.** The split, record-verifier, FN-DSA-512 and account scripts are published with their reports. This run used the 2026-12-25 split policy and vault byte for byte (hashes `d56f83d1…` and `1fa7b62f…`).
- **What is not published.** The transaction builder and harness, the keys, the local run's transactions, its logs and its follower streams. The transactions were built from a fan-out population (1,500 outputs of 1 ada per fan-out transaction) and swept offline before each window.

## What this does not show

- **A rate of leaving classical credentials.** The measured windows consumed outputs already under post-quantum keys, or under a post-quantum script guard. No window moved outputs or accounts out of a classical credential; those routes are computed only.
- **A wide-area network.** All five nodes ran in containers on one shared laptop-class host (16 processors), with another local network running beside them. Propagation here is between processes on one machine, and adoption times are not a benchmark.
- **The Haskell node.** It was not run; the reference rule is Scarab's mirror of it. Where agreement between implementations is stated, it is between Dingo 14accd2 and Scarab e519af4bb, and only for what both did on this network. Dingo's evaluator and the transaction builder share plutigo.
- **Devnet parameters.** The local network used quantum-dingo's block and transaction limits but a 3,600-slot epoch and k = 10. So the next epoch's leader schedule was computed every hour here, against once a day on quantum-dingo.
- **Mainnet.** Mainnet has no native post-quantum witnesses and is at protocol 11. Its rows are arithmetic with its public parameters on this network's transactions.
- **Routes not run.** None of these was run under load; their rows are computed from the earlier reports' transactions:
  - the Ed25519, SLH-DSA, one-transaction ML-DSA-44 and FN-DSA-512 script guards;
  - the split ML-DSA-65 spend;
  - the account routes.
- **Wallet behaviour.** A real population has many keys with few outputs each and mixed output indexes; the measured windows used keys holding 3,000 to 192,000 outputs each.
- **Other traffic.** Blocks held only this report's transactions.
- **Leadership-check percentiles.** Only their summary rows are published.
- **Not reviewed or audited.** The scripts are unaudited, and everything ran with test funds.

## Files

- **`computed.tsv`**: one row per script and account route and network, giving:
  - what one transaction moves;
  - size, declared or used units (with the declared figure's status);
  - the per-limit counts, the binding limit and transactions per block;
  - per hour and hours per million;
  - each row's source.
- **`sweeps.tsv`**: native sweeps per algorithm, network, rule and input size: w, and the per-transaction and per-block maxima.
- **`aggregate.py`**: recomputes `measurements/windows.tsv` (read-only).
- **`measurements/per-key.tsv`**: outputs per block when each key holds m outputs.
- **`measurements/calibration.tsv`**: sweeps built offline at 1 to 1,681 inputs, giving size, the size model and its difference, fee, and witness bytes.
- **`measurements/blocks.tsv`**: every block of the exported chain, giving:
  - window, slot, hash, issuer and implementation;
  - transactions, route and inputs;
  - body and header bytes, and declared units;
  - the issuer's mempool before the slot;
  - the issuer's forge record and the adoption time on each node after the slot's start.
- **`measurements/window-bounds.tsv`**: each window's start and end, and what each records.
- **`measurements/windows.tsv`**: per window, giving:
  - blocks by implementation;
  - route transactions and inputs;
  - rates and fill;
  - adoption quantiles per node.
- **`measurements/submissions.tsv`**: per window and queue, giving:
  - files queued, attempted, accepted, timed out and not attempted;
  - attempts, refused by the node or failed in the harness;
  - the first attempt and last acceptance.
- **`measurements/led-slots.tsv`**: every slot led in the windows and drains, giving:
  - the producer's log record;
  - whether its block is on the exported chain;
  - the exported chain's block at that slot otherwise.
- **`measurements/scarab-timing.tsv`**: the Scarab producer's leadership-check lateness, slots without a check, and starvation lines, per window.
