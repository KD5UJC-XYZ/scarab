#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Whether a pull request into a release branch brings only what `main` holds already.

    release_source.py --event EVENT.json      prints the head commit when it does, nothing otherwise

Such a pull request carries every change since the channel's last release. Each of them passed the policy as its own pull
request, so `scripts/pr_policy.py` (`integrated`) does not judge their sum as one change, as it does not for a promotion.
Two heads of this repository qualify:

- a commit of `main`, as a promoted proposal is;
- a commit that joins one with the release branch (docs/release-publication.md#what-to-merge-into-a-release-branch): a
  merge whose first parent is a commit of `main` and whose second is one of the release branch, and which differs from the
  first in files of `.release/proposals/` alone, each as the release branch has it.

Anything else, as an urgent fix, is judged like any pull request. The answer comes from GitHub's record of the commits,
never from a title or a branch's name. Every read fails closed. Read-only `gh api` calls; pure standard library.
"""
from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import sys
from urllib.parse import quote

sys.path.insert(0, str(Path(__file__).resolve().parent))
import pr_policy as policy  # noqa: E402
from pr_policy import require  # noqa: E402

PROPOSALS = ".release/proposals/"
# GitHub lists at most this many files of a comparison
FILES = 300


def read(api, path):
    text = api(path)  # its own refusal is a ValueError too
    try:
        answer = json.loads(text)
    except ValueError as error:
        raise policy.PolicyError(f"the API's answer for {path} is not JSON") from error
    require(isinstance(answer, dict), f"the API's answer for {path} is not an object")
    return answer


def within(api, repository, commit, tip):
    """Whether `commit` is `tip` (a branch or a commit) or one of its ancestors."""
    base = read(api, f"repos/{repository}/compare/{commit}...{tip}?per_page=1").get("merge_base_commit")
    require(isinstance(base, dict) and policy.COMMIT.fullmatch(str(base.get("sha"))),
            f"the comparison of {commit[:9]} with {tip} names no merge base")
    return base["sha"] == commit


def joins(api, repository, head, base):
    """Whether `head` joins a commit of `main` with the release branch, whose tip is `base`."""
    parents = read(api, f"repos/{repository}/git/commits/{head}").get("parents")
    require(isinstance(parents, list) and all(isinstance(p, dict) and policy.COMMIT.fullmatch(str(p.get("sha")))
                                              for p in parents), f"the parents of {head[:9]} were not read")
    if len(parents) != 2:
        return False
    promoted, released = (parent["sha"] for parent in parents)
    if not within(api, repository, promoted, "main") or not within(api, repository, released, base):
        return False
    files = read(api, f"repos/{repository}/compare/{promoted}...{head}").get("files")
    require(isinstance(files, list) and all(isinstance(f, dict) and isinstance(f.get("filename"), str) for f in files),
            f"the files of {head[:9]} were not read")
    if len(files) >= FILES:
        return False
    return all(f["filename"].startswith(PROPOSALS) and f.get("status") in ("added", "modified")
               and policy.COMMIT.fullmatch(str(f.get("sha")))
               and read(api, f"repos/{repository}/contents/{quote(f['filename'])}?ref={released}").get("sha") == f["sha"]
               for f in files)


def on_main(api, repository, pr):
    """Whether the pull request `pr` brings a release branch only what `main` holds."""
    base, head = pr.get("base") or {}, pr.get("head") or {}
    if base.get("ref") not in policy.RELEASE_BRANCHES or not policy.same_repository(pr):
        return False
    require(all(isinstance(side.get("sha"), str) and policy.COMMIT.fullmatch(side["sha"]) for side in (base, head)),
            "missing full commits of the pull request")
    return within(api, repository, head["sha"], "main") or joins(api, repository, head["sha"], base["sha"])


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--repository", default=os.environ.get("GITHUB_REPOSITORY"))
    parser.add_argument("--event", type=Path, required=True)
    args = parser.parse_args()
    require(args.repository is not None and policy.REPOSITORY.fullmatch(args.repository), "invalid repository identity")
    pr = json.loads(args.event.read_text(encoding="utf-8")).get("pull_request") or {}
    from merge_group_policy import gh
    if on_main(gh, args.repository, pr):
        print(pr["head"]["sha"])


if __name__ == "__main__":
    try:
        main()
    except policy.PolicyError as error:
        policy.report_failure(error)
