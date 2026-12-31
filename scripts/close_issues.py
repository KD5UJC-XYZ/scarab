#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Close the issues that the pull requests merged into `dev` name, as GitHub does only for the default branch.

    python3 scripts/close_issues.py --before SHA --after SHA             what a push to dev brought
    python3 scripts/close_issues.py --before SHA --after SHA --dry-run   say what it would close

GitHub reads "closes #N" and its other keywords in a pull request only when it targets the default branch, `main`; work
lands on `dev` (docs/promotion-cutover.md). `.github/workflows/close-issues.yml` runs this on every push to `dev`. For
each commit of the push it reads the keywords in its message and in the description of the pull request that was merged
into `dev` as that commit, and closes the open issues of this repository they name, with a comment. Code and HTML
comments are not read, so a template's example closes nothing; an indented line is taken for code unless it is a list's
item. The comment is the record: a run that is repeated leaves an issue that was opened again alone. An issue that does
not exist is reported; any other failed read or write fails the run, after the rest, so that it is repeated.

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
UNREAD = re.compile(r"<!--.*?(?:-->|\Z)|^[ \t]*(?P<fence>`{3,}|~{3,}).*?(?:^[ \t]*(?P=fence)|\Z)"
                    r"|^(?: {4}|\t)(?![ \t]*(?:[-*+]|\d+[.)])[ \t])[^\n]*|(?P<ticks>`+)[^`].*?(?P=ticks)",
                    re.DOTALL | re.MULTILINE)
KEYWORD = r"\b(?:close[sd]?|fix(?:e[sd])?|resolve[sd]?)\b:?[ \t]+"


def named(body: str, repository: str) -> list[int]:
    """The issues of `repository` that a description or a commit message says it closes."""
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
        commits += [(commit["sha"], commit["commit"]["message"]) for commit in compared["commits"]]
        if len(commits) >= compared["total_commits"] or not compared["commits"]:
            break
        page += 1
    require(len(commits) == compared["total_commits"], "the commits of the push were not all read")
    closed, failed = [], []
    for sha, message in commits:
        sources = [(f"commit {sha}", message)]
        for pull in json.loads(api(f"repos/{repository}/commits/{sha}/pulls?per_page=100")):
            if pull.get("merged_at") and pull.get("merge_commit_sha") == sha and pull["base"]["ref"] == BRANCH:
                sources.insert(0, (f"#{pull['number']}", pull.get("body") or ""))
        for source, text in sources:
            for number in named(text, repository):
                if number in closed:
                    continue
                try:
                    if close_one(api, repository, number, source, sha, dry_run):
                        closed.append(number)
                except PolicyError as error:
                    if "HTTP 404" in str(error) or "HTTP 410" in str(error):
                        print(f"{source} names #{number}, which does not exist", file=sys.stderr)
                    else:
                        failed.append(f"#{number}, named by {source}: {error}")
    require(not failed, "; ".join(failed))
    return closed


def close_one(api, repository: str, number: int, source: str, sha: str, dry_run: bool) -> bool:
    """Close one issue, unless it is closed, is a pull request, or was closed for this commit before."""
    at = f"repos/{repository}/issues/{number}"
    issue = json.loads(api(at))
    if issue.get("state") != "open" or "pull_request" in issue:
        return False
    record, page = f"<!-- close-issues {sha} -->", 1
    while batch := json.loads(api(f"{at}/comments?per_page=100&page={page}")):
        if any(record in (comment.get("body") or "") for comment in batch):
            print(f"#{number} was closed for {sha} before and is open again: left alone")
            return False
        page += 1
    print(f"{'would close' if dry_run else 'closing'} #{number}, named by {source}")
    if not dry_run:
        api("-X", "PATCH", at, "-f", "state=closed", "-f", "state_reason=completed")
        api("-X", "POST", f"{at}/comments", "-f", f"body=Closed by {source}, merged into `{BRANCH}`.\n\n{record}")
    return True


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
