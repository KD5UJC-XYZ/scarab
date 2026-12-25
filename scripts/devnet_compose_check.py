#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""The newcomer devnet's Compose files (#1630) run end to end, as a newcomer runs them: `docker/devnet/compose.yaml`,
in which Scarab forges alone (`single`), and `docker/devnet/cluster.yaml`, in which Scarab is one pool of three
beside two pools of the official cardano-node image (`cluster`).

    python3 scripts/devnet_compose_check.py --build                 an image of this checkout first (the CI job)
    python3 scripts/devnet_compose_check.py --image scarab:local    an image already built
    python3 scripts/devnet_compose_check.py                         the release image the files name
    python3 scripts/devnet_compose_check.py --file cluster ...      one file only (`--file` may be given twice)
    python3 scripts/devnet_compose_check.py --oci single=oci://ghcr.io/kd5ujc-xyz/scarab-devnet@sha256:...
                                                                    a published artifact, by digest, instead

With `--oci <file>=oci://<repository>@<digest>` (once per file) the run takes that file from the registry instead of
the checkout, as a newcomer does, with the Scarab image it pins (so neither `--build` nor `--image`), and runs only
the files named so (not with `--file`); scripts/publish_devnet_compose.py runs it so, as the release's retrieval check.
Compose keeps the artifacts it fetches in the run's temporary directory (`XDG_CACHE_HOME`), not in the home
directory. When `down -v` fails (a registry out of reach cannot give the file again), the project's containers and
volumes are removed by their Compose label instead.

Each file runs unchanged, with a second Compose file (written to a temporary directory) that publishes Scarab's
node-to-node port on `--port` of the loopback address instead of 3001 and, with `--build` or `--image`, names the
Scarab image. A file's project is `<--project>-<file>` (`--project` is by default a name of the run's own), and the
port is by default one that is free. The run refuses (status 2), before it runs anything, a project that another
check holds (a lock file in the temporary directory) or that already has a container or a volume, its own volume's
name among them, since its teardown removes everything the project has. So it runs beside a devnet of a file's own
name, or another check. First each file alone, as it is published, is resolved with `docker compose config`, and
every mount of its services must be its volume. The phases of a file, each judged before the next starts:

1. `up -d` makes a devnet: the `genesis` service ends with status 0 and says it made one; a second `up -d` at
   once, while the nodes start, leaves it as it is (the same start time); `query tip` through Scarab's socket, in
   the `cli` container, reaches block `--blocks` within `--first-block-timeout` seconds; Scarab's log has `forged`
   events. In the cluster, by the same deadline, the chain of each cardano-node pool holds a block of pool 1
   (Scarab), and Scarab's chain one of each of pools 2 and 3: the pool is in the operational certificate counters of
   the node's `query protocol-state`, which only a block of the pool on the node's chain puts there. Then the
   faucet's address holds a UTxO, and a 5 ADA transfer from the faucet's key to a new key, built, signed and
   submitted with `cardano-cli` through Scarab's socket, pays its payee, through every node's socket. A transfer
   not paid so within `RESUBMIT_AFTER` seconds is submitted again, as a wallet does, at most `SUBMISSIONS` times in
   all: its block may lose a slot battle in the cluster, and the transaction may then be dropped.
2. Another `up -d`, with the nodes forging, leaves the devnet as it is: the same start time, and a tip no lower.
3. `docker compose stop`, as Ctrl-C stops the devnet, ends Scarab with status 143 (the end of a SIGTERM) within its
   grace, and the cardano-node pools with status 0; `up -d` with `SCARAB_DEVNET_KEEP=1` resumes the same devnet:
   the same start time, and every node's tip grows past its own, read before the stop, and still holds the
   transfer's output.
4. Stopped again, a plain `up -d` makes a new devnet: another start time, and Scarab's tip grows on it.

Then `down -v`, also after a failure, Ctrl-C or SIGTERM, after which neither a container nor a volume of the project
is left. Every service's log goes to `--logs/<file>/` (when given) before the teardown, and the run's summary to
`--logs/summary.json`. Exit 0 when every phase of every file passed, 1 when one failed (its failure printed), 2 on a
usage error or a project already in use.

