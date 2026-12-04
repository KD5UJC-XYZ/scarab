#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""The newcomer devnet's Compose file (`docker/devnet/compose.yaml`, #1630) run end to end, as a newcomer runs it.

    python3 scripts/devnet_compose_check.py --build                 an image of this checkout first (the CI job)
    python3 scripts/devnet_compose_check.py --image scarab:local    an image already built
    python3 scripts/devnet_compose_check.py                         the release image the file names

The file runs unchanged, with a second Compose file (written to a temporary directory) that publishes the node's
node-to-node port on `--port` of the loopback address instead of 3001 and, with `--build` or `--image`, names the
Scarab image. The project is `--project`, by default a name of the run's own, and the port, by default, one that
is free. The run refuses (status 2) a project that another check holds (a lock file in the temporary directory) or
that already has a container or a volume, its own volume's name among them, since its teardown removes everything
the project has. So it runs beside a devnet of the file's own name, or another check. First the file alone, as it is
published, is resolved with `docker compose config`, and every mount of its services must be its volume. The phases,
each judged before the next starts:

1. `up -d` makes a devnet: the `genesis` service ends with status 0 and says it made one; a second `up -d` at
   once, while the node starts, leaves it as it is (the same start time); `query tip` through the node's socket,
   in the `cli` container, reaches block `--blocks` within `--first-block-timeout` seconds; the node's log has
   `forged` events; the faucet's address holds a UTxO; and a 5 ADA transfer from the faucet's key to a new key,
   built, signed and submitted with `cardano-cli` in the `cli` container, pays its payee.
2. Another `up -d`, with the node forging, leaves the devnet as it is: the same start time, and a tip no lower.
3. The node stopped with `docker compose stop` ends with status 143 (the end of a SIGTERM) within the file's grace;
   `up -d` with `SCARAB_DEVNET_KEEP=1` resumes the same devnet: the same start time, the tip grows past the one
   read before the stop, and the transfer's output is still there.
4. Stopped again, a plain `up -d` makes a new devnet: another start time, and the node forges on it.

Then `down -v`, also after a failure, Ctrl-C or SIGTERM, after which neither a container nor a volume of the project
is left. Every service's log goes to `--logs` (when given) before the teardown, with `summary.json`. Exit 0 when
every phase passed, 1 when one failed (its failure printed), 2 on a usage error or a project already in use.

Needs Docker with Compose 2.34.0 or later, as the file does (docs/running/devnet-compose.md). `--build` runs
`node/assembly` in the JDK image (`scarab-jdk:local`, built from `docker/jdk.Dockerfile`) with the dependency cache,
as CONTRIBUTING.md builds, and builds the image from `docker/candidate.Dockerfile`, the release image's recipe; the
image is removed at the end unless `--keep-image`, and an image the run did not build is never removed.
"""
from __future__ import annotations

import argparse
from collections.abc import Callable, Iterable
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

ROOT = Path(__file__).resolve().parents[1]
COMPOSE = ROOT / "docker" / "devnet" / "compose.yaml"
JDK_IMAGE = "scarab-jdk:local"
NODE_PORT = 3001  # the node-to-node port inside the Scarab container
STOP_STATUS = 143  # the end of a SIGTERM
GRACE = 120  # seconds: the scarab service's stop_grace_period
AMOUNT = 5_000_000  # lovelace the transfer pays
SAID = "scarab-devnet: "  # how the genesis service starts the lines that say what it did
MADE, LEFT, RESUMED = "made a new devnet", "the node is running", "SCARAB_DEVNET_KEEP=1: the node resumes"
PROJECT = re.compile(r"[a-z0-9][a-z0-9_-]*")  # what Compose takes as a project name

# The transfer, run with bash in the `cli` container: a new key, then 5 ADA to its address from the faucet's first
# UTxO; prints the transaction id and the payee's address.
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
echo "$(cardano-cli conway transaction txid --tx-file tx.signed --output-text) $payee"
"""


class Failed(Exception):
    """A phase that did not pass, with what it saw."""


# ---------------------------------------------------------------- what the run reads (pure)

