#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Reference verdicts of cardano-config's resolution for #1002 and #1979, read from cardano-node 11.2.4 and 12.0.0.

Every case is one configuration file and a command line, run through `cardano-node config resolve` of a release
binary (`--release`, 11.2 by default): 11.2.4, which links cardano-config 2.2.3 (6ab54503), or 12.0.0, which links
5.0.0 (a0a47d43). `resolve` reads the file as the node reads an
envelope (`parseConfigurationFiles`), prints its warnings, resolves it against the role's defaults and the
command line (`resolveConfiguration`), prints resolution's warnings and then the resolved configuration as YAML
(`nodeConfigurationToJSON`, keys sorted, unset values left out), and, for a file the node's own parser can read,
whether the two parsers agree. The record keeps the exit status, the lines on standard error, the resolved
configuration read back from its YAML (`resolved`, or `null`) and the lines after it (`report`).

The cases are:
  - every configuration document under cardano-config's `test/examples`, in that directory (beside the genesis,
    injection and tracing files they name), as a relay and as a block producer;
  - the release's `configuration/cardano` configurations, in that directory, likewise;
  - the repository's flat configurations, in their own directories, likewise;
  - `all-sections.json` with command-line overrides;
  - `all-sections.json` with one property of one section replaced by a value of another shape, for every
    property of the pinned schema; these record the change (`mutation`) rather than the document, and keep only
    the property's section of a resolved configuration (for 12.0.0, the properties whose schema differs from
    2.2.3's: the others are read as they were);
  - `all-sections.json` with edits (`edits`, each a path from the document's root and the value set there) and,
    for some, files of their own beside it (`files`, name and text): each section and `HermodTracing` as a value
    that is not an object; tracing as a file that is missing and as a malformed object; genesis hashes in upper
    case, of the wrong length and wrong; genesis files that are missing, malformed or lack a field, Byron's with
    the other `RequiresNetworkMagic`, and the experimental genesis with the flag off and on
    (for 12.0.0 a Dijkstra genesis like the other eras'), and for 12.0.0 the settings 5.0.0 added;
  - a peel of `all-sections.json`: every property of the schema set to `[1]`, then, run after run, the property
    the refusal names restored (or every bad property of its section when the refusal names none), until the
    document resolves; the steps pin the order in which the reader reports properties and sections.

A block producer is given credential files that do not exist: resolution reads none, it only tells the role
from whether any is named (`roleFromCredentials`).

  run.py            offline: the corpus has its recorded digest and the named files are unchanged
  run.py --replay   run the image and compare every verdict with the fixture
  run.py --record   run the image and rewrite the fixture and its provenance

Each release has a fixture of its own.
"""
import argparse
import concurrent.futures
import copy
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path
from typing import NamedTuple

ROOT = Path(__file__).resolve().parents[3]
BINARY = "/opt/reference/bin/cardano-node"
REFERENCE = ROOT / ".workspace/reference"
DOCKER_RUN = ["docker", "run", "--rm", "--network", "none", "--read-only", "--pull=never"]
IMAGE_ID = re.compile(r"sha256:[0-9a-f]{64}")
WORKERS = 4


class Release(NamedTuple):
    """A cardano-node release whose cardano-config is recorded, and where its record is kept."""

    node: str
    node_revision: str
    config: str
    config_revision: str
    fixture: str

    @property
    def image(self):
        return f"cardano-reference-{self.node}:local"


RELEASES = {
    "11.2": Release(
        "11.2.4", "206291115de9cc2c6661827e60748468062f421b", "2.2.3.0", "6ab54503e3ca6912cddb746185053b530b491a11",
        "cardano-config-resolve",
    ),
    "12.0": Release(
        "12.0.0", "d9ee5c7aae585c611c1f16111da100955451b998", "5.0.0.0", "a0a47d43040c79d587846e0ff6a17d529e1245c8",
        "cardano-config-resolve-12.0",
    ),
}


def select(release):
    """Take `release`'s pins, image and fixture for the run."""
    global RELEASE, FIXTURE, CASES_FILE, PROVENANCE, IMAGE, NODE_REVISION, CONFIG_REVISION
    RELEASE = RELEASES[release]
    FIXTURE = ROOT / "fixtures/reference" / RELEASE.fixture
    CASES_FILE = FIXTURE / "cases.jsonl"
    PROVENANCE = FIXTURE / "provenance.json"
    IMAGE = RELEASE.image
    NODE_REVISION = RELEASE.node_revision
    CONFIG_REVISION = RELEASE.config_revision


select("11.2")

PRODUCER = [
    "--shelley-kes-key", "/nonexistent/kes.skey",
    "--shelley-vrf-key", "/nonexistent/vrf.skey",
    "--shelley-operational-certificate", "/nonexistent/node.cert",
]
ROLES = {"relay": [], "producer": PRODUCER}

REPOSITORY_FILES = [
    "fixtures/mainnet/genesis/config.json",
    "fixtures/preprod/genesis/config.json",
    "fixtures/preview/genesis/config.json",
    "fixtures/dijkstra-devnet/genesis/config.json",
    "fixtures/leios/testnet/config/config.json",
]

NODE_CONFIGS = ["mainnet-config.json", "testnet-template-config.json"]

# cardano-config's test/examples that are not configuration documents.
NOT_CONFIGURATIONS = {
    "dijkstra-genesis.json",
    "injection-conflict-shelley-genesis.json",
    "injection-mainnet-shelley-genesis.json",
    "injection-missing-shelley-genesis.json",
    "mainnet-alonzo-genesis.json",
    "mainnet-byron-genesis.json",
    "mainnet-conway-genesis.json",
    "mainnet-shelley-genesis.json",
    "tracing-sub.json",
}

OVERRIDES = {
    "socket-path": ["--socket-path", "/run/override.socket"],
    "database-path": ["--database-path", "/var/override-db"],
    "split-database-path": ["--immutable-database-path", "/var/imm", "--volatile-database-path", "/var/vol"],
    "volatile-database-path-only": ["--volatile-database-path", "/var/vol"],
    "start-as-non-producing-node": ["--start-as-non-producing-node"],
    "grpc-enable": ["--grpc-enable"],
    "grpc-socket-path": ["--grpc-socket-path", "/run/override-rpc.sock"],
    "grpc-listen-port": ["--grpc-listen-port", "9443"],
    "grpc-listen-address-and-port": ["--grpc-listen-address", "127.0.0.1", "--grpc-listen-port", "9443"],
    "producer-non-producing": PRODUCER + ["--start-as-non-producing-node"],
}

# Values of another shape, for each property in turn.
MUTATIONS = {
    "string": "x",
    "negative": -1,
    "fraction": 1.5,
    "object": {},
    "array": [],
    "bool": True,
    "null": None,
    "word64-overflow": 18446744073709551616,
}


def die(message):
    print(message, file=sys.stderr)
    sys.exit(1)


def git_show(repo, revision, path):
    return subprocess.run(
        ["git", "-C", str(repo), "show", f"{revision}:{path}"], capture_output=True, check=True
    ).stdout


def git_files(repo, revision, prefix):
    return subprocess.run(
        ["git", "-C", str(repo), "ls-tree", "-r", "--name-only", revision, prefix],
        capture_output=True, text=True, check=True,
    ).stdout.split()


def export(repo, revision, prefix, target):
    """The files under `prefix` at `revision`, written below `target` without the prefix."""
    for path in git_files(repo, revision, prefix):
        out = target / Path(path).relative_to(prefix)
        out.parent.mkdir(parents=True, exist_ok=True)
        out.write_bytes(git_show(repo, revision, path))


# A reader of the YAML `Data.Yaml.Pretty` writes: block mappings indented by two, block sequences at their
# key's indentation, `{}` and `[]`, and scalars that are plain or single-quoted. Every line must match one of
# these forms, so anything else stops the recording rather than being read loosely.
LINE = re.compile(r"^(?P<indent> *)(?:(?P<dash>- )?)(?P<rest>.*)$")
PLAIN_NUMBER = re.compile(r"^-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][-+]?[0-9]+)?$")


def scalar(text):
    if text == "{}":
        return {}
    if text == "[]":
        return []
    if text.startswith("'"):
        if not text.endswith("'") or len(text) < 2:
            raise ValueError(f"unterminated quoted scalar: {text!r}")
        return text[1:-1].replace("''", "'")
    if text.startswith('"'):
        return json.loads(text)
    if text in ("true", "false"):
        return text == "true"
    if text == "null":
        return None
    if PLAIN_NUMBER.match(text):
        return int(text) if re.fullmatch(r"-?[0-9]+", text) else float(text)
    if text[:1] in "&*!|>%@`#,[]{}" or ": " in text or text.endswith(":") or " #" in text:
        raise ValueError(f"not a plain scalar: {text!r}")
    return text


def key_of(text):
    if text.startswith("'"):
        end = 1
        while True:
            end = text.index("'", end)
            if text[end + 1:end + 2] == "'":
                end += 2
                continue
            break
        return text[1:end].replace("''", "'"), text[end + 1:]
    m = re.match(r"^([^:' ][^:]*?):(.*)$", text)
    if not m:
        raise ValueError(f"not a key: {text!r}")
    return m.group(1), ":" + m.group(2)


def read_yaml(text):
    lines = [line for line in text.split("\n") if line != ""]
    pos = 0

    def block(indent):
        nonlocal pos
        first = LINE.match(lines[pos])
        if len(first.group("indent")) != indent:
            raise ValueError(f"line {pos + 1}: indentation")
        if first.group("dash"):
            items = []
            while pos < len(lines):
                m = LINE.match(lines[pos])
                if len(m.group("indent")) != indent or not m.group("dash"):
                    break
                rest = m.group("rest")
                pos += 1
                if rest == "":
                    items.append(block(indent + 2))
                elif re.match(r"^('[^']*'|[^:' ]+):( |$)", rest):
                    raise ValueError(f"line {pos}: a mapping in a sequence item")
                else:
                    items.append(scalar(rest))
            return items
        mapping = {}
        while pos < len(lines):
            m = LINE.match(lines[pos])
            if len(m.group("indent")) != indent or m.group("dash"):
                break
            key, after = key_of(m.group("rest"))
            if key in mapping:
                raise ValueError(f"line {pos + 1}: repeated key {key!r}")
            pos += 1
            if after == ":":
                nxt = LINE.match(lines[pos]) if pos < len(lines) else None
                if nxt and nxt.group("dash") and len(nxt.group("indent")) == indent:
                    mapping[key] = block(indent)
                else:
                    mapping[key] = block(indent + 2)
            elif after.startswith(": "):
                mapping[key] = scalar(after[2:])
            else:
                raise ValueError(f"line {pos}: {lines[pos - 1]!r}")
        return mapping

    value = block(0)
    if pos != len(lines):
        raise ValueError(f"line {pos + 1} not read: {lines[pos]!r}")
    return value


SHAPES = {"number": 5, "string": "x", "array": [], "bool": True, "null": None}
SECTIONS_12_0 = ["Peras", "Leios"]
SECTIONS = ["Storage", "Consensus", "Protocol", "Network", "LocalConnections", "Mempool", "Testing", "HermodTracing"]
ERAS = {"Byron": "Protocol", "Shelley": "Protocol", "Alonzo": "Protocol", "Conway": "Protocol"}
ZERO_HASH = "0" * 64
PEEL_VALUE = [1]
PEEL_KEY = re.compile(r"^  Error in \$(?:\.(?P<key>[A-Za-z0-9]+))?")
PEEL_SECTION = re.compile(r'^Error parsing the cardano-node configuration \(section "(?P<section>[A-Za-z]+)"\)')


def blake2b_256(data):
    return hashlib.blake2b(data, digest_size=32).hexdigest()


def edited_cases():
    """(name, edits, files): `all-sections.json` with `edits`, and `files` written beside it."""
    out = []
    release_12_0 = RELEASE.node == "12.0.0"
    for section in SECTIONS + (SECTIONS_12_0 if release_12_0 else []):
        for shape, value in SHAPES.items():
            out.append((f"edit/section-shape/{section}/{shape}", [(["Configuration", section], value)], {}))
    tracing = ["Configuration", "HermodTracing"]
    out.append(("edit/tracing/missing-file", [(tracing, "no-such-tracing.json")], {}))
    out.append(("edit/tracing/file", [(tracing, "tracing-sub.json")], {}))
    out.append(("edit/tracing/options-number", [(tracing, {"Options": 5})], {}))
    out.append(("edit/tracing/bad-severity", [(tracing, {"Options": {"": {"severity": "Bogus"}}})], {}))
    protocol = ["Configuration", "Protocol"]
    shelley_hash = "1a3be38bcbb7911969283716ad7aa550250226b76a61fc51cc9a9a35d9276d81"
    byron_hash = "5f20df933584822601f9e3f8c024eb5eb252fe8cefb24d1317dc3d432e940ebb"
    out.append(("edit/hash/upper-case", [(protocol + ["ShelleyGenesisHash"], shelley_hash.upper()),
                                         (protocol + ["ByronGenesisHash"], byron_hash.upper())], {}))
    out.append(("edit/hash/short", [(protocol + ["ShelleyGenesisHash"], shelley_hash[:62])], {}))
    out.append(("edit/hash/odd-length", [(protocol + ["ShelleyGenesisHash"], shelley_hash[:63])], {}))
    out.append(("edit/hash/not-hex", [(protocol + ["ShelleyGenesisHash"], "g" + shelley_hash[1:])], {}))
    malformed, empty = "{", "{}\n"
    for era in [*ERAS, "Dijkstra"] if release_12_0 else ERAS:
        file_key, hash_key = protocol + [f"{era}GenesisFile"], protocol + [f"{era}GenesisHash"]
        out.append((f"edit/genesis/{era}/wrong-hash", [(hash_key, ZERO_HASH)], {}))
        out.append((f"edit/genesis/{era}/missing-file", [(file_key, "no-such-genesis.json")], {}))
        out.append((f"edit/genesis/{era}/malformed", [(file_key, "malformed-genesis.json"),
                                                     (hash_key, blake2b_256(malformed.encode()))],
                    {"malformed-genesis.json": malformed}))
        out.append((f"edit/genesis/{era}/empty-object", [(file_key, "empty-genesis.json"),
                                                        (hash_key, blake2b_256(empty.encode()))],
                    {"empty-genesis.json": empty}))
    out.append(("edit/genesis/Byron/requires-magic", [(protocol + ["RequiresNetworkMagic"], "RequiresMagic")], {}))
    if release_12_0:
        return out + edited_cases_12_0()
    testing = ["Configuration", "Testing"]
    out.append(("edit/genesis/Dijkstra/flag-off-missing-file",
                [(testing + ["ExperimentalHardForksEnabled"], False), (testing + ["DijkstraGenesisFile"], "no-such-genesis.json")], {}))
    out.append(("edit/genesis/Dijkstra/missing-file", [(testing + ["DijkstraGenesisFile"], "no-such-genesis.json")], {}))
    out.append(("edit/genesis/Dijkstra/wrong-hash", [(testing + ["DijkstraGenesisHash"], ZERO_HASH)], {}))
    out.append(("edit/genesis/Dijkstra/malformed", [(testing + ["DijkstraGenesisFile"], "malformed-genesis.json"),
                                                   (testing + ["DijkstraGenesisHash"], blake2b_256(malformed.encode()))],
                {"malformed-genesis.json": malformed}))
    out.append(("edit/genesis/Dijkstra/empty-object", [(testing + ["DijkstraGenesisFile"], "empty-genesis.json"),
                                                      (testing + ["DijkstraGenesisHash"], blake2b_256(empty.encode()))],
                {"empty-genesis.json": empty}))
    return out


def edited_cases_12_0():
    """What cardano-config 5.0.0 reads and 2.2.3 does not, beyond the shapes the mutations give."""
    logic = ["Configuration", "Network", "TxSubmissionLogic"]
    limits = ["Configuration", "Leios", "AnnouncementAgeLimits"]
    values = {
        "logic/v1": (logic, "V1"),
        "logic/v2-defaults": (logic, {"V2": {}}),
        "logic/v2-both": (logic, {"V2": {"MaxUnacknowledgedTxIds": 7, "MaxTxIdsToRequest": 65535}}),
        "logic/v2-zero": (logic, {"V2": {"MaxUnacknowledgedTxIds": 0}}),
        "logic/v2-above": (logic, {"V2": {"MaxTxIdsToRequest": 65536}}),
        "logic/v2-fraction": (logic, {"V2": {"MaxTxIdsToRequest": 1.5}}),
        "logic/v2-number": (logic, {"V2": 1}),
        "logic/v2-string": (logic, "V2"),
        "logic/old-value": (logic, "TxSubmissionLogicV2"),
        "limits/both": (limits, {"Send": 0, "Receive": 0.5}),
        "limits/equal": (limits, {"Send": 60, "Receive": 60}),
        "limits/below": (limits, {"Send": 60.25, "Receive": 1e-3}),
        "limits/negative": (limits, {"Send": -1, "Receive": 1}),
        "limits/negative-fraction": (limits, {"Send": 0, "Receive": -0.5}),
        "limits/send-alone": (limits, {"Send": 1}),
        "limits/receive-alone": (limits, {"Receive": 1}),
        "limits/below-a-picosecond": (limits, {"Send": 0, "Receive": 1e-13}),
        "peras/on": (["Configuration", "Peras", "PerasEnabled"], True),
        "forging/off": (["Configuration", "Consensus", "PreparedForging"], False),
        "testing/hard-forks-on": (["Configuration", "Testing", "ExperimentalHardForksEnabled"], True),
        "testing/dijkstra-genesis": (["Configuration", "Testing", "DijkstraGenesisFile"], "no-such-genesis.json"),
    }
    return [(f"edit/12.0/{name}", [edit], {}) for name, edit in values.items()]


def apply_edits(document, edits):
    doc = copy.deepcopy(document)
    for path, value in edits:
        target = doc
        for key in path[:-1]:
            target = target.setdefault(key, {})
        target[path[-1]] = value
    return doc


def edited_verdict(work, base, name, edits, files):
    """Run `base` with `edits` in a directory of its own: the examples, the edited file and `files`."""
    with tempfile.TemporaryDirectory(prefix="cardano-config-edit-") as scratch:
        directory = Path(scratch) / "w"
        shutil.copytree(work["examples"], directory)
        os.chmod(directory, 0o755)
        for file, text in files.items():
            (directory / file).write_text(text)
        (directory / "edited.json").write_text(json.dumps(apply_edits(base, edits), indent=2) + "\n")
        case = {"name": name, "source": "this exporter, from all-sections.json", "config": "edited.json", "args": [],
                "edits": [{"path": path, "value": value} for path, value in edits]}
        if files:
            case["files"] = files
        case.update(resolve(directory, "edited.json", []))
        return case


def peel(work, base):
    """The peel of `base`: every schema property `[1]`, then the one each refusal names restored, run by run."""
    bad = [(section, prop) for section, prop in schema_properties(REFERENCE / "git-cardano-config")]
    cases = []
    for step in range(len(bad) + 10):
        edits = [(["Configuration", section, prop], PEEL_VALUE) for section, prop in bad]
        case = edited_verdict(work, base, f"peel/all-sections/{step:03d}", edits, {})
        cases.append(case)
        if case["exit"] == 0 or not bad:
            return cases
        header = next((PEEL_SECTION.match(line) for line in case["stderr"] if PEEL_SECTION.match(line)), None)
        key = next((PEEL_KEY.match(line) for line in case["stderr"] if PEEL_KEY.match(line)), None)
        if header is None or key is None:
            die(f"peel step {step}: no section refusal in {case['stderr'][:3]}")
        section = header.group("section")
        named = [(s, p) for s, p in bad if s == section and p == key.group("key")]
        restore = named or [(s, p) for s, p in bad if s == section]
        if not restore:
            die(f"peel step {step}: the refusal names nothing still bad: {case['stderr'][:3]}")
        bad = [entry for entry in bad if entry not in restore]
    die("the peel did not end")


def resolve(directory, config, args):
    """`config resolve --config /w/<config>` with `directory` mounted read-only at /w."""
    run = subprocess.run(
        DOCKER_RUN + ["--user", f"{os.getuid()}:{os.getgid()}", "-v", f"{directory}:/w:ro",
                      "--entrypoint", BINARY, IMAGE, "config", "resolve", "--config", f"/w/{config}", *args],
        capture_output=True, check=False,
    )
    stdout = run.stdout.decode()
    report = [line for line in stdout.split("\n") if line.startswith("resolve: ")]
    body = "\n".join(line for line in stdout.split("\n") if not line.startswith("resolve: "))
    resolved = read_yaml(body) if run.returncode == 0 and body.strip() else None
    return {"exit": run.returncode, "stderr": run.stderr.decode().splitlines(), "resolved": resolved, "report": report}


def schema_sections(repo, revision):
    schema = json.loads(git_show(repo, revision, "schemas/config.schema.json"))
    return schema["properties"]["Configuration"]["properties"]


def mutated_properties(repo):
    """The properties the mutations go through: all of them, or those 12.0.0 reads by another schema than 11.2.4."""
    if RELEASE.node != "12.0.0":
        return schema_properties(repo)
    then = schema_sections(repo, RELEASES["11.2"].config_revision)
    now = schema_sections(repo, CONFIG_REVISION)
    return [
        (section, name)
        for section, name in schema_properties(repo)
        if then.get(section, {}).get("properties", {}).get(name) != now[section]["properties"][name]
    ]


def schema_properties(repo):
    sections = schema_sections(repo, CONFIG_REVISION)
    return [
        (section, name)
        for section, body in sorted(sections.items())
        if section != "HermodTracing"
        for name in sorted(body.get("properties", {}))
    ]


def plan(work):
    """(name, source, directory key, config file, args, keep): `keep` names the section a mutation keeps."""
    config_repo = REFERENCE / "git-cardano-config"
    out = []
    for path in git_files(config_repo, CONFIG_REVISION, "test/examples/"):
        name = Path(path).name
        if Path(path).parent == Path("test/examples") and name.endswith(".json") and name not in NOT_CONFIGURATIONS:
            for role, args in ROLES.items():
                out.append((f"examples/{name[:-5]}/{role}", f"cardano-config {CONFIG_REVISION} {path}",
                            "examples", name, args, None))
    for name in NODE_CONFIGS:
        for role, args in ROLES.items():
            out.append((f"node/{name[:-5]}/{role}", f"cardano-node {NODE_REVISION} configuration/cardano/{name}",
                        "node", name, args, None))
    for path in REPOSITORY_FILES:
        for role, args in ROLES.items():
            out.append((f"repository/{path}/{role}", "this repository", f"repository:{Path(path).parent}",
                        Path(path).name, args, None))
    for override, args in OVERRIDES.items():
        out.append((f"override/all-sections/{override}", "this exporter", "examples", "all-sections.json", args, None))
        out.append((f"override/grpc-tls-listener/{override}", "this exporter", "examples", "grpc-tls-listener.json",
                    args, None))
    base = json.loads(git_show(config_repo, CONFIG_REVISION, "test/examples/all-sections.json"))
    for section, prop in mutated_properties(config_repo):
        for mutation, value in MUTATIONS.items():
            doc = copy.deepcopy(base)
            doc["Configuration"].setdefault(section, {})[prop] = value
            file = f"mutation-{section}-{prop}-{mutation}.json"
            (work["examples"] / file).write_text(json.dumps(doc, indent=2) + "\n")
            out.append((f"mutation/{section}/{prop}/{mutation}", "this exporter, from all-sections.json",
                        "examples", file, [], section))
    return out


def verdict(work, entry):
    name, source, where, config, args, keep = entry
    directory = work[where] if not where.startswith("repository:") else ROOT / where.split(":", 1)[1]
    case = {"name": name, "source": source, "config": config, "args": args}
    if where.startswith("repository:"):
        case["fileSha256"] = hashlib.sha256((directory / config).read_bytes()).hexdigest()
    if name.startswith("mutation/"):
        _, section, prop, mutation = name.split("/")
        case["mutation"] = {"section": section, "property": prop, "value": MUTATIONS[mutation]}
    case.update(resolve(directory, config, args))
    if keep is not None and case["resolved"] is not None:
        case["resolved"] = {keep: case["resolved"].get(keep)}
        case["kept"] = keep
    return case


def record_all():
    with tempfile.TemporaryDirectory(prefix="cardano-config-resolve-") as scratch:
        work = {"examples": Path(scratch) / "examples", "node": Path(scratch) / "node"}
        export(REFERENCE / "git-cardano-config", CONFIG_REVISION, "test/examples", work["examples"])
        export(REFERENCE / "git-cardano-node", NODE_REVISION, "configuration/cardano", work["node"])
        for directory in work.values():
            os.chmod(directory, 0o755)
        entries = plan(work)
        base = json.loads((work["examples"] / "all-sections.json").read_text())
        with concurrent.futures.ThreadPoolExecutor(WORKERS) as pool:
            planned = list(pool.map(lambda e: verdict(work, e), entries))
            edited = list(pool.map(lambda e: edited_verdict(work, base, *e), edited_cases()))
        return planned + edited + peel(work, base)


def image_identity():
    image = subprocess.run(["docker", "image", "inspect", "--format", "{{.Id}}", IMAGE], capture_output=True, text=True)
    if image.returncode != 0 or not IMAGE_ID.fullmatch(image.stdout.strip()):
        die(f"image {IMAGE} is missing; prepare it as docs/reference-image.md says")
    version = subprocess.run(
        DOCKER_RUN + ["--entrypoint", BINARY, IMAGE, "--version"], capture_output=True, text=True, check=True
    ).stdout.strip()
    return image.stdout.strip(), version


def check_offline():
    text = CASES_FILE.read_text()
    provenance = json.loads(PROVENANCE.read_text())
    if hashlib.sha256(text.encode()).hexdigest() != provenance["casesSha256"]:
        die("cases.jsonl differs from its recorded digest: re-record it")
    cases = [json.loads(line) for line in text.splitlines()]
    if len(cases) != provenance["cases"]:
        die(f"{len(cases)} cases, provenance records {provenance['cases']}")
    for case in cases:
        if "fileSha256" in case:
            path = ROOT / case["name"].split("/", 1)[1].rsplit("/", 1)[0]
            if hashlib.sha256(path.read_bytes()).hexdigest() != case["fileSha256"]:
                die(f"{path.relative_to(ROOT)} changed since the corpus was recorded: re-record it")
    return cases


def main():
    global REFERENCE
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--record", action="store_true", help="run the image and rewrite the fixture")
    mode.add_argument("--replay", action="store_true", help="run the image and compare with the fixture")
    parser.add_argument("--release", choices=sorted(RELEASES), default="11.2", help="the release to run or check")
    parser.add_argument("--reference", type=Path, default=REFERENCE, help="the directory of the git clones")
    args = parser.parse_args()
    REFERENCE = args.reference
    select(args.release)
    if args.record:
        image, version = image_identity()
        cases = record_all()
        FIXTURE.mkdir(parents=True, exist_ok=True)
        text = "".join(json.dumps(c, ensure_ascii=False, sort_keys=True) + "\n" for c in cases)
        CASES_FILE.write_text(text)
        provenance = {
            "schemaVersion": 1,
            "scope": f"cardano-config resolution (parseConfigurationFiles, resolveConfiguration and their warnings) as cardano-node {RELEASE.node}'s config resolve runs it",
            "referenceGitRevision": NODE_REVISION,
            "cardanoConfig": {"version": RELEASE.config, "revision": CONFIG_REVISION},
            "image": {"name": IMAGE, "id": image, "version": version},
            "command": "cardano-node config resolve --config <file> <args>",
            "cases": len(cases),
            "casesSha256": hashlib.sha256(text.encode()).hexdigest(),
        }
        PROVENANCE.write_text(json.dumps(provenance, indent=2, ensure_ascii=False) + "\n")
        print(f"recorded {len(cases)} cases")
        return
    if not CASES_FILE.exists():
        die(f"{CASES_FILE.relative_to(ROOT)} is missing: run --record")
    cases = check_offline()
    if args.replay:
        fresh = {c["name"]: c for c in record_all()}
        differ = [c["name"] for c in cases if fresh.get(c["name"]) != c]
        if differ:
            die(f"{len(differ)} verdicts differ from the fixture: {', '.join(differ[:10])}")
        print(f"replayed {len(cases)} cases: every verdict equals the fixture")
    else:
        print(f"{len(cases)} cases match their recorded digests")


if __name__ == "__main__":
    main()
