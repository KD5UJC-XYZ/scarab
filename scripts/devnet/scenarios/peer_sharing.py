# SPDX-License-Identifier: Apache-2.0
"""A bounded, private two-way PeerSharing governor proof against the real Haskell relay."""
import contextlib
import json
import shutil
import subprocess
import sys
import time
import uuid

from ..cluster import (database_mounts, freeze_classes, freeze_classes_owned, owns_run_dir, remove_by_cid_or_launch,
                       safe_rmtree_subdir, scala_container, start_scala_container, teardown_lock, up)
from ..util import ENV, MAGIC, QUERY_PORT, REFERENCE_IMAGE, data_root, docker, in_ref, put_file, read_json, read_log, ref
from .relay import RELAY_DIR as RECEIVER_DIR, SCALA_PORT, scala_connections, start_haskell_relay, tip_at

DISCOVERY_PORT = 3352
RELAY_DIR = "/work/peer-sharing-relay"
RELAY_SOCKET = f"{RELAY_DIR}/sock"


def topology(ports, advertise=True):
    return {"bootstrapPeers": None,
            "localRoots": [{"accessPoints": [{"address": "127.0.0.1", "port": port} for port in ports],
                            "advertise": advertise, "behindFirewall": False, "trustable": False,
                            "diffusionMode": "InitiatorAndResponder", "hotValency": len(ports),
                            "warmValency": len(ports)}],
            "publicRoots": [{"accessPoints": [], "advertise": False}], "useLedgerAfterSlot": -1}


def machine_events(text):
    """Read actual machine traces, retaining the complete original log separately."""
    events = []
    for line in text.splitlines():
        try:
            value = json.loads(line)
        except json.JSONDecodeError:
            continue
        data = value.get("data", value) if isinstance(value, dict) else None
        if isinstance(data, dict) and isinstance(data.get("kind"), str):
            events.append(data)
    return events


def address(value):
    if not isinstance(value, dict) or "address" not in value or "port" not in value:
        return None
    try:
        return f"{value['address']}:{int(value['port'])}"
    except (TypeError, ValueError):
        return None


def reference_answers(events):
    """Only actual successful replies to the reference's request to Scarab count as proof."""
    answers = []
    for event in events:
        if event.get("kind") != "PeerShareResults":
            continue
        for result in event.get("result", []):
            if not isinstance(result, list) or len(result) != 2:
                continue
            peer, verdict = result
            if address(peer) != f"127.0.0.1:{SCALA_PORT}" or not isinstance(verdict, dict):
                continue
            peers = verdict.get("Right")
            if isinstance(peers, list) and peers:
                answers.append([address(peer) for peer in peers])
    return answers


def proof(connections, scala_events, reference_events, pool_ports):
    selected = (connections or {}).get("peerSelection", {})
    peers = selected.get("peers", [])
    eligible = {p["peer"] for p in peers if p.get("advertise") is True and
                p.get("everConnected") is True and p.get("failCount") == 0}
    advertised = {f"127.0.0.1:{port}" for port in pool_ports}
    discovered = {peer for event in scala_events if event.get("action") == "peerShareResults"
                  for peer in event.get("added", [])} & advertised
    requests = [event for event in reference_events if event.get("kind") == "PeerShareRequests" and
                any(address(peer) == f"127.0.0.1:{SCALA_PORT}" for peer in event.get("selectedPeers", []))]
    answers = reference_answers(reference_events)
    bounded = bool(requests and answers) and all(
        None not in answer and len(answer) <= min(10, requests[-1].get("numRequested", 0)) and
        len(set(answer)) == len(answer) and set(answer).issubset(eligible) for answer in answers)
    return {"localRoots": [f"127.0.0.1:{DISCOVERY_PORT}"], "advertisedPoolPeers": sorted(advertised),
            "discoveredByScarab": sorted(discovered), "shareableAtObservation": sorted(eligible),
            "referenceRequests": requests, "referenceAnswers": answers,
            "known": selected.get("counters", {}).get("known"),
            "root": selected.get("counters", {}).get("root"),
            "passed": bool(discovered and bounded and selected.get("counters", {}).get("known", 0) > 1)}


