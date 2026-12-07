#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Reconcile the dedicated Alloy collector after a named node container is replaced."""
import argparse
import datetime
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import time
import urllib.request

from build_dashboard import MUSASHI, RAW

HERE = Path(__file__).resolve().parent
IMAGE = "grafana/alloy:v1.16.0@sha256:6e00cf7c5a692ff5f24844529416ed017d76fce922f8199004e73d5eca46b6b8"
MODULES = ("cardano_node_process", "leios_voting_process", "leios_diffusion_process", "call_trace_process")


def write(path, data):
    if path.exists() and path.read_bytes() == data:
        path.chmod(0o644)
        return
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as tmp:
        tmp.write(data)
        os.fchmod(tmp.fileno(), 0o644)
    os.replace(tmp.name, path)


LOG_PUSH = "http://127.0.0.1:19484/loki/api/v1/push"


def unix_second(iso):
    return int(datetime.datetime.fromisoformat(iso[:19]).replace(tzinfo=datetime.timezone.utc).timestamp())


def push_batch(labels, batch):
    body = json.dumps({"streams": [{"stream": labels, "values": batch}]}).encode()
    request = urllib.request.Request(LOG_PUSH, data=body, headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=15) as response:
        response.read()


def forward_logs(container, labels, start, end):
    # Docker follows rotation across its retained logs. Half-open windows also handle coincident timestamps.
    args = ["docker", "logs", "--timestamps", "--since", str(start), "--until", str(end), container]
    with subprocess.Popen(args, stdout=subprocess.PIPE, stderr=subprocess.STDOUT) as reader:
        batch = []
        size = 0
        for record in reader.stdout:
            if not any(marker in record for marker in (b"Leios", b"leios", b"forgedBlock", b"Forge.Loop.ForgedBlock", b"TraceForgedBlock", b'"Call"')):
                continue
            stamp, _, payload = record.rstrip(b"\r\n").partition(b" ")
            if not re.fullmatch(rb"[0-9T:-]{19}\.[0-9]{9}Z", stamp):
                continue
            second = unix_second(stamp.decode())
            if start <= second < end:
                batch.append([str(second * 10**9 + int(stamp[20:29])), payload.decode("utf-8", errors="replace")])
                size += len(payload)
                if size >= 256_000 or len(batch) >= 256:
                    push_batch(labels, batch)
                    batch, size = [], 0
        if reader.wait() != 0:
            raise RuntimeError("Docker could not read this container's logs")
        if batch:
            push_batch(labels, batch)


def capture(state, labels, container, created, installed, end):
    cursor = state / (labels["instance"] + ".json")
    previous = json.loads(cursor.read_text()) if cursor.exists() else None
    if previous is None:
        # Start existing nodes at installation time. A later container starts at its creation time.
        start = max(installed, unix_second(created))
    elif previous["id"] == container:
        start = previous["until"]
    else:
        start = unix_second(created)
    if start > end:
        return  # A backward clock adjustment cannot move a committed cursor back.
    if start < end:
        forward_logs(container, labels, start, end)
    write(cursor, json.dumps({"id": container, "until": end}).encode())


NAME = re.compile(r"[a-zA-Z0-9][a-zA-Z0-9_.-]*")


def validate(name, spec):
    if not NAME.fullmatch(name) or not isinstance(spec, dict):
        raise ValueError("invalid node name or definition")
    if spec.get("implementation") not in ("scarab", "reference"):
        raise ValueError("invalid implementation")
    container = spec.get("container")
    if not isinstance(container, str) or not NAME.fullmatch(container):
        raise ValueError("invalid container name")
    if type(spec.get("port")) != int or not 1 <= spec["port"] <= 65535:
        raise ValueError("invalid port")


