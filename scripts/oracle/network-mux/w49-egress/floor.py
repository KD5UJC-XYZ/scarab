#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Write the w51 floor observer's sources to a directory: the complete `Egress/Floor.hs` of
ouroboros-network b658ab88, the tier definitions it imports, cut verbatim from `Mux/Types.hs`, and
`FloorCases.hs`. The source tree is read only.

    floor.py NETWORK_SOURCE OUTPUT
    cd OUTPUT && ghc -XGHC2021 -package containers Main.hs -o floor && ./floor > floor-w51.tsv
"""

import hashlib
from pathlib import Path
import sys

SOURCES = {
    "Egress/Floor.hs": "7b1b88e2ab8a0d43ba6630db1ef64a2f7c636b6604898cc1d474190bb52019f5",
    "Types.hs": "d7d92e7ee4990d0c79dada90d1a73743bd3e75a82fded1e7a78de8f569fb9b10",
}


def main():
    mux, output = Path(sys.argv[1]) / "network-mux/src/Network/Mux", Path(sys.argv[2])
    source = {}
    for name, expected in SOURCES.items():
        data = (mux / name).read_bytes()
        if hashlib.sha256(data).hexdigest() != expected:
            raise ValueError(f"{name} differs from ouroboros-network b658ab88")
        source[name] = data.decode()
    types = source["Types.hs"]
    tiers = types[types.index("data Tier = "):types.index("-- | Where a bearer without a rank queues")]
    target = output / "Network/Mux"
    (target / "Egress").mkdir(parents=True, exist_ok=True)
    (target / "Egress/Floor.hs").write_text(source["Egress/Floor.hs"])
    (target / "Types.hs").write_text(
        "module Network.Mux.Types (Tier (..), tierNumber, numberTier) where\nimport Data.Word (Word8)\n\n" + tiers)
    (output / "Main.hs").write_text((Path(__file__).parent / "FloorCases.hs").read_text())


if __name__ == "__main__":
    main()
