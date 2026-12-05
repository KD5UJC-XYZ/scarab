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
  * a registered pin that Scarab's main sources cite (a word of 7 to 40 hexadecimal digits that starts its commit)
    and that no build's baseline, pins, lineage or inventory names, nor its repository's `otherPins`; and, when the
    code cites a revision of a build's `lineage` (the earlier revisions of its line), no inventory of the build that
    compares that slot from it: code that cites an older revision mirrors it, so the inventory lists what changed
    since then;
  * a baseline that is not the one the change's base has for that build: a baseline never moves, an inventory carries
    each re-pin. The base is found as `check_correspondence.py` finds its own: on a pull request in CI the merge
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
  * in a binding inventory, an item that no decision and no module rule decides, a `scarab` file that does not
    exist, and a suite that no test source defines.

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
REPOSITORY_FIELDS = {'watch', 'tests', 'rules', 'otherPins'}
RULE_FIELDS = {'globs', 'reason', 'why'}
BUILD_FIELDS = {'slots', 'baseline', 'lineage', 'unwatched', 'track'}
SLOT_FIELDS = {'repository', 'from', 'paths', 'excludePaths'}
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
        for revision, why in repository.get('otherPins', {}).items():
            if revision not in ri.registered(pins, name) or not isinstance(why, str) or not why.strip():
                problems.append(f'{where}: otherPins {revision} is a commit {ri.PINS} registers for {name}, '
                                'with why')
        for rule in repository.get('rules', []):
            if set(rule) != RULE_FIELDS or not strings(rule['globs']) or not rule['globs'] \
                    or rule['reason'] not in REASONS or not isinstance(rule['why'], str) or not rule['why'].strip():
                problems.append(f'{where}: a rule needs `globs`, a `reason` of {", ".join(REASONS)} and a `why`')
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
                                f'for {", ".join(ri.BUILD_SLOTS)}, else cabal.project')
        if set(ri.BUILD_SLOTS) - set(slots):
            problems.append(f'{where}: slots {", ".join(ri.BUILD_SLOTS)} are all needed')
        baseline = spec.get('baseline', {})
        if set(baseline) != set(ri.BUILD_SLOTS):
            problems.append(f'{where}: the baseline names each of {", ".join(ri.BUILD_SLOTS)}')
        for slot, revision in baseline.items():
            if slot in slots and not registered(pins, slots[slot]['repository'], revision):
                problems.append(f'{where}: baseline {slot} {revision} is not a pin of {ri.PINS}')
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


def base_scope(root: Path, environment: dict[str, str]) -> dict | str:
    """The scope at the change's base, or why there is none to compare with (an error where there must be one)."""
    def git(*args: str) -> subprocess.CompletedProcess:
        return subprocess.run(['git', '-C', str(root), *args], capture_output=True, text=True)
    if environment.get('GITHUB_ACTIONS') == 'true' and environment.get('GITHUB_EVENT_NAME') == 'pull_request':
        base = git('rev-parse', '--verify', '--quiet', 'HEAD^1')
        if base.returncode != 0:
            raise ri.InventoryError('the pull request\'s target is not in this checkout: check it out two commits deep')
    else:
        base = git('merge-base', 'HEAD', 'origin/main')
        if base.returncode != 0:
            return 'no history of origin/main here'
    shown = git('show', f'{base.stdout.strip()}:{ri.SCOPE}')
    if shown.returncode != 0:
        return 'the base has no inventory scope'
    try:
        return json.loads(shown.stdout)
    except ValueError as error:
        raise ri.InventoryError(f'{ri.SCOPE} at the base: {error}') from error


def check_baselines(scope: dict, base: dict) -> list[str]:
    """A build's baseline is the one the base has for it."""
    problems = []
    for build, spec in scope.get('builds', {}).items():
        before = base.get('builds', {}).get(build, {}).get('baseline')
        if before is not None and before != spec.get('baseline'):
            problems.append(f'{ri.SCOPE}: build {build}: its baseline is not the base\'s ({before}); a baseline '
                            'never moves: each re-pin is an inventory')
    return problems


def resolved(pins: list[dict], repository: str, value: str) -> str:
    """A pin as a commit: a release tag (`11.1.3`) is the commit the registry gives that version."""
    if ri.REVISION.fullmatch(value):
        return value
    return next((p['revision'] for p in pins if p.get('repository') == repository and p.get('version') == value
                 and ri.REVISION.fullmatch(p.get('revision') or '')), value)


def check_cited(scope: dict, builds: dict[str, dict[str, str]], pins: list[dict],
                found_chains: dict[str, ri.Chain], cited: dict[str, dict[str, list[str]]]) -> list[str]:
    """Every registered pin Scarab's main sources cite is accounted for, and the oldest cited revision of a build's
    lineage is where an inventory of the build starts."""
    accounted: dict[str, set[str]] = {r: set(spec.get('otherPins', {})) for r, spec in scope['repositories'].items()}
    for build, spec in scope['builds'].items():
        slots = spec['slots']
        for slot, slot_spec in slots.items():
            repository = slot_spec['repository']
            values = [spec['baseline'].get(slot), builds.get(build, {}).get(slot), *spec.get('lineage', {}).get(slot, [])]
            accounted[repository].update(resolved(pins, repository, v) for v in values if v)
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
    for build, found in found_chains.items():
        spec = scope['builds'][build]
        for slot, revisions in ri.required_starts(scope, build, cited).items():
            repository = spec['slots'][slot]['repository']
            for revision in revisions:
                if not any(revision in i.units.header.get('start', {}).get(slot, {}).get('revisions', [])
                           for i in found.binding + found.pending):
                    problems.append(f'{build}: Scarab\'s code cites {repository} {revision[:8]} '
                                    f'({len(cited[repository][revision])} files), a revision of the build\'s lineage, '
                                    f'and no inventory of {build} compares its {slot} from it: generate the '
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
        if binding and known_suites is not None and isinstance(decision, dict):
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
        base = base_scope(ROOT, dict(os.environ))
    except ri.InventoryError as error:
        print(f'reference inventory: {error}')
        return 1
    if isinstance(base, str):
        print(f'baselines not compared with the base: {base}')
    else:
        problems.extend(check_baselines(scope, base))
    if problems:
        print('\n'.join(problems))
        return 1
    known = suites(ROOT)
    found_chains = ri.chains(scope, builds, inventories)
    for inventory in inventories:
        if inventory.build not in found_chains:
            problems.append(f'{inventory.name}: its build {inventory.build} is not a build of {ri.SCOPE}')
    problems.extend(check_cited(scope, builds, pins, found_chains, ri.cited_revisions(ROOT, scope, pins)))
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
