#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Whether a commit may be promoted to `main`: it is on `dev`, and the promotion's tests passed on it.

    promotion_evidence.py --event EVENT.json      the pull request event of a promotion; any other pull request passes
    promotion_evidence.py --commit SHA            the same question for a commit

A promotion comes from `promote/<commit>`, an unmoving snapshot of `dev` (`pr_policy.promotion`). Its evidence is the
newest run of `.github/workflows/promotion-tests.yml` started by hand on that branch at that commit, as GitHub recorded
the run: a run on another branch, by another event or of another commit does not count, and an older run that passed does
not outweigh a newer one that did not, as long as GitHub still lists that one: who may write may delete a run. It counts at its first attempt only, whole: after "Re-run failed jobs" a run's
conclusion speaks for some of its jobs, so a failure is repeated as a new run (`open_promotion.py --test-again`). Every
job must have succeeded; only `MAY_SKIP` may be skipped, and each test of `TESTS` must have a job that ran, not counting
those that only prepare it (`PREPARES`). The run executes the workflows of the snapshot itself: they are `dev`'s, reviewed
there, and `scripts/tests/test_nightly_source.py`, part of a required check of `dev`, holds them to the nightly tests.

Every read fails closed. Read-only `gh api` calls; pure standard library.
"""
from __future__ import annotations

import argparse
import json
from pathlib import Path
import os
import sys

sys.path.insert(0, str(Path(__file__).resolve().parent))
import pr_policy as policy  # noqa: E402
from pr_policy import require  # noqa: E402

WORKFLOW = "promotion-tests.yml"
# the jobs of promotion-tests.yml, each a nightly test (scripts/tests/test_promotion_evidence.py)
TESTS = frozenset({"e2e", "fuzz", "faults", "conformance", "secret-timing", "devnet-compose"})
# what conformance.yml does for its nightly run or a publication alone
MAY_SKIP = frozenset({"conformance / the published score is current", "conformance / measure uplc-turbo",
                      "conformance / publish to the reports repository"})
# jobs that choose what to test and test nothing
PREPARES = frozenset({"e2e / Scenarios", "fuzz / seeds"})
SOURCE = " / source / "


def read(api, what, *args):
    answer = api(*args)
    try:
        return json.loads(answer)
    except ValueError as error:
        raise policy.PolicyError(f"the API's answer for {what} is not JSON") from error


def opener(repository, commit):
    """The command that takes the promotion of exactly this commit up again."""
    return f"python3 scripts/open_promotion.py --repository {repository} --commit {commit}"


def runs(api, repository, commit):
    """The runs of the promotion's tests started by hand on `promote/<commit>` at `commit`."""
    branch = f"promote/{commit}"
    found, page, total = [], 1, None
    while True:
        listed = read(api, "the promotion's test runs",
                      f"repos/{repository}/actions/workflows/{WORKFLOW}/runs"
                      f"?event=workflow_dispatch&branch={branch}&head_sha={commit}&per_page=100&page={page}")
        batch = listed.get("workflow_runs") if isinstance(listed, dict) else None
        require(isinstance(batch, list) and type(listed.get("total_count")) is int,
                "a page of the promotion's test runs was not read whole")
        # a run that starts between two pages moves the others on, and the newest would be missed
        require(total in (None, listed["total_count"]), "a test run started while they were read: ask again")
        total = listed["total_count"]
        found += batch
        if len(found) >= total or not batch:
            break
        page += 1
    require(len(found) == total, "the promotion's test runs were not all read")
    require(all(isinstance(run, dict) and type(run.get("id")) is int and type(run.get("run_attempt")) is int
                and all(isinstance(run.get(key), str) for key in ("head_branch", "head_sha", "event", "path", "status"))
                and isinstance(run.get("head_repository"), dict)
                and policy.REPOSITORY.fullmatch(str(run["head_repository"].get("full_name")))
                for run in found), "a record of the promotion's test runs is incomplete")
    require(len({run["id"] for run in found}) == len(found), "a test run was listed twice: ask again")
    return [run for run in found if run["head_branch"] == branch and run["head_sha"] == commit
            and run["event"] == "workflow_dispatch"
            and run["path"].split("@", 1)[0] == f".github/workflows/{WORKFLOW}"
            and run["head_repository"]["full_name"] == repository]


