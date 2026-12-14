# SPDX-License-Identifier: Apache-2.0
"""The Antithesis fork-tree reader roots a pool's first forged block at genesis in either spelling."""
import importlib.util
import json
from pathlib import Path
import unittest

MODULE = Path(__file__).resolve().parents[2] / "antithesis" / "pool" / "driver" / "forktree.py"
spec = importlib.util.spec_from_file_location("forktree", MODULE)
forktree = importlib.util.module_from_spec(spec)
spec.loader.exec_module(forktree)


def first_block(prev):
    block = "ab" * 32
    forged = {"ns": "Forge.Loop.ForgedBlock", "data": {"block": block, "blockNo": 0, "blockPrev": prev}}
    added = {"ns": "ChainDB.AddBlockEvent.AddedToCurrentChain", "data": {"newtip": f"{block}@120"}}
    state = {"parents": {}, "numbers": {}, "tips": {}}
    for line in (forged, added):
        forktree.absorb(state, "pool1", json.dumps(line))
    return forktree.depths(state)


class GenesisSpellings(unittest.TestCase):
    def test_cardano_nodes_and_the_specifications_spelling_both_root_the_chain(self):
        # cardano-node writes `GenesisHash`; Scarab's cardano-format log writes the specification's `genesis`
        for prev in ("GenesisHash", "genesis"):
            with self.subTest(prev=prev):
                result = first_block(prev)
                self.assertEqual(result["pools"], {"pool1": 0})
                self.assertEqual(result["forgedOnLongest"], {"pool1": 1})


if __name__ == "__main__":
    unittest.main()
