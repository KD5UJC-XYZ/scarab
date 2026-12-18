# SPDX-License-Identifier: Apache-2.0
"""The `peercut` scenario: the Scala node follows two upstream peers, one of them slow and then
silent, and must still reach the tip (issue 130)."""
import contextlib
import json
import os
import shutil
import subprocess
import sys
import time
import uuid
from cleanup import LABEL, container_labels
from ..cluster import (freeze_classes, freeze_classes_owned, owns_run_dir, remove_by_cid_or_launch,
                       safe_rmtree_subdir, scala_container, start_scala_container, teardown_lock, up)
from ..util import ENV, QUERY_PORT, REPO, data_root, docker, jdk_image, read_log, ref
from .relay import tip_at

PROXY_PORT = 3400   # the slow peer: a proxy in front of pool 1


def transient_proxy_loss(events, peer="127.0.0.1:3400"):
    """The closed governor failure policy, independent of display text and timing."""
    return any(event.get("event") == "peerSelectionDemote"
               and event.get("action") == "asynchronous"
               and event.get("peer") == peer
               and event.get("failure") == "Transient" for event in events)


def start_proxy(args, root, upstream, launch_id=None, ref_target=None, expected_launch=None):
    """`lagproxy.py` in the reference container's network namespace, in front of `upstream`.

    Publishes `proxy.launch`, creates/runs the proxy under `teardown_lock` with `pass_fds`, records
    `proxy.cid`, and returns `(freeze_path, cid, token)`."""
    token = launch_id or uuid.uuid4().hex
    target = ref_target or ref(args.name)
    control = root / "proxy"
    with teardown_lock(args.name, root) as lock_fd:
        if expected_launch is not None and not owns_run_dir(root, "ref.launch", expected_launch):
            raise SystemExit(f"{root} is no longer owned by launch {expected_launch}")
        control.mkdir(exist_ok=True)
        control.chmod(0o777)
        (root / "proxy.launch").write_text(token + "\n")
        started = docker("run", "-d", "--rm", "--pull=never", "--name", f"{args.name}-proxy",
                         *container_labels("devnet", args.name), "--label", f"{LABEL}.launch={token}",
                         "--network", f"container:{target}", "--user", f"{os.getuid()}:{os.getgid()}",
                         "-v", f"{REPO / 'scripts' / 'devnet'}:/proxy:ro", "-v", f"{control}:/ctl",
                         "--entrypoint", "python3", jdk_image(), "/proxy/lagproxy.py", "--listen", str(PROXY_PORT),
                         "--upstream", str(upstream), "--delay", str(args.delay), "--control", "/ctl/freeze",
                         pass_fds=(lock_fd,))
        stdout = getattr(started, "stdout", None)
        cid = stdout.strip() if isinstance(stdout, str) else ""
        if cid:
            (root / "proxy.cid").write_text(cid + "\n")
    return control / "freeze", cid, token


def start_follower(args, root, healthy, launch_id=None, ref_target=None, expected_launch=None):
    token = launch_id or uuid.uuid4().hex
    classes_dir = root / f"classes-{token}"
    classpath = freeze_classes_owned(
        args.name, root, expected_launch, frozen=classes_dir, freeze_fn=freeze_classes
    )
    program = ["follow", "--genesis-dir", "/genesis", "--query-port", str(QUERY_PORT),
               "--stall-minutes", str(args.stall_minutes),
               "--peer", f"127.0.0.1:{PROXY_PORT}", "--peer", f"127.0.0.1:{healthy}"]
    command = scala_container(args, root, classpath, "xyz.kd5ujc.scarab.node.Main", program,
                              mounts=[f"{root / 'genesis'}:/genesis:ro"], name=f"{args.name}-scala",
                              classes=classes_dir, ref_target=ref_target)
    return start_scala_container(args, root, command, log_path=root / "follower.jsonl", launch_id=token,
                                 expected_launch=expected_launch)


def last_block(events):
    blocks = [e["block"]["blockNo"] for e in events if e["event"] == "extended"]
    return blocks[-1] if blocks else 0