def start_relay(args, root, ports, ref_target=None, expected_launch=None):
    target = ref_target or ref(args.name)
    in_ref(args.name, f"mkdir -p {RELAY_DIR}/db", container=target)
    config = read_json(args.name, f"{ENV}/configuration.yaml", container=target)
    config["PeerSharing"] = True
    config["ExperimentalProtocolsEnabled"] = False
    for namespace in ("Net.PeerSelection", "Net.Handshake.Remote"):
        config.setdefault("TraceOptions", {}).setdefault(namespace, {})["severity"] = "Debug"
    initial = topology(ports)
    for file, value in ((f"{ENV}/peer-sharing-configuration.json", config),
                        (f"{RELAY_DIR}/topology.json", initial)):
        put_file(args.name, file, json.dumps(value, indent=2), container=target)
    with teardown_lock(args.name, root):
        if expected_launch is not None and not owns_run_dir(root, "ref.launch", expected_launch):
            raise SystemExit(f"{root} is no longer owned by launch {expected_launch}")
        (root / "relay-configuration.json").write_text(json.dumps(config, indent=2))
        (root / "relay-topology-initial.json").write_text(json.dumps(initial, indent=2))
    docker("exec", "-d", target, "/bin/sh", "-c",
           f"cd {ENV} && echo $$ > {RELAY_DIR}/pid && exec cardano-node run --config {ENV}/peer-sharing-configuration.json "
           f"--topology {RELAY_DIR}/topology.json --database-path {RELAY_DIR}/db "
           f"--socket-path {RELAY_SOCKET} --port {DISCOVERY_PORT} --host-addr 127.0.0.1 "
           f"> {RELAY_DIR}/node.log 2>&1")


def start_scala(args, root, launch_id=None, ref_target=None, expected_launch=None):
    if not expected_launch:
        raise SystemExit(f"expected_launch is required to start peer-sharing Scala node under {root}")
    token = launch_id or uuid.uuid4().hex
    classes_dir = root / f"classes-{token}"
    classpath = freeze_classes_owned(
        args.name, root, expected_launch, frozen=classes_dir, freeze_fn=freeze_classes
    )
    with teardown_lock(args.name, root):
        if not owns_run_dir(root, "ref.launch", expected_launch):
            raise SystemExit(f"{root} is no longer owned by launch {expected_launch}")
        db = root / "scala-db"
        db.mkdir(exist_ok=True)
        sock = root / "scala-sock"
        sock.mkdir(exist_ok=True)
        config = json.loads((root / "genesis/configuration.yaml").read_text())
        config.pop("PeerSharing", None)  # Exercise the actual relay default.
        config["ExperimentalProtocolsEnabled"] = False
        (root / "genesis/scala-configuration.json").write_text(json.dumps(config, indent=2))
        (root / "genesis/scala-topology.json").write_text(json.dumps(topology([DISCOVERY_PORT]), indent=2))
    program = ["follow", "--config", "/genesis/scala-configuration.json", "--genesis-dir", "/genesis",
               "--topology", "/genesis/scala-topology.json", "--query-port", str(QUERY_PORT),
               "--listen", f"127.0.0.1:{SCALA_PORT}", "--db", "/db", "--local-socket", "/sock/node.socket"]
    command = scala_container(args, root, classpath, "xyz.kd5ujc.scarab.node.Main", program,
                              mounts=[f"{root / 'genesis'}:/genesis:ro", *database_mounts(db), f"{sock}:/sock"],
                              name=f"{args.name}-scala", classes=classes_dir, launch_id=token,
                              ref_target=ref_target)
    return start_scala_container(args, root, command, log_path=root / "follower.jsonl", launch_id=token,
                                 expected_launch=expected_launch)


