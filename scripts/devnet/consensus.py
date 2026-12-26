# SPDX-License-Identifier: Apache-2.0
"""Select the Scala node's consensus mode without changing the reference pools."""
import json
import os
from .util import SINGLE_FOLLOWER


def write_whole(path, text):
    """Write `path` so that a reader sees the old file or the new one, never a part."""
    part = path.with_name(f".{path.name}.{os.getpid()}")
    part.write_text(text)
    part.replace(path)


# The node configuration's names in a `--genesis-dir`, in the order the node looks for them
# (`NodeSetup.ConfigNames`): `up` and `up-eras` write `configuration.yaml`, `up-dijkstra` `config.json`.
CONFIG_NAMES = ("configuration.yaml", "configuration.json", "config.json")


def needs_database(reference_build):
    """Whether the Scala node starts only with `--db` as `reference_build` (None: the node's default, 11.1): the
    builds after 11.2 keep the endorser-block store in the database directory."""
    return reference_build not in (None, "11.1", "11.2")


def genesis_configuration(root):
    """The node configuration the follower reads from the run's genesis directory, as the node finds it."""
    genesis = root / "genesis"
    found = next((genesis / name for name in CONFIG_NAMES if (genesis / name).is_file()), None)
    if found is None:
        raise SystemExit(f"{genesis} has no node configuration (one of {', '.join(CONFIG_NAMES)})")
    return found


def configuration(root, mode, ports=(), site=SINGLE_FOLLOWER):
    """Write a separate configuration only when a mode was explicitly requested."""
    if mode is None:
        return []
    config = json.loads(genesis_configuration(root).read_text())
    config["ConsensusMode"] = mode
    # The reference template's paths belong to its container. The follower chooses its own
    # database with --db and starts no Unix listener; relay supplies an explicit mounted socket.
    for key in ("SocketPath", "DatabasePath"):
        config.pop(key, None)
    path = root / "genesis" / f"{site.named('scala-consensus-configuration')}.json"
    write_whole(path, json.dumps(config, indent=2))
    flags = ["--config", f"/genesis/{path.name}"]
    if mode == "GenesisMode":
        flags += trusted_pools(root, ports, site=site)
    return flags


def trusted_pools(root, ports, site=SINGLE_FOLLOWER):
    """The private reference pools satisfy this run's honest-availability assumption.

    CLI peers are deliberately untrusted in Scarab. Genesis therefore needs an explicit
    topology identifying these controlled local pools, just as the reference does.
    """
    ports = list(ports)
    if not ports:
        raise ValueError("Genesis devnet needs at least one controlled reference pool")
    topology = {"bootstrapPeers": None, "publicRoots": [], "useLedgerAfterSlot": -1,
                "localRoots": [{"accessPoints": [{"address": "127.0.0.1", "port": port} for port in ports],
                                "advertise": False, "behindFirewall": False, "trustable": True,
                                "diffusionMode": "InitiatorAndResponder",
                                "hotValency": len(ports), "warmValency": len(ports)}]}
    path = root / "genesis" / f"{site.named('scala-consensus-topology')}.json"
    write_whole(path, json.dumps(topology, indent=2))
    return ["--topology", f"/genesis/{path.name}"]


def arguments(args):
    """The scenario's options that the `follow` process it starts takes too: the consensus mode and the build the
    Scala node mirrors."""
    mode = getattr(args, "consensus_mode", None)
    build = getattr(args, "reference_build", None)
    return [*(["--consensus-mode", mode] if mode is not None else []),
            *(["--reference-build", build] if build is not None else [])]
