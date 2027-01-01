# SPDX-License-Identifier: Apache-2.0
"""The proposal verifier checks a receipt against the reviewed authority file and refuses stray proposal state."""
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import release_fragments as fragments
import release_notes as notes
import release_proposal as verifier
import request_release

AUTHORITY = {"schemaVersion": 1, "kind": "bootstrap", "source": "1" * 40, "version": "0.1.0",
             "reason": "Unpublished test fixture"}
BRANCH = "release-please--branches--main"


def receipt_for(source, authority):
    return {"schemaVersion": 1, "state": "proposed", "repository": "KD5UJC-XYZ/scarab", "tool": "release-please-17.11.2",
            "source": source, "authority": authority, "version": "0.1.1", "channel": "prod"}

AREAS = {'_comment': '', 'rules': [{'words': '.', 'area': 'node'}], 'topics': {}, 'sections': [], 'legacy': []}
NOTES = 'Highlights.\n\n{}\n'

class Fixture:
    def __init__(self, scratch):
        self.repo = Path(scratch)
        self.git('init', '-q')
        self.git('config', 'user.name', 'Fixture')
        self.git('config', 'user.email', 'fixture@example.invalid')

    def git(self, *args):
        return subprocess.check_output(['git', '-C', str(self.repo), *args], stderr=subprocess.DEVNULL).decode().strip()

    def commit(self, files, message='fixture'):
        for name, content in files.items():
            target = self.repo / name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(content if isinstance(content, str) else json.dumps(content, indent=2, sort_keys=True) + '\n')
        self.git('add', '.')
        self.git('commit', '-qm', message)
        return self.git('rev-parse', 'HEAD')


