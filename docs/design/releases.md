# Releases and repository hardening

**Status: Release tooling implemented; owner activation and actual publication evidence remain pending.**
Tracks [#161](https://github.com/KD5UJC-XYZ/scarab/issues/161),
[#75](https://github.com/KD5UJC-XYZ/scarab/issues/75) and
[#76](https://github.com/KD5UJC-XYZ/scarab/issues/76).

The implementation guides cover [release PR preparation](../release-pr-preparation.md),
[verified candidates and SBOMs](../release-candidates.md), and
[publication, independent verification and recovery](../release-publication.md). Their checked-in
activation policies remain disabled; mechanism tests do not establish installed GitHub protections
or a genuine Scarab publication.

## Decisions and current boundary

Scarab uses plain SemVer, with protected Git tags as the release authority. Cardano compatibility
is an evidence-backed matrix, not encoded in Scarab's major version. GitHub Actions is the
authorized publisher: runnable binary artifacts in GitHub Releases, and OCI images in GHCR linked
from those releases by immutable digest. A runnable JVM fat JAR is a binary deliverable requiring
Java 25; this plan does not promise a standalone native executable or untested platforms.

The adopted preprod block remains a v0.2 exit gate. Per the owner's 2026-10-21 scheduling update,
production cannot happen before October 23; that date is not evidence the gate passed. Planning,
release tooling and hardening preparation proceed while the gate stays open. Do not publish a
v0.2 production release or claim milestone completion before its acceptance evidence exists.
The publication workflow does not check this gate: `prod` is approved through the protected
`release-prod` environment like the other channels, and the maintainer decides when the
milestone evidence suffices. An automated produced-block check could be reconsidered later.
Repository protection/settings and credential installation are maintainer operations; none are
applied by this document. Runtime, build and publication implementation is staged below.

## Release checks paused until releases start from main

Paused on 2026-11-14 at the owner's request: nothing is published from `main` yet, so the release checks
neither run on pull requests and pushes to `main` nor gate them. The pause is temporary; it ends before the first
release is cut from `main`, under [#995](https://github.com/KD5UJC-XYZ/scarab/issues/995).

- **frozen release identity controls** (`ci.yml` job `build-identity`, `scripts/check_build_identity.py`) runs
  only when CI is started by hand (`workflow_dispatch`), and the required summary **scalafmt, compile and test**
  requires only the Scala jobs: the build, every test shard and **Scala tests and native guards**.
- [Release PR preparation](../release-pr-preparation.md) (`release-pr-preparation.yml`: **release proposal
  controls**, the preview and the preparation jobs) runs only by hand: its `pull_request` and `push` triggers are
  commented out.
- **release proposal controls** is left out of the cutover's required checks (`CHECKS` in
  `scripts/promotion_rules.py`), since it would never report on a pull request.

To restore them:

1. In `ci.yml`, delete the `if:` of `build-identity` and its comment, add `build-identity` to the `scala` job's
   `needs` (`[scala-build, scala-shards, scala-tests, build-identity]`) with an
   `IDENTITY_RESULT: ${{ needs.build-identity.result }}` that must be `success`, and make
   `scripts/tests/test_ci_gate.py` require that result too.
2. In `release-pr-preparation.yml`, remove the comment marks from the `pull_request` and `push` triggers. Its
   concurrency group already gives each push run a group of its own, as `scripts/check_ci_parity.py` requires.
3. Put **release proposal controls** back in `CHECKS`.
4. Remove this section, and the sentences that link to it from
   [reproducible builds](../reproducible-builds.md), [release PR preparation](../release-pr-preparation.md) and
   the [promotion cutover](../promotion-cutover.md).

## Branches and protected promotion

**Transition:** work targets `main` for now (owner direction, 2026-10-21). The owner authorized
aligning `dev` to that source after landing this plan; preserve its old history and use an explicit
lease before the one-time forced update. This is not standing authorization for future resets.
The table below describes the policy after the owner activates the cutover, not an already
required source check on current PRs.

After cutover, normal development is `feat/*` -> `dev` -> `main`. The planned distribution
branches are `release/alpha`, `release/beta`, `release/preprod` and `release/prod`, each protected
by pull requests. These channel names describe release maturity; they do not select a Cardano
network or establish safety on it. The `preprod` release channel is distinct from the Cardano
preprod network and the adopted-block acceptance gate.

The four-channel contract and inactive workflows are implemented. Creating branches, GitHub
deployment environments and approval policies remains deferred under #161/#75. Provision only
the channels being activated; installing workflow files does not configure those resources or
authorize deployment.

| PR target | Permitted PR source | Intended use |
|---|---|---|
| `main` | Only `dev` from this same repository | Reviewed promotion of integrated work |
| `dev` | Any branch | Normal feature integration and reconciliation |
| `release/alpha` | Any branch; normally `dev` | Reviewed early testing release |
| `release/beta` | Any branch; normally `dev` | Reviewed beta preparation |
| `release/preprod` | Any branch; normally `main` | Reviewed release-candidate preparation |
| `release/prod` | Any branch; normally `main` | Reviewed production preparation |
| Other branches | Any branch | No additional source-branch restriction |

Require checks and PRs for protected integration/release branches; review follows the
[review model](#review-model) below (#161). A trusted metadata-only
check reports the `dev` head name and source repository for PRs to `main`. Because required
checks are commit-bound and two PRs can share a commit, the source restriction is enforced by
the [live promotion controller and separate main update rule](../promotion-cutover.md), not a
named green check alone. After cutover the reviewed promotion workflow replaces main's ordinary
merge button; the dedicated App cannot bypass PR review or required checks. Never execute untrusted PR code with publisher
credentials. Required checks must actually run for each protected target, including changes to
PR base/head and merge-queue use if enabled. The owner controls bypasses and their audit trail.

For later divergence, reconcile histories through reviewed PRs into `dev`; do not reset branches
without separate owner authorization. A branch rename does not perform integration.
The old `main` hotfix-line and `release/mainnet`/`release/dev` proposals are superseded. Urgent fixes
also reach `main` through `dev`; the other targets retain the source freedom stated above.

### Review model

Scarab has one maintainer, so no review here is independent of the owner (the decisions register's
[process rows of 2026-12-03](../decisions.md#process)). The controls are an automated review and a second party for
every protected step. Each actor has one role:

| Step | Who does it | Who approves it |
|---|---|---|
| A pull request to `dev`, `main` or a `release/*` branch | an agent writes and pushes it under the repository's bot account (an owner's own change is handed to an agent to open); a release preparation pull request is written by the release App | the review [CONTRIBUTING](../../CONTRIBUTING.md#independent-review) requires before it leaves draft (an App-written preparation pull request is reviewed as agent work); the owner gives the required approving review |
| A promotion of `dev` to `main` (**Promote dev to main**) | an agent dispatches it under the bot account | the owner, in `promotion-main` |
| A release preparation or publication run | an agent dispatches it under the bot account; the release App dispatches the run at a reserved tag | the owner, in `scarab-release-pr` or the `release-*` environment |

`prevent self-review` stays on in every protected environment and the owner is its only reviewer, so the account
that started a run cannot approve it. The bot account never approves a pull request or a run. A run the owner
starts, or a pull request the owner pushed to last, has no eligible approver: the reviewed branches' ruleset asks
for an approving review by someone other than the last pusher. Before approving a promotion or a release run, the
owner has Codex review that exact run in a session of the owner's own, following
[review a promotion or a release](../playbooks/review-a-promotion-or-release.md), and the review is posted where
that playbook says.

Reopen when a second maintainer has write access.

## Version authority and proposal

[SemVer](https://semver.org/) defines version meaning. Conventional commits propose increments;
a reviewed release PR selects the version; an immutable protected tag identifies the released
source. These roles are different. The channel and exact selected tag must agree:

| Channel / approved branch | Git tag | Embedded version |
|---|---|---|
| `alpha` / `release/alpha` | `v0.2.0-alpha.1` | `0.2.0-alpha.1` |
| `beta` / `release/beta` | `v0.2.0-beta.1` | `0.2.0-beta.1` |
| `preprod` / `release/preprod` | `v0.2.0-rc.1` | `0.2.0-rc.1` |
| `prod` / `release/prod` | `v0.2.0` | `0.2.0` |

These are examples of `MAJOR.MINOR.PATCH`; prerelease ordinals are canonical nonnegative
integers without leading zeroes. `rc` denotes a release candidate, intended to become stable if
acceptance succeeds. `preprod` is the channel name, not a version suffix: `-preprod.N` and
`-prod.N` are refused. Ordinary `dev`/workspace builds remain explicitly unreleased and identify
their commit; they are not automatically published alpha releases.

Use Ottochain's release-please plus sbt-dynver arrangement as the reference. Release-please's
manifest is planning state, not another published-version authority. Do not add a separately
hand-maintained `VERSION` as an independent truth. The [tag-derived build and export](../reproducible-builds.md)
resolve the exact selected tag and refuse release builds with a dirty tree, absent/moved/ambiguous
tag, incorrect channel, unapproved source, or mismatched metadata. The hard-coded build version
has been replaced. Development versions are recognizably unreleased and record the commit;
release jobs cannot use a fallback version.

The immutable-source reproducibility wrapper exports source without `.git`. Resolve and verify
tag, commit and version before export, then freeze that metadata with the source inputs for both
clean builds. Both JARs, BuildInfo, SBOMs, provenance and image labels must agree. Do not let dynver's
missing-Git/date fallback change the exported version or mistake a nearby prerelease tag for a stable
release. Alpha, beta, RC and stable version strings differ: prove each selected build separately
instead of asserting equality across versions. An RC JAR cannot become the stable JAR by renaming
it or adding an image alias while its embedded version remains `-rc.N`. Build the unsuffixed
production artifact from the approved source and fixed inputs, verify its own reproducibility,
and exercise that exact artifact/digest in acceptance before production use.

Conventional `feat`, `fix` and breaking-change markers feed the next-version proposal. The
[preparation coordinator](../release-pr-preparation.md) configures and tests the pre-1.0 policy: breaking
changes advance the minor, compatible features advance the minor, fixes advance the patch.
After 1.0, incompatible changes advance the major. Review compatibility and migration impacts;
commit classification is not proof that an interface is compatible. A maintenance-only release
can be explicitly proposed and reviewed even without a feature/fix commit.

## Changelog fragments and consolidation

The existing [fragment contract](../../changes/README.md) remains the human-written changelog
source. The [local preparation tool](../changelog-preparation.md) implements immutable selection,
pinned Scriv collection, preview, checked stable cleanup and pending-attempt recovery. Publication
and version/tag authority remain separate responsibilities. Conventional commit subjects choose
a proposed bump; they must not replace or duplicate the fragment prose. The current `CHANGELOG.md` also contains legacy Unreleased text: inventory it and
include it exactly once in the first applicable release, not just the directory's newer fragments.

This is the established news-fragment pattern implemented by
[Scriv](https://scriv.readthedocs.io/en/latest/commands.html) and
[Towncrier](https://towncrier.readthedocs.io/en/stable/tutorial.html). The selected Scriv adapter
preserves complete fragment blocks through its public collection API; the preparation guide
records the original corpus trial and pinned dependency hashes. Towncrier is an alternative
with typed fragment filenames. Topic headings and legacy Unreleased prose must remain lossless;
do not rewrite the accumulated explanations wholesale.

The release PR is the consolidation review, with a reproducible algorithm:

1. Freeze the candidate revision, explicit proposed version/date and previous successfully published and verified stable baseline.
   Inventory eligible tracked fragments by path and SHA-256. Exclude the directory README,
   templates and already consumed identities. Do not collect files from an arbitrary live checkout.
2. Validate structure and fail with file/line for malformed fragments. Review legacy exceptions
   into valid entries before enabling the guard. Preserve headings, issue references and prose.
   Order numeric issue filenames numerically, then remaining paths lexically; retain section
   order within each file. Multiple fragments for one issue are legitimate. Never deduplicate
   distinct entries merely because they share an issue or similar wording.
3. Render the release's [full changelog pages](#full-changelog-pages-and-release-notes) and its index entry in
   `CHANGELOG.md`. Require one copy of every selected entry, preserve historical release sections and include
   the first-release legacy Unreleased text. Record selected paths/hashes, baseline and output hash in release metadata.
   A reviewer may improve wording in the source fragments and regenerate; do not silently shorten
   entries or let release-please/another workflow generate a competing changelog.
4. In that same preparation PR, delete only selected, hash-matching fragments after their text is
   incorporated into the stable changelog. Abort on changed/missing selected input or unexpected
   output; leave newly arrived and deferred fragments untouched. No broad `rm changes/*.md`.
5. Regeneration with identical inputs must produce identical bytes. CI verifies the proposed diff
   and receipt; a repeated application is a no-op or an explicit already-consumed result, never a
   duplicate version section. Parallel arrivals require an updated selection and renewed review.

### Full changelog pages and release notes

The full changelog of a release is a directory of standard per-area pages, and the release notes are a curated
summary that links to them (the decisions register's [process rows of 2026-12-03](../decisions.md#process)). This is the standing rule, for every release.

`docs/changelog/<version>/` holds one page per area, in this order; an area with no entry has no page:

| Page | Area |
|---|---|
| `ledger.md` | the ledger rules of every era; transaction, block and certificate formats |
| `plutus.md` | script evaluation and the `uplc` evaluator |
| `consensus.md` | chain selection, Praos and Genesis, the hard fork combinator |
| `network.md` | the mini-protocols, peers and connections, node-to-client |
| `storage.md` | the block stores, the UTxO store, ledger snapshots and their migrations |
| `node.md` | the running node: sync, configuration, flags, logging and metrics |
| `forging.md` | block production, KES and the pool's tooling |
| `leios.md` | the Leios build and the Dijkstra era |
| `tooling.md` | scripts, CI, the build, the devnet and the documentation |

The unit placed is a fragment's section: one `### Added|Changed|Fixed|Removed (...)` heading and its whole body, so
a fragment with sections on two topics lands on two pages. A register the preparation tool reads maps each
heading topic to one area, and each existing section without a topic (a bare category heading, or an issue
number alone) by its file and heading; cross-cutting topics such as `crypto` get an area there too. The legacy Unreleased text of `CHANGELOG.md` is
placed the same way: each of its sections gets a stable identity, a category and an area in the register,
including sections whose heading names no category (`### Memory (K6)`, `### Verification`). The fragment
format does not change, and the register, not a fragment, changes when an area does. The register is checked
against the whole corpus before an unmapped section fails the preview. Each page groups its sections under
Added, Changed, Fixed and Removed, keeps every section once and unshortened, orders them as step 2, and keeps
the link destinations of text it moves (legacy text written relative to the repository root included); the
rendered pages' links are checked. The receipt records each section's source file and hash. The directory's `README.md` lists the pages with
their entry counts. `CHANGELOG.md` becomes an index: a section per released version that links its pages;
earlier sections stay as they are, and the legacy Unreleased text goes into the first stable release's pages
under its areas.

Release notes are written for the release, not rendered: highlights, the security advisories it fixes, the
operator-visible changes and upgrade steps, known gaps, and the artifacts and their verification (below), and
they end with a link to the version's changelog pages. Prerelease notes follow the same rule.

This changes the tools as well as the collector: the proposal's notes are curated, so they enter the reviewed
proposal as a reviewed input and the proposal verifier checks them by their recorded hash and the pages by
regeneration; the pull request writer accepts the generated pages under `docs/changelog/<version>/`; and the
publisher places its artifact links before the closing link to the pages. The register is
[release/changelog-areas.json](../../release/changelog-areas.json), read by
[scripts/changelog_areas.py](../../scripts/changelog_areas.py), which is also the guard that every section has an area;
[Preparing changelogs](../changelog-preparation.md) says how the pages and the notes are made.

Alpha, beta and preprod/RC notes are versioned snapshots, initially cumulative since the last
stable release; all prerelease preparation retains the fragments. Stable consolidation consumes
them in a reviewed preparation PR into `dev`, then `dev` promotes to `main`, then the selected
source promotes to `release/prod`.
This keeps the stable changelog and cleanup in the integration history without a forbidden
release-branch PR to `main`. Preserve separately published prerelease note snapshots. If a release
branch receives additional user-visible fixes, reconcile their fragments through `dev` before
stable consolidation, and require exact final candidate coverage before publication. A failed
publication retries the same tagged release and notes; Git history retains the consumed inputs.
Allow only one pending stable consolidation. Until it publishes successfully, prerelease collection
must also recover its consumed-but-unpublished entries using the retained receipt's source
revision and path/hash identities, unioned with new pending fragments by identity. Reading only
the surviving `changes/` files would omit unreleased work. An abandoned stable attempt requires
a reviewed rollback/restoration through `dev` before another stable consolidation; never reuse
or move its reserved tag. Preserve published sections and previously published prerelease snapshots.
A receipt remains available after success to prove selection and prevent duplicate consumption.

Release-please manages the version proposal and release PR lifecycle; fragment tooling owns
changelog rendering. Configure release-please for PR preparation only
(`skip-github-release: true`); one trusted coordinator owns tag creation, draft staging, final
publication and channel aliases. Do not copy Ottochain's public-release-first/deploy-notification
path. Their integration must be tested as one coordinated PR update path, including two
consecutive release proposals and new fragments arriving while a release PR is open. Stock commit-based changelog replacement and
Ottochain's separate commit-log overwrite are not the Scarab implementation.

## Publisher credentials and distribution

Separate preparation, coordination, package publication and signing capabilities:

- Release PR preparation uses a dedicated repository-scoped App with Contents and Pull requests
  write. Its coordinator exposes PR operations only; official-tag creation belongs to the release
  coordinator's separate allowlist. Its environment-scoped key has no repository-level fallback.
- Tag/release coordination uses a separate protected App: Contents write for tags and release
  assets, Actions write only for explicit dispatch, and Actions read for subsequent run/artifact
  verification. It may bypass tag creation only. Complete workflow-tree equality avoids adding
  Workflows write; runtime Apps receive no Administration write.
- Package publication uses job-scoped `GITHUB_TOKEN` Packages write for repository-linked GHCR
  staging/version tags, restricted to trusted protected jobs. Ordinary PR checks retain read-only
  permissions and no publisher secrets.
- Signing/provenance: use GitHub OIDC and artifact attestations, with `id-token: write` and
  `attestations: write` limited to the attesting job. Bind the authorized repository, workflow,
  ref/source and subject digest. A long-lived personal signing key is not required by this design.

GitHub documents [workflow event/token behavior](https://docs.github.com/en/actions/how-tos/write-workflows/choose-when-workflows-run/trigger-a-workflow).
Do not assume a release created with `GITHUB_TOKEN` automatically triggers a separate
`release: published` workflow. Use an App event or explicit/reusable orchestration and test it.
Pin actions by commit and tool/build images by immutable identity. Define protected environments,
release/tag authority, rotation/revocation and least-privilege owner setup before enabling writes.

Publish the runnable fat JAR and checksums to GitHub Releases. Link the
[GHCR](https://docs.github.com/en/packages/working-with-a-github-packages-registry/working-with-the-container-registry)
image using its full digest and record architecture/platform support. Exact version labels match
the selected tag's embedded version. Optional moving channel aliases (`alpha`, `beta`, `preprod`,
`prod`) are conveniences, never evidence identities; prerelease jobs cannot update production
aliases. Each prerelease version is marked as a prerelease in GitHub Releases. Alias and
environment setup remain deferred; the final verifier uses versioned artifacts and immutable digests.
Release notes include compatibility, migration/operator notes, downloads, image digest/pull command,
SBOMs, provenance/verification instructions and the independent verification receipt.

### The devnet Compose package (added 2026-12-04)

Besides the node image, each release publishes the newcomer devnet
([#1630](https://github.com/KD5UJC-XYZ/scarab/issues/1630)) as Compose files packaged as OCI artifacts in one GHCR
package, `ghcr.io/kd5ujc-xyz/scarab-devnet`:

- Tags `<version>` (Scarab producing blocks alone) and `<version>-cluster` (Scarab beside pools of the official
  `cardano-node` image), with the channel aliases `<channel>` and `<channel>-cluster` moving as the image's do.
- Each file pins the same release's Scarab image and the official `ghcr.io/intersectmbo/cardano-node` image by digest,
  never by tag. Genesis and its keys are generated when the devnet starts, by the official image's `cardano-cli`, with
  network magic 42; no key is published. The first `up` after a stop starts a new chain unless the user asks to keep
  the last one (`SCARAB_DEVNET_KEEP=1`), and an `up` while the devnet runs leaves it alone; a stopped chain stays in
  the devnet's volume until that next `up`, or until `down -v` removes it.
- It is published with `docker compose publish` after the image is staged and verified. Both variants then pass the
  same retrieval check (pulled by digest, started, their pinned digests compared) before the release is marked complete
  or any alias moves.
- It is public and signed as the image is. The release notes give the start command
  (`docker compose -f oci://ghcr.io/kd5ujc-xyz/scarab-devnet:<version> up`) and the minimum Docker Compose version
  (2.34.0, the first with OCI Compose artifacts).
- The Compose files are tooling: they change nothing in the node's behaviour, so they are reviewed as scripts are and
  are not classed under REF (owner decision, 2026-12-04).

**How `v0.2.0-alpha.4` was published (2026-12-04), before #75.** The candidate was built and verified locally with
`scripts/build_release_candidate.py`; its OCI archive was pushed by digest, so the registry digest equals the
evidence's, with a credential that holds package write; the owner signed the image keyless with Sigstore cosign; every
asset was attached to the draft release before it was published. This is not a standing route: a later release
published before #75 uses it only with the owner's go-ahead for that release, and #75's target (job-scoped
`GITHUB_TOKEN` package writes, workflow-bound OIDC attestations) is unchanged.

**Publishing the devnet Compose package by hand (added 2026-12-04).** On the same manual route, once the image is
pushed by digest and its signature and digest are verified, `scripts/publish_devnet_compose.py` publishes the package
in three of the four steps below, the owner's own work coming in between (its docstring gives each check):
1. `publish --version <version> --scarab-image ghcr.io/kd5ujc-xyz/scarab@sha256:<digest> --record <dir>` runs with
   the credential that pushed the image, as Docker holds it.
   - It publishes both files as `<version>` and `<version>-cluster`, each with a second layer that pins the image.
   - It refuses a version tag that already holds other content.
   - It needs Docker Compose 2.40.1 or later: before it, `publish` said "published" for manifests the registry had
     refused.
   - It reads each tag back and resolves each artifact by digest, so both pins are checked as published.
   - It writes the two files as release assets for an older Compose, and a record of the digests.
   - It prints the owner's keyless `cosign sign` commands and the `cosign verify` commands. The owner signs both
     artifacts by digest in his own terminal, as for the image.
2. `check --record <dir>` runs the retrieval check: each artifact pulled by digest, started, and checked as the CI check
   does; the verdict goes into the record.
3. The assets are attached to the draft release. After the first publication the owner makes the package public and
   links it to the repository.
4. Only when the release is verified, `alias --record <dir> --channel <channel>` moves `<channel>` and
   `<channel>-cluster`, as the image's aliases move. It refuses unless the record holds a passed check of both artifacts
   at the digests their version tags hold. An alias that holds an earlier release's artifact moves only when
   `--expect <file>=<its digest>` names it. If one alias did not move, it reports an incomplete move.

Coordinate publication: build and verify first, upload candidate assets to a draft release, stage
the GHCR image by digest, then independently retrieve and verify both, and the devnet Compose package's variants,
before marking the release complete and advancing aliases. GitHub Releases and GHCR are not an atomic transaction; retain
an explicit incomplete/failed state, retry immutable inputs, and never advertise partial success.
The post-publication verifier also checks anonymously downloadable files after publication.
All release assets and their signature bundles are attached while the release is a draft. The
original public verification receipt is added afterward as a bounded release-notes marker, with
its signature retained in GitHub's attestation service; this supports immutable release assets.
Extracting the notes marker is transport only: its original bytes must still pass publisher,
source/ref and signature verification. A manual retry reuses the original authenticated candidate
run/artifact and validated tag, rather than rebuilding evidence or overriding a version.

## Acceptance under issue 75

| Obligation | Required evidence |
|---|---|
| SBOMs | CycloneDX inventory of resolved transitive JVM dependencies reconciled with the assembly, bundled JNI resources/platforms and licences; separate image/OS inventory. Schema/coverage checks bind each BOM to its artifact. Advisory/licence review is separate from inventory generation. |
| Signing | Verifiable signed attestations over final JAR, SBOM and OCI subjects; verification checks the approved GitHub publisher/workflow identity and source/ref. Checksums alone are not a signature. |
| Provenance | Exact tag/commit, source export, pinned builder/JDK/toolchain, resolved dependency identities, parameters, native inputs, artifact hashes and two-clean-build receipt. Native source rebuild/byte comparison is [#229](https://github.com/KD5UJC-XYZ/scarab/issues/229). |
| Published verification | A separate job downloads release assets and pulls the GHCR digest; checks identity/source/subjects, BOM binding and hashes, compares the downloaded JAR with its reproducibility receipt, runs standalone/native/resource smoke checks and retains results. Wrong identity, modified bytes and mismatched BOM must fail. |

Fat-JAR byte reproducibility is implemented in the
[immutable-source verifier](../reproducible-builds.md), with bounded evidence in
[#276](https://github.com/KD5UJC-XYZ/scarab/pull/276); it does not establish authenticated downloads,
source-built JNI or OCI image byte reproducibility. Reuse that implementation for these stages. Start with the evidenced Linux/amd64 native profile; add each platform
only with its own build/runtime evidence. Define image reproducibility separately. Use
[GitHub artifact attestations](https://docs.github.com/en/actions/how-tos/secure-your-work/use-artifact-attestations/use-artifact-attestations)
without claiming a SLSA level merely because an attestation exists.

## Implementation sequence and closure

The linked implementation guides record tooling and mechanism evidence. The sequence below still
requires owner activation and actual platform/artifact acceptance before issue closure.

1. **#161: promotion, version and fragments.** Reconcile integration branches; implement source-rule
   and conventional-title checks; trial and pin the fragment collector on the actual corpus;
   implement release-please integration, tag-derived sbt/export metadata and compatibility-row
   validation. Prove concurrent fragment arrival, malformed input, repeat collection, prerelease retention,
   stable cleanup, stalled/abandoned publication, version mismatch and forbidden-main-source
   controls. Owner applies rules/settings.
2. **#75 / #229: candidate artifacts.** Reuse the clean fat-JAR verifier; rebuild native inputs;
   create candidate JAR/image inventories and SBOMs, immutable input/provenance records and smoke
   receipts. No publisher credentials in PR builds. Check tooling compatibility with pinned sbt.
3. **#75: authorized publication.** Install approved minimal credentials/environment policies;
   implement signing/attestation, draft/staged publication, independent retrieval/verification and
   failure/retry controls, including rejection of public completion/production-alias advancement
   before the release assets, the image and the devnet Compose variants all pass verification. Dry-run orchestration before enabling prerelease publication;
   production still requires the v0.2 gate and appropriate release approval.
4. **#76: operator delivery.** Document release downloads and GHCR use. The devnet Compose package above is a
   newcomer's devnet, not operator delivery: operator Compose/Kubernetes,
   persistent volumes, metrics/health checks and role/key-mount conventions remain its separate
   packaging acceptance, not implied by publishing an image.

Implementations update this status and their issue checklists with exact source/run/artifact
receipts. Planning does not close #75/#161/#76 or change milestone/protection settings. Release
support lives in [the release compatibility section](../compatibility.md#release-support), supported
by the component/evidence matrix rather than inferred from a SemVer number.

## Reference inspected

Ottochain at `7ada01f1b8433b50acd5d86aa2388dd3f0e611f2`:
[release-please workflow](https://github.com/scasplte2/ottochain/blob/7ada01f1b8433b50acd5d86aa2388dd3f0e611f2/.github/workflows/release-please.yml),
[JAR release workflow](https://github.com/scasplte2/ottochain/blob/7ada01f1b8433b50acd5d86aa2388dd3f0e611f2/.github/workflows/release.yml),
[container workflow](https://github.com/scasplte2/ottochain/blob/7ada01f1b8433b50acd5d86aa2388dd3f0e611f2/.github/workflows/docker.yml),
[release configuration](https://github.com/scasplte2/ottochain/blob/7ada01f1b8433b50acd5d86aa2388dd3f0e611f2/release-please-config.json)
and [dynver settings](https://github.com/scasplte2/ottochain/blob/7ada01f1b8433b50acd5d86aa2388dd3f0e611f2/version.sbt).
This is the reference for release-please/tag/dynver and dual distribution. Scarab adds fragment
consolidation, Docker-only reproducible builds, protected promotion and the #75 assurance gates.