def peer_sharing(args):
    root = data_root(args.name)
    if root.exists():
        raise SystemExit(f"{root} exists; run `devnet.py down` first")
    scala, scala_cid, scala_launch = None, "", None
    ref_launch = uuid.uuid4().hex
    ref_cid, ref_attempted = "", False
    summary = {"passed": False}
    completed = False
    try:
        ref_attempted = True
        ref_cid = up(args, launch_id=ref_launch) or ""
        ports = list(json.loads((root / "ports.json").read_text()).values())
        start_relay(args, root, ports, ref_target=ref_cid or None, expected_launch=ref_launch)
        deadline = time.monotonic() + 120
        while time.monotonic() < deadline:
            tip = tip_at(args.name, RELAY_SOCKET, container=ref_cid or None)
            if tip and tip.get("block", 0) > 0:
                break
            time.sleep(1)
        else:
            raise SystemExit("the private Haskell relay did not reach a nonempty tip")
        scala_launch = uuid.uuid4().hex
        scala, scala_cid, _ = start_scala(
            args, root, launch_id=scala_launch, ref_target=ref_cid or None, expected_launch=ref_launch
        )
        deadline = time.monotonic() + 120
        while time.monotonic() < deadline:
            current = scala_connections(args)
            peers = (current or {}).get("peerSelection", {}).get("peers", [])
            if any(p.get("everConnected") and p.get("peerSharing") for p in peers):
                break
            if scala.poll() is not None:
                raise SystemExit(f"Scarab exited {scala.returncode}")
            time.sleep(1)
        else:
            raise SystemExit("Scarab did not establish its only local root with sharing enabled")
        with teardown_lock(args.name, root):
            if not owns_run_dir(root, "ref.launch", ref_launch):
                raise SystemExit(f"{root} is no longer owned by launch {ref_launch}")
            (root / "connections-initial.json").write_text(json.dumps(current, indent=2))
        # A second real Haskell relay starts later and has Scarab as its sole upstream.
        # No topology reload or external routing is needed. Its willingness is enabled, while
        # its configured advertisement of Scarab is off (avoids returning Scarab its own address).
        time.sleep(10)
        start_haskell_relay(args, advertise=False, container=ref_cid or None)
        deadline = time.monotonic() + args.timeout
        while time.monotonic() < deadline:
            if scala.poll() is not None:
                raise SystemExit(f"Scarab exited {scala.returncode}")
            events, other = read_log(root / "follower.jsonl")
            if other or any(event.get("event") == "error" for event in events):
                raise SystemExit("Scarab logged an error or unparsed output")
            reference = in_ref(args.name, f"cat {RECEIVER_DIR}/node.log", container=ref_cid or None).stdout
            current = scala_connections(args)
            summary = proof(current, events, machine_events(reference), ports)
            if summary["passed"]:
                if "DecoderFailure" in reference:
                    raise SystemExit("the reference reported a decoder failure")
                break
            time.sleep(2)
        else:
            raise SystemExit("no complete two-way nonempty governor proof before the bounded timeout")
        with teardown_lock(args.name, root):
            if not owns_run_dir(root, "ref.launch", ref_launch):
                raise SystemExit(f"{root} is no longer owned by launch {ref_launch}")
            (root / "connections-final.json").write_text(json.dumps(current, indent=2))
        completed = True
    except SystemExit as error:
        summary["passed"] = False
        summary["failure"] = str(error)
    except Exception as error:
        summary["passed"] = False
        summary["error"] = f"{type(error).__name__}: {error}"
        raise
    finally:
        unconfirmed = []
        try:
            ref_target = ref_cid
            if ref_target and owns_run_dir(root, "ref.launch", ref_launch):
                with teardown_lock(args.name, root):
                    if owns_run_dir(root, "ref.launch", ref_launch):
                        for source, target in ((f"{RECEIVER_DIR}/node.log", "reference-relay.jsonl"),
                                               (f"{RELAY_DIR}/node.log", "discovery-relay.jsonl"),
                                               ("/work/cluster.log", "reference-cluster.log")):
                            saved = docker("exec", ref_target, "cat", source, check=False, timeout=60)
                            (root / target).write_text(saved.stdout)
                        versions = docker("exec", ref_target, "/bin/sh", "-c",
                                          "cardano-node --version; cardano-cli --version", check=False, timeout=60)
                        (root / "reference-version.txt").write_text(versions.stdout)
                        inspected = docker("image", "inspect", REFERENCE_IMAGE, check=False, timeout=60)
                        (root / "reference-image.json").write_text(inspected.stdout)
        except (Exception, SystemExit) as exc:
            print(f"diagnostic capture skipped: {exc}", file=sys.stderr, flush=True)
        finally:
            if scala_cid or scala_launch:
                ok, problem = remove_by_cid_or_launch(scala_cid, scala_launch, docker_fn=docker)
                if not ok:
                    unconfirmed.append(f"scala {scala_cid or scala_launch} ({problem})")
            if scala is not None:
                try:
                    scala.wait(timeout=30)
                except subprocess.TimeoutExpired:
                    scala.kill()
                    with contextlib.suppress(subprocess.TimeoutExpired):
                        scala.wait(timeout=5)
                    unconfirmed.append("scala attach process timed out")
            if not getattr(args, "keep", False) and (ref_cid or ref_attempted):
                ok, problem = remove_by_cid_or_launch(ref_cid, ref_launch, docker_fn=docker)
                if not ok:
                    unconfirmed.append(f"reference {ref_cid or ref_launch} ({problem})")
            if unconfirmed:
                summary["unresolvedContainers"] = unconfirmed
            summary["passed"] = bool(completed and summary.get("passed") and not unconfirmed)
            try:
                if owns_run_dir(root, "ref.launch", ref_launch):
                    with teardown_lock(args.name, root):
                        if owns_run_dir(root, "ref.launch", ref_launch):
                            (root / "peer-sharing-summary.json").write_text(json.dumps(summary, indent=2))
                            if not getattr(args, "keep", False) and not unconfirmed and scala_launch:
                                for problem in safe_rmtree_subdir(root / f"classes-{scala_launch}", docker_fn=docker):
                                    print(f"warning: {problem}", file=sys.stderr, flush=True)
            except (Exception, SystemExit) as exc:
                print(f"summary/cleanup write skipped: {exc}", file=sys.stderr, flush=True)
            print(json.dumps(summary, indent=2), flush=True)
    sys.exit(0 if summary["passed"] else 1)