def override(port: int, image: str | None) -> str:
    """The second Compose file: the node's port on `port` of the loopback address, and `image` (never pulled, as it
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


def said(log: str) -> list[str]:
    """What the genesis service said it did, in order: its `scarab-devnet: ` lines without the prefix."""
    lines = (line.partition(SAID) for line in log.splitlines())
    return [rest for _, sep, rest in lines if sep]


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


# ---------------------------------------------------------------- Docker

def run(command: list[str], *, env: dict | None = None, timeout: float = 600, check: bool = True,
        stdin: str | None = None) -> subprocess.CompletedProcess:
    result = subprocess.run(command, capture_output=True, text=True, timeout=timeout, env=env, input=stdin)
    if check and result.returncode != 0:
        raise Failed(f"{' '.join(command[:6])} ... exited with {result.returncode}: "
                     f"{(result.stderr or result.stdout).strip()[-600:]}")
    return result


class Devnet:
    """The project's services, through `docker compose` with the file and its second file."""

    def __init__(self, project: str, second: Path):
        self.base = ["docker", "compose", "-p", project, "-f", str(COMPOSE), "-f", str(second)]

    def compose(self, *args: str, keep: bool = False, timeout: float = 600, check: bool = True):
        env = {k: v for k, v in os.environ.items() if k != "SCARAB_DEVNET_KEEP"}
        if keep:
            env["SCARAB_DEVNET_KEEP"] = "1"
        return run([*self.base, *args], env=env, timeout=timeout, check=check)

    def cli(self, script: str, timeout: float = 120, check: bool = True) -> subprocess.CompletedProcess:
        return self.compose("exec", "-T", "cli", "bash", "-c", script, timeout=timeout, check=check)

    def services(self) -> dict[str, dict]:
        return containers(self.compose("ps", "--all", "--format", "json").stdout)

    def log(self, service: str) -> str:
        return self.compose("logs", "--no-color", "--no-log-prefix", service).stdout

    def tip(self) -> int | None:
        answer = self.cli("cardano-cli conway query tip", timeout=30, check=False)
        return block(answer.stdout) if answer.returncode == 0 else None

    def start_time(self) -> str:
        return self.cli("jq -r .systemStart /devnet/env/shelley-genesis.json").stdout.strip()


# ---------------------------------------------------------------- the phases

def up(devnet: Devnet, expected: str, keep: bool = False) -> None:
    """`up -d`, then the genesis service's end: status 0, having said `expected` last."""
    devnet.compose("up", "-d", keep=keep)
    status = wait_for("the genesis service ending", lambda: ended(devnet.services().get("genesis")) is not None,
                      timeout=120) and ended(devnet.services().get("genesis"))
    lines = said(devnet.log("genesis"))
    if status != 0 or not lines or not lines[-1].startswith(expected):
        raise Failed(f"the genesis service ended with {status} saying {lines[-3:]}, not '{expected}...'")


def forges(devnet: Devnet, past: int, timeout: float) -> int:
    """The tip's block number once it is above `past`."""
    return wait_for(f"query tip above block {past}", lambda: (lambda b: b if b is not None and b > past else None)(
        devnet.tip()), timeout=timeout)


def stop(devnet: Devnet, summary: dict, phase: str) -> None:
    """The node stopped as Ctrl-C stops it, ending as a SIGTERM ends it, within the file's grace."""
    began = time.monotonic()
    devnet.compose("stop", "scarab", timeout=180)
    seconds = time.monotonic() - began
    status = ended(devnet.services().get("scarab"))
    snapshots = events(devnet.log("scarab"), "shutdownSnapshot")
    summary[phase] = {"stopSeconds": round(seconds, 1), "exitCode": status,
                      "shutdownSnapshot": snapshots[-1] if snapshots else None}
    if status != STOP_STATUS:
        raise Failed(f"the node ended with {status} when stopped, not {STOP_STATUS}")
    if seconds >= GRACE:
        raise Failed(f"the node took {seconds:.1f} s to stop, not less than the file's grace of {GRACE} s")


