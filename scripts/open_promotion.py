#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Open the promotion of `dev` to `main`, once the promotion's tests passed on its commit.

    python3 scripts/open_promotion.py                    the newest commit of dev
    python3 scripts/open_promotion.py --commit SHA       a given commit of dev
    python3 scripts/open_promotion.py --commit SHA --test-again

It makes the branch `promote/<commit>`, starts `promotion-tests.yml` on it, waits for the run, and opens the pull request
only when `promotion_evidence.check_commit` accepts it; the owner approves, and the queue of `main` merges. Each step is
skipped when it is already done, so an interrupted call is taken up again with the command it prints first, which names
the commit, as `dev` may have moved. One call at a time for a commit. A run that failed is reported and not repeated
unless `--test-again` asks for it: look at the failure first. The pull request names the latest nightly runs.

Run it under the repository's bot account, so that the owner can approve. Standard library and `gh`.
"""
from __future__ import annotations

import argparse
import os
from pathlib import Path
import sys
import time

sys.path.insert(0, str(Path(__file__).resolve().parent))
import pr_policy as policy  # noqa: E402
import promotion_evidence as evidence  # noqa: E402
from pr_policy import require  # noqa: E402

REPOSITORY = "KD5UJC-XYZ/scarab"


def snapshot(api, repository, commit):
    """Make `promote/<commit>`, or find it at that commit."""
    refs = evidence.read(api, "the promotion's branch",
                         f"repos/{repository}/git/matching-refs/heads/promote/{commit}")
    if not refs:
        api("-X", "POST", f"repos/{repository}/git/refs", "-f", f"ref=refs/heads/promote/{commit}", "-f",
            f"sha={commit}")
        return
    require([(ref["ref"], ref["object"]["sha"]) for ref in refs] == [(f"refs/heads/promote/{commit}", commit)],
            f"the branch promote/{commit} is not at its commit")


def tested(api, repository, commit, again, timeout, sleep, clock):
    """The promotion's tests on `commit`: started when none ran or `again` asks, waited for, and judged."""
    deadline = clock() + timeout
    runs = evidence.runs(api, repository, commit)
    before = max((run["id"] for run in runs), default=0)
    if again or not runs:
        require(all(run.get("status") == "completed" for run in runs), f"run {before} has not ended: wait for it")
        api("-X", "POST", f"repos/{repository}/actions/workflows/{evidence.WORKFLOW}/dispatches", "-f",
            f"ref=promote/{commit}")
        print(f"started {evidence.WORKFLOW} on promote/{commit}", file=sys.stderr)
    else:
        before = 0
    while True:
        new = [run for run in evidence.runs(api, repository, commit) if run["id"] > before]
        if new and max(new, key=lambda run: run["id"]).get("status") == "completed":
            return evidence.check_commit(api, repository, commit)
        require(clock() < deadline, "the promotion's tests have not ended in time: call this again to go on waiting")
        sleep(60)


def nightlies(api, repository):
    """One line for each nightly test: its newest scheduled run that ended."""
    lines = []
    for name in sorted(evidence.TESTS):
        try:
            found = evidence.read(api, f"the nightly runs of {name}", f"repos/{repository}/actions/workflows/"
                                  f"{name}.yml/runs?event=schedule&status=completed&per_page=1")["workflow_runs"]
            lines += [f"- {name}: {run['conclusion']}, {run['created_at'][:10]}, {run['html_url']}" for run in found
                      ] or [f"- {name}: no nightly run"]
        except (policy.PolicyError, KeyError, TypeError):  # information only: an odd answer stops no tested promotion
            lines.append(f"- {name}: could not be read")
    return "\n".join(lines)


def address(api, pull, repository, commit):
    """The address of `pull`, which must be the promotion of the commit that was tested; one that is not is closed. Its
    branch may have been deleted and made again elsewhere."""
    head = pull.get("head") or {}
    if (head.get("ref"), head.get("sha"), (head.get("repo") or {}).get("full_name")) != (
            f"promote/{commit}", commit, repository):
        api("-X", "PATCH", f"repos/{repository}/pulls/{pull['number']}", "-f", "state=closed")
        raise policy.PolicyError(f"{pull['html_url']} was not at the tested commit {commit} and is closed: "
                                 f"delete promote/{commit} and start over")
    return pull["html_url"]


def promote(api, repository, commit=None, *, again=False, timeout=2 * 3600, sleep=time.sleep, clock=time.monotonic):
    """The address of the promotion's pull request."""
    commit = commit or evidence.read(api, "dev", f"repos/{repository}/git/ref/heads/dev")["object"]["sha"]
    evidence.check_on_dev(api, repository, commit)
    ahead = evidence.read(api, "the comparison with main", f"repos/{repository}/compare/main...{commit}?per_page=1")
    require(ahead["ahead_by"] > 0, f"main already holds {commit[:9]}")
    print(f"to take this up again: {evidence.opener(repository, commit)}", file=sys.stderr)
    snapshot(api, repository, commit)
    run = tested(api, repository, commit, again, timeout, sleep, clock)
    owner = repository.split("/", 1)[0]
    pulls = evidence.read(api, "the open promotions", f"repos/{repository}/pulls?state=open&base=main"
                          f"&head={owner}:promote/{commit}&per_page=100")
    if pulls:
        return address(api, pulls[0], repository, commit)
    body = (f"Promotes `dev` at {commit} to `main`: {ahead['ahead_by']} commits.\n\n"
            f"The promotion's tests passed on this commit: "
            f"https://github.com/{repository}/actions/runs/{run}\n\n"
            f"The latest nightly runs, for information:\n\n{nightlies(api, repository)}\n\n"
            "Review it by docs/playbooks/review-a-promotion-or-release.md.\n")
    snapshot(api, repository, commit)  # the tests took a while: the branch is there still, and at the commit
    pull = evidence.read(api, "the new pull request", "-X", "POST", f"repos/{repository}/pulls",
                         "-f", "base=main", "-f", f"head=promote/{commit}", "-f",
                         f"title=chore: promote dev to main at {commit[:9]}", "-f", f"body={body}")
    return address(api, pull, repository, commit)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--repository", default=os.environ.get("GITHUB_REPOSITORY", REPOSITORY))
    parser.add_argument("--commit", help="a full commit of dev (default: its newest)")
    parser.add_argument("--test-again", action="store_true", help="start the tests again after a failure")
    parser.add_argument("--timeout", type=float, default=2 * 3600, help="seconds to wait at most (default 2 hours)")
    args = parser.parse_args()
    require(policy.REPOSITORY.fullmatch(args.repository) is not None, "invalid repository identity")
    from merge_group_policy import gh
    print(promote(gh, args.repository, args.commit, again=args.test_again, timeout=args.timeout))


if __name__ == "__main__":
    try:
        main()
    except policy.PolicyError as error:
        sys.exit(f"open_promotion: {error}")
