### Added (node, #43)

- Wired unmodified upstream Scalus (`plutus-scalus`, Maven Central `1.5.0` on releases) into `node` behind the opt-in `--plutus-vm scarab|scalus` flag (`scarab` remains the default). `uplc`, `plutus`, and `ledger` stay free of `org.scalus`, and `node` stays free of `scalus-cardano-ledger`, `scalus-ledger-eval`, Bloxbean, Scribe, and sttp.
- `--plutus-vm scalus` lazily verifies `libscalus_crypto` at start-up (pin, shadowing, and known-answer checks, emitting `Node.PlutusCrypto` and `Node.PlutusVm`); `--plutus-vm scarab` remains completely independent of `libscalus_crypto`.
- Refuses `--forge` (and `run --shelley-vrf-key`) with `--plutus-vm scalus` (`ConfigProblem.PlutusVmForgingUnsupported`, exit 2) and refuses reference builds whose Plutus release the resolved Scalus artifact does not support (`ConfigProblem.PlutusVmBuildUnsupported`, exit 2).
- Updated `BlstCheckMain` with an opt-in `scalus` mode, restored third-party licence texts, `NOTICE`, native-identity SHA-256 and Linux/amd64 ADX/BMI2 ISA verification, CycloneDX SBOM attestation, and CI assembly/native-identity gates for `scalus-crypto-jni`.
