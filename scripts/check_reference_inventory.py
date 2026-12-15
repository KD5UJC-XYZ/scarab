#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Every upstream change between a reference build's pins has a decision before the pins move (REF-6).

`scripts/reference_inventory.py` says what an inventory is and makes it; this guard reads the checked-in ones without
the network. For each case of `ReferenceBuild` (read from `ReferenceBuild.scala`; a case it cannot read fails) the
scope must have a build, and the build's **chain** must lead from its `baseline` to the pins `ReferenceBuild` names:
each inventory is an edge from its old pins to its new ones (the `ReferenceBuild` slots: node, ledger, binary,
consensus). The inventories on that path are **binding**; one that starts at the pins in force and leads elsewhere is
**pending** (a re-pin prepared before it lands, such as one that a re-pin branch picks up), and becomes binding when
`ReferenceBuild` names its new pins. The guard refuses:

  * a scope that is not in its form (`scope.json`: unknown fields, a rule without globs, a reason class outside
    REASONS or an empty why, a slot of an unknown repository, a `ReferenceBuild` slot missing or not read from
    `ReferenceBuild`, a baseline revision that `docs/data/reference-pins.json` does not register), a case of
    `ReferenceBuild` without a build in the scope, and a build of the scope that is no case;
  * pins in force that no chain of inventories reaches from the baseline: a re-pin without its inventory;
  * pins that moved since the change's base (in `ReferenceBuild.scala`, in the registry, where a release name now
    resolves to another commit, or in the scope's `pins`) unless an inventory on the build's chain starts at the
    base's pins; and any movement back to pins that an inventory binding at the base moved away from (a rollback):
    rollbacks are refused until they are supported (#1664);
  * an earlier re-pin's list (neither the latest binding one nor a pending one) that differs from the base's, and an
    inventory binding at the base that the change removes: they are records;
  * an inventory whose new revision of a slot is not the one the node's `cabal.project` pins for that repository;
  * a commit that the main sources cite by repository name (`ouroboros-consensus d8eb27ce8`) and that no registered
    pin starts with, unless the repository's `citedCommits` decides it with why;
  * a registered pin that Scarab's main sources cite (a word of 7 to 40 hexadecimal digits that starts its commit)
    and that no build's baseline, pins, lineage or inventory names, nor its repository's `otherPins`; and, when the
    code cites a revision of a build's `lineage` (the earlier revisions of its line), no inventory on the build's
    binding path (a pending one while nothing binds yet) that compares that slot from it: code that cites an older revision mirrors it, so the inventory lists what changed
    since then;
  * a baseline that is not the one the change's base has for that build: a baseline never moves, an inventory carries
    each re-pin; a slot the build comes to watch joins it at the revision in force when it is added. The base is found as `check_correspondence.py` finds its own: on a pull request in CI the merge
    commit's first parent (which must be there), elsewhere the merge base with origin/main where that history is at
    hand (without it the check says it did not run); a base with no scope, or without the build, admits it;
  * an inventory on no chain and not pending (a re-pin abandoned for another: remove it);
  * a units list not in the form the generator writes, or whose `digest` is not of its items; a pending or latest
    binding list made with another scope (`scope`, the digest of the build's slots and of their repositories' watch
    and test globs) or another reader version (`reader`): regenerate it;
  * a repository the new node's `cabal.project` pins that is neither a slot of the build nor `unwatched` with why;
  * a decision not in its form (any inventory, pending included): its key is an item id; `decision` is one of
      - `mirrored` (a definitions item): `scarab`, the Scarab files that mirror it (`path` or `path#symbol`), and
        `tests`, the suites that test them;
      - `covered` (a tests item): `tests`, the Scarab suites that cover the upstream test;
      - `not-applicable`: `reason`, one of REASONS, and `why` (a whole file is a module rule of the scope);
      - `gap`: `issue`, the link of the Scarab issue that tracks it;
    with an optional `note`; and a decision for an id that the list does not hold;
  * a decision (any inventory, pending included: a decision says what the tree does now) whose `scarab` file does
    not exist, or whose suite no test source defines;
  * in a binding inventory, an item that no decision and no module rule decides;
  * a `ReferenceBuild` case renamed under the public name a case of the base had (a build keeps its case, which
    keys its inventories and its scope);
  * a module rule without `globs`, its reason class and why, or with an `except` that is not a non-empty list of
    globs.

A pending inventory may hold undecided items: it is reported with its counts and passes.

    python3 scripts/check_reference_inventory.py           check (the default)
    python3 scripts/check_reference_inventory.py --open    also list the undecided items of each pending inventory

Pure standard library; no network.
"""
from __future__ import annotations

from pathlib import Path
import argparse
import json
import os
import re
import subprocess
import sys

sys.path.insert(0, str(Path(__file__).resolve().parent))
import reference_inventory as ri  # noqa: E402

ROOT = ri.ROOT
REASONS = ('tracing', 'test-only', 'tooling', 'other-build', 'not-run', 'other')
DECISIONS = ('mirrored', 'covered', 'not-applicable', 'gap')
FIELDS = {
    'mirrored': ({'scarab', 'tests'}, {'note'}),
    'covered': ({'tests'}, {'scarab', 'note'}),
    'not-applicable': ({'reason', 'why'}, {'note'}),
    'gap': ({'issue'}, {'note'}),
}
LIST_OF = {'mirrored': 'definitions', 'covered': 'tests'}
ISSUE = re.compile(r'https://github\.com/KD5UJC-XYZ/scarab/issues/\d+(?:#[\w-]+)?')
SUITE = re.compile(r'^\s*(?:(?:final|abstract|sealed|private|protected)\s+)*(?:class|object|trait)\s+(\w+Suite)\b',
                   re.MULTILINE)
SCOPE_FIELDS = {'_comment', 'repositories', 'builds', 'watch'}
REPOSITORY_FIELDS = {'watch', 'tests', 'rules', 'otherPins', 'citedCommits'}
RULE_FIELDS = {'globs', 'reason', 'why'}
BUILD_FIELDS = {'slots', 'baseline', 'pins', 'lineage', 'unwatched', 'track'}
SLOT_FIELDS = {'repository', 'from', 'paths', 'excludePaths', 'floor'}
SHOWN = 25


def strings(value) -> bool:
    return isinstance(value, list) and all(isinstance(v, str) and v for v in value)


def registered(pins: list[dict], repository: str, revision: str) -> bool:
    return any(p.get('repository') == repository and revision in (p.get('revision'), p.get('version')) for p in pins)


def check_scope(scope: dict, builds: dict[str, dict[str, str]], pins: list[dict]) -> list[str]:
    problems = []
    if set(scope) - SCOPE_FIELDS:
        problems.append(f'{ri.SCOPE}: unknown fields {sorted(set(scope) - SCOPE_FIELDS)}')
    repositories = scope.get('repositories', {})
    for name, repository in repositories.items():
        where = f'{ri.SCOPE}: {name}'
        if set(repository) - REPOSITORY_FIELDS or not strings(repository.get('watch')) \
                or not isinstance(repository.get('tests', []), list) or not strings(repository.get('tests', [])):
            problems.append(f'{where}: needs `watch` and `tests` lists of globs, and no other field but `rules` '
                            'and `otherPins`')
        for word, why in repository.get('citedCommits', {}).items():
            if not re.fullmatch(r'[0-9a-f]{7,40}', word) or not isinstance(why, str) or not why.strip():
                problems.append(f'{where}: citedCommits {word} is a commit as the code cites it, with why')
        for revision, why in repository.get('otherPins', {}).items():
            if revision not in ri.registered(pins, name) or not isinstance(why, str) or not why.strip():
                problems.append(f'{where}: otherPins {revision} is a commit {ri.PINS} registers for {name}, '
                                'with why')
        for rule in repository.get('rules', []):
            if not RULE_FIELDS <= set(rule) <= RULE_FIELDS | {'except'} or not strings(rule['globs']) \
                    or not rule['globs'] or rule['reason'] not in REASONS or not isinstance(rule['why'], str) \
                    or not rule['why'].strip() or ('except' in rule and (not strings(rule['except'])
                                                                       or not rule['except'])):
                problems.append(f'{where}: a rule needs `globs`, a `reason` of {", ".join(REASONS)} and a `why`, and '
                                'may list the files of its globs it does not decide in `except`')
    for build in builds:
        if build not in scope.get('builds', {}):
            problems.append(f'ReferenceBuild.{build} has no build in {ri.SCOPE}: give it its slots and its baseline, '
                            'the pins it has now')
    for build, spec in scope.get('builds', {}).items():
        where = f'{ri.SCOPE}: build {build}'
        if build not in builds:
            problems.append(f'{where}: no case of ReferenceBuild has this name')
            continue
        if set(spec) - BUILD_FIELDS:
            problems.append(f'{where}: unknown fields {sorted(set(spec) - BUILD_FIELDS)}')
        slots = spec.get('slots', {})
        for slot, value in slots.items():
            if set(value) - SLOT_FIELDS or value.get('repository') not in repositories \
                    or value.get('from') not in ri.SLOT_SOURCES \
                    or (value['from'] == 'ReferenceBuild') != (slot in ri.BUILD_SLOTS) \
                    or not strings(value.get('paths', [])) or not strings(value.get('excludePaths', [])):
                problems.append(f'{where}: slot {slot} needs a scoped `repository`, and `from` ReferenceBuild exactly '
                                f'for {", ".join(ri.BUILD_SLOTS)}, else cabal.project or scope')
        for slot, value in slots.items():
            if value.get('from') == 'scope' and not (
                    ri.REVISION.fullmatch(spec.get('pins', {}).get(slot, ''))
                    and slot in spec.get('baseline', {})):
                problems.append(f'{where}: slot {slot} takes its revision from the scope: `pins` gives it as a full '
                                'commit, and the baseline names it')
        if set(ri.BUILD_SLOTS) - set(slots):
            problems.append(f'{where}: slots {", ".join(ri.BUILD_SLOTS)} are all needed')
        baseline = spec.get('baseline', {})
        pinned = set(ri.BUILD_SLOTS) | {n for n, v in slots.items() if v.get('from') == 'scope'}
        if set(baseline) != pinned:
            problems.append(f'{where}: the baseline names each pinned slot, {", ".join(sorted(pinned))}')
        for slot, revision in baseline.items():
            if slot in slots and not (ri.REVISION.fullmatch(revision)
                                      and revision in ri.registered(pins, slots[slot]['repository'])):
                problems.append(f'{where}: baseline {slot} {revision} is not a full commit {ri.PINS} registers: '
                                'a baseline is immutable, a release name is not')
        for slot, lineage in spec.get('lineage', {}).items():
            if slot not in slots or not strings(lineage) or any(
                    revision not in ri.registered(pins, slots[slot]['repository']) for revision in lineage):
                problems.append(f'{where}: lineage of {slot}: commits {ri.PINS} registers for its repository, '
                                'oldest first')
        unwatched = spec.get('unwatched', {})
        if not isinstance(unwatched, dict) or not all(isinstance(v, str) and v.strip() for v in unwatched.values()):
            problems.append(f'{where}: `unwatched` maps each repository to why it is not inventoried')
        for slot in spec.get('track', {}):
            if slot not in slots:
                problems.append(f'{where}: tracks a branch for slot {slot}, which it does not have')
    return problems


class Base:
    """The change's base, found as `check_correspondence.py` finds its own: on a pull request in CI the merge
    commit's first parent (which must be there), elsewhere the merge base with origin/main where that history is at
    hand. `revision` is None when there is none to read, and `reason` says why."""

    def __init__(self, root: Path, environment: dict[str, str]):
        self.root = root
        self.revision: str | None = None
        self.reason = ''
        if environment.get('GITHUB_ACTIONS') == 'true' and environment.get('GITHUB_EVENT_NAME') == 'pull_request':
            done = self.git('rev-parse', '--verify', '--quiet', 'HEAD^1')
            if done.returncode != 0:
                raise ri.InventoryError('the pull request\'s target is not in this checkout: check it out two commits deep')
        else:
            done = self.git('merge-base', 'HEAD', 'origin/main')
            if done.returncode != 0:
                self.reason = 'no history of origin/main here'
                return
        self.revision = done.stdout.strip()

    def git(self, *args: str) -> subprocess.CompletedProcess:
        return subprocess.run(['git', '-C', str(self.root), *args], capture_output=True, text=True)

    def show(self, path: str) -> str | None:
        if self.revision is None:
            return None
        done = self.git('show', f'{self.revision}:{path}')
        return done.stdout if done.returncode == 0 else None

    def names(self, directory: str) -> list[str]:
        if self.revision is None:
            return []
        done = self.git('ls-tree', '--name-only', f'{self.revision}:{directory}')
        return done.stdout.split() if done.returncode == 0 else []

    def json(self, path: str):
        text = self.show(path)
        try:
            return None if text is None else json.loads(text)
        except ValueError as error:
            raise ri.InventoryError(f'{path} at the base: {error}') from error


def base_pins(base: Base) -> dict[str, dict[str, str]] | None:
    """Each build's pinned slots as commits at the base: its `ReferenceBuild` pins, its registry and its scope."""
    text = base.show(ri.REFERENCE_BUILD)
    registry = base.json(ri.PINS)
    if text is None or registry is None:
        return None
    builds = ri.parse_reference_builds(text)
    scope = base.json(ri.SCOPE)
    found = {}
    for build, values in builds.items():
        if scope is not None and build in scope.get('builds', {}):
            found[build] = ri.build_pins(scope, build, values, registry['pins'])
        else:
            repositories = {'node': 'IntersectMBO/cardano-node', 'ledger': 'IntersectMBO/cardano-ledger',
                            'binary': 'IntersectMBO/cardano-ledger', 'consensus': 'IntersectMBO/ouroboros-consensus'}
            found[build] = {slot: ri.commit(registry['pins'], repositories[slot], v) for slot, v in values.items()}
    return found


ROLLBACKS = 'https://github.com/KD5UJC-XYZ/scarab/issues/1664#issuecomment-7448513239'


def check_renamed(base_text: str | None, text: str) -> list[str]:
    """A public build name keeps its Scala case: inventories and the scope are keyed by the case's name, so a public
    name moved to another case (renamed, or a new case while the old one stays under another name) would give the
    build that operators select new pins with no history. Removing a build (a retirement) is no such move."""
    if base_text is None:
        return []
    before = {public: case for case, public in ri.reference_build_names(base_text).items()}
    now = {public: case for case, public in ri.reference_build_names(text).items()}
    return [f'ReferenceBuild.{now[public]}: build "{public}" was ReferenceBuild.{before[public]} at the base; a public '
            'build name keeps its case, which keys its inventories and its scope (moves are not supported yet, #1664)'
            for public in sorted(before.keys() & now.keys()) if before[public] != now[public]]


def check_movement(before: dict[str, dict[str, str]], found_chains: dict[str, ri.Chain],
                   records: list[ri.Inventory]) -> list[str]:
    """Pins that moved since the base (in `ReferenceBuild.scala`, in the registry or in the scope's `pins`) moved
    forward along the build's chain: an inventory on its binding path starts at the base's pins. A movement back to
    pins an inventory binding at the base (`records`) moved away from is a rollback, which is refused until it is
    supported (#1664). A base value that is not a full commit (a release name its registry did not resolve) is not
    compared: its first resolution is no movement."""
    problems = []
    for build, found in found_chains.items():
        old = {slot: v for slot, v in (before.get(build) or {}).items()
               if slot in found.current and ri.REVISION.fullmatch(v)}
        new = {slot: found.current[slot] for slot in old}
        if old == new:
            continue
        slots = tuple(old)
        moved = ', '.join(f'{slot} {ri.short(old[slot])} -> {ri.short(new[slot])}' for slot in old
                          if old[slot] != new[slot])
        left = [i.name for i in records if i.build == build and i.pins('from', slots) == new]
        if left:
            problems.append(f'{build}: its pins move back ({moved}) to pins that {left[0]} moved away from: '
                            f'rollbacks are not supported yet, and the guard refuses them ({ROLLBACKS})')
        elif not any(i.pins('from', slots) == old for i in found.binding):
            problems.append(f'{build}: its pins moved since the base ({moved}) and no inventory on its chain starts '
                            'at the base\'s pins: each re-pin is an inventory '
                            '(python3 scripts/reference_inventory.py generate)')
    return problems


def base_records(base: 'Base') -> list[ri.Inventory]:
    """The inventories binding at the base: its records, which a change keeps."""
    scope = base.json(ri.SCOPE)
    text = base.show(ri.REFERENCE_BUILD)
    registry = base.json(ri.PINS)
    if scope is None or text is None or registry is None:
        return []
    inventories = []
    for name in base.names(ri.DIRECTORY):
        if not name.endswith('.units.jsonl'):
            continue
        stem = name.removesuffix('.units.jsonl')
        units_text = base.show(f'{ri.DIRECTORY}/{name}')
        decisions = base.show(f'{ri.DIRECTORY}/{stem}.json') or '{}'
        try:
            inventories.append(ri.Inventory(stem, ri.parse_units(units_text or '', name), json.loads(decisions),
                                            decisions))
        except (ri.InventoryError, ValueError):
            continue
    builds = ri.parse_reference_builds(text)
    found = ri.chains(scope, {b: v for b, v in builds.items() if b in scope.get('builds', {})}, inventories,
                      registry['pins'])
    return [i for f in found.values() for i in f.binding]


def check_frozen(base: 'Base', inventories: list[ri.Inventory], found_chains: dict[str, ri.Chain],
                 records: set[str] | None = None) -> list[str]:
    """A list the base has changes only where CI regenerates it: the latest binding inventory or a pending one. An
    inventory binding at the base (`records`) is kept, never removed or replaced."""
    regenerated = {i.name for f in found_chains.values() for i in f.binding[-1:] + f.pending}
    present = {i.name for i in inventories}
    problems = [f'{name}: an inventory binding at the base was removed; a re-pin\'s record is kept'
                for name in sorted((records or set()) - present)]
    for inventory in inventories:
        before = base.show(f'{ri.DIRECTORY}/{inventory.name}.units.jsonl')
        if before is not None and before != inventory.units.text() and inventory.name not in regenerated:
            problems.append(f'{inventory.name}: an earlier re-pin\'s list changed; it is a record, regenerated by CI '
                            'only while it is the latest or pending')
    return problems


def sample_path(glob: str) -> str:
    """A path that `glob` matches, to ask which slot watched it: each `**` one directory, each `*` one name."""
    return glob.replace('**', 'x/y').replace('*', 'x') + ('' if glob.endswith('.hs') else '.hs')


def check_baselines(scope: dict, base: dict, base_pins: dict[str, dict[str, str]] | None = None) -> list[str]:
    """A build's baseline is the one the base has for it, with any slot the build has come to watch since: a slot
    added to a build starts at the revision in force when it is added, and no slot already there ever moves. A slot
    that takes over paths another slot of its repository watched at the base starts at that slot's revision in force
    at the base (`base_pins`), so that splitting a slot cannot skip a re-pin; a slot of a repository the build did not
    watch has no such revision to check, and its baseline is reviewed with the change."""
    problems = []
    for build, spec in scope.get('builds', {}).items():
        before_spec = base.get('builds', {}).get(build, {})
        before = before_spec.get('baseline')
        now = spec.get('baseline') or {}
        if before is not None and any(now.get(slot) != revision for slot, revision in before.items()):
            problems.append(f'{ri.SCOPE}: build {build}: its baseline is not the base\'s ({before}); a baseline '
                            'never moves: each re-pin is an inventory, and only a slot added to the build is added '
                            'to it')
            continue
        in_force = (base_pins or {}).get(build, {})
        old_slots = before_spec.get('slots', {})
        for name in sorted(set(now) - set(before or {})):
            slot = spec.get('slots', {}).get(name)
            if slot is None:
                continue
            samples = [sample_path(g) for g in slot.get('paths', [])] or [None]
            for old_name, old_slot in sorted(old_slots.items()):
                if old_slot.get('repository') != slot.get('repository') or old_name not in in_force:
                    continue
                watched = ri.slot_filter(base, old_slot)
                if any(s is None or watched(s) for s in samples) and now[name] != in_force[old_name]:
                    problems.append(f'{ri.SCOPE}: build {build}: slot {name} takes over paths slot {old_name} '
                                    f'watched at the base, so its baseline is {old_name}\'s revision in force there '
                                    f'({in_force[old_name]}), not {now[name]}: a re-pin of those paths is an '
                                    'inventory')
    return problems


def resolved(pins: list[dict], repository: str, value: str) -> str:
    """A pin as a commit: a release tag (`11.1.3`) is the commit the registry gives that version."""
    if ri.REVISION.fullmatch(value):
        return value
    return next((p['revision'] for p in pins if p.get('repository') == repository and p.get('version') == value
                 and ri.REVISION.fullmatch(p.get('revision') or '')), value)


def check_cited(scope: dict, builds: dict[str, dict[str, str]], pins: list[dict],
                found_chains: dict[str, ri.Chain], cited: dict[str, dict[str, list[str]]],
                commits: dict[str, dict[str, list[str]]] | None = None) -> list[str]:
    """Every registered pin Scarab's main sources cite is accounted for, every unregistered commit they cite by
    repository has a decision (`citedCommits`), and every cited revision of a build's lineage is compared from by an
    inventory on the build's binding path (by a pending one while nothing is binding yet)."""
    accounted: dict[str, set[str]] = {r: set(spec.get('otherPins', {})) for r, spec in scope['repositories'].items()}
    for build, spec in scope['builds'].items():
        slots = spec['slots']
        values = {**ri.build_pins(scope, build, spec['baseline'], pins),
                  **(ri.build_pins(scope, build, builds[build], pins) if build in builds else {})}
        for slot, value in values.items():
            accounted[slots[slot]['repository']].add(value)
        for slot, lineage in spec.get('lineage', {}).items():
            accounted[slots[slot]['repository']].update(lineage)
        found = found_chains.get(build)
        for inventory in (found.binding + found.pending) if found else ():
            for side in ('from', 'to'):
                for value in inventory.units.header.get(side, {}).values():
                    accounted.setdefault(value['repository'], set()).add(value['revision'])
            for value in inventory.units.header.get('start', {}).values():
                accounted.setdefault(value['repository'], set()).update(value['revisions'])
    problems = []
    for repository, revisions in sorted(cited.items()):
        for revision, files in sorted(revisions.items()):
            if revision not in accounted.get(repository, set()):
                problems.append(f'Scarab\'s code cites {repository} {revision[:8]} ({len(files)} files, the first '
                                f'{files[0]}), which no build\'s pins, lineage or inventory names: add it to the '
                                f'lineage of the build whose code mirrors it (its inventory then starts there), or to '
                                f'`otherPins` of {repository} with why')
    for repository, words in sorted((commits or {}).items()):
        decided = scope['repositories'][repository].get('citedCommits', {})
        for word, files in sorted(words.items()):
            if not any(word.startswith(key) or key.startswith(word) for key in decided):
                problems.append(f'Scarab\'s code cites {repository} {word} ({len(files)} files, the first {files[0]}), '
                                f'a commit no registered pin starts with: register it as a pin (and give it a lineage '
                                f'or `otherPins` place), or decide it in `citedCommits` of {repository} with why')
    for build, found in found_chains.items():
        spec = scope['builds'][build]
        judged = found.binding if found.binding else found.pending
        for slot, revisions in ri.required_starts(scope, build, cited).items():
            repository = spec['slots'][slot]['repository']
            for revision in revisions:
                if not any(revision in i.units.header.get('start', {}).get(slot, {}).get('revisions', [])
                           for i in judged):
                    where = 'on its binding path' if found.binding else 'pending'
                    problems.append(f'{build}: Scarab\'s code cites {repository} {revision[:8]} '
                                    f'({len(cited[repository][revision])} files), a revision of the build\'s lineage, '
                                    f'and no inventory of {build} {where} compares its {slot} from it: generate the '
                                    'inventory again (it starts at every cited revision of the lineage)')
    return problems


def suites(root: Path) -> set[str]:
    found: set[str] = set()
    for path in root.glob('*/src/test/**/*.scala'):
        found.update(SUITE.findall(path.read_text(encoding='utf-8', errors='replace')))
    return found


def check_decision(key: str, decision, item_list: str) -> list[str]:
    if not isinstance(decision, dict) or decision.get('decision') not in DECISIONS:
        return [f'{key}: `decision` is one of {", ".join(DECISIONS)}']
    kind = decision['decision']
    required, optional = FIELDS[kind]
    fields = set(decision) - {'decision'}
    problems = []
    if required - fields or fields - required - optional:
        problems.append(f'{key}: a {kind} decision has {", ".join(sorted(required))}'
                        f'{" and may have " + ", ".join(sorted(optional)) if optional else ""}, nothing else')
        return problems
    if kind in LIST_OF and LIST_OF[kind] != item_list:
        problems.append(f'{key}: {kind} decides a {LIST_OF[kind]} item; this is a {item_list} item')
    if kind == 'not-applicable':
        if decision['reason'] not in REASONS or not isinstance(decision['why'], str) or not decision['why'].strip():
            problems.append(f'{key}: `reason` is one of {", ".join(REASONS)}, and `why` says why')
    if kind == 'gap' and not (isinstance(decision['issue'], str) and ISSUE.fullmatch(decision['issue'])):
        problems.append(f'{key}: `issue` is a link to a KD5UJC-XYZ/scarab issue')
    if 'scarab' in decision and not strings(decision['scarab']) or 'scarab' in decision and not decision['scarab']:
        problems.append(f'{key}: `scarab` is a list of Scarab paths (`path` or `path#symbol`)')
    if 'tests' in decision and (not strings(decision['tests']) or not decision['tests']):
        problems.append(f'{key}: `tests` is a list of Scarab test suites')
    if 'note' in decision and not isinstance(decision['note'], str):
        problems.append(f'{key}: `note` is text')
    return problems


def classify(inventory: ri.Inventory, scope: dict) -> tuple[dict[str, str], list[str]]:
    """Each item's classification (`decision:<kind>`, `rule:<reason>`) and the undecided ids."""
    decisions = inventory.document.get('decisions', {})
    found, undecided = {}, []
    for item in inventory.units.items:
        decision = decisions.get(item.id)
        rule = ri.ruled(scope, item)
        if isinstance(decision, dict) and 'decision' in decision:
            found[item.id] = 'decision:' + str(decision['decision'])
        elif rule is not None:
            found[item.id] = 'rule:' + rule['reason']
        else:
            undecided.append(item.id)
    return found, undecided


def check_inventory(inventory: ri.Inventory, scope: dict, binding: bool, latest: bool,
                    known_suites: set[str] | None, root: Path = ROOT) -> list[str]:
    name = inventory.name
    problems = []
    header = inventory.units.header
    document = inventory.document
    if document.get('schema') != ri.DECISIONS_SCHEMA or document.get('build') != inventory.build \
            or set(document) != {'schema', 'build', 'decisions'} or not isinstance(document.get('decisions'), dict):
        problems.append(f'{name}.json: needs `schema` {ri.DECISIONS_SCHEMA}, the `build` of its list and `decisions`')
        return problems
    if ri.decisions_text(document) != inventory.text:
        problems.append(f'{name}.json: not in its one form (one decision a line, sorted by key; '
                        'scripts/reference_inventory.py generate rewrites it)')
    if header.get('digest') != ri.items_digest(inventory.units) or header.get('items') != len(inventory.units.items):
        problems.append(f'{name}.units.jsonl: its `digest` or `items` is not of its items: regenerate it, never edit it')
    spec = scope['builds'].get(inventory.build, {})
    if latest and header.get('scope') != ri.scope_digest(scope, inventory.build):
        problems.append(f'{name}: made with another scope: regenerate it (scripts/reference_inventory.py generate)')
    if latest and header.get('reader') != ri.READER:
        problems.append(f'{name}: made by reader {header.get("reader")}, not {ri.READER}: regenerate it')
    slot_repositories = {s['repository'] for s in spec.get('slots', {}).values()}
    for dependency in header.get('dependencies', []):
        if not isinstance(dependency, dict):
            continue
        for slot, value in header.get('to', {}).items():
            if value.get('repository') == dependency.get('repository') and value.get('revision') != dependency.get('revision'):
                problems.append(f'{name}: slot {slot} is at {ri.short(value.get("revision", ""))}, but the node pins '
                                f'{dependency.get("repository")} {ri.short(dependency.get("revision", ""))}')
    for repository in [d.get('repository') for d in header.get('dependencies', []) if isinstance(d, dict)]:
        if repository not in slot_repositories and repository not in spec.get('unwatched', {}):
            problems.append(f'{name}: the node pins {repository} in its cabal.project; make it a slot of '
                            f'{inventory.build} or list it in `unwatched` with why')
    items = {i.id: i for i in inventory.units.items}
    for key, decision in document['decisions'].items():
        if key not in items:
            problems.append(f'{name}: decision for {key}, which the list does not hold')
            continue
        problems.extend(f'{name}: {p}' for p in check_decision(key, decision, items[key].list))
        # a pending inventory's evidence too: a decision says what the tree does now, never what a re-pin will bring
        if known_suites is not None and isinstance(decision, dict):
            for path in decision.get('scarab', []) if isinstance(decision.get('scarab'), list) else []:
                if isinstance(path, str) and not (root / path.split('#', 1)[0]).is_file():
                    problems.append(f'{name}: {key}: no Scarab file {path.split("#", 1)[0]}')
            for suite in decision.get('tests', []) if isinstance(decision.get('tests'), list) else []:
                if suite not in known_suites:
                    problems.append(f'{name}: {key}: no test source defines {suite}')
    if binding:
        _, undecided = classify(inventory, scope)
        if undecided:
            problems.append(f'{name}: {len(undecided)} items have no decision and no module rule; the first:')
            problems.extend(f'    {id_}' for id_ in undecided[:SHOWN])
    return problems


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--open', action='store_true')
    args = parser.parse_args(argv)
    try:
        scope = ri.load_scope()
        builds = ri.reference_builds()
        pins = json.loads((ROOT / ri.PINS).read_text())['pins']
        inventories = ri.load_inventories()
    except (ri.InventoryError, OSError, ValueError, KeyError) as error:
        print(f'reference inventory: {error}')
        return 1
    problems = check_scope(scope, builds, pins)
    try:
        base = Base(ROOT, dict(os.environ))
        base_scope = base.json(ri.SCOPE)
        before = base_pins(base)
        renamed = check_renamed(base.show(ri.REFERENCE_BUILD), (ROOT / ri.REFERENCE_BUILD).read_text())
    except ri.InventoryError as error:
        print(f'reference inventory: {error}')
        return 1
    if base.revision is None:
        print(f'not compared with the base: {base.reason}')
    elif base_scope is not None:
        problems.extend(check_baselines(scope, base_scope, before))
    problems.extend(renamed)
    if problems:
        print('\n'.join(problems))
        return 1
    known = suites(ROOT)
    found_chains = ri.chains(scope, builds, inventories, pins)
    for inventory in inventories:
        if inventory.build not in found_chains:
            problems.append(f'{inventory.name}: its build {inventory.build} is not a build of {ri.SCOPE}')
    records = base_records(base)
    if before is not None:
        problems.extend(check_movement(before, found_chains, records))
    problems.extend(check_frozen(base, inventories, found_chains, {i.name for i in records}))
    problems.extend(check_cited(scope, builds, pins, found_chains, ri.cited_revisions(ROOT, scope, pins),
                                ri.cited_commits(ROOT, scope, pins)))
    for build, found in found_chains.items():
        if not found.reached:
            problems.append(f'{build}: ReferenceBuild names pins ({", ".join(f"{k} {ri.short(v)}" for k, v in found.current.items())}) '
                            'that no inventory reaches from the baseline: generate the re-pin\'s inventory '
                            f'(python3 scripts/reference_inventory.py generate {build})')
        for inventory in found.orphans:
            problems.append(f'{inventory.name}: on no chain of {build} and not pending (it starts at other pins than '
                            'those in force): remove it, or carry its decisions into the inventory of the re-pin')
        for index, inventory in enumerate(found.binding):
            latest = index == len(found.binding) - 1
            problems.extend(check_inventory(inventory, scope, True, latest, known))
        for inventory in found.pending:
            problems.extend(check_inventory(inventory, scope, False, True, known))
            decided, undecided = classify(inventory, scope)
            rules = sum(v.startswith('rule:') for v in decided.values())
            print(f'{inventory.name}: pending ({len(inventory.units.items)} items: {len(decided) - rules} decided, '
                  f'{rules} by module rules, {len(undecided)} open); binding once ReferenceBuild.{build} names its '
                  'new pins')
            if args.open:
                for id_ in undecided:
                    print(f'    {id_}')
        print(f'{build}: {len(found.binding)} inventories from the baseline to the pins in force')
    if problems:
        print('\n'.join(problems))
        return 1
    print('reference inventory: every re-pin in force has its inventory, each item decided')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
