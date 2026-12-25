#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Reference verdicts of cardano-config's `migrate` for #1002 and #1979, read from cardano-node 11.2.4 and 12.0.0.

Every case is one configuration document, run through `cardano-node config migrate -` of a release
binary (`--release`, 11.2 by default): 11.2.4, which links cardano-config 2.2.3 (the schema it prints is
byte-identical to the one at 6ab54503), or 12.0.0, which links 5.0.0 (a0a47d43). The record keeps the exit status, the migrated document (JSON for JSON input),
the lines on standard error (the `Warning: ...` lines are `renderConfigWarning` of each warning
`migrate` returned) and, for a document that migrated, the verdict on its own output, which is
`migrate` run twice (`sameOutput` when it left the document as it was). It keeps too what `cardano-node config
resolve --config` printed on standard error for the same document: cardano-config's reader runs first there, so
its refusal, or the warnings it returns, open that output.

The documents are:
  - every configuration document under cardano-config's `test/examples` at the pin (its genesis
    files and its HermodTracing sub-file are not configurations, so they are left out);
  - the documents cardano-config's `test/Main.hs` builds inline for its `migrate` cases;
  - cases of this exporter for the order of the reshape's merges, the scoped renames, the
    version annotations and documents that are not objects, and for 12.0.0 what 5.0.0 added;
  - the release's own `configuration/cardano/*.json` and the repository's flat
    configurations, which are named by path rather than copied.

  run.py            offline: the corpus has its recorded digest and the named files are unchanged
  run.py --replay   run the image and compare every verdict with the fixture
  run.py --record   run the image and rewrite the fixture and its provenance

