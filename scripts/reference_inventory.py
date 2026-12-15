#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""The re-pin inventory: every upstream definition and test that changed between a reference build's pins, each with
a decision (REF-6, docs/playbooks/add-a-reference-build.md).

`docs/data/reference-inventory/scope.json` holds, per upstream repository, the files watched (`watch` globs), the
ones that are tests (`tests`: their test cases form a list of their own) and the module rules (`rules`: a glob, a
reason class and why, deciding `not-applicable` for every unit of the files it matches); and, per case of
`ReferenceBuild`, the build's `slots` (which repository each pin is of, where its revision comes from: the
`ReferenceBuild` pins, or the node's `cabal.project`, and the paths the slot covers), its `baseline` (the pins in
force when the inventory began), its `lineage` (per slot, the earlier revisions of the build's line, oldest first,
that its code may still cite), the `unwatched` repositories that the node's `cabal.project` names and that are not
inventoried, each with why, and the upstream branches the watch `track`s. Per repository, `otherPins` names the
registered pins Scarab's code cites that are no build's (a test corpus's source, a stable build's network), each with
why.

An **inventory** is two files for one re-pin of one build, named `<Build>-<old node>-<new node>`:

  * `<name>.units.jsonl`, generated: a header line (the build, the old and new revision of each slot and the
    revisions each slot's units are compared from, its start: the revisions of the build's `lineage` that Scarab's
    main sources cite, since code that cites an older revision mirrors it, and its old pin; the
    repositories the new node's `cabal.project` pins, the digest of the scope that made it, the reader's version and
    the digest of the item lines) and one line per **item**, sorted by id: a unit (`haskell_definitions.py`) of a
    watched file that was added, changed or removed between a start revision and the new one, in the list
    `definitions`; or, in the list `tests`, a test case of a test file (`haskell_definitions.test_cases`, keyed
    `test <name>`), a test module added or removed, or the whole test file, `file`, where its registrations cannot be
    read, where it changed while none of its cases did, or where it is not Haskell. A watched file that is not
    Haskell is one unit, `file`, of its bytes. A slot of a repository the node's `cabal.project` pins is at that
    revision; a release name is resolved to the commit the registry records before anything is fetched. The id is
    `<repository>:<file>:<key>`.
  * `<name>.json`, written by hand (the generator creates it, and keeps the decisions of items still listed when it
    regenerates the list): a decision for each item that no module rule decides, keyed by the item's id.
    `check_reference_inventory.py` says what a decision holds.

    python3 scripts/reference_inventory.py generate BUILD [--to SLOT=REV,...] [--from SLOT=REV,...] [--carry FILE]
        write the inventory from the pins in force (the end of the build's chain) to the pins `ReferenceBuild.scala`
        names, or to `--to`; `--carry` copies the decisions of another inventory of the build for the items whose
        id and new digest are the same
    python3 scripts/reference_inventory.py verify [--changed-since REV]
        regenerate the latest and the pending inventories of every build from upstream and fail on any difference
        from the checked-in lists; with `--changed-since`, only when the change since REV touches the inventories,
        the scope, the reader, this script or `ReferenceBuild.scala`
    python3 scripts/reference_inventory.py watch [--output FILE] [--summary FILE] [--apply]
        the items between the newest pins of each build (a pending inventory's, or those in force) and the heads of
        the branches its scope tracks that no module rule decides; with `--apply`, create or update the one issue
        that lists them (`gh`, the default token with `issues: write`)

Sources are read from GitHub's archive of each revision (`codeload.github.com/<repository>/tar.gz/<revision>`, a
full commit), cached under `--cache` (default `reference-inventory` in the repository's dependency cache, `devnet.util.cache_dir`). Members are read in memory; nothing is extracted. Branch heads are read with `git ls-remote`.

Pure standard library.
"""
from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path
import argparse
import gzip
import hashlib
import json
import os
import re
import subprocess
import sys
import tarfile
import tempfile
import urllib.request

sys.path.insert(0, str(Path(__file__).resolve().parent))
import haskell_definitions  # noqa: E402

ROOT = Path(__file__).resolve().parents[1]
DIRECTORY = 'docs/data/reference-inventory'
SCOPE = f'{DIRECTORY}/scope.json'
REFERENCE_BUILD = 'protocol/src/main/scala/xyz/kd5ujc/scarab/protocol/ReferenceBuild.scala'
PINS = 'docs/data/reference-pins.json'
REPOSITORY = 'KD5UJC-XYZ/scarab'
# The version of the unit reading: raise it with any change to haskell_definitions.py or `units_of` that changes a
# key or a digest, so that every inventory made before is seen to be stale.
READER = 5
UNITS_SCHEMA = 'scarab-reference-inventory-units-v1'
DECISIONS_SCHEMA = 'scarab-reference-inventory-v1'
# The pins of a `ReferenceBuild` value, in the order `ReferenceBuild.Pins` takes them.
BUILD_SLOTS = ('node', 'ledger', 'binary', 'consensus')
SLOT_SOURCES = ('ReferenceBuild', 'cabal.project', 'scope')
LISTS = ('definitions', 'tests')
CHANGES = ('added', 'changed', 'removed')
REVISION = re.compile(r'[0-9a-f]{40}')
SOURCE_FILES = (
    'scripts/haskell_definitions.py', 'scripts/reference_inventory.py', 'scripts/check_reference_inventory.py',
    REFERENCE_BUILD, PINS)
WATCH_TITLE = 'Upstream watch: reference changes not yet classified'
WATCH_MARKER = '<!-- reference-inventory-watch -->'
# GitHub refuses an issue body over 65536 characters; the full list is the workflow's artifact.
WATCH_BODY_LIMIT = 60000


class InventoryError(Exception):
    """A scope, inventory or source that cannot be read as this script reads it."""


# --- globs -----------------------------------------------------------------------------------------------------

def glob_pattern(glob: str) -> re.Pattern[str]:
    """A path glob: `**/` any directories (none included), `**` anything, `*` and `?` within one path part."""
    out, i = '', 0
    while i < len(glob):
        if glob.startswith('**/', i):
            out, i = out + '(?:.*/)?', i + 3
        elif glob.startswith('**', i):
            out, i = out + '.*', i + 2
        elif glob[i] == '*':
            out, i = out + '[^/]*', i + 1
        elif glob[i] == '?':
            out, i = out + '[^/]', i + 1
        else:
            out, i = out + re.escape(glob[i]), i + 1
    return re.compile(out + r'\Z')


def matches(globs: list[str], path: str) -> bool:
    return any(glob_pattern(g).match(path) for g in globs)


# --- scope ---------------------------------------------------------------------------------------------------------

def load_scope(root: Path = ROOT) -> dict:
    try:
        return json.loads((root / SCOPE).read_text())
    except (OSError, ValueError) as error:
        raise InventoryError(f'{SCOPE}: {error}') from error


def scope_digest(scope: dict, build: str) -> str:
    """The digest of what makes a build's list: its slots and the watched and test globs of their repositories (not
    the rules, which decide items, and not the baseline)."""
    slots = scope['builds'][build]['slots']
    repositories = sorted({slot['repository'] for slot in slots.values()})
    made = {'slots': slots,
            'repositories': {r: {k: scope['repositories'][r].get(k, []) for k in ('watch', 'tests')}
                             for r in repositories}}
    return hashlib.sha256(json.dumps(made, sort_keys=True).encode()).hexdigest()[:16]


# --- ReferenceBuild.scala -------------------------------------------------------------------------------------------

CASE = re.compile(r'\bcase\s+(\w+)\s+extends\s+ReferenceBuild\(\s*"([^"]*)",\s*ReferenceBuild\.Stability\.\w+,\s*'
                  r'ReferenceBuild\.Pins\(\s*"([^"]+)",\s*"([^"]+)",\s*"([^"]+)",\s*"([^"]+)"\s*\)'
                  r'(?:\s*,\s*ReferenceBuild\.Egress\.(?:Ordinary|W49))?\s*\)')
ANY_CASE = re.compile(r'\bcase\s+\w+\s+extends\s+ReferenceBuild\b')


def reference_builds(root: Path = ROOT) -> dict[str, dict[str, str]]:
    """Each `ReferenceBuild` case's pins by slot, read from its source. Fails closed: a case this cannot read is an
    error, never a build left out."""
    try:
        text = (root / REFERENCE_BUILD).read_text()
    except OSError as error:
        raise InventoryError(f'{REFERENCE_BUILD}: {error}') from error
    return parse_reference_builds(text)


def parse_reference_builds(text: str) -> dict[str, dict[str, str]]:
    found = {m.group(1): dict(zip(BUILD_SLOTS, m.groups()[2:])) for m in CASE.finditer(text)}
    if len(found) != len(ANY_CASE.findall(text)) or not found:
        raise InventoryError(f'{REFERENCE_BUILD}: a case of ReferenceBuild is not in the form '
                             '`case X extends ReferenceBuild("name", ReferenceBuild.Stability.S, '
                             'ReferenceBuild.Pins("node", "ledger", "binary", "consensus"))`'
                             ' with an optional final ReferenceBuild.Egress.Ordinary or ReferenceBuild.Egress.W49')
    return found


def reference_build_names(text: str) -> dict[str, str]:
    """Each `ReferenceBuild` case's public name (`ReferenceBuild("name", ...)`)."""
    return {m.group(1): m.group(2) for m in CASE.finditer(text)}


def short(revision: str) -> str:
    return revision[:8] if REVISION.fullmatch(revision) else revision


def pinned_slots(scope: dict, build: str) -> tuple[str, ...]:
    """The slots whose revision is a pin of the build (`ReferenceBuild`'s, or the scope's `pins` for a slot the
    node does not pin, such as the Plutus the ledger links): the chain of inventories follows them."""
    slots = scope['builds'][build]['slots']
    return BUILD_SLOTS + tuple(name for name, slot in slots.items() if slot['from'] == 'scope')


def commit(registry: list[dict], repository: str, value: str) -> str:
    """A pin as a full commit: itself, or the commit the registry records for a release name (`11.2.1`); a release
    name without one stays as it is, and is refused where something must be fetched."""
    if REVISION.fullmatch(value):
        return value
    return next((p['revision'] for p in registry if p.get('repository') == repository and p.get('version') == value
                 and REVISION.fullmatch(p.get('revision') or '')), value)


def build_pins(scope: dict, build: str, values: dict[str, str], registry: list[dict]) -> dict[str, str]:
    """A build's pinned slots as commits: `values` (`ReferenceBuild`'s pins, or a baseline) and the scope's `pins`."""
    slots = scope['builds'][build]['slots']
    merged = {**scope['builds'][build].get('pins', {}), **values}
    return {slot: commit(registry, slots[slot]['repository'], merged[slot])
            for slot in pinned_slots(scope, build) if slot in merged}


# --- inventory files -------------------------------------------------------------------------------------------

@dataclass(frozen=True)
class Item:
    id: str
    list: str
    change: str
    before: str | None
    after: str | None
    line: int
    tests: tuple[str, ...] = ()

    @property
    def repository(self) -> str:
        return self.id.split(':', 1)[0]

    @property
    def file(self) -> str:
        return self.id.split(':', 2)[1]

    @property
    def key(self) -> str:
        return self.id.split(':', 2)[2]

    @property
    def place(self) -> str:
        """`<repository>:<file>`: the items of one file share it, and one line of the list."""
        return f'{self.repository}:{self.file}'

    def record(self) -> list:
        unit: list = [self.key, self.change, self.before, self.after, self.line]
        if self.tests:
            unit.append(list(self.tests))
        return unit


@dataclass(frozen=True)
class Units:
    """A generated list: its header, and its items sorted by id, written one line per file and list."""
    header: dict
    items: tuple[Item, ...]

    def lines(self) -> list[str]:
        grouped: dict[tuple[str, str], list[Item]] = {}
        for item in self.items:
            grouped.setdefault((item.place, item.list), []).append(item)
        return [json.dumps({'file': place, 'list': kind, 'units': [i.record() for i in items]}, ensure_ascii=False)
                for (place, kind), items in grouped.items()]

    def text(self) -> str:
        return '\n'.join([json.dumps(self.header, ensure_ascii=False)] + self.lines()) + '\n'


def items_digest(units: Units) -> str:
    return hashlib.sha256('\n'.join(units.lines()).encode()).hexdigest()


def parse_units(text: str, name: str) -> Units:
    lines = text.split('\n')
    if not lines or lines[-1] != '':
        raise InventoryError(f'{name}: does not end with a line break')
    try:
        header = json.loads(lines[0])
        records = [json.loads(line) for line in lines[1:-1]]
    except ValueError as error:
        raise InventoryError(f'{name}: {error}') from error
    if not isinstance(header, dict) or header.get('schema') != UNITS_SCHEMA:
        raise InventoryError(f'{name}: schema is not {UNITS_SCHEMA}')
    items = []
    for record in records:
        try:
            if set(record) != {'file', 'list', 'units'} or record['list'] not in LISTS:
                raise ValueError(record.get('file'))
            for unit in record['units']:
                key, change, before, after, line, *tests = unit
                if change not in CHANGES or len(tests) > 1:
                    raise ValueError(key)
                items.append(Item(f'{record["file"]}:{key}', record['list'], change, before, after, line,
                                  tuple(tests[0]) if tests else ()))
        except (ValueError, TypeError, AttributeError, KeyError) as error:
            raise InventoryError(f'{name}: a line not in the form the generator writes: {error}') from error
    units = Units(header, tuple(items))
    if [i.id for i in items] != sorted(i.id for i in items) or len({i.id for i in items}) != len(items) \
            or units.text() != text:
        raise InventoryError(f'{name}: not in the form the generator writes (sorted, one line per file and list)')
    return units


def decisions_text(document: dict) -> str:
    """The decisions file in its one form: one decision per line, sorted by id."""
    decisions = document['decisions']
    head = {k: v for k, v in document.items() if k != 'decisions'}
    lines = ['{'] + [f' {json.dumps(k)}: {json.dumps(v, ensure_ascii=False)},' for k, v in head.items()]
    if not decisions:
        lines.append(' "decisions": {}')
    else:
        lines.append(' "decisions": {')
        body = [f'  {json.dumps(k, ensure_ascii=False)}: {json.dumps(decisions[k], ensure_ascii=False)}'
                for k in sorted(decisions)]
        lines.append(',\n'.join(body))
        lines.append(' }')
    lines.append('}')
    return '\n'.join(lines) + '\n'


@dataclass(frozen=True)
class Inventory:
    """An inventory: its name, its generated list, and its decisions as read (`document`) and as written (`text`)."""
    name: str
    units: Units
    document: dict
    text: str

    @property
    def build(self) -> str:
        return self.units.header['build']

    def pins(self, side: str, slots: tuple[str, ...] = BUILD_SLOTS) -> dict[str, str]:
        """The pinned slots' revisions on one side (`from` or `to`)."""
        return {slot: self.units.header[side][slot]['revision'] for slot in slots if slot in self.units.header[side]}


def inventory_name(build: str, old: dict[str, str], new: dict[str, str]) -> str:
    """`<build>-<old node>-<new node>`; a re-pin that keeps the node (one of its dependencies alone moves) also names
    the digest of every slot's old and new pins, so two such re-pins never share a name."""
    name = f'{build}-{short(old["node"])}-{short(new["node"])}'
    if old['node'] != new['node']:
        return name
    edge = json.dumps({'from': old, 'to': new}, sort_keys=True).encode()
    return f'{name}-{hashlib.sha256(edge).hexdigest()[:8]}'


def load_inventories(root: Path = ROOT) -> list[Inventory]:
    directory = root / DIRECTORY
    found = []
    for path in sorted(directory.glob('*.units.jsonl')):
        name = path.name.removesuffix('.units.jsonl')
        units = parse_units(path.read_text(), path.name)
        decisions_path = directory / f'{name}.json'
        try:
            text = decisions_path.read_text()
            document = json.loads(text)
        except (OSError, ValueError) as error:
            raise InventoryError(f'{decisions_path.name}: {error}') from error
        if not isinstance(document, dict):
            raise InventoryError(f'{decisions_path.name}: not an object')
        found.append(Inventory(name, units, document, text))
    stray = [p.name for p in directory.glob('*.json')
             if p.name != Path(SCOPE).name and not (directory / f'{p.stem}.units.jsonl').exists()]
    if stray:
        raise InventoryError(f'decisions without a units list: {", ".join(sorted(stray))}')
    return found


@dataclass(frozen=True)
class Chain:
    """A build's inventories from its baseline to the pins in force (`binding`), and those that start at the pins in
    force and lead elsewhere (`pending`: a re-pin prepared before it lands)."""
    build: str
    current: dict[str, str]
    binding: tuple[Inventory, ...]
    pending: tuple[Inventory, ...]
    orphans: tuple[Inventory, ...]
    reached: bool


def chain(build: str, baseline: dict[str, str], current: dict[str, str], inventories: list[Inventory]) -> Chain:
    """The inventories from `baseline` to `current`, each an edge from its old pins to its new. An inventory written
    before a slot joined the build does not record it: it leads from every position that agrees on the slots it
    records, and leaves the others where they are, so a slot added at the revision in force (`check_baselines`) keeps
    the earlier re-pins on the chain."""
    slots = tuple(current)
    own = [i for i in inventories if i.build == build]

    def step(position: tuple, inventory: Inventory) -> tuple | None:
        old, new = inventory.pins('from', slots), inventory.pins('to', slots)
        here = dict(position)
        if not old or set(old) != set(new) or any(here.get(slot) != revision for slot, revision in old.items()):
            return None
        return tuple(sorted({**here, **new}.items()))

    # Breadth first from the baseline over the inventories.
    paths: dict[tuple, tuple[Inventory, ...]] = {tuple(sorted(baseline.items())): ()}
    frontier = [tuple(sorted(baseline.items()))]
    while frontier:
        nxt = []
        for position in frontier:
            for inventory in own:
                target = step(position, inventory)
                if target is not None and target not in paths:
                    paths[target] = paths[position] + (inventory,)
                    nxt.append(target)
        frontier = nxt
    end = tuple(sorted(current.items()))
    reached = end in paths
    binding = paths.get(end, ())
    pending = tuple(i for i in own if i not in binding and step(end, i) is not None)
    orphans = tuple(i for i in own if i not in binding and i not in pending)
    return Chain(build, current, binding, pending, orphans, reached)


def chains(scope: dict, builds: dict[str, dict[str, str]], inventories: list[Inventory],
           registry: list[dict]) -> dict[str, Chain]:
    """Each build's chain over its pinned slots, every pin a commit where the registry records one."""
    return {build: chain(build, build_pins(scope, build, scope['builds'][build]['baseline'], registry),
                         build_pins(scope, build, builds[build], registry), inventories)
            for build in builds if build in scope.get('builds', {})}


# --- upstream sources ----------------------------------------------------------------------------------------------

def cache_directory() -> Path:
    """The repository's dependency cache (`devnet.util.cache_dir`: `SCARAB_CACHE_DIR`, or the main checkout's
    `.cache`, which linked worktrees share), under `reference-inventory`."""
    from devnet.util import cache_dir
    return cache_dir() / 'reference-inventory'


class Sources:
    """The files of a repository at a revision, from GitHub's archive of that revision, cached on disk."""

    def __init__(self, cache: Path, fetch=None):
        self.cache = cache
        self.fetch = fetch or self.download
        self.trees: dict[tuple[str, str], dict[str, bytes]] = {}

    def download(self, repository: str, revision: str, target: Path) -> None:
        url = f'https://codeload.github.com/{repository}/tar.gz/{revision}'
        request = urllib.request.Request(url, headers={'User-Agent': 'scarab-reference-inventory'})
        target.parent.mkdir(parents=True, exist_ok=True)
        with tempfile.NamedTemporaryFile(dir=target.parent, delete=False) as handle:
            temporary = Path(handle.name)
            try:
                with urllib.request.urlopen(request, timeout=120) as response:
                    while chunk := response.read(1 << 20):
                        handle.write(chunk)
            except BaseException:
                temporary.unlink(missing_ok=True)
                raise
        temporary.replace(target)

    def tree(self, repository: str, revision: str, wanted) -> dict[str, bytes]:
        """Every file of `repository` at `revision` whose path `wanted` admits, by its path in the repository."""
        key = (repository, revision)
        if key not in self.trees:
            if not REVISION.fullmatch(revision):
                raise InventoryError(f'{repository}: {revision} is not a full commit: register the commit of the release '
                                     f'in {PINS}; a release name can move, a commit cannot')
            archive = self.cache / f'{repository.replace("/", "-")}-{revision}.tar.gz'
            if not archive.exists():
                self.fetch(repository, revision, archive)
            files: dict[str, bytes] = {}
            try:
                with tarfile.open(archive, 'r:gz') as tar:
                    for member in tar:
                        if not member.isfile():
                            continue
                        parts = member.name.split('/', 1)
                        if len(parts) < 2:
                            continue
                        handle = tar.extractfile(member)
                        if handle is not None:
                            files[parts[1]] = handle.read()
            except (tarfile.TarError, OSError, EOFError, gzip.BadGzipFile) as error:
                archive.unlink(missing_ok=True)
                raise InventoryError(f'{repository} at {revision}: unreadable archive: {error}') from error
            self.trees[key] = files
        return {path: data for path, data in self.trees[key].items() if wanted(path)}


def source_packages(text: str) -> dict[str, str]:
    """The `source-repository-package` stanzas of a `cabal.project`: each GitHub repository and its tag."""
    found: dict[str, str] = {}
    lines = text.split('\n')
    i = 0
    while i < len(lines):
        if lines[i].rstrip() == 'source-repository-package':
            block = []
            i += 1
            while i < len(lines) and (not lines[i].strip() or lines[i][0].isspace()):
                block.append(lines[i])
                i += 1
            fields = {}
            for line in block:
                match = re.match(r'\s+(location|tag)\s*:\s*(\S+)', line)
                if match:
                    fields[match.group(1)] = match.group(2)
            location = re.fullmatch(r'https://github\.com/([\w.-]+/[\w.-]+?)(?:\.git)?/?', fields.get('location', ''))
            if location is None or 'tag' not in fields:
                raise InventoryError(f'cabal.project: a source-repository-package without a GitHub location and tag')
            repository = location.group(1)
            if found.get(repository, fields['tag']) != fields['tag']:
                raise InventoryError(f'cabal.project: two revisions of {repository}')
            found[repository] = fields['tag']
        else:
            i += 1
    return found


# --- what Scarab's code cites ----------------------------------------------------------------------------------

CITING = '*/src/main/**/*.scala'
HEX_WORD = re.compile(r'(?<![0-9A-Za-z])([0-9a-f]{7,40})(?![0-9A-Za-z])')


def load_registry(root: Path = ROOT) -> list[dict]:
    try:
        return json.loads((root / PINS).read_text())['pins']
    except (OSError, ValueError, KeyError) as error:
        raise InventoryError(f'{PINS}: {error}') from error


def registered(registry: list[dict], repository: str) -> dict[str, str | None]:
    """The registered pins of a repository given as full commits, each with its version, if it has one."""
    return {p['revision']: p.get('version') for p in registry
            if p.get('repository') == repository and REVISION.fullmatch(p.get('revision') or '')}


def cited_revisions(root: Path, scope: dict, registry: list[dict]) -> dict[str, dict[str, list[str]]]:
    """The registered pins of each scoped repository that Scarab's main sources cite (a word of 7 to 40 hexadecimal
    digits that starts the pin's commit), with the files citing each. A commit that is not a registered pin (a
    commit cited as a reference, not as a pin) is not read."""
    pins = {repository: registered(registry, repository) for repository in scope['repositories']}
    found: dict[str, dict[str, set[str]]] = {}
    for path in sorted(root.glob(CITING)):
        words = set(HEX_WORD.findall(path.read_text(encoding='utf-8', errors='replace')))
        for repository, revisions in pins.items():
            for revision in revisions:
                if any(revision.startswith(word) for word in words):
                    found.setdefault(repository, {}).setdefault(revision, set()).add(str(path.relative_to(root)))
    return {r: {v: sorted(files) for v, files in revisions.items()} for r, revisions in found.items()}


QUALIFIED = re.compile(r'\b([a-z][a-z-]*[a-z])\b[\s`\'"(,]{1,8}(?:at\s+|commit\s+)?`?([0-9a-f]{7,40})(?![0-9A-Za-z])')
# A comment's continuation: the line break and the `*` or `//` that starts the next line of a Scaladoc or line comment.
CONTINUATION = re.compile(r'\n[ \t]*(?:\*(?!/)|//)[ \t]?')


def cited_commits(root: Path, scope: dict, registry: list[dict]) -> dict[str, dict[str, list[str]]]:
    """The commits of each scoped repository that Scarab's main sources cite by the repository's name
    (`ouroboros-consensus d8eb27ce8`, `cardano-ledger at 9df9f98c`) and that no registered pin starts with: each needs
    a decision of the scope (`citedCommits`), since code that cites a commit may mirror it."""
    names = {repository.split('/', 1)[1]: repository for repository in scope['repositories']}
    pins = {repository: registered(registry, repository) for repository in scope['repositories']}
    found: dict[str, dict[str, set[str]]] = {}
    for path in sorted(root.glob(CITING)):
        text = CONTINUATION.sub(' ', path.read_text(encoding='utf-8', errors='replace'))
        for match in QUALIFIED.finditer(text):
            repository = names.get(match.group(1))
            word = match.group(2)
            if repository is None or any(revision.startswith(word) for revision in pins[repository]):
                continue
            found.setdefault(repository, {}).setdefault(word, set()).add(str(path.relative_to(root)))
    return {r: {w: sorted(files) for w, files in words.items()} for r, words in found.items()}


def required_starts(scope: dict, build: str, cited: dict[str, dict[str, list[str]]]) -> dict[str, list[str]]:
    """Per slot, the revisions of the build's `lineage` (the earlier revisions of its line, oldest first) that Scarab's
    code cites: code that cites a revision mirrors it, so the list compares the new pin with each of them too."""
    spec = scope['builds'][build]
    starts = {}
    for slot, lineage in spec.get('lineage', {}).items():
        repository = spec['slots'][slot]['repository']
        found = [revision for revision in lineage if revision in cited.get(repository, {})]
        if found:
            starts[slot] = found
    return starts


def uncovered_starts(required: dict[str, list[str]], binding: tuple[Inventory, ...], name: str) -> dict[str, list[str]]:
    """The cited lineage revisions that no binding inventory of the chain (but the one named `name`, which is being
    made again) already compares from: an earlier re-pin's inventory lists what changed since them up to its pins,
    so a later one starts at its own old pins."""
    covered = {(slot, revision) for inventory in binding if inventory.name != name
               for slot, value in inventory.units.header.get('start', {}).items() for revision in value['revisions']}
    found = {slot: [r for r in revisions if (slot, r) not in covered] for slot, revisions in required.items()}
    return {slot: revisions for slot, revisions in found.items() if revisions}


# --- generation ------------------------------------------------------------------------------------------------

def file_digest(path: str, data: bytes) -> str:
    """A whole file's digest: a Haskell module's code without its comments (`haskell_definitions.normalized`, layout
    kept), any other file's bytes."""
    if path.endswith('.hs'):
        lexed = haskell_definitions.lex(data.decode('utf-8', errors='replace'))
        return haskell_definitions.digest(haskell_definitions.normalized(lexed, 0, len(lexed.code)))
    return hashlib.sha256(data).hexdigest()[:haskell_definitions.DIGEST_LENGTH]


def file_units(path: str, data: bytes) -> dict[str, tuple[str, int]]:
    """The units of a watched file by key: (digest, first line). A file that is not Haskell (a `.cabal` or CDDL file,
    a literate `.lhs` module, a golden) is one unit, `file`, of its bytes."""
    if not path.endswith('.hs'):
        return {'file': (file_digest(path, data), 1)}
    text = data.decode('utf-8', errors='replace')
    read = haskell_definitions.read(text)
    units = {u.key: (u.digest, u.line) for u in read.units}
    lines = text.split('\n')
    for number in read.unread:
        units[f'unread {" ".join(lines[number - 1].split())}'] = (
            haskell_definitions.digest(lines[number - 1].strip()), number)
    return units


def test_units(path: str, data: bytes) -> tuple[dict[str, tuple[str, int]], bool, str]:
    """The items a test file stands for, by key, whether it stands only as a whole, and the digest of its code that no
    test case accounts for: its test cases (`haskell_definitions.test_cases`) and its module; the whole file, `file`,
    when it is not Haskell or a registration in it cannot be resolved."""
    if not path.endswith('.hs'):
        return {'file': (file_digest(path, data), 1)}, True, ''
    read = haskell_definitions.read(data.decode('utf-8', errors='replace'))
    cases = haskell_definitions.test_cases(read)
    if cases.unresolved:
        return {'file': (file_digest(path, data), 1)}, True, ''
    units = {case.key: (case.digest, case.line) for case in cases.cases}
    units['module'] = next(((u.digest, u.line) for u in read.units if u.key == 'module'), ('', 1))
    return units, False, cases.rest


def compare_file(repository: str, path: str, old: bytes | None, new: bytes | None, test: bool) -> list[Item]:
    if old == new:
        return []
    if old is not None and new is not None and file_digest(path, old) == file_digest(path, new):
        return []
    kind = 'tests' if test else 'definitions'
    whole = Item(f'{repository}:{path}:file', kind,
                 'added' if old is None else 'removed' if new is None else 'changed',
                 file_digest(path, old) if old is not None else None,
                 file_digest(path, new) if new is not None else None, 1)
    rest_changed = False
    if not test:
        before = file_units(path, old) if old is not None else {}
        after = file_units(path, new) if new is not None else {}
    else:
        before, whole_before, rest_before = test_units(path, old) if old is not None else ({}, False, '')
        after, whole_after, rest_after = test_units(path, new) if new is not None else ({}, False, '')
        if whole_before or whole_after:
            return [whole]
        # an added or removed test module is an item of its whole text besides its cases: its cases alone would keep
        # their digests while the code that runs them (a spec's calls, its helpers) changed
        rest_changed = old is None or new is None or rest_before != rest_after
    items = []
    for key in sorted(before.keys() | after.keys()):
        b, a = before.get(key), after.get(key)
        if b is not None and a is not None and b[0] == a[0]:
            continue
        if test and key == 'module' and (old is None or new is None or (b is not None and a is not None)):
            continue
        change = 'added' if b is None else 'removed' if a is None else 'changed'
        items.append(Item(f'{repository}:{path}:{key}', kind, change, b[0] if b else None, a[0] if a else None,
                          (a or b)[1]))
    if rest_changed:
        # The file's code beyond its cases' registrations changed (a helper, a case the reader does not register,
        # the imports): no change of a case may hide it, so the file is an item too.
        items.append(whole)
    return sorted(items, key=lambda i: i.id)


def slot_filter(scope: dict, slot: dict):
    repository = scope['repositories'][slot['repository']]
    watch = repository.get('watch', [])
    only = slot.get('paths', [])
    exclude = slot.get('excludePaths', [])
    return lambda path: matches(watch, path) and (not only or matches(only, path)) and not matches(exclude, path)


def resolve_slots(scope: dict, build: str, pins: dict[str, str], sources: Sources) -> tuple[dict, dict[str, str]]:
    """Each slot of a build at `pins` (its pinned slots, as commits): {slot: {repository, revision}}; and the node's
    `cabal.project` packages. A slot of a repository the node pins in its `cabal.project` must have the node's
    revision: an inventory of other revisions than the node runs would inventory another build."""
    slots = scope['builds'][build]['slots']
    node = slots['node']['repository']
    project = sources.tree(node, pins['node'], lambda p: p == 'cabal.project').get('cabal.project')
    packages = source_packages(project.decode()) if project is not None else {}
    resolved = {}
    for name, slot in slots.items():
        if slot['from'] == 'cabal.project':
            revision = packages.get(slot['repository'])
            if revision is None:
                raise InventoryError(f'{build}: the node at {short(pins["node"])} pins no {slot["repository"]} in '
                                     'its cabal.project')
        else:
            revision = pins.get(name)
            if revision is None:
                raise InventoryError(f'{build}: no revision for the slot {name}')
        if slot['repository'] in packages and packages[slot['repository']] != revision:
            raise InventoryError(f'{build}: slot {name} is at {slot["repository"]} {short(revision)}, but the node at '
                                 f'{short(pins["node"])} pins {short(packages[slot["repository"]])} in its cabal.project')
        resolved[name] = {'repository': slot['repository'], 'revision': revision}
    check_floors(scope, build, resolved, sources)
    return resolved, packages


VERSION_LINE = re.compile(r'^version\s*:\s*([\d.]+)\s*$', re.MULTILINE | re.IGNORECASE)


def version_tuple(text: str) -> tuple[int, ...]:
    return tuple(int(part) for part in text.split('.') if part.isdigit())


def cabal_fields(text: str) -> str:
    """A `.cabal` file without its comments (Cabal comments are whole lines that start with `--`)."""
    return '\n'.join(line for line in text.split('\n') if not line.lstrip().startswith('--'))


def check_floors(scope: dict, build: str, resolved: dict, sources: Sources) -> None:
    """A slot with a `floor` (`{"slot", "file", "package", "versionFile"}`) must be a release at least the lower
    bound that the other slot's `.cabal` file puts on the package: the Plutus the ledger requires."""
    for name, slot in scope['builds'][build]['slots'].items():
        floor = slot.get('floor')
        if not floor:
            continue
        other = resolved[floor['slot']]
        cabal = sources.tree(other['repository'], other['revision'], lambda p: p == floor['file']).get(floor['file'])
        own = sources.tree(slot['repository'], resolved[name]['revision'],
                           lambda p: p == floor['versionFile']).get(floor['versionFile'])
        bounds = [version_tuple(b) for b in re.findall(re.escape(floor['package']) + r'\s*>=\s*([\d.]+)',
                                                       cabal_fields(cabal.decode() if cabal else ''))]
        version = VERSION_LINE.search(cabal_fields(own.decode() if own else ''))
        if not bounds or version is None:
            raise InventoryError(f'{build}: cannot read the {floor["package"]} bound in {floor["file"]} or the '
                                 f'version in {floor["versionFile"]}')
        if version_tuple(version.group(1)) < max(bounds):
            raise InventoryError(f'{build}: slot {name} is {floor["package"]} {version.group(1)}, below the '
                                 f'{".".join(map(str, max(bounds)))} that {floor["file"]} requires')


def generate_items(scope: dict, build: str, start: dict, new: dict, sources: Sources) -> tuple[Item, ...]:
    """The items of each slot: every unit whose code at the new revision differs from its code at one of the slot's
    start revisions. A unit is listed once, with its change from the old pin (the last start) when it has one, else
    from the first start it differs from."""
    slots = scope['builds'][build]['slots']
    items: dict[str, Item] = {}
    for name, slot in slots.items():
        repository = slot['repository']
        wanted = slot_filter(scope, slot)
        tests = scope['repositories'][repository].get('tests', [])
        after = None
        for revision in reversed(start[name]['revisions']):
            if revision == new[name]['revision']:
                continue
            after = after if after is not None else sources.tree(repository, new[name]['revision'], wanted)
            before = sources.tree(repository, revision, wanted)
            for path in sorted(before.keys() | after.keys()):
                for item in compare_file(repository, path, before.get(path), after.get(path), matches(tests, path)):
                    items.setdefault(item.id, item)
    return tuple(sorted(items.values(), key=lambda i: i.id))


def start_revisions(old: dict, starts: dict[str, list[str]] | None) -> dict:
    """Each slot's start revisions: the cited revisions of its lineage, oldest first, then its old pin."""
    return {slot: {'repository': value['repository'],
                   'revisions': list(dict.fromkeys([*(starts or {}).get(slot, []), value['revision']]))}
            for slot, value in old.items()}


def generate_units(scope: dict, build: str, old_pins: dict[str, str], new_pins: dict[str, str],
                   sources: Sources, starts: dict[str, list[str]] | None = None) -> Units:
    """The list from `old_pins` to `new_pins`, each slot's units compared from each of its start revisions (the
    revisions of the build's lineage that Scarab's code cites, `required_starts`, and the old pin)."""
    old, _ = resolve_slots(scope, build, old_pins, sources)
    new, packages = resolve_slots(scope, build, new_pins, sources)
    start = start_revisions(old, starts)
    items = generate_items(scope, build, start, new, sources)
    paths = {}
    for slot in scope['builds'][build]['slots'].values():
        for item in items:
            if item.repository == slot['repository'] and slot_filter(scope, slot)(item.file):
                paths.setdefault(item.id, 0)
                paths[item.id] += 1
    if any(count > 1 for count in paths.values()):
        raise InventoryError(f'{build}: two slots list the same item: their paths overlap')
    header = {'schema': UNITS_SCHEMA, 'build': build, 'from': old, 'start': start, 'to': new,
              'dependencies': [{'repository': r, 'revision': v} for r, v in sorted(packages.items())],
              'scope': scope_digest(scope, build),
              'reader': READER, 'items': len(items)}
    header['digest'] = items_digest(Units(header, items))
    return Units(header, items)


def parse_pins(text: str | None, slots: tuple[str, ...] = BUILD_SLOTS) -> dict[str, str]:
    if not text:
        return {}
    pins = {}
    for part in text.split(','):
        slot, _, revision = part.partition('=')
        if slot not in slots or not revision:
            raise InventoryError(f'not SLOT=REVISION with a slot of {", ".join(slots)}: {part}')
        pins[slot] = revision
    return pins


def generate(args: argparse.Namespace) -> int:
    scope = load_scope()
    builds = reference_builds()
    registry = load_registry()
    if args.build not in scope.get('builds', {}) or args.build not in builds:
        raise InventoryError(f'{args.build}: not a build of both {SCOPE} and {REFERENCE_BUILD}')
    inventories = load_inventories()
    found = chains(scope, {args.build: builds[args.build]}, inventories, registry)[args.build]
    if not found.reached:
        raise InventoryError(f'{args.build}: the pins in force are not reached from the baseline; generate the '
                             'missing inventory with --from and --to first')
    slots = pinned_slots(scope, args.build)
    old = {**found.current, **parse_pins(args.from_pins, slots)}
    new = {**found.current, **parse_pins(args.to_pins, slots)}
    old = {slot: commit(registry, scope['builds'][args.build]['slots'][slot]['repository'], v) for slot, v in old.items()}
    new = {slot: commit(registry, scope['builds'][args.build]['slots'][slot]['repository'], v) for slot, v in new.items()}
    if old == new:
        raise InventoryError(f'{args.build}: the old and new pins are the same; name the new ones with --to')
    sources = Sources(Path(args.cache) if args.cache else cache_directory())
    name = inventory_name(args.build, old, new)
    starts = uncovered_starts(required_starts(scope, args.build, cited_revisions(ROOT, scope, registry)),
                              found.binding, name)
    units = generate_units(scope, args.build, old, new, sources, starts)
    carry = load_inventory_files(Path(args.carry)) if args.carry else None
    kept, carried, dropped = write_inventory(ROOT / DIRECTORY, name, units, carry)
    print(f'{name}: {len(units.items)} items ({sum(i.list == "tests" for i in units.items)} tests); '
          f'{kept} decisions kept, {carried} carried, {len(dropped)} dropped because their item is gone')
    for key in dropped:
        print(f'  dropped: {key}')
    return 0


def write_inventory(directory: Path, name: str, units: Units,
                    carry: Inventory | None = None) -> tuple[int, int, list[str]]:
    """Write a generated list and its decisions file: the decisions it had for items still listed with the change and
    new digest they had, and with `carry` those of another inventory for items whose change and new digest are the
    same there. (kept, carried, dropped)"""
    directory.mkdir(parents=True, exist_ok=True)
    units_path = directory / f'{name}.units.jsonl'
    decisions_path = directory / f'{name}.json'
    document = (json.loads(decisions_path.read_text()) if decisions_path.exists()
                else {'schema': DECISIONS_SCHEMA, 'build': units.header['build'], 'decisions': {}})
    # the list being replaced: a decision stays only for an item whose change and new digest are the same in both,
    # and only a re-cut of the same re-pin (the same old pins) replaces it
    existing = parse_units(units_path.read_text(), units_path.name) if units_path.exists() else None
    before, after = (existing.header.get('from', {}) if existing is not None else {}), units.header.get('from', {})
    if any(before[slot] != after[slot] for slot in before.keys() & after.keys()):
        raise InventoryError(f'{units_path.name}: holds the re-pin from other pins; a re-pin never replaces another\'s '
                             'inventory (a slot both lists hold starts elsewhere; a slot newly watched is no move)')
    replaced = {i.id: i for i in existing.items} if existing is not None else {}
    ids = {i.id: i for i in units.items}
    dropped = sorted(k for k in document['decisions']
                     if k not in ids or (k in replaced and (replaced[k].change, replaced[k].after)
                                         != (ids[k].change, ids[k].after)))
    for key in dropped:
        del document['decisions'][key]
    kept = len(document['decisions'])
    # three writes, each whole or not at all, each leaving the pair consistent if the next never happens: the pruned
    # decisions (valid for the old list and the new), then the new list, then the decisions carried for the new list
    write_whole(decisions_path, decisions_text(document))
    write_whole(units_path, units.text())
    carried = 0
    if carry is not None:
        previous = {i.id: i for i in carry.units.items}
        for id_, decision in carry.document.get('decisions', {}).items():
            item, prior = ids.get(id_), previous.get(id_)
            if item is not None and prior is not None and (prior.change, prior.after) == (item.change, item.after) \
                    and id_ not in document['decisions']:
                document['decisions'][id_] = decision
                carried += 1
        write_whole(decisions_path, decisions_text(document))
    return kept, carried, dropped


def write_whole(path: Path, text: str) -> None:
    """`path` holds `text` or what it held before, never a part: the text goes to a sibling file first, which then
    replaces it, with the permissions `path` had (a new file's, by the umask, when there was none). The sibling
    never outlives the call."""
    mode = path.stat().st_mode & 0o7777 if path.exists() else 0o666 & ~current_umask()
    descriptor, part = tempfile.mkstemp(dir=path.parent, prefix=f'.{path.name}.')
    try:
        with os.fdopen(descriptor, 'w') as stream:
            stream.write(text)
        os.chmod(part, mode)
        os.replace(part, path)
    finally:
        Path(part).unlink(missing_ok=True)


def current_umask() -> int:
    mask = os.umask(0)
    os.umask(mask)
    return mask


def load_inventory_files(path: Path) -> Inventory:
    name = path.name.removesuffix('.units.jsonl').removesuffix('.json')
    directory = path.parent
    units = parse_units((directory / f'{name}.units.jsonl').read_text(), f'{name}.units.jsonl')
    text = (directory / f'{name}.json').read_text()
    return Inventory(name, units, json.loads(text), text)


# --- verify --------------------------------------------------------------------------------------------------------

def changed_since(revision: str) -> list[str] | None:
    done = subprocess.run(['git', 'diff', '--no-renames', '--name-only', '-z', revision, 'HEAD', '--'],
                          cwd=ROOT, capture_output=True, check=False)
    if done.returncode != 0:
        return None
    return [p for p in done.stdout.decode('utf-8', errors='replace').split('\0') if p]


def verify(args: argparse.Namespace) -> int:
    changed: list[str] | None = None
    if args.changed_since:
        changed = changed_since(args.changed_since)
        if changed is not None and not any(p.startswith(DIRECTORY + '/') or p in SOURCE_FILES for p in changed):
            print(f'reference inventory: nothing it reads changed since {args.changed_since}; not verified')
            return 0
    scope = load_scope()
    builds = reference_builds()
    registry = load_registry()
    inventories = load_inventories()
    sources = Sources(Path(args.cache) if args.cache else cache_directory())
    edited = {p.removeprefix(DIRECTORY + '/').removesuffix('.units.jsonl') for p in changed or ()
              if p.startswith(DIRECTORY + '/') and p.endswith('.units.jsonl')}
    failed = 0
    for build, found in chains(scope, builds, inventories, registry).items():
        slots = pinned_slots(scope, build)
        selected = found.binding[-1:] + found.pending + tuple(i for i in found.binding[:-1] if i.name in edited)
        for inventory in selected:
            header = inventory.units.header
            old = inventory.pins('from', slots)
            new = inventory.pins('to', slots)
            starts = {slot: value['revisions'][:-1] for slot, value in header.get('start', {}).items()}
            regenerated = generate_units(scope, build, old, new, sources, starts)
            if regenerated.text() != inventory.units.text():
                failed += 1
                ours = {i.id: i for i in inventory.units.items}
                theirs = {i.id: i for i in regenerated.items}
                missing = sorted(theirs.keys() - ours.keys())
                extra = sorted(ours.keys() - theirs.keys())
                print(f'{inventory.name}: differs from the list regenerated from upstream: '
                      f'{len(missing)} items missing, {len(extra)} not upstream, header '
                      f'{"differs" if regenerated.header != header else "same"}')
                for id_ in (missing + extra)[:20]:
                    print(f'  {id_}')
            else:
                print(f'{inventory.name}: {len(inventory.units.items)} items, as regenerated from upstream')
    return 1 if failed else 0


# --- watch ---------------------------------------------------------------------------------------------------------

def branch_head(repository: str, branch: str) -> str:
    done = subprocess.run(['git', 'ls-remote', f'https://github.com/{repository}.git', f'refs/heads/{branch}'],
                          capture_output=True, text=True, check=False, timeout=120)
    heads = [line.split('\t')[0] for line in done.stdout.splitlines() if line.endswith(f'refs/heads/{branch}')]
    if done.returncode != 0 or len(heads) != 1 or not REVISION.fullmatch(heads[0]):
        raise InventoryError(f'{repository}: no head for branch {branch}')
    return heads[0]


def ruled(scope: dict, item: Item) -> dict | None:
    """The first rule whose globs match the item's file and whose `except` globs do not."""
    for rule in scope['repositories'][item.repository].get('rules', []):
        if matches(rule['globs'], item.file) and not matches(rule.get('except', []), item.file):
            return rule
    return None


def watch_items(scope: dict, build: str, newest: dict, sources: Sources, heads: dict) -> list[Item]:
    slots = scope['builds'][build]['slots']
    head_slots = {name: {'repository': s['repository'], 'revision': heads[name]} for name, s in slots.items()}
    items = generate_items(scope, build, start_revisions(newest, None), head_slots, sources)
    return [i for i in items if ruled(scope, i) is None]


def watch_report(results: list[dict]) -> str:
    lines = [WATCH_MARKER, '', 'Upstream changes on the branches each reference build tracks, past its newest pins, that '
             'no module rule of `docs/data/reference-inventory/scope.json` decides. Written by the scheduled '
             '`reference-watch` workflow (`scripts/reference_inventory.py watch`); updated in place, never commented. '
             'These are leads for the next re-pin: its inventory decides each one.', '']
    total = sum(len(r['items']) for r in results)
    for result in results:
        lines.append(f'## {result["build"]}')
        lines.append('')
        lines.append('| Slot | Repository | From | Branch | Head | Unclassified |')
        lines.append('|---|---|---|---|---|---|')
        for slot in result['slots']:
            lines.append(f'| {slot["slot"]} | `{slot["repository"]}` | `{short(slot["from"])}` | `{slot["branch"]}` '
                         f'| `{short(slot["head"])}` | {slot["count"]} |')
        lines.append('')
    if total == 0:
        lines.append('Nothing unclassified.')
        return '\n'.join(lines) + '\n'
    lines.append('### Items')
    lines.append('')
    shown = 0
    for result in results:
        by_file: dict[str, list[Item]] = {}
        for item in result['items']:
            by_file.setdefault(f'{item.repository}:{item.file}', []).append(item)
        for path, items in by_file.items():
            entry = [f'- `{path}`'] + [f'  - {i.change} ({i.list}): `{i.key[:120]}`' for i in items[:40]]
            if len(items) > 40:
                entry.append(f'  - and {len(items) - 40} more')
            if sum(len(line) + 1 for line in lines + entry) > WATCH_BODY_LIMIT:
                lines.append('')
                lines.append(f'The list stops here ({shown} of {total} items); the workflow run\'s artifact holds '
                             'all of them.')
                return '\n'.join(lines) + '\n'
            lines.extend(entry)
            shown += len(items)
    return '\n'.join(lines) + '\n'


def gh(arguments: list[str], text: str | None = None) -> str:
    done = subprocess.run(['gh', *arguments], input=text, capture_output=True, text=True, check=False)
    if done.returncode != 0:
        raise InventoryError(f'gh {" ".join(arguments[:2])}: {done.stderr.strip()}')
    return done.stdout


def apply_watch(scope: dict, body: str, count: int, run=gh) -> str:
    """Create, update, reopen or close the one watch issue: found by its title and marker among the issues the
    workflow's token created."""
    pages = json.loads(run(['api', '--paginate', '--slurp',
                            f'repos/{REPOSITORY}/issues?state=all&creator=github-actions%5Bbot%5D&per_page=100']))
    issues = [i for page in pages for i in page
              if i.get('title') == WATCH_TITLE and WATCH_MARKER in (i.get('body') or '') and 'pull_request' not in i]
    issue = max(issues, key=lambda i: i['number']) if issues else None
    settings = scope.get('watch', {})
    if issue is None:
        if count == 0:
            return 'nothing unclassified, and no watch issue: none created'
        arguments = ['issue', 'create', '--repo', REPOSITORY, '--title', WATCH_TITLE, '--body-file', '-']
        for label in settings.get('labels', []):
            arguments += ['--label', label]
        if settings.get('milestone'):
            arguments += ['--milestone', settings['milestone']]
        return 'created ' + run(arguments, body).strip()
    number = str(issue['number'])
    if issue.get('body') != body:
        run(['issue', 'edit', number, '--repo', REPOSITORY, '--body-file', '-'], body)
    if count and issue['state'] == 'closed':
        run(['issue', 'reopen', number, '--repo', REPOSITORY])
        return f'reopened and updated #{number}'
    if not count and issue['state'] == 'open':
        run(['issue', 'close', number, '--repo', REPOSITORY])
        return f'updated and closed #{number}'
    return f'updated #{number}'


def watch(args: argparse.Namespace) -> int:
    scope = load_scope()
    builds = reference_builds()
    registry = load_registry()
    inventories = load_inventories()
    sources = Sources(Path(args.cache) if args.cache else cache_directory())
    results = []
    for build, found in chains(scope, builds, inventories, registry).items():
        tracked = scope['builds'][build].get('track', {})
        if not tracked:
            continue
        newest = found.pending[-1] if found.pending else (found.binding[-1] if found.binding else None)
        if newest is not None:
            pins = newest.units.header['to']
        else:
            pins, _ = resolve_slots(scope, build, found.current, sources)
        heads = {slot: (branch_head(scope['builds'][build]['slots'][slot]['repository'], branch)
                        if (branch := tracked.get(slot)) else pins[slot]['revision'])
                 for slot in scope['builds'][build]['slots']}
        items = watch_items(scope, build, pins, sources, heads)
        result = {'build': build, 'items': items, 'slots': [
            {'slot': slot, 'repository': pins[slot]['repository'], 'from': pins[slot]['revision'],
             'branch': tracked.get(slot, '(pinned)'), 'head': heads[slot],
             'count': sum(1 for i in items if i.repository == pins[slot]['repository']
                          and slot_filter(scope, scope['builds'][build]['slots'][slot])(i.file))}
            for slot in scope['builds'][build]['slots']]}
        results.append(result)
    body = watch_report(results)
    count = sum(len(r['items']) for r in results)
    if args.output:
        Path(args.output).write_text(json.dumps(
            [{'build': r['build'], 'slots': r['slots'], 'items': [{'id': i.id, 'list': i.list, 'unit': i.record()} for i in r['items']]}
             for r in results], indent=1) + '\n')
    if args.summary:
        Path(args.summary).write_text(body)
    print(f'{count} unclassified upstream items')
    if args.apply:
        print(apply_watch(scope, body, count))
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest='command', required=True)
    one = commands.add_parser('generate')
    one.add_argument('build')
    one.add_argument('--from', dest='from_pins')
    one.add_argument('--to', dest='to_pins')
    one.add_argument('--carry')
    one.add_argument('--cache')
    two = commands.add_parser('verify')
    two.add_argument('--changed-since')
    two.add_argument('--cache')
    three = commands.add_parser('watch')
    three.add_argument('--output')
    three.add_argument('--summary')
    three.add_argument('--apply', action='store_true')
    three.add_argument('--cache')
    args = parser.parse_args(argv)
    try:
        return {'generate': generate, 'verify': verify, 'watch': watch}[args.command](args)
    except InventoryError as error:
        print(f'reference inventory: {error}', file=sys.stderr)
        return 1


if __name__ == '__main__':
    raise SystemExit(main())
