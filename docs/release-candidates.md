# Verified local release candidates

**Status: Candidate build and inventory tooling; no publisher, signing service or production approval.**

The [release design](design/releases.md) separates preparation from publication. This read-only
pipeline builds a runnable fat JAR and Linux/amd64 OCI archive, checks their contents and produces
subject-bound CycloneDX 1.6 inventories. `verified` means inventory, hashes, coverage and subject
binding passed. It does **not** approve licences, clear vulnerability advisories, authenticate a
publisher, enable repository protections or close the adopted-preprod-block gate.

## Inputs and execution

Use Docker only for Java/sbt. From a clean committed checkout:

```sh
python3 scripts/build_release_candidate.py \
  --image scarab-jdk:local --cache /path/to/dependency-cache \
  --output /path/outside/the/checkout/candidate --check
```

This creates an unpublished development candidate. For a tagged candidate, first run
`python3 scripts/check_test_coverage.py --candidate` in the exact source checkout and proceed only
when it passes. The [packaging workflow](../.github/workflows/release-candidate.yml) enforces this
before building a tagged artifact. A release additionally requires an existing
exact tag, independently approved full commit/tag-object identities, channel and approved source
ref; pass the same `--release-tag`, `--expected-commit`, `--expected-tag-object`, `--channel` and
`--source-ref` inputs used by the [immutable-source verifier](reproducible-builds.md).
The tool neither creates tags nor accepts an overriding version. An RC and stable version require
separate builds. Output must be fresh and outside the source checkout; use an ext4-backed output
directory with room for both clean builds, image exports and retained evidence.

The read-only `Verified release candidate` workflow supports manual invocation and `workflow_call`.
It checks the supplied full commit out with tag/ref history, always runs the first clean build's
full `check`, and returns artifact name, numeric artifact ID, artifact transport digest, source SHA
and candidate-manifest SHA. A later coordinator must consume the exact run/artifact ID and digest;
names alone are not immutable identities. No registry token, OIDC attestation permission or release
write permission is available to this job. Failure evidence is uploaded under an explicitly
incomplete name, never as a verified candidate.

## What is checked

1. The existing verifier exports the selected committed source and verifies two independent clean
   fat-JAR builds in one immutable local JDK image. Original standalone, native/Plutus, service,
   multi-release and BuildInfo smoke checks remain active. `--inventory` additionally retains the
   original Git source archive, frozen source manifest and both assembly inventories. Ordinary
   verifier callers retain their existing behavior.
2. `node/releaseInventory` uses sbt's **full** runtime update report: the ordinary cached `update`
   report omits caller edges. It exports selected resolved artifacts, licences and caller edges
   with the actual runtime classpath. Identical resolver rows may contribute additional callers;
   conflicting artifact coordinates/licences fail. Project-module callers are represented by the
   root application, while external dependency edges remain explicit.
3. Every non-directory assembly entry is attributed to its original inputs or the generated JAR
   manifest. The checker implements the pinned sbt-assembly 2.5.0 rules and the explicit build
   overrides: exact deduplication, configuration concatenation, service/registry distinct lines,
   exact legal/readme renaming, module/signature/Maven/plexus metadata discards, and project-native
   precedence. Each discarded or shadowed input remains in the coverage report with its rule and
   original hash. Unexplained additions, losses and transformations fail. No shading is configured;
   introducing it requires a new explicit mapping contract, not a blanket exception.
4. The packaged BLS12-381 libraries must be jblst's, with the hashes `Blst` pins, and the
   Linux/amd64 one must keep its ADX/BMI2 code behind blst's CPU switch
   (`scripts/check_native_identity.py`, [ADR 0025](adr/0025-jblst.md)); its receipt is the
   candidate's `native-identity` evidence. Only Linux/amd64 runtime behavior is evidenced;
   every other bundled JNI resource is inventoried with its actual owner and hash, not advertised
   as another tested platform.
