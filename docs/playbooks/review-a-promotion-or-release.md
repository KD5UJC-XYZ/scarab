<!-- SPDX-License-Identifier: Apache-2.0 -->
# Have Codex review a promotion or a release (owner-run)

**Status: Current.** The rule is the release design's [review model](../design/releases.md#review-model): an agent
starts every promotion of `dev` to `main` and every release run under the repository's bot account, and the owner
approves the run after a Codex review the owner triggers. The one other starter is the release App, which
dispatches the publication run at a tag it has reserved. This page is what the owner points that Codex session at.
Reviews of ordinary pull requests are [review-a-change.md](review-a-change.md), started by agents.

## For the owner

1. Wait until the run is waiting for your approval in its environment (`promotion-main`, `scarab-release-pr` or a
   `release-*` environment), and copy the run's URL.
2. Open a Codex session in a checkout of `main` at its current head, with the network on and the GitHub CLI signed
   in, using the reviewer model that `scripts/codex_review.py` pins (`MODEL`) at effort `high`.
3. Say: *"Follow docs/playbooks/review-a-promotion-or-release.md and review the run <run URL>."*
4. Read the review it posts. Approve the run only when the review names that same run and attempt and either finds
   nothing or every P1 is resolved and you accept its P2 and P3 findings. A **not verified** verdict needs a new
   review once the missing evidence exists. The review informs your approval; it never replaces it.

## For the reviewer (Codex)

You review one protected run for the owner, who approves or rejects it.

- Analysis only: make no edit, commit, push, merge or branch change; approve no pull request
  (`gh pr review --approve` is forbidden) and no environment or deployment. Your only write is one comment (below).
- Run no script from the candidate's tree. Read its files as data, through `git show <sha>:<path>` and `git diff`;
  the trusted tools are those of the `main` checkout you are in, and the checks already recorded on GitHub.
- Cite evidence for every finding: a commit, file and line, pull request, run or check name and its URL. Report
  anything you could not check as "not verified", with the reason, and never as passed.

### 1. Identify the run exactly

`gh run view <run id> --json name,headBranch,headSha,event,status,attempt,url,createdAt` and
`gh api repos/{owner}/{repo}/actions/runs/<run id>`, for:

- the workflow (`Promote dev to main`, release PR preparation, or release publication), the attempt, and the
  environment it is waiting on;