def check(devnet: Devnet, args: argparse.Namespace, summary: dict) -> None:
    config = devnet.compose("config", "--quiet")
    if config.stderr.strip():
        raise Failed(f"docker compose config warned: {config.stderr.strip()[:300]}")
    # the file alone, as it is published: its services mount the volume and nothing else
    model = json.loads(run(["docker", "compose", "-f", str(COMPOSE), "config", "--format", "json"]).stdout)
    strange = host_mounts(model)
    if strange:
        raise Failed(f"the file mounts something other than its volume: {strange}")

    up(devnet, MADE)
    start = devnet.start_time()
    # a second `up` at once, while the node starts and may have no socket yet, leaves the devnet as it is
    up(devnet, LEFT)
    if devnet.start_time() != start:
        raise Failed(f"a second up while the node started made a new devnet ({devnet.start_time()}, was {start})")
    tip = forges(devnet, args.blocks - 1, args.first_block_timeout)
    forged = events(devnet.log("scarab"), "forged")
    if not forged:
        raise Failed("the node's log has no forged event")
    funds = lovelace(devnet.cli('cardano-cli conway query utxo --address "$(cat /devnet/faucet/payment.addr)" '
                                '--output-json').stdout)
    if funds <= 0:
        raise Failed("the faucet's address holds no UTxO")
    txid, payee = devnet.cli(TRANSFER).stdout.split()

    def paid() -> bool:
        return pays(devnet.cli(f"cardano-cli conway query utxo --tx-in {txid}#0 --output-json", timeout=30,
                               check=False).stdout or "{}", payee)
    wait_for(f"the transfer {txid} paying {payee}", paid, timeout=90)
    summary["new"] = {"systemStart": start, "tip": tip, "forgedEvents": len(forged), "firstForged": forged[0],
                      "faucetLovelace": funds, "transfer": txid}

    before = devnet.tip()
    up(devnet, LEFT)
    after = devnet.tip()
    if devnet.start_time() != start or before is None or after is None or after < before:
        raise Failed(f"a second up changed the devnet: start {devnet.start_time()} (was {start}), "
                     f"tip {after} (was {before})")
    summary["again"] = {"tipBefore": before, "tipAfter": after}

    last = devnet.tip()
    stop(devnet, summary, "stop")
    up(devnet, RESUMED, keep=True)
    if devnet.start_time() != start:
        raise Failed(f"SCARAB_DEVNET_KEEP=1 made a new devnet ({devnet.start_time()}, was {start})")
    summary["keep"] = {"tipBeforeStop": last, "tip": forges(devnet, last or 0, args.first_block_timeout)}
    # the chain itself was kept, not only the genesis and the keys
    if not paid():
        raise Failed(f"the resumed devnet does not hold the transfer's output {txid}#0")

    stop(devnet, summary, "stopAgain")
    up(devnet, MADE)
    renewed = devnet.start_time()
    if renewed == start:
        raise Failed(f"a plain up after a stop kept the devnet made for {start}")
    summary["renew"] = {"systemStart": renewed, "tip": forges(devnet, -1, args.first_block_timeout)}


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


def remains(project: str) -> list[str]:
    """The containers and volumes of the Compose project `project`, with a volume of the name it would give its own
    (`<project>_devnet`) that Compose did not make; Failed when Docker cannot list them."""
    label = f"label=com.docker.compose.project={project}"
    found = run(["docker", "ps", "--all", "--quiet", "--filter", label], timeout=60).stdout.split()
    found += run(["docker", "volume", "ls", "--quiet", "--filter", label], timeout=60).stdout.split()
    named = run(["docker", "volume", "ls", "--format", "{{.Name}}"], timeout=60).stdout.split()
    return found + [v for v in named if v == f"{project}_devnet" and v not in found]


