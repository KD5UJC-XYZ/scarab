# 0025. BLS12-381 through jblst, the maintained Java binding of blst

- **Status**: Accepted ([amendment of 2026-12-30 proposed](#amendment-2026-12-30-hashing-to-the-groups-calls-blst-with-the-tags-bytes))
- **Date**: 2026-10-30
- **Issue**: #651
- **Supersedes**: the decision of [ADR 0012](0012-portable-blst.md) (its start-up check is kept)

## Context

[ADR 0012](0012-portable-blst.md) shipped a portable `libblst.so` that Scarab built itself
(blst v0.3.15, `-D__BLST_PORTABLE__`). It sat in a module placed before `foundation.icon:blst-java:0.3.2`
on the class path, because the library inside that jar runs ADX/BMI2 code with no CPU check. On
an x86-64 processor without those extensions it dies with SIGILL. Since
[ADR 0020](0020-plutus-native-crypto-through-scalus-crypto-jni.md), that library served only the
Leios BLS keys (`MinSig`).

- blst-java has not released since 0.3.2 (2023-09), which wraps blst's 0.3.10 release.
- Scarab carried the native build alone: the recipe, the reproducible rebuild (#229), a raw-DST
  adapter still exported by the committed binary (#408), and the class-path override.
- ADR 0012 named the way out: revisit "when Scalus or blst-java ship a portable build themselves
  (then drop the module and keep the check)".

`tech.pegasys:jblst` is Consensys's maintained Java binding of blst (Maven Central;
[Consensys-Incorporated/jblst](https://github.com/Consensys-Incorporated/jblst)). As read on 2026-10-30:

- **What it builds:** 0.3.18 (2026-07-30, tag `f69781237`) builds the blst submodule at `54e6e5567`,
  which is exactly blst **v0.3.17**. Upstream has no v0.3.18; the number is jblst's own.
- **What it ships:** Linux amd64 and aarch64, macOS x86_64 and aarch64, and Windows amd64, under the
  same `supranational.blst` SWIG package and the same resource scheme as blst-java.
- **Portability:** `scripts/check_native_isa.py` on its Linux/amd64 `libblst.so` finds every ADX/BMI2
  instruction behind blst's `__blst_platform_cap`: 0 ungated entries, 17 extension functions. The
  same check on blst-java 0.3.2 finds 655 ungated entries.

## Decision

**Use `tech.pegasys:jblst` 0.3.18 for BLS12-381, and remove blst-java and Scarab's own build of
libblst.**

- **Dependency:** `crypto` depends on jblst directly. Its POM's `runtime` dependency on Guava 18.0 is
  excluded: no jblst class refers to it (a scan of the jar's constant pools).
- **Removed:** the `blstNative` module and its directory, the Dockerfile that built the library, the
  raw-DST adapter, the assembly's `preferProject` rule for the library, and the native rebuild
  workflow with its two scripts (the rebuild-and-compare check and the rebuild trigger).
- **Start-up check kept:** the check of ADR 0012 moves to `crypto` (`xyz.kd5ujc.scarab.crypto.bls.Blst`).
  `Blst.pinned` holds the sha-256 of each platform library in the jar, and `LibraryBuild.Portable`
  now means "the pinned jblst library". The CPU admission rule and the known answers are unchanged
  (the 2026-12-30 amendment, proposed, adds two known answers).
- **CI:** `scripts/check_native_identity.py` checks the resolved jblst jar against `Blst.pinned` and
  runs the ADX/BMI2 check on its Linux/amd64 library.
- **Release candidates:** the same script checks the assembly. Its receipt is the candidate's
  `native-identity` evidence, in place of the two-build `native-reproducibility` proof, and the SBOM
  records the library as supplied by jblst and pinned at start-up.

**Deviation from the reference, approved by the owner (2026-10-30, #651).** The reference node links
libblst 0.3.15 (iohk-nix `overlays/crypto/libblst.nix`); Scarab now runs blst v0.3.17. Before the
switch, the 74 commits between the two tags were read (the record is on #651).

- **Unchanged:** no file of point validation and the subgroup checks (`e1.c`, `e2.c`), hash-to-curve
  (`map_to_g1.c`, `map_to_g2.c`, `hash_to_field.c`), aggregate verification and the pairing
  (`aggregate.c`, `pairing.c`) changed.
- **Changed:** the field arithmetic's implementation (constant-time inversion, the ADX carry chains),
  scalar multiplication's tolerance of low-order points, multi-scalar fixes, `keygen_v5` with an
  empty salt, and the binding headers.
- **Checked:** `MinSigVectorSuite` (cardano-base vectors), `LeiosCertificateSuite` and `BlstSuite`
  pass unchanged on jblst.

**The binding changed in one way that matters.** blst v0.3.17 reworked the SWIG `bytes_t`, and the
new JNI glue reads a `null` augmentation array instead of treating it as empty. The JVM died with
SIGSEGV in `jni_GetByteArrayElements` until `MinSig` called the overloads without the argument
(`hash_to(msg, dst)`, `core_verify(pk, true, msg, dst)`), which mean the same in blst. Callers pass
no `null` to jblst.

| What | Value |
|---|---|
| Artifact | `tech.pegasys:jblst:0.3.18`, jar sha-256 `6eea37289e9c484fb15d76454506de1c5ec0931054d19546bb200d38c8bef8cc` |
| blst | v0.3.17, commit `54e6e55674722fc2797ebb4bbb71b26d881eb4b8` |
| Linux/amd64 | `6a87d87cc982078dcf40f034f21959839d1fe20d45229d37de9c82c178f2a0ce` (portable, checked) |
| Linux/aarch64 | `b47e669bcd521a0cc3b5753beab0c9ddb5cc81988d5d555722de3149db75b52b` |
| macOS x86_64 | `17aa48bb47a6df714d68ebdfa622341866e3df5d5ba632c3abf526f92f7cbb98` |
| macOS aarch64 | `7fd78cc498f3f3998070f50d5645cff71b1af01be94699da393235a5cfebdbe4` |
| Windows amd64 | `3cbd35dbf7859829a38720444098b72cfe9d2d79c1f39c2e43fa26b94e1c99a5` |
| JNI exports | `crypto/src/test/resources/blst/jblst-exports.txt` |
| Licence | the jblst repository's `LICENSE` is MIT, while its POM says Apache-2.0; blst is Apache-2.0. Both texts ship (`licenses/jblst-0.3.18/LICENSE`, `crypto/licenses/LICENSE-blst`) and the component is recorded as `Apache-2.0 AND MIT` |

To update jblst:

1. Read blst's changes since the pinned commit for anything Cardano relies on.
2. Bump `V.jblst` and record the new jar and library hashes here and in `Blst.pinned`; `BlstSuite`
   and the start-up check fail until they match.
3. Regenerate the export list, and the licence entry if the texts changed. Check the C functions `HashToCurve` calls,
   as the [amendment of 2026-12-30](#amendment-2026-12-30-hashing-to-the-groups-calls-blst-with-the-tags-bytes) says.
4. Run `check` and `scripts/check_native_identity.py` on the new jar.

## Consequences

- One maintained artifact in place of a native build Scarab maintained alone: no recipe, no adapter,
  no rebuild gate, no class-path ordering. #408 is moot, and the bundle layout loses
  `classes/blst-native`.
- **Supply chain:** the binaries are built by Consensys CI, not reproduced here. The trust rests on
  the pinned hashes checked at start-up and in CI, and on the ADX/BMI2 check. That is what
  [ADR 0020](0020-plutus-native-crypto-through-scalus-crypto-jni.md) accepts for `scalus-crypto-jni`.
  A one-time rebuild of jblst from its tag, to compare bytes, was not done.
- **Platforms:** Linux/aarch64, macOS ~~and Windows~~ now run blst v0.3.17 from jblst instead of the
  0.3.10 release inside blst-java (Windows: [given up by the amendment of 2026-12-30](#amendment-2026-12-30-hashing-to-the-groups-calls-blst-with-the-tags-bytes)). Only Linux/amd64 is deployed and verified.
- **Not re-run:** the no-ADX/BMI2 smoke of ADR 0012 (`BlstCheckMain` on a CPU without the extensions)
  was not re-run for jblst; it is tracked with #407's run of the same kind. Speed was not re-measured;
  `BlstCheckMain bench` gives the rates.
- **Revisit when:** jblst stops releasing or ships a library that fails the ADX/BMI2 check, a blst
  release changes validation, hash-to-curve or aggregation, or the reference node moves to a blst
  version that jblst does not build.

## Amendment (2026-12-30): hashing to the groups calls blst with the tag's bytes

**Status: proposed.** It takes effect if the owner accepts the pull request of #1215 that carries it.

jblst's `hash_to` takes the domain separation tag as a Java string, which cannot carry a zero byte or a byte of `0x80`
or above unchanged. The builtins `bls12_381_G1_hashToGroup` and `bls12_381_G2_hashToGroup` take any byte string as the
tag, so they hashed through Bouncy Castle, about 38 times their price for G2
([#1215](https://github.com/KD5UJC-XYZ/scarab/issues/1215)).

**Decision.** `HashToCurve` (`crypto`) calls `blst_hash_to_g1` and `blst_hash_to_g2` of the library jblst has loaded,
through Java's foreign-function interface, with the tag as bytes and a length, as the reference's `blsHash` does
(cardano-base `12168e4b`, `cardano-crypto-class/src/Cardano/Crypto/EllipticCurve/BLS12_381/Internal.hs:1004-1017`).

- **No native code of ours.** It is the first option of #1215, a raw-byte entry point, without the native build that
  ADR 0012 needed for it: the functions are blst's public C interface, and all five libraries in the jblst 0.3.18 jar
  hold them. The two Linux and the two macOS libraries export all four functions called; **the Windows library exports
  none of them**, only the native methods of `blstJNI` (its export table). Only Linux/amd64 was run.
- **Windows/amd64 is given up** (owner decision of 2026-12-30, taken on this point alone). The start-up
  check there reports the missing function and the node does not start, with either Plutus VM. This record names only
  Linux/amd64 as deployed and verified (Consequences, above). The alternative, not taken, was to keep Bouncy Castle's
  hash on that platform, a second implementation of a consensus rule that no run checks there.
- **Which library is called.** The four functions are looked up by name, once, among the libraries that the class loader
  of `HashToCurve` has loaded, which is `blstJNI`'s. The lookup does not tie a function to the file whose hash was
  checked, so what follows rests on the configuration Scarab ships: the pinned jblst jar and Scarab in one class loader,
  with no other library there that exports these names. Of the native libraries on the node's class path only one other
  holds blst, `libscalus_crypto` (blst v0.3.15, statically linked, loaded only for the opt-in Scalus VM). Its two Linux
  builds export none of the four functions; its two macOS builds and its Windows build export all four, but
  `ScalusNativeCrypto` loads it on Linux only. The node also computes the known answers, and so binds the functions,
  before it loads that library (`Main.nativeLibrary`). `ScalusCryptoParitySuite` checks on Linux, with both loaded, that
  the functions bound lie in jblst's library. In that configuration the hash check, the processor check and the
  ADX/BMI2 check above cover these calls too. With a library jblst did not ship (`LibraryBuild.Other`, `OnLibraryPath`)
  only the known answers and the processor check do, as for the rest of blst.
- **No fallback.** Two known answers join the start-up check, one a group, under a tag that is not ASCII. A library
  without the functions, or with a wrong result, is `BlstProblem.Unusable`, which says which of the two it is, and the
  node does not start. Past the check, a missing function is a defect (`LibraryDefect.MissingFunction`), never a
  verdict on a script.
- **The result crosses as blst's uncompressed serialization**, which jblst's point constructors read, so nothing
  depends on how the binding lays out a point in Java.
- **No subgroup check on the result.** Until now a hashed point outside the group was a defect with no verdict
  (`HashedOutsideGroup`), a guard against Bouncy Castle's hash and Scarab's own clearing of the cofactor. blst's hash
  ends by clearing the cofactor, and the reference takes its result as it is (`blsHash`), so this trusts it too and the
  case is gone. `HashToCurveSuite` checks that every point it hashes is in its group.

**Consequences.** Hashing to the groups now runs the reference's own code, at blst v0.3.17 against its 0.3.15; the files
of hash-to-curve did not change between the two (above). `G2Cofactor` is removed, and Bouncy Castle's hash-to-curve
stays in the tests as the independent implementation. An update of jblst also checks that its two Linux and two macOS
libraries still export the four functions (the Windows library of 0.3.18 exports none), and in `blst.h` that their C
signatures are the ones `HashToCurve` declares: the known answers show a missing function or a wrong result, not every
change of signature. Java's native access must be allowed, as jblst's own loading already needs.
