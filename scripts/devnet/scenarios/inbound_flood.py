# SPDX-License-Identifier: Apache-2.0
"""The `inbound-flood` scenario: connections that stay silent must not hold the node's inbound slots.

The Scala node listens next to a reference cluster. One address opens more connections than the
per-address limit allows, silent after a valid handshake or silent altogether, while a peer on another
address connects. Checked: the node holds at most the per-address limit, releases them at the protocol
idle timeout (5 s after the handshake, as the reference) or at the handshake timeout (10 s), and the
other peer connects throughout.
"""
import contextlib
import json
import os
import shutil
import subprocess
import sys
import time
import uuid
from ..cluster import (freeze_classes, freeze_classes_owned, owns_run_dir, remove_by_cid_or_launch,
                       safe_rmtree_subdir, scala_container, start_scala_container, teardown_lock, up)
from ..util import ENV, MAGIC, REPO, data_root, docker, jdk_image, read_log, ref
from .relay import tip_at

LISTEN_PORT = 3500
PER_ADDRESS_LIMIT = 8
IDLE_SECONDS = 5
HANDSHAKE_SECONDS = 10


def start_node(args, root, upstream, launch_id=None, ref_target=None, expected_launch=None):
    token = launch_id or uuid.uuid4().hex
    classes_dir = root / f"classes-{token}"
    classpath = freeze_classes_owned(
        args.name, root, expected_launch, frozen=classes_dir, freeze_fn=freeze_classes
    )
    program = ["follow", "--genesis-dir", "/genesis", "--peer", f"127.0.0.1:{upstream}",
               "--listen", f"127.0.0.1:{LISTEN_PORT}"]
    command = scala_container(args, root, classpath, "xyz.kd5ujc.scarab.node.Main", program,
                              mounts=[f"{root / 'genesis'}:/genesis:ro"], name=f"{args.name}-scala",
                              classes=classes_dir, ref_target=ref_target)
    return start_scala_container(args, root, command, log_path=root / "follower.jsonl", launch_id=token,
                                 expected_launch=expected_launch)


def run_flood(args, mode):
    """The probe in the reference container's network namespace; its one JSON line."""
    result = docker("run", "--rm", "--pull=never", "--network", f"container:{ref(args.name)}",
                    "--user", f"{os.getuid()}:{os.getgid()}", "-v", f"{REPO / 'scripts' / 'devnet'}:/probe:ro",
                    "--entrypoint", "python3", jdk_image(), "/probe/inbound_flood.py",
                    "--target", f"127.0.0.1:{LISTEN_PORT}", "--magic", str(MAGIC),
                    "--connections", str(args.connections), "--mode", mode, timeout=120)
    return json.loads(result.stdout.strip().splitlines()[-1])


def problems(report, mode):
    found = []
    if report["accepted"] != PER_ADDRESS_LIMIT:
        found.append(f"{mode}: the node held {report['accepted']} connections from one address, "
                     f"expected the limit {PER_ADDRESS_LIMIT}")
    bounds = report["closedAfterSeconds"]
    window = (IDLE_SECONDS, IDLE_SECONDS + 3) if mode == "handshake" else (HANDSHAKE_SECONDS, HANDSHAKE_SECONDS + 3)
    if bounds is None or not (window[0] - 0.5 <= bounds["min"] and bounds["max"] <= window[1]):
        found.append(f"{mode}: held connections were released after {bounds} s, expected {window[0]} to {window[1]} s")
    if report["stillOpenAtLimit"]:
        found.append(f"{mode}: {report['stillOpenAtLimit']} connections were still open at the limit")
    for key in ("legitimateDuringFlood", "legitimateAfterFlood", "floodAddressReconnectsAfterRelease"):
        if not report[key].get("connected"):
            found.append(f"{mode}: {key} failed: {report[key]}")
    return found


