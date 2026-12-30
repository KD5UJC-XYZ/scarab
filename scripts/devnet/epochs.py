# SPDX-License-Identifier: Apache-2.0
"""The epoch of a slot on a devnet's chain, by its genesis files: independent of what either node says of it."""
import json
from typing import NamedTuple


class Epochs(NamedTuple):
    """`byron` epochs of `byron_slots` slots, ten times the Byron `k`, then epochs of `slots`."""
    byron: int
    byron_slots: int
    slots: int

    def of(self, slot):
        start = self.byron * self.byron_slots
        return slot // self.byron_slots if slot < start else self.byron + (slot - start) // self.slots


def of_run(root):
    """The `Epochs` of the devnet whose genesis files are in `root/genesis`; one that starts after Byron has none of
    its epochs."""
    def read(name):
        file = root / "genesis" / name
        return json.loads(file.read_text()) if file.exists() else {}
    byron = read("configuration.yaml").get("TestShelleyHardForkAtEpoch", 0)
    return Epochs(byron, 10 * read("byron-genesis.json")["protocolConsts"]["k"] if byron else 0,
                  read("shelley-genesis.json")["epochLength"])
