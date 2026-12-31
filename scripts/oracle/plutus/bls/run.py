#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Answer the BLS12-381 cases of a fixture with the pinned Haskell builtin modules and record the answers."""
import argparse
from collections import Counter
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import re
import subprocess

IMAGE = "scarab-plutus-bls-oracle:local"
BASE = "scarab-plutus175-oracle:local"
PINS = {
    "plutusCommit": "507cab8cf6192e5143f12be5b2d3005a2928dc6d",
    "blstCommit": "6d960cd05d6fe2b5bc9ba161edf0c1a131b87c4c",
    "blstVersion": "0.3.15",
    "blstFlags": "-D__BLST_PORTABLE__",
    "cardanoCryptoClass": "2.5.0.0",
}
HARNESS = "scripts/oracle/plutus/bls"
HARNESS_IN_IMAGE = "/source/scarab-oracle/Main.hs"
REFUSALS = {"BadEncoding", "PointNotOnCurve", "PointNotInGroup", "DstTooBig", "ScalarOutOfBounds"}
POINT_HEX = {"g1": 96, "g2": 192}
SECONDS = 1800


def dump(value):
    return json.dumps(value, separators=(",", ":"), ensure_ascii=False)


def sha256(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def image_id(image):
    return subprocess.check_output(["docker", "image", "inspect", image, "--format", "{{.Id}}"], text=True).strip()


def container(owner, entrypoint, *arguments):
    labels = ["--label", "xyz.kd5ujc.scarab.kind=oracle", "--label", f"xyz.kd5ujc.scarab.owner={owner}"]
    return ["docker", "run", "--rm", "-i", "--network", "none", *labels, "--entrypoint", entrypoint, IMAGE, *arguments]


def check_harness(harness, owner):
    """The image must hold the harness whose hash the manifest records."""
    built = subprocess.check_output(container(owner, "sha256sum", HARNESS_IN_IMAGE), text=True).split()[0]
    if built != sha256(harness):
        raise ValueError(f"{IMAGE} was built from another {harness.name}: build it again")


def execute(requests, raw, owner):
    command = container(owner, "timeout", str(SECONDS), "/usr/local/bin/scarab-plutus-oracle")
    with requests.open("rb") as inputs, raw.open("wb") as results:
        subprocess.run(command, stdin=inputs, stdout=results, check=True)


def kinds(request, row):
    """The query kind and the answer kind of one case, or an error for an answer its query cannot have."""
    if row.keys() != {"id", "answer"} or row["id"] != request["id"] or len(row["answer"]) != 1:
        raise ValueError((request["id"], row))
    [(query, arguments)] = request["query"].items()
    [(kind, value)] = row["answer"].items()
    if kind == "refused":
        valid = value in REFUSALS
    elif query == "compress":
        valid = kind == "point" and re.fullmatch(f"[0-9a-f]{{{POINT_HEX[arguments[0]]}}}", value)
    else:
        valid = kind == "verdict" and isinstance(value, bool)
    if not valid:
        raise ValueError((request["id"], row))
    return query, f"{kind}/{value}" if kind != "point" else kind


def pair_up(requests, rows):
    if len(rows) != len(requests):
        raise ValueError(f"{len(rows)} answers for {len(requests)} requests")
    if len({request["id"] for request in requests}) != len(requests):
        raise ValueError("a request id is used twice")
    return [kinds(request, row) for request, row in zip(requests, rows)]


def read_lines(path):
    # Not splitlines(), which also ends a line at characters that JSON allows inside a string.
    text = path.read_text(encoding="utf-8")
    if not text.endswith("\n"):
        raise ValueError(f"{path} does not end with a newline")
    return [json.loads(line) for line in text[:-1].split("\n")]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--fixtures", type=Path, default=Path("fixtures/reference/plutus-bls"))
    parser.add_argument("--evidence", type=Path, required=True)
    parser.add_argument("--owner", default="plutus-bls")
    args = parser.parse_args()
    args.evidence.mkdir(parents=True, exist_ok=True)
    root = Path(__file__).resolve().parents[4]
    harness = [root / HARNESS / name for name in ("Main.hs", "Dockerfile", "run.py")]
    check_harness(harness[0], args.owner)
    source, raw = args.fixtures / "requests.jsonl", args.evidence / "raw.jsonl"
    requests = read_lines(source)
    execute(source, raw, args.owner)
    rows = read_lines(raw)
    counted = pair_up(requests, rows)
    (args.fixtures / "answers.jsonl").write_text("".join(dump(row) + "\n" for row in rows), encoding="utf-8")
    manifest = {
        **PINS,
        "sourceCommit": subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=root, text=True).strip(),
        "oracleImage": image_id(IMAGE),
        "oracleBaseImage": image_id(BASE),
        "requests": len(requests),
        "queries": dict(sorted(Counter(query for query, _ in counted).items())),
        "answers": dict(sorted(Counter(kind for _, kind in counted).items())),
        "answersByQuery": dict(sorted(Counter(f"{query}: {kind}" for query, kind in counted).items())),
        "sha256": {name: sha256(args.fixtures / name) for name in ("requests.jsonl", "answers.jsonl")},
        "toolSha256": {str(path.relative_to(root)): sha256(path) for path in harness},
        "rawSha256": sha256(raw),
        "dateUtc": datetime.now(timezone.utc).isoformat(),
    }
    (args.fixtures / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")
    provenance = {
        "schemaVersion": 1,
        "scope": "Resulting point, boolean or refusal of BLS12-381 expressions under the unmodified "
                 "PlutusCore.Crypto.BLS12_381 modules; synthetic cases, not chain scripts; no budgets",
        "plutusSourceCommit": PINS["plutusCommit"],
        "measuredAt": manifest["dateUtc"][:10],
        "network": "none",
        "requests": len(requests),
        "imageId": manifest["oracleImage"],
        "baseImageId": manifest["oracleBaseImage"],
        "harnessSha256": manifest["toolSha256"][f"{HARNESS}/Main.hs"],
        "requestsSha256": manifest["sha256"]["requests.jsonl"],
        "answersSha256": manifest["sha256"]["answers.jsonl"],
    }
    (args.fixtures / "provenance.json").write_text(json.dumps(provenance, indent=1) + "\n")
    print(json.dumps({key: manifest[key] for key in ("requests", "queries", "answers")}, indent=2))


if __name__ == "__main__":
    main()
