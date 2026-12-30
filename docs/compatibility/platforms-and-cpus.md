<!-- SPDX-License-Identifier: Apache-2.0 -->
# Platforms and CPUs

Part of the [compatibility matrix](../compatibility.md); the register entry is `platforms-and-cpus` in [compatibility.json](../data/compatibility.json). The three sections below are the cells of the former matrix row, brought up to date on 2026-11-15 for the removal of the earlier Scalus backend and on 2026-12-16 for the opt-in Scalus second VM.

## Status as recorded

implemented: Linux x86-64 on any CPU (no ADX, BMI2 or AVX needed: the BLS12-381 library is a portable blst build, as the reference node's: blst v0.3.17 from jblst, for the Leios keys and the default `--plutus-vm scarab` Plutus builtins, ADR 0025); the node checks the library (and `/proc/cpuinfo`) before a script can run and refuses with a typed `NativeLibraryError` event instead of a SIGILL. The default `scarab` VM uses its existing JVM + jblst crypto stack and never loads `libscalus_crypto`; the node assembly also bundles the five pinned `scalus-crypto-jni` (`libscalus_crypto`, blst v0.3.15 inside, ADR 0020 amendment of 2026-12-14) binaries, which are verified and loaded lazily only when `--plutus-vm scalus` is selected (requiring glibc 2.33 or newer, an executable `java.io.tmpdir`, and Linux `/proc/self/maps` mapping verification)

## Evidence

`BlstSuite`, `ScalusNativeCryptoSuite`, `NodeScalusCryptoShadowedSuite`, the Plutus conformance BLS cases, `LeiosCertificateSuite`; `check_native_isa.py` over the Linux/amd64 libraries (jblst's: 885 ADX/BMI2 instructions; `libscalus_crypto`'s: 907; all behind `__blst_platform_cap`; blst-java 0.3.2's library fails as the negative control, 655 ungated entries) and `check_native_identity.py` (jblst's five libraries equal the hashes `Blst` pins, and `scalus-crypto-jni`'s five libraries equal the hashes `ScalusNativeCrypto` pins); `BlstCheckMain` (three Plutus V3 scripts with the BLS12-381 builtins, and with `scalus` the lazy `libscalus_crypto` check and `ScalusEvaluator` builtins) on worker-a (older 2-core x86-64 CPU, no `adx`/`bmi2`) passed with the library of ADR 0012, which jblst replaced on 2026-10-30, and the library of blst-java was refused there

## Explicitly unchecked or unconfirmed

The worker-a run predates jblst; jblst's library has not been run on a CPU without ADX/BMI2. Linux aarch64 and macOS use jblst's libraries (not run here); on Windows the start-up check refuses jblst's library, which does not export the hash functions the node calls ([ADR 0025](../adr/0025-jblst.md#amendment-2026-12-30-hashing-to-the-groups-calls-blst-with-the-tags-bytes)); musl is unsupported; RocksDB was not run on a CPU without ADX/BMI2 beyond the preprod follower's earlier blocks; no Windows