Needs Docker with Compose 2.34.0 or later, as the files do (docs/running/devnet-compose.md). `--build` runs
`node/assembly` in the JDK image (`scarab-jdk:local`, built from `docker/jdk.Dockerfile`) with the dependency cache,
as CONTRIBUTING.md builds, and builds the image from `docker/candidate.Dockerfile`, the release image's recipe, once
for both files; the image is removed at the end unless `--keep-image`, and an image the run did not build is never
removed.
"""
from __future__ import annotations

import argparse
from collections.abc import Callable, Iterable
import contextlib
import fcntl
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import time
from typing import NamedTuple

ROOT = Path(__file__).resolve().parents[1]
JDK_IMAGE = "scarab-jdk:local"
NODE_PORT = 3001  # the node-to-node port inside the Scarab container
STOP_STATUS = 143  # the end of a SIGTERM
GRACE = 120  # seconds: the scarab service's stop_grace_period
AMOUNT = 5_000_000  # lovelace the transfer pays
MADE = "made a new devnet"
PROJECT = re.compile(r"[a-z0-9][a-z0-9_-]*")  # what Compose takes as a project name
OCI = re.compile(r"oci://[a-z0-9][a-z0-9.:_/-]*@sha256:[0-9a-f]{64}")  # a published artifact, by digest


class File(NamedTuple):
    """A Compose file of the devnet, and what its genesis service says: the prefix of its lines, and what it says
    when it leaves a running devnet alone and when it resumes one."""
    name: str
    path: Path | str  # the file in the checkout, or a published artifact (`--oci`)
    said: str
    left: str
    resumed: str
    pools: tuple[str, ...]  # the services of its cardano-node pools, and so their sockets' directories


FILES = {
    "single": File("single", ROOT / "docker" / "devnet" / "compose.yaml", "scarab-devnet: ", "the node is running",
                   "SCARAB_DEVNET_KEEP=1: the node resumes", ()),
    "cluster": File("cluster", ROOT / "docker" / "devnet" / "cluster.yaml", "scarab-devnet-cluster: ",
                    "the nodes are running", "SCARAB_DEVNET_KEEP=1: the nodes resume", ("pool2", "pool3")),
}
COMPOSE = FILES["single"].path

# The transfer, run with bash in the `cli` container through Scarab's socket: a new key, then 5 ADA to its address
# from the faucet's first UTxO; prints the transaction id, the payee's address and the signed transaction's file.
TRANSFER = f"""set -euo pipefail
cd "$(mktemp -d)"
cardano-cli conway address key-gen --verification-key-file payee.vkey --signing-key-file payee.skey
payee=$(cardano-cli conway address build --payment-verification-key-file payee.vkey)
faucet=$(cat /devnet/faucet/payment.addr)
input=$(cardano-cli conway query utxo --address "$faucet" --output-json | jq -r 'keys[0]')
cardano-cli conway transaction build --tx-in "$input" --tx-out "$payee+{AMOUNT}" --change-address "$faucet" \\
  --out-file tx.body >/dev/null
cardano-cli conway transaction sign --tx-body-file tx.body --signing-key-file /devnet/faucet/payment.skey \\
  --out-file tx.signed
cardano-cli conway transaction submit --tx-file tx.signed >/dev/null
echo "$(cardano-cli conway transaction txid --tx-file tx.signed --output-text) $payee $PWD/tx.signed"
"""
# How long a submitted transfer may take to reach a block before it is submitted again, and how many times: a node
# that adopts a block of its own drops the block's transactions from its mempool, and when the block then loses a
# slot battle (in the cluster, two pools may lead a slot) they are gone, as from cardano-node's, unless another
# node's mempool holds them. A wallet submits the transaction again; so does the check.
RESUBMIT_AFTER = 30
SUBMISSIONS = 3


class Failed(Exception):
    """A phase that did not pass, with what it saw."""


# ---------------------------------------------------------------- what the run reads (pure)

def override(port: int, image: str | None) -> str:
    """The second Compose file: Scarab's port on `port` of the loopback address, and `image` (never pulled, as it
    is local) for the Scarab service when one is given."""
    lines = ["services:", "  scarab:"]
    if image is not None:
        lines += [f"    image: {json.dumps(image)}", "    pull_policy: never"]
    lines += ["    ports: !override", f"      - {json.dumps(f'127.0.0.1:{port}:{NODE_PORT}')}"]
    return "\n".join(lines) + "\n"


def containers(text: str) -> dict[str, dict]:
    """`docker compose ps --all --format json` as {service: its container}: one JSON object per line (Compose 2.21
    and later) or one array (earlier)."""
    text = text.strip()
    if not text:
        return {}
    rows = json.loads(text) if text.startswith("[") else [json.loads(line) for line in text.splitlines() if line]
    return {row["Service"]: row for row in rows}


def ended(row: dict | None) -> int | None:
    """The exit status of a container that has ended, or None while it has not (or does not exist)."""
    if row is None or row.get("State") != "exited":
        return None
    return row.get("ExitCode")


def said(log: str, prefix: str) -> list[str]:
    """What the genesis service said it did, in order: its lines that start with `prefix`, without it."""
    lines = (line.partition(prefix) for line in log.splitlines())
    return [rest for head, sep, rest in lines if sep and not head]


def events(log: str, name: str) -> list[dict]:
    """The node's log events called `name`; lines that are not JSON objects are skipped."""
    found = []
    for line in log.splitlines():
        try:
            event = json.loads(line)
        except json.JSONDecodeError:
            continue
        if isinstance(event, dict) and event.get("event") == name:
            found.append(event)
    return found


