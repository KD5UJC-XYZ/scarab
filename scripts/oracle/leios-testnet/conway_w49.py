# SPDX-License-Identifier: Apache-2.0
"""Authenticate the W49 source tree used for the Conway genesis and epoch probes."""
import hashlib
import subprocess
from pathlib import Path

from cleanup import container_labels
from project_pins import pinned

PROJECT = Path(__file__).with_name("cabal.project.w49")
# These source paths come from Cabal's two source-repository-package checkouts at PROJECT's pins.
HASHES = {
    "Shelley/Transition.hs": "5c24dcfa392e9f5af9e4316fabd653730dd3a8e01c9c5248c28002a03706a649",
    "Shelley/Genesis.hs": "27faa873822e63d45fa3db8ad660e4a4bfc465d31a2ef0d52824c8a537b831aa",
    "Conway/Transition.hs": "f71c44727ba75ad5fc900c454c16abfa6008a63638a133f28e66c6934ca56ab1",
    "StakePool.hs": "3619faea79d05ac6f6180e0ce8e95366eca90468447497e1c931ad14cf89e415",
    "SnapShots.hs": "a5c3af5b6879691afe0ebdce3c5a5a42ad7fea4abdb1c0dee7051311a7e5d40a",
    "Leios.hs": "90761a8248e8c8c25e5a13d3451a8a5cc594bd0bb78eabca079aced2764b73d1",
    "BLS12381/Internal.hs": "6b7969bd6e95a41320799ec6701d720728201b906949a724941f9cd694d8fb8c",
}


def sources(old, tick_hashes=None):
    hashes = HASHES | (tick_hashes or {})
    paths = {label: pattern for label, (pattern, _) in old.items() if label != "LeiosCommittee.hs"}
    paths["Leios.hs"] = "*/libs/cardano-ledger-core/src/Cardano/Ledger/State/Leios.hs"
    return {label: (path, hashes[label]) for label, path in paths.items()}


def authenticate(image_id, name):
    """Require the exact build project and clean native source checkouts at both of its commits."""
    script = """
set -eu
sha256sum cabal.project
for dir in dist-newstyle/src/*/; do
  test -z "$(git -C "$dir" status --porcelain --ignored --untracked-files=all)"
  git -C "$dir" rev-parse HEAD
done
"""
    result = subprocess.check_output(
        ["docker", "run", "--rm", "--name", name, *container_labels("oracle", name), "--network", "none",
         "--entrypoint", "sh", image_id, "-c", script], text=True).splitlines()
    if not result or result[0].split()[0] != hashlib.sha256(PROJECT.read_bytes()).hexdigest():
        raise SystemExit("W49 cabal project differs from the maintained pins")
    if sorted(result[1:]) != pinned(PROJECT):
        raise SystemExit("W49 image checkouts differ from the pinned project")
