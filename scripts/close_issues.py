#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Close the issues that the pull requests merged into `dev` name, as GitHub does only for the default branch.

    python3 scripts/close_issues.py --before SHA --after SHA             what a push to dev brought
    python3 scripts/close_issues.py --before SHA --after SHA --dry-run   say what it would close

GitHub reads "closes #N" and its other keywords in a pull request only when it targets the default branch, `main`; work
lands on `dev` (docs/promotion-cutover.md). `.github/workflows/close-issues.yml` runs this on every push to `dev`. For
each commit of the push it takes the pull request that was merged into `dev` as that commit, reads the keywords in its
description, and closes the open issues of this repository they name, with a comment. Code, quotations of it and HTML
comments are not read, so a template's example closes nothing. It closes nothing twice.

Standard library and `gh`.
"""
from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import re
import sys

sys.path.insert(0, str(Path(__file__).resolve().parent))
from pr_policy import COMMIT, REPOSITORY, PolicyError, require  # noqa: E402

BRANCH = "dev"
UNREAD = re.compile(r"<!--.*?(?:-->|\Z)|^(?P<fence>`{3,}|~{3,}).*?(?:^(?P=fence)|\Z)|(?P<ticks>`+)[^`].*?(?P=ticks)",
                    re.DOTALL | re.MULTILINE)
KEYWORD = r"\b(?:close[sd]?|fix(?:e[sd])?|resolve[sd]?)\b:?[ \t]+"


def named(body: str, repository: str) -> list[int]:
    """The issues of `repository` that a description says it closes."""
    text = UNREAD.sub(" ", body.replace("\r\n", "\n"))
    here = re.escape(repository)
    found = re.findall(rf"{KEYWORD}(?:(?:{here})?#|https://github\.com/{here}/issues/)(\d+)\b", text, re.IGNORECASE)
    return sorted({int(number) for number in found})


def close(api, repository: str, before: str, after: str, dry_run: bool = False) -> list[int]:
    require(REPOSITORY.fullmatch(repository) is not None, "invalid repository identity")
    require(all(COMMIT.fullmatch(sha) for sha in (before, after)), "require full commits")
    commits, page = [], 1
    while True:
        compared = json.loads(api(f"repos/{repository}/compare/{before}...{after}?per_page=100&page={page}"))
        commits += [commit["sha"] for commit in compared["commits"]]
        if len(commits) >= compared["total_commits"] or not compared["commits"]:
            break
        page += 1
    require(len(commits) == compared["total_commits"], "the commits of the push were not all read")
    closed = []
    for sha in commits:
        for pull in json.loads(api(f"repos/{repository}/commits/{sha}/pulls?per_page=100")):
            if not pull.get("merged_at") or pull.get("merge_commit_sha") != sha or pull["base"]["ref"] != BRANCH:
                continue
            for number in named(pull.get("body") or "", repository):
                try:
                    issue = json.loads(api(f"repos/{repository}/issues/{number}"))
                except PolicyError as error:
                    print(f"#{pull['number']} names #{number}, which cannot be read: {error}", file=sys.stderr)
                    continue
                if issue.get("state") != "open" or "pull_request" in issue:
                    continue
                print(f"{'would close' if dry_run else 'closing'} #{number}, named by #{pull['number']}")
                closed.append(number)
                if not dry_run:
                    api("-X", "PATCH", f"repos/{repository}/issues/{number}", "-f", "state=closed", "-f",
                        "state_reason=completed")
                    api("-X", "POST", f"repos/{repository}/issues/{number}/comments", "-f",
                        f"body=Closed by #{pull['number']}, merged into `{BRANCH}`.")
    return closed


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--repository", default=os.environ.get("GITHUB_REPOSITORY", "KD5UJC-XYZ/scarab"))
    parser.add_argument("--before", required=True)
    parser.add_argument("--after", required=True)
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()
    from merge_group_policy import gh
    if not close(gh, args.repository, args.before, args.after, args.dry_run):
        print("no open issue is named")


if __name__ == "__main__":
    try:
        main()
    except PolicyError as error:
        sys.exit(f"close_issues: {error}")
