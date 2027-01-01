#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Runs the oracle of Dijkstra transactions on one build's ledger and compares or records its fixture.

    python3 scripts/oracle/dijkstra-mempool/run.py leios|12.0 [--record]

The image with the build's packages comes first (README.md). The harness is compiled and run without a network,
and not at all in an image whose package plan is not the recorded one (`cabal.project`, its freeze file and `sources.txt`).

What the harness writes repeats the whole state after in every case. The fixture keeps of it what differs from the state
before, `[bytes kept from its start, the bytes between in hex, bytes kept from its end]`, and `"same"` in a block where the
submission's is the same. It leaves out the failures as Haskell shows them, which are for reading a run.
"""

import argparse
import gzip
import json
import pathlib
import subprocess
import sys

ROOT = pathlib.Path(__file__).resolve().parents[3]
HERE = pathlib.Path(__file__).resolve().parent
GENESIS = "fixtures/reference/dijkstra-epoch-w49/image-genesis"
IMAGES = {"leios": "scarab-dijkstra-mempool-leios-deps:local", "12.0": "scarab-dijkstra-mempool-r12-deps:local"}
PLANS = {"leios": "leios", "12.0": "r12"}
FIXTURES = {
    "leios": ROOT / "fixtures/reference/dijkstra-mempool/leios.jsonl.gz",
    "12.0": ROOT / "fixtures/reference/dijkstra-mempool/release-12.0.jsonl.gz",
}


def measured(build: str) -> str:
    files = " ".join(f"/genesis/{era}-genesis.json" for era in ("byron", "shelley", "alonzo", "conway", "dijkstra"))
    script = (
        f"for f in cabal.project cabal.project.freeze sources.txt; do cmp /src/{PLANS[build]}/$f $f >&2 || "
        "{ echo 'the image has another package plan than the recorded one' >&2; exit 1; }; done && "
        "cp /src/Main.hs harness/Main.hs && cp /src/harness.cabal harness/scarab-dijkstra-mempool-oracle.cabal && "
        "cabal build -v1 scarab-dijkstra-mempool-oracle --offline --extra-lib-dirs=/usr/local/lib >&2 && "
        f'"$(cabal list-bin scarab-dijkstra-mempool-oracle --offline)" {build} {files}'
    )
    run = subprocess.run(
        ["docker", "run", "--rm", "--network", "none", "--cpus", "6", "--entrypoint", "bash", "-v", f"{HERE}:/src:ro",
         "-v", f"{ROOT / GENESIS}:/genesis:ro", IMAGES[build], "-c", script],
        stdout=subprocess.PIPE, text=True, check=True,
    )
    return run.stdout


def splice(before: str, after: str) -> list:
    shorter = min(len(before), len(after)) // 2
    head = 0
    while head < shorter and before[2 * head:2 * head + 2] == after[2 * head:2 * head + 2]:
        head += 1
    tail = 0
    while tail < shorter - head and before[len(before) - 2 * tail - 2:len(before) - 2 * tail] == after[len(after) - 2 * tail - 2:len(after) - 2 * tail]:
        tail += 1
    return [head, after[2 * head:len(after) - 2 * tail], tail]


def condensed(output: str) -> str:
    lines, before = [], ""
    for line in map(json.loads, output.splitlines()):
        if "state" in line:
            before = line["state"]
        else:
            submitted, block = line["submitted"], line["inBlock"]
            same = "accepted" in submitted and submitted == block
            for answer in (submitted, block):
                answer.pop("shown", None)
                if "accepted" in answer:
                    answer["accepted"] = splice(before, answer["accepted"])
            if same:
                line["inBlock"] = {"accepted": "same"}
        lines.append(json.dumps(line, separators=(",", ":")))
    return "\n".join(lines) + "\n"


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("build", choices=sorted(IMAGES))
    parser.add_argument("--record", action="store_true", help="write the fixture instead of comparing with it")
    args = parser.parse_args()
    found, fixture = condensed(measured(args.build)), FIXTURES[args.build]
    if args.record:
        fixture.parent.mkdir(parents=True, exist_ok=True)
        fixture.write_bytes(gzip.compress(found.encode(), mtime=0))
        print(f"recorded {len(found.splitlines())} lines in {fixture.relative_to(ROOT)}")
    elif gzip.decompress(fixture.read_bytes()).decode() == found:
        print(f"{len(found.splitlines())} lines are those of {fixture.relative_to(ROOT)}")
    else:
        sys.exit(f"the run differs from {fixture.relative_to(ROOT)}")


if __name__ == "__main__":
    main()