class VerifierTests(unittest.TestCase):
    def setUp(self):
        self.scratch = tempfile.TemporaryDirectory()
        self.addCleanup(self.scratch.cleanup)
        self.fixture = Fixture(self.scratch.name)
        self.source = self.fixture.commit({'release-please-authority.json': AUTHORITY, 'README.md': 'base\n'})

    def proposal_cut(self, authority):
        receipt = receipt_for(self.source, authority)
        return self.fixture.commit({'.release/proposal.json': receipt, '.release/proposals/0.1.1.json': receipt})

    def test_matching_authority_passes_the_authority_check(self):
        verifier.require_authority(self.fixture.repo, self.source, receipt_for(self.source, dict(AUTHORITY)))

    def test_mismatched_authority_is_refused_even_when_the_receipt_is_self_consistent(self):
        for forged in (dict(AUTHORITY, version='0.9.0'), dict(AUTHORITY, source='2' * 40), dict(AUTHORITY, kind='published-stable'),
                       {k: v for k, v in AUTHORITY.items() if k != 'reason'}, dict(AUTHORITY, extra=True)):
            with self.assertRaisesRegex(ValueError, 'differs from the reviewed authority file'):
                verifier.require_authority(self.fixture.repo, self.source, receipt_for(self.source, forged))

    def test_missing_or_absent_receipt_authority_is_refused(self):
        with self.assertRaisesRegex(ValueError, 'no baseline authority'):
            verifier.require_authority(self.fixture.repo, self.source, receipt_for(self.source, None))
        with tempfile.TemporaryDirectory() as other:
            bare = Fixture(other)
            source = bare.commit({'README.md': 'no authority file\n'})
            with self.assertRaisesRegex(ValueError, 'authority file is missing'):
                verifier.require_authority(bare.repo, source, receipt_for(source, dict(AUTHORITY)))

    def test_load_proposal_refuses_a_forged_authority_before_anything_else_is_trusted(self):
        cut = self.proposal_cut(dict(AUTHORITY, version='0.9.0'))
        with self.assertRaisesRegex(ValueError, 'differs from the reviewed authority file'):
            verifier.load_proposal(self.fixture.repo, cut)

    def test_load_proposal_refuses_an_authority_file_edited_after_the_source(self):
        receipt = receipt_for(self.source, dict(AUTHORITY))
        cut = self.fixture.commit({'release-please-authority.json': dict(AUTHORITY, version='0.9.0'),
                                   '.release/proposal.json': receipt, '.release/proposals/0.1.1.json': receipt})
        with self.assertRaisesRegex(ValueError, 'authority file changed'):
            verifier.load_proposal(self.fixture.repo, cut)

    def test_proposal_branch_is_fully_verified_not_skipped(self):
        cut = self.proposal_cut(dict(AUTHORITY, version='0.9.0'))
        with self.assertRaisesRegex(ValueError, 'differs from the reviewed authority file'):
            verifier.check_branch(self.fixture.repo, BRANCH, self.source, cut, True)

    def test_proposal_branch_without_a_receipt_is_refused(self):
        cut = self.fixture.commit({'README.md': 'changed\n'})
        with self.assertRaises(ValueError):
            verifier.check_branch(self.fixture.repo, BRANCH, self.source, cut, True)

    def test_proposal_branch_name_from_a_fork_is_refused(self):
        cut = self.fixture.commit({'README.md': 'changed\n'})
        with self.assertRaisesRegex(ValueError, 'must be in this repository'):
            verifier.check_branch(self.fixture.repo, BRANCH, self.source, cut, False)

    def test_other_branch_carrying_proposal_state_is_refused(self):
        for files in ({'.release/proposal.json': {'x': 1}}, {'.release/proposals/0.1.1.json': {'x': 1}}):
            self.fixture.git('checkout', '-q', '-B', 'work', self.source)
            cut = self.fixture.commit(files)
            with self.assertRaises(ValueError):
                verifier.check_branch(self.fixture.repo, 'feat/anything', self.source, cut, True)

    def test_other_branch_without_proposal_changes_passes_unverified(self):
        self.fixture.git('checkout', '-q', '-B', 'work', self.source)
        cut = self.fixture.commit({'README.md': 'changed\n'})
        self.assertFalse(verifier.check_branch(self.fixture.repo, 'feat/anything', self.source, cut, True))

    def test_command_line_applies_the_branch_rule(self):
        self.fixture.git('checkout', '-q', '-B', 'work', self.source)
        cut = self.fixture.commit({'.release/proposal.json': {'x': 1}})
        script = Path(verifier.__file__)
        base = [sys.executable, str(script), '--repo', str(self.fixture.repo), '--cut', cut]
        self.assertNotEqual(subprocess.run(base + ['--branch', 'feat/anything', '--base', self.source, '--same-repo'],
                                           capture_output=True).returncode, 0)
        self.assertNotEqual(subprocess.run(base + ['--branch', 'feat/anything'], capture_output=True).returncode, 0)


