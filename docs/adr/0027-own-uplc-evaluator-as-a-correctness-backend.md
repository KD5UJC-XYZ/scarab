# 0027. Scarab's own UPLC evaluator, an opt-in correctness backend with no Scalus in it

- **Status**: Accepted; amended 2026-11-15 (sole evaluator, protocol 12), 2026-12-04 (release per build), 2026-12-14 ([opt-in compatible Scalus VM](#amendment-2026-12-14-re-adopting-scalus-as-an-opt-in-compatible-second-vm)), and 2026-12-25 ([no block production with the Scalus VM alone](#amendment-2026-12-25-block-production-with-scalus-waits-for-the-full-scalus-mode))
- **Date**: 2026-11-12
- **Issue**: [#43](https://github.com/KD5UJC-XYZ/scarab/issues/43) (roadmap I2)

## Context

[ADR 0003](0003-plutus-through-scalus.md) evaluates Plutus through Scalus and corrects it in our wrapper
where it differs from the reference. The corrections are many and kept recurring (the budget arithmetic
of issue 485, `serialiseData`, `equalsData`, `constrData`, the unlifting bounds, the ECDSA edge cases,
three patches to the Scalus build). Every one was found by testing the whole stack against the reference,
and a misreading that Scalus and our wrapper share would pass ~~those tests~~ ([amended 2026-11-12](#amendment-2026-11-12-what-the-backends-share-forging-protocol-12-and-the-aim)).

The owner decided on 2026-11-12 to build a second, independent evaluator as a proof of concept for
correctness checking. ~~Scalus stays the default and the fast path.~~ ([amended 2026-11-15](#amendment-2026-11-15-the-own-evaluator-is-the-only-evaluator)) Speed is not a goal of the new one.

## Decision

- A module `uplc` (`codec <- crypto <- uplc`; `plutus` depends on it) holds Scarab's own evaluator: the term
  model, Flat decoder, CEK machine, builtins, costing, budget and crypto glue. `PlutusData`, `ExUnits`,
  `PlutusLanguage` and `ParamNames`, which were already Scalus-free, moved into it; `plutus` re-exports them
  (`UplcAliases.scala`), so no caller changed.
- **No Scalus in `uplc`~~, enforced~~.** ~~The sbt task `checkUplcClasspath`, part of `check`, fails when an
  artifact of the `org.scalus` organisation (this includes `scalus-crypto-jni`) is on the module's compile or
  test class path, and `NoScalusSuite` checks the class path of the test JVM itself.~~ ([amended 2026-11-15](#amendment-2026-11-15-the-own-evaluator-is-the-only-evaluator)) Cryptography comes from
  Bouncy Castle, the `crypto` module and jblst ([ADR 0025](0025-jblst.md)); ~~hash-to-group takes Bouncy Castle's
  hash-to-curve, because jblst passes the domain separation tag as a `String` and cannot carry every byte.~~
  ([ADR 0025, amendment of 2026-12-30](0025-jblst.md#amendment-2026-12-30-hashing-to-the-groups-calls-blst-with-the-tags-bytes))
- **~~It shares no implementation with the Scalus backend.~~** ~~`ReferenceCosting`, `ReferenceBudget`,
  `FlatScan` and the other Scalus-typed code stay as they are and are not retyped to be shared.~~ ([amended 2026-11-15](#amendment-2026-11-15-the-own-evaluator-is-the-only-evaluator)) ~~The two
  evaluators are independent, so a disagreement between them points at a defect in one.~~ ([amended 2026-11-12](#amendment-2026-11-12-what-the-backends-share-forging-protocol-12-and-the-aim))
- ~~**Selection by a flag**, `--plutus-vm scalus|scarab`, default `scalus`, chosen where the evaluator is
  created. The flag arrives with the integration work, not with the module.~~ ([amended 2026-11-15](#amendment-2026-11-15-the-own-evaluator-is-the-only-evaluator))
- The machine is a functional, explicit-stack transcription of the reference's CEK
  ([ADR 0011](0011-stack-safety.md), [ADR 0002](0002-tagless-final-and-cats-mtl.md); no free monad). It is not
  a fold over the term, because programs loop and budgets depend on the reference's order of charges.
  Recursion schemes are used where the shape fits: Flat decoding, scope and size checks, printing,
  alpha-equality and term generation.
- **Scope**: ~~plutus 1.70.0.0 (`507cab8c`, the pin of node 11.1.3), protocols 5 to 11, V1 to V3~~ ([amended 2026-11-15](#amendment-2026-11-15-plutus-17100-and-protocol-12)). Plutus 1.71.0.0
  (`261766ad`, the Leios testnet build) ~~is a second phase~~ ([amended 2026-11-12](#amendment-2026-11-12-what-the-backends-share-forging-protocol-12-and-the-aim)); both corpora are vendored.
- **Authority of the oracles, in order**: the upstream expected results and budgets of the conformance corpus
  (produced by the Haskell evaluator); the costing oracle (budgets from unchanged plutus 1.70.0.0); the
  boundary, Wycheproof and Flat decode corpora; for generated and fuzzed terms, the pinned Haskell evaluator
  itself (`scripts/oracle/plutus`, `deserialiseScript` and `evaluateScriptRestricting` at 1.70.0.0)~~; and last
  differential runs against the Scalus backend, which show disagreement, not truth~~ ([amended 2026-11-15](#amendment-2026-11-15-the-own-evaluator-is-the-only-evaluator)). The Haskell oracle links
  Debian's libsodium 1.0.18 and libsecp256k1 0.2.0, not the node's builds ([ADR 0020](0020-plutus-native-crypto-through-scalus-crypto-jni.md)),
  so a cryptographic edge case it decides is checked against the node's libraries before it is taken as the
  reference. Every builtin and machine step cites the pinned upstream file and line (ADR 0001).

## Consequences

- ~~With the flag on,~~ ([amended 2026-11-15](#amendment-2026-11-15-the-own-evaluator-is-the-only-evaluator)) the node's phase-2 verdicts come from an evaluator ~~whose bugs are independent of
  Scalus's~~ ([amended 2026-11-12](#amendment-2026-11-12-what-the-backends-share-forging-protocol-12-and-the-aim)). ~~A replay that gives different verdicts or execution units under the two backends is a finding
  to investigate against the reference, not to resolve in favour of either.~~ ([amended 2026-11-15](#amendment-2026-11-15-the-own-evaluator-is-the-only-evaluator))
- ~~Suites that test Scalus itself (the CEK hooks, the Scalus patches, the Scalus native library) run with the
  Scalus backend only. Every report states which suites did not run with `scarab`; none of them counts as
  passed for it.~~ ([amended 2026-11-15](#amendment-2026-11-15-the-own-evaluator-is-the-only-evaluator))
- ~~A second implementation to keep in step with each pinned plutus release, in return for an independent check.
  It is allowed to be several times slower than Scalus; the default is not expected to change, and changing
  it needs the owner's decision and its own evidence.~~ ([amended 2026-11-15](#amendment-2026-11-15-the-own-evaluator-is-the-only-evaluator))
- ~~Reopen if the module cannot reach the conformance corpus and the costing oracle without exclusions
  (AGENTS.md), or if it costs more to keep in step than it finds.~~ ([amended 2026-11-15](#amendment-2026-11-15-the-own-evaluator-is-the-only-evaluator))

## Amendment (2026-11-12): what the backends share, forging, protocol 12 and the aim

An independent review of the change that introduced this record found its independence claim too broad, and
the owner decided the scope of the flag the same day ([#43 scope comment](https://github.com/KD5UJC-XYZ/scarab/issues/43#issuecomment-6828920405)).

- ~~**What the comparison of the backends can show.** The machine, builtins, costing and Flat decoder are
  implemented separately from the Scalus backend, so a disagreement between the backends points at a defect in
  one of them. Both still share the `PlutusData` type and its CBOR decoder (`FlatScan` reads `data` constants
  through `PlutusData.decodePrefix`), and the ledger code around evaluation: script-context construction,
  cost-model lists, redeemers and the phase-1 rules (`Phase2`). A fault there is common to both backends and no
  comparison of them can show it; a misreading shared by Scalus and our wrapper passes every case the tests
  against the reference do not cover. The own evaluator lowers the risk of a fault common to both; it does not
  make the backends' faults independent.~~ ([amended 2026-11-15](#amendment-2026-11-15-the-own-evaluator-is-the-only-evaluator))
- **~~With `--plutus-vm scarab`~~** ([amended 2026-11-15](#amendment-2026-11-15-the-own-evaluator-is-the-only-evaluator)), both phase-2 evaluation and script admission use the own evaluator. ~~The node
  refuses `--forge` at start-up until the evidence of the gates is in~~ ([amended 2026-11-13](#amendment-2026-11-13-the-own-evaluator-forges)): a disagreement with the reference while
  following stays on this node, which stalls on the block, but a forged block whose transaction carries a wrong
  validity flag is refused by every other node (`ValidationTagMismatch`, cardano-ledger `f649f975`,
  `eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxos.hs`). ~~The owner may lift the refusal then.~~ ([amended 2026-11-13](#amendment-2026-11-13-the-own-evaluator-forges))
- ~~**No protocol 12.** The backend refuses protocol 12 and later, the Leios testnet's Dijkstra, with a typed
  `Unsupported` failure; plutus 1.71.0.0 is out of scope for now.~~ ([amended 2026-11-15](#amendment-2026-11-15-plutus-17100-and-protocol-12))
- **The aim, not a gate:** a mainnet sync from genesis to tip with only the own evaluator. Speed stays secondary
  but must keep such a sync practical. A rough extrapolation from late-Alonzo samples of 6 to 11 redeemers per
  block (table perf-20.t1 of [the mainnet follower measurements](../performance/mainnet-follower.md)) puts
  mainnet from Alonzo to tip in the tens of millions of evaluations; the total has not been counted.

## Amendment (2026-11-13): the own evaluator forges

The owner decided on 2026-11-13 that the node may forge with the own evaluator: ~~`--forge` is taken with
`--plutus-vm scarab` as it is with `scalus`, and~~ ([amended 2026-11-15](#amendment-2026-11-15-the-own-evaluator-is-the-only-evaluator)) the start-up refusal of the amendment above is removed.

- **What was in at the decision:** the gates of the amendment above, recorded in
  [plutus-conformance.md](../plutus-conformance.md#scarabs-own-evaluator) and on
  [the compatibility page](../compatibility/plutus-own-evaluator.md), among them a devnet `e2e` run and a replay of
  Preview from genesis that matched the reference's ledger state at every epoch boundary. The replay of preprod
  and a devnet `pool` run in which the node forges Plutus transactions with the own evaluator are the evidence
  that follows the decision; the compatibility page records them.
- **The risk the refusal named stays.** The forger, the mempool and the rules run the one backend of the run, so
  a wrong verdict at admission puts a transaction with a wrong validity flag in a block this node forges, and
  every node that follows the reference refuses that block (`ValidationTagMismatch`, as above): the pool loses
  the slot. The node's own check of the block it forged runs the same evaluator, so it does not catch this.
- **Unchanged:** ~~Scalus stays the default, and changing it needs a further decision.~~ ([amended 2026-11-15](#amendment-2026-11-15-the-own-evaluator-is-the-only-evaluator)) ~~The own evaluator still
  gives no verdict at protocol 12 and later, and the node treats that as it treats any missing verdict~~
  ([amended 2026-11-15](#amendment-2026-11-15-plutus-17100-and-protocol-12))
  ([ADR 0017, amendment of 2026-10-28](0017-fibers-end-with-values.md#amendment-2026-10-28-no-verdict-on-a-block-a-held-transaction-or-our-own-block-does-not-stop-the-node)):
  a block that needs one is not adopted, a transaction that needs one is not admitted, and a block of its own
  whose check gets none is not published, its transactions leave the mempool and the forger goes on. The
  forger forges on a Conway ledger only, so it forges no block of a later era with either evaluator.

## Amendment (2026-11-15): the own evaluator is the only evaluator

The owner decided on 2026-11-15 that ~~Scarab keeps one Plutus evaluator, its own~~
([decisions register](../decisions.md#reference-fidelity)). ~~The Scalus backend and the `--plutus-vm` flag are
removed, not kept as a check or a benchmark, and~~ [ADR 0003](0003-plutus-through-scalus.md) ~~and
[ADR 0020](0020-plutus-native-crypto-through-scalus-crypto-jni.md) are superseded~~ (ADR 0003 remains superseded;
ADR 0020 is conditionally reactivated for `plutus-scalus` only —
[amended 2026-12-14](#amendment-2026-12-14-re-adopting-scalus-as-an-opt-in-compatible-second-vm)). The decision rests on the own
evaluator's recorded evidence ([the compatibility page](../compatibility/plutus-own-evaluator.md)): the upstream
conformance corpus without exclusions, the costing oracle, generated scripts judged by the pinned Haskell
evaluator, and the replays of Preview and preprod from genesis, whose ledger state matched the reference's at
every epoch boundary compared. One evaluator and one Flat decoder are kept in step with each plutus release, not
two.

- **One backend, no flag.** The block rules, the mempool and the forger each take the one `PlutusBackend`,
  `PlutusBackend.default` (`ScarabEvaluator.default` and `ScarabEvaluator.defaultDecoder`). `--plutus-vm` is
  refused as a removed flag, as J2.9's flags are: the node does not start, and the error says to drop the flag
  ([flags](../running/flags.md)); the start-up event
  `plutusVm` is gone. The selection by a flag and the consequences that assumed two backends are struck through
  above.
- **The differential reference** is the pinned Haskell evaluator and the upstream corpora: the oracles of the
  decision, in their order, without the last. What the amendment of 2026-11-12 said a comparison of the backends
  could not show now holds for every check: a fault in the ledger code around evaluation (the script context, the
  cost-model lists, the redeemers, phase 1) is found only by tests against the reference and by the replays.
- ~~**No Scalus in the build.** With no Scalus artifact left, the guard that kept it out of `uplc`
  (`checkUplcClasspath` and `NoScalusSuite`) is removed; `uplc` still does not depend on `plutus`.~~ ([amended 2026-12-14](#amendment-2026-12-14-re-adopting-scalus-as-an-opt-in-compatible-second-vm)) The suites that
  tested Scalus itself went with it, and the suites of shared behaviour run on the own evaluator. The start-up
  check of `libscalus_crypto` ([ADR 0020](0020-plutus-native-crypto-through-scalus-crypto-jni.md)) is removed; the
  start-up check of jblst's libraries ([ADR 0025](0025-jblst.md)) stays.
- **Speed.** The allowance to be several times slower than Scalus has nothing left to compare with. The aim of the
  amendment of 2026-11-12 stands: speed is secondary, but a sync from genesis must stay practical.
- **Reopen.** The conditions struck through above were those of an opt-in second backend; the decision of
  2026-11-15 records none.
- **Not changed by this amendment:** ~~the scope (plutus 1.70.0.0, protocols 5 to 11, V1 to V3),~~
  ([amended 2026-11-15](#amendment-2026-11-15-plutus-17100-and-protocol-12)) the forging decision of 2026-11-13 and
  the risk it names. ~~The plutus 1.71.0.0 corpus ran on the Scalus backend only: until the own evaluator runs it
  ([#1099](https://github.com/KD5UJC-XYZ/scarab/issues/1099)), it has no runner, an incomplete gate and never a
  pass ([PlutusV4 and Dijkstra](../compatibility/plutus-v4-dijkstra.md)).~~
  ([amended 2026-11-15](#amendment-2026-11-15-plutus-17100-and-protocol-12)) The decision
  of the same day to extend the own evaluator to plutus 1.71.0.0, PlutusV4 and protocol 12 has its own row in the
  [decisions register](../decisions.md#reference-fidelity) (#1099).

## Amendment (2026-11-15): plutus 1.71.0.0 and protocol 12

With the decision of 2026-11-15 that Scarab keeps one Plutus evaluator, its own
([amendment of that date](#amendment-2026-11-15-the-own-evaluator-is-the-only-evaluator)), the owner decided that
the own evaluator is extended to plutus 1.71.0.0, PlutusV4 and protocol 12, which the Scalus backend alone covered
until then. This
reverses "plutus 1.71.0.0 is out of scope for now" and "no protocol 12" of the amendment of 2026-11-12 (#1099).

- **Scope:** plutus 1.71.0.0 (`261766ad`: the Leios testnet build's, and the plutus cardano-node 11.2.1 links) at
  every protocol version, V1 to V4. Below protocol 12 its verdicts are those of 1.70.0.0 (`507cab8c`): the two
  releases differ there only in what the ledger cannot reach (the cost models and the 8,191-currency limit of
  `keepPolicies` and `dropPolicies`, which no protocol version makes available; the default values of four
  `Value` builtins' cost models, which on-chain parameters always replace) and in the warning of
  `mkEvaluationContext` for a list of 1.70.0.0's length. [Plutus at protocol 12](../compatibility/plutus-v4-dijkstra.md)
  tabulates every difference with its lines at both pins.
- **From protocol 12:** builtin semantics variants F (V1, V2) and G (V3, V4), with D's and E's cost models, the
  byte-string bounds of D and E and no integer bounds; program version 1.2.0 in every language; `case` on `Data`
  in a program of 1.2.0 or later, the caser choosing by the program's version as `defaultCaserBuiltinFor` does;
  a PlutusV4 script evaluated as PlutusV3, as cardano-ledger 9df9f98c evaluates it. Like the reference's, the
  evaluation is total in the protocol version: every protocol from 12 on is evaluated as 12, so the backend's
  typed refusal of protocol 12 and later is removed. A defect of the implementation is still no verdict, which
  the node treats as [ADR 0017's amendment of 2026-10-28](0017-fibers-end-with-values.md#amendment-2026-10-28-no-verdict-on-a-block-a-held-transaction-or-our-own-block-does-not-stop-the-node)
  says.
- **Oracles:** the authority list above gains the conformance corpus of plutus 1.71.0.0 (results and budgets,
  text and Flat forms, under its executable's profile) and a 1.71.0.0 build of the generated-script oracle
  (`scripts/oracle/plutus/generated-171`, the unchanged source of `261766ad`), whose retained verdicts cover
  protocols 5 to 12 and V1 to V4. The 1.70.0.0 corpus and oracles stay, and still pass.
- **Cost-model names:** the evaluator tags a list with 1.71.0.0's parameter names at every protocol, as
  1.71.0.0's `mkEvaluationContext` does. The ledger's readers of cost models keep the rule of the owner's
  decision of 2026-11-04 (the mainnet lineage by the 1.70.0.0 names, the Leios testnet by the 1.71.0.0 names).
- **Unchanged:** the node stops at `MaxMajorProtVer` 11, so it never evaluates at protocol 12; phase 2 and UTXOW
  of the Dijkstra era in the ledger are #54's.

## Amendment (2026-12-04): the release of the build the node mirrors

The Leios build rc-2026w49 links plutus 1.73.0.0 (`88917934`; its first cut linked 1.72.0.0, `152220ae`), which
the re-pin of the Leios build to that release brings in (#1573), while cardano-node 11.1.3 and 11.2.1 link 1.70.0.0
and 1.71.0.0. The evaluator therefore no longer implements one release for every build: it implements the release
of the build the node mirrors.

- **Selection:** a release is a type (`PlutusRelease`: 1.71.0.0, which stands for 1.70.0.0 too, 1.72.0.0 and
  1.73.0.0), taken by the ledger's entry points of `uplc` and by the machines of an evaluation context as a `using`
  parameter with no default; an interpreter of `plutus` is of one release, as a reference binary links one, and
  the node makes its backend for the release of its reference build (`PlutusReleases`: 11.1 and 11.2 keep
  1.71.0.0, the Leios build takes 1.73.0.0). An evaluation context records its release, and an evaluation of
  another release with it gives no verdict (`Unavailability.ReleaseMismatch`).
- **What 1.72.0.0 changes:** the scope check of `mkTermToEvaluate` enters `constr` and `case` from protocol 12, and
  the decoder's bounds hold at every protocol. [Plutus at protocol 12](../compatibility/plutus-v4-dijkstra.md#what-plutus-17200-changes-and-where-it-reaches)
  tabulates both with their lines at both pins.
- **What 1.73.0.0 changes besides:** batch 7 is available from protocol 12 in every language, and `keepPolicies` and
  `dropPolicies` are bounded by a list of 256 policy ids; [the same page](../compatibility/plutus-v4-dijkstra.md#what-plutus-17300-changes-and-where-it-reaches)
  tabulates them.
- **Oracles:** the authority list gains the conformance corpora of plutus 1.72.0.0 and 1.73.0.0 (results and
  budgets, text and Flat forms). The 1.70.0.0 and 1.71.0.0 corpora and oracles stay, and still pass.

## Amendment (2026-12-14): re-adopting Scalus as an opt-in compatible second VM

The owner decided on 2026-12-14 to re-adopt Scalus (`org.scalus:scalus_3`) as an **opt-in, compatible second
Plutus VM** beside Scarab's own evaluator (`uplc`), for thorough three-way evaluation against `uplc` and the
pinned Haskell references (plutus 1.70.0.0 to 1.73.0.0) and eventual node selection (`--plutus-vm scarab|scalus`,
default `scarab`) ([decisions register](../decisions.md#reference-fidelity)). Scarab's own evaluator remains the
default.

- **Module isolation.** The Scalus interpreter lives in its own sbt module `plutus-scalus`, downstream of `plutus`,
  never inside `plutus` or `uplc`. `uplc`, `plutus` and `ledger` carry no `org.scalus` artifact on their compile or
  test class paths, enforced by `checkUplcClasspath` in both `check` and `checkBuild` and by `NoScalusSuite` in
  `uplc`. Phase 1a adds the `plutus-scalus` module skeleton and build guards without adding `plutus-scalus` to
  `node`'s runtime assembly; `node` integration arrives only after the three-way evaluator gates pass.
- **No local patches.** Scarab consumes published upstream Scalus artifacts directly (`patches/scalus/` and the
  patched build helper stay removed). Differences from the pinned Haskell references are recorded, triaged and
  reported upstream to `scalus3/scalus`.
- **Dependency policy (Option A).** `main` and `release/*` pin the latest immutable Maven Central release
  (`org.scalus %% scalus`, starting at `1.5.0`, moving to `1.6.0` on release). An opt-in snapshot evaluation lane
  (`project/repositories.snapshots`, `project/scalus-snapshot.json`, `SCARAB_SCALUS_SNAPSHOT=1`) resolves a
  commit-pinned Sonatype Central Portal snapshot (`1.5.0+<commits>-<sha8>-SNAPSHOT`) with pinned JAR and POM
  SHA-256 digests so post-release upstream fixes are evaluated continuously. Snapshot expiry reports `INCOMPLETE`
  (CNF-2), and release builds refuse snapshot overrides.
- **Release-aware support and per-artifact production eligibility.** Because the node selects a Plutus release per
  `ReferenceBuild` (`PlutusReleases`: 1.71 for `11.1` and `11.2`, 1.73 for Leios `rc-2026w49`, with 1.72 retained),
  eligibility is tracked per `(ReferenceBuild, PlutusRelease, language/PV, Scalus artifact)`. Each shipping Maven
  Central artifact must earn production eligibility on its own merits: a snapshot pass does not qualify an older
  release binary. In particular, Scalus `1.5.0` has known PV 11/12 divergences and stays evaluation-only; production
  node eligibility waits for a Maven Central release (such as `1.6.0`) that passes the three-way gates for each
  claimed configuration, including plutus 1.73.0.0 for Leios.
- **Cryptography (Option 2b).** When `--plutus-vm scalus` is wired into the node, it uses Scalus's
  `JVMPlatformSpecific` (`scalus-crypto-jni`: libsodium, libsecp256k1, blst 0.3.15), verified lazily at start-up
  only when `scalus` is selected ([ADR 0020 amendment](0020-plutus-native-crypto-through-scalus-crypto-jni.md#amendment-2026-12-14-optional-native-crypto-for-the-opt-in-scalus-vm)).
  Scarab's own `StrictEd25519`, Bouncy Castle and `jblst` ([ADR 0025](0025-jblst.md)) stay unchanged on consensus,
  block/transaction witnesses and `--plutus-vm scarab`. A dedicated crypto cross-check suite compares both
  implementations across the Wycheproof vectors, Ed25519, Schnorr and BLS12-381 binary-DST vectors.
- **Extreme cost-model parameters (IN-84).** `ScalusEvaluator` keeps Scalus's `RestrictingBudgetSpender` untouched
  rather than wrapping its budget arithmetic; extreme/negative cost-model observations (such as all-`Int64.MinValue`,
  which no public network uses) remain tracked as a non-blocking evaluation finding reported upstream, while
  `--plutus-vm scarab` remains the default and matches `SatInt` exactly.
- **Forging.** `--forge` with `--plutus-vm scalus` stays refused by the shipping CLI ~~until the shipping release
  artifact passes the Level 4 genesis replays (Preview and preprod) and devnet `pool --plutus-load` gates, followed
  by a separate owner decision~~ ([amended 2026-12-25](#amendment-2026-12-25-block-production-with-scalus-waits-for-the-full-scalus-mode)).
- **`scalus-cardano-ledger` scope.** Scalus's ledger rules (`scalus-cardano-ledger`) stay strictly out of `node`
  and production assemblies; they are explored only in a downstream test/tools-only evaluation module for
  three-way Conway PV 11 `ledger-rules` and Dugite `LEDGER`/`NEWEPOCH` cross-checks and modularization feedback.

## Amendment (2026-12-25): block production with Scalus waits for the full Scalus mode

The owner decided on 2026-12-25 that Scarab does not produce blocks with Scalus's VM inside Scarab's own ledger rules
([decisions register](../decisions.md#reference-fidelity)). Block production with Scalus waits for a full Scalus mode,
in which Scalus's ledger rules and its VM run together.

- **The VM alone.** The shipping CLI refuses `--forge` with `--plutus-vm scalus`, whatever gates a Scalus artifact
  passes. The Level 4 genesis replays and the devnet `pool --plutus-load` gates no longer lead to lifting that refusal.
  The production eligibility that the amendment of 2026-12-14 tracks per artifact is for following the chain only.
- **The full mode.** The node has no such mode today. This amendment sets no conditions for it.
- **Unchanged.** The rest of the amendment of 2026-12-14 stands: `--plutus-vm scalus` stays an opt-in evaluator, and
  `scalus-cardano-ledger` stays out of `node` and the production assemblies. The devnet-only `DevnetScalusForgeMain`
  stays test tooling.
