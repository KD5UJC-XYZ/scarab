<!-- SPDX-License-Identifier: Apache-2.0 -->
# Run the gates and preflight, then mark a pull request ready

**Status: Current.** The gates of each level are in
[CONTRIBUTING](../../CONTRIBUTING.md#gates-and-ceremony-by-level-of-change) and the hand-back rules in
[AGENTS.md](../../AGENTS.md#before-you-hand-back); this is the order of work.

1. Name the level of the change from the
   [levels table](../../CONTRIBUTING.md#levels). For a documentation-only change (level 0), check
   relative links with `python3 scripts/check_docs.py` and run non-sbt preflight in step 3. Design
   documents and ADRs also require the reference-claim review described in CONTRIBUTING.
2. For level 1 and above, iterate with a persistent sbt server of your own
   ([CONTRIBUTING](../../CONTRIBUTING.md#fast-iteration-a-persistent-sbt-server-optional)). When the
   substantive change is complete (at any level), run the level's gates on that head.
   Step 3 includes `scripts/sbtw check` for level 1 and above; for level 2 and above also run
   [one scenario per area touched](../../CONTRIBUTING.md#the-one-scenario-per-area) under a devnet name
   of your own.
3. Run the repository-wide checks on the same head, choosing the command by level:

   - Documentation-only (level 0): `scripts/preflight` (non-sbt checks only; `NOT_RUN` in
     [test_preflight_parity.py](../../scripts/tests/test_preflight_parity.py) lists what it leaves to CI).
   - Level 1 and above: `scripts/preflight --check` (also runs the Scala build and tests).

   Mixed changes follow the highest applicable level. Do not add `--check` for documentation-only changes.

   Do not edit the worktree while it runs: the secret scan, the guards and, when selected, `check` read its files. A pull
   request is not ready while it fails ([AGENTS.md](../../AGENTS.md#before-you-hand-back)).
   Without a reachable Docker it runs no step: it prints one `INCOMPLETE: Docker unavailable, gates not run`
   line and exits 3, which is neither a pass nor a failure of the change. `scripts/preflight --doctor` prints
   the JDK pin against the JDK image, whether the prepared dependency repository exists, whether Docker is
   reachable and where the cache lives; its output names local paths, so it stays on the terminal.
4. Fill in the [pull request template](../../.github/pull_request_template.md): the level, each gate
   with its result on the head it ran on, and the deviations from the plan. Every gap the body names is
   tracked by an issue or a roadmap item ([definition of done](../process.md#definition-of-done)); file it
   with `python3 scripts/file_issue.py` (`--help` lists its options; [where a P2 gap goes](../process.md#lifecycle-of-an-item))
   or an issue form.
5. Get the independent review of the final diff and post it on the pull request; from the cutoff
   (CONTRIBUTING.md, "Independent review") never in its description, before it linked from the description's
   "Independent review" section ([review-a-change.md](review-a-change.md)).
6. Verify the checks for the PR's target, then `gh pr ready <number>`.
7. If the target advances, apply [rebase validation](../../CONTRIBUTING.md#rebase-validation)
   and update the evidence in the PR. The independent review covers the final head: a moved merge base (a rebase,
   or the target merged in) needs a review of the whole diff again, unless the rebase went past changes that touch
   none of the pull request's files, which carries the review over
   ([CONTRIBUTING.md](../../CONTRIBUTING.md#independent-review)).
