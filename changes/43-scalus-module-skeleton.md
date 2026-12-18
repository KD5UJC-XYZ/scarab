### Added (plutus-scalus, #43)

- Amended ADR 0027, ADR 0020, and `docs/decisions/reference-fidelity.md` to permit re-adopting Scalus (`org.scalus:scalus_3`) as an opt-in, isolated second Plutus VM backend alongside Scarab's default `uplc` evaluator.
- Added the isolated `plutus-scalus` (`plutusScalus`) sbt module downstream of `plutus` (not yet on `node`'s runtime classpath), pinned to Maven Central `1.5.0` on `main`, with an opt-in Sonatype Central Portal snapshot evaluation lane (`SCARAB_SCALUS_SNAPSHOT=1`, `project/scalus-snapshot.json`, `scripts/scalus_snapshot.py`) that verifies pinned JAR/POM SHA-256 digests and is refused on release builds.
- Restored the `checkUplcClasspath` build guard (covering `uplc`, `plutus`, and `ledger` compile and test classpaths) and `uplc`'s `NoScalusSuite` so `org.scalus` cannot enter Scarab's core modules.
