# SPDX-License-Identifier: Apache-2.0
"""Preflight runs the command steps CI runs on a pull request, or says why not: each `run` step of a workflow that a
pull request starts is run by `scripts/preflight` too, or named in `NOT_RUN` with the reason it is not. A command step
or job that CI gains fails this test until one of the two is decided, and so does an entry that no longer names one.
Not checked: a step that runs an action (`uses`), the steps of a job that `NOT_RUN` names as a whole, and a command's
arguments: what a step of CI and one of preflight have in common is the script, or the pinned image, they name."""
from collections import Counter
from pathlib import Path
import io
import json
import os
import re
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import check_ci_parity as workflows
import guards
import script_tests

ROOT = Path(__file__).resolve().parents[2]
PREFLIGHT = (ROOT / 'scripts/preflight').read_text(encoding='utf-8')
CI, SECURITY = '.github/workflows/ci.yml', '.github/workflows/security.yml'

# (workflow, job, step) -> the command, or the pinned image, that both the step and a preflight step run
SHARED = {
    (CI, 'scripts', 'Python guards (scripts/guards.json)'): 'scripts/guards.py',
    (CI, 'scripts', 'Unit tests (no Docker)'): 'scripts/script_tests.py',
    (CI, 'workflows', 'actionlint (pinned container)'):
        'rhysd/actionlint:1.7.12@sha256:b1934ee5f1c509618f2508e6eb47ee0d3520686341fec936f3b79331f9315667',
    (CI, 'secrets', 'gitleaks over every commit reachable from the checkout'):
        'ghcr.io/gitleaks/gitleaks:v8.24.3@sha256:e1b35e12a8c6fa8901f060459cfb6b2fc4c484d3afbe3b029733a3bbfab07055',
    (CI, 'secrets', 'Check full-history scan isolation with synthetic Git histories'):
        'scripts/check_secret_scan_history.py',
    (CI, 'secrets', 'Check narrow secret-scan exceptions with synthetic controls'): 'scripts/check_secret_scan.py',
}
# steps whose command is a guard of scripts/guards.json, which preflight runs
REGISTERED = {(SECURITY, 'crypto-guard', 'Run the guard'): 'scripts/check_crypto_guard.py'}
# steps whose script `StepsRunHereTest` runs as the workflow states it, so preflight's unit tests run it
RUN_HERE = (
    (CI, 'scripts', 'Byte-compile every script'),
    (CI, 'scripts', 'Every devnet subcommand parses its flags'),
    (CI, 'scripts', 'SPDX header on every script and workflow'),
)
SBT = ("sbt's `check`, which `scripts/preflight --check` runs in the JDK image; `scripts/ci_jdk.py` gives CI's "
       "runner the image's JDK")
SEPARATE = 'not repository-wide: for the changes its paths or its classification select'
# (workflow, job) or (workflow, job, step) -> why preflight does not run it
NOT_RUN = {
    (CI, 'changes'): 'decides which jobs run and checks nothing itself',
    (CI, 'scala-build'): f'{SBT}; its check of the native libraries reads the jars that CI resolved',
    (CI, 'scala-shards'): SBT,
    (CI, 'scala-tests'): SBT,
    (CI, 'scala'): SBT,
    (CI, 'build-identity'): 'sbt builds of its own in the JDK image, about the release version alone',
    (CI, 'nix'): f'{SEPARATE}; needs Nix',
    (CI, 'dependency-review'): "GitHub's own action over the pull request's dependency graph",
    (CI, 'scripts', 'Reference inventories as upstream holds them'):
        "downloads each pinned commit's archive, for a change to an inventory; the `reference-inventory` guard is the "
        'offline part',
    (CI, 'scripts', 'Validate public verification schema with pinned JSON Schema controls'):
        'needs a second pinned environment, for the release receipt schema alone',
    (CI, 'secrets', 'gitleaks against base-branch configuration (pull requests)'):
        "needs the pull request's base commit; the scan with the checkout's own configuration runs",
    (SECURITY, 'semgrep'): 'needs the pinned semgrep installation; the crypto guard runs',
    ('.github/workflows/cuddle-crosscheck.yml', 'changes'): 'decides which jobs run and checks nothing itself',
    ('.github/workflows/cuddle-crosscheck.yml', 'crosscheck'): f'{SEPARATE}; builds the cuddle image',
    ('.github/workflows/cuddle-crosscheck.yml', 'gate'): 'the verdict of the job before it',
    ('.github/workflows/devnet-compose.yml', 'source'): 'names the commit the run tests and checks nothing itself',
    ('.github/workflows/devnet-compose.yml', 'devnets'): f'{SEPARATE}; builds an image and runs devnets',
    ('.github/workflows/fuzz-gate.yml', 'detect'): 'decides which jobs run and checks nothing itself',
    ('.github/workflows/fuzz-gate.yml', 'seeds'): f'{SEPARATE}; a fuzz run',
    ('.github/workflows/fuzz-gate.yml', 'gate'): 'judges the logs of the seed jobs, which preflight does not run',
    ('.github/workflows/release-pr-preparation.yml', 'controls'):
        'needs Node and the pinned release-please; the verifier of proposals is among the unit tests',
    ('.github/workflows/release-pr-preparation.yml', 'preview'): 'runs only when started by hand',
    ('.github/workflows/release-pr-preparation.yml', 'environment-preflight'): 'runs only when started by hand',
    ('.github/workflows/release-pr-preparation.yml', 'prepare-pr'): 'runs only when started by hand',
    ('.github/workflows/pr-policy.yml', 'metadata'): "reads the pull request's description, comments and reviews",
}