- who started it: `actor` and `triggering_actor` (they differ on a rerun) must both be the repository's bot account,
  or the release App for a publication run at a reserved tag ([review model](../design/releases.md#review-model));
  anyone else is a P1 finding;
- its inputs. A waiting run does not show them yet, so the agent that dispatches it posts them as a comment where
  the review goes, naming the run: for a promotion the pull request number and the full base and head commits; for
  a release run the cut, tag, channel and control-plane commit, and for a preparation the preview run it repeats.
  Check them against what the run does show (its `head_sha`, its job names, the audit digest its preflight
  displays) and, for a promotion, against the pull request
  (`gh pr view <N> --json baseRefName,headRefName,headRepository,baseRefOid,headRefOid`): base `main`, head `dev` in
  this repository (a fork can name its branch `dev`), and both commits equal.

If you cannot establish the run's identity, the verdict is **not verified** and you stop there.

### 2. Checks for a promotion

Review the range the run names: `git log --first-parent <base>..<head>` and `git diff <base>...<head>`.

1. **Every change came through a reviewed pull request.** For each commit in the range, find the pull request that
   merged it into `dev` (`gh api repos/{owner}/{repo}/commits/<sha>/pulls`). List any commit without one.
2. **Each of those pull requests met its gates.** Its `PR policy` check succeeded at its merged head and it was not a
   draft when merged; that check is necessary, not enough: it skips bot-authored pull requests and does not read
   dispositions. So also read its body: a `- Level: N` line, the independent review CONTRIBUTING required (linked,
   or written in the body before the cutoff) with each finding's disposition, Deviations and Gaps, and an
   [FMT-1](../design-rules.md#fmt-1) record for a persisted-format change.
3. **The head is green:** every check that `CHECKS` in `scripts/promotion_rules.py` requires passed at the head; a
   check CI runs only by hand is not expected. The latest **Promotion tests** run
   (`promotion-tests.yml`) dispatched on `promote/<this head>` at this head passed, read job by job: only conformance's
   `drift`, `uplc-turbo` and `publish` jobs are skipped there. A run on another branch does not count, though its commit
   may be the same; without such a run the verdict is **not verified**. Note the latest nightly runs beside it.
4. **Changelog fragments:** each pull request that needed one ([changes/README.md](../../changes/README.md)) added
   it, in that README's form.
5. **Nothing private or local in the diff:** read it for host names, IP addresses, home-directory paths and key
   material; a recorded `scripts` or preflight check of the head counts as evidence, a run of the candidate's own
   script does not.
6. **Nothing unexplained:** no file changed in the diff that none of the listed pull requests changed.

### 3. Checks for a release run

Name the stage, and check what that stage has:

- **Preparation** (`scarab-release-pr`): the write run repeats a preview run (`write: false`) the agent ran first and
  named; review that preview's artifact and check that the write run's inputs are the preview's. The proposal's version, channel and tag agree as the
  [version authority](../design/releases.md#version-authority-and-proposal) requires, from the conventional commits
  since the previous release of that line or from a reviewed maintenance or recovery choice
  ([release PR preparation](../release-pr-preparation.md)); the changelog pages place every selected fragment
  section exactly once, unshortened, on the standard area pages
  ([full changelog pages and release notes](../design/releases.md#full-changelog-pages-and-release-notes)), and
  `CHANGELOG.md` links them; for a stable release, only the selected fragments are deleted.
- **Release notes** (any stage that carries them): a true summary. Every advisory they name exists and is fixed at the
  cut; the operator-visible changes match the sections that change flags, configuration, persisted formats or
  requirements; known gaps link open issues; they end with a link to the changelog pages; they name no host, user
  or private path.
- **Reservation** (`release-*`, `operation=reserve`): the cut is the merged preparation's, and the tag and channel
  agree with it. Nothing has been built yet.
- **Publication** (`release-*`, the run at the reserved tag): the exact-cut checks that
  [release publication](../release-publication.md) names succeeded for this cut, and the candidate's artifact ID,
  digest, source and run are the ones the run uses.
- **A stable release, before production use:** its acceptance exercised the rebuilt production artifact and its own
  digest, as the [version authority](../design/releases.md#version-authority-and-proposal) requires, not a release
  candidate's artifact. That artifact exists only after publication builds it, so this is checked at the step that
  makes the release the production one, not before.

### 4. Post the review

Post one comment, read from standard input so no file is written:

```sh
gh pr comment <N> --body-file - <<'EOF'
**Owner-triggered Codex review of run <run URL>, attempt <n>**
<Promotion of `<head>` onto `<base>` | Release <version>, stage <stage>, cut `<sha>`>. Started by <actor>.
Model <model>, effort <effort>, at <UTC time>. Verdict: **no findings** | **findings to resolve before approving** | **not verified**

## Findings
1. **P1** <what is wrong>: <evidence links>. <what would resolve it>.

## Checked
- <check>: <command or source>: <result>

## Not verified
- <check>: <why>
EOF
```

P1: approving would let a wrong change, a wrong artifact or a false claim through. P2: should be fixed, need not
block. P3: a nit.

Post it where the dispatching agent posted the run's inputs: the promotion's pull request, the preparation pull
request, or, for a run with no pull request (the first preparation of a release, reservation and publication), the
release's tracking issue (`gh issue comment <issue> --body-file -`). Give the owner the comment's URL, then stop: the decision to approve is the owner's.
