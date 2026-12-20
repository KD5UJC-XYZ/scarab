<!-- SPDX-License-Identifier: Apache-2.0 -->
# Get an independent review of a pull request

**Status: Current.** The rule is [CONTRIBUTING's independent review](../../CONTRIBUTING.md#independent-review);
this is the order of work.

1. Review the final diff: after recording the gate evidence applicable to this change and target, including any
   [PR-specific owner waiver](../../CONTRIBUTING.md#rebase-validation), and before `gh pr ready`. The pull request stays a draft until
   the review is recorded (step 6).
2. Write a brief in a file outside the checkout, not in a shell command. It names:
   - the repository, the branch, the head commit and the base, and the scope: `git diff <base>...HEAD`;
   - what the change claims, in three to six bullets from the pull request body;
   - that the review is analysis only: no edits, and no delegation back to the author;
   - what to check, citing file and line for every finding: correctness and missed cases, error paths and stack
     safety on deep or untrusted input; every claim about the reference, at its pinned revision (a claim it cannot
     verify is reported as "not verified"); the [design rules](../design-rules.md) the change touches; whether the
     tests would fail if the claimed behaviour were wrong; whether the documents and changelog fragments state
     facts that are true at the head; and any question the change raises of its own;
   - the output: findings ranked P1, P2 and P3, each with file and line, evidence and a suggested fix, or that
     there are none and what was checked.
3. Run the review with `python3 scripts/codex_review.py --level <the body's level> --brief <brief> --out <review
   file outside the worktree>` from the worktree, with everything committed. It runs Codex with the pinned model, at
   the lowest effort the change allows (CONTRIBUTING.md, "Independent review") or at a higher one given with
   `--effort`. The reviewer has a read-only file system and no network for its commands, with approvals, the user's
   and project's exec-policy rules, app connectors and browser tools off, and live web search is requested. It reads
   the reference at its pin from local clones of the reference repositories (the script's `REFERENCES`), into which
   the script first fetches the revisions the diff cites, with their files. Never ask the reviewer to post: you post its review. Your own Codex
   configuration is not loaded, and a worktree with a `.codex` entry at its top level is refused, so the change cannot
   configure the reviewer; the machine's system or managed Codex configuration still applies. To review someone
   else's change, run the base branch's copy (`git show origin/main:scripts/codex_review.py` into a scratch file)
   with `python3 -I` and `--cd` naming the worktree, so no code of the change runs before the sandbox does. A review takes minutes at `high` and longer at `xhigh`; run it in the background rather than block on it.
   Do not run the review through an agent tool's Codex integration: it cannot set the effort, and the model's default
   effort is below every floor. When the reviewer order of CONTRIBUTING.md, "Independent review", reaches Claude
   Sonnet, add `--engine claude`: the script runs `claude --print --restricted` on the pinned Sonnet model. The reviewer can
   read and search the worktree and the scope's diff, which the script writes for it, and use the web, but can run no
   command, and it loads no settings, CLAUDE.md files, memory, hooks or MCP servers, so neither your configuration nor
   the change can configure it; the machine's managed settings still apply.
4. The script accepts a Codex run only if Codex completed its turn with a final message, its session file records the
   pinned model and the effort in every turn with no reroute, the read-only sandbox and the commands' network off,
   and a Claude run only if it ends within its time limit, its JSON result reports success, a final message, output from the pinned
   model, more than one turn and no refused access to the scope, and the review names no private e-mail address; with
   either, the worktree's HEAD and status must be unchanged. It then writes the review with its stamp on the first line. A refused,
   failed, cancelled or empty run is no review: run it again, and never report it as a clean one.
5. Check each finding against the code, scope and threat model before acting on it: the reviewer can be wrong.
   Apply the triage criteria of [CONTRIBUTING](../../CONTRIBUTING.md#independent-review), fixing real in-scope
   findings and recording a one-line rationale for each rejected finding in the posted disposition.
6. Post the review on the pull request, starting with the file the script wrote, stamp included on its first line,
   and each finding quoted with its disposition (fixed in which commit, or rejected and why): as a comment
   (`gh pr comment <number> --body-file <file>`), or as the body of a pull request review
   (`gh pr review <number> --comment --body-file <file>`), which is the way on a workspace fork of a security
   advisory, where comments are not taken.
7. Leave the description alone: it holds no review, no summary and no link. The posted review and the comments
   beside it are the record, and the PR policy check reads them there (CONTRIBUTING.md, "Independent review").
8. If the fixes changed more than wording, run a second, shorter review scoped to the fix commits, through the
   script at the same level with `--base <the head the last review covered>` (the floor still comes from the whole
   pull request), and post it the same way. Follow the bounded-round rule of
   [CONTRIBUTING](../../CONTRIBUTING.md#independent-review): stop on the Round 2 reviewed head when no in-scope P1
   remains (recording dispositions for any rejected or deferred P2/P3 without adding further commits), and keep fixing
   and re-reviewing genuine in-scope P1s until resolved or escalated. The check requires a review of the final head:
   after any later commit, run the review of the commits since the last reviewed head (`--base` that head) and post
   it, while that head is still an ancestor of the new one and the merge base is unchanged; if either fails (an amend
   or force-push of a reviewed commit, a rebase, a merge of the target into the branch, a retarget), run a review of
   the whole diff. A rebase past changes that touch none of the pull request's files needs none: the review of the
   earlier head carries over.

A contributor who is not an agent asks a maintainer or another contributor for the review, who submits it as a
GitHub review of the pull request (`gh pr review`, or the review form on the pull request's page), and steps 5 to 8
are the same. For a pull request created at or
after the cutoff (CONTRIBUTING.md, "Independent review"), the check counts a person's review only in that form,
submitted by someone other than the author.