def pull_request_steps(files):
    """(workflow, job, step, script) of each job of the workflows that a pull request starts; a job that runs no command
    has one entry with neither step nor script."""
    found = []
    for path, text in files:
        workflow = workflows.read_yaml(text)
        if not {'pull_request', 'pull_request_target'} & set(workflows.triggers(workflow)):
            continue
        for name, job in workflow['jobs'].items():
            commands = [(path, name, step.get('name'), step['run']) for step in job.get('steps', []) if 'run' in step]
            found += commands or [(path, name, None, None)]
    return found


def ambiguous(steps):
    """The command steps whose name another command step of the same job has: an entry could mean either. The steps of
    a job that `NOT_RUN` names as a whole have no entries of their own."""
    names = Counter((path, job, step) for path, job, step, _ in steps if (path, job) not in NOT_RUN)
    return sorted(key for key, times in names.items() if times > 1)


def undecided(steps):
    """What of `steps` neither preflight runs nor `NOT_RUN` explains, and the entries that name none of them."""
    decided = {*SHARED, *REGISTERED, *RUN_HERE, *NOT_RUN}
    missing, used = [], set()
    for path, job, step, _ in steps:
        entry = next((key for key in ((path, job), (path, job, step)) if key in decided), None)
        if entry is None:
            missing.append((path, job, step))
        used.add(entry)
    return missing, sorted(decided - used)


class ParityTest(unittest.TestCase):
    def setUp(self):
        self.steps = pull_request_steps(workflows.workflow_files(ROOT))
        self.scripts = {(path, job, step): script for path, job, step, script in self.steps}

    def test_every_step_of_a_pull_request_is_run_by_preflight_or_explained(self):
        self.assertEqual(undecided(self.steps), ([], []))
        self.assertEqual(ambiguous(self.steps), [])

    def test_a_new_step_or_job_fails_until_it_is_decided(self):
        ci = (ROOT / CI).read_text(encoding='utf-8')
        step = ci.replace('      - name: Unit tests (no Docker)\n',
                          '      - name: A new check\n        run: make check\n      - name: Unit tests (no Docker)\n')
        job = ci + '\n  another:\n    runs-on: ubuntu-24.04\n    steps:\n      - name: Look\n        run: make look\n'
        for text, expected in ((step, (CI, 'scripts', 'A new check')), (job, (CI, 'another', 'Look'))):
            with self.subTest(expected=expected):
                self.assertNotEqual(text, ci)
                self.assertEqual(undecided(pull_request_steps([(CI, text)]))[0], [expected])

    def test_a_second_step_of_one_name_is_refused(self):
        name = 'Python guards (scripts/guards.json)'
        ci = (ROOT / CI).read_text(encoding='utf-8')
        step = f'      - name: {name}\n'
        twice = ci.replace(step, f'{step}        run: make check\n{step}')
        steps = pull_request_steps([(CI, twice)])
        self.assertEqual(undecided(steps)[0], [], 'its name alone does not tell it from the decided one')
        self.assertEqual(ambiguous(steps), [(CI, 'scripts', name)])
        exempt = [(CI, 'scala-build', 'Compile', 'one'), (CI, 'scala-build', 'Compile', 'two')]
        self.assertEqual(ambiguous(exempt), [], 'no entry names a step of a job exempted as a whole')

    def test_preflight_runs_the_command_of_each_shared_step(self):
        for key, command in SHARED.items():
            with self.subTest(step=key):
                self.assertIn(command, self.scripts[key])
                self.assertRegex(PREFLIGHT, rf'(?m)^[^#\n]*{re.escape(command)}')

    def test_the_guard_of_each_registered_step_is_one_preflight_runs(self):
        registered, trouble = guards.load(ROOT)
        self.assertEqual(trouble, [])
        for key, script in REGISTERED.items():
            with self.subTest(step=key):
                self.assertIn(script, self.scripts[key])
                self.assertIn((script,), {guard.argv for guard in registered})


