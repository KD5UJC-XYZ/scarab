### Added (scalus-ledger-eval, tools, #43)

- **Scalus NDC backend (`tools`) and isolated Conway ledger-rules evaluation (`scalus-ledger-eval`):**
  - Added `--backend scarab|scalus` (default `scarab`) to `UplcConformanceMain` and `UplcTurboMain`
    with an independent `ScalusNdcBackend` (Scalus Flat/text parsing, lazy Scarab term conversion
    outside timed evaluation, and forked `tools/runMain` JVM options), plus quiet-host
    `uplc-conformance` and `uplc-turbo` measurements comparing Scarab `uplc` against Scalus
    `1.5.0` and `1.5.0+339-86b3bfa6-SNAPSHOT` (section 78 of the performance log).
  - Added the isolated, non-shipped `scalus-ledger-eval` evaluation module, snapshot JAR/POM
    SHA-256 pinning for `scalus-cardano-ledger_3` in `project/scalus-snapshot.json`, and
    Apache-2.0 Dugite Conway PV 11 corpora (`fixtures/dugite-conway/`) for three-way Conway
    cross-checks across pointer-matched recorded script contexts (68/68 + 2/2
    `ExactSetOfRedeemersValidator` refusals), Dugite PV 11 `LEDGER` (930/930 Scarab with 839/839
    complete `LedgerState` parity; 926/926 bridged Scalus with 287/836 full `rules.State` parity,
    836/836 excluding `stakeDistribution`, and 549 transitions where `CardanoMutator.transitAll`
    leaves `stakeDistribution` unchanged) and `NEWEPOCH` (533/533
    Scarab exact full-state match), and the pinned Amaru/NDC `ledger-rules` corpus (368/368
    Scarab; 236/236 verdict agreement — 75/75 accepted and 161/161 refused with 111/161 refusals
    containing the expected predicate — on transactions reaching Scalus rules plus 3/3 expected
    decode failures), while extending `checkUplcClasspath` and
    `ScalusLedgerIsolationSuite` to keep `scalus-ledger-eval` and `scalus-cardano-ledger` off
    `node`'s runtime classpath and release inventory (issue #43).
