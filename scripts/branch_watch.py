#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Branch watch: the remote branches holding commits that no base branch and no pull request carries.

Finished work must not sit invisible on a branch (#1664): a branch whose commits reached no base branch and that no
pull request carries is either work to land or work to drop, and this watch keeps the list of them in one issue. A
branch of the repository is listed when, at the time of the run,

- it is not a base branch: `main`, `dev`, `release/*`, or an integration branch, a `land/*` branch that a pull request
  (open or merged) targets;
- some of its commits (merges aside) are in no base branch, by ancestry or by patch id (`git rev-list --cherry-pick`),
  so a commit cherry-picked or rebased onto a base counts as landed;
- no pull request carries it: no open pull request has it as its head branch, contains its tip, holds every one of
  those commits by patch id, or names it at its tip in a `Carries:` line of its description (a line
  ``Carries: `feat/x` at 1a2b3c4d5``, for a branch carried across a rebase that changed its patches); and no merged
  pull request had its tip as its head (a squash merge leaves the branch's commits outside every base) or named it
  at its tip in a `Carries:` line;
- its tip was committed at least `--min-age-hours` (24) before the run, so work in progress is left alone.

An integration branch is listed the same way against `main`, `dev` and `release/*`. A branch whose pull request
merged by squash and was then given more commits is listed again, as it holds work that did not land.

The watch never reports an absence it cannot prove (CNF-2): when the clone is shallow, the fetched branches differ
from the remote's, `main` is missing, a page of the pull request listing cannot be read or the listing does not hold
exactly the pull requests whose `refs/pull/<n>/head` the remote advertises, or a pull request's head cannot be
fetched, it prints `incomplete: <reason>`, writes that as the summary, leaves the issue as it is and exits 3.

    python3 scripts/branch_watch.py --repository OWNER/NAME [--output FILE] [--summary FILE] [--apply]

`--apply` creates, updates, reopens or closes the one issue titled `ISSUE_TITLE` that carries `MARKER` among the
issues the workflow's token created (`.github/workflows/branch-watch.yml`). Without `--apply` nothing is written to
GitHub. Reads with `gh api` and `git`; standard library only.
"""
from __future__ import annotations

import argparse
import fnmatch
import json
import os
import re
import subprocess
import sys
from dataclasses import dataclass, field
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Callable

ISSUE_TITLE = 'Branch watch: commits in no base branch and no pull request'
MARKER = '<!-- branch-watch -->'
# The labels and milestone the issue is created with, as the triage report's (docs/process.md, "Labels and milestones").
LABELS = ('area:scripts', 'priority:P2', 'status:backlog')
MILESTONE = 'reference-parity'
BASES = ('main', 'dev', 'release/*')
INTEGRATION = 'land/*'
REQUIRED_BASE = 'main'
PER_PAGE = 100
INCOMPLETE = 3
TRACKING = 'refs/branch-watch'
CARRIES = re.compile(r'^\s*Carries:(.*)$', re.M)
CARRIED = re.compile(r'`([^`\s]+)`\s+at\s+([0-9a-f]{7,40})\b')

Gh = Callable[[list[str], 'str | None'], str]


class Incomplete(Exception):
    """The evidence the watch needs could not be read whole."""


@dataclass(frozen=True)
class Pull:
    number: int
    state: str
    merged: bool
    head_ref: str | None
    head_sha: str
    base_ref: str
    body: str

    def carries(self, branch: str, tip: str) -> bool:
        """Whether a `Carries:` line of the description names `branch` at `tip` (a prefix of 7 or more digits)."""
        return any(name == branch and tip.startswith(sha)
                   for line in CARRIES.findall(self.body) for name, sha in CARRIED.findall(line))


@dataclass
class Branch:
    name: str
    tip: str
    committed: datetime
    integration: bool = False
    unlanded: list[str] = field(default_factory=list)
    status: str = 'landed'
    by: list[int] = field(default_factory=list)

    def record(self) -> dict:
        return {'branch': self.name, 'tip': self.tip, 'committed': self.committed.isoformat(),
                'integration': self.integration, 'unlanded': len(self.unlanded), 'status': self.status,
                'pullRequests': self.by}


class Git:
    def __init__(self, root: Path, remote: str):
        self.root, self.remote = root, remote

    def __call__(self, *args: str) -> str:
        done = subprocess.run(['git', '-C', str(self.root), *args], capture_output=True, text=True, check=False)
        if done.returncode != 0:
            raise Incomplete(f'git {args[0]} failed: {done.stderr.strip()[:300]}')
        return done.stdout

    def ok(self, *args: str) -> bool:
        return subprocess.run(['git', '-C', str(self.root), *args], capture_output=True, check=False).returncode == 0


def gh(arguments: list[str], text: str | None = None) -> str:
    done = subprocess.run(['gh', *arguments], input=text, capture_output=True, text=True, check=False)
    if done.returncode != 0:
        raise Incomplete(f'gh {" ".join(arguments[:2])} failed: {done.stderr.strip()[:300]}')
    return done.stdout


def pages(run: Gh, path: str) -> list[dict]:
    """Every item of a listing, page by page until a page is short; any unreadable page makes the run incomplete."""
    items, page = [], 1
    while True:
        separator = '&' if '?' in path else '?'
        try:
            got = json.loads(run(['api', f'{path}{separator}per_page={PER_PAGE}&page={page}'], None) or 'null')
        except (Incomplete, json.JSONDecodeError) as e:
            raise Incomplete(f'{path} page {page} unreadable: {e}') from e
        if not isinstance(got, list):
            raise Incomplete(f'{path} page {page} is not a list')
        items.extend(got)
        if len(got) < PER_PAGE:
            return items
        page += 1


def pulls(run: Gh, repository: str, advertised: dict[int, str]) -> list[Pull]:
    """Every pull request of the repository, which must be exactly those whose head the remote advertises."""
    listed = {}
    for item in pages(run, f'repos/{repository}/pulls?state=all&direction=asc'):
        head, base = item.get('head') or {}, item.get('base') or {}
        own = ((head.get('repo') or {}).get('full_name') == repository)
        listed[int(item['number'])] = Pull(int(item['number']), item.get('state', ''), bool(item.get('merged_at')),
                                          head.get('ref') if own else None, head.get('sha', ''),
                                          base.get('ref', ''), item.get('body') or '')
    if set(listed) != set(advertised):
        missing, extra = sorted(set(advertised) - set(listed)), sorted(set(listed) - set(advertised))
        raise Incomplete(f'the pull request listing differs from the remote\'s pull refs: '
                         f'{len(missing)} advertised but not listed {missing[:5]}, {len(extra)} listed but not '
                         f'advertised {extra[:5]}')
    return [listed[n] for n in sorted(listed)]


def remote_heads(git: Git, prefix: str) -> dict[str, str]:
    return {line.split('\t')[1].removeprefix(prefix): line.split('\t')[0]
            for line in git('ls-remote', git.remote, f'{prefix}*').splitlines() if '\t' in line}


def collect(git: Git, run: Gh, repository: str, now: datetime, min_age: timedelta, fetch: bool) -> list[Branch]:
    if git('rev-parse', '--is-shallow-repository').strip() != 'false':
        raise Incomplete('the clone is shallow: its history cannot show where commits landed')
    advertised = remote_heads(git, 'refs/heads/')
    pull_refs = {int(name.removesuffix('/head')): sha
                 for name, sha in remote_heads(git, 'refs/pull/').items() if name.endswith('/head')}
    if fetch:
        git('fetch', '--quiet', '--prune', '--no-tags', git.remote,
            f'+refs/heads/*:{TRACKING}/heads/*')
    fetched = {line.split(' ')[1].removeprefix(f'{TRACKING}/heads/'): line.split(' ')[0]
               for line in git('for-each-ref', '--format=%(objectname) %(refname)', f'{TRACKING}/heads/').splitlines()}
    if fetched != advertised:
        raise Incomplete('the fetched branches differ from the branches the remote advertises')
    if REQUIRED_BASE not in advertised:
        raise Incomplete(f'the remote has no {REQUIRED_BASE} branch')
    prs = pulls(run, repository, pull_refs)
    targeted = {p.base_ref for p in prs if p.state == 'open' or p.merged}
    integration = sorted(b for b in advertised if fnmatch.fnmatch(b, INTEGRATION) and b in targeted)
    bases = sorted(b for b in advertised if any(fnmatch.fnmatch(b, pattern) for pattern in BASES))
    open_prs = [p for p in prs if p.state == 'open']
    for p in open_prs:
        if fetch:
            git('fetch', '--quiet', '--no-tags', git.remote, f'+refs/pull/{p.number}/head:{TRACKING}/pull/{p.number}')
        if git('rev-parse', f'{TRACKING}/pull/{p.number}').strip() != pull_refs[p.number]:
            raise Incomplete(f'the head of pull request #{p.number} was not fetched')
    out = []
    for name, tip in sorted(advertised.items()):
        if name in bases:
            continue
        ref = f'{TRACKING}/heads/{name}'
        committed = datetime.fromtimestamp(int(git('log', '-1', '--format=%ct', ref).strip()), timezone.utc)
        branch = Branch(name, tip, committed, integration=name in integration)
        against = bases if branch.integration else bases + integration
        unlanded = None
        for base in against:
            right = set(git('rev-list', '--no-merges', '--cherry-pick', '--right-only',
                            f'{TRACKING}/heads/{base}...{ref}').split())
            unlanded = right if unlanded is None else unlanded & right
            if not unlanded:
                break
        branch.unlanded = sorted(unlanded or [])
        if branch.unlanded:
            classify(git, branch, ref, open_prs, [p for p in prs if p.merged], now, min_age)
        out.append(branch)
    return out


def classify(git: Git, branch: Branch, ref: str, open_prs: list[Pull], merged: list[Pull], now: datetime,
             min_age: timedelta) -> None:
    for p in open_prs:
        head = f'{TRACKING}/pull/{p.number}'
        if (p.head_ref == branch.name or p.carries(branch.name, branch.tip)
                or git.ok('merge-base', '--is-ancestor', ref, head)
                or not set(branch.unlanded) & set(git('rev-list', '--no-merges', '--cherry-pick', '--right-only',
                                                      f'{head}...{ref}').split())):
            branch.by.append(p.number)
    if branch.by:
        branch.status = 'carried'
        return
    landed = [p.number for p in merged if p.head_sha == branch.tip or p.carries(branch.name, branch.tip)]
    if landed:
        branch.status, branch.by = 'merged', landed
    elif now - branch.committed < min_age:
        branch.status = 'young'
    else:
        branch.status = 'listed'


def report(branches: list[Branch], repository: str, now: datetime, min_age: timedelta) -> str:
    listed = [b for b in branches if b.status == 'listed']
    lines = [MARKER, '',
             f'Remote branches with commits in no base branch that no pull request carries, their tips older than '
             f'{int(min_age.total_seconds() // 3600)} hours, as of {now.strftime("%Y-%m-%d %H:%M")} UTC '
             f'(`scripts/branch_watch.py`; its docstring says what lands a commit and what carries a branch). Each '
             f'is work to land through a pull request, to name in one (`Carries:`), or to delete.', '']
    for title, rows in (('Branches', [b for b in listed if not b.integration]),
                        ('Integration branches (against main, dev and release)', [b for b in listed if b.integration])):
        if not rows:
            continue
        lines += [f'### {title}', '', '| Branch | Tip | Committed | Commits not landed |', '|---|---|---|---|']
        lines += [f'| [`{b.name}`](https://github.com/{repository}/tree/{b.name}) | {b.tip[:9]} | '
                  f'{b.committed.strftime("%Y-%m-%d")} | {len(b.unlanded)} |' for b in rows]
        lines.append('')
    if not listed:
        lines += ['None.', '']
    young = sum(1 for b in branches if b.status == 'young')
    carried = sum(1 for b in branches if b.status == 'carried')
    lines.append(f'Not listed: {carried} carried by an open pull request, {young} younger than the threshold.')
    return '\n'.join(lines) + '\n'


def apply_issue(run: Gh, repository: str, body: str, count: int) -> str:
    """Create, update, reopen or close the one watch issue, found by its title and marker among the issues the
    workflow's token created."""
    issues = [i for i in pages(run, f'repos/{repository}/issues?state=all&creator=github-actions%5Bbot%5D')
              if i.get('title') == ISSUE_TITLE and MARKER in (i.get('body') or '') and 'pull_request' not in i]
    issue = max(issues, key=lambda i: i['number']) if issues else None
    if issue is None:
        if count == 0:
            return 'no branch listed, and no watch issue: none created'
        labels = [argument for label in LABELS for argument in ('--label', label)]
        return 'created ' + run(['issue', 'create', '--repo', repository, '--title', ISSUE_TITLE, *labels,
                                 '--milestone', MILESTONE, '--body-file', '-'], body).strip()
    number = str(issue['number'])
    if issue.get('body') != body:
        run(['issue', 'edit', number, '--repo', repository, '--body-file', '-'], body)
    if count and issue.get('state') == 'closed':
        run(['issue', 'reopen', number, '--repo', repository], None)
        return f'reopened and updated #{number}'
    if not count and issue.get('state') == 'open':
        run(['issue', 'close', number, '--repo', repository], None)
        return f'updated and closed #{number}'
    return f'updated #{number}'


def main(argv: list[str] | None = None, run: Gh = gh, root: Path | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.split('\n\n')[0])
    parser.add_argument('--repository', default=os.environ.get('GITHUB_REPOSITORY'), help='OWNER/NAME')
    parser.add_argument('--remote', default='origin')
    parser.add_argument('--min-age-hours', type=float, default=24.0)
    parser.add_argument('--now', help='the time of the run, ISO 8601 (tests)')
    parser.add_argument('--no-fetch', action='store_true', help='use the refs a previous run fetched')
    parser.add_argument('--output', help='write every branch\'s record as JSON here')
    parser.add_argument('--summary', help='write the report (or the incomplete reason) here')
    parser.add_argument('--apply', action='store_true', help='keep the watch issue in step with the report')
    args = parser.parse_args(argv)
    if not args.repository:
        parser.error('--repository is required (or GITHUB_REPOSITORY)')
    now = datetime.fromisoformat(args.now) if args.now else datetime.now(timezone.utc)
    min_age = timedelta(hours=args.min_age_hours)
    git = Git(root or Path.cwd(), args.remote)
    try:
        branches = collect(git, run, args.repository, now, min_age, not args.no_fetch)
    except Incomplete as e:
        print(f'incomplete: {e}')
        if args.summary:
            Path(args.summary).write_text(f'Branch watch incomplete: {e}\n')
        return INCOMPLETE
    body = report(branches, args.repository, now, min_age)
    count = sum(1 for b in branches if b.status == 'listed')
    if args.output:
        Path(args.output).write_text(json.dumps([b.record() for b in branches], indent=1) + '\n')
    if args.summary:
        Path(args.summary).write_text(body)
    print(f'{count} branches listed of {len(branches)}')
    if args.apply:
        try:
            print(apply_issue(run, args.repository, body, count))
        except Incomplete as e:
            print(f'incomplete: {e}')
            return INCOMPLETE
    return 0


if __name__ == '__main__':
    sys.exit(main())
