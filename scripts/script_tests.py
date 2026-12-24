#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""The unit tests of the scripts, in the interpreter they need: `scripts/preflight` and CI's scripts job run this.

    python3 scripts/script_tests.py [UNITTEST-OPTION ...]     for example `-v`, or `-p test_guards.py` for one file

It makes a virtual environment in a temporary directory, installs the pinned changelog tool there
(`scripts/release/requirements.txt`, by hash; the changelog tests render the fragments of `changes/` with it), runs
`unittest discover -s scripts/tests` with the options given, and removes the environment. The tests need no Docker.

Exit status: 0 when every test passed, 1 when one failed, 3 (INCOMPLETE) when the environment could not be made, as
without a network, and no test ran.

Pure standard library.
"""
from __future__ import annotations

from pathlib import Path
import os
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[1]
REQUIREMENTS = 'scripts/release/requirements.txt'
INCOMPLETE = 3


def environment(directory: Path) -> list[list[str]]:
    """The commands that make the environment in `directory`."""
    return [[sys.executable, '-m', 'venv', str(directory)],
            [str(directory / 'bin/pip'), 'install', '--quiet', '--disable-pip-version-check', '--require-hashes',
             '-r', REQUIREMENTS]]


def main(argv: list[str], run=subprocess.run) -> int:
    env = dict(os.environ, PYTHONDONTWRITEBYTECODE='1')
    with tempfile.TemporaryDirectory(prefix='scarab-script-tests-') as scratch:
        directory = Path(scratch) / 'venv'
        for command in environment(directory):
            if run(command, cwd=ROOT, env=env, check=False).returncode != 0:
                print(f'INCOMPLETE: the test environment was not made ({REQUIREMENTS}), no test ran', file=sys.stderr)
                return INCOMPLETE
        tests = [str(directory / 'bin/python'), '-m', 'unittest', 'discover', '-s', 'scripts/tests', *argv]
        return 0 if run(tests, cwd=ROOT, env=env, check=False).returncode == 0 else 1


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
