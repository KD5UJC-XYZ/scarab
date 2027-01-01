#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""The unit tests of the scripts, in the interpreter they need: `scripts/preflight` and CI's scripts job run this.

    python3 scripts/script_tests.py [UNITTEST-OPTION ...]     for example `-v`, or `-p test_guards.py` for one file

It makes a virtual environment in a temporary directory, installs the pinned changelog tool there
(`scripts/release/requirements.txt`, by hash; the changelog tests render the fragments of `changes/` with it), runs
`unittest discover -s scripts/tests` with the options given, and removes the environment. The tests need no Docker.

The tests make Git repositories of their own, so the variables that name a repository, its index or its configuration
to Git (`git rev-parse --local-env-vars`; a Git hook has them set) are not passed on: they would turn a fixture's
`git -C <fixture>` to the caller's repository. Nor do they see the user's or the system's Git configuration, whose
signing, hooks or merge rules would act on the fixtures. Some tests read this checkout, which another user may own and
that configuration trust, so it alone is named as trusted (`safe.directory`): its scripts are running already.

`SCARAB_PROMOTION_POLICY`, which CI sets for the cutover (docs/promotion-cutover.md), is not passed on either: a test
names the mode it is about, so turning the cutover on turns no test red.

Exit status: 0 when every test passed, 1 when one failed, 3 (INCOMPLETE) when the environment could not be made, as
without a network, and no test ran.

Pure standard library.
"""
from __future__ import annotations

from collections.abc import Mapping
from pathlib import Path
import os
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[1]
REQUIREMENTS = 'scripts/release/requirements.txt'
INCOMPLETE = 3
GIT_ISOLATION = {'GIT_CONFIG_GLOBAL': os.devnull, 'GIT_CONFIG_NOSYSTEM': '1', 'GIT_CONFIG_COUNT': '1',
                 'GIT_CONFIG_KEY_0': 'safe.directory', 'GIT_CONFIG_VALUE_0': str(ROOT)}


def environment(directory: Path) -> list[list[str]]:
    """The commands that make the environment in `directory`."""
    return [[sys.executable, '-I', '-m', 'venv', str(directory)],
            [str(directory / 'bin/pip'), 'install', '--quiet', '--disable-pip-version-check', '--require-hashes',
             '-r', REQUIREMENTS]]


def test_environment(environ: Mapping[str, str]) -> dict[str, str]:
    """`environ` without Git's repository-local variables and the cutover's mode, with `GIT_ISOLATION`, and with no byte
    code written into the checkout."""
    # `rev-parse` answers from its own list, whatever these variables say
    local = subprocess.run(['git', 'rev-parse', '--local-env-vars'], check=True, capture_output=True, text=True).stdout
    return {**{k: v for k, v in environ.items() if k not in [*local.split(), 'SCARAB_PROMOTION_POLICY']}, 'PYTHONDONTWRITEBYTECODE': '1',
            **GIT_ISOLATION}


def incomplete(why: object) -> int:
    print(f'INCOMPLETE: the test environment was not made ({why}), no test ran', file=sys.stderr)
    return INCOMPLETE


def main(argv: list[str], run=subprocess.run) -> int:
    try:
        env = test_environment(os.environ)
        scratch = tempfile.TemporaryDirectory(prefix='scarab-script-tests-', ignore_cleanup_errors=True)
    except (OSError, subprocess.CalledProcessError) as error:
        return incomplete(error)
    with scratch:
        directory = Path(scratch.name) / 'venv'
        for command in environment(directory):
            try:
                status = run(command, cwd=ROOT, env=env, check=False).returncode
            except OSError as error:
                return incomplete(error)
            if status != 0:
                return incomplete(f'{Path(command[0]).name} exited {status}, {REQUIREMENTS}')
        tests = [str(directory / 'bin/python'), '-m', 'unittest', 'discover', '-s', 'scripts/tests', *argv]
        try:
            return 0 if run(tests, cwd=ROOT, env=env, check=False).returncode == 0 else 1
        except OSError as error:
            return incomplete(error)


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
