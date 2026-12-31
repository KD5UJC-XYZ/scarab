<!-- SPDX-License-Identifier: Apache-2.0 -->
# Scalus second-VM and Conway ledger-rules evaluation

**Status: Phases 1a–4b devnet, offline-harness, and `import-scalus-db` stages implemented (`--plutus-vm scarab|scalus` wired into `node`, default `scarab`; dual-follower `e2e`, `pool --plutus-load --plutus-vm scalus`, and Shelley–Conway `pool-eras` on both VMs passing; Path A `import-scalus-db` implemented; full Level 4 1,451-epoch Preview and 321-epoch preprod genesis replays pass on a patched build of Scalus master ([evidence log, part 6](../compatibility/evidence-log-6.md)) and remain to be run on a Scalus release, expected `1.6.0`; block production with Scalus: [ADR 0027, amendment of 2026-12-25](../adr/0027-own-uplc-evaluator-as-a-correctness-backend.md#amendment-2026-12-25-block-production-with-scalus-waits-for-the-full-scalus-mode)).**
Tracks [#43](https://github.com/KD5UJC-XYZ/scarab/issues/43) alongside
[ADR 0027](../adr/0027-own-uplc-evaluator-as-a-correctness-backend.md) and
[ADR 0020](../adr/0020-plutus-native-crypto-through-scalus-crypto-jni.md).

This document records the executed three-way comparison between unmodified upstream Scalus
(`org.scalus:scalus_3` and `org.scalus:scalus-cardano-ledger_3`), Scarab's own evaluator and
Conway ledger rules, and the pinned Haskell reference, together with the concrete modularity seams
identified for potential upstream collaboration on `scalus-cardano-ledger`.

## 1. Module and dependency boundary

- `plutus-scalus` depends downstream on `plutus` and `org.scalus:scalus_3` (Maven Central `1.5.0`
  by default, with an opt-in snapshot evaluation lane `SCARAB_SCALUS_SNAPSHOT=1` pinned via
  `project/scalus-snapshot.json` and `scripts/scalus_snapshot.py` to
  `1.5.0+411-75139a64-SNAPSHOT`, forbidden on release builds; every measurement below on
  "the snapshot" is of the pin before it, `1.5.0+339-86b3bfa6-SNAPSHOT`, except the one of scalus#589). It is wired into `node` behind the
  opt-in `--plutus-vm scalus` flag (`--plutus-vm scarab` remains the default); `uplc`, `plutus`,
  and `ledger` stay free of `org.scalus`.
- `scalus-ledger-eval` (in `tools/`) is an isolated evaluation-only module depending on `plutus-scalus`,
  `ledger`, `storage`, `tools`, and `org.scalus:scalus-cardano-ledger_3`. On the snapshot lane,
  both `scalus_3` and `scalus-cardano-ledger_3` (JAR and POM) plus `scalus-crypto-jni` are
  verified against the SHA-256 digests pinned in `project/scalus-snapshot.json`.
- `scalus-ledger-eval` stays permanently off `node`'s runtime classpath and release inventory,
  enforced by the sbt `checkUplcClasspath` task (which forbids all `org.scalus` artifacts on
  `uplc`, `plutus`, and `ledger`, and forbids `scalus-cardano-ledger`, `scalus-ledger-eval`,
  `bloxbean`, `cardano-client-lib`, `scribe`, and `sttp` on `node`) and
  `ScalusLedgerIsolationSuite`.
- Native crypto diversity follows Option 2b: `ScalusNativeCrypto` verifies Scalus's bundled
  `CryptoJni` lazily at start-up only when `--plutus-vm scalus` is selected, while Scarab's own
  `StrictEd25519`, BouncyCastle, and `jblst` remain unchanged on consensus, witnesses, and the
  default `--plutus-vm scarab` path. `node`'s assembly manifest opens
  `java.base/jdk.internal.util` for `java -jar` invocations, and `node`, `tools`, and
  `scalus-ledger-eval` fork `runMain` with `jdk25Flags` and
  `--add-opens=java.base/jdk.internal.util=ALL-UNNAMED`.

## 2. Three-way Plutus VM evaluation (`plutus-scalus` and NDC)

Quiet-host `uplc-conformance` and `uplc-turbo` measurements are recorded in
[Rewards, parallel Plutus and script decoding](../performance/rewards-and-evaluation.md) (section
78, `perf-84`). Across the Phase 2–3 corpora (measured separately on both lanes in
`ScalusThreeWayEvaluationSuite` and the NDC runners):

| Corpus | Scarab `uplc` | Scalus `1.5.0` | Scalus `1.5.0+339-86b3bfa6-SNAPSHOT` |
|---|---|---|---|
| NDC `uplc-conformance` (1,064 vectors) | 1,063 / 1,064 (99.90%) | 1,059 / 1,064 (99.53%) | 1,063 / 1,064 (99.90%, 0 pairwise diffs vs Scarab) |
| NDC `uplc-turbo` (3,997 mainnet programs) | 3,996 / 3,997 passed limits, 0 failed | 3,991 / 3,997 passed limits, 0 failed, 0 budget diffs | 3,991 / 3,997 passed limits, 0 failed, 0 budget diffs |
| Upstream Flat conformance `1.70.0.0` (906) | 906 / 906 exact | 904 / 906 verdict; 677 / 679 exact budget (2 `case` on `Data` ledger-gate diffs) | 904 / 906 verdict; 677 / 679 exact budget |
| Upstream Flat conformance `1.71.0.0` / `1.72.0.0` / `1.73.0.0` | 906 / 906 (`1.71.0.0`) | `1.71`: 904 / 906 verdict, 677 / 679 exact budget | `1.71`: 906 / 906 verdict (679 / 679 exact budget); `1.72`: 908 / 908 (679 / 679); `1.73`: 999 / 999 (752 / 752) |
| `PlutusBoundaryCorpus` (477) | 477 / 477 | 477 / 477 (0 diffs) | 477 / 477 (0 diffs) |
| `uplc-generated` (3,000 PV 5–11 scripts) | 3,000 / 3,000 | 2,970 / 3,000 stage; 1,200 / 1,218 exact budget; 5 `Unsupported` (`Data.Constr` negative-tag `AssertionError`) | 2,975 / 3,000 stage; 1,204 / 1,218 exact budget; 0 `Unsupported` |
| `plutus-unlifting-bounds` (F20, 426) / `plutus-writebits-limit` (F21, 8) | 426 / 426; 8 / 8 | 426 / 426 admission, 286 / 426 exact (140 PV 11 diffs); F21 open on `1.5.0` | 426 / 426 exact; 8 / 8 |
| `leios-testnet-chain-scripts` (273 PV 12) | 273 / 273 | Typed `ReleaseUnsupported` (expected on `1.5.0`) | 273 / 273 verdict and exact budget (0 diffs) |
| `genesis-cost-models` (F22, 5,661 observations: 111 scripts under 51 extreme and varied-length models) | 5,661 / 5,661 | 5,155 / 5,661 exact; 506 stage diffs (`391` `success->budget`, `115` `evaluation->budget`); 0 `Unsupported` | 5,155 / 5,661 exact; 506 stage diffs; 0 `Unsupported` |
| `plutus-text` (F23, 9 parse, 12 pack, 5 strict UTF-8 decode) | 9 / 9; 12 / 12; 5 / 5 | parse 1 / 9, packParse 4 / 12, packVm 12 / 12, strictDecodeUtf8 5 / 5 | parse 6 / 9, packParse 8 / 12, packVm 12 / 12, strictDecodeUtf8 5 / 5 |

Key takeaways:

- **Snapshot closes the `1.5.0` NDC and `uplc-generated` defects:** `1.5.0` failed 4 NDC vectors that the snapshot passes
  (F13 `constrData` negative and `> Word64` tags, F21 two 4,097-byte `writeBits` cases) and
  surfaced 5 `Data.Constr` negative-tag `AssertionError` defects on `uplc-generated`.
  `1.5.0+339-86b3bfa6-SNAPSHOT` resolves all of those (0 `Unsupported` on `uplc-generated`, 0
  pairwise diffs vs Scarab across all 1,064 NDC `uplc-conformance` vectors, and 273 / 273 exact
  verdict and budget parity on PV 12 Leios chain scripts).
- **An empty list of another element type:** Scalus `1.5.0` and `1.5.0+339-86b3bfa6-SNAPSHOT` take one where the
  reference fails the script, in `constrData`, `mapData`, `listData`, `writeBits` and the two `multiScalarMul`
  ([scalus#589](https://github.com/scalus3/scalus/issues/589)). `1.5.0+411-75139a64-SNAPSHOT` has the fix, so
  `--plutus-vm scalus` on `1.5.0` differs from the reference there and on that snapshot does not.
  `ScalusThreeWayEvaluationSuite` tests it on every Scalus but `1.5.0`, where it skips the test.
- **Flat conformance runs under each release's own default cost model.** An earlier revision built the
  Scalus machine from Scalus's defaults and reported 31 budget differences on `1.71` and `1.72`
  and 104 on `1.73`; they were the harness's, not Scalus's
  ([scalus#565](https://github.com/scalus3/scalus/issues/565)). The snapshot has none on `1.71` to `1.73`.
- **Exact mainnet budget parity:** all 3,997 mainnet `uplc-turbo` programs produced identical CPU
  and memory execution units across Scarab, Scalus `1.5.0`, and Scalus snapshot (`0` budget diffs).
- **Elapsed-time shape:** on 3,996 of the 3,997 mainnet programs, Scalus snapshot takes 29.4% less
  elapsed time (`292.43 ms` vs `414.35 ms`) and allocates 13.3% less (`1.403 GB` vs `1.618 GB`)
  than Scarab; one single giant squaring program (`perf-78`) accounts for `332.92 ms` / `1,630.00 MB`
  in Scalus vs `128.93 ms` / `288.45 MB` in Scarab's NTT multiplier.
- **Remaining open findings on snapshot (all verified in `ScalusThreeWayEvaluationSuite`):**
  - **F24 (non-BMP UTF-8 string costing in variants A–C):** Scalus overcharges non-BMP strings in
    variants A, B, and C (V1 PV 8, V2 PV 10, V3 PV 10) using UTF-16 `.length`, which flips
    `Success -> OutOfBudget` at the exact Haskell budget (variant D/E PV 11 control matches exact
    budget).
  - **F22 (extreme cost-model arithmetic):** 506 of 5,661 extreme / varied-length cost-model
    observations transition from `success` or `evaluation` to `budget` (`0` backend crashes or
    `Unsupported`). Every one runs under a list holding the `Int64` minimum
    (`*-all-min`, `*-mixed-1` to `-3`); the rows are
    [recorded](../../plutus-scalus/src/test/resources/genesis-cost-models-diffs.jsonl) and the suite
    requires exactly them.
  - **F23 (textual UPLC string escapes):** snapshot improves `UplcParser` from 1 / 9 to 6 / 9
    parse and 4 / 12 to 8 / 12 pack-parse; remaining diffs are surrogate codepoints and `\u{...}`
    unicode-extension escapes (`packVm` 12 / 12 and `strictDecodeUtf8` 5 / 5 pass on both lanes).

## 3. Three-way Conway ledger-rules evaluation (`scalus-ledger-eval`)

`scalus-ledger-eval` compares Scarab's Conway rules, Scalus's `CardanoMutator` (`1.5.0` and
`1.5.0+339-86b3bfa6-SNAPSHOT`, both executed through the final harness), and the Haskell reference
across four independent corpora. Both Scalus lanes produced identical results:

| Corpus | Cases | Scarab vs Haskell | Scalus (`1.5.0` and snapshot) vs Haskell | Notes |
|---|---|---|---|---|
| Recorded Conway script contexts (`fixtures/reference/recorded-contexts`) | 25 collected txs (68 scripts) + 2 `NoRedeemer` voter txs | 68 / 68 pointer-matched scripts; 2 / 2 `NoRedeemer` refusals | 68 / 68 pointer-matched scripts; 2 / 2 `ExactSetOfRedeemersValidator` refusals | Exact SHA-256 parity of `ScriptContext` V1/V2/V3 per `(RedeemerTag, index)` and exact missing voting pointers |
| Dugite Conway PV 11 `LEDGER` (`fixtures/dugite-conway/ledger-vectors-pv11.tar.gz`) | 932 (839 accept, 93 reject) | 930 / 930 decoded verdicts; 839 / 839 complete `LedgerState` post-states (incl. `instantStake` and `lastEbAnnouncement`) | 926 / 926 bridged verdicts; 287 / 836 full `rules.State` post-states (836 / 836 excluding `stakeDistribution`, 549 `stakeDistribution`-unchanged); 926 / 926 pairwise | Scarab refuses 2 PV 13 proposals at decode (`test_5970`, `test_5974`, both Haskell-rejected); Scalus hits 4 pinned Borer decode limits and leaves `stakeDistribution` unchanged in `CardanoMutator.transitAll` (below) |
| Dugite Conway PV 11 `NEWEPOCH` (`fixtures/dugite-conway/newepoch-vectors.tar.gz`) | 533 | 533 / 533 exact full-state match | Unexecuted in Phase 3 (see section 4) | Scalus's `EpochTransition` lives in `epoch.internal`; left unexecuted to avoid coupling to an internal API |
| Pinned Amaru / NDC `ledger-rules` corpus (`scripts/conformance/pins.json`) | 368 | 368 / 368 (0 unjudged) | 236 reached `CardanoMutator.transitAll` (`236 / 236` verdict agreement: `75 / 75` accept, `161 / 161` refuse, with `111 / 161` refusals containing the expected predicate and `50 / 161` without it); `21` decode failures (`3` expected `DecodingFailure`, `18` unexpected); `111` unbridged; `0` exec errors | All 129 unbridged/unexpected-decode gaps come from 3 Borer CBOR decoder gaps; 50 of 161 rule refusals omit the expected predicate name (below) |

### Concrete gaps observed in `scalus-cardano-ledger`

Zero accept/reject disagreements occurred on any transaction that decoded and bridged cleanly
(`926 / 926` on Dugite and `236 / 236` reaching rules + `3 / 3` expected decode failures on Amaru).
The observed differences fall into three distinct categories:

1. **Post-state `stakeDistribution` not updated by `CardanoMutator.transitAll` (549 / 836 Dugite
   accepted transitions):** On all 836 bridged accepted Dugite transitions, Scalus matches Haskell
   on 100% of every other `rules.State` field (`utxos`, `fees`, `deposited`, `donation`, complete
   `certState` including `stakePools`, `futureStakePoolParams`, `deposits`, `retiring`, and
   `vrfKeyHashes`, and complete `govState` including full `proposals`, `committee`, `constitution`,
   and `roots`). On the 549 transitions where Haskell updates `instantStake` (for example `test_1`,
   where Haskell updates the credential-stake map from empty to one credential holding
   `100,000,000` lovelace), `CardanoMutator.transitAll` leaves `state.stakeDistribution` unchanged,
   yielding `287 / 836` full `rules.State` equality.
2. **Rule-level refusal predicates (50 / 161 Amaru refusals reaching rules):** All 236
   transactions that reach `CardanoMutator.transitAll` match Haskell's accept/reject verdict
   (`75 / 75` accepted, `161 / 161` refused); `111 / 161` refusals contain Amaru's expected
   predicate name, while `50 / 161` return a refusal without that name, which can be another name for
   the same failure or another failure (on `00171` both voter checks fail: Scalus returns
   `UnelectedCommitteeVoters` where Amaru expects `VotersDoNotExist`).
3. **Four narrow Borer CBOR decoder gaps (4 Dugite `LEDGER` + 129 Amaru unbridged/unexpected-decode
   fixtures):**
   - **Indefinite-length CBOR maps (`0xbf`) on `TransactionOutput` (118 / 368 Amaru fixtures):**
     Scalus's Borer `TransactionOutput` decoder rejects valid indefinite-length Babbage map outputs
     (`Expected Array or Map for TransactionOutput`), blocking 106 initial-UTxO outputs (unbridged)
     and 12 transaction-body outputs (unexpected decode failure: 6 Haskell-accepted and 6
     Haskell-rejected).
   - **Unsigned `Word64` amounts above `Long.MaxValue` (3 Dugite `LEDGER` + 10 Amaru fixtures):**
     Borer raises `Expected Long but got OverLong` on valid CBOR `uint64` values in
     `[2^63, 2^64 - 1]` inside `ProposalProcedure` (`test_5223`–`test_5225` in Dugite and 4 Amaru
     unbridged initial states: `00210`, `00211`, `00212`, `00217`), initial-UTxO `TxOut`
     large-asset quantities (1 Amaru unbridged fixture: `00382`), and transaction
     fees/outputs/asset quantities (5 Amaru unexpected decode failures: 4 expecting
     `ValueNotConservedUTxO` (`00297`, `00298`, `00301`, `00302`) and 1 expecting
     `InsufficientCollateral` (`00381`)).
   - **Unsigned `Word32` `ProtocolVersion` minor field (1 Dugite `LEDGER` case):** `test_5968`
     carries protocol minor version `2,609,581,943` (`> Int.MaxValue`), raising
     `Expected Int but got Long` in `ScalusTransaction` decoding.
   - **Empty transaction input set rejected at decode time (1 Amaru fixture, `00074`):** Scalus
     rejects an empty input set during CBOR decoding (`Empty list found, expected non-empty`)
     rather than reporting the ledger predicate `InputSetEmptyUTxO`.

## 4. Modularity and runtime-integration seams for upstream collaboration

To evaluate whether Scarab could share or integrate `scalus-cardano-ledger` rules or collaborate
upstream on a reusable runtime boundary, `scalus-ledger-eval` inspected the published
`scalus-cardano-ledger_3` POM and public API surface. Four concrete seams currently separate pure
ledger validation from full-node runtime integration:

1. **Pure STS module split from off-chain/network runtime dependencies:** `scalus-cardano-ledger`
   currently pulls compile-scope runtime dependencies on Bloxbean `cardano-client-lib`, `sttp`
   HTTP client, and `scribe` logging. Extracting pure Conway STS rules (`CardanoMutator`,
   ledger state types, and Borer codecs) into a lean artifact with zero HTTP/logging/Bloxbean
   dependencies would allow node runtimes to adopt rules without widening their shipping SBOM.
2. **Stable public pure-STS epoch transition API:** Scalus's `EpochTransition` is callable from
   `scalus.cardano.ledger.epoch.internal` (upstream's own conformance test imports those internal
   types directly), so the obstacle is API stability and state-type translation rather than
   technical inaccessibility. Promoting a minimal public pure-STS boundary for `NEWEPOCH` would
   let external runtimes and conformance harnesses run epoch transitions without depending on an
   `internal` package.
3. **Pluggable UTxO / ledger-state lookup and immutable execution context:** `rules.State`
   currently requires an in-memory `Map` of the full UTxO set and `rules.Context` mutates fee
   state in place. Abstracting UTxO reads behind a small lookup trait (or read-set view) and
   keeping `Context` immutable would let disk-backed UTxO-HD nodes invoke Scalus rules without
   materialising the full UTxO table in heap.
4. **Forward Dijkstra / Plutus V4 alignment:** tracking the next protocol-version transition
   (key-hash and native-script guards, list encoding, V4 on-chain types and `ScriptContext`, and
   Plutus V4 guards) across both `scalus-cardano-ledger` and Scarab's Dijkstra rules keeps
   three-way cross-checks current as Conway transitions to Dijkstra.
