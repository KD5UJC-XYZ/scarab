# SPDX-License-Identifier: Apache-2.0
"""branch_watch: the branches with commits in no base branch that no pull request carries, on a fixture repository."""
from pathlib import Path
import io
import json
import os
import subprocess
import sys
import tempfile
import unittest
from contextlib import redirect_stdout

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import branch_watch as watch

REPO = 'o/r'
NOW = '2026-12-05T12:00:00+00:00'
OLD = '2026-12-01T00:00:00+00:00'
NEW = '2026-12-05T11:00:00+00:00'
LATER = '2026-12-02T00:00:00+00:00'
NEWER = '2026-12-03T00:00:00+00:00'


class Fixture:
    """A bare `origin`, a work clone that writes its history, and pull requests as GitHub lists them."""

    def __init__(self, root: Path):
        self.root = root
        self.origin = root / 'origin.git'
        self.work = root / 'work'
        self.prs: list[dict] = []
        subprocess.run(['git', 'init', '-q', '--bare', '-b', 'main', str(self.origin)], check=True)
        subprocess.run(['git', 'init', '-q', '-b', 'main', str(self.work)], check=True)
        self.git('remote', 'add', 'origin', str(self.origin))

    def git(self, *args: str, date: str = OLD) -> str:
        env = {**os.environ, 'GIT_AUTHOR_DATE': date, 'GIT_COMMITTER_DATE': date, 'GIT_AUTHOR_NAME': 't',
               'GIT_AUTHOR_EMAIL': 't@example.invalid', 'GIT_COMMITTER_NAME': 't',
               'GIT_COMMITTER_EMAIL': 't@example.invalid'}
        return subprocess.run(['git', '-C', str(self.work), *args], capture_output=True, text=True, check=True,
                              env=env).stdout.strip()

    def commit(self, path: str, text: str, date: str = OLD) -> str:
        (self.work / path).parent.mkdir(parents=True, exist_ok=True)
        (self.work / path).write_text(text)
        self.git('add', path)
        self.git('commit', '-q', '-m', path, date=date)
        return self.git('rev-parse', 'HEAD')

    def branch(self, name: str, start: str) -> None:
        self.git('switch', '-q', '-C', name, start)

    def pick(self, onto: str, sha: str, date: str = OLD) -> None:
        self.git('switch', '-q', onto)
        self.git('cherry-pick', sha, date=date)

    def push(self) -> None:
        self.git('push', '-q', '--all', 'origin')

    def pr(self, number: int, head: str, base: str, state: str = 'open', merged: bool = False, body: str = '',
           at: str | None = None) -> None:
        sha = at or self.git('rev-parse', head)
        self.git('push', '-q', '-f', 'origin', f'{sha}:refs/pull/{number}/head')
        self.prs.append({'number': number, 'state': state, 'merged_at': '2026-12-02T00:00:00Z' if merged else None,
                         'head': {'ref': head, 'sha': sha, 'repo': {'full_name': REPO}},
                         'base': {'ref': base}, 'body': body})

    def clone(self, *extra: str) -> Path:
        target = self.root / f'watch{len(list(self.root.glob("watch*")))}'
        subprocess.run(['git', 'clone', '-q', *extra, str(self.origin) if not extra else f'file://{self.origin}',
                        str(target)], check=True)
        return target


class Gh:
    """`gh api` answered from the fixture's pull requests and issues, recording every other call."""

    def __init__(self, fixture: Fixture, issues: list[dict] | None = None, fail_page: int | None = None,
                 reverse: bool = False):
        self.fixture, self.issues, self.fail_page, self.reverse = fixture, issues or [], fail_page, reverse
        self.calls: list[list[str]] = []

    def __call__(self, arguments, text=None):
        self.calls.append(arguments)
        if arguments[0] != 'api':
            return 'https://github.com/o/r/issues/99\n' if arguments[1] == 'create' else ''
        path = arguments[1]
        page = int(path.rsplit('page=', 1)[1])
        if page == self.fail_page:
            raise watch.Incomplete('HTTP 502')
        items = list(self.fixture.prs) if '/pulls?' in path else list(self.issues)
        if self.reverse:
            items.reverse()
        return json.dumps(items[(page - 1) * watch.PER_PAGE:page * watch.PER_PAGE])