def block(tip: str) -> int | None:
    """The block number `query tip` answered, or None when the answer names none."""
    try:
        answer = json.loads(tip)
    except json.JSONDecodeError:
        return None
    number = answer.get("block") if isinstance(answer, dict) else None
    return number if isinstance(number, int) and not isinstance(number, bool) else None


def issuers(state: str) -> set[str]:
    """The pools (cold key hashes) in the operational certificate counters of a `query protocol-state
    --output-json` answer: the pools of which a block is on the answering node's chain; empty for an answer that
    is not one."""
    try:
        answer = json.loads(state)
    except json.JSONDecodeError:
        return set()
    counters = answer.get("oCertCounters") if isinstance(answer, dict) else None
    return set(counters) if isinstance(counters, dict) else set()


def lovelace(utxo: str) -> int:
    """The lovelace of a `query utxo --output-json` answer, summed over its outputs."""
    answer = json.loads(utxo)
    return sum(output["value"]["lovelace"] for output in answer.values())


def pays(utxo: str, payee: str) -> bool:
    """Whether a `query utxo --output-json` answer holds an output paying `AMOUNT` lovelace to `payee`."""
    answer = json.loads(utxo)
    return any(o.get("address") == payee and o.get("value", {}).get("lovelace") == AMOUNT for o in answer.values())


def wait_for(what: str, condition: Callable[[], object], timeout: float, every: float = 2.0,
             clock: Callable[[], float] = time.monotonic, pause: Callable[[float], None] = time.sleep) -> object:
    """The first true value of `condition()` that it returned within `timeout` seconds; Failed naming `what` once
    the time is over, also when the call that ended after it was true. No call starts after the time is over; each
    call's own time is bounded by its caller."""
    deadline = clock() + timeout
    while True:
        got = condition()
        left = deadline - clock()
        if got and left >= 0:
            return got
        if left <= 0:
            raise Failed(f"{what}: not within {timeout:g} s")
        pause(min(every, left))
        if deadline - clock() <= 0:
            raise Failed(f"{what}: not within {timeout:g} s")


def warnings(stderr: str) -> str:
    """What Compose wrote to standard error but its informational log lines (`level=info`, as when it asks a registry
    for an artifact's referrers and the registry has no such API)."""
    return "\n".join(line for line in stderr.splitlines() if line.strip() and "level=info" not in line).strip()


def sources(values: list[str] | None) -> dict[str, str]:
    """`--oci` values (`<file>=oci://<repository>@sha256:<digest>`) as {file: source}; ValueError for a file that is
    not one, a repeated file, or a source that is not a registry reference by digest."""
    found: dict[str, str] = {}
    for value in values or ():
        name, sep, source = value.partition("=")
        if not sep or name not in FILES or name in found or not OCI.fullmatch(source):
            raise ValueError(f"--oci {value!r}: expected <file>=oci://<repository>@sha256:<digest>, <file> one of "
                             f"{list(FILES)}, each once")
        found[name] = source
    return found


def host_mounts(model: dict) -> list[str]:
    """Every mount of a `docker compose config --format json` model that is not the named volume `devnet`, and every
    service that mounts another container's volumes."""
    strange = []
    for name, service in model.get("services", {}).items():
        if service.get("volumes_from"):
            strange.append(f"{name}: volumes_from {service['volumes_from']}")
        for mount in service.get("volumes", []):
            if mount.get("type") != "volume" or mount.get("source") != "devnet":
                strange.append(f"{name}: {mount.get('type')} {mount.get('source')}:{mount.get('target')}")
    return strange


# ---------------------------------------------------------------- Docker

def run(command: list[str], *, env: dict | None = None, timeout: float = 600, check: bool = True,
        stdin: str | None = None) -> subprocess.CompletedProcess:
    result = subprocess.run(command, capture_output=True, text=True, timeout=timeout, env=env, input=stdin)
    if check and result.returncode != 0:
        raise Failed(f"{' '.join(command[:6])} ... exited with {result.returncode}: "
                     f"{(result.stderr or result.stdout).strip()[-600:]}")
    return result


