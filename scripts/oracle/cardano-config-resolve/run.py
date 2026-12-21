#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Reference verdicts of cardano-config's resolution for #1002, read from cardano-node 11.2.4.

Every case is one configuration file and a command line, run through `cardano-node config resolve` of the 11.2.4
release binary, which links cardano-config 2.2.3 (6ab54503). `resolve` reads the file as the node reads an
envelope (`parseConfigurationFiles`), prints its warnings, resolves it against the role's defaults and the
command line (`resolveConfiguration`), prints resolution's warnings and then the resolved configuration as YAML
(`nodeConfigurationToJSON`, keys sorted, unset values left out), and, for a file the node's own parser can read,
whether the two parsers agree. The record keeps the exit status, the lines on standard error, the resolved
configuration read back from its YAML (`resolved`, or `null`) and the lines after it (`report`).

The cases are:
  - every configuration document under cardano-config's `test/examples`, in that directory (beside the genesis,
    injection and tracing files they name), as a relay and as a block producer;
  - cardano-node 11.2.4's `configuration/cardano` configurations, in that directory, likewise;
  - the repository's flat configurations, in their own directories, likewise;
  - `all-sections.json` with command-line overrides;
  - `all-sections.json` with one property of one section replaced by a value of another shape, for every
    property of the pinned schema; these record the change (`mutation`) rather than the document, and keep only
    the property's section of a resolved configuration.

A block producer is given credential files that do not exist: resolution reads none, it only tells the role
from whether any is named (`roleFromCredentials`).

  run.py            offline: the corpus has its recorded digest and the named files are unchanged
  run.py --replay   run the image and compare every verdict with the fixture
  run.py --record   run the image and rewrite the fixture and its provenance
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

ROOT = Path(__file__).resolve().parents[3]
FIXTURE = ROOT / "fixtures/reference/cardano-config-resolve"
CASES_FILE = FIXTURE / "cases.jsonl"
PROVENANCE = FIXTURE / "provenance.json"
IMAGE = "cardano-reference-11.2.4:local"
BINARY = "/opt/reference/bin/cardano-node"
NODE_REVISION = "206291115de9cc2c6661827e60748468062f421b"
CONFIG_REVISION = "6ab54503e3ca6912cddb746185053b530b491a11"
REFERENCE = ROOT / ".workspace/reference"
DOCKER_RUN = ["docker", "run", "--rm", "--network", "none", "--read-only", "--pull=never"]
IMAGE_ID = re.compile(r"sha256:[0-9a-f]{64}")
WORKERS = 4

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


def schema_properties(repo):
    schema = json.loads(git_show(repo, CONFIG_REVISION, "schemas/config.schema.json"))
    sections = schema["properties"]["Configuration"]["properties"]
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
    for section, prop in schema_properties(config_repo):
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
        with concurrent.futures.ThreadPoolExecutor(WORKERS) as pool:
            return list(pool.map(lambda e: verdict(work, e), entries))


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
    parser.add_argument("--reference", type=Path, default=REFERENCE, help="the directory of the git clones")
    args = parser.parse_args()
    REFERENCE = args.reference
    if args.record:
        image, version = image_identity()
        cases = record_all()
        FIXTURE.mkdir(parents=True, exist_ok=True)
        text = "".join(json.dumps(c, ensure_ascii=False, sort_keys=True) + "\n" for c in cases)
        CASES_FILE.write_text(text)
        provenance = {
            "schemaVersion": 1,
            "scope": "cardano-config resolution (parseConfigurationFiles, resolveConfiguration and their warnings) as cardano-node 11.2.4's config resolve runs it",
            "referenceGitRevision": NODE_REVISION,
            "cardanoConfig": {"version": "2.2.3.0", "revision": CONFIG_REVISION},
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
