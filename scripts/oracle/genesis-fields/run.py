#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Reference verdicts of the Shelley, Alonzo and Conway genesis parsers for #497.

Each case is a genesis file of the repository, whole or with one change: a field removed, a field
of the wrong JSON type, or a value the reference's type refuses. The fixture keeps the change, not
the changed file, so the suite rebuilds the input from the base file.

  run.py            offline: the generated cases equal the recorded ones; the base files are unchanged
  run.py --replay   run the image and compare every verdict with the fixture
  run.py --record   run the image and rewrite the fixture and its provenance
"""
import argparse
import copy
from contextlib import contextmanager
import hashlib
import json
import re
import subprocess
import sys
import tempfile
from dataclasses import dataclass
from decimal import Decimal
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
FIXTURE = ROOT / "fixtures/reference/genesis-fields"
CASES_FILE = FIXTURE / "cases.jsonl"
PROVENANCE = FIXTURE / "provenance.json"
IMAGE = "scarab-genesis-fields497-oracle:local"

PROGRAM = "scripts/oracle/genesis-fields/Main.hs"
# Release identities and CHaP source archive digests of the libraries used by node 11.1.3.
PACKAGES = {
    "cardano-ledger-shelley": ("1.19.0.1", "4c81e909", "cc9d5b415742bc188fb933fae305743a2c1ee6f3ad7fa06fcfa1ac5bd95b59ce"),
    "cardano-ledger-alonzo": ("1.16.0.0", "f649f975", "195f1b9dac59bcdd8d4f499275f450bc37ee57169efee0fadf0d1676bc37cae5"),
    "cardano-ledger-conway": ("1.23.0.0", "f649f975", "486831d3d94060fff90e5e85c74030c744008526aa83f4a18215da124720cf1a"),
}
IMAGE_ID = re.compile(r"sha256:[0-9a-f]{64}")
DOCKER_RUN = ["docker", "run", "--rm", "--network", "none", "--read-only", "--pull=never"]

ERAS = {"shelley": "shelleyGenesis", "alonzo": "alonzoGenesis", "conway": "conwayGenesis"}
WORD64_MAX = 2**64 - 1
# Directories of whole genesis sets, and the refusal corpus's single files.
SETS = {
    "mainnet": "fixtures/mainnet/genesis",
    "preprod": "fixtures/preprod/genesis",
    "preview": "fixtures/preview/genesis",
    "eras": "fixtures/eras/genesis",
    "devnet-lsq": "fixtures/devnet/lsq/genesis",
    "chain-dep": "fixtures/chain-dep/genesis",
    "leios-testnet": "fixtures/leios/testnet/config",
    "ntc-peer-relays": "fixtures/reference/ntc-wallet-peers-11.1.3/peer-relays/genesis",
    "ntc-reward-history": "fixtures/reference/ntc-wallet-peers-11.1.3/reward-history/genesis",
    "ntc-reward-later": "fixtures/reference/ntc-wallet-peers-11.1.3/reward-later/genesis",
    "horizon-alonzo": "fixtures/reference/plutus-forecast-horizon/alonzo-horizon/genesis",
    "horizon-babbage": "fixtures/reference/plutus-forecast-horizon/babbage-horizon/genesis",
    "horizon-babbage-known": "fixtures/reference/plutus-forecast-horizon/babbage-known-horizon/genesis",
    "horizon-conway": "fixtures/reference/plutus-forecast-horizon/conway-past-horizon/genesis",
}
CORPUS = "fixtures/reference/refusals/genesis"


def bases():
    """The selected genesis sets and refusal corpus inputs as (label, era, path)."""
    out = [(label, era, f"{d}/{era}-genesis.json") for label, d in SETS.items() for era in ERAS]
    for path in sorted((ROOT / CORPUS).glob("*-genesis.json")):
        era = path.name.rsplit("-", 2)[1]
        if era in ERAS:
            out.append((f"refusals-{path.name[:8]}", era, str(path.relative_to(ROOT))))
    return out


@dataclass(frozen=True)
class NumberToken:
    """A number from the source JSON, including its original spelling."""
    text: str


def json_text(value, *, sort_keys=False):
    """Relay source tokens verbatim and preserve exact numeric verdicts in fixture rows."""
    def encode(v):
        if isinstance(v, NumberToken):
            return v.text
        if isinstance(v, Decimal):
            # Keep the established fixture spelling only when it expresses the same decimal.
            previous = json.dumps(float(v))
            return previous if Decimal(previous) == v else str(v)
        if isinstance(v, list):
            return "[" + ", ".join(encode(item) for item in v) + "]"
        if isinstance(v, dict):
            keys = sorted(v) if sort_keys else v
            return "{" + ", ".join(json.dumps(k) + ": " + encode(v[k]) for k in keys) + "}"
        return json.dumps(v)

    return encode(value)


class GenesisInputs:
    """One inventory and one read of each input file for generation, execution and provenance."""

    def __init__(self):
        inventory = bases()
        self.paths = {(label, era): path for label, era, path in inventory}
        if len(self.paths) != len(inventory):
            raise ValueError("duplicate genesis input label and era")
        self.documents = {}
        self.hashes = {}
        for path in dict.fromkeys(self.paths.values()):
            content = (ROOT / path).read_bytes()
            self.documents[path] = json.loads(content, parse_int=NumberToken, parse_float=NumberToken)
            self.hashes[path] = hashlib.sha256(content).hexdigest()

    def load(self, label, era):
        return self.documents[self.paths[label, era]]

    def case(self, era, base, op, path, value=None, label=None):
        name = f"{era}/{base}/{label or op}:{'.'.join(path) if path else '-'}"
        c = {"name": name, "kind": ERAS[era], "base": self.paths[base, era], "op": op, "path": list(path)}
        if op == "replace":
            c["value"] = value
        return c


def wrong(value):
    """A value of another JSON type than `value`."""
    return 0 if isinstance(value, str) else "x"


# The set whose files are changed one field at a time.
MUTATED = "preview"


def mutations(inputs, era, document, base):
    """Each field removed and given the wrong type, one level into the objects the parsers read."""
    case = inputs.case
    nested = {
        "shelley": ["protocolParams", "protocolParams.protocolVersion", "protocolParams.extraEntropy"],
        "alonzo": ["executionPrices", "maxTxExUnits", "maxBlockExUnits"],
        "conway": ["constitution", "constitution.anchor", "committee", "poolVotingThresholds", "dRepVotingThresholds"],
    }[era]
    out = []
    for prefix in [""] + nested:
        path = prefix.split(".") if prefix else []
        node = document
        for key in path:
            node = node[key]
        if not isinstance(node, dict):
            continue
        for key, value in node.items():
            out.append(case(era, base, "remove", path + [key]))
            out.append(case(era, base, "replace", path + [key], wrong(value), "wrongType"))
    return out


def specials(inputs):
    """Values the reference's types decide: the nonce tag, units within Word64 and the names they
    are read under, the ratios' object form, the quorum's width, the optional fields and the map
    entries."""
    case = inputs.case
    half = {"numerator": 1, "denominator": 2}
    out = [
        case("shelley", MUTATED, "replace", ["protocolParams", "extraEntropy", "tag"], "Other", "otherTag"),
        case("shelley", MUTATED, "replace", ["protocolParams", "extraEntropy"],
             {"tag": "Nonce", "contents": "00" * 32}, "nonce"),
        case("shelley", MUTATED, "replace", ["protocolParams", "extraEntropy"], {"tag": "Nonce"}, "nonceNoContents"),
        case("shelley", MUTATED, "replace", ["protocolParams", "minPoolCost"], 340000000, "minPoolCost"),
    ]
    for units in ("maxTxExUnits", "maxBlockExUnits"):
        for key in ("exUnitsMem", "exUnitsSteps"):
            out.append(case("alonzo", MUTATED, "replace", [units, key], WORD64_MAX, "word64Max"))
            out.append(case("alonzo", MUTATED, "replace", [units, key], WORD64_MAX + 1, "pastWord64"))
        out.append(case("alonzo", MUTATED, "replace", [units], {"memory": 10, "steps": 20}, "shortNames"))
    out.append(case("alonzo", MUTATED, "replace", ["executionPrices"],
                    {"priceSteps": {"numerator": 1, "denominator": 2}, "priceMemory": {"numerator": 3, "denominator": 4}},
                    "longNames"))
    # `o .: "memory" <|> o .: "exUnitsMem"`, then the Word64 bound
    out.append(case("alonzo", MUTATED, "replace", ["maxTxExUnits"],
                    {"memory": "x", "exUnitsMem": 10, "steps": 20}, "firstMalformed"))
    out.append(case("alonzo", MUTATED, "replace", ["maxTxExUnits"],
                    {"memory": WORD64_MAX + 1, "exUnitsMem": 10, "steps": 20}, "firstPastWord64"))
    out.append(case("alonzo", MUTATED, "replace", ["executionPrices"],
                    {"priceSteps": "x", "prSteps": half, "prMem": half}, "firstMalformed"))
    out.append(case("alonzo", MUTATED, "replace", ["executionPrices"],
                    {"priceSteps": 2, "prSteps": half, "prMem": half}, "decimalPrice"))
    # the ratios as objects and as decimals
    for key in ("a0", "rho", "tau", "decentralisationParam"):
        out.append(case("shelley", MUTATED, "replace", ["protocolParams", key], half, "ratioObject"))
        out.append(case("shelley", MUTATED, "replace", ["protocolParams", key], 1.5, "ratioAboveOne"))
    out.append(case("conway", MUTATED, "replace", ["minFeeRefScriptCostPerByte"], half, "ratioObject"))
    out.append(case("conway", MUTATED, "replace", ["poolVotingThresholds", "committeeNormal"], 0.5, "ratioDecimal"))
    out.append(case("conway", MUTATED, "replace", ["committee", "threshold"], 0.5, "ratioDecimal"))
    # the quorum is a Word64
    for value, label in ((2**31, "past31Bits"), (WORD64_MAX, "word64Max"), (WORD64_MAX + 1, "pastWord64")):
        out.append(case("shelley", MUTATED, "replace", ["updateQuorum"], value, label))
    # the Shelley parameters held as `CompactForm Coin` (a Word64, `CoinPerByte` for minFeeA), and
    # the Conway deposits, which the genesis holds as an unbounded `Coin` (#573)
    for key in ("minFeeA", "minFeeB", "keyDeposit", "poolDeposit", "minUTxOValue", "minPoolCost"):
        for value, label in ((-1, "negative"), (WORD64_MAX, "word64Max"), (WORD64_MAX + 1, "pastWord64")):
            out.append(case("shelley", MUTATED, "replace", ["protocolParams", key], value, label))
    for key in ("dRepDeposit", "govActionDeposit"):
        for value, label in ((-1, "negative"), (WORD64_MAX + 1, "pastWord64")):
            out.append(case("conway", MUTATED, "replace", [key], value, label))
    # the optional fields and the map entries, on files that have them
    staked = "devnet-lsq"
    out += [
        case("shelley", staked, "remove", ["staking"]),
        case("shelley", staked, "replace", ["staking"], "x", "wrongType"),
        case("shelley", staked, "replace", ["staking", "pools"], "x", "wrongType"),
        case("shelley", staked, "remove", ["extraConfig"]),
        case("shelley", staked, "replace", ["extraConfig"], "x", "wrongType"),
        case("alonzo", staked, "remove", ["extraConfig"]),
        case("alonzo", staked, "replace", ["extraConfig"], "x", "wrongType"),
        case("conway", staked, "remove", ["extraConfig"]),
        case("conway", staked, "replace", ["extraConfig"], "x", "wrongType"),
        case("conway", MUTATED, "replace", ["delegs"], {}, "empty"),
        case("conway", MUTATED, "replace", ["delegs"], "x", "wrongType"),
        case("conway", MUTATED, "replace", ["initialDReps"], {}, "empty"),
        case("conway", MUTATED, "replace", ["initialDReps"], "x", "wrongType"),
    ]
    delegate = next(iter(inputs.load(MUTATED, "shelley")["genDelegs"]))
    out += [
        case("shelley", MUTATED, "remove", ["genDelegs", delegate, "delegate"]),
        case("shelley", MUTATED, "replace", ["genDelegs", delegate, "vrf"], "00", "shortHash"),
        case("shelley", MUTATED, "replace", ["genDelegs"], {"00": inputs.load(MUTATED, "shelley")["genDelegs"][delegate]}, "shortKey"),
        case("shelley", MUTATED, "replace", ["initialFunds"], {"00": 1}, "badAddress"),
        case("shelley", MUTATED, "replace", ["initialFunds"],
             {"60" + "11" * 28: "x"}, "coinWrongType"),
        case("shelley", MUTATED, "replace", ["initialFunds"], {"60" + "11" * 28: 5}, "oneFund"),
    ]
    member = next(iter(inputs.load("leios-testnet", "conway")["committee"]["members"]))
    out += [
        case("conway", "leios-testnet", "replace", ["committee", "members", member], "x", "wrongType"),
        case("conway", "leios-testnet", "replace", ["committee", "members"], {"keyHash-00": 5}, "badCredential"),
        case("conway", MUTATED, "replace", ["constitution", "anchor", "url"], "x" * 129, "longUrl"),
        case("conway", MUTATED, "replace", ["constitution", "anchor", "dataHash"], "00", "shortHash"),
    ]
    return out


def generate(inputs):
    cases = [inputs.case(era, label, "none", []) for label, era in inputs.paths]
    for era in ERAS:
        cases.extend(mutations(inputs, era, inputs.load(MUTATED, era), MUTATED))
    cases.extend(specials(inputs))
    names = [c["name"] for c in cases]
    assert len(names) == len(set(names)), "case names must be unique"
    return cases


def apply(document, c):
    document = copy.deepcopy(document)
    if c["op"] == "none":
        return document
    *parents, last = c["path"]
    node = document
    for key in parents:
        node = node[key]
    if c["op"] == "remove":
        del node[last]
    else:
        node[last] = c["value"]
    return document


def oracle_input(c, documents):
    return {"name": c["name"], "kind": c["kind"], "input": apply(documents[c["base"]], c)}


def verify_packages(interface, plan):
    # GHC records the packages used to compile Main. Match those unit IDs to Cabal's source archives.
    deps = re.search(r"^direct package dependencies:([^\n]*(?:\n[ \t]+[^\n]*)*)", interface, re.MULTILINE)
    if not deps:
        raise ValueError("missing direct package dependencies in Main.hi")
    units = set(deps[1].split())
    for name, (version, _, digest) in PACKAGES.items():
        actual = [(row.get("pkg-version"), row.get("pkg-src-sha256")) for row in plan["install-plan"]
                  if row.get("id") in units and row.get("pkg-name") == name and row.get("component-name") == "lib"]
        if actual != [(version, digest)]:
            raise ValueError(f"oracle was not built against the pinned {name} source")


# Cabal's exec updates its plan cache, which is read-only here. Use the installed package database
# from the same Cabal store; verify the exact compiled units and their source archives below.
COMPILE = """set -eu
set -- "$(cabal path --store-dir)"/ghc-"$(ghc --numeric-version)"-*/package.db
test "$#" -eq 1
test -d "$1"
ghc -package-db "$1" -fforce-recomp -Wall -Werror -L/usr/local/lib -optl-Wl,-rpath,/usr/local/lib \
    -package cardano-ledger-shelley -package cardano-ledger-alonzo -package cardano-ledger-conway \
    -package aeson -package bytestring -outputdir /build /oracle/genesis-fields/Main.hs \
    -o /build/genesis-fields >&2
