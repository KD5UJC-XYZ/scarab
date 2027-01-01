<!-- SPDX-License-Identifier: Apache-2.0 -->
# Have Codex review a promotion or a release (owner-run)

**Status: Current.** The rule is the release design's [review model](../design/releases.md#review-model): an agent
opens every [promotion](../promotion-cutover.md) of `dev` to `main` and starts every release run under the repository's
bot account, and the owner approves the pull request or the run after a Codex review the owner triggers. The one other starter is the release App, which
dispatches the publication run at a tag it has reserved. This page is what the owner points that Codex session at.
Reviews of ordinary pull requests are [review-a-change.md](review-a-change.md), started by agents.

## For the owner

1. For a promotion, copy the URL of its pull request into `main`. For a release, wait until the run is waiting for your
   approval in its environment (`scarab-release-pr` or a `release-*` environment), and copy the run's URL.
2. Open a Codex session in a checkout of `main` at its current head, with the network on and the GitHub CLI signed
   in, using the reviewer model that `scripts/codex_review.py` pins (`MODEL`) at effort `high`.
3. Say: *"Follow docs/playbooks/review-a-promotion-or-release.md and review <URL>."*
4. Read the review it posts. Approve only when the review names that same run and attempt, or the promotion's
   head commit as it stands, and either finds
   nothing or every P1 is resolved and you accept its P2 and P3 findings. A **not verified** verdict needs a new
   review once the missing evidence exists. The review informs your approval; it never replaces it.

## For the reviewer (Codex)

You review one promotion or one protected run for the owner, who approves or rejects it.

- Analysis only: make no edit, commit, push, merge or branch change; approve no pull request
  (`gh pr review --approve` is forbidden) and no environment or deployment. Your only write is one comment (below).
- Run no script from the candidate's tree. Read its files as data, through `git show <sha>:<path>` and `git diff`;
  the trusted tools are those of the `main` checkout you are in, and the checks already recorded on GitHub.
- Cite evidence for every finding: a commit, file and line, pull request, run or check name and its URL. Report
  anything you could not check as "not verified", with the reason, and never as passed.

### 1. Identify it exactly

**A promotion** is a pull request: `gh pr view <N> --json baseRefName,headRefName,headRepository,baseRefOid,headRefOid,author`.
Its base is `main`; its head is `promote/<commit>` in this repository, not in a fork, at the commit the name holds; that
commit is on `dev`; its author is the repository's bot account. The range is that base and head. Go on with step 2.

**A release** is a run:

`gh run view <run id> --json name,headBranch,headSha,event,status,attempt,url,createdAt` and
`gh api repos/{owner}/{repo}/actions/runs/<run id>`, for:

- the workflow (release PR preparation or release publication), the attempt, and the
  environment it is waiting on;
- who started it: `actor` and `triggering_actor` (they differ on a rerun) must both be the repository's bot account,
  or `github-actions[bot]` for a reservation that `release-request.yml` started (its run on the push of this very cut
  says so), or the release App for a publication run at a reserved tag ([review model](../design/releases.md#review-model));
  anyone else is a P1 finding;
- its inputs. A waiting run does not show them yet, so the agent that dispatches it posts them as a comment where
  the review goes, naming the run; `release-request.yml` writes them in its own run's summary, with the link of the run it
  started. They are the cut, tag, channel and control-plane commit, and for a preparation the preview
  run it repeats. Check them against what the run does show (its `head_sha`, its job names, the audit digest its
  preflight displays).

If you cannot establish the identity of the promotion or the run, the verdict is **not verified** and you stop there.

### 2. Checks for a promotion

Review the range: `git log --first-parent <base>..<head>` and `git diff <base>...<head>`.

1. **Every change came through a reviewed pull request.** For each commit in the range, find the pull request that
   merged it into `dev` (`gh api repos/{owner}/{repo}/commits/<sha>/pulls`). List any commit without one.
2. **Each of those pull requests met its gates.** Its `PR policy` check succeeded at its merged head and it was not a
   draft when merged; that check is necessary, not enough: it skips bot-authored pull requests and does not read
   dispositions. So also read its body: a `- Level: N` line, the independent review CONTRIBUTING required (linked,
   or written in the body before the cutoff) with each finding's disposition, Deviations and Gaps, and an
   [FMT-1](../design-rules.md#fmt-1) record for a persisted-format change.
3. **The head is green:** every check that `CHECKS` in `scripts/promotion_rules.py` requires passed at the head; a
   check CI runs only by hand is not expected. For **PR title and promotion source**, open the newest run of this pull
   request itself that `gh run list --workflow pr-policy.yml --event pull_request_target --commit <this head>` lists: it
   succeeded, and its step "Read the evidence of a promotion" says `<this head> may be promoted`. Go by the event GitHub
   recorded, never by a run's name or log alone: a run on `pull_request` or `merge_group` executes the snapshot's own
   workflow, which can carry any name and print any line. A pull request into another branch with the same head
   leaves a green check of the same name, so the check alone is not enough either. The latest **Promotion tests** run (`promotion-tests.yml`) dispatched on `promote/<this head>` at this head passed, read job by job: only conformance's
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

Post it on the promotion's pull request; for a release, where the dispatching agent posted the run's inputs: the
preparation pull request, or, for a run with no pull request (the first preparation of a release, reservation and publication), the
release's tracking issue (`gh issue comment <issue> --body-file -`). Give the owner the comment's URL, then stop: the decision to approve is the owner's.