class Devnet:
    """A file's services under its project, through `docker compose` with the file and its second file."""

    def __init__(self, file: File, project: str, second: Path, cache: Path):
        self.file = file
        self.base = ["docker", "compose", "-p", project, "-f", str(file.path), "-f", str(second)]
        self.cache = cache

    def prefix(self, keep: bool = False) -> list[str]:
        """What a `docker compose` command runs under: the caller's environment without `SCARAB_DEVNET_KEEP`, unless
        `keep`, and with the run's own cache for the artifacts Compose fetches from a registry. `env` sets them in
        the child, so the check copies nothing of the environment, a registry credential included."""
        return ["env", "-u", "SCARAB_DEVNET_KEEP", f"XDG_CACHE_HOME={self.cache}",
                *(["SCARAB_DEVNET_KEEP=1"] if keep else [])]

    def compose(self, *args: str, keep: bool = False, timeout: float = 600, check: bool = True):
        return run([*self.prefix(keep), *self.base, *args], timeout=timeout, check=check)

    def cli(self, script: str, timeout: float = 120, check: bool = True) -> subprocess.CompletedProcess:
        return self.compose("exec", "-T", "cli", "bash", "-c", script, timeout=timeout, check=check)

    def services(self) -> dict[str, dict]:
        return containers(self.compose("ps", "--all", "--format", "json").stdout)

    def log(self, service: str) -> str:
        return self.compose("logs", "--no-color", "--no-log-prefix", service).stdout

    def tip(self, socket_path: str = "/devnet/node.socket") -> int | None:
        answer = self.cli(f"cardano-cli conway query tip --socket-path {socket_path}", timeout=30, check=False)
        return block(answer.stdout) if answer.returncode == 0 else None

    def start_time(self) -> str:
        return self.cli("jq -r .systemStart /devnet/env/shelley-genesis.json").stdout.strip()

    def sockets(self) -> dict[str, str]:
        """Every node's socket in the volume, by service: Scarab's, and each cardano-node pool's."""
        return {"scarab": "/devnet/node.socket", **{p: f"/devnet/{p}/node.socket" for p in self.file.pools}}

    def pool_id(self, n: int) -> str:
        return self.cli(f"cardano-cli conway stake-pool id --output-format hex "
                        f"--cold-verification-key-file /devnet/env/pools-keys/pool{n}/cold.vkey").stdout.strip()

    def issuers(self, socket_path: str) -> set[str]:
        return issuers(self.cli(f"cardano-cli conway query protocol-state --output-json --socket-path {socket_path}",
                                timeout=30, check=False).stdout)


# ---------------------------------------------------------------- the phases

def up(devnet: Devnet, expected: str, keep: bool = False) -> None:
    """`up -d`, then the genesis service's end: status 0, having said `expected` last."""
    devnet.compose("up", "-d", keep=keep)
    status = wait_for("the genesis service ending", lambda: ended(devnet.services().get("genesis")) is not None,
                      timeout=120) and ended(devnet.services().get("genesis"))
    lines = said(devnet.log("genesis"), devnet.file.said)
    if status != 0 or not lines or not lines[-1].startswith(expected):
        raise Failed(f"the genesis service ended with {status} saying {lines[-3:]}, not '{expected}...'")


def forges(devnet: Devnet, past: int, timeout: float, node: str = "scarab") -> int:
    """The tip's block number of `node` (by default Scarab), read through its socket, once it is above `past`."""
    socket_path = devnet.sockets()[node]
    return wait_for(f"{node}'s tip above block {past}", lambda: (lambda b: b if b is not None and b > past else None)(
        devnet.tip(socket_path)), timeout=timeout)


def left(deadline: float) -> float:
    """The seconds until `deadline` (`time.monotonic()`), none when it is past."""
    return max(0.0, deadline - time.monotonic())