class StepsRunHereTest(unittest.TestCase):
    def test_the_scripts_job_s_offline_steps_pass(self):
        scripts = {(path, job, step): script
                   for path, job, step, script in pull_request_steps(workflows.workflow_files(ROOT))}
        for key in RUN_HERE:
            with self.subTest(step=key[2]):
                done = subprocess.run(['bash', '-eo', 'pipefail', '-c', scripts[key]], cwd=ROOT, text=True,
                                      stdout=subprocess.PIPE, stderr=subprocess.STDOUT, check=False)
                self.assertEqual(done.returncode, 0, done.stdout[-2000:])


class Repositories:
    """A disposable repository `outer`, which stands for the caller's, with a staged file and the variables a Git hook
    sets for it, and a `fixture` with a file to commit."""

    def __init__(self, directory):
        self.clean = script_tests.test_environment(os.environ)
        self.outer, self.fixture = Path(directory) / 'outer', Path(directory) / 'fixture'
        for repository in (self.outer, self.fixture):
            self.git(directory, 'init', '-q', str(repository))
            self.git(repository, 'commit', '--allow-empty', '-qm', 'first')
            (repository / 'file').write_text(repository.name)
        self.git(self.outer, 'add', 'file')
        self.hook = {'GIT_DIR': str(self.outer / '.git'), 'GIT_INDEX_FILE': str(self.outer / '.git/index'),
                     'GIT_WORK_TREE': str(self.outer)}
        self.before = self.state()

    def git(self, where, *args, env=None):
        options = ['user.name=Test', 'user.email=test@example.com', 'commit.gpgSign=false', 'core.hooksPath=/dev/null']
        return subprocess.run(['git', '-C', str(where), *(word for o in options for word in ('-c', o)), *args],
                              env=self.clean if env is None else env, check=True, text=True, capture_output=True).stdout

    def state(self):
        """What a write to `outer` would change: its configuration, index and HEAD."""
        return [*((self.outer / '.git' / name).read_bytes() for name in ('config', 'index')),
                self.git(self.outer, 'rev-parse', 'HEAD')]

    def committed(self):
        """The subjects and the file of `fixture`'s history."""
        return self.git(self.fixture, 'log', '--format=%s').split(), self.git(self.fixture, 'show', 'HEAD:file')


