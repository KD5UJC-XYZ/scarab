# SPDX-License-Identifier: Apache-2.0
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import ci_changes
import check_ci_parity

ROOT = Path(__file__).resolve().parents[2]


class ChangesTest(unittest.TestCase):
    def test_narrow_docs_allowlist_and_unknown_paths(self):
        self.assertTrue(ci_changes.docs_only(['AGENTS.md', 'docs/a.md', 'changes/123.md']))
        for path in ('build.sbt', 'scripts/a.py', '.github/workflows/ci.yml', 'docs/data/a.json',
                     'docs/a.scala', 'fixtures/a.md', 'new.md', '../docs/a.md', '/docs/a.md'):
            with self.subTest(path=path):
                self.assertFalse(ci_changes.docs_only(['README.md', path]))
        self.assertFalse(ci_changes.docs_only([]))

    def test_non_pr_runs_and_unreadable_diffs_run_checks(self):
        def missing(*args, **kwargs):
            return subprocess.CompletedProcess(args, 128, b'', b'missing')
        for name in ('schedule', 'workflow_dispatch', 'unknown'):
            self.assertTrue(ci_changes.required(name, {}))
        self.assertTrue(ci_changes.required('push', {'before': '0' * 40}))
        self.assertTrue(ci_changes.required('pull_request', {}, missing))

    def test_conservative_output_parsing(self):
        for output in (b'', b'docs/a.md', b'\xff\0', b'docs/a.md\0code.scala\0'):
            run = lambda *a, **k: subprocess.CompletedProcess(a, 0, output, b'')
            self.assertTrue(ci_changes.required('pull_request', {}, run))

    def test_real_git_renames_deletions_and_multicommit_push(self):
        with tempfile.TemporaryDirectory() as tmp:
            def git(*args):
                return subprocess.check_output(['git', '-C', tmp, *args]).decode().strip()
            def commit():
                git('add', '-A')
                git('-c', 'user.name=Test', '-c', 'user.email=test@example.com', 'commit', '-qm', 'test')
                return git('rev-parse', 'HEAD')
            def run(command, **kwargs):
                return subprocess.run(command, cwd=tmp, **kwargs)
            p = Path(tmp)
            git('init', '-q')
            (p/'source.scala').write_text('source')
            (p/'README.md').write_text('docs')
            first = commit()
            (p/'source.scala').write_text('changed source')
            commit()
            (p/'README.md').write_text('changed docs')
            commit()
            self.assertFalse(ci_changes.required('pull_request', {}, run))
            self.assertTrue(ci_changes.required('push', {'before': first}, run))
            (p/'source.scala').rename(p/'AGENTS.md')
            commit()
            self.assertTrue(ci_changes.required('pull_request', {}, run))
            (p/'AGENTS.md').unlink()
            commit()
            self.assertFalse(ci_changes.required('pull_request', {}, run))
            (p/'unknown').write_text('x')
            commit()
            (p/'unknown').unlink()
            commit()
            self.assertTrue(ci_changes.required('pull_request', {}, run))

    def test_a_merge_group_compares_with_its_base_sha_and_runs_everything_without_one(self):
        with tempfile.TemporaryDirectory() as tmp:
            def git(*args):
                return subprocess.check_output(['git', '-C', tmp, *args]).decode().strip()
            def commit():
                git('add', '-A')
                git('-c', 'user.name=Test', '-c', 'user.email=test@example.com', 'commit', '-qm', 'test')
                return git('rev-parse', 'HEAD')
            def run(command, **kwargs):
                return subprocess.run(command, cwd=tmp, **kwargs)
            p = Path(tmp)
            git('init', '-q')
            (p/'source.scala').write_text('source')
            target = commit()
            # the pull request ahead in the queue changes code; this one only documentation
            (p/'source.scala').write_text('changed source')
            ahead = commit()
            (p/'README.md').write_text('docs')
            commit()
            self.assertFalse(ci_changes.required('merge_group', {'merge_group': {'base_sha': ahead}}, run))
            # a base_sha below the pull requests ahead makes the diff larger, never smaller
            self.assertTrue(ci_changes.required('merge_group', {'merge_group': {'base_sha': target}}, run))
            for event in ({}, {'merge_group': None}, {'merge_group': {}}, {'merge_group': {'base_sha': 'HEAD^1'}},
                          {'merge_group': {'base_sha': ahead[:12]}}, {'merge_group': {'base_sha': 7}},
                          {'merge_group': {'base_sha': '0' * 40}}, {'merge_group': {'base_sha': 'f' * 40}}):
                with self.subTest(event=event):
                    self.assertTrue(ci_changes.required('merge_group', event, run))

    def test_the_fuzz_gate_compares_a_merge_group_with_its_base_sha(self):
        spec = check_ci_parity.read_yaml((ROOT/'.github/workflows/fuzz-gate.yml').read_text())
        self.assertEqual(spec['on']['merge_group'], {'types': ['checks_requested']})
        detect = spec['jobs']['detect']
        # the whole history, so that the group's base_sha is there
        self.assertEqual(detect['steps'][0]['with']['fetch-depth'], 0)
        step = next(s for s in detect['steps'] if s.get('id') == 'detect')
        self.assertEqual(step['env']['GROUP_BASE'], '${{ github.event.merge_group.base_sha }}')
        script = step['run'].replace('${{ steps.docs.outputs.run }}', 'true')
        self.assertNotIn('${{', script)
        with tempfile.TemporaryDirectory() as tmp:
            def git(*args):
                return subprocess.check_output(['git', '-C', tmp, *args]).decode().strip()
            def commit():
                git('add', '-A')
                git('-c', 'user.name=Test', '-c', 'user.email=test@example.com', 'commit', '-qm', 'test')
                return git('rev-parse', 'HEAD')
            p = Path(tmp)
            git('init', '-q')
            (p/'README.md').write_text('docs')
            target = commit()
            (p/'codec').mkdir()
            (p/'codec'/'A.scala').write_text('decoder')
            ahead = commit()
            (p/'README.md').write_text('changed docs')
            commit()
            def detect(event, base):
                output = p/'output'
                output.write_text('')
                run = subprocess.run(['bash', '-e', '-c', script], cwd=tmp, capture_output=True, text=True,
                                     env={'PATH': os.environ['PATH'], 'EVENT': event, 'GROUP_BASE': base,
                                          'GITHUB_OUTPUT': str(output)})
                return run.returncode, output.read_text()
            self.assertEqual(detect('merge_group', ahead), (0, 'run=false\n'))
            self.assertEqual(detect('merge_group', target), (0, 'run=true\n'))
            self.assertEqual(detect('pull_request', target), (0, 'run=false\n'))
            for base in ('', 'HEAD~2', ahead[:12], 'f' * 40):
                with self.subTest(base=base):
                    self.assertNotEqual(detect('merge_group', base)[0], 0)

    def test_bad_event_falls_back_to_full_checks(self):
        with tempfile.TemporaryDirectory() as tmp:
            event, output = Path(tmp)/'event', Path(tmp)/'output'
            event.write_text('invalid')
            with patch.dict(os.environ, GITHUB_EVENT_PATH=str(event), GITHUB_OUTPUT=str(output)):
                ci_changes.main()
            self.assertEqual(output.read_text(), 'run=true\nnix=true\n')

    def test_nix_paths(self):
        for path in ('flake.nix', 'flake.lock', '.envrc', 'flake/toolchain.nix', 'perSystem/apps.nix',
                     'perSystem/README', 'scripts/nix-network', '.github/workflows/ci.yml', 'shell.nix',
                     'flakes/a.nix', 'tools/nix/a.nix'):
            with self.subTest(path=path):
                self.assertTrue(ci_changes.nix_affected(['README.md', path]))
        for path in ('README.md', 'docs/nix.md', 'flake', 'perSystem', 'docs/flake/a.md', 'a.nix.md',
                     'scripts/ci_changes.py', 'scripts/check_nix_jdk.py', '.github/workflows/fuzz.yml'):
            with self.subTest(path=path):
                self.assertFalse(ci_changes.nix_affected([path]))
        self.assertFalse(ci_changes.nix_affected([]))

    def test_outputs_of_a_known_change(self):
        for paths, expected in [(['docs/nix.md'], 'run=false\nnix=false\n'),
                                (['docs/nix.md', 'perSystem/apps.nix'], 'run=true\nnix=true\n'),
                                (['build.sbt'], 'run=true\nnix=false\n'),
                                (None, 'run=true\nnix=true\n')]:
            with self.subTest(paths=paths), tempfile.TemporaryDirectory() as tmp:
                event, output = Path(tmp)/'event', Path(tmp)/'output'
                event.write_text('{}')
                with patch.dict(os.environ, GITHUB_EVENT_PATH=str(event), GITHUB_OUTPUT=str(output),
                                GITHUB_EVENT_NAME='pull_request'), \
                        patch.object(ci_changes, 'changed', lambda name, event, known=paths: known):
                    ci_changes.main()
                self.assertEqual(output.read_text(), expected)

    def test_changed_reads_the_listing_or_knows_nothing(self):
        def diff(listing):
            return lambda *a, **k: subprocess.CompletedProcess(a, 0, listing, b'')
        self.assertEqual(ci_changes.changed('pull_request', {}, diff(b'flake.nix\0docs/a.md\0')),
                         ['flake.nix', 'docs/a.md'])
        self.assertIsNone(ci_changes.changed('pull_request', {}, diff(b'flake.nix')))
        self.assertIsNone(ci_changes.changed('workflow_dispatch', {}))

    def test_workflows_keep_named_jobs_and_gate_expensive_steps(self):
        for filename, ids in [('ci.yml', ('scala-build', 'scala-shards', 'scala-tests')),
                              ('cuddle-crosscheck.yml', ('crosscheck',))]:
            spec = check_ci_parity.read_yaml((ROOT/'.github/workflows'/filename).read_text())
            jobs = spec['jobs']
            for key in ids:
                job = jobs[key]
                self.assertIn('changes', job['needs'])
                first, *steps = job['steps']
                self.assertNotIn('if', first)
                self.assertIn('test "$CLASSIFY_RESULT" = success', first['run'])
                self.assertTrue(all("needs.changes.outputs.run == 'true'" in s['if'] for s in steps))
        ci = check_ci_parity.read_yaml((ROOT/'.github/workflows/ci.yml').read_text())
        self.assertEqual(ci['jobs']['scala']['name'], 'scalafmt, compile and test')
        self.assertEqual(ci['jobs']['changes']['outputs']['nix'], '${{ steps.classify.outputs.nix }}')
        nix = ci['jobs']['nix']
        self.assertEqual(nix['needs'], ['changes'])
        first, *steps = nix['steps']
        self.assertNotIn('if', first)
        self.assertIn('test "$CLASSIFY_RESULT" = success', first['run'])
        self.assertTrue(steps and all(s['if'] == "needs.changes.outputs.nix == 'true'" for s in steps))
        script = '\n'.join(s.get('run', '') for s in steps)
        for command in ('nix flake check -L --no-update-lock-file',
                        'nix fmt --no-update-lock-file -- --fail-on-change',
                        'for network in preview preprod mainnet; do',
                        'nix run --no-update-lock-file ".#$network" -- --help'):
            self.assertIn(command, script)
        for key in ('scripts', 'workflows', 'secrets'):
            self.assertNotIn('needs', ci['jobs'][key])


if __name__ == '__main__':
    unittest.main()