class BranchWatchTest(unittest.TestCase):
    def setUp(self):
        scratch = tempfile.TemporaryDirectory()
        self.addCleanup(scratch.cleanup)
        f = self.fixture = Fixture(Path(scratch.name))
        base = f.commit('a', 'a')
        f.commit('b', 'b')
        f.branch('feat/ancestor', base)
        # cherry-picked onto main: landed by patch id
        f.branch('feat/picked', base)
        self.picked = f.commit('p', 'p')
        f.pick('main', self.picked)
        # cherry-picked into an integration branch that a merged pull request targets
        f.branch('land/x', 'main')
        f.commit('l', 'l')
        f.branch('feat/via-land', base)
        self.via = f.commit('v', 'v')
        f.pick('land/x', self.via, date=LATER)
        # made from the integration branch, after it moved past main
        f.branch('feat/on-land', 'land/x')
        f.commit('w', 'w', date=NEWER)
        f.branch('feat/unlanded', base)
        self.unlanded = f.commit('u', 'u')
        f.branch('feat/young', base)
        f.commit('y', 'y', date=NEW)
        # a stack: the base's tip is inside an open pull request's head
        f.branch('feat/stack-base', base)
        f.commit('s0', 's0')
        f.branch('feat/open', 'feat/stack-base')
        f.commit('o', 'o')
        # squash-merged: the merged pull request's head is the tip, main holds one commit of both
        f.branch('feat/squashed', base)
        f.commit('q1', 'q1')
        f.commit('q2', 'q2')
        f.git('switch', '-q', 'main')
        (f.work / 'q1').write_text('q1')
        (f.work / 'q2').write_text('q2')
        f.git('add', 'q1', 'q2')
        f.git('commit', '-q', '-m', 'squash')
        # rebased into an open pull request's branch: carried by patch id
        f.branch('feat/rebased', base)
        rebased = f.commit('r', 'r')
        f.branch('feat/rebased-copy', 'main')
        f.git('cherry-pick', rebased)
        # rebased with a conflict, so its patch changed: carried by a Carries line at its tip
        f.branch('feat/marked', base)
        self.marked = f.commit('m', 'm')
        f.branch('feat/marked-copy', 'main')
        f.commit('m', 'm, resolved')
        # named by a merged pull request at a tip it has since moved past
        f.branch('feat/moved', base)
        self.moved_first = f.commit('n1', 'n1')
        f.commit('n2', 'n2')
        f.push()
        f.pr(1, 'feat/via-land', 'land/x', state='closed', merged=True)
        f.pr(3, 'feat/open', 'main')
        f.pr(4, 'feat/squashed', 'main', state='closed', merged=True)
        f.pr(5, 'feat/rebased-copy', 'main')
        f.pr(6, 'feat/marked-copy', 'main', body=f'Rebased.\n\nCarries: `feat/marked` at {self.marked[:9]}\n')
        f.pr(7, 'feat/moved', 'main', state='closed', merged=True, at=self.moved_first,
             body=f'Carries: `feat/moved` at {self.moved_first[:9]}')

    def run_watch(self, root, gh, *args):
        out = io.StringIO()
        with redirect_stdout(out):
            code = watch.main(['--repository', REPO, '--now', NOW, *args], run=gh, root=root)
        return code, out.getvalue()

    def records(self, root, gh, *args):
        output = root.parent / f'{root.name}.json'
        code, out = self.run_watch(root, gh, '--output', str(output), *args)
        self.assertEqual(code, 0, out)
        return {r['branch']: r for r in json.loads(output.read_text())}

    def test_each_branch_is_landed_carried_young_or_listed(self):
        records = self.records(self.fixture.clone(), Gh(self.fixture))
        status = {name: r['status'] for name, r in records.items()}
        self.assertEqual(status, {
            'feat/ancestor': 'landed', 'feat/picked': 'landed', 'feat/via-land': 'landed',
            'feat/unlanded': 'listed', 'feat/young': 'young', 'feat/stack-base': 'carried', 'feat/open': 'carried',
            'feat/squashed': 'merged', 'feat/rebased': 'carried', 'feat/rebased-copy': 'carried',
            'feat/marked': 'carried', 'feat/marked-copy': 'carried', 'feat/moved': 'listed', 'land/x': 'listed',
            'feat/on-land': 'listed'})
        self.assertEqual(records['feat/on-land']['base'], 'land/x')
        self.assertEqual(records['feat/unlanded']['base'], 'main')
        self.assertNotIn('main', records)
        self.assertTrue(records['land/x']['integration'])
        self.assertEqual(records['feat/marked']['pullRequests'], [6])
        self.assertEqual(records['feat/squashed']['pullRequests'], [4])
        self.assertEqual(records['feat/unlanded']['unlanded'], 1)
        self.assertEqual(records['feat/moved']['unlanded'], 2)

    def test_a_land_branch_no_pull_request_targets_is_an_ordinary_branch(self):
        self.fixture.prs = [p for p in self.fixture.prs if p['number'] != 1]
        subprocess.run(['git', '-C', str(self.fixture.origin), 'update-ref', '-d', 'refs/pull/1/head'], check=True)
        records = self.records(self.fixture.clone(), Gh(self.fixture))
        self.assertFalse(records['land/x']['integration'])
        self.assertEqual(records['feat/via-land']['status'], 'listed')

    def test_the_order_of_the_listing_does_not_matter(self):
        root = self.fixture.clone()
        self.assertEqual(self.records(root, Gh(self.fixture)), self.records(root, Gh(self.fixture, reverse=True)))

    def test_the_report_lists_the_branches_and_says_none_when_there_are_none(self):
        root = self.fixture.clone()
        summary = root.parent / 'summary.md'
        code, out = self.run_watch(root, Gh(self.fixture), '--summary', str(summary))
        self.assertEqual(code, 0)
        self.assertIn('4 branches listed', out)
        body = summary.read_text()
        self.assertTrue(body.startswith(watch.MARKER))
        self.assertIn('`feat/unlanded`', body)
        self.assertIn('### Integration branches', body)
        self.assertNotIn('`feat/young`', body)
        self.assertNotIn('### Held', body)
        # newest first, and a branch made from an integration branch says so
        self.assertLess(body.index('`feat/on-land`'), body.index('`feat/unlanded`'))
        self.assertIn('**`land/x`** (integration) |', body.split('`feat/on-land`')[1].splitlines()[0])
        self.assertEqual(watch.report([], REPO, watch.datetime.fromisoformat(NOW), watch.timedelta(hours=24), {})
                         .count('None.'), 2)

    def hold(self, root, text):
        (root / watch.HELD).parent.mkdir(parents=True, exist_ok=True)
        (root / watch.HELD).write_text(text)

    def test_a_held_branch_is_listed_apart_with_its_issue_and_reason(self):
        root = self.fixture.clone()
        self.hold(root, '# kept\nfeat/unlanded #1573 the record of the first approach\n'
                        'feat/gone https://github.com/o/r/issues/7 removed since\n'
                        'feat/open #3 carried now\n')
        summary = root.parent / 'held.md'
        code, out = self.run_watch(root, Gh(self.fixture), '--summary', str(summary))
        self.assertEqual(code, 0, out)
        self.assertIn('3 branches listed of 15, 1 held', out)
        body = summary.read_text()
        accounted, kept = body.split('### Held')
        self.assertNotIn('`feat/unlanded`', accounted)
        self.assertIn('| #1573 | the record of the first approach |', kept)
        self.assertIn('`feat/gone` (gone: the line can go)', kept)
        self.assertIn('`feat/open` (not listed now: the line can go)', kept)

    def test_a_held_line_without_a_branch_an_issue_and_a_reason_is_refused(self):
        root = self.fixture.clone()
        for text in ('feat/unlanded #1573\n', 'feat/unlanded the reason alone\n', 'feat/unlanded 1573 no hash\n',
                     'feat/unlanded https://example.com/issues/1 elsewhere\n',
                     'feat/a #1 one\nfeat/a #2 twice\n'):
            self.hold(root, text)
            gh = Gh(self.fixture)
            code, out = self.run_watch(root, gh, '--apply')
            self.assertEqual(code, watch.REFUSED, text)
            self.assertIn('refused:', out)
            self.assertEqual(gh.calls, [], 'a refused list reads and writes nothing')

    def test_the_checked_in_held_list_is_well_formed(self):
        text = (Path(__file__).resolve().parents[2] / watch.HELD).read_text()
        for name, entry in watch.held_list(text).items():
            self.assertEqual(entry.branch, name)

    def assert_incomplete(self, root, gh, *args):
        summary = root.parent / 'incomplete.md'
        code, out = self.run_watch(root, gh, '--summary', str(summary), '--apply', *args)
        self.assertEqual(code, watch.INCOMPLETE, out)
        self.assertIn('incomplete:', out)
        self.assertTrue(summary.read_text().startswith('Branch watch incomplete'))
        self.assertEqual([c for c in gh.calls if c[0] == 'issue'], [], 'an incomplete run leaves the issue alone')
        return out

    def test_a_shallow_clone_is_incomplete(self):
        self.assert_incomplete(self.fixture.clone('--depth', '1'), Gh(self.fixture))

    def test_a_remote_without_branches_is_incomplete(self):
        empty = self.fixture.root / 'empty.git'
        subprocess.run(['git', 'init', '-q', '--bare', str(empty)], check=True)
        root = self.fixture.root / 'watch-empty'
        subprocess.run(['git', 'clone', '-q', str(empty), str(root)], check=True, capture_output=True)
        self.assertIn('no main branch', self.assert_incomplete(root, Gh(self.fixture)))

    def test_an_unreadable_page_of_the_listing_is_incomplete(self):
        old = watch.PER_PAGE
        watch.PER_PAGE = 2
        self.addCleanup(setattr, watch, 'PER_PAGE', old)
        self.assertIn('page 2 unreadable', self.assert_incomplete(self.fixture.clone(), Gh(self.fixture, fail_page=2)))

    def test_a_listing_short_of_the_advertised_pull_requests_is_incomplete(self):
        self.fixture.prs = self.fixture.prs[:-1]
        self.assertIn('advertised but not listed [7]', self.assert_incomplete(self.fixture.clone(), Gh(self.fixture)))

    def test_a_pull_request_the_remote_does_not_advertise_is_incomplete(self):
        self.fixture.prs.append(dict(self.fixture.prs[0], number=8))
        self.assertIn('listed but not advertised [8]',
                      self.assert_incomplete(self.fixture.clone(), Gh(self.fixture)))

    def test_branches_or_pull_heads_not_fetched_are_incomplete(self):
        root = self.fixture.clone()
        self.records(root, Gh(self.fixture))
        self.fixture.branch('feat/later', 'main')
        self.fixture.commit('later', 'later')
        self.fixture.push()
        self.assertIn('fetched branches differ', self.assert_incomplete(root, Gh(self.fixture), '--no-fetch'))
        self.records(root, Gh(self.fixture))
        self.fixture.pr(9, 'feat/later', 'main')
        self.assertIn('git rev-parse failed', self.assert_incomplete(root, Gh(self.fixture), '--no-fetch'))

    def test_apply_creates_updates_reopens_and_closes_the_one_issue(self):
        root = self.fixture.clone()
        gh = Gh(self.fixture)
        code, out = self.run_watch(root, gh, '--apply')
        self.assertEqual(code, 0)
        self.assertIn('created https://github.com/o/r/issues/99', out)
        create = [c for c in gh.calls if c[0] == 'issue']
        self.assertEqual(create[0][:2], ['issue', 'create'])
        self.assertIn('priority:P2', create[0])
        self.assertIn(watch.MILESTONE, create[0])
        issue = {'number': 99, 'title': watch.ISSUE_TITLE, 'body': watch.MARKER + '\nold', 'state': 'closed'}
        other = {'number': 98, 'title': watch.ISSUE_TITLE, 'body': 'no marker', 'state': 'open'}
        gh = Gh(self.fixture, issues=[issue, other])
        code, out = self.run_watch(root, gh, '--apply')
        self.assertEqual(out.splitlines()[-1], 'reopened and updated #99')
        self.assertEqual([c[:3] for c in gh.calls if c[0] == 'issue'],
                         [['issue', 'edit', '99'], ['issue', 'reopen', '99']])
        for p in self.fixture.prs:
            p['state'], p['merged_at'] = 'closed', '2026-12-02T00:00:00Z'
        issue['state'] = 'open'
        self.fixture.prs.append({'number': 10, 'state': 'open', 'merged_at': None, 'body': '',
                                 'head': {'ref': 'land/x', 'sha': '', 'repo': {'full_name': REPO}},
                                 'base': {'ref': 'main'}})
        subprocess.run(['git', '-C', str(self.fixture.origin), 'update-ref', 'refs/pull/10/head', 'land/x'], check=True)
        # with every pull request merged, the stack's base and the branch rebased into a copy hold work no base
        # has: they are deleted with the two listed ones, and the integration branch is carried by #10
        for name in ('feat/unlanded', 'feat/moved', 'feat/stack-base', 'feat/rebased', 'feat/on-land'):
            subprocess.run(['git', '-C', str(self.fixture.origin), 'update-ref', '-d', f'refs/heads/{name}'],
                           check=True)
        gh = Gh(self.fixture, issues=[issue])
        code, out = self.run_watch(root, gh, '--apply')
        self.assertEqual(code, 0, out)
        self.assertEqual(out.splitlines()[-1], 'updated and closed #99')

    def test_a_carries_line_names_a_branch_only_at_its_tip(self):
        pull = watch.Pull(1, 'open', False, 'x', 'abc', 'main',
                          'text\nCarries: `feat/a` at 1234567, `feat/b` at 89abcdef0\n')
        self.assertTrue(pull.carries('feat/a', '1234567' + '0' * 33))
        self.assertTrue(pull.carries('feat/b', '89abcdef0' + '1' * 31))
        self.assertFalse(pull.carries('feat/a', '7654321' + '0' * 33))
        self.assertFalse(pull.carries('feat/c', '1234567' + '0' * 33))
        self.assertFalse(watch.Pull(1, 'open', False, 'x', 'abc', 'main', 'carries `feat/a` at 1234567').carries(
            'feat/a', '1234567' + '0' * 33))


if __name__ == '__main__':
    unittest.main()