class ScriptTestsTest(unittest.TestCase):
    def test_the_caller_s_git_configuration_does_not_reach_a_fixture_and_the_checkout_is_trusted(self):
        with tempfile.TemporaryDirectory() as home:
            hooks = Path(home, 'hooks')
            hooks.mkdir()
            (hooks / 'pre-commit').write_text('#!/bin/sh\nexit 1\n')
            (hooks / 'pre-commit').chmod(0o755)
            caller = {k: v for k, v in os.environ.items() if not k.startswith('GIT_') and k != 'XDG_CONFIG_HOME'}
            caller |= {'HOME': home, 'GIT_CONFIG_NOSYSTEM': '1'}  # a machine may trust every directory
            tests = script_tests.test_environment(caller)
            identity = ['git', '-c', 'user.name=Test', '-c', 'user.email=test@example.com']
            commit = [*identity, 'commit', '-q', '--allow-empty', '-m', 'first']
            signer = '[gpg]\n\tprogram = /nonexistent\n'
            for setting, commands in (
                    (f'[commit]\n\tgpgSign = true\n{signer}', [commit]),
                    (f'[tag]\n\tgpgSign = true\n{signer}', [commit, [*identity, 'tag', '-m', 'one', 'one']]),
                    (f'[core]\n\thooksPath = {hooks}\n', [commit])):
                Path(home, '.gitconfig').write_text(setting)
                for env, passes in ((caller, False), (tests, True)):
                    with self.subTest(setting=setting, passes=passes), tempfile.TemporaryDirectory() as fixture:
                        subprocess.run(['git', 'init', '-q', fixture], env=env, check=True)
                        done = [subprocess.run(command, cwd=fixture, env=env, capture_output=True, check=False)
                                for command in commands]
                        self.assertEqual([run.returncode == 0 for run in done], [True] * (len(done) - 1) + [passes])
            trusted = subprocess.run(['git', 'config', '--get-all', 'safe.directory'], cwd=home, env=tests,
                                     capture_output=True, text=True, check=True).stdout
            self.assertEqual(trusted.splitlines(), [str(ROOT)])
            # Git's own test switch: every repository counts as another user's
            read = ['git', '-C', str(ROOT), 'rev-parse', 'HEAD']
            for env, passes in ((caller, False), (tests, True)):
                done = subprocess.run(read, env={**env, 'GIT_TEST_ASSUME_DIFFERENT_OWNER': '1'}, capture_output=True,
                                      check=False)
                self.assertEqual(done.returncode == 0, passes, done.stderr)

    def statuses(self, *codes):
        """`script_tests.main` with its commands answering `codes` in turn: its status and the commands it ran."""
        ran = []

        def run(command, **_):
            ran.append(command)
            return subprocess.CompletedProcess(command, codes[len(ran) - 1])

        with mock.patch('sys.stderr'):
            return script_tests.main(['-v'], run), ran

    def test_the_tests_run_in_the_pinned_environment(self):
        status, ran = self.statuses(0, 0, 0)
        self.assertEqual(status, 0)
        self.assertIn('--require-hashes', ran[1])
        self.assertEqual(ran[2][1:], ['-m', 'unittest', 'discover', '-s', 'scripts/tests', '-v'])
        self.assertEqual(Path(ran[2][0]).parent, Path(ran[1][0]).parent, "the environment's own interpreter")
        self.assertFalse(Path(ran[2][0]).is_relative_to(ROOT), 'nothing is written into the checkout')

    def test_a_failing_test_fails_and_an_environment_that_cannot_be_made_is_incomplete(self):
        self.assertEqual(self.statuses(0, 0, 1)[0], 1)
        for codes in ((1,), (0, 1)):
            status, ran = self.statuses(*codes)
            self.assertEqual((status, len(ran)), (3, len(codes)), 'no test ran')

    def test_an_environment_that_cannot_be_started_is_incomplete_with_its_cause(self):
        def unstartable(command, **_):
            raise OSError('no such interpreter')

        def untested(command, **_):
            return unstartable(command) if 'unittest' in command else subprocess.CompletedProcess(command, 0)

        for name, patched, run in (
                ('temporary directory', {'side_effect': OSError('no space left')}, subprocess.run),
                ('launch', {'wraps': tempfile.TemporaryDirectory}, unstartable),
                ('launch of the tests', {'wraps': tempfile.TemporaryDirectory}, untested)):
            with self.subTest(name), mock.patch.object(script_tests.tempfile, 'TemporaryDirectory', **patched), \
                    mock.patch('sys.stderr', new=io.StringIO()) as said:
                self.assertEqual(script_tests.main([], run), 3)
                self.assertRegex(said.getvalue(), 'INCOMPLETE: .*(no space left|no such interpreter)')

    def test_the_repository_that_git_s_variables_name_is_not_touched(self):
        with tempfile.TemporaryDirectory() as tmp:
            repositories = Repositories(tmp)
            calls = []

            def run(command, *, env, **_):
                calls.append(command)
                if 'unittest' in command:  # what a fixture of the tests does
                    repositories.git(repositories.fixture, 'add', 'file', env=env)
                    repositories.git(repositories.fixture, 'commit', '-qm', 'second', env=env)
                return subprocess.CompletedProcess(command, 0)

            with mock.patch.dict(os.environ, repositories.hook):
                self.assertEqual(script_tests.main([], run), 0)
            self.assertEqual(len(calls), 3)
            self.assertEqual(repositories.state(), repositories.before)
            self.assertEqual(repositories.committed(), (['second', 'first'], 'fixture'))