ghc --show-iface /build/Main.hi
"""


@contextmanager
def verified_image(tag):
    image = subprocess.check_output(["docker", "image", "inspect", tag, "--format", "{{.Id}}"], text=True).strip()
    if not IMAGE_ID.fullmatch(image):
        raise ValueError(f"invalid Docker image ID for {tag}")

    def read(entrypoint, *args):
        return subprocess.check_output([*DOCKER_RUN, "--entrypoint", entrypoint, image, *args])

    source = read("cat", "/oracle/genesis-fields/Main.hs")
    program_digest = hashlib.sha256(source).hexdigest()
    if program_digest != sha256(PROGRAM):
        raise ValueError("image Main.hs differs from the checked-out oracle")
    plan = json.loads(read("cat", "/oracle/context/dist-newstyle/cache/plan.json"))
    with tempfile.TemporaryDirectory() as build:
        interface = subprocess.check_output([*DOCKER_RUN, "--tmpfs", "/tmp", "-v", f"{build}:/build",
                                             "--entrypoint", "sh", image, "-ec", COMPILE]).decode()
        # GHC 9.10 uses MD5 for its source fingerprint. Provenance records SHA-256 of these bytes.
        fingerprint = hashlib.md5(source, usedforsecurity=False).hexdigest()
        if not re.search(rf"^  src_hash: {fingerprint}$", interface, re.MULTILINE):
            raise ValueError("compiled Main.hi does not match the verified Main.hs")
        verify_packages(interface, plan)
        yield image, program_digest, build


def run_image(cases, image, inputs, build):
    with tempfile.TemporaryDirectory() as scratch:
        (Path(scratch) / "in.json").write_text(json_text([oracle_input(c, inputs.documents) for c in cases]))
        output = subprocess.check_output([*DOCKER_RUN, "-v", f"{scratch}:/in:ro", "-v", f"{build}:/build:ro",
                                          "--entrypoint", "/build/genesis-fields", image, "/in/in.json"])
    results = []
    for case, verdict in zip(cases, json.loads(output, parse_float=Decimal), strict=True):
        if (case["name"], case["kind"]) != (verdict["name"], verdict["kind"]):
            raise ValueError(f"oracle verdict does not match case {case['name']}")
        results.append(dict(case, reference=verdict["reference"]))
    return results


def sha256(path):
    return hashlib.sha256((ROOT / path).read_bytes()).hexdigest()


def recorded():
    return [json.loads(line, parse_float=Decimal) for line in CASES_FILE.read_text().splitlines() if line]


def strip(c):
    return {k: v for k, v in c.items() if k != "reference"}


def provenance(image, count, tag, program_digest, inputs):
    return {
        "schemaVersion": 1,
        "scope": "Unchanged released FromJSON parsers of the Shelley, Alonzo and Conway genesis files: "
                 "whole repository genesis files, a single field removed or replaced, and values the types "
                 "decide; parser verdicts only, no state or rule execution",
        "image": tag,
        "imageId": image,
        "ledger": {"repository": "IntersectMBO/cardano-ledger", "revision": "f649f975",
                   "packages": {name: {"version": version, "revision": revision}
                                for name, (version, revision, _) in PACKAGES.items()}},
        "program": PROGRAM,
        "programSha256": program_digest,
        "bases": inputs.hashes,
        "cases": count,
    }


def verify_recorded(metadata, count, inputs):
    image = metadata.get("imageId")
    if not isinstance(image, str) or not IMAGE_ID.fullmatch(image):
        raise ValueError("invalid recorded Docker image ID")
    tag = metadata.get("image")
    if not isinstance(tag, str) or not tag:
        raise ValueError("missing recorded Docker image name")
    for field, expected in provenance(image, count, tag, sha256(PROGRAM), inputs).items():
        if metadata.get(field) != expected:
            raise ValueError(f"recorded {field} differs from the pinned oracle or its inputs")


def main():
    parser = argparse.ArgumentParser()
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--record", action="store_true")
    mode.add_argument("--replay", action="store_true")
    parser.add_argument("--image", default=IMAGE, help="local oracle image to verify and use for replay or recording")
    args = parser.parse_args()
    inputs = GenesisInputs()
    cases = generate(inputs)
    if args.record:
        with verified_image(args.image) as (image, program_digest, build):
            results = run_image(cases, image, inputs, build)
        metadata = provenance(image, len(results), args.image, program_digest, inputs)
        FIXTURE.mkdir(parents=True, exist_ok=True)
        CASES_FILE.write_text("".join(json_text(r, sort_keys=True) + "\n" for r in results))
        PROVENANCE.write_text(json.dumps(metadata, indent=2, sort_keys=True) + "\n")
        print(f"recorded {len(results)} cases")
        return 0
    rows = recorded()
    metadata = json.loads(PROVENANCE.read_text())
    if [strip(c) for c in rows] != json.loads(json_text(cases), parse_float=Decimal):
        print("the generated cases differ from the fixture: run --record", file=sys.stderr)
        return 1
    verify_recorded(metadata, len(cases), inputs)
    if args.replay:
        with verified_image(args.image) as (image, program_digest, build):
            if program_digest != metadata["programSha256"]:
                raise ValueError("replay image program digest differs from recorded provenance")
            fresh = run_image(cases, image, inputs, build)
        differing = [f["name"] for f, r in zip(fresh, rows, strict=True) if f["reference"] != r["reference"]]
        if differing:
            print(f"{len(differing)} verdicts differ: {differing[:5]}", file=sys.stderr)
            return 1
    print(f"{len(cases)} cases agree")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except ValueError as error:
        sys.exit(str(error))
