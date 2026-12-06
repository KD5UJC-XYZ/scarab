#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Reconcile the dedicated Alloy collector after a named node container is replaced."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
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
    mounts = [f"{state}:/etc/leios:ro", "positions:/var/lib/alloy"]
    metrics, logs = [], []
    available = set(subprocess.check_output(["docker", "ps", "--format", "{{.Names}}"], text=True).splitlines())
    for name, spec in settings["nodes"].items():
        if not re.fullmatch(r"[a-zA-Z0-9_.-]+", name) or spec["implementation"] not in {"scarab", "reference"}:
            raise ValueError(f"invalid node: {name}")
        if not re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9_.-]*", spec["container"]):
            raise ValueError(f"invalid container for {name}")
        port = spec["port"]
        if type(port) != int or not 1 <= port <= 65535:
            raise ValueError(f"invalid port for {name}")
        labels = {"environment": "leios", "instance": name, "implementation": spec["implementation"]}
        metrics.append({**labels, "__address__": f"127.0.0.1:{port}"})
        if spec["container"] not in available:
            print(f"{name}: waiting for container {spec['container']}", file=sys.stderr)
            continue
        result = subprocess.run(["docker", "inspect", "--type", "container", "--format",
                                 "{{.HostConfig.LogConfig.Type}} {{.LogPath}}", spec["container"]],
                                text=True, check=True, capture_output=True)
        driver, path = result.stdout.strip().split(" ", 1)
        log = Path(path)
        if driver != "json-file" or not re.fullmatch(r"[0-9a-f]{64}", log.parent.name) or log.name != log.parent.name + "-json.log":
            raise ValueError(f"{name} needs a Docker json-file log")
        # Only this node's log directory is visible, with no Docker API or volume mounts.
        mounts.append(f"{log.parent}:/logs/{name}:ro")
        logs.append({**labels, "__path__": f"/logs/{name}/{log.name}"})
    for name in MODULES:
        (modules / (name + ".alloy")).chmod(0o644)
    write(state / "metrics.json", json.dumps(metrics).encode())
    write(state / "logs.json", json.dumps(logs).encode())
    config = (HERE / "collector.alloy").read_bytes()
    write(state / "config.alloy", config)
    service = {"image": IMAGE, "network_mode": "host", "restart": "unless-stopped",
               "user": "0:473", "cap_drop": ["ALL"], "security_opt": ["no-new-privileges:true"], "read_only": True,
               "labels": {"xyz.kd5ujc.scarab.kind": "monitoring", "xyz.kd5ujc.scarab.owner": "leios-fleet",
                          "config.sha256": hashlib.sha256(config).hexdigest()},
               "environment": {"PROMETHEUS_PUSH_URL": settings["prometheus"], "LOKI_PUSH_URL": settings["loki"],
                               "COLLECTOR_INSTANCE": settings["worker"]},
               "command": ["run", "--server.http.listen-addr=127.0.0.1:19483", "--storage.path=/var/lib/alloy",
                           "/etc/leios/config.alloy"], "volumes": mounts}
    compose = state / "compose.json"
    write(compose, json.dumps({"name": "leios-fleet", "services": {"alloy": service},
                               "volumes": {"positions": {}}}).encode())
    subprocess.run(["docker", "compose", "-f", str(compose), "up", "-d"], check=True)


DIGESTS = {'call_trace_process': '2b7cbd56051e5a9ee5db870625457a37f294a941f554c267dcb0bbc7ca843a24',
 'cardano_node_process': '2ece17ff433776db08d9bc3db37c016a1c3c0668959833536229eddeefe54cb1',
 'leios_diffusion_process': '3d8d85bc4d4b091687a88f4dce47df00887fa176b0f7207f0c1b210968b5036b',
 'leios_voting_process': 'c2898015b70d9441faee5ed3302569c2fca256b6f26b08d771b296f862485137'}
if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("inventory", type=Path)
    reconcile(parser.parse_args().inventory.resolve())
