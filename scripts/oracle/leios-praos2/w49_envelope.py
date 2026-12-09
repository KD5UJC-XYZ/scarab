#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Replay the unmodified W49 consensus envelope checks on maintained header bytes."""
import argparse
import datetime
import hashlib
import json
from pathlib import Path
import subprocess
import sys
import tempfile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
sys.path.insert(0, str(ROOT / "scripts"))
from cleanup import container_labels

sys.path.insert(0, str(ROOT / "scripts/oracle/leios-testnet"))
from conway_w49 import authenticate

CONSENSUS = "d6856cd1ef9bf303cd73798f5aff6032f555c5d6"
LEDGER = "7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f"
CHECKS = "Ouroboros/Consensus/Shelley/Protocol/EnvelopeChecks.hs"
MODULE = f"ouroboros-consensus-cardano/src/shelley/{CHECKS}"
FIXTURE = ROOT / "fixtures/reference/leios-praos2-envelope-w49"
W44 = ROOT / "fixtures/reference/leios-praos2/cases.jsonl"
W49 = ROOT / "fixtures/dijkstra-devnet-w49/headers.tsv"
PROJECT = ROOT / "scripts/oracle/leios-testnet/cabal.project.w49"
CODEC = "libs/cardano-protocol/src/Cardano/Protocol/Leios/BlockHeader.hs"
TAG = "scarab-leios-testnet-w49:local"


def digest(data):
    return hashlib.sha256(data).hexdigest()


def inputs():
    cases = (json.loads(line) for line in W44.read_text().splitlines())
    [size_case] = [row for row in cases if row["name"] == "header-size-before-body"]
    rows = [[size_case["name"], size_case["header"], True, False]]
    for line in W49.read_text().splitlines()[1:]:
        tag, number, _, _, raw = line.split("\t")
        if tag == "8":
            rows.append([f"w49-block-{number}", raw, False, False])
    if len(rows) != 14:
        raise ValueError(f"expected the historical size case and all 13 W49 Dijkstra headers, got {len(rows)}")
    rows.append(["w49-obsolete", rows[1][1], False, True])
    return rows


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--record", action="store_true")
    parser.add_argument("--consensus", required=True, type=Path, help="Git checkout containing the pinned commit")
    parser.add_argument("--name", default="w49-praos2-envelope")
    args = parser.parse_args()
    image = subprocess.check_output(["docker", "image", "inspect", TAG, "--format", "{{.Id}}"], text=True).strip()
    authenticate(image, args.name)
    module = subprocess.check_output(["git", "-C", str(args.consensus), "show", f"{CONSENSUS}:{MODULE}"])
    with tempfile.TemporaryDirectory(prefix="w49-envelope-") as tmp:
        p = Path(tmp) / CHECKS
        p.parent.mkdir(parents=True)
        p.write_bytes(module)
        command = (
            "set -euo pipefail\n"
            "sha256sum -c <(echo \"$1  cabal.project\") >&2\n"
            'matches=(dist-newstyle/src/*/"$2"); test "${#matches[@]}" = 1\n'
            'dir="${matches[0]%/"$2"}"; test "$(git -C "$dir" rev-parse HEAD)" = "$3"\n'
            'git -C "$dir" diff --quiet HEAD -- "$2"\n'
            'sha256sum "${matches[0]}" >&2\n'
            "cabal exec -- ghc -Wall -Werror -L/usr/local/lib -optl-Wl,-rpath,/usr/local/lib "
            "-package cardano-protocol -package cardano-ledger-shelley -package cardano-ledger-binary "
            "-package cardano-ledger-core -package cardano-crypto-class -package nothunks -package mtl "
            "-package aeson -package base16-bytestring -package bytestring -package text "
            "-i/native -outputdir /build /probe/EnvelopeW49.hs -o /build/oracle >&2\n"
            "exec /build/oracle"
        )
        run = subprocess.run(
            ["docker", "run", "--rm", "-i", "--name", args.name, *container_labels("oracle", args.name),
             "--network", "none", "--cpus", "2", "--memory", "4g", "--tmpfs", "/build:exec",
             "-v", f"{HERE}:/probe:ro", "-v", f"{tmp}:/native:ro", "--entrypoint", "bash", image,
             "-c", command, "--", digest(PROJECT.read_bytes()), CODEC, LEDGER],
            input=json.dumps(inputs()).encode(), capture_output=True, check=False)
        if run.returncode:
            raise SystemExit(run.stderr.decode())
    rows = [json.loads(line) for line in run.stdout.splitlines()]
    if len(rows) != 57:
        raise SystemExit(f"expected one historical case and 56 W49 envelope verdicts, got {len(rows)}")
    serialized = "".join(json.dumps(row, sort_keys=True) + "\n" for row in rows).encode()
    path = FIXTURE / "cases.jsonl"
    if not args.record:
        if serialized != path.read_bytes():
            raise SystemExit("native W49 envelope results differ")
    else:
        FIXTURE.mkdir(exist_ok=True)
        path.write_bytes(serialized)
        provenance = dict(schemaVersion=1,capturedAt=datetime.datetime.now(datetime.timezone.utc).date().isoformat(),
                          consensusSourceCommit=CONSENSUS,ledgerSourceCommit=LEDGER,image=TAG,imageId=image,
                          consensusFile=MODULE,consensusSourceSha256=digest(module),
                          cabalProjectSha256=digest(PROJECT.read_bytes()),cases=len(rows),casesSha256=digest(serialized),
                          inputsSha256={str(p.relative_to(ROOT)):digest(p.read_bytes()) for p in [W49,W44]},
                          sourceCheckSha256=digest((PROJECT.parent / "conway_w49.py").read_bytes()),
                          harnessSha256=digest((HERE / "EnvelopeW49.hs").read_bytes()),
                          runnerSha256=digest(Path(__file__).read_bytes()),
                          scope="W49 native header identity, sizes and consensus additional envelope checks; no VRF, KES or header-state transition.")
        (FIXTURE / "provenance.json").write_text(json.dumps(provenance, indent=2)+"\n")
    print(f"Compared {len(rows)} native W49 envelope verdicts")


if __name__ == "__main__":
    main()