def stop(devnet: Devnet, summary: dict, phase: str) -> None:
    """The devnet stopped as Ctrl-C stops it: Scarab ending as a SIGTERM ends it, within its grace."""
    began = time.monotonic()
    devnet.compose("stop", timeout=GRACE + 60)
    seconds = time.monotonic() - began
    services = devnet.services()
    status = ended(services.get("scarab"))
    pools = {p: ended(services.get(p)) for p in devnet.file.pools}
    snapshots = events(devnet.log("scarab"), "shutdownSnapshot")
    summary[phase] = {"stopSeconds": round(seconds, 1), "exitCode": status,
                      "shutdownSnapshot": snapshots[-1] if snapshots else None,
                      **{f"{p}ExitCode": code for p, code in pools.items()}}
    if status != STOP_STATUS:
        raise Failed(f"Scarab ended with {status} when stopped, not {STOP_STATUS}")
    # cardano-node 11.1.3 ends on SIGTERM with ExitSuccess (Cardano/Node/Handlers/TopLevel.hs)
    killed = {p: code for p, code in pools.items() if code != 0}
    if killed:
        raise Failed(f"cardano-node pools ended with {killed} when stopped, not 0")
    if seconds >= GRACE:
        raise Failed(f"the devnet took {seconds:.1f} s to stop, not less than Scarab's grace of {GRACE} s")


def exchanged(devnet: Devnet, deadline: float) -> dict:
    """In the cluster: each cardano-node pool's chain holds a block of Scarab (pool 1), and Scarab's chain a block of
    each pool, by `deadline` (`time.monotonic()`); the pools' ids."""
    ids = {n: devnet.pool_id(n) for n in (1, 2, 3)}
    sockets = devnet.sockets()
    holds = {**{p: {ids[1]} for p in devnet.file.pools}, "scarab": {ids[2], ids[3]}}
    for node, wanted in holds.items():
        wait_for(f"{node}'s chain holding a block of each of {sorted(wanted)}",
                 lambda node=node, wanted=wanted: wanted <= devnet.issuers(sockets[node]), timeout=left(deadline))
    return {f"pool{n}": i for n, i in ids.items()}


def check(devnet: Devnet, args: argparse.Namespace, summary: dict) -> None:
    config = devnet.compose("config", "--quiet")
    warned = warnings(config.stderr)
    if warned:
        raise Failed(f"docker compose config warned: {warned[:300]}")
    # the file alone, as it is published: its services mount the volume and nothing else
    model = json.loads(run([*devnet.prefix(), "docker", "compose", "-f", str(devnet.file.path), "config", "--format",
                            "json"]).stdout)
    strange = host_mounts(model)
    if strange:
        raise Failed(f"the file mounts something other than its volume: {strange}")

    up(devnet, MADE)
    start = devnet.start_time()
    # a second `up` at once, while the nodes start and Scarab may have no socket yet, leaves the devnet as it is
    up(devnet, devnet.file.left)
    if devnet.start_time() != start:
        raise Failed(f"a second up while the nodes started made a new devnet ({devnet.start_time()}, was {start})")
    # one deadline for the first blocks and, in the cluster, their exchange
    deadline = time.monotonic() + args.first_block_timeout
    tip = forges(devnet, args.blocks - 1, left(deadline))
    # in the cluster the pools may make the first blocks: Scarab's are on their chains once they were exchanged
    pools = exchanged(devnet, deadline) if devnet.file.pools else None
    forged = events(devnet.log("scarab"), "forged")
    if not forged:
        raise Failed("Scarab's log has no forged event")
    funds = lovelace(devnet.cli('cardano-cli conway query utxo --address "$(cat /devnet/faucet/payment.addr)" '
                                '--output-json').stdout)
    if funds <= 0:
        raise Failed("the faucet's address holds no UTxO")
    txid, payee, signed = devnet.cli(TRANSFER).stdout.split()

    def paid(socket_path: str = "/devnet/node.socket") -> bool:
        return pays(devnet.cli(f"cardano-cli conway query utxo --tx-in {txid}#0 --output-json "
                               f"--socket-path {socket_path}", timeout=30, check=False).stdout or "{}", payee)
    def paid_everywhere() -> bool:
        return all(paid(socket_path) for socket_path in devnet.sockets().values())
    submissions = 1
    while True:
        try:
            wait_for(f"the transfer {txid} paying {payee}, through every node's socket", paid_everywhere,
                     timeout=RESUBMIT_AFTER)
            break
        except Failed:
            if submissions == SUBMISSIONS:
                raise
        # the same signed transaction again; refused when its input is spent already, and then the wait shows why
        devnet.cli(f"cardano-cli conway transaction submit --tx-file {signed}", check=False)
        submissions += 1
    summary["new"] = {"systemStart": start, "tip": tip, "forgedEvents": len(forged), "firstForged": forged[0],
                      "pools": pools, "faucetLovelace": funds, "transfer": txid, "submissions": submissions}

    before = devnet.tip()
    up(devnet, devnet.file.left)
    after = devnet.tip()
    if devnet.start_time() != start or before is None or after is None or after < before:
        raise Failed(f"a second up changed the devnet: start {devnet.start_time()} (was {start}), "
                     f"tip {after} (was {before})")
    summary["again"] = {"tipBefore": before, "tipAfter": after}

    last = {node: devnet.tip(socket_path) for node, socket_path in devnet.sockets().items()}
    unread = [node for node, tip_before in last.items() if tip_before is None]
    if unread:
        raise Failed(f"no tip was read before the stop through the sockets of {unread}")
    stop(devnet, summary, "stop")
    up(devnet, devnet.file.resumed, keep=True)
    if devnet.start_time() != start:
        raise Failed(f"SCARAB_DEVNET_KEEP=1 made a new devnet ({devnet.start_time()}, was {start})")
    # every node resumes the chain: its tip grows past its own before the stop, and it still holds the transfer's
    # output, so the chain itself was kept, not only the genesis and the keys
    deadline = time.monotonic() + args.first_block_timeout
    summary["keep"] = {"tipsBeforeStop": last,
                       **{f"{node}Tip": forges(devnet, last[node], left(deadline), node) for node in last}}
    for node, socket_path in devnet.sockets().items():
        if not paid(socket_path):
            raise Failed(f"the resumed devnet does not hold the transfer's output {txid}#0, through {node}'s socket")

    stop(devnet, summary, "stopAgain")
    up(devnet, MADE)
    renewed = devnet.start_time()
    if renewed == start:
        raise Failed(f"a plain up after a stop kept the devnet made for {start}")
    summary["renew"] = {"systemStart": renewed, "tip": forges(devnet, -1, args.first_block_timeout)}