class PromotionTests(unittest.TestCase):
    """Real generated alpha/beta proposals merged into dev, then carried by other heads; nothing stubs the verifier."""
    CONFIG = '{"release-type": "simple"}\n'

    def setUp(self):
        scratch = tempfile.TemporaryDirectory()
        self.addCleanup(scratch.cleanup)
        self.fixture = fx = Fixture(scratch.name)
        self.repo = fx.repo
        self.base0 = fx.commit({'CHANGELOG.md': '# Changelog\n\n## [Unreleased]\n\nFragments supply new entries.\n\n## [0.1.0] - 2026-10-11\n\n### Added\n\n- Earlier.\n',
                                'changes/README.md': 'Keep.\n', 'release/changelog-areas.json': AREAS, 'release-please-config.json': self.CONFIG,
                                '.release-please-manifest.json': {'.': '0.1.0'}})
        self.authority = dict(AUTHORITY, source=self.base0)
        self.main = fx.commit({'release-please-authority.json': self.authority, 'changes/7-a.md': '### Added (node, #7)\n\n- Entry.\n',
                                **{notes.path(f'0.2.0-alpha.{number}'): NOTES.format(notes.closing(f'0.2.0-alpha.{number}')) for number in range(3)},
                                notes.path('0.2.0-beta.0'): NOTES.format(notes.closing('0.2.0-beta.0'))})
        fx.git('checkout', '-q', '-B', 'dev', self.main)
        self.alpha, self.alpha_receipt = self.propose('0.2.0-alpha.0', 'alpha', self.main)

    def propose(self, version, channel, source, extra=None, selected=None):
        """Commit a generated proposal for `source` on the current branch."""
        fx = self.fixture
        notes_path = notes.path(version)
        plan, pages, _ = fragments.build(self.repo, source, self.base0, version, '2026-10-21', selected)
        manifest = fragments.json_bytes({'.': version})
        history = fx.git('rev-list', '--first-parent', f'{self.base0}..{source}').split()
        receipt = {'schemaVersion': 1, 'state': 'proposed', 'repository': 'KD5UJC-XYZ/scarab', 'tool': 'release-please-17.11.2',
                   'target': 'main', 'source': source, 'authority': self.authority, 'version': version, 'channel': channel,
                   'date': '2026-10-21', 'maintenance': False, 'nextVersion': None, 'overrideReason': None,
                   'configSha256': fragments.digest(self.CONFIG.encode()),
                   'commits': [{'sha': sha, 'messageSha256': fragments.digest(fx.git('show', '-s', '--format=%B', sha).rstrip().encode())}
                               for sha in history],
                   'fragmentPlan': plan, 'fragmentPlanSha256': fragments.digest(fragments.json_bytes(plan)),
                   'notesPath': notes_path, 'notesSha256': fragments.digest(fragments.blob(self.repo, source, notes_path)),
                   'generatedFiles': {**{path: fragments.identity(page) for path, page in pages.items()}, '.release-please-manifest.json': fragments.identity(manifest)},
                   'pullRequestTitle': f'chore: release {version}', 'pullRequestBodySha256': '0' * 64}
        cut = fx.commit({**{path: page.decode() for path, page in pages.items()}, '.release-please-manifest.json': manifest.decode(),
                         '.release/proposal.json': receipt, f'.release/proposals/{version}.json': receipt, **(extra or {})}, 'proposal ' + version)
        return cut, receipt

    def check(self, branch, cut, base=None, same_repo=True):
        return verifier.check_branch(self.repo, branch, base or self.main, cut, same_repo)

    def edit_on(self, parent, receipt, **changes):
        self.fixture.git('checkout', '-q', '-B', 'edit', parent)
        edited = dict(receipt, **changes)
        version = receipt['version']
        return self.fixture.commit({'.release/proposal.json': edited, f'.release/proposals/{version}.json': edited}, 'edit')

    def test_a_proposal_that_leaves_a_fragment_out_is_refused(self):
        source = self.fixture.commit({'changes/8-b.md': '### Fixed (node, #8)\n\n- Left out.\n'})
        cut, _ = self.propose('0.2.0-alpha.1', 'alpha', source, selected=['changes/7-a.md'])
        with self.assertRaisesRegex(ValueError, 'fragment plan differs'):
            verifier.load_proposal(self.repo, cut)

    def test_the_fixture_is_a_valid_proposal(self):
        self.assertEqual(verifier.load_proposal(self.repo, self.alpha)['receipt']['version'], '0.2.0-alpha.0')

    def test_valid_dev_to_main_promotion_after_later_dev_work_passes(self):
        later = self.fixture.commit({'docs/later.md': 'unrelated dev work after the proposal merged\n'})
        self.assertTrue(self.check('dev', later))

    def test_normal_merge_commit_with_later_dev_work_can_be_propagated_to_a_release_branch(self):
        later = self.fixture.commit({'docs/later.md': 'unrelated dev work after the proposal merged\n'})
        self.fixture.git('checkout', '-q', '-B', 'main', self.main)
        self.fixture.git('merge', '-q', '--no-ff', '-m', 'promote dev', later)
        merged = self.fixture.git('rev-parse', 'HEAD')
        self.assertTrue(self.check('main', merged))
        with self.assertRaisesRegex(ValueError, 'selected cut contains changes outside'):
            verifier.load_proposal(self.repo, merged)

    def test_a_proposal_goes_from_the_queue_of_dev_through_main_into_a_release_cut(self):
        fx = self.fixture

        def merge(branch, start, head):
            fx.git('checkout', '-q', '-B', branch, start)
            fx.git('merge', '-q', '--no-ff', '-m', 'merge', head)
            return fx.git('rev-parse', 'HEAD')
        self.assertTrue(self.check('gh-readonly-queue/dev/pr-7-' + self.main, self.alpha))
        # behind another change the queue refuses it, or no later promotion could pass
        fx.git('checkout', '-q', '-B', 'behind', self.main)
        fx.commit({'docs/first.md': 'landed first\n'})
        fx.git('cherry-pick', self.alpha)
        with self.assertRaisesRegex(ValueError, 'changes outside the reviewed proposal'):
            self.check('gh-readonly-queue/dev/pr-7-' + self.main, fx.git('rev-parse', 'HEAD'))
        main = merge('main', self.main, self.alpha)
        self.assertTrue(self.check('gh-readonly-queue/main/pr-8-' + self.main, main))
        # the release branch already holds a merge of its own, which main never gets
        earlier = merge('release/alpha', self.base0, self.main)
        cut = merge('release/alpha', earlier, main)
        self.assertEqual(verifier.load_proposal(self.repo, cut)['receipt']['version'], '0.2.0-alpha.0')

    def test_a_commit_merged_after_the_clone_is_fetched_with_its_branches(self):
        fx = self.fixture
        with tempfile.TemporaryDirectory() as scratch:
            clone = Path(scratch) / 'clone'
            subprocess.run(['git', 'clone', '-q', str(self.repo), str(clone)], check=True)
            merged = fx.commit({'docs/later.md': 'later\n'})
            verifier.fetch_branches(clone)
            self.assertEqual(fragments.git(clone, 'rev-parse', 'refs/remotes/origin/dev').decode().strip(), merged)

    def test_a_proposal_behind_a_change_and_its_revert_is_refused(self):
        fx = self.fixture
        fx.git('checkout', '-q', '-B', 'behind', self.main)
        change = fx.commit({'docs/first.md': 'landed first\n'})
        fx.git('revert', '--no-edit', change)
        fx.git('cherry-pick', self.alpha)
        with self.assertRaisesRegex(ValueError, 'does not follow its source'):
            self.check('gh-readonly-queue/dev/pr-7-' + self.main, fx.git('rev-parse', 'HEAD'))
        with self.assertRaisesRegex(ValueError, 'does not follow its source'):
            self.check('release-please--branches--dev', fx.git('rev-parse', 'HEAD'))

    def test_what_a_release_branch_releases(self):
        """The request that a push to a release branch makes, with the real verifier."""
        fx, sent = self.fixture, []

        class GitHub:
            tags = {}

            def get(self, path):
                return {"object": {"sha": tip}}

            def optional(self, path):
                return {"object": {"sha": self.tags[path]}} if path in self.tags else None

            def repo_path(self, suffix):
                return suffix

            def request(self, method, path, payload):
                sent.append(payload["inputs"])

        def merge(start, head):
            fx.git('checkout', '-q', '-B', 'release/alpha', start)
            fx.git('merge', '-q', '--no-ff', '-m', 'merge', head)
            return fx.git('rev-parse', 'HEAD')

        def ask():
            return request_release.request(GitHub(), {"enabled": True},
                                           lambda cut: verifier.released(self.repo, cut, main, dev), 'release/alpha', tip)

        def promote(commit):
            fx.git('checkout', '-q', '-B', 'main', main)
            fx.git('merge', '-q', '--no-ff', '-m', 'promote', commit)
            return fx.git('rev-parse', 'HEAD')
        # dev moved on past the proposal: only a promotion of the proposal's own commit makes it a release
        later = fx.commit({'docs/later.md': 'later\n'})
        dev, main, tip = later, self.main, merge(self.main, later)
        for promoted in (None, later):
            main = promoted and promote(promoted) or main
            with self.assertRaisesRegex(ValueError, 'nothing is released.*was not promoted'):
                ask()
        main = self.main
        main = promote(self.alpha)
        self.assertIn('v0.2.0-alpha.0', ask())
        main, tip = self.main, merge(self.main, self.alpha)
        first = tip
        for dev in (later, self.base0):  # its source is on dev and on main, or on main alone
            with self.assertRaisesRegex(ValueError, 'nothing is released.*was not promoted'):
                ask()
        dev = later
        main = promote(self.alpha)
        self.assertIn('v0.2.0-alpha.0', ask())
        main = self.main
        main = promote(later)  # main holds the proposal, but its tests ran on a later commit
        with self.assertRaisesRegex(ValueError, 'nothing is released.*was not promoted'):
            ask()
        # nor is the head of the proposal's own branch, which dev squashed
        fx.git('checkout', '-q', '-B', 'squashed', self.main)
        fx.git('cherry-pick', '--no-commit', self.alpha)
        fx.git('commit', '-qm', 'squashed')
        squashed, main = fx.commit({'docs/later.md': 'later\n'}), self.main
        main = promote(squashed)
        self.assertNotEqual(fx.git('merge-base', main, self.alpha), self.alpha)
        with self.assertRaisesRegex(ValueError, 'nothing is released.*was not promoted'):
            ask()
        main = self.main
        main = promote(self.alpha)
        fx.git('checkout', '-q', '-B', 'given-up', first)
        tip = fx.commit({'.release/changelog/0.2.0-alpha.0.json': {'state': 'restored'}})
        with self.assertRaisesRegex(ValueError, 'nothing is released.*given up'):
            ask()
        kept, tip, main = main, first, tip
        with self.assertRaisesRegex(ValueError, 'nothing is released.*given up'):
            ask()
        main, dev = kept, main  # restored on dev, and not promoted yet
        with self.assertRaisesRegex(ValueError, 'nothing is released.*given up'):
            ask()
        dev = later
        # urgent: a fix alone on the release branch releases nothing, a fix with a proposal made from it does
        GitHub.tags = {'/git/ref/tags/v0.2.0-alpha.0': self.alpha}
        self.assertIn('reserved for this proposal already', ask())
        fx.git('checkout', '-q', '-B', 'urgent', first)
        fix = fx.commit({'changes/9-fix.md': '### Fixed (node, #9)\n\n- Urgent.\n'})
        tip = merge(first, fix)
        with self.assertRaisesRegex(ValueError, 'brought no new proposal'):
            ask()
        fx.git('checkout', '-q', '-B', 'urgent', fix)
        proposed, _ = self.propose('0.2.0-alpha.1', 'alpha', fix)
        self.assertTrue(self.check('urgent', proposed, first))
        fx.git('checkout', '-q', '-B', 'meanwhile', first)
        fx.git('commit', '-q', '--allow-empty', '-m', 'the branch moved on')
        tip = merge(fx.git('rev-parse', 'HEAD'), proposed)
        with self.assertRaisesRegex(ValueError, 'nothing is released.*was not promoted'):
            ask()
        tip, dev = merge(first, proposed), fix  # dev holds what it was made from
        with self.assertRaisesRegex(ValueError, 'nothing is released.*was not promoted'):
            ask()
        dev = later
        tip = urgent = merge(first, proposed)
        self.assertIn('v0.2.0-alpha.1', ask())
        # the next one from dev, joined with the branch as docs/release-publication.md says: dev lacks the urgent receipt

        def join(version, files):
            fx.git('checkout', '-q', '-B', 'dev', later)
            proposal, _ = self.propose(version, 'alpha', fx.commit(files))
            fx.git('checkout', '-q', '-B', 'joined', proposal)
            fx.git('merge', '-q', '-s', 'ours', '--no-commit', urgent)
            fx.git('checkout', urgent, '--', '.release/proposals')
            fx.git('commit', '-qm', 'join')
            return proposal, fx.git('rev-parse', 'HEAD')
        more = {'changes/8-b.md': '### Fixed (node, #8)\n\n- More.\n'}
        main = self.main
        for files in ({**more, 'changes/9-fix.md': '### Fixed (node, #9)\n\n- Before.\n'}, more):
            without, joined = join('0.2.0-alpha.2', files)
            with self.assertRaisesRegex(ValueError, 'made without what .* changes/9-fix.md'):
                self.check('joined', joined, urgent)
        main, tip = promote(without), merge(urgent, joined)
        with self.assertRaisesRegex(ValueError, 'nothing is released.*changes/9-fix.md'):
            ask()
        main = self.main
        proposal, joined = join('0.2.0-alpha.2', {**more, 'changes/9-fix.md': '### Fixed (node, #9)\n\n- Urgent.\n'})
        self.assertEqual(self.check('joined', joined, urgent), [proposal])
        # an urgent release that took a higher version is followed by none below it, unless it was given up
        taken = {'version': '0.3.0', 'source': fix, 'fragmentPlan': {'inputs': []}}
        receipt = json.loads(fx.git('show', f'{proposal}:.release/proposal.json'))
        with self.assertRaisesRegex(ValueError, '0.2.0-alpha.2 is below the 0.3.0 that the branch holds'):
            verifier.require_successor(self.repo, receipt, taken)
        verifier.require_successor(self.repo, {**receipt, 'version': '0.10.0-alpha.0'}, taken)
        fx.git('checkout', '-q', '-B', 'restored', receipt['source'])
        restored = fx.commit({'.release/changelog/0.3.0.json': {'state': 'restored'}})
        verifier.require_successor(self.repo, {**receipt, 'source': restored}, taken)
        main = promote(proposal)
        tip = merge(urgent, joined)
        self.assertIn('v0.2.0-alpha.2', ask())
        # a merge that brings the branch nothing new asks for nothing, though the proposal came inside a snapshot
        fx.git('checkout', '-q', '-B', 'plain', tip)
        tip = merge(tip, fx.commit({'docs/plain.md': 'x\n'}))
        with self.assertRaisesRegex(ValueError, 'brought no new proposal'):
            ask()
        self.assertEqual([(row['tag'], row['source']) for row in sent], [
            ('v0.2.0-alpha.0', self.alpha), ('v0.2.0-alpha.0', self.alpha), ('v0.2.0-alpha.1', proposed), ('v0.2.0-alpha.2', proposal)])

    def test_two_proposals_travel_in_one_promotion(self):
        source = self.fixture.commit({'changes/8-b.md': '### Fixed (node, #8)\n\n- More.\n'})
        beta, _ = self.propose('0.2.0-beta.0', 'beta', source)
        self.assertTrue(self.check('dev', beta))
        stale = self.fixture.commit({'.release/proposal.json': self.alpha_receipt})
        with self.assertRaises(ValueError):
            self.check('dev', stale)

    def test_edited_receipt_with_unchecked_fields_is_refused(self):
        for changes in ({'target': 'unapproved-target', 'commits': []}, {'commits': []}, {'target': 'elsewhere'},
                        {'maintenance': 'yes'}, {'nextVersion': '9.9.9'}, {'extra': 1}, {'pullRequestBodySha256': 'x'}):
            cut = self.edit_on(self.alpha, self.alpha_receipt, **changes)
            with self.subTest(changes=changes), self.assertRaises(ValueError):
                self.check('dev', cut)

    def test_edited_receipt_committed_directly_with_a_valid_looking_cut_is_refused(self):
        self.fixture.git('checkout', '-q', '-B', 'forged', self.main)
        edited = dict(self.alpha_receipt, target='unapproved-target', commits=[])
        files = {'.release/proposal.json': edited, '.release/proposals/0.2.0-alpha.0.json': edited}
        for path in ('docs/changelog/0.2.0-alpha.0/node.md', notes.path('0.2.0-alpha.0'), '.release-please-manifest.json'):
            files[path] = self.fixture.git('show', f'{self.alpha}:{path}') + '\n'
        cut = self.fixture.commit(files)
        with self.assertRaises(ValueError):
            self.check('dev', cut)

    def test_edit_of_an_already_merged_versioned_receipt_is_refused(self):
        cut = self.edit_on(self.alpha, self.alpha_receipt, date='2026-10-22')
        with self.assertRaisesRegex(ValueError, 'already-merged versioned receipt'):
            self.check('dev', cut, base=self.alpha)

    def test_receipt_that_was_never_a_verified_proposal_is_refused(self):
        self.fixture.git('checkout', '-q', '-B', 'dev', self.main)
        cut = self.fixture.commit({'.release/proposal.json': self.alpha_receipt, '.release/proposals/0.2.0-alpha.0.json': self.alpha_receipt})
        with self.assertRaisesRegex(ValueError, 'matches no verified merged proposal'):
            self.check('dev', cut)

    def test_proposal_json_must_equal_its_versioned_receipt_and_deleted_receipts_are_refused(self):
        cut = self.fixture.commit({'.release/proposal.json': {'x': 1}})
        with self.assertRaises(ValueError):
            self.check('dev', cut)
        self.fixture.git('checkout', '-q', '-B', 'dev', self.alpha)
        self.fixture.git('rm', '-q', '.release/proposals/0.2.0-alpha.0.json')
        self.fixture.git('commit', '-qm', 'drop')
        with self.assertRaises(ValueError):
            self.check('dev', self.fixture.git('rev-parse', 'HEAD'))

    def test_any_same_repository_head_may_carry_verified_receipts_but_not_a_fork(self):
        self.assertTrue(self.check('feat/reconcile', self.alpha))
        self.assertTrue(self.check('main', self.alpha))
        with self.assertRaisesRegex(ValueError, 'fork'):
            self.check('dev', self.alpha, same_repo=False)

    def test_junk_receipt_restored_by_a_valid_proposal_commit_is_refused(self):
        junk = '.release/proposals/9.9.9.json'
        self.fixture.git('checkout', '-q', '-B', 'junk', self.main)
        source = self.fixture.commit({junk: {'x': 1}})
        self.fixture.git('rm', '-q', junk)
        self.fixture.git('commit', '-qm', 'drop junk')
        cut, _ = self.propose('0.2.0-alpha.0', 'alpha', source, extra={junk: {'x': 1}})
        with self.assertRaises(ValueError):
            self.check('dev', cut)

    def test_resetting_proposal_json_to_an_older_retained_receipt_is_refused(self):
        source = self.fixture.commit({'changes/8-b.md': '### Fixed (node, #8)\n\n- More.\n'})
        beta, _ = self.propose('0.2.0-beta.0', 'beta', source)
        self.assertTrue(self.check('dev', beta, base=self.alpha))
        cut = self.fixture.commit({'.release/proposal.json': self.alpha_receipt})
        with self.assertRaisesRegex(ValueError, 'not the newest'):
            self.check('dev', cut, base=beta)

    def test_moving_a_receipt_out_of_the_protected_paths_is_seen(self):
        self.fixture.git('checkout', '-q', '-B', 'moved', self.alpha)
        (self.repo / 'docs').mkdir(exist_ok=True)
        self.fixture.git('mv', '.release/proposals/0.2.0-alpha.0.json', 'docs/old-receipt.json')
        self.fixture.git('commit', '-qm', 'move')
        with self.assertRaises(ValueError):
            self.check('dev', self.fixture.git('rev-parse', 'HEAD'), base=self.alpha)

    def test_command_line_checks_carried_receipts(self):
        base = [sys.executable, str(Path(verifier.__file__)), '--repo', str(self.repo), '--cut', self.alpha,
                '--branch', 'dev', '--base', self.main]
        self.assertEqual(subprocess.run(base + ['--same-repo'], capture_output=True).returncode, 0)
        self.assertNotEqual(subprocess.run(base, capture_output=True).returncode, 0)


if __name__ == '__main__':
    unittest.main()
