# SPDX-License-Identifier: Apache-2.0
"""Source revisions of a Leios oracle's cabal project."""
import re


def source_revisions(project):
    revisions = {}
    for stanza in re.split(r"^source-repository-package\s*$", project.read_text(), flags=re.MULTILINE)[1:]:
        location = re.search(r"^\s*location:\s*(\S+)\s*$", stanza, re.MULTILINE)
        commit = re.search(r"^\s*tag:\s*([0-9a-f]{40})\s*$", stanza, re.MULTILINE)
        if not location or not commit or location[1] in revisions:
            raise ValueError(f"{project.name}: expected a unique repository with a pinned commit")
        revisions[location[1]] = commit[1]
    if not revisions:
        raise ValueError(f"{project.name}: no source-repository-package")
    return revisions


def pinned(project):
    return sorted(source_revisions(project).values())


def ledger_pin(project):
    return source_revisions(project)["https://github.com/IntersectMBO/cardano-ledger"]
