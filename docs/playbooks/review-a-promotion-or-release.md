<!-- SPDX-License-Identifier: Apache-2.0 -->
# Have Codex review a promotion or a release (owner-run)

**Status: Current.** The rule is the release design's [review model](../design/releases.md#review-model): an agent
starts every promotion of `dev` to `main` and every release run, and the owner approves it after a Codex review the
owner triggers. This page is what the owner points that Codex session at. Reviews of ordinary pull requests are
[review-a-change.md](review-a-change.md), started by agents.

## For the owner

1. Open a Codex session in an up-to-date checkout of the repository with nothing uncommitted, read-only (no write
   access to the checkout is needed), with the network on and the GitHub CLI signed in.
2. Use the reviewer model that `scripts/codex_review.py` pins (`MODEL`), at effort `high`.
3. Say: *"Follow docs/playbooks/review-a-promotion-or-release.md and review pull request N."* For a release run
   waiting for approval without its own pull request, name the release preparation pull request it came from.
4. Read the comment it posts, then approve or reject the run in GitHub. The review informs the approval; it never
   replaces it.

## For the reviewer (Codex)

You are reviewing for the owner, who approves or rejects. Rules:

- Analysis only: make no edit, commit, push, merge or branch change, approve no pull request
  (`gh pr review --approve` is forbidden) and approve no environment or deployment. Your only write is one comment
  on the pull request (below).
- Cite evidence for every finding: a commit, file and line, pull request, run or check name and its URL.
- Report anything you could not check as "not verified", with the reason. Never report a check you did not run as
  passed.

### 1. Identify what you are reviewing

`gh pr view N --json number,title,baseRefName,headRefName,headRefOid,isDraft,body,statusCheckRollup,commits`:

- **Promotion:** base `main`, head `dev`. Review the range `git log --first-parent origin/main..<head>` and the diff
  `git diff origin/main...<head>`.
- **Release preparation:** a pull request that selects a version and writes its changelog pages and notes
  ([release design](../design/releases.md#version-authority-and-proposal), [preparation](../release-pr-preparation.md)).

### 2. Checks for a promotion

1. **Every change came through a reviewed pull request.** For each commit in the range, find the pull request that
   merged it into `dev` (`gh api repos/{owner}/{repo}/commits/<sha>/pulls`). List any commit without one.
2. **Each of those pull requests met its gates:**
   - not a draft when merged;
   - a `- Level: N` line;
   - an "Independent review" section that links a posted review with each finding's disposition;
   - its checks green at its head;
   - for a persisted-format change, the owner's approval recorded as [FMT-1](../design-rules.md#fmt-1) requires;
   - for a difference from the reference, a row with its approval ([REF-7](../design-rules.md#ref-7)).
3. **The head is green:** every check in `statusCheckRollup` passed. Note the latest nightly E2E and Fuzz runs
   (`gh run list --workflow e2e.yml` and `fuzz.yml`) and whether they ran on this head.
4. **Changelog fragments:** every pull request of level 2 or more added one under `changes/`, with a
   `### Added|Changed|Fixed|Removed (<topic>, #<issue>)` heading ([changes/README.md](../../changes/README.md)).
5. **Nothing private or local:** `python3 scripts/check_local_paths.py` on the head, and no host name, IP address or
   key material in the diff.
6. **Nothing unexplained:** no file changed in the diff that none of the listed pull requests changed.

### 3. Checks for a release

1. **Version, channel and tag agree,** as the release design's table requires
   ([version authority](../design/releases.md#version-authority-and-proposal)). The increment matches the
   conventional commits since the previous release of that line.
2. **Changelog pages** ([full changelog pages and release notes](../design/releases.md#full-changelog-pages-and-release-notes)):
   - every selected fragment appears exactly once, unshortened, on one standard area page;
   - the pages follow the standard list and order;
   - `CHANGELOG.md` links the version's pages;
   - for a stable release, only the selected fragments are deleted.
3. **Release notes are a true summary:**
   - every advisory named exists and is fixed at the release commit;
   - the operator-visible changes match the fragments that change flags, configuration, persisted formats or
     requirements;
   - known gaps link open issues;
   - the notes end with a link to the changelog pages, and name no host, user or private path.
4. **Gates on the exact release commit:** CI, Security, cuddle, E2E devnet and Fuzz all passed on that commit.
5. **A stable release:** its acceptance ran on the release candidate's own artifact, as the design requires, and the
   evidence is linked.

### 4. Write and post the review

Write the review to a file outside the checkout, in this form:

```markdown
**Owner-triggered Codex review: <promotion of dev at `<sha>` to main | release `<version>`>**
Model <model>, effort <effort>, at <UTC time>. Verdict: **no findings** | **findings to resolve before approving**

## Findings
1. **P1** <what is wrong>: <evidence links>. <what would resolve it>.
(P1: approving would let a wrong change or a false claim through. P2: should be fixed but need not block.
P3: a nit.)

## Checked
- <check>: <command or source> — <result>

## Not verified
- <check>: <why>
```

Post it with `gh pr comment N --body-file <file>`, and give the owner the comment's URL. Then stop: the decision to
approve is the owner's.