def inbound_flood(args):
    root = data_root(args.name)
    ref_launch = uuid.uuid4().hex
    ref_cid, ref_attempted = "", False
    node = None
    node_attempt = {"token": "", "cid": "", "attempted": False}
    failures, summary = [], {}
    completed = False
    log = root / "follower.jsonl"
    try:
        ref_attempted = True
        ref_cid = up(args, launch_id=ref_launch) or ""
        ports = json.loads((root / "ports.json").read_text())
        deadline = time.monotonic() + args.backlog_timeout
        while time.monotonic() < deadline:
            tip = tip_at(args.name, f"{ENV}/socket/node1/sock")
            if tip and tip["block"] >= 5:
                break
            time.sleep(2)
        node_attempt["token"] = uuid.uuid4().hex
        node_attempt["attempted"] = True
        node, node_cid, _ = start_node(
            args, root, ports["1"], launch_id=node_attempt["token"],
            ref_target=ref_cid or None, expected_launch=ref_launch,
        )
        node_attempt["cid"] = node_cid
        deadline = time.monotonic() + 120
        while time.monotonic() < deadline:
            events, _ = read_log(log)
            if any(e["event"] == "listening" for e in events):
                break
            if node.poll() is not None:
                raise SystemExit(f"the Scala node exited with {node.returncode}; see {log}")
            time.sleep(1)
        else:
            raise SystemExit("the Scala node did not start listening within 120 s")
        for mode in ("handshake", "silent"):
            report = run_flood(args, mode)
            summary[mode] = report
            failures += problems(report, mode)
            print(json.dumps({mode: report}), flush=True)
        events, other = read_log(log)
        summary["nodeStillRunning"] = node.poll() is None
        summary["errorEvents"] = sum(1 for e in events if e["event"] == "error")
        if node.poll() is not None:
            failures.append(f"the Scala node exited with {node.returncode}")
        if summary["errorEvents"]:
            failures.append(f"{summary['errorEvents']} error events in the Scala log")
        completed = True
    except SystemExit as e:
        failures.append(str(e))
    except Exception as e:
        summary["error"] = f"{type(e).__name__}: {e}"
        failures.append(f"{type(e).__name__}: {e}")
        raise
    finally:
        unconfirmed = []
        if node_attempt["attempted"]:
            ok, problem = remove_by_cid_or_launch(node_attempt["cid"], node_attempt["token"], docker_fn=docker)
            if not ok:
                unconfirmed.append(f"scala {node_attempt['cid'] or node_attempt['token']} ({problem})")
        if node is not None:
            try:
                node.wait(timeout=30)
            except subprocess.TimeoutExpired:
                node.kill()
                with contextlib.suppress(subprocess.TimeoutExpired):
                    node.wait(timeout=5)
                unconfirmed.append("scala attach process timed out")
        if not args.keep and (ref_cid or ref_attempted):
            ok, problem = remove_by_cid_or_launch(ref_cid, ref_launch, docker_fn=docker)
            if not ok:
                unconfirmed.append(f"reference {ref_cid or ref_launch} ({problem})")
        if unconfirmed:
            summary["unresolvedContainers"] = unconfirmed
            for item in unconfirmed:
                failures.append(f"container cleanup unresolved: {item}")
        summary["failures"] = failures
        summary["passed"] = completed and not failures
        try:
            if owns_run_dir(root, "ref.launch", ref_launch):
                with teardown_lock(args.name, root):
                    if owns_run_dir(root, "ref.launch", ref_launch):
                        (root / "inbound-flood-summary.json").write_text(json.dumps(summary, indent=2))
                        if not args.keep and not unconfirmed and node_attempt["token"]:
                            for problem in safe_rmtree_subdir(root / f"classes-{node_attempt['token']}", docker_fn=docker):
                                print(f"warning: {problem}", file=sys.stderr, flush=True)
        except (Exception, SystemExit) as e:
            print(f"summary/cleanup write skipped: {e}", file=sys.stderr, flush=True)
        print(json.dumps(summary, indent=2))
    sys.exit(0 if summary["passed"] else 1)
