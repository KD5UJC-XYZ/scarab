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

A branch kept unlanded on purpose is named in `HELD` (`docs/data/branch-watch-held.txt`), one line each: the branch,
the issue that accounts for it (`#<n>` or the issue's URL) and the reason, in that order; a line without all three,
or a branch named twice, is refused (exit 2). The issue lists a held branch apart, with its reason and issue, and a
held line whose branch is gone or not listed any more (landed, carried or young), so that the open section shows only the branches no one
has accounted for, newest first, each with its nearest base (the base whose merge base with it is the newest), a
`land/*` base marked.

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
REFUSED = 2
HELD = 'docs/data/branch-watch-held.txt'
HELD_LINE = re.compile(r'^(\S+)\s+(#[1-9][0-9]*|https://github\.com/[\w.-]+/[\w.-]+/issues/[1-9][0-9]*)\s+(\S.*)$')
TRACKING = 'refs/branch-watch'
CARRIES = re.compile(r'^\s*Carries:(.*)$', re.M)
CARRIED = re.compile(r'`([^`\s]+)`\s+at\s+([0-9a-f]{7,40})\b')

Gh = Callable[[list[str], 'str | None'], str]


class Incomplete(Exception):
    """The evidence the watch needs could not be read whole."""


class HeldError(Exception):
    """A line of the held list that does not name a branch, an issue and a reason, or a branch named twice."""


@dataclass(frozen=True)
class Held:
    branch: str
    issue: str
    reason: str


def held_list(text: str) -> dict[str, Held]:
    """The held branches: each line not empty and not a comment is `<branch> <issue> <reason>`."""
    out: dict[str, Held] = {}
    for number, line in enumerate(text.splitlines(), 1):
        if not line.strip() or line.lstrip().startswith('#'):
            continue
        match = HELD_LINE.match(line.strip())
        if match is None:
            raise HeldError(f'{HELD}:{number}: not `<branch> <issue> <reason>`: {line.strip()}')
        if match[1] in out:
            raise HeldError(f'{HELD}:{number}: {match[1]} is held twice')
        out[match[1]] = Held(match[1], match[2], match[3])
    return out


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
    base: str | None = None

    def record(self) -> dict:
        return {'branch': self.name, 'tip': self.tip, 'committed': self.committed.isoformat(),
                'integration': self.integration, 'unlanded': len(self.unlanded), 'status': self.status,
                'pullRequests': self.by, 'base': self.base}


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

    def found(self, *args: str) -> str | None:
        """The output, or None where git answers 1 with nothing (`merge-base` of unrelated histories)."""
        done = subprocess.run(['git', '-C', str(self.root), *args], capture_output=True, text=True, check=False)
        if done.returncode == 1 and not done.stderr.strip():
            return None
        if done.returncode != 0:
            raise Incomplete(f'git {args[0]} failed: {done.stderr.strip()[:300]}')
        return done.stdout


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


def collect(git: Git, run: Gh, repository: str, now: datetime, min_age: timedelta, fetch: bool,
            held: dict[str, Held]) -> list[Branch]:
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
        if branch.status == 'listed':
            branch.base = nearest(git, ref, against)
            if name in held:
                branch.status = 'held'
        out.append(branch)
    return out


def nearest(git: Git, ref: str, bases: list[str]) -> str:
    """The base whose merge base with `ref` was committed last: the branch the work was most likely made from."""
    def when(base: str) -> int:
        fork = git.found('merge-base', f'{TRACKING}/heads/{base}', ref)
        return int(git('log', '-1', '--format=%ct', fork.strip()).strip()) if fork else -1
    return max(bases, key=lambda b: (when(b), b))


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


def report(branches: list[Branch], repository: str, now: datetime, min_age: timedelta,
           held: dict[str, Held]) -> str:
    def newest(rows: list[Branch]) -> list[Branch]:
        return sorted(rows, key=lambda b: (b.committed, b.name), reverse=True)

    def base(b: Branch) -> str:
        return f'**`{b.base}`** (integration)' if b.base and fnmatch.fnmatch(b.base, INTEGRATION) else f'`{b.base}`'

    def link(b: Branch) -> str:
        return f'[`{b.name}`](https://github.com/{repository}/tree/{b.name})'

    listed = [b for b in branches if b.status == 'listed']
    lines = [MARKER, '',
             f'Remote branches with commits in no base branch that no pull request carries, their tips older than '
             f'{int(min_age.total_seconds() // 3600)} hours, as of {now.strftime("%Y-%m-%d %H:%M")} UTC '
             f'(`scripts/branch_watch.py`; its docstring says what lands a commit and what carries a branch). Each '
             f'is work to land through a pull request, to name in one (`Carries:`), to hold in `{HELD}` with its '
             f'issue and reason, or to delete.', '']
    for title, rows in (('Not accounted for', [b for b in listed if not b.integration]),
                        ('Integration branches (against main, dev and release)', [b for b in listed if b.integration])):
        lines += [f'### {title}', '']
        if not rows:
            lines += ['None.', '']
            continue
        lines += ['| Branch | Tip | Committed | Commits not landed | Nearest base |', '|---|---|---|---|---|']
        lines += [f'| {link(b)} | {b.tip[:9]} | {b.committed.strftime("%Y-%m-%d")} | {len(b.unlanded)} | {base(b)} |'
                  for b in newest(rows)]
        lines.append('')
    kept = [b for b in branches if b.status == 'held']
    names = {b.name for b in branches}
    stale = [h for name, h in sorted(held.items()) if name not in {b.name for b in kept}]
    if kept or stale:
        lines += [f'### Held (`{HELD}`)', '', '| Branch | Committed | Commits not landed | Issue | Reason |',
                  '|---|---|---|---|---|']
        lines += [f'| {link(b)} | {b.committed.strftime("%Y-%m-%d")} | {len(b.unlanded)} | {held[b.name].issue} | '
                  f'{held[b.name].reason} |' for b in newest(kept)]
        lines += [f'| `{h.branch}` ({"gone" if h.branch not in names else "not listed now"}: the line can go) | | | '
                  f'{h.issue} | {h.reason} |' for h in stale]
        lines.append('')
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
    held_file = (root or Path.cwd()) / HELD
    try:
        held = held_list(held_file.read_text() if held_file.exists() else '')
    except HeldError as e:
        print(f'refused: {e}')
        return REFUSED
    try:
        branches = collect(git, run, args.repository, now, min_age, not args.no_fetch, held)
    except Incomplete as e:
        print(f'incomplete: {e}')
        if args.summary:
            Path(args.summary).write_text(f'Branch watch incomplete: {e}\n')
        return INCOMPLETE
    body = report(branches, args.repository, now, min_age, held)
    count = sum(1 for b in branches if b.status == 'listed')
    if args.output:
        Path(args.output).write_text(json.dumps([b.record() for b in branches], indent=1) + '\n')
    if args.summary:
        Path(args.summary).write_text(body)
    print(f'{count} branches listed of {len(branches)}, {sum(1 for b in branches if b.status == "held")} held')
    if args.apply:
        try:
            print(apply_issue(run, args.repository, body, count))
        except Incomplete as e:
            print(f'incomplete: {e}')
            return INCOMPLETE
    return 0


if __name__ == '__main__':
    sys.exit(main())
