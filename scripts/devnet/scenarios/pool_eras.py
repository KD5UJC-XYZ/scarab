# SPDX-License-Identifier: Apache-2.0
"""Forge with the third pool's credentials while two reference pools walk the Shelley-based eras."""
from contextlib import ExitStack
import json
import os
import shutil
import subprocess

from cleanup import container_labels
from .. import ntclocal
from ..cluster import freeze_classes, reference_args, scala_container, start_nodes, up_eras
from ..util import ENV, MAGIC, SINGLE_FOLLOWER, data_root, docker, in_ref, read_log, ref, scheduling_summary
from .pool import pool_topology
from .relay import SCALA_PORT

ERAS = ("shelley", "allegra", "mary", "alonzo", "babbage", "conway")


def pool_eras(args):
    if args.byron_epochs != 0:
        raise SystemExit("pool-eras starts in Shelley; --byron-epochs must be zero")
    root = data_root(args.name)
    if root.exists():
        raise SystemExit(f"{root} already exists")
    observer = f"{ENV}/socket/node1/sock"
    required = args.check_era or ERAS[:-1]
    log = SINGLE_FOLLOWER.log(root)
    producer = None

    cleanup = ExitStack()

    def acquire(name, path):
        path.mkdir(parents=True, exist_ok=False)
        created = path.stat()
        def remove_root():
            if path.exists() and not path.is_symlink() and os.path.samestat(created, path.stat()):
                shutil.rmtree(path)
        cleanup.callback(remove_root)
        (path / "genesis").mkdir()
        ref_id = docker("create", *reference_args(name)).stdout.strip()
        cleanup.callback(docker, "rm", "-f", ref_id, check=False)
        docker("start", ref_id)

    def reference_pools(name):
        ports = {n: int(in_ref(name, f"cat {ENV}/node-data/node{n}/port").stdout) for n in (1, 2)}
        pool_topology(name, (1, 2), ports)
        return start_nodes(name, (1, 2))

    def nodes_up(root):
        nonlocal producer
        keys = root / "keys"
        keys.mkdir(mode=0o700)
        for key in ("vrf.skey", "kes.skey", "opcert.cert"):
            with open(keys / key, "xb", opener=lambda path, flags: os.open(path, flags, 0o600)) as out:
                subprocess.run(["docker", "exec", ref(args.name), "cat", f"{ENV}/pools-keys/pool3/{key}"],
                               check=True, stdout=out)
        ports = json.loads((root / "ports.json").read_text())
        program = ["follow", "--genesis-dir", "/genesis", "--forge", "--listen", f"127.0.0.1:{SCALA_PORT}",
                   "--vrf-skey", "/keys/vrf.skey", "--kes-skey", "/keys/kes.skey", "--opcert", "/keys/opcert.cert"]
        for port in ports.values():
            program += ["--peer", f"127.0.0.1:{port}"]
        command = scala_container(args, root, freeze_classes(root), "xyz.kd5ujc.scarab.node.Main", program,
                                  mounts=[f"{root / 'genesis'}:/genesis:ro", f"{keys}:/keys"],
                                  name=SINGLE_FOLLOWER.container(args.name))
        # Docker assigns the ID before start. A name collision never enrolls the other container in cleanup.
        cid = docker("create", *container_labels("devnet", args.name), *command[1:]).stdout.strip()
        cleanup.callback(docker, "rm", "-f", cid, check=False)
        with log.open("w") as out:
            producer = subprocess.Popen(["docker", "start", "--attach", cid], stdout=out, stderr=subprocess.STDOUT)

    def running(*_):
        if producer is not None and producer.poll() is not None:
            raise SystemExit(f"Scala producer exited with {producer.returncode}")

    try:
        up_eras(args, on_nodes_up=nodes_up, on_tick=running, start_pools=reference_pools, acquire=acquire)
        running()
        with ntclocal.Session(ref(args.name), observer, MAGIC, deadline=180) as session:
            chain = ntclocal.chain_from_origin(session)
        events, _ = read_log(log)
        forged = {e["hash"] for e in events if e["event"] == "forged"}
        adopted = dict.fromkeys(ERAS, 0)
        for _, ident, item in chain:
            if ident.hex() in forged:
                wrapped, _ = ntclocal.decode(item, 0)
                tag, _ = ntclocal.decode(wrapped.value, 1)
                if not 2 <= tag <= 7:
                    raise RuntimeError(f"unexpected Scala-forged block tag {tag}")
                adopted[ERAS[tag - 2]] += 1
        invalid = [e for e in events if e["event"] in ("forgedInvalidBlock", "forgeDefect")]
        scheduling = scheduling_summary(events, log, args)
        print(json.dumps({"scheduling": scheduling, "scalaForged": len(forged), "adoptedByReference": adopted, "invalid": len(invalid)}), flush=True)
        limit = args.max_starvation_warnings
        if limit is not None and scheduling["cpuStarvationWarnings"] > limit:
            raise SystemExit(f"{scheduling['cpuStarvationWarnings']} cats-effect CPU-starvation warnings (allowed {limit})")
        if invalid or any(adopted[era] == 0 for era in required):
            failures = [e for e in events if e["event"] in ("forgeFailed", "nodeCannotForge", "forgedInvalidBlock", "forgeDefect")]
            for event in failures[-8:]:
                print(json.dumps(event), flush=True)
            raise SystemExit("per-era reference adoption gate failed")
    finally:
        cleanup.close()
        if producer is not None:
            producer.wait(timeout=30)
