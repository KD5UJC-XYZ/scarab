# SPDX-License-Identifier: Apache-2.0
"""Forge with the third pool's credentials while two reference pools walk the Shelley-based eras."""
from contextlib import ExitStack, suppress
import fcntl
import json
import os
import shutil
import subprocess
import sys
import time
import uuid

from cleanup import container_labels
from .. import ntclocal, ntcquery
from ..cluster import (acquire_database_leases, create_scala_container, find_overlapping_mounts, freeze_classes,
                       freeze_classes_owned, open_owned_file, owns_run_dir, reference_args, remove_by_cid_or_launch,
                       scala_container, start_nodes, teardown_lock, up_eras, write_owned_bytes)
from ..util import ENV, MAGIC, SINGLE_FOLLOWER, data_root, docker, in_ref, read_log, ref, scheduling_summary
from .pool import (DEVNET_SCALUS_FORGE_MAIN, SHIPPING_MAIN, pool_topology,
                   verify_shipping_cli_refuses_scalus_forging)
from .relay import SCALA_PORT

ERAS = ("shelley", "allegra", "mary", "alonzo", "babbage", "conway")
CONWAY_WAIT_SECONDS = 90  # bounded observation window when `--check-era conway` is requested
CONWAY_POLL_SECONDS = 3


