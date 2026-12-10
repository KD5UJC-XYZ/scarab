#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Reproduce the prepared-table comparison with a W49 ledger image and consensus clone."""

import argparse
import json
from pathlib import Path
import subprocess
import tempfile


HERE = Path(__file__).resolve().parent
CONSENSUS = "d6856cd1ef9bf303cd73798f5aff6032f555c5d6"
LEDGER = "7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f"
DIFF = "Ouroboros/Consensus/Ledger/Tables/Diff.hs"
PACKAGES = {
    "cardano-ledger-alonzo", "cardano-ledger-babbage", "cardano-ledger-binary",
    "cardano-ledger-core", "cardano-ledger-shelley", "cardano-slotting", "small-steps",
    "aeson", "base16-bytestring", "data-default", "microlens", "nothunks",
}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("consensus", type=Path, help="clone containing the pinned consensus commit")
    parser.add_argument("--image", required=True, help="W49 leios-testnet ledger oracle image")
    args = parser.parse_args()
    image = subprocess.check_output(
        ["docker", "image", "inspect", "--format", "{{.Id}}", args.image], text=True
    ).strip()
    docker = ["docker", "run", "--rm", "--network", "none"]
    plan = json.loads(subprocess.check_output([
        *docker, "--entrypoint", "cat", image, "/oracle/leios-testnet/dist-newstyle/cache/plan.json",
    ]))["install-plan"]
    units = {p["pkg-name"]: p for p in plan
             if p["pkg-name"] in PACKAGES and p.get("component-name", "lib") == "lib"}
    if units.keys() != PACKAGES:
        raise SystemExit("incomplete oracle dependency plan")
    for name, package in units.items():
        if name.startswith("cardano-ledger-") or name == "small-steps":
            source = package["pkg-src"]["source-repo"]
            if (source["location"], source["tag"]) != ("https://github.com/IntersectMBO/cardano-ledger", LEDGER):
                raise SystemExit(f"{name} is not the pinned ledger library")
    flags = [arg for name in sorted(units) for arg in ("-package-id", units[name]["id"])]
    with tempfile.TemporaryDirectory() as tmp:
        module = Path(tmp) / DIFF
        module.parent.mkdir(parents=True)
        module.write_bytes(subprocess.check_output([
            "git", "-C", args.consensus, "show", f"{CONSENSUS}:ouroboros-consensus/src/ouroboros-consensus/{DIFF}",
        ]))
        actual = subprocess.check_output([
            *docker, "-v", f"{HERE}:/case:ro", "-v", f"{tmp}:/consensus:ro", "--entrypoint", "sh", image,
            "-ec", 'cd /tmp; ghc -v0 -L/usr/local/lib -optl-Wl,-rpath,/usr/local/lib '
            '-package-db /root/.local/state/cabal/store/ghc-9.10.3-1be3/package.db '
            '-i/consensus -outputdir /tmp "$@" /case/Main.hs -o /tmp/oracle; '
            'exec /tmp/oracle /case/transactions.hex', "ghc-args", *flags,
        ])
    print(actual.decode().strip())
    if json.loads(actual) != json.loads((HERE / "result.json").read_bytes()):
        raise SystemExit("the reference result differs from result.json")


if __name__ == "__main__":
    main()