def remains(project: str) -> list[str]:
    """The containers, volumes and networks of the Compose project `project`, with a volume of the name it would give
    its own (`<project>_devnet`) that Compose did not make; Failed when Docker cannot list them."""
    label = f"label=com.docker.compose.project={project}"
    found = run(["docker", "ps", "--all", "--quiet", "--filter", label], timeout=60).stdout.split()
    found += run(["docker", "volume", "ls", "--quiet", "--filter", label], timeout=60).stdout.split()
    found += run(["docker", "network", "ls", "--quiet", "--filter", label], timeout=60).stdout.split()
    named = run(["docker", "volume", "ls", "--format", "{{.Name}}"], timeout=60).stdout.split()
    return found + [v for v in named if v == f"{project}_devnet" and v not in found]


def forget(project: str) -> None:
    """The project's containers, then its volumes and networks, removed by the label Compose gives them, without its
    file."""
    label = f"label=com.docker.compose.project={project}"
    kinds = ((["docker", "ps", "--all", "--quiet"], ["docker", "rm", "--force"]),
             (["docker", "volume", "ls", "--quiet"], ["docker", "volume", "rm", "--force"]),
             (["docker", "network", "ls", "--quiet"], ["docker", "network", "rm"]))
    for listing, removal in kinds:
        found = run([*listing, "--filter", label], timeout=60, check=False).stdout.split()
        if found:
            run([*removal, *found], timeout=GRACE + 60, check=False)


def teardown(devnet: Devnet, project: str, logs: Path | None, summary: dict) -> list[str]:
    """Logs saved, then `down -v`, whatever the saving did; the reasons the project is not known to be gone."""
    problems = []
    try:
        if logs is not None:
            logs.mkdir(parents=True, exist_ok=True)
            for service in ("genesis", "scarab", *devnet.file.pools, "cli"):
                # bounded, so that the removal below starts within a SIGTERM's grace
                got = devnet.compose("logs", "--no-color", service, timeout=60, check=False)
                if got.returncode != 0:
                    problems.append(f"the {service} service's log was not read ({got.returncode}): "
                                    f"{got.stderr.strip()[-200:]}")
                (logs / f"{service}.log").write_text(got.stdout)
    except (OSError, subprocess.SubprocessError) as e:
        problems.append(f"the logs were not saved: {e}")
    finally:
        try:
            try:
                down = devnet.compose("down", "--volumes", "--timeout", str(GRACE), timeout=300, check=False)
                failed = (f"docker compose down exited with {down.returncode}: {down.stderr.strip()[-300:]}"
                          if down.returncode != 0 else None)
            except (OSError, subprocess.SubprocessError) as e:
                failed = f"docker compose down did not end: {e}"
            if failed is not None:
                problems.append(failed)
                # a file Compose could not load again (a registry out of reach): the project's own, by its label
                forget(project)
            left = remains(project)
            summary["teardown"] = {"left": left}
            if left:
                problems.append(f"left after down: {left}")
        except (Failed, OSError, subprocess.SubprocessError) as e:
            problems.append(f"the project's removal is not confirmed: {e}")
    return problems