def check_jobs(jobs):
    """Every job succeeded, only MAY_SKIP was skipped, and each test of TESTS ran."""
    bad = [f"{job.get('name')}: {job.get('conclusion') or job.get('status')}" for job in jobs
           if job.get("conclusion") != "success"
           and not (job.get("conclusion") == "skipped" and job.get("name") in MAY_SKIP)]
    require(not bad, "the promotion's tests did not all pass: " + "; ".join(sorted(bad)))
    ran = {job["name"].split(" / ", 1)[0] for job in jobs
           if job.get("conclusion") == "success" and SOURCE not in job["name"]
           and job["name"] not in PREPARES}
    # a test that dev has and main does not know yet must have run too, and is no reason to refuse
    asked = TESTS | {job["name"].split(" / ", 1)[0] for job in jobs}
    require(ran == asked, f"the promotion's run lacked tests: {sorted(asked - ran)}")


def check_on_dev(api, repository, commit):
    require(isinstance(commit, str) and policy.COMMIT.fullmatch(commit), "missing full source commit")
    compared = read(api, "the comparison with dev", f"repos/{repository}/compare/{commit}...dev?per_page=1")
    require(((compared.get("merge_base_commit") or {}) if isinstance(compared, dict) else {}).get("sha") == commit,
            f"{commit[:9]} is not a commit of dev")


def check_commit(api, repository, commit):
    """The id of the run that shows `commit` may be promoted; `PolicyError` with the reason otherwise."""
    check_on_dev(api, repository, commit)
    found = runs(api, repository, commit)
    require(found, f"the promotion's tests have not run on promote/{commit}: "
            f"this runs them and then opens the pull request: {opener(repository, commit)}")
    run = max(found, key=lambda run: run["id"])
    require(run["run_attempt"] == 1, f"run {run['id']} was run again, in part or whole: only a first attempt counts, so "
            f"start a new one: {opener(repository, commit)} --test-again")
    require(run["status"] == "completed", f"the promotion's tests are still running (run {run['id']})")
    jobs, page = [], 1
    while True:
        answer = read(api, "the jobs of the promotion's tests",
                      f"repos/{repository}/actions/runs/{run['id']}/attempts/1/jobs?per_page=100&page={page}")
        batch = answer.get("jobs") if isinstance(answer, dict) else None
        require(isinstance(batch, list) and all(isinstance(job, dict) and isinstance(job.get("name"), str)
                                                and type(job.get("id")) is int for job in batch) and type(answer.get("total_count")) is int,
                "a page of the promotion's jobs was not read whole")
        jobs += batch
        if len(jobs) >= answer["total_count"] or not batch:
            break
        page += 1
    require(len(jobs) == len({job["id"] for job in jobs}) == answer["total_count"],
            "the jobs of the promotion's tests were not all read")
    check_jobs(jobs)
    require(run.get("conclusion") == "success", f"the promotion's test run {run['id']} ended {run.get('conclusion')}")
    return run["id"]


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--repository", default=os.environ.get("GITHUB_REPOSITORY"))
    what = parser.add_mutually_exclusive_group(required=True)
    what.add_argument("--event", type=Path)
    what.add_argument("--commit")
    args = parser.parse_args()
    require(args.repository is not None and policy.REPOSITORY.fullmatch(args.repository), "invalid repository identity")
    commit = args.commit
    if args.event is not None:
        pr = json.loads(args.event.read_text(encoding="utf-8")).get("pull_request") or {}
        if not policy.promotion(pr):
            print("not a promotion: nothing to check")
            return
        commit = pr["head"]["sha"]
    from merge_group_policy import gh
    print(f"{commit} may be promoted: run {check_commit(gh, args.repository, commit)}")


if __name__ == "__main__":
    try:
        main()
    except policy.PolicyError as error:
        policy.report_failure(error)