Each release has a fixture of its own.
"""
import argparse
import hashlib
import json
import os
import re
import subprocess
import sys
import tempfile
from pathlib import Path
from typing import NamedTuple

ROOT = Path(__file__).resolve().parents[3]
BINARY = "/opt/reference/bin/cardano-node"
# Clones of cardano-config and cardano-node, read with git at the pinned revisions (--reference).
REFERENCE = ROOT / ".workspace/reference"
DOCKER_RUN = ["docker", "run", "--rm", "-i", "--network", "none", "--read-only", "--pull=never"]
IMAGE_ID = re.compile(r"sha256:[0-9a-f]{64}")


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
        "cardano-config-migrate",
    ),
    "12.0": Release(
        "12.0.0", "d9ee5c7aae585c611c1f16111da100955451b998", "5.0.0.0", "a0a47d43040c79d587846e0ff6a17d529e1245c8",
        "cardano-config-migrate-12.0",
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

# The repository's flat configurations, named by path.
REPOSITORY_FILES = [
    "fixtures/mainnet/genesis/config.json",
    "fixtures/preprod/genesis/config.json",
    "fixtures/preview/genesis/config.json",
    "fixtures/dijkstra-devnet/genesis/config.json",
    "fixtures/leios/testnet/config/config.json",
]

NODE_FILES = [
    "configuration/cardano/mainnet-config.json",
    "configuration/cardano/testnet-template-config.json",
]

PINNED = "https://example.com/pinned/config.schema.json"
NO = "NoOverride"

# test/Main.hs at the pin: the inline documents of its migrate cases, by the case that builds them.
INLINE = {
    "main-hs/section-rename": {
        "Protocol": "Cardano",
        "Configuration": {
            "NetworkConfig": {"DiffusionMode": "InitiatorAndResponder"},
            "Network": {"DiffusionMode": "InitiatorOnly"},
            "ProtocolConfig": {"RequiresNetworkMagic": "RequiresNoMagic"},
            "StorageConfig": {"DatabasePath": "mainnet/db/"},
        },
    },
    "main-hs/no-override-flat": {"MempoolCapacityBytesOverride": NO},
    "main-hs/no-override-envelope": {"Configuration": {"Mempool": {"CapacityBytesOverride": NO}}},
    "main-hs/no-override-beside-current": {
        "Configuration": {"Mempool": {"MempoolCapacityBytesOverride": NO, "CapacityBytesOverride": 5}}
    },
    "main-hs/tracing": {
        "TraceOptions": {"": {}},
        "TraceOptionForwarder": {},
        "TraceOptionMetricsPrefix": "cardano.node.metrics.",
        "TraceOptionResourceFrequency": 1000,
        "UseTraceDispatcher": True,
        "TurnOnLogging": True,
        "TurnOnLogMetrics": True,
        "minSeverity": "Critical",
        "defaultScribes": [],
        "options": {},
    },
    "main-hs/application-name": {"ApplicationName": "cardano-sl", "ApplicationVersion": 0, "TraceOptions": {"": {}}},
    "main-hs/ledgerdb-snapshots": {
        "LedgerDB": {"Backend": "V2InMemory", "QueryBatchSize": 100000, "SnapshotInterval": 864, "NumOfDiskSnapshots": 2}
    },
    "main-hs/snapshot-rename": {"LedgerDB": {"Snapshots": {"SnapshotInterval": 864, "Interval": 100, "SlotOffset": 7}}},
    "main-hs/ledgerdb-backend": {
        "LedgerDB": {"Backend": "V2LSM", "LSMDatabasePath": "lsm", "LSMExportPath": "lsm-export"}
    },
    "main-hs/sibling": {
        "Version": 1,
        "Configuration": {"Storage": {"DatabasePath": "mainnet/db/"}},
        "ByronGenesisFile": "byron.json",
    },
    "main-hs/envelope-collision": {
        "Configuration": {"Mempool": {"MempoolCapacityOverride": 100}},
        "Mempool": {"MempoolCapacityOverride": 999},
    },
    "main-hs/enveloped-rename-v1": {
        "$schema": PINNED,
        "Version": 1,
        "Configuration": {"LocalConnections": {"EnableRpc": True}},
    },
    "main-hs/enveloped-rename-v2": {
        "$schema": PINNED,
        "Version": 2,
        "Configuration": {"LocalConnections": {"EnableRpc": True}},
    },
    "main-hs/rename-collision": {
        "Configuration": {"Network": {"TargetNumberOfRootPeers": 1, "DeadlineTargetNumberOfRootPeers": 2}}
    },
}

# Cases of this exporter: what the module's own lists and merges imply, where test/Main.hs has none.
OWN = {
    # A flat key and its section's object: the reshape folds keys in descending order, so the
    # object, under the later key, is in place first and its value wins.
    "own/flat-beside-section": {"DiffusionMode": "InitiatorOnly", "Network": {"DiffusionMode": "InitiatorAndResponder"}},
    "own/flat-beside-section-other-field": {"PeerSharing": True, "Network": {"DiffusionMode": "InitiatorOnly"}},
    # A sibling and the envelope's own copy, both objects, merged deeply: the envelope's wins.
    "own/sibling-section-merge": {
        "Network": {"DiffusionMode": "InitiatorOnly", "PeerSharing": True},
        "Configuration": {"Network": {"DiffusionMode": "InitiatorAndResponder"}},
    },
    # An old section name holding a string: reported under the name the document used.
    "own/old-section-names-file": {"NetworkConfig": "network.json", "Storage": 3, "Mempool": {}},
    "own/section-file-unicode": {"Storage": "stör\u00e4ge\u0007.json"},
    # Protocol is a removed key unless it is an object.
    "own/protocol-object": {"Protocol": {"RequiresNetworkMagic": "RequiresMagic"}, "ByronGenesisFile": "b.json"},
    "own/protocol-number": {"Protocol": 3, "ByronGenesisFile": "b.json"},
    # Removed keys at depth, inside an unrecognised object.
    "own/removed-at-depth": {"Extra": {"EnableP2P": True, "Protocol": "Cardano", "Keep": [{"PBftSignatureThreshold": 1}]}},
    # The scoped renames are scoped: AcceptedConnectionsLimit's at any depth, LedgerDB's wherever
    # the key is LedgerDB.
    "own/scoped-renames": {
        "AcceptedConnectionsLimit": {"hardLimit": 512, "softLimit": 384, "delay": 5, "HardLimit": 600},
        "delay": 1,
        "Extra": {"AcceptedConnectionsLimit": {"softLimit": 1}, "LedgerDB": {"SnapshotInterval": 1, "Backend": "V2LSM"}},
    },
    "own/snapshots-mithril-wins": {
        "LedgerDB": {"Snapshots": "Mithril", "SnapshotInterval": 100, "NumOfDiskSnapshots": 2, "QueryBatchSize": 5}
    },
    "own/backend-lsm-bare": {"LedgerDB": {"Backend": "V2LSM"}},
    "own/backend-lsm-object": {"LedgerDB": {"Backend": {"LSM": {}}, "LSMDatabasePath": "kept"}},
    "own/snapshot-offset-collision": {"LedgerDB": {"SlotOffset": 3, "Offset": 4, "MinDelay": 10}},
    # Renames at depth and collisions, where the old name comes first or last.
    "own/renames-at-depth": {"Extra": [{"EnableRpc": False}, {"RpcListenPort": 1, "GrpcListenPort": 2}]},
    "own/no-override-at-depth": {"Extra": {"MempoolCapacityBytesOverride": NO, "Other": {"CapacityBytesOverride": "NoOverride"}}},
    "own/no-override-number-string": {"MempoolCapacityBytesOverride": "noOverride"},
    # Tracing: a HermodTracing object beside flat tracing keys, a file path beside them, and
    # ApplicationName beside an explicit TraceOptionNodeName.
    "own/tracing-merge": {
        "HermodTracing": {"TraceOptions": {"": {"severity": "Info"}}, "TraceOptionNodeName": "a"},
        "TraceOptions": {"": {"detail": "DNormal"}, "Net": {}},
        "ApplicationName": "b",
    },
    "own/tracing-file-beside-keys": {"HermodTracing": "tracing.yaml", "TraceOptionMetricsPrefix": "p."},
    "own/application-name-in-envelope": {"Configuration": {"ApplicationName": "c", "HermodTracing": {"ApplicationName": "d"}}},
    "own/obsolete-only-top": {"minSeverity": "Info", "Extra": {"minSeverity": "Info", "options": 1}},
    # Envelope annotations.
    "own/version-newer": {"Version": 3, "$schema": PINNED, "Configuration": {}},
    "own/version-current-no-schema": {"Version": 2, "Configuration": {"Storage": {}}},
    "own/version-current-schema-kept": {"Version": 2.0, "$schema": PINNED, "Configuration": {}},
    "own/version-string": {"Version": "2", "Configuration": {}},
    "own/version-fraction": {"Version": 1.5, "Configuration": {}},
    "own/version-huge": {"Version": 1e40, "Configuration": {}},
    "own/min-node-version-number": {"MinNodeVersion": 11, "Configuration": {}},
    "own/configuration-not-object": {"Configuration": ["x"], "ConsensusMode": "PraosMode"},
    "own/configuration-null": {"Configuration": None},
    "own/empty-object": {},
    # Documents that are not objects come back unchanged.
    "own/array": [{"ConsensusMode": "PraosMode"}],
    "own/string": "config",
    "own/number": 2,
    "own/null": None,
    # Keys outside the Basic Multilingual Plane order after those near its top, as Text orders them.
    "own/key-order": {"\ufb01": {"DiffusionMode": "x"}, "\U0001f600": 1, "DiffusionMode": "InitiatorOnly"},
}

SEND = {"Send": 60, "Receive": 120}

# Cases of this exporter for what cardano-config 5.0.0 migrates and 2.2.3 does not.
OWN_12_0 = {
    "own-12.0/logic-v1": {"TxSubmissionLogicVersion": "TxSubmissionLogicV1", "TxSubmissionMaxTxIdsToRequest": 3},
    "own-12.0/logic-v2": {"TxSubmissionLogicVersion": "TxSubmissionLogicV2"},
    "own-12.0/logic-v2-settings": {
        "TxSubmissionLogicVersion": "TxSubmissionLogicV2",
        "TxSubmissionMaxUnacknowledgedTxIds": 7,
        "TxSubmissionMaxTxIdsToRequest": 3,
    },
    "own-12.0/logic-v2-states-one": {
        "TxSubmissionMaxUnacknowledgedTxIds": 7,
        "TxSubmissionMaxTxIdsToRequest": 3,
        "Network": {"TxSubmissionLogic": {"V2": {"MaxUnacknowledgedTxIds": 9}}},
    },
    "own-12.0/logic-settings-alone": {"TxSubmissionMaxUnacknowledgedTxIds": 7},
    "own-12.0/logic-settings-inside-section": {
        "Configuration": {"Network": {"TxSubmissionMaxTxIdsToRequest": 3, "TxSubmissionLogic": {"V2": {}}}}
    },
    "own-12.0/logic-other-value": {"TxSubmissionLogicVersion": "V3", "TxSubmissionMaxTxIdsToRequest": 3},
    "own-12.0/logic-v2-not-object": {"TxSubmissionLogic": {"V2": 1}, "TxSubmissionMaxTxIdsToRequest": 3},
    "own-12.0/logic-current-value-old-name": {"TxSubmissionLogicVersion": "V1"},
    "own-12.0/logic-old-value-current-name": {"TxSubmissionLogic": "TxSubmissionLogicV2"},
    "own-12.0/logic-both-names": {"TxSubmissionLogicVersion": "TxSubmissionLogicV2", "TxSubmissionLogic": "V1"},
    "own-12.0/dijkstra-moved": {
        "Version": 4,
        "Configuration": {
            "Testing": {"DijkstraGenesisFile": "d.json", "DijkstraGenesisHash": "00", "ExperimentalHardForksEnabled": True}
        },
    },
    "own-12.0/dijkstra-empties-testing": {"Configuration": {"Testing": {"DijkstraGenesisFile": "d.json"}}},
    "own-12.0/dijkstra-in-both": {
        "Configuration": {
            "Testing": {"DijkstraGenesisFile": "t.json", "DijkstraGenesisHash": "00"},
            "Protocol": {"DijkstraGenesisHash": "11"},
        }
    },
    "own-12.0/dijkstra-flat-and-testing": {"DijkstraGenesisFile": "p.json", "Testing": {"DijkstraGenesisHash": "00"}},
    "own-12.0/testing-empty": {"Testing": {}},
    "own-12.0/age-limits-flat": {"LeiosAnnouncementAgeLimits": SEND},
    "own-12.0/age-limits-both-names": {"LeiosAnnouncementAgeLimits": SEND, "AnnouncementAgeLimits": {"Send": 1, "Receive": 2}},
    "own-12.0/age-limits-beside-section": {"LeiosAnnouncementAgeLimits": SEND, "Leios": {"AnnouncementAgeLimits": {}}},
    "own-12.0/peras-flat": {"PerasEnabled": True, "PreparedForging": False},
    "own-12.0/peras-section-string": {"Peras": "peras.json", "Leios": 1},
    "own-12.0/peras-config": {"PerasConfig": {"PerasEnabled": True}, "LeiosConfig": "x"},
    # Every kind of warning in one document, for their order.
    "own-12.0/warning-order": {
        "Version": 5,
        "EnableRpc": True,
        "EnableGrpc": False,
        "ConsensusMode": "PraosMode",
        "TraceOptions": {"": {}},
        "TxSubmissionMaxTxIdsToRequest": 3,
        "NetworkConfig": {"PeerSharing": True},
        "Configuration": {
            "ConsensusMode": "GenesisMode",
            "Consensus": {"ConsensusMode": "PraosMode"},
            "HermodTracing": {"TraceOptions": {}},
            "Network": {"TxSubmissionLogic": {"V2": {"MaxTxIdsToRequest": 4}}, "PeerSharing": False},
            "Protocol": {"DijkstraGenesisFile": "p.json"},
            "Testing": {"DijkstraGenesisFile": "t.json", "DijkstraGenesisHash": "00"},
        },
    },
    "own-12.0/tracing-shadowed": {
        "HermodTracing": {"TraceOptions": {"": {"severity": "Info"}}, "TraceOptionNodeName": "a"},
        "TraceOptions": {"": {"detail": "DNormal"}},
        "ApplicationName": "b",
    },
    "own-12.0/version-6": {"Version": 6, "$schema": PINNED, "Configuration": {}},
    "own-12.0/version-current-schema-kept": {"Version": 5, "$schema": PINNED, "Configuration": {}},
}


def die(message):
    print(message, file=sys.stderr)
    sys.exit(1)


def every_property_flat():
    """Every property of every section of the pinned schema, flat at the top level, each a string: migrate moves
    each into its section by componentPropertyNames, so the release checks the whole of that table."""
    schema = json.loads(git_show(REFERENCE / "git-cardano-config", CONFIG_REVISION, "schemas/config.schema.json"))
    sections = schema["properties"]["Configuration"]["properties"]
    return {
        name: f"v-{name}"
        for section, body in sorted(sections.items())
        if section != "HermodTracing"
        for name in sorted(body.get("properties", {}))
    }


def git_show(repo, revision, path):
    out = subprocess.run(["git", "-C", str(repo), "show", f"{revision}:{path}"], capture_output=True, check=False)
    if out.returncode != 0:
        die(f"cannot read {path} at {revision} in {repo}: {out.stderr.decode().strip()}")
    return out.stdout


def config_examples():
    repo = REFERENCE / "git-cardano-config"
    listed = subprocess.run(
        ["git", "-C", str(repo), "ls-tree", "--name-only", CONFIG_REVISION, "test/examples/"],
        capture_output=True, text=True, check=True,
    ).stdout.split()
    for path in sorted(listed):
        name = path.rsplit("/", 1)[1]
        if name.endswith(".json") and name not in NOT_CONFIGURATIONS:
            yield f"examples/{name[:-5]}", json.loads(git_show(repo, CONFIG_REVISION, path))


def node_files():
    repo = REFERENCE / "git-cardano-node"
    for path in NODE_FILES:
        name = path.rsplit("/", 1)[1][:-5]
        yield f"node/{name}", path, json.loads(git_show(repo, NODE_REVISION, path))


def version1_numeric_override():
    """test/Main.hs `withNumericOverride` of `version1-renames.json`."""
    repo = REFERENCE / "git-cardano-config"
    doc = json.loads(git_show(repo, CONFIG_REVISION, "test/examples/version1-renames.json"))
    mempool = doc.get("Configuration", {}).get("MempoolConfig")
    if isinstance(mempool, dict):
        mempool["MempoolCapacityBytesOverride"] = 2000000
    return doc


def inputs():
    """(name, source, document or None, file or None), in a fixed order."""
    out = []
    for name, doc in config_examples():
        out.append((name, f"cardano-config {CONFIG_REVISION} test/{name}.json", doc, None))
    for name, doc in INLINE.items():
        out.append((name, f"cardano-config {CONFIG_REVISION} test/Main.hs", doc, None))
    out.append((
        "main-hs/version1-numeric-override",
        f"cardano-config {CONFIG_REVISION} test/Main.hs withNumericOverride",
        version1_numeric_override(),
        None,
    ))
    for name, doc in OWN.items():
        out.append((name, "this exporter", doc, None))
    if RELEASE.node == "12.0.0":
        for name, doc in OWN_12_0.items():
            out.append((name, "this exporter", doc, None))
    out.append(("own/every-property-flat", f"this exporter, from cardano-config {CONFIG_REVISION} schemas/config.schema.json",
                every_property_flat(), None))
    for name, path, doc in node_files():
        out.append((name, f"cardano-node {NODE_REVISION} {path}", doc, None))
    for path in REPOSITORY_FILES:
        out.append((f"repository/{path}", "this repository", None, path))
    return out


def document_bytes(doc, file):
    if file is not None:
        return (ROOT / file).read_bytes()
    return json.dumps(doc, ensure_ascii=False).encode()


def migrate(data):
    run = subprocess.run(
        DOCKER_RUN + ["--entrypoint", BINARY, IMAGE, "config", "migrate", "-"],
        input=data, capture_output=True, check=False,
    )
    stdout = run.stdout.decode()
    output = json.loads(stdout) if run.returncode == 0 else None
    if run.returncode != 0 and stdout.strip():
        die(f"migrate failed with output on stdout: {stdout[:200]}")
    return run.returncode, output, run.stderr.decode().splitlines()


def resolve(data, file):
    """`cardano-node config resolve --config`: cardano-config's reader runs first (`runDualResolve`), so its
    refusal, or its warnings before anything later fails, open standard error. A configuration of this
    repository is read in its own directory, read-only; any other document beside cardano-config's example
    genesis files and tracing sub-file, which the examples name."""
    with tempfile.TemporaryDirectory(prefix="cardano-config-resolve-") as scratch:
        if file is not None:
            directory, name = (ROOT / file).parent, Path(file).name
        else:
            directory, name = Path(scratch), "config.json"
            examples = REFERENCE / "git-cardano-config"
            for path in subprocess.run(
                ["git", "-C", str(examples), "ls-tree", "-r", "--name-only", CONFIG_REVISION, "test/examples/"],
                capture_output=True, text=True, check=True,
            ).stdout.split():
                if "genesis" in path or path.endswith("/tracing-sub.json"):
                    target = directory / Path(path).relative_to("test/examples")
                    target.parent.mkdir(parents=True, exist_ok=True)
                    target.write_bytes(git_show(examples, CONFIG_REVISION, path))
            (directory / name).write_bytes(data)
        run = subprocess.run(
            DOCKER_RUN + ["--user", f"{os.getuid()}:{os.getgid()}", "-v", f"{directory}:/w:ro", "--entrypoint", BINARY,
                          IMAGE, "config", "resolve", "--config", f"/w/{name}"],
            capture_output=True, check=False,
        )
    return {"config": f"/w/{name}", "exit": run.returncode, "stderr": run.stderr.decode().splitlines()}


def verdict(name, source, doc, file):
    data = document_bytes(doc, file)
    code, output, stderr = migrate(data)
    case = {"name": name, "source": source}
    if file is not None:
        case["file"] = file
        case["fileSha256"] = hashlib.sha256(data).hexdigest()
    else:
        case["input"] = doc
    case["exit"] = code
    case["output"] = output
    case["stderr"] = stderr
    case["resolve"] = resolve(data, file)
    if code == 0:
        again_code, again_output, again_stderr = migrate(json.dumps(output, ensure_ascii=False).encode())
        again = {"exit": again_code, "stderr": again_stderr}
        # Kept whole only when the second run changed the document; otherwise the first output stands.
        again.update({"sameOutput": True} if again_output == output else {"output": again_output})
        case["again"] = again
    return case


def image_identity():
    image = subprocess.run(["docker", "image", "inspect", "--format", "{{.Id}}", IMAGE], capture_output=True, text=True)
    if image.returncode != 0 or not IMAGE_ID.fullmatch(image.stdout.strip()):
        die(f"image {IMAGE} is missing; prepare it as docs/reference-image.md says")
    version = subprocess.run(
        DOCKER_RUN + ["--entrypoint", BINARY, IMAGE, "--version"], capture_output=True, text=True, check=True
    ).stdout.strip()
    schema = subprocess.run(
        DOCKER_RUN + ["--entrypoint", BINARY, IMAGE, "config", "schema"], capture_output=True, check=True
    ).stdout
    return image.stdout.strip(), version, hashlib.sha256(schema).hexdigest()


def check_offline():
    text = CASES_FILE.read_text()
    provenance = json.loads(PROVENANCE.read_text())
    if hashlib.sha256(text.encode()).hexdigest() != provenance["casesSha256"]:
        die(f"{CASES_FILE.relative_to(ROOT)} differs from its recorded digest")
    cases = [json.loads(line) for line in text.splitlines()]
    if len(cases) != provenance["cases"]:
        die(f"{len(cases)} cases, {provenance['cases']} recorded")
    for case in cases:
        if "file" in case and hashlib.sha256((ROOT / case["file"]).read_bytes()).hexdigest() != case["fileSha256"]:
            die(f"{case['name']}: {case['file']} changed since it was recorded: run --record")
    return cases


def check_inputs(cases):
    expected = inputs()
    if [c["name"] for c in cases] != [e[0] for e in expected]:
        die("the recorded case names differ from the generated ones: run --record")
    for case, (name, source, doc, file) in zip(cases, expected):
        if case["source"] != source or ("input" in case and case["input"] != doc):
            die(f"{name}: the recorded input differs from the generated one: run --record")


def main():
    global REFERENCE
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--replay", action="store_true")
    mode.add_argument("--record", action="store_true")
    parser.add_argument("--release", choices=sorted(RELEASES), default="11.2", help="the release to run or check")
    parser.add_argument("--reference", type=Path, default=REFERENCE, help="the directory of the git clones")
    args = parser.parse_args()
    REFERENCE = args.reference
    select(args.release)
    if args.record:
        image, version, schema = image_identity()
        cases = [verdict(*entry) for entry in inputs()]
        FIXTURE.mkdir(parents=True, exist_ok=True)
        text = "".join(json.dumps(c, ensure_ascii=False, sort_keys=True) + "\n" for c in cases)
        CASES_FILE.write_text(text)
        provenance = {
            "schemaVersion": 1,
            "scope": f"cardano-config migrate (Cardano.Configuration.File.Migrate.migrate and its warnings) "
            f"as cardano-node {RELEASE.node} runs it",
            "referenceGitRevision": NODE_REVISION,
            "cardanoConfig": {"version": RELEASE.config, "revision": CONFIG_REVISION, "schemaSha256": schema},
            "image": {"name": IMAGE, "id": image, "version": version},
            "command": "cardano-node config migrate -",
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
        check_inputs(cases)
        entries = {e[0]: e for e in inputs()}
        differ = [c["name"] for c in cases if verdict(*entries[c["name"]]) != c]
        if differ:
            die(f"{len(differ)} verdicts differ from the fixture: {', '.join(differ[:10])}")
        print(f"replayed {len(cases)} cases: every verdict equals the fixture")
    else:
        print(f"{len(cases)} cases match their recorded digests")

if __name__ == "__main__":
    main()