def reconcile(inventory):
    settings = json.loads(inventory.read_text())
    state = inventory.parent / "collector"
    modules = state / "modules"
    modules.mkdir(parents=True, exist_ok=True)
    for name in MODULES:
        path = modules / (name + ".alloy")
        if not path.exists() or hashlib.sha256(path.read_bytes()).hexdigest() != DIGESTS[name]:
            url = f"{RAW}/input-output-hk/ouroboros-leios/{MUSASHI}/demo/proto-devnet/config/alloy-modules/{name}.alloy"
            with urllib.request.urlopen(url, timeout=30) as response:
                data = response.read()
            if hashlib.sha256(data).hexdigest() != DIGESTS[name]:
                raise ValueError(f"unexpected upstream Alloy module: {name}")
            write(path, data)
    metrics, logs = [], []
    errors = []
    cutoff = int(time.time())
    for name, spec in settings["nodes"].items():
        try:
            validate(name, spec)
            port = spec["port"]
            info = subprocess.run(["docker", "inspect", "--type", "container", "--format",
                                   "{{.Id}} {{.State.Running}} {{.Created}} {{.HostConfig.LogConfig.Type}}",
                                   spec["container"]], check=True, capture_output=True, text=True)
            container, running, created, driver = info.stdout.strip().split()
            if running != "true" or not re.fullmatch(r"[a-f0-9]{64}", container):
                raise ValueError("container is not running")
            labels = {"environment": "leios", "instance": name, "implementation": spec["implementation"]}
            metrics.append({**labels, "__address__": f"127.0.0.1:{port}"})
            if driver not in {"json-file", "local", "journald"}:
                raise ValueError(f"unsupported log driver {driver}")
            logs.append((labels, container, created))
        except (ValueError, KeyError, subprocess.CalledProcessError) as error:
            errors.append(f"{name}: {error}")
    for name in MODULES:
        (modules / (name + ".alloy")).chmod(0o644)
    write(state / "metrics.json", json.dumps(metrics).encode())
    config = (HERE / "collector.alloy").read_bytes()
    write(state / "config.alloy", config)
    service = {"image": IMAGE, "network_mode": "host", "restart": "unless-stopped",
               "user": "0:473", "cap_drop": ["ALL"], "security_opt": ["no-new-privileges:true"], "read_only": True,
               "labels": {"xyz.kd5ujc.scarab.kind": "monitoring", "xyz.kd5ujc.scarab.owner": "leios-fleet",
                          "config.sha256": hashlib.sha256(config).hexdigest()},
               "environment": {"PROMETHEUS_PUSH_URL": settings["prometheus"], "LOKI_PUSH_URL": settings["loki"],
                               "COLLECTOR_INSTANCE": settings["worker"]},
               "command": ["run", "--server.http.listen-addr=127.0.0.1:19483", "--storage.path=/var/lib/alloy",
                           "/etc/leios/config.alloy"], "volumes": [f"{state}:/etc/leios:ro", "positions:/var/lib/alloy"]}
    compose = state / "compose.json"
    write(compose, json.dumps({"name": "leios-fleet", "services": {"alloy": service},
                               "volumes": {"positions": {}}}).encode())
    subprocess.run(["docker", "compose", "-f", str(compose), "up", "-d"], check=True)
    cursors = inventory.parent / "log-cursors"
    cursors.mkdir(exist_ok=True, mode=0o700)
    installed_at = cursors / "installed-at"
    if not installed_at.exists():
        write(installed_at, str(cutoff).encode())
    installed = int(installed_at.read_text())
    for labels, container, created in logs:
        try:
            capture(cursors, labels, container, created, installed, cutoff)
        except (OSError, ValueError, RuntimeError) as error:
            errors.append(f"{labels['instance']}: {error}")
    if errors:
        raise SystemExit("\n".join(errors))


DIGESTS = {'call_trace_process': '2b7cbd56051e5a9ee5db870625457a37f294a941f554c267dcb0bbc7ca843a24',
 'cardano_node_process': '2ece17ff433776db08d9bc3db37c016a1c3c0668959833536229eddeefe54cb1',
 'leios_diffusion_process': '3d8d85bc4d4b091687a88f4dce47df00887fa176b0f7207f0c1b210968b5036b',
 'leios_voting_process': 'c2898015b70d9441faee5ed3302569c2fca256b6f26b08d771b296f862485137'}
if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("inventory", type=Path)
    inventory = parser.parse_args().inventory.resolve()
    with (inventory.parent / ".reconcile.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        reconcile(inventory)