class PreflightStepsTest(unittest.TestCase):
    """`scripts/preflight` with every program it starts replaced: `python3` answers by the script it is given, after it
    has run the shell commands `does` has for it."""

    def preflight(self, answers, does=None, variables=None):
        with tempfile.TemporaryDirectory() as tmp:
            root, binaries = Path(tmp) / 'repo', Path(tmp) / 'bin'
            (root / 'scripts').mkdir(parents=True)
            binaries.mkdir()
            subprocess.run(['git', 'init', '-q', str(root)], check=True)
            (root / 'scripts/preflight').write_text(PREFLIGHT)
            registry = 'crypto-containment\tvariable-time crypto'
            (binaries / 'python3').write_text(
                f'#!{sys.executable}\nimport json, subprocess, sys\n'
                f"if sys.argv[1:] == ['scripts/guards.py', '--list']: print({registry!r})\n"
                f"does = json.loads({json.dumps(json.dumps(does or {}))}).get(' '.join(sys.argv[1:]))\n"
                "if does: subprocess.run(['sh', '-ec', does], check=True)\n"
                f"sys.exit(json.loads({json.dumps(json.dumps(answers))}).get(' '.join(sys.argv[1:]), 0))\n")
            for name, code in (('docker', 0), ('gh', 1)):
                (binaries / name).write_text(f'#!/bin/sh\nexit {code}\n')
            for program in binaries.iterdir():
                program.chmod(0o755)
            return subprocess.run(['bash', str(root / 'scripts/preflight')], text=True, capture_output=True,
                                  timeout=30, check=False, env={'PATH': f'{binaries}:/usr/bin:/bin', 'HOME': tmp,
                                                                'SCARAB_PREFLIGHT_DOCKER': str(binaries / 'docker'),
                                                                **(variables or {})})

    def test_both_steps_run_and_pass(self):
        done = self.preflight({})
        self.assertEqual(done.returncode, 0, done.stdout + done.stderr)
        self.assertIn('== variable-time crypto\n   ok\n', done.stdout)
        self.assertIn('== unit tests of the scripts\n   ok\n', done.stdout)

    def test_a_failing_script_test_or_crypto_guard_fails_preflight(self):
        for command, title in (('scripts/script_tests.py', 'unit tests of the scripts'),
                               ('scripts/guards.py --run crypto-containment', 'variable-time crypto')):
            with self.subTest(title):
                done = self.preflight({command: 1})
                self.assertEqual(done.returncode, 1, done.stdout + done.stderr)
                self.assertIn(f'preflight FAILED: {title}', done.stdout)

    def test_a_step_started_from_a_git_hook_does_not_touch_the_caller_s_repository(self):
        with tempfile.TemporaryDirectory() as tmp:
            repositories = Repositories(tmp)
            git = f'git -C {repositories.fixture}'
            control = '; '.join(f'{git} {command}' for command in (  # what the secret-scan controls do
                'config user.name Control', 'config user.email control@example.com', 'config core.hooksPath /dev/null',
                'config commit.gpgSign false', 'add file', 'commit -qm second'))
            done = self.preflight({}, {'scripts/check_secret_scan.py': control}, repositories.hook)
            self.assertEqual(done.returncode, 0, done.stdout + done.stderr)
            self.assertEqual(repositories.state(), repositories.before)
            self.assertEqual(repositories.committed(), (['second', 'first'], 'fixture'))

    def test_tests_that_could_not_run_leave_preflight_incomplete(self):
        done = self.preflight({'scripts/script_tests.py': 3})
        self.assertEqual(done.returncode, 3, done.stdout + done.stderr)
        self.assertIn('preflight INCOMPLETE: unit tests of the scripts', done.stdout)


if __name__ == '__main__':
    unittest.main()