def peercut(args):
    """Fresh 3-pool cluster that is allowed to grow a backlog; the Scala node starts following pool 1
    through a slow proxy and pool 2 directly; once it has applied `--cut-after-blocks` blocks the
    proxy goes silent (connections stay open, nothing is forwarded). The node must reach the tip of
    the reference through pool 2, log the lost peer as a typed reconnect, show the governor's promotions and the demotion, report no escaped
    cats-mtl Submarine and no stall."""
    root = data_root(args.name)
    ref_launch = uuid.uuid4().hex
    ref_cid, ref_attempted = "", False
    scala = None
    proxy_attempt = {"token": "", "cid": "", "attempted": False}
    scala_attempt = {"token": "", "cid": "", "attempted": False}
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
            if tip and tip["block"] >= args.backlog_blocks:
                break
            time.sleep(5)
        else:
            raise SystemExit(f"the cluster did not reach block {args.backlog_blocks} in {args.backlog_timeout} s")
        proxy_attempt["token"] = uuid.uuid4().hex
        proxy_attempt["attempted"] = True
        freeze, proxy_cid, _ = start_proxy(
            args, root, ports["1"], launch_id=proxy_attempt["token"],
            ref_target=ref_cid or None, expected_launch=ref_launch,
        )
        proxy_attempt["cid"] = proxy_cid
        scala_attempt["token"] = uuid.uuid4().hex
        scala_attempt["attempted"] = True
        scala, scala_cid, _ = start_follower(
            args, root, ports["2"], launch_id=scala_attempt["token"],
            ref_target=ref_cid or None, expected_launch=ref_launch,
        )
        scala_attempt["cid"] = scala_cid
        deadline = time.monotonic() + 240
        cut_at = None
        while time.monotonic() < deadline:
            if scala.poll() is not None:
                raise SystemExit(f"the Scala node exited with {scala.returncode}; see {log}")
            events, _ = read_log(log)
            if last_block(events) >= args.cut_after_blocks:
                with teardown_lock(args.name, root):
                    if not owns_run_dir(root, "ref.launch", ref_launch):
                        raise SystemExit(f"{root} is no longer owned by launch {ref_launch}")
                    if scala.poll() is not None:
                        raise SystemExit(f"the Scala node exited with {scala.returncode}; see {log}")
                    freeze.write_text("cut")
                cut_at = last_block(events)
                break
            time.sleep(0.5)
        else:
            raise SystemExit(f"the Scala node did not apply {args.cut_after_blocks} blocks in 240 s")
        print(json.dumps({"cutAtBlock": cut_at}), flush=True)
        reached = None
        deadline = time.monotonic() + args.sync_timeout
        while time.monotonic() < deadline:
            events, _ = read_log(log)
            theirs = tip_at(args.name, f"{ENV}/socket/node2/sock")
            if theirs and last_block(events) >= theirs["block"] - 1:
                reached = theirs["block"]
                break
            if scala.poll() is not None:
                raise SystemExit(f"the Scala node exited with {scala.returncode}; see {log}")
            time.sleep(1)
        # and keeps following new blocks after the cut
        before = last_block(read_log(log)[0])
        time.sleep(args.follow_seconds)
        events, other = read_log(log)
        after = last_block(events)
        text = log.read_text(errors="replace")
        counts = {}
        for e in events:
            counts[e["event"]] = counts.get(e["event"], 0) + 1
        reasons = sorted({e["reason"] for e in events if e["event"] == "reconnecting"})
        summary = {
            "backlogBlocks": args.backlog_blocks, "cutAtBlock": cut_at, "reachedBlock": reached,
            "blockBeforeFollowing": before, "blockAtEnd": after,
            "referenceTip": (tip_at(args.name, f"{ENV}/socket/node2/sock") or {}).get("block"),
            "reconnectReasons": reasons[:10],
            "scalaEvents": {k: counts.get(k, 0) for k in ("extended", "rolledBack", "reconnecting", "stalled", "error",
                                                         "peerSelectionPromote", "peerSelectionDemote")},
            "unparsedScalaOutput": other[:10],
        }
        if reached is None:
            failures.append(f"the Scala node did not reach the reference tip within {args.sync_timeout} s of the cut "
                            f"(at block {last_block(events)})")
        if after <= before:
            failures.append(f"the Scala node extended nothing in the {args.follow_seconds} s after reaching the tip")
        if not counts.get("reconnecting"):
            failures.append("the lost peer was never logged as a reconnect")
        elif not transient_proxy_loss(events):
            failures.append("the silent proxy did not produce an asynchronous Transient governor loss")
        # the governor chose the peers: both were promoted to hot, and the silent one was demoted or lost
        hot = {e["peer"] for e in events if e["event"] == "peerSelectionPromote"
               and e.get("action") == "done" and e.get("to") == "hot"}
        if len(hot) < 2:
            failures.append(f"the governor made {len(hot)} peer(s) hot, not both: {sorted(hot)}")
        if not counts.get("peerSelectionDemote"):
            failures.append("the governor never demoted the silent peer")
        if "Submarine" in text:
            failures.append("a cats-mtl Submarine reached the runtime's failure reporter")
        if counts.get("stalled"):
            failures.append(f"{counts['stalled']} stalled event(s) although a healthy peer was ahead")
        if counts.get("error"):
            failures.append(f"{counts['error']} error events in the Scala log")
        if other:
            failures.append(f"unexpected Scala output: {other[0][:200]}")
        completed = True
    except SystemExit as e:
        failures.append(str(e))
    except Exception as e:
        summary["error"] = f"{type(e).__name__}: {e}"
        failures.append(f"{type(e).__name__}: {e}")
        raise
    finally:
        unconfirmed = []
        if scala_attempt["attempted"]:
            ok, problem = remove_by_cid_or_launch(scala_attempt["cid"], scala_attempt["token"], docker_fn=docker)
            if not ok:
                unconfirmed.append(f"scala {scala_attempt['cid'] or scala_attempt['token']} ({problem})")
        if proxy_attempt["attempted"]:
            ok, problem = remove_by_cid_or_launch(proxy_attempt["cid"], proxy_attempt["token"], docker_fn=docker)
            if not ok:
                unconfirmed.append(f"proxy {proxy_attempt['cid'] or proxy_attempt['token']} ({problem})")
        if scala is not None:
            try:
                scala.wait(timeout=30)
            except subprocess.TimeoutExpired:
                scala.kill()
                with contextlib.suppress(subprocess.TimeoutExpired):
                    scala.wait(timeout=5)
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
                        (root / "peercut-summary.json").write_text(json.dumps(summary, indent=2))
                        if not args.keep and not unconfirmed and scala_attempt["token"]:
                            for problem in safe_rmtree_subdir(root / f"classes-{scala_attempt['token']}", docker_fn=docker):
                                print(f"warning: {problem}", file=sys.stderr, flush=True)
        except (Exception, SystemExit) as e:
            print(f"summary/cleanup write skipped: {e}", file=sys.stderr, flush=True)
        print(json.dumps(summary, indent=2))
    sys.exit(0 if summary["passed"] else 1)