def free_port() -> int:
    """A loopback port that is free now."""
    with socket.socket() as probe:
        probe.bind(("127.0.0.1", 0))
        return probe.getsockname()[1]


# ---------------------------------------------------------------- the image

def newest(paths: Iterable[Path], since: float) -> Path:
    """The one path written at or after `since`; Failed when there is not exactly one."""
    fresh = [p for p in paths if p.stat().st_mtime >= since]
    if len(fresh) != 1:
        raise Failed(f"expected one assembly JAR written by the build, found {[p.name for p in fresh]}")
    return fresh[0]


def build(tag: str) -> None:
    """`node/assembly` in the JDK image, then the release image's recipe over that JAR, tagged `tag`."""
    sys.path.insert(0, str(ROOT / "scripts"))
    from devnet.util import CacheRefused, cache_dir  # noqa: E402 (the dependency cache CONTRIBUTING.md mounts)
    try:
        cache = cache_dir()
    except CacheRefused as refused:
        raise Failed(str(refused)) from refused
    (cache / "home").mkdir(parents=True, exist_ok=True)
    common = run(["git", "-C", str(ROOT), "rev-parse", "--path-format=absolute", "--git-common-dir"]).stdout.strip()
    commit = run(["git", "-C", str(ROOT), "rev-parse", "HEAD"]).stdout.strip()
    began = time.time()
    run(["docker", "run", "--rm", "-v", f"{ROOT}:/work", "-v", f"{cache}:/work/.cache", "-v", f"{common}:{common}:ro",
         "-w", "/work", "--user", f"{os.getuid()}:{os.getgid()}", "-e", "HOME=/work/.cache/home", JDK_IMAGE,
         "bash", "scripts/sbtw", "node/assembly"], timeout=3600)
    jar = newest((ROOT / "node" / "target").glob("scala-*/scarab-node-*-assembly.jar"), began)
    with tempfile.TemporaryDirectory(prefix="devnet-compose-image-") as context:
        shutil.copyfile(jar, Path(context) / "app.jar")
        shutil.copyfile(ROOT / "scripts" / "scarab-jvm", Path(context) / "scarab-jvm")
        run(["docker", "build", "--platform", "linux/amd64", "-f", str(ROOT / "docker" / "candidate.Dockerfile"),
             "--build-arg", "SCARAB_VERSION=0.0.0-devnet-check", "--build-arg", f"SCARAB_COMMIT={commit}",
             "-t", tag, context], timeout=1800)


# ---------------------------------------------------------------- the run

