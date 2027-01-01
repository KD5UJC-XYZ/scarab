# Release publication and independent verification

This is an implementation for review, not an activated publisher. The checked-in
[policy](../release/publication-policy.json) is disabled, and until it is enabled a merge into a release branch asks for
no release. No environment, App,
registry package, official tag or release is created by installing these files.
[#75](https://github.com/KD5UJC-XYZ/scarab/issues/75) remains open for operator setup
and actual publication acceptance. See the [release design](design/releases.md),
[candidate pipeline](release-candidates.md) and [reproducible builds](reproducible-builds.md).

## Authority and prerequisites

The owner must review and install the repository rules described by
[promotion_rules.py](../scripts/promotion_rules.py), then commit the corresponding
publication policy. The release App may bypass **tag creation only**; immutable
tag update/deletion rules have no bypass. It needs Contents write and Actions write
for the explicit exact-tag dispatch, not Administration write. Its private key must
be an environment secret named `SCARAB_RELEASE_APP_PRIVATE_KEY`; its App ID is the
environment variable `SCARAB_RELEASE_APP_ID`. Do not install the private key as a
repository secret. GitHub-token Packages write is used only for staging/version
aliases; OIDC is used for artifact attestations.

Declare all four planned channel policies: `release-alpha`, `release-beta`,
`release-preprod`, and `release-prod`. Provision and protect only the channels being
activated; others may remain uncreated. The selected environment must exist before
its workflow can proceed. Each channel has two: `release-<channel>` (`environments` in the policy), where the owner
approves the reservation of the tag, and `release-<channel>-publish` (`publishEnvironments`), where the run that the
release App then starts goes on without a second approval. A publishing run that anyone else starts or repeats, as for a
retry, uses `release-<channel>` and asks at each of its jobs. The App's login is `releaseAppLogin` in the policy. Both hold the release App's key. Each `release-<channel>` must have
the owner as required reviewer ([review model](design/releases.md#review-model)), prevent self-review, observably disable administrator
bypass, and deploy from the branch `main` and `v*` tags alone. Each `release-<channel>-publish` has no reviewer, disables administrator
bypass, and deploys from `v*` tags alone. Install the tag rulesets first: they let only the App create such a tag. The policy
records reviewer IDs and typed branch/tag patterns. GET preflight must succeed
**before** a job names the environment; otherwise no credential-bearing job starts.
After approval the job repeats the policy and retained audit checks before minting
an App token or generating signatures. Missing API fields fail closed.

Ruleset GET responses may redact bypass actors for minimal Apps. An owner with
settings visibility can retain the full GET responses and render a reviewed audit
using `promotion_rules.py --snapshot FILE --repository KD5UJC-XYZ/scarab --release-app-id ID --sync-app-id ID`.
Prefer the committed policy snapshot. An explicit dispatch audit is also supported:
preflight bounds it to 64 KiB, validates the full expected policy, retains its original
canonical bytes and SHA256 for the approver, and repeats that check after approval.
The live App must still see the same IDs/update timestamps and its exact bypass
modes. This trusts repository administrators and the API; timestamps are not a
cryptographic defense against an administrator.

The complete `.github/workflows` tree at the selected cut must match approved
current `main`, including unrelated workflows. This keeps release creation compatible
with the minimal App without granting Workflows write. Align/reprepare a stale cut
rather than weakening this guard. Privileged scripts come from that approved control plane. First publication
requires the exact `release/<channel>` tip. A retained attempt can retry after the
branch advances only when its immutable source/tag/candidate identities still agree.
The source and tag object come from the server, not merely checkout metadata.

Release preparation supplies `load_proposal` and pinned Scriv requirements. Its
proposal is planning evidence, not a tag or permission to publish. The coordinator
regenerates same-cut notes and fragment coverage. An initial bootstrap is allowed
only when the enabled owner policy pins the same unpublished planning source/version.
Later `published-stable` baselines require the original independently verified
receipt bytes, their reviewed SHA256/source, and a genuine canonical attestation.

## Coordinator sequence

A merge into a `release/*` branch starts the release. [release-request.yml](../.github/workflows/release-request.yml)
reads the version from the merged commit's reviewed proposal ([scripts/request_release.py](../scripts/request_release.py))
and dispatches [release-publication.yml](../.github/workflows/release-publication.yml)
on trusted `main`, where it waits for the owner's one approval ([review model](design/releases.md#review-model)). It asks
for nothing when that version is released already, and fails when the commit holds no valid proposal or anything besides
it. An agent can start the same run by hand under the repository's bot account. It runs with `operation=reserve`, the approved exact cut, tag, channel
and current control-plane SHA. The protected App reserves a deterministic lightweight
tag and explicitly dispatches the same workflow **at that tag**. It never relies on
an implicitly triggered event from `GITHUB_TOKEN`. Tags are the version authority:
`alpha.N`, `beta.N`, `rc.N`, and unsuffixed versions correspond to alpha, beta,
preprod, and prod.

### What to merge into a release branch

What is released is the commit of the reviewed proposal that the merge brings, not the merge itself. So a stable release
stays on the line of `dev`, where the next proposal looks for its baseline, and nothing else that the release branch holds
is part of a release (`scripts/release_proposal.py`, `released`).

- **As a rule:** the snapshot of `dev` whose newest commit is the proposal, after its promotion to `main`
  (`scripts/open_promotion.py --commit <the proposal's commit>`): the promotion's tests then ran on what is released. If a
  later snapshot was promoted first, make a new proposal.
- **Urgent:** a branch from the release branch itself, with the fix and then a proposal made from the fix
  (`run.cjs` of the [preparation](release-pr-preparation.md#local-preview) writes it), in one pull request. Nothing may have
  been merged into the release branch meanwhile. A fix alone can ask for a version below the one that the branch holds,
  which is refused: select the next one (`next_version`, with its reason). The same fix goes into `dev` in another, with
  the very same changelog fragment: a later proposal without that file is refused on this branch. `main` must hold the
  same workflow files as the proposal, or the publication refuses it.

An urgent release leaves its proposal on the release branch alone, where it conflicts with the next one from `dev`. Join
the two first, and open the pull request from the result:

```sh
git switch -c join-release promote/<commit>
git merge -s ours --no-commit origin/release/<channel>
git checkout origin/release/<channel> -- .release/proposals
git commit
```

The pull request policy does not judge a release that brings only commits of `main`, or such a join, as one change: every
part of it passed the policy before ([scripts/release_source.py](../scripts/release_source.py)). An urgent fix is judged
like any pull request, and so is a release whose head holds anything else.

The join takes the content of `dev`, so an urgent fix that never reached it is gone. The check of the changelog
fragments shows that `dev` names the fix, not that it has it. So the join's description names every urgent change merged
into the release branch since its last release that came from `dev`, with the pull request that brought the fix, or what
replaces it, into `dev`. Before the release is approved, the reviewer finds each one in the files of the proposal's own
commit: a pull request that `dev` merged after that commit is not in the release.

The next proposal on `dev` needs a version that the urgent one did not take and that is not below it
(`next_version`), and after an urgent stable release its baseline stays the last stable release that `dev` holds.

A merge without a new proposal releases nothing: the request's run fails and says why.

### When a publication did not finish

Start the workflow again at the tag, with `operation=publish` and the retained candidate's four inputs. Only while the
release has no draft on GitHub may they be left out, to build the candidate again: a draft, and what is published from it,
belongs to the candidate it was made for, and any other is refused. It asks the owner at each job. "Re-run all jobs"
repeats the run's own inputs: once there is a draft, it serves only a run that had those four. "Re-run failed jobs" is
refused, as the environment it checks was chosen for another attempt. If the tag was reserved and its publication never
started, the same start is the way on: the release request says so and does not start one.

The state sequence is `draft → draft-staged → verified → published → aliased`:

* The canonical reusable candidate job runs `--check` at the exact cut. A separate
  exact-cut tooling/security job runs Python/inventory/error/crypto controls,
  full-history gitleaks and the repository Semgrep rules. PR-only status contexts
  are not misrepresented as release-cut checks. The publisher checks the actual
  successful jobs and original Actions artifact ID/digest/source/run. Candidate
  `status=verified` alone describes inventory binding, not a full-check result.
* Staging copies the verified OCI manifest by digest to a source/candidate staging
  label and creates a GitHub draft with all release assets and original signature
  bundles. GHCR staging is **not assumed private**. Existing assets or tags with
  different bytes are refused, never replaced. The owner must establish package
  creation/association and visibility permissions. Staged reads can use scoped
  credentials; the package must permit genuinely anonymous pulls before public
  verification can pass. No package visibility setting is changed by this code.
* A signed whole-candidate USTAR archive retains all nested native, legal,
  reproducibility and verifier inputs. The receiver authenticates the archive
  **before** bounded regular-file-only extraction, then checks the expected original
  `candidate.json` hash and runs the complete candidate validator. Standalone JAR
  and BOM downloads are checked separately. The archive must fit GitHub's individual
  asset limit (strictly below 2 GiB); an oversized candidate is an incomplete gate,
  not silently truncated or split.
* Independent staged verification retrieves draft bytes and OCI content, checks
  repository/source/ref/issuer/signatures and subject-bound SBOM predicates, then
  exercises the actual JAR and image. Draft visibility requires a push-authorized
  token; this verifier job has Contents write for that API visibility, remains
  protected by the environment, and its implementation performs only GETs.
* Only an authenticated staged verification receipt can make the draft public.
  Public verification then uses anonymous content downloads and an empty registry/
  Docker authentication configuration. It repeats integrity/signature and runtime
  checks. The actual pulled JRE runs the pinned-JDK-compiled resource/service,
  multi-release, BuildInfo, Bouncy Castle and RocksDB checks as well as portable
  JNI/Plutus and standalone CLI checks. Java never runs on the host.
* The final coordinator authenticates the public receipt, sets the version image
  tag only if absent or already identical, and records completion in release notes.
  No production/channel alias or GitHub latest marker is advanced early. GitHub and
  GHCR are not atomic; a failure remains explicitly incomplete.

All ordinary artifacts/signatures are attached while the release is a draft, which
supports GitHub immutable releases. Public verification finishes afterward. Its
**original receipt bytes** and SHA256 are retained in a bounded base64 notes marker;
its signature remains in GitHub's attestation service. `published_receipt.extract_receipt`
recovers those bytes, but unsigned notes are never authority: the consumer must run
`published_receipt.authenticate` against the canonical workflow/source/tag. A later
reviewed baseline can retain the original bytes in Git. Inventory/licence reports
are not legal or advisory approval, even when no unresolved declaration is counted.
A release's licence review counts only the items that are new
([the register of reviewed licences](release-candidates.md#frozen-transport-contract)). The release notes point to the
corresponding source of the image's GPL components as the register's obligations name it: the exact Temurin source
archive with its SHA-256, and Ubuntu's archive for the installed package versions the image SBOM lists.

Retries use the original canonical candidate run, artifact ID/digest and manifest
hash through the explicit retained-candidate inputs. They do not rebuild and replace
immutable evidence. Previously uploaded signature bundles are reused only after
fresh bounded download/hash checks and authentication against every expected
provenance subject (including the whole archive) or exact JAR/image SBOM subject
and predicate. Only local new bundle files are replaced; missing bundles use the
new valid signatures. Ordinary asset bytes are never substituted or overwritten. A published incomplete attempt can resume public verification;
a completed attempt does not republish assets. Keep the original run/artifact and
receipt evidence until recovery completes. Do not delete/recreate an official tag
or overwrite an asset to repair an incomplete attempt.

## Production approval

Every channel, `prod` included, is gated by its protected `release-<channel>` environment:
a reviewer approves the run once, before the tag exists, and publication then proceeds only after the candidate,
receipt and ruleset verification above succeed. The workflow does not require a
produced-block observation for `prod`, and no self-hosted runner is part of the
pipeline. The adopted preprod block remains a v0.2 milestone decision for the
maintainer (see the [release design](design/releases.md)); it is not enforced here.
A produced-block acceptance check could be reconsidered later.

## Validation scope

Focused tests use real loopback HTTP transfers and a synthetic, structurally valid
candidate. Archived public preprod headers test original-byte extraction. They are
mechanism controls, not new native forging verdicts. The pinned real `gh` verifier
was also exercised against genuine upstream `cli/cli` signatures with wrong-source,
workflow, repository/ref and tampered-byte negatives; that verifies the selected tool,
not a Scarab publisher identity. Actual GitHub environment/App/OIDC/GHCR publication
remain owner activation and #75 acceptance work.
