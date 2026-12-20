#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""The resources of the running containers whose name matches a pattern, read from the Docker API and
served as Prometheus text under the names and the `name` label cAdvisor uses.

For a host where cAdvisor sees no container (Docker Desktop: the collector's cgroup tree is the
distribution's, not the containers'). The standard library only; one GET per container and scrape
(`/containers/<id>/stats?stream=false&one-shot=true`), and the size of each container's writable layer
at most once a minute (`/containers/json?size=true`), which Docker computes by walking it.

What is served, per container:

  container_cpu_usage_seconds_total       cpu_stats.cpu_usage.total_usage, in seconds
  container_memory_working_set_bytes      memory_stats.usage less the inactive file pages, as cAdvisor has it
  container_memory_rss                    memory_stats.stats.anon (cgroup v2) or .rss (v1)
  container_network_receive_bytes_total   the sum of networks.*.rx_bytes
  container_network_transmit_bytes_total  the sum of networks.*.tx_bytes
  container_fs_reads_bytes_total          blkio_stats.io_service_bytes_recursive, op read
  container_fs_writes_bytes_total         the same, op write
  container_fs_usage_bytes                SizeRw, the writable layer (volumes and bind mounts are not in it)

A value the API does not give for a container is left out, not served as zero: a container that shares
another's network namespace has no `networks`.

Usage: docker_stats_exporter.py [--socket PATH] [--listen HOST:PORT] [--name REGEX]
"""

from __future__ import annotations

import argparse
import http.client
import json
import re
import socket
import sys
import threading
import time
from concurrent.futures import ThreadPoolExecutor
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

SIZE_EVERY_SECONDS = 60.0
API_TIMEOUT_SECONDS = 6.0

METRICS = (
    ("container_cpu_usage_seconds_total", "counter", "Cumulative CPU time consumed, in seconds."),
    ("container_memory_working_set_bytes", "gauge", "Memory in use less the inactive file pages."),
    ("container_memory_rss", "gauge", "Anonymous memory."),
    ("container_network_receive_bytes_total", "counter", "Bytes received, all interfaces."),
    ("container_network_transmit_bytes_total", "counter", "Bytes transmitted, all interfaces."),
    ("container_fs_reads_bytes_total", "counter", "Bytes read from block devices."),
    ("container_fs_writes_bytes_total", "counter", "Bytes written to block devices."),
    ("container_fs_usage_bytes", "gauge", "Size of the writable layer."),
)


class UnixConnection(http.client.HTTPConnection):
    def __init__(self, path: str, timeout: float) -> None:
        super().__init__("localhost", timeout=timeout)
        self.path = path

    def connect(self) -> None:
        self.sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.sock.settimeout(self.timeout)
        self.sock.connect(self.path)


def get(path: str, url: str, timeout: float = API_TIMEOUT_SECONDS):
    """The JSON a GET of `url` on the Docker socket at `path` answers, or None."""
    connection = UnixConnection(path, timeout)
    try:
        connection.request("GET", url)
        response = connection.getresponse()
        body = response.read()
        return json.loads(body) if response.status == 200 else None
    except (OSError, ValueError, http.client.HTTPException):
        return None
    finally:
        connection.close()


def number(value) -> float | None:
    return float(value) if isinstance(value, (int, float)) and not isinstance(value, bool) else None


def samples(stats: dict) -> dict[str, float]:
    """The values of one container's stats answer; a field the answer lacks gives no value."""
    out: dict[str, float] = {}
    cpu = number(((stats.get("cpu_stats") or {}).get("cpu_usage") or {}).get("total_usage"))
    if cpu is not None:
        out["container_cpu_usage_seconds_total"] = cpu / 1e9
    memory = stats.get("memory_stats") or {}
    detail = memory.get("stats") or {}
    usage = number(memory.get("usage"))
    if usage is not None:
        # cgroup v2 names the inactive file pages inactive_file, v1 total_inactive_file
        inactive = number(detail.get("inactive_file"))
        if inactive is None:
            inactive = number(detail.get("total_inactive_file")) or 0.0
        out["container_memory_working_set_bytes"] = max(usage - inactive, 0.0)
    rss = number(detail.get("anon"))
    if rss is None:
        rss = number(detail.get("rss"))
    if rss is not None:
        out["container_memory_rss"] = rss
    networks = stats.get("networks")
    if isinstance(networks, dict) and networks:
        interfaces = [n for n in networks.values() if isinstance(n, dict)]
        out["container_network_receive_bytes_total"] = sum(number(n.get("rx_bytes")) or 0.0 for n in interfaces)
        out["container_network_transmit_bytes_total"] = sum(number(n.get("tx_bytes")) or 0.0 for n in interfaces)
    blocks = (stats.get("blkio_stats") or {}).get("io_service_bytes_recursive")
    if isinstance(blocks, list):
        entries = [b for b in blocks if isinstance(b, dict)]
        for op, name in (("read", "container_fs_reads_bytes_total"), ("write", "container_fs_writes_bytes_total")):
            out[name] = sum(number(b.get("value")) or 0.0 for b in entries if str(b.get("op", "")).lower() == op)
    return out


