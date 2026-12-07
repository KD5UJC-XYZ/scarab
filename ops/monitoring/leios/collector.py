#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Reconcile the dedicated Alloy collector after a named node container is replaced."""
import argparse
from collections import Counter
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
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


NAME = re.compile(r"[a-zA-Z0-9][a-zA-Z0-9_.-]*")


def validate(name, spec):
    if not NAME.fullmatch(name) or not isinstance(spec, dict):
        raise ValueError("invalid node name or definition")
    if spec.get("implementation") not in ("scarab", "reference"):
        raise ValueError("invalid implementation")
    container = spec.get("container")
    if not isinstance(container, str) or not NAME.fullmatch(container):
        raise ValueError("invalid container name")
    if type(spec.get("externalMetrics", False)) is not bool:
        raise ValueError("externalMetrics must be a boolean")
    if type(spec.get("port")) != int or not 1 <= spec["port"] <= 65535:
        raise ValueError("invalid port")


SYSLOG_ADDRESS = "unixgram:///run/systemd/journal.leios/dev-log"


def journal_directory():
    machine = Path("/etc/machine-id").read_text().strip()
    return Path("/var/log/journal") / (machine + ".leios")


def journal_source(name, spec):
    # A stable component name also preserves Alloy's saved journal cursor across container replacements.
    component = "node_" + hashlib.sha256(name.encode()).hexdigest()[:24]
    return f'''loki.source.journal "{component}" {{
  path = "/var/log/leios"
  matches = "_UID=0 _COMM=dockerd SYSLOG_IDENTIFIER={spec['container']}"
  max_age = "168h"
  labels = {{ environment = "leios", instance = "{name}", implementation = "{spec['implementation']}" }}
  forward_to = [loki.process.nodes.receiver]
}}
'''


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
    if not isinstance(settings["nodes"], dict):
        raise ValueError("nodes must be a map")
    journal = journal_directory()
    has_journal = journal.is_dir()
    if not has_journal:
        errors.append("metrics only: start the dedicated leios journal to collect node logs")
    nodes = {}
    for name, spec in settings["nodes"].items():
        try:
            validate(name, spec)
            nodes[name] = spec
        except ValueError as error:
            errors.append(f"{name}: {error}")
    containers = Counter(node["container"] for node in nodes.values())
    ports = Counter(node["port"] for node in nodes.values())
    for name, spec in nodes.items():
        try:
            if containers[spec["container"]] > 1:
                raise ValueError("duplicate container in inventory")
            if has_journal:
                logs.append(journal_source(name, spec))
            port = spec["port"]
            if ports[port] > 1:
                raise ValueError("duplicate metrics port in inventory")
            info = subprocess.run(["docker", "inspect", "--type", "container", "--format",
                                   "{{.State.Running}}\t{{.HostConfig.NetworkMode}}\t"
                                   "{{json .NetworkSettings.Ports}}\t{{json .HostConfig.LogConfig}}",
                                   spec["container"]], check=True, capture_output=True, text=True)
            running, network, published, config = info.stdout.strip().split("\t")
            driver = json.loads(config)
            if running != "true":
                raise ValueError("container is not running")
            if network != "host" and not spec.get("externalMetrics"):
                bindings = json.loads(published) or {}
                if not any(bind["HostPort"] == str(port) and bind["HostIp"] in {"", "127.0.0.1", "0.0.0.0"}
                           for key, group in bindings.items() if key.endswith("/tcp") for bind in group or []):
                    raise ValueError("metrics port is not published to the IPv4 loopback endpoint")
            labels = {"environment": "leios", "instance": name, "implementation": spec["implementation"]}
            metrics.append({**labels, "__address__": f"127.0.0.1:{port}"})
            options = driver.get("Config") or {}
            tag = options.get("tag")
            if (driver.get("Type") != "syslog" or options.get("syslog-address") != SYSLOG_ADDRESS
                    or options.get("syslog-format", "") != "" or options.get("mode") != "non-blocking"
                    or tag not in ("{{.Name}}", spec["container"])):
                raise ValueError("metrics available; configure the container's dedicated journal log driver")
        except (ValueError, KeyError, subprocess.CalledProcessError) as error:
            errors.append(f"{name}: {error}")
    for name in MODULES:
        (modules / (name + ".alloy")).chmod(0o644)
    write(state / "metrics.json", json.dumps(metrics).encode())
    config = (HERE / "collector.alloy").read_bytes()
    config += "\n".join(logs).encode()
    write(state / "config.alloy", config)
    volumes = [f"{state}:/etc/leios:ro", "positions:/var/lib/alloy"]
    if has_journal:
        volumes.append(f"{journal}:/var/log/leios:ro")
    service = {"image": IMAGE, "network_mode": "host", "restart": "unless-stopped",
               "user": "0:473", "cap_drop": ["ALL"], "security_opt": ["no-new-privileges:true"], "read_only": True,
               "labels": {"xyz.kd5ujc.scarab.kind": "monitoring", "xyz.kd5ujc.scarab.owner": "leios-fleet",
                          "config.sha256": hashlib.sha256(config).hexdigest()},
               "environment": {"PROMETHEUS_PUSH_URL": settings["prometheus"], "LOKI_PUSH_URL": settings["loki"],
                               "COLLECTOR_INSTANCE": settings["worker"]},
               "command": ["run", "--server.http.listen-addr=127.0.0.1:19483", "--storage.path=/var/lib/alloy",
                           "/etc/leios/config.alloy"], "volumes": volumes}
    compose = state / "compose.json"
    write(compose, json.dumps({"name": "leios-fleet", "services": {"alloy": service},
                               "volumes": {"positions": {}}}).encode())
    subprocess.run(["docker", "compose", "-f", str(compose), "up", "-d"], check=True)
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
