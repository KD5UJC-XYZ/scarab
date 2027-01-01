#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Close the issues that the pull requests merged into `dev` name, as GitHub does only for the default branch.

    python3 scripts/close_issues.py --before SHA --after SHA             what a push to dev brought
    python3 scripts/close_issues.py --before SHA --after SHA --dry-run   say what it would close

GitHub reads "closes #N" and its other keywords in a pull request only when it targets the default branch, `main`; work
lands on `dev` (docs/promotion-cutover.md). `.github/workflows/close-issues.yml` runs this on every push to `dev`. For
each commit of the push it reads the keywords in its message and in the description of the pull request that was merged
into `dev` as that commit, and closes the open issues of this repository they name, with a comment. Code and HTML
comments are not read, so a template's example closes nothing; a line indented by four is taken for code. A description
edited after its merge is not read either, as a repeated run would act on what nobody merged. An issue that was opened
again after the merge is left alone, whoever closed it before, so a repeated run undoes nobody's decision; it finishes a
closing that failed after its comment. An issue that does not exist is reported; any other failed read or write fails the run, after the rest, so
that it is repeated.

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
UNREAD = re.compile(r"<!--.*?(?:-->|\Z)"
                    r"|^(?P<indent>[ \t]*)(?P<item>(?:(?:[-*+]|\d{1,9}[.)])[ \t]+)+)?(?P<fence>(?P<mark>[`~])(?P=mark){2,}).*?"
                    r"(?:^(?(item)[ \t]*|(?:(?P=indent))? {0,3})(?P=fence)(?P=mark)*[ \t]*$|\Z)"
                    r"|<(?P<tag>code|pre)(?:\s[^<>]*)?>.*?(?:</(?P=tag)\s*>|\Z)"
                    r"|^(?: {4}|\t)[^\n]*|(?P<ticks>`+)[^`].*?(?P=ticks)",
                    re.DOTALL | re.MULTILINE | re.IGNORECASE)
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
        commits += [(commit["sha"], commit["commit"]["message"], commit["commit"]["committer"]["date"])
                    for commit in compared["commits"]]
        if len(commits) >= compared["total_commits"] or not compared["commits"]:
            break
        page += 1
    require(len(commits) == compared["total_commits"], "the commits of the push were not all read")
    closed, failed = [], []
    for sha, message, made in commits:
        sources = [(f"commit {sha}", message, made)]
        for pull in json.loads(api(f"repos/{repository}/commits/{sha}/pulls?per_page=100")):
            if pull.get("merged_at") and pull.get("merge_commit_sha") == sha and pull["base"]["ref"] == BRANCH:
                # the queue made the commit before it merged it
                sources[-1] = (*sources[-1][:2], pull["merged_at"])
                if edited(api, repository, pull):
                    print(f"#{pull['number']} was edited after its merge: its description is not read", file=sys.stderr)
                else:
                    sources.insert(0, (f"#{pull['number']}", pull.get("body") or "", pull["merged_at"]))
        for source, text, merged in sources:
            for number in named(text, repository):
                if number in closed:
                    continue
                try:
                    if close_one(api, repository, number, source, after, merged, dry_run):
                        closed.append(number)
                except PolicyError as error:
                    if "HTTP 404" in str(error) or "HTTP 410" in str(error):
                        print(f"{source} names #{number}, which does not exist", file=sys.stderr)
                    else:
                        failed.append(f"#{number}, named by {source}: {error}")
    require(not failed, "; ".join(failed))
    return closed


def edited(api, repository: str, pull: dict) -> bool:
    """Whether the description was edited after the merge."""
    owner, name = repository.split("/", 1)
    answer = json.loads(api("graphql", "-f", "query=query($owner: String!, $name: String!, $number: Int!) { repository("
                            "owner: $owner, name: $name) { pullRequest(number: $number) { lastEditedAt } } }",
                            "-f", f"owner={owner}", "-f", f"name={name}", "-F", f"number={pull['number']}"))
    at = answer["data"]["repository"]["pullRequest"]["lastEditedAt"]
    return at is not None and at > pull["merged_at"]


def pages(api, path: str):
    page = 1
    while batch := json.loads(api(f"{path}?per_page=100&page={page}")):
        yield from batch
        page += 1


def close_one(api, repository: str, number: int, source: str, push: str, merged: str, dry_run: bool) -> bool:
    """Close one issue, unless it is closed, is a pull request, or was opened, or opened again, after the merge."""
    at = f"repos/{repository}/issues/{number}"
    issue = json.loads(api(at))
    if issue.get("state") != "open" or "pull_request" in issue:
        return False
    if issue["created_at"] >= merged:
        print(f"#{number} was opened after the merge, which cannot have meant it: left alone")
        return False
    if any(event["event"] == "reopened" and event["created_at"] >= merged for event in pages(api, f"{at}/events")):
        print(f"#{number} was opened again after the merge: left alone")
        return False
    record = f"<!-- close-issues {push} -->"
    made = any(record in (comment.get("body") or "") for comment in pages(api, f"{at}/comments"))
    print(f"{'would close' if dry_run else 'closing'} #{number}, named by {source}")
    if not dry_run:
        if not made:
            api("-X", "POST", f"{at}/comments", "-f", f"body=Closed by {source}, merged into `{BRANCH}`.\n\n{record}")
        api("-X", "PATCH", at, "-f", "state=closed", "-f", "state_reason=completed")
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
