<!-- SPDX-License-Identifier: Apache-2.0 -->
# Promoting `dev` to `main`

**Status: Implemented tooling, not switched on. Work still targets `main`; the settings are owner operations under
[#161](https://github.com/KD5UJC-XYZ/scarab/issues/161).**

The [release design](design/releases.md#branches-and-protected-promotion) says which branch takes what. After the
cutover, work lands on `dev` through its merge queue, and `main`, still the default branch, takes only promotions.

## A promotion

```sh
python3 scripts/open_promotion.py                 # the newest commit of dev, or --commit SHA
```

An agent runs it under the repository's bot account. It

1. makes the branch `promote/<commit>`, a snapshot of `dev` that never moves, so `dev` goes on taking work meanwhile;
2. starts **Promotion tests** (`promotion-tests.yml`) on it: the nightly tests (E2E, fuzzing, faults, conformance,
   secret timing, the devnet Compose files), whole, with no input that could narrow them;
3. waits, and opens the pull request from that branch into `main` only when every job passed.

A failure opens nothing: look at it first. A test that failed by chance is repeated with `--test-again`; anything else
is fixed on `dev`, and the new commit is promoted instead. The owner then has the promotion
[reviewed](playbooks/review-a-promotion-or-release.md) and approves the pull request, and the queue of `main` merges it
with a merge commit. Nothing is merged back into `dev`: `main` never holds content that `dev` lacks.

There is no bypass. A release that cannot wait goes by a pull request straight into its `release/*` branch, which takes
any source, and the same change then goes into `dev`.

## What is checked

The required check **PR title and promotion source** (`pr-policy.yml`) runs trusted code of the default branch, twice:

- **On the pull request:** `main` accepts only `promote/<commit>` of this repository, at the commit it names
  (`scripts/pr_policy.py`). The commit must be on `dev`, and the newest run of the promotion's tests, started by hand on
  that branch at that commit, must have passed in every job at its first attempt (`scripts/promotion_evidence.py`):
  a failure is repeated as a new run, never by "Re-run failed jobs".
  A nightly run is not evidence: it is recorded on another commit, and it shows only beside the promotion.
- **In the queue of `main`:** a green check is bound to a commit, not to a pull request, and another pull request can
  share the commit. So the queue's own commit is checked (`scripts/merge_group_policy.py`): a merge of `main` and the
  snapshot, with exactly the snapshot's content, whose entry in the queue is the promotion. The evidence is read again.

The queue's workflow and the tests are the snapshot's own, so they are as good as the review that let them into `dev`.
That the snapshot is `dev`'s is shown by the promotion's own run of the check, which executes the default branch's code.
A green check on the commit is not that run by itself: a pull request into another branch leaves one of the same name.
So the owner approves only when the promotion's own run passed
([the review's third check](playbooks/review-a-promotion-or-release.md#2-checks-for-a-promotion)). Before the cutover a promotion is refused,
as `dev` is not yet where reviewed work lands.

CI runs whole on a promotion, but for the comparisons of one change with its base (the growth of the correspondence
baseline, the record of re-pin inventories, the secret scan under the base's own settings): each change had them when it
entered `dev`, and they do not hold for hundreds of changes together (`scripts/change_base.py`).

A failed check does not run again by itself when a test run ends: run it again on the pull request.
`SCARAB_PROMOTION_POLICY` is a repository variable: absent or `transition` until the cutover, then `dev-only-main`; an
unknown value fails.

## The settings

This renders the rulesets and changes nothing:

```sh
python3 scripts/promotion_rules.py --release-app-id "$RELEASE_APP_ID" --sync-app-id "$SYNC_APP_ID"
```

| Ruleset | Subject | What it asks |
|---|---|---|
| Scarab main | `main` | An approved pull request, the required checks, and a merge queue that merges one entry at a time |
| Scarab dev | `dev` | The same, with a queue that squashes and tests up to five entries together; the sync App merges the nightly refresh of the roadmap past it (`scripts/roadmap_sync.py`) |
| Scarab release branches | the four `release/*` branches | The same without a queue; a head need not be up to date, as a release is the proposal's own commit, checked whole before it is published |
| Scarab promotion snapshots | `promote/*` | A snapshot never moves; it can be deleted once merged |
| Scarab authorized release tags | creation of `v*` tags | Only the release App creates them |
| Scarab immutable release tags | `v*` tags | No update and no deletion, by the release App either |

Creation is apart from immutability because a bypass on one combined ruleset would let the App rewrite a release's tag.
The required checks are `CHECKS` in `scripts/promotion_rules.py`: jobs that report on every pull request and every merge
group (`scripts/tests/test_required_checks.py`). A name no job reports would leave merges waiting for ever, and so
does a workflow that the repository's Actions policy refuses to start. That policy must let
`.github/workflows/pr-policy.yml` start on both of its events, `pull_request_target` and `merge_group`: by default GitHub
refuses the first in a public repository.

Bring `dev` to the tip of `main` before its ruleset is installed: its queue runs `scripts/merge_group_policy.py` and the
workflows as `dev` holds them, so on an older `dev` the required checks never report, and the pull request that would
bring them cannot merge.

The rule on `main` asks for one approval by someone other than the pull request's author. It is the owner's as long as
the bot account opens promotions and nobody else may write. Before anyone else gets write access, make the owner's
approval a rule (a code owner of every path, with `require_code_owner_review` for `main`) in a ruleset of its own: the
release publisher refuses a `Scarab main` that differs from the rendered one.

The release publisher reads the rulesets before it writes anything. GitHub may hide bypass actors from the App, so the
owner's own reading of them is kept as a reviewed audit in the publication policy, made with `--snapshot` and
`--repository` ([release publication](release-publication.md#authority-and-prerequisites)).

Until the settings are on and a promotion, a refused pull request from another branch and a release have been exercised,
report the cutover as incomplete: tests of these scripts establish what the scripts do, not what is installed. The
owner can change the settings; GitHub's ruleset history is the record of that.

GitHub's references: [commit-bound required checks](https://docs.github.com/en/pull-requests/how-tos/merge-and-close-pull-requests/troubleshooting-required-status-checks),
[rules for rulesets](https://docs.github.com/en/repositories/configuring-branches-and-merges-in-your-repository/managing-rulesets/available-rules-for-rulesets).