def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0],
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    image = parser.add_mutually_exclusive_group()
    image.add_argument("--build", action="store_true", help="build an image of this checkout and use it")
    image.add_argument("--image", help="a Scarab image already built (never pulled)")
    parser.add_argument("--file", action="append", choices=list(FILES),
                        help="a file to run (default: both, single first)")
    parser.add_argument("--oci", action="append", metavar="FILE=oci://REPOSITORY@sha256:DIGEST",
                        help="take FILE from the registry, as published, instead of the checkout")
    parser.add_argument("--project", default=f"scarab-devnet-check-{os.getpid()}",
                        help="the start of the Compose project names, `<project>-<file>`, which no container or volume "
                             "may have yet (default: one of this run's own)")
    parser.add_argument("--port", type=int, help="the loopback port Scarab's port is published on "
                                                 "(default: one that is free)")
    parser.add_argument("--blocks", type=int, default=3, help="the block number the first tip must reach")
    parser.add_argument("--first-block-timeout", type=float, default=180.0,
                        help="seconds for Scarab to forge, and in the cluster for the nodes to exchange blocks, "
                             "after an up")
    parser.add_argument("--logs", type=Path, help="a directory for every service's log and summary.json")
    parser.add_argument("--keep-image", action="store_true",
                        help="keep the image --build made, as scarab-devnet-check:<project>")
    args = parser.parse_args(argv)
    if args.blocks < 1 or (args.port is not None and not 0 < args.port < 65536):
        parser.error("--blocks must be at least 1 and --port a port number")
    if not PROJECT.fullmatch(args.project):
        parser.error("--project must be a Compose project name: lower-case letters, digits, '-' and '_', "
                     "starting with a letter or a digit")
    if args.logs is not None and args.logs.exists() and not args.logs.is_dir():
        parser.error(f"--logs {args.logs} is not a directory")
    try:
        published = sources(args.oci)
    except ValueError as e:
        parser.error(str(e))
    if published and args.file:
        parser.error("--oci names the files it runs: not with --file")
    if published and (args.build or args.image):
        parser.error("--oci runs the Scarab image the artifact pins: neither --build nor --image")
    names = dict.fromkeys(args.file or (published or FILES))
    files = [FILES[name]._replace(path=published[name]) if name in published else FILES[name] for name in names]

    # a project is the run's own only if no other run holds it and nothing of it exists yet: the teardown removes
    # everything it has
    with contextlib.ExitStack() as claims:
        for file in files:
            project = f"{args.project}-{file.name}"
            path = Path(tempfile.gettempdir()) / f"scarab-devnet-check-{project}.lock"
            claim = claims.enter_context(path.open("w"))
            try:
                fcntl.flock(claim, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except OSError:
                print(f"another check runs the Compose project {project}", file=sys.stderr)
                return 2
            claims.callback(path.unlink, missing_ok=True)
            try:
                taken = remains(project)
            except (Failed, OSError, subprocess.SubprocessError) as e:
                print(f"Docker did not list the project's containers and volumes: {e}", file=sys.stderr)
                return 2
            if taken:
                print(f"the Compose project {project} already has containers or volumes {taken}; "
                      f"choose another --project", file=sys.stderr)
                return 2
        return owned(args, files)


def owned(args: argparse.Namespace, files: list[File]) -> int:
    """The run, once every file's project is claimed: the image built (with `--build`), then each file's phases and
    teardown, then the image removed (when the run built it)."""
    # a tag of the run's own, unless the image is kept: an image the run did not build is never removed
    tag = (f"scarab-devnet-check:{args.project}" if args.keep_image
           else f"scarab-devnet-check:{args.project}-{secrets.token_hex(4)}") if args.build else args.image
    summary: dict = {"image": tag or "the files' own"}
    failures: list[str] = []
    built = False  # the image is removed only if this run built it
    # `docker stop`, a CI runner's cancellation: the teardown runs, as on Ctrl-C
    signal.signal(signal.SIGTERM, lambda signum, frame: sys.exit(128 + signum))
    try:
        if args.build:
            build(tag)
            built = True
        for file in files:
            summary[file.name], failed = run_file(args, file, tag)
            failures += [f"{file.name}: {f}" for f in failed]
    except (Failed, subprocess.SubprocessError, OSError) as e:
        failures.append(f"the image: {type(e).__name__}: {e}")
    finally:
        signal.signal(signal.SIGTERM, signal.SIG_IGN)
        if built and not args.keep_image:
            try:
                run(["docker", "image", "rm", tag], timeout=120)
            except (Failed, OSError, subprocess.SubprocessError) as e:
                failures.append(f"the image {tag} was not removed: {e}")
    if args.logs is not None:
        try:
            args.logs.mkdir(parents=True, exist_ok=True)
            (args.logs / "summary.json").write_text(
                json.dumps({**summary, "failures": failures, "passed": not failures}, indent=2) + "\n")
        except OSError as e:
            failures.append(f"summary.json was not written: {e}")
    summary["failures"] = failures
    summary["passed"] = not failures
    print(json.dumps(summary, indent=2))
    return 0 if not failures else 1


def run_file(args: argparse.Namespace, file: File, tag: str | None) -> tuple[dict, list[str]]:
    """One file's phases, then its teardown, whatever the phases did; its summary and failures."""
    project = f"{args.project}-{file.name}"
    port = args.port if args.port is not None else free_port()
    summary: dict = {"project": project, "port": port}
    failures: list[str] = []
    signal.signal(signal.SIGTERM, lambda signum, frame: sys.exit(128 + signum))
    with tempfile.TemporaryDirectory(prefix="devnet-compose-") as scratch:
        second = Path(scratch) / "check.yaml"
        second.write_text(override(port, tag))
        (Path(scratch) / "cache").mkdir()
        devnet = Devnet(file, project, second, Path(scratch) / "cache")
        try:
            check(devnet, args, summary)
        except (Failed, subprocess.SubprocessError, OSError, ValueError, KeyError) as e:
            failures.append(f"{type(e).__name__}: {e}")
        finally:
            # nothing interrupts the teardown once it began
            signal.signal(signal.SIGTERM, signal.SIG_IGN)
            failures += teardown(devnet, project, None if args.logs is None else args.logs / file.name, summary)
    return summary, failures


if __name__ == "__main__":
    sys.exit(main())
