<!-- SPDX-License-Identifier: Apache-2.0 -->
# Have Codex review a promotion or a release (owner-run)

**Status: Current.** The rule is the release design's [review model](../design/releases.md#review-model): an agent
starts every promotion of `dev` to `main` and every release run under the repository's bot account, and the owner
approves the run after a Codex review the owner triggers. This page is what the owner points that Codex session at.
Reviews of ordinary pull requests are [review-a-change.md](review-a-change.md), started by agents.

## For the owner

1. Wait until the run is waiting for your approval in its environment (`promotion-main`, `scarab-release-pr` or a
   `release-*` environment), and copy the run's URL.
2. Open a Codex session in a checkout of `main` at its current head, with the network on and the GitHub CLI signed
   in, using the reviewer model that `scripts/codex_review.py` pins (`MODEL`) at effort `high`.
3. Say: *"Follow docs/playbooks/review-a-promotion-or-release.md and review the run <run URL>."*
4. Read the review it posts. Approve the run only when the review names that same run and attempt, its verdict is
   **no findings**, or you have resolved each finding. The review informs your approval; it never replaces it.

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
- who started it (`triggering_actor`): it must be the repository's bot account, or the release App for a run at a
  reserved tag ([review model](../design/releases.md#review-model)); anyone else is a P1 finding;
- its inputs (`gh run view <run id> --log` up to the waiting job, or the run's summary): the pull request number and
  the full base and head commits of a promotion; the cut, tag, channel and control-plane commit of a release run;
  the audit digest the preflight displayed, where the run shows one.

Check that the inputs name this repository and that the pull request's base and head
(`gh pr view <N> --json baseRefName,headRefName,headRepository,baseRefOid,headRefOid`) are the run's commits, the
head in this repository (a fork can name its branch `dev`). If you cannot establish the run's identity, the verdict is
**not verified** and you stop there.

### 2. Checks for a promotion

Review the range the run names: `git log --first-parent <base>..<head>` and `git diff <base>...<head>`.

1. **Every change came through a reviewed pull request.** For each commit in the range, find the pull request that
   merged it into `dev` (`gh api repos/{owner}/{repo}/commits/<sha>/pulls`). List any commit without one.
2. **Each of those pull requests passed its policy:** its `PR policy` check succeeded at its merged head (the
   policy holds the level, the independent review in either of the forms CONTRIBUTING allowed when it was opened,
   Deviations and Gaps, and [FMT-1](../design-rules.md#fmt-1) approval records), and it was not a draft when
   merged.
3. **The head is green:** every check that `CHECKS` in `scripts/promotion_rules.py` requires passed at the head; a
   check CI runs only by hand is not expected. Note the latest nightly E2E and Fuzz runs and whether they ran on
   this head.
4. **Changelog fragments:** each pull request that needed one ([changes/README.md](../../changes/README.md)) added
   it, in that README's form.
5. **Nothing private or local in the diff:** read it for host names, IP addresses, home-directory paths and key
   material; a recorded `scripts` or preflight check of the head counts as evidence, a run of the candidate's own
   script does not.
6. **Nothing unexplained:** no file changed in the diff that none of the listed pull requests changed.

### 3. Checks for a release run

Name the stage, and check what that stage has:

- **Preparation** (`scarab-release-pr`): the proposal's version, channel and tag agree as the
  [version authority](../design/releases.md#version-authority-and-proposal) requires, from the conventional commits
  since the previous release of that line or from a reviewed maintenance or recovery choice
  ([release PR preparation](../release-pr-preparation.md)); the changelog pages place every selected fragment
  section exactly once, unshortened, on the standard area pages
  ([full changelog pages and release notes](../design/releases.md#full-changelog-pages-and-release-notes)), and
  `CHANGELOG.md` links them; for a stable release, only the selected fragments are deleted. On the first run of a
  release there is no pull request yet: review the run's preview artifact instead.
- **Release notes** (any stage that carries them): a true summary. Every advisory they name exists and is fixed at the
  cut; the operator-visible changes match the sections that change flags, configuration, persisted formats or
  requirements; known gaps link open issues; they end with a link to the changelog pages; they name no host, user
  or private path.
- **Reservation and publication** (`release-*`): the exact-cut checks that
  [release publication](../release-publication.md) names succeeded for this cut, and the candidate's artifact ID,
  digest, source and run are the ones the run uses.
- **A stable release:** its acceptance exercised the rebuilt production artifact and its own digest, as the
  [version authority](../design/releases.md#version-authority-and-proposal) requires, not a release candidate's
  artifact; name that artifact and digest.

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

Post it on the pull request the run names. A release run with no pull request yet (the first preparation of a
release) is reviewed on the release's tracking issue (`gh issue comment <issue> --body-file -`), which the agent
names when it starts the run. Give the owner the comment's URL, then stop: the decision to approve is the owner's.