def count_adopted_by_era(chain, forged):
    """Count Scala-forged blocks on the reference chain, grouped by Shelley..Conway era."""
    adopted = dict.fromkeys(ERAS, 0)
    for _, ident, item in chain:
        if ident.hex() in forged:
            wrapped, _ = ntclocal.decode(item, 0)
            tag, _ = ntclocal.decode(wrapped.value, 1)
            if not 2 <= tag <= 7:
                raise RuntimeError(f"unexpected Scala-forged block tag {tag}")
            adopted[ERAS[tag - 2]] += 1
    return adopted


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
    unremoved = []
    ref_owner = {"launch": "", "cid": ""}

    def remove_role(state):
        if state.get("removed"):
            return
        ok, problem = remove_by_cid_or_launch(state["cid"], state["token"], docker_fn=docker)
        if not ok:
            unremoved.append(state["cid"] or state["token"])
            print(f"warning: could not confirm removal for launch {state['token']} ({problem}); "
                  f"preserving {root}", file=sys.stderr, flush=True)

    def acquire(name, path):
        with teardown_lock(name, path) as lock_fd:
            path.mkdir(parents=True, exist_ok=False)
            created = path.stat()
            def remove_root():
                if unremoved or not path.exists() or path.is_symlink() or not os.path.samestat(created, path.stat()):
                    return
                from . import e2e as e2e_scenario
                try:
                    with teardown_lock(name, path):
                        site_locks = e2e_scenario._acquire_site_locks(
                            path, wait_seconds=0.0, action="remove pool-eras directory"
                        )
                        try:
                            if not path.exists() or path.is_symlink() or not os.path.samestat(created, path.stat()):
                                return
                            if ref_owner["launch"] and not owns_run_dir(path, "ref.launch", ref_owner["launch"]):
                                return
                            mount_problems = find_overlapping_mounts(path, docker_fn=docker)
                            if mount_problems:
                                print(f"warning: preserving {path}: {'; '.join(mount_problems)}",
                                      file=sys.stderr, flush=True)
                                return
                            with acquire_database_leases(path):
                                shutil.rmtree(path)
                        finally:
                            for fd in site_locks:
                                os.close(fd)
                except SystemExit as exc:
                    print(f"warning: preserving {path}: {exc}", file=sys.stderr, flush=True)
            cleanup.callback(remove_root)
            (path / "genesis").mkdir()
            ref_launch = uuid.uuid4().hex
            ref_owner["launch"] = ref_launch
            (path / "ref.launch").write_text(ref_launch + "\n")
            ref_state = {"cid": "", "token": ref_launch}
            cleanup.callback(remove_role, ref_state)
            ref_id = docker("create", *reference_args(name, launch_id=ref_launch),
                            pass_fds=(lock_fd,)).stdout.strip()
            ref_state["cid"] = ref_id
            ref_owner["cid"] = ref_id
            if ref_id:
                (path / "ref.cid").write_text(ref_id + "\n")
            docker("start", ref_id)
            return ref_id, ref_launch

    def reference_pools(name):
        target = ref_owner["cid"] or None
        ports = {n: int(in_ref(name, f"cat {ENV}/node-data/node{n}/port", container=target).stdout) for n in (1, 2)}
        if target:
            pool_topology(name, (1, 2), ports, container=target)
            return start_nodes(name, (1, 2), container=target)
        pool_topology(name, (1, 2), ports)
        return start_nodes(name, (1, 2))

    def nodes_up(root):
        nonlocal producer
        keys = root / "keys"
        ref_target = ref_owner["cid"] or ref(args.name)
        if ref_owner["launch"]:
            with teardown_lock(args.name, root):
                if not owns_run_dir(root, "ref.launch", ref_owner["launch"]):
                    raise SystemExit(f"{root} is no longer owned by launch {ref_owner['launch']}")
                keys.mkdir(mode=0o700)
        else:
            keys.mkdir(mode=0o700)
        for key in ("vrf.skey", "kes.skey", "opcert.cert"):
            raw = subprocess.run(["docker", "exec", ref_target, "cat", f"{ENV}/pools-keys/pool3/{key}"],
                                 capture_output=True, check=True).stdout
            if ref_owner["launch"]:
                write_owned_bytes(args.name, root, ref_owner["launch"], keys / key, raw, mode=0o600)
            else:
                with open(keys / key, "xb", opener=lambda path, flags: os.open(path, flags, 0o600)) as out:
                    out.write(raw)
        ports = json.loads((root / "ports.json").read_text())
        program = ["follow", "--genesis-dir", "/genesis", "--forge", "--listen", f"127.0.0.1:{SCALA_PORT}",
                   "--vrf-skey", "/keys/vrf.skey", "--kes-skey", "/keys/kes.skey", "--opcert", "/keys/opcert.cert"]
        for port in ports.values():
            program += ["--peer", f"127.0.0.1:{port}"]
        plutus_vm = getattr(args, "plutus_vm", None)
        if plutus_vm is not None:
            program += ["--plutus-vm", plutus_vm]
        mounts = [f"{root / 'genesis'}:/genesis:ro", f"{keys}:/keys"]
        scala_launch = uuid.uuid4().hex
        node_classes = root / f"classes-{scala_launch}"
        node_classpath = freeze_classes_owned(
            args.name, root, ref_owner["launch"], frozen=node_classes, freeze_fn=freeze_classes
        )
        if plutus_vm == "scalus":
            refused_ok, cli_refusal = verify_shipping_cli_refuses_scalus_forging(
                args, root, node_classpath, program, mounts,
                expected_launch=ref_owner["launch"],
                ref_target=ref_owner["cid"] or None,
                enroll=lambda st: cleanup.callback(remove_role, st),
                classes=node_classes,
            )
            print(json.dumps({"shippingCliForgingRefused": cli_refusal}), flush=True)
            if not refused_ok:
                raise SystemExit(
                    f"shipping Main CLI did not refuse --forge with --plutus-vm scalus as required: {cli_refusal}")
            tools_classes = root / f"classes-tools-{scala_launch}"
            launch_classpath = freeze_classes_owned(
                args.name, root, ref_owner["launch"], frozen=tools_classes, module="tools",
                freeze_fn=freeze_classes,
            )
            main_class = DEVNET_SCALUS_FORGE_MAIN
            launch_classes = tools_classes
        else:
            launch_classpath = node_classpath
            main_class = SHIPPING_MAIN
            launch_classes = node_classes
        command = scala_container(args, root, launch_classpath, main_class, program,
                                  mounts=mounts, name=SINGLE_FOLLOWER.container(args.name), classes=launch_classes,
                                  launch_id=scala_launch, ref_target=ref_owner["cid"] or None)
        # Hold teardown lock + follower site lock across ownership verification, live-follower checks,
        # token write, `docker create`, and CID record; register launch-token recovery BEFORE calling
        # Docker so an interrupted create still cleans up or preserves `root`.
        prod_state = {"cid": "", "token": scala_launch}
        cid, _ = create_scala_container(
            args, root, command, launch_id=scala_launch,
            extra_args=container_labels("devnet", args.name),
            expected_launch=ref_owner["launch"] or None,
            on_enroll=lambda _t: cleanup.callback(remove_role, prod_state),
            docker_fn=docker,
        )
        prod_state["cid"] = cid
        log_ctx = (open_owned_file(args.name, root, ref_owner["launch"], log, "a")
                   if ref_owner["launch"] else log.open("a"))
        with log_ctx as out:
            producer = subprocess.Popen(["docker", "start", "--attach", cid], stdout=out, stderr=subprocess.STDOUT)

    def running(*_):
        if producer is not None and producer.poll() is not None:
            raise SystemExit(f"Scala producer exited with {producer.returncode}")

    succeeded = False
    try:
        up_eras(args, on_nodes_up=nodes_up, on_tick=running, start_pools=reference_pools, acquire=acquire)
        running()
        chain = None
        if "conway" in required:
            deadline = time.monotonic() + CONWAY_WAIT_SECONDS
            while True:
                try:
                    with ntclocal.Session(ref(args.name), observer, MAGIC, until=deadline) as session:
                        chain = ntclocal.chain_from_origin(session)
                except ntcquery.Deadline:
                    if chain is None:
                        raise
                    break
                events, _ = read_log(log)
                forged = {e["hash"] for e in events if e["event"] == "forged"}
                adopted = count_adopted_by_era(chain, forged)
                if adopted["conway"] > 0:
                    break
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    break
                running()
                time.sleep(min(CONWAY_POLL_SECONDS, remaining))
        else:
            with ntclocal.Session(ref(args.name), observer, MAGIC, deadline=180) as session:
                chain = ntclocal.chain_from_origin(session)
            events, _ = read_log(log)
            forged = {e["hash"] for e in events if e["event"] == "forged"}
            adopted = count_adopted_by_era(chain, forged)
        invalid = [e for e in events if e["event"] in ("forgedInvalidBlock", "forgeDefect")]
        scheduling = scheduling_summary(events, log, args)
        plutus_vm = getattr(args, "plutus_vm", None)
        vm = next((e.get("vm") for e in events if e["event"] == "plutusVm"), None)
        plutus_crypto_events = sum(1 for e in events if e["event"] == "plutusCrypto")
        print(json.dumps({"scheduling": scheduling, "scalaForged": len(forged), "adoptedByReference": adopted,
                          "invalid": len(invalid), "plutusVm": vm, "plutusCryptoEvents": plutus_crypto_events}),
              flush=True)
        limit = args.max_starvation_warnings
        if limit is not None and scheduling["cpuStarvationWarnings"] > limit:
            raise SystemExit(f"{scheduling['cpuStarvationWarnings']} cats-effect CPU-starvation warnings (allowed {limit})")
        if plutus_vm is not None and vm != plutus_vm:
            raise SystemExit(f"the Scala node logged the Plutus evaluator {vm!r}, the run asked for {plutus_vm!r}")
        if plutus_vm == "scalus" and plutus_crypto_events == 0:
            raise SystemExit("the scalus pool-eras node logged no plutusCrypto verification event at start-up")
        if plutus_vm == "scarab" and plutus_crypto_events > 0:
            raise SystemExit(f"the scarab pool-eras node unexpectedly logged {plutus_crypto_events} plutusCrypto events")
        if invalid or any(adopted[era] == 0 for era in required):
            counts = {k: sum(1 for e in events if e["event"] == k)
                      for k in ("inbound", "adopted", "lost", "error", "forgedInvalidBlock", "forgeDefect")}
            print(json.dumps({"diagnostics": {"chainLen": len(chain), "counts": counts}}), flush=True)
            ref_tail = subprocess.run(
                ["docker", "exec", ref(args.name), "sh", "-c",
                 "grep -E 'InvalidBlock|30010|Refused|HeaderError' /work/node1.log | tail -n 20"],
                capture_output=True, text=True, check=False, timeout=15
            ).stdout.strip()
            if ref_tail:
                print(ref_tail, flush=True)
            failures = [e for e in events if e["event"] in ("forgeFailed", "nodeCannotForge", "forgedInvalidBlock", "forgeDefect")]
            for event in failures[-8:]:
                print(json.dumps(event), flush=True)
            raise SystemExit("per-era reference adoption gate failed")
        succeeded = True
    finally:
        cleanup.close()
        if producer is not None:
            try:
                producer.wait(timeout=30)
            except subprocess.TimeoutExpired:
                producer.kill()
                with suppress(subprocess.TimeoutExpired):
                    producer.wait(timeout=5)
                unremoved.append("producer-wait-timeout")
        if succeeded and unremoved:
            raise SystemExit(f"pool-eras container cleanup unresolved: {unremoved}")