5. The image is built once from the verified JAR and the digest-pinned Temurin 25.0.4.1+1 JRE.
   It runs as numeric user `10001:10001`, and its entrypoint starts the node through the launcher
   `scripts/scarab-jvm` ([Starting the node's JVM](running/launcher.md) describes it). Its last two layers are the JAR
   (0444) and the launcher (0555), with `/opt/scarab` (0755), all owned by root. OCI export validation refuses an
   entrypoint other than `candidate_oci.ENTRYPOINT`, any other owner or mode, and a launcher other than the source
   commit's `scripts/scarab-jvm`, byte for byte. It reads that launcher from git at the commit its caller authenticated
   (the release commit the publication flow checked against the server's tag, or the commit built), not from the
   candidate or the verifier's own revision, so a launcher changed on `main` since the cut still lets the cut's
   candidate verify (`candidate_oci.launcher_at`); the verifying checkout needs that commit. It accepts no image of the
   entrypoint before the launcher, which started `java` directly; [#1461](https://github.com/KD5UJC-XYZ/scarab/pull/1461)
   records that none had been published or retained when the check became strict. Read-only runtime smoke checks need
   executable JNI scratch: `--tmpfs /tmp:rw,exec,nosuid,size=256m`; Docker's default `--tmpfs /tmp` is `noexec`.
   CLI and portable native/Plutus smoke checks run in the actual image. The existing resource,
   service, multi-release, BuildInfo, BouncyCastle and RocksDB verifier is compiled once in the
   pinned JDK and executed against the actual JRE image's JAR, with no product changes or host Java.
   OCI export validation
   checks every blob, manifest/config, compressed layer digest, uncompressed filesystem identity
   and the exact embedded JAR. The live Docker ID is bound through its retained, hashed descriptor
   graph to exactly one Linux/amd64 configuration; containerd index IDs and legacy configuration
   IDs remain distinct. Archive SHA-256 and OCI manifest/config digests are distinct.
6. Pinned Syft inventories the actual image offline. Each installed dpkg name/version/architecture
   must be represented and the detected Java runtime must match its actual `release` file.
   Scanner guesses about the assembled JAR are replaced by its resolver-backed inventory;
   separate JRE archives remain inventoried. OS and Java legal files are retained from the actual
   image filesystem with hashes. Both final BOMs pass pinned CycloneDX CLI schema validation.
   The portable validator regenerates component/relationship expectations from retained evidence
   and checks subject bindings, rather than accepting a nonempty BOM as sufficient.

The JAR claim is same-byte reproducibility for the existing verifier's bounded inputs. The OCI
claim is **build once from the verified JAR**, with verified content-addressed export and runtime
evidence. It is not a claim of reproducible image bytes across builders, Docker versions or time.
All builds share a trusted Docker engine and download cache; source-built native comparison does
not constitute independent-builder trust or an upstream developer signature.

## Frozen transport contract

`candidate.json` has schema version 1. The public read-only Python API is
`candidate_manifest.validate(directory, require_release=False)`; publication must use
`require_release=True`, separately enforce its approved source/workflow identity, and authenticate
the candidate before treating its self-authored receipts as trusted evidence.

| Field | Meaning |
|---|---|
| `source.buildIdentity` | The existing exact tag/commit/object/version/channel/ref contract, not another version authority |
| `source.archive` | Original Git source tar descriptor |
| `subjects` | Exactly one JAR and one OCI archive, with filenames, descriptors and explicit BOM-subject bindings |
| `image` | Linux/amd64 platform, OCI manifest media type/digest, config digest, pinned base and bounded reproducibility scope |
| `evidence` | Exactly source export, JAR reproducibility, native reproducibility, assembly coverage, JVM resolution, image inventory, toolchain and licence-review descriptors |
| `assurance` | Inventory/hash/coverage/subject-binding scope and separate `review-required` licence status/count of new (unresolved) items |

File descriptors contain a safe relative `path`, SHA-256 and byte `size`; symlinks, traversal,
duplicate JSON fields, missing/changed files and ambiguous identities fail. BOM subjects bind the
JAR hash or OCI manifest digest, never the image archive's transport hash. The validator also
checks source-archive hashes, original two-build reports, packaged JNI/native receipts, retained
legal files and image/JVM evidence. `signing_subjects` returns the manifest, JAR, both BOMs, OCI
archive and OCI manifest digest. Signing and independent retrieval remain separate #75 stages.

Dependency licence names/URLs are declarations, not a legal conclusion. Original retained legal
bytes and hashes support review. Missing/uninterpreted package licence evidence is listed in
`evidence/licence-review.json`; the manifest always preserves a `review-required` boundary even
when that list is empty. File-inventory entries do not each become a separately licensed package.
Production approval can require owner review of that report. Advisory scanning/triage is separate.

[`release/licence-reviews.json`](../release/licence-reviews.json) records the items the owner has
already reviewed: each entry names a `component` and records the licence conclusion, the obligations,
`reviewedOn` and `decidedBy: owner`. The report lists an item the register names under `reviewed`,
with the entry it matched, and every other item under `unresolved`; the manifest's `unresolvedCount`
counts only those new items, and its status stays `review-required`. An item matches only when its
component, without the scanner's per-scan `package-id` qualifier (removed only when it occurs once with an
alphanumeric id), equals an entry's `component` exactly, other qualifiers included. An entry names one version and covers no other, so a new version
of a component, or the same version with another qualifier (another `repository_url`, say), is new
again until an entry for it is added. An installed package without a copyright file is reported by
name alone, and an entry must name a version, so no entry covers it.
The validator derives the rows again from the candidate's JVM, OS and image evidence, splits them by
the register in the candidate's source archive, and requires the report to hold exactly those rows, in
any order. No item can be left out, and none can be listed or counted as reviewed unless that source's
register names it; a source with no register leaves every item new.

Pinned tooling: [Syft 1.55.0](https://github.com/anchore/syft/releases/tag/v1.55.0),
[CycloneDX CLI 0.30.0](https://github.com/CycloneDX/cyclonedx-cli/releases/tag/v0.30.0),
[CycloneDX 1.6](https://cyclonedx.org/docs/1.6/json/),
[sbt full update report](https://www.scala-sbt.org/1.x/api/sbt/Keys$.html), and
[sbt-assembly 2.5.0 merge rules](https://github.com/sbt/sbt-assembly/blob/v2.5.0/src/main/scala/sbtassembly/MergeStrategy.scala).
Tool/runtime image digests are pinned in the controller and candidate Dockerfile; each attempt
retains their identities and exact JDK/native parameters. Changing them requires renewed evidence.