def escaped(value: str) -> str:
    return value.replace("\\", "\\\\").replace('"', '\\"').replace("\n", "\\n")


def rendered(per_container: dict[str, dict[str, float]]) -> str:
    """Prometheus text: each metric that has a value, its containers in name order."""
    lines: list[str] = []
    for metric, kind, text in METRICS:
        rows = [(name, values[metric]) for name, values in sorted(per_container.items()) if metric in values]
        if rows:
            lines.append(f"# HELP {metric} {text}")
            lines.append(f"# TYPE {metric} {kind}")
            lines.extend(f'{metric}{{name="{escaped(name)}"}} {value!r}' for name, value in rows)
    return "\n".join(lines) + "\n"


class Collector:
    def __init__(self, path: str, pattern: re.Pattern[str]) -> None:
        self.path = path
        self.pattern = pattern
        self.lock = threading.Lock()
        self.sizes: dict[str, float] = {}
        self.sized_at: float | None = None

    def names(self, containers) -> dict[str, str]:
        """Container id by name, of the running containers whose name matches."""
        out: dict[str, str] = {}
        for container in containers if isinstance(containers, list) else []:
            ident = container.get("Id") if isinstance(container, dict) else None
            for raw in (container.get("Names") or []) if isinstance(container, dict) else []:
                name = str(raw).lstrip("/")
                if isinstance(ident, str) and self.pattern.fullmatch(name):
                    out[name] = ident
        return out

    def writable_layers(self, now: float) -> dict[str, float]:
        with self.lock:
            if self.sized_at is None or now - self.sized_at >= SIZE_EVERY_SECONDS:
                self.sized_at = now
                listed = get(self.path, "/containers/json?size=true", timeout=30.0)
                sizes: dict[str, float] = {}
                for container in listed if isinstance(listed, list) else []:
                    size = number(container.get("SizeRw")) if isinstance(container, dict) else None
                    if size is not None:
                        for name in self.names([container]):
                            sizes[name] = size
                self.sizes = sizes
            return dict(self.sizes)

    def collect(self) -> dict[str, dict[str, float]]:
        ids = self.names(get(self.path, "/containers/json"))
        if not ids:
            return {}
        with ThreadPoolExecutor(max_workers=min(8, len(ids))) as pool:
            answers = list(
                pool.map(lambda i: get(self.path, f"/containers/{i}/stats?stream=false&one-shot=true"), ids.values())
            )
        sizes = self.writable_layers(time.monotonic())
        out: dict[str, dict[str, float]] = {}
        for name, stats in zip(ids, answers):
            values = samples(stats) if isinstance(stats, dict) else {}
            if name in sizes:
                values["container_fs_usage_bytes"] = sizes[name]
            if values:
                out[name] = values
        return out


def handler(collector: Collector):
    class Handler(BaseHTTPRequestHandler):
        def do_GET(self) -> None:  # noqa: N802 (the base class's name)
            if self.path.split("?", 1)[0] != "/metrics":
                self.send_error(404)
                return
            body = rendered(collector.collect()).encode()
            self.send_response(200)
            self.send_header("Content-Type", "text/plain; version=0.0.4; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, format: str, *args) -> None:  # noqa: A002 (the base class's name)
            return

    return Handler


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--socket", default="/var/run/docker.sock")
    parser.add_argument("--listen", default="127.0.0.1:9417")
    parser.add_argument("--name", default="qd-.*", help="full match of a container's name")
    args = parser.parse_args(argv)
    host, _, port = args.listen.rpartition(":")
    server = ThreadingHTTPServer((host, int(port)), handler(Collector(args.socket, re.compile(args.name))))
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