def teardown(devnet: Devnet, project: str, logs: Path | None, summary: dict) -> list[str]:
    """Logs saved, then `down -v`, whatever the saving did; the reasons the project is not known to be gone."""
    problems = []
    try:
        if logs is not None:
            logs.mkdir(parents=True, exist_ok=True)
            for service in ("genesis", "scarab", "cli"):
                got = devnet.compose("logs", "--no-color", service, check=False)
                if got.returncode != 0:
                    problems.append(f"the {service} service's log was not read ({got.returncode}): "
                                    f"{got.stderr.strip()[-200:]}")
                (logs / f"{service}.log").write_text(got.stdout)
    except (OSError, subprocess.SubprocessError) as e:
        problems.append(f"the logs were not saved: {e}")
    finally:
        try:
            down = devnet.compose("down", "--volumes", "--timeout", str(GRACE), timeout=300, check=False)
            if down.returncode != 0:
                problems.append(f"docker compose down exited with {down.returncode}: {down.stderr.strip()[-300:]}")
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
    from devnet.util import cache_dir  # noqa: E402 (the dependency cache CONTRIBUTING.md mounts)
    cache = cache_dir()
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


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0],
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    image = parser.add_mutually_exclusive_group()
    image.add_argument("--build", action="store_true", help="build an image of this checkout and use it")
    image.add_argument("--image", help="a Scarab image already built (never pulled)")
    parser.add_argument("--project", default=f"scarab-devnet-check-{os.getpid()}",
                        help="the Compose project name, which no container or volume may have yet "
                             "(default: one of this run's own)")
    parser.add_argument("--port", type=int, help="the loopback port the node's port is published on "
                                                 "(default: one that is free)")
    parser.add_argument("--blocks", type=int, default=3, help="the block number the first tip must reach")
    parser.add_argument("--first-block-timeout", type=float, default=180.0,
                        help="seconds for the node to forge after an up")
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

    # the project is the run's own only if no other run holds it and nothing of it exists yet: the teardown
    # removes everything it has
    claim_path = Path(tempfile.gettempdir()) / f"scarab-devnet-check-{args.project}.lock"
    with claim_path.open("w") as claim:
        try:
            fcntl.flock(claim, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except OSError:
            print(f"another check runs the Compose project {args.project}", file=sys.stderr)
            return 2
        try:
            return owned(args)
        finally:
            claim_path.unlink(missing_ok=True)


def owned(args: argparse.Namespace) -> int:
    """The run, once the project is claimed: refused (2) when the project has containers or volumes already."""
    try:
        taken = remains(args.project)
    except (Failed, OSError, subprocess.SubprocessError) as e:
        print(f"Docker did not list the project's containers and volumes: {e}", file=sys.stderr)
        return 2
    if taken:
        print(f"the Compose project {args.project} already has containers or volumes {taken}; "
              f"choose another --project", file=sys.stderr)
        return 2
    port = args.port if args.port is not None else free_port()
    # a tag of the run's own, unless the image is kept: an image the run did not build is never removed
    tag = (f"scarab-devnet-check:{args.project}" if args.keep_image
           else f"scarab-devnet-check:{args.project}-{secrets.token_hex(4)}") if args.build else args.image
    # `docker stop`, a CI runner's cancellation: the teardown runs, as on Ctrl-C
    signal.signal(signal.SIGTERM, lambda signum, frame: sys.exit(128 + signum))
    summary: dict = {"project": args.project, "port": port, "image": tag or "the file's own"}
    failures: list[str] = []
    built = False  # the image is removed only if this run built it
    with tempfile.TemporaryDirectory(prefix="devnet-compose-") as scratch:
        second = Path(scratch) / "check.yaml"
        second.write_text(override(port, tag))
        devnet = Devnet(args.project, second)
        try:
            if args.build:
                build(tag)
                built = True
            check(devnet, args, summary)
        except (Failed, subprocess.SubprocessError, OSError, ValueError, KeyError) as e:
            failures.append(f"{type(e).__name__}: {e}")
        finally:
            # nothing interrupts the teardown once it began
            signal.signal(signal.SIGTERM, signal.SIG_IGN)
            failures += teardown(devnet, args.project, args.logs, summary)
            if built and not args.keep_image:
                try:
                    run(["docker", "image", "rm", tag], timeout=120)
                except (Failed, OSError, subprocess.SubprocessError) as e:
                    failures.append(f"the image {tag} was not removed: {e}")
    if args.logs is not None:
        try:
            (args.logs / "summary.json").write_text(json.dumps({**summary, "failures": failures, "passed": not failures}, indent=2) + "\n")
        except OSError as e:
            failures.append(f"summary.json was not written: {e}")
    summary["failures"] = failures
    summary["passed"] = not failures
    print(json.dumps(summary, indent=2))
    return 0 if not failures else 1

if __name__ == "__main__":
    sys.exit(main())
