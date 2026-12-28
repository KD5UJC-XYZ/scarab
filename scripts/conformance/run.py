#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Write Scarab's reports for pragma-org's node-diversity-conformance site, ready for `publish.py`.

    python3 -I -B scripts/conformance/run.py SCENARIO [SCENARIO ...] --out DIR [options]

For the scenarios given (ledger-rules, uplc-conformance, uplc-turbo, cbor-decoding) it

  1. builds the JDK image (`docker/jdk.Dockerfile`; never java or sbt on the host) when it is absent, probes in it
     the CPU a tool container sees, then builds the `tools` module and exports its runtime classpath. A scenario
     whose tool is not in this checkout is skipped, before anything is fetched; on GitHub Actions a timing scenario
     off its reference CPU ends after the probe (below);
  2. fetches the scenario's pinned inputs (`pins.json`) into a directory of their own (`--inputs`) and verifies them;
  3. runs the tool in a fresh container of the image: no network, the checkout, the dependency cache and the inputs
     read-only, only its own work directory writable. The Plutus scenarios run with the evaluator `--evaluator`
     names (`scenarios.EVALUATORS`), by default the production one, Scarab's own;
  4. checks the report against the scenario's `schema.json` at the pinned site commit, and that it covers the
     corpus (every fixture or vector has a result); with `implementation_commit` in the schema, it must be this
     checkout's commit;
  5. writes `scarab-YYYYMMDD-<scenario>[-<era>][.<evaluator>].json.gz` (the evaluator only when it is not the
     production one), dated by the report's `generated_at` in UTC, and beside it
     `...provenance.json`: the Scarab commit, the inputs and their pins, the tool and its arguments, the image, the
     CPU a tool container sees and its limits (`--cpus`, `--memory`), the checks and the time each phase took, in
     the shape `provenance.py` gives, which is checked before anything is written. No host name, user or host path
     is recorded.

`summary.json` in `--out` lists what each scenario gave: a report, a skip and why, `not-reference-cpu` and why, or a
failure and why. The exit status is 1 if a scenario failed, 2 for a usage error. Nothing is published: that is
`publish.py`'s, on demand. `--dry-run` prints the plan (commands, inputs and report names) without building,
fetching or running anything.

uplc-turbo measures each program's CPU time and allocated bytes, at the default limits with the scenario's 4 GB
heap, on its reference CPU (`scenarios.py`). On GitHub Actions, on a runner of another CPU or one the probe cannot
name, it ends as `not-reference-cpu` before the tools are built, which is no failure; `--any-cpu` measures it there
anyway. Elsewhere it is always measured, and publish.py refuses a report of another CPU. docs/running/conformance.md
has the details.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import platform
import re
import shlex
import subprocess
import sys
import time
import zipfile
from dataclasses import dataclass, field
from datetime import datetime, timezone
from pathlib import Path

# No bytecode in the checkout: `-I` ignores PYTHONDONTWRITEBYTECODE.
sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from conformance import inputs as fetching, provenance, score  # noqa: E402
from conformance.scenarios import (EVALUATORS, PRODUCTION, SCENARIOS, Context, Scenario,  # noqa: E402
                                   compressed_bytes, label, provenance_name, report_date, report_name)
from conformance.schema import UnsupportedSchema, loads, validate  # noqa: E402

ROOT = Path(__file__).resolve().parents[2]
REPOSITORY = "KD5UJC-XYZ/scarab"
LABEL = "xyz.kd5ujc.scarab"
OWNER = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_.-]{0,62}$")
CLASSPATH_LINE = re.compile(r"^/work/\S+$")


class RunError(RuntimeError):
    """A step of the run failed; the message says which and why."""


@dataclass(frozen=True)
class Checkout:
    root: Path
    commit: str
    dirty: bool
    common: Path
    cache: Path


@dataclass
class Outcome:
    scenario: str
    era: str | None
    status: str
    detail: str = ""
    report: str | None = None
    entries: int | None = None
    checks: list[str] = field(default_factory=list)
    evaluator: str = PRODUCTION

    def summary(self) -> dict:
        return {key: value for key, value in self.__dict__.items() if value not in (None, "", [])}


def git(root: Path, *args: str) -> str:
    return subprocess.run(["git", "-C", str(root), *args], check=True, text=True, capture_output=True).stdout.strip()


def checkout_facts(root: Path) -> Checkout:
    sys.path.insert(0, str(root / "scripts"))
    from devnet.util import dependency_cache

    commit = git(root, "rev-parse", "HEAD")
    dirty = bool(git(root, "status", "--porcelain"))
    common = Path(git(root, "rev-parse", "--path-format=absolute", "--git-common-dir"))
    return Checkout(root, commit, dirty, common, dependency_cache(root).path)


def labels(kind: str, owner: str) -> list[str]:
    return ["--label", f"{LABEL}.kind={kind}", "--label", f"{LABEL}.owner={owner}"]


def prepare_cache(checkout: Checkout) -> None:
    """Every build of the tools goes through here before it mounts the dependency cache. One that a build cannot use
    (`devnet.util.cache_dir`) is a failure of the run; else it is created, as a bind mount of a missing directory is
    created by the daemon, as root under a rootful daemon, and the build, which runs as the caller, could not write."""
    from devnet.util import CacheRefused, cache_dir

    try:
        cache_dir(checkout.root)
    except CacheRefused as refused:
        raise RunError(str(refused)) from refused
    checkout.cache.mkdir(parents=True, exist_ok=True)
    if not os.access(checkout.cache, os.W_OK | os.X_OK):
        raise RunError(f"the dependency cache {checkout.cache} is not writable: set SCARAB_CACHE_DIR to one that is")


def build_command(checkout: Checkout, image: str, owner: str) -> list[str]:
    """Compile `tools` and print its runtime classpath, in the image, as CONTRIBUTING's Docker build does."""
    common = [] if checkout.common == checkout.root / ".git" else ["-v", f"{checkout.common}:{checkout.common}:ro"]
    return ["docker", "run", "--rm", "--user", f"{os.getuid()}:{os.getgid()}", *labels("sbt", owner),
            "-v", f"{checkout.root}:/work", "-v", f"{checkout.cache}:/work/.cache", *common,
            "-e", "HOME=/work/.cache/home", "-e", "SBT_GLOBAL_BASE=/tmp/sbt-global", "-w", "/work", image,
            "bash", "scripts/sbtw", "tools/compile", "export tools/Runtime/fullClasspath"]


def parse_classpath(output: str) -> list[str]:
    """The classpath `export` printed: the last line that is a path list under `/work`."""
    lines = [line.strip() for line in output.splitlines() if CLASSPATH_LINE.match(line.strip())]
    if not lines:
        raise RunError("the build printed no tools classpath")
    entries = lines[-1].split(":")
    if not all(entry.startswith("/work/") for entry in entries):
        raise RunError("the tools classpath names a path outside /work")
    return entries


def host_path(entry: str, checkout: Checkout) -> Path:
    if entry.startswith("/work/.cache/"):
        return checkout.cache / entry.removeprefix("/work/.cache/")
    return checkout.root / entry.removeprefix("/work/")


def has_class(classpath: list[str], main: str, checkout: Checkout) -> bool:
    """Whether the main class is on the exported classpath, in a directory or a jar."""
    member = main.replace(".", "/") + ".class"
    for entry in classpath:
        path = host_path(entry, checkout)
        if path.is_dir() and (path / member).is_file():
            return True
        if path.is_file() and path.suffix == ".jar":
            with zipfile.ZipFile(path) as jar:
                if member in jar.namelist():
                    return True
    return False


def tool_arguments(scenario: Scenario, era: str | None, context: Context, evaluator: str) -> list[str]:
    """The tool's arguments: the scenario's, then those that select the evaluator."""
    return [*scenario.arguments(context, era, "/out"), *EVALUATORS[evaluator].flags]


def tool_command(scenario: Scenario, era: str | None, checkout: Checkout, context: Context, classpath: str,
                 inputs_root: Path, work: Path, image: str, owner: str, cpus: str, memory: str,
                 evaluator: str = PRODUCTION) -> list[str]:
    """The tool in a container of its own: no network, everything read-only but its work directory."""
    return ["docker", "run", "--rm", "--network", "none", "--user", f"{os.getuid()}:{os.getgid()}",
            "--cpus", cpus, "--memory", memory, *labels("conformance", owner),
            "-v", f"{checkout.root}:/work:ro", "-v", f"{checkout.cache}:/work/.cache:ro",
            "-v", f"{inputs_root}:/inputs:ro", "-v", f"{work}:/out", "-e", "HOME=/tmp", "-w", "/work", image,
            "java", *scenario.jvm, "-cp", classpath, scenario.main, *tool_arguments(scenario, era, context, evaluator)]


# Printed in a tool container, one labelled line each: the machine's logical CPUs, the CPUs `nproc` reports (the
# image's `nproc` counts the container's quota), the quota as the container's cgroup v2 states it, and the CPU's
# model as the kernel names it (x86).
CPU_PROBE = ('printf "logical %s\\n" "$(grep -c "^processor" /proc/cpuinfo)"; '
             'printf "available %s\\n" "$(nproc)"; printf "quota %s\\n" "$(cat /sys/fs/cgroup/cpu.max)"; '
             'grep -m 1 "^model name" /proc/cpuinfo; true')
# How much of a failed probe's message the provenance keeps.
FAILURE_TEXT = 200


def _count(text: str) -> int | None:
    text = text.strip()
    return int(text) if text.isdecimal() and int(text) > 0 else None


def _quota(text: str) -> float | None:
    """The CPUs a cgroup v2 `cpu.max` (`<quota> <period>` in microseconds) allows; None for `max <period>`, which
    sets no limit, and for anything else."""
    parts = text.split()
    if len(parts) != 2 or not all(part.isdecimal() for part in parts) or int(parts[1]) == 0:
        return None
    return int(parts[0]) / int(parts[1])


def parse_cpu(output: str) -> dict:
    """The CPU from `CPU_PROBE`'s output: its model, None when the kernel names none (as on most ARM CPUs), the
    machine's logical CPUs and those `nproc` reports, each None when it is not a positive number, and the quota."""
    lines = output.splitlines()

    def field(prefix: str) -> str:
        return next((line.removeprefix(prefix) for line in lines if line.startswith(prefix)), "")

    return {"model": field("model name").partition(":")[2].strip() or None,
            "logical_cpus": _count(field("logical ")), "available_cpus": _count(field("available ")),
            "quota_cpus": _quota(field("quota "))}


def _first_line(text: str) -> str:
    lines = text.strip().splitlines()
    return lines[0][:FAILURE_TEXT] if lines else "no message"


def probe_command(image: str, owner: str, cpus: str, memory: str) -> list[str]:
    """`CPU_PROBE` in a container with the tool's flags."""
    return ["docker", "run", "--rm", "--network", "none", "--cpus", cpus, "--memory", memory,
            *labels("conformance", owner), image, "sh", "-c", CPU_PROBE]


def probe_cpu(image: str, owner: str, cpus: str, memory: str) -> dict:
    """The CPU a tool container sees (`parse_cpu`), in a container with the tool's flags; with `failure` when the
    probe could not run or gave no CPU count, saying why."""
    try:
        done = subprocess.run(probe_command(image, owner, cpus, memory), text=True, capture_output=True)
    except OSError as error:
        return {**parse_cpu(""), "failure": f"docker could not be started: {error.strerror or type(error).__name__}"}
    if done.returncode != 0:
        return {**parse_cpu(""), "failure": f"the probe exited {done.returncode}: {_first_line(done.stderr)}"}
    cpu = parse_cpu(done.stdout)
    return cpu if cpu["logical_cpus"] is not None else {**cpu, "failure": "the probe printed no CPU count"}


def environment(image: str, owner: str, cpus: str, memory: str) -> dict:
    """What the tools ran on (`provenance.py` describes each field); a command that cannot run gives None, never an
    exception."""
    def ask(argv: list[str]) -> str | None:
        try:
            done = subprocess.run(argv, text=True, capture_output=True)
        except OSError:
            return None
        text = (done.stdout or done.stderr).strip()
        return text.splitlines()[0] if done.returncode == 0 and text else None

    return {
        "image": image,
        "image_id": ask(["docker", "image", "inspect", "--format", "{{.Id}}", image]),
        "java": ask(["docker", "run", "--rm", "--network", "none", *labels("conformance", owner), image,
                      "java", "-version"]),
        "docker": ask(["docker", "version", "--format", "{{.Server.Version}}"]),
        "python": platform.python_version(),
        "runner": "github-actions" if os.environ.get("GITHUB_ACTIONS") == "true" else "local",
        "cpu": probe_cpu(image, owner, cpus, memory),
        "limits": {"cpus": cpus, "memory": memory},
    }


def off_reference(selected: list[Scenario], env: dict, any_cpu: bool) -> tuple[list[Scenario], list[Outcome]]:
    """On GitHub Actions, unless `any_cpu`: the timing scenarios this runner's CPU is not the reference of, as
    outcomes of their own (`not-reference-cpu`), and the scenarios to run. A CPU the probe could not name is never
    the reference. Elsewhere every scenario runs, and the publisher refuses a timing report of another CPU."""
    model = env["cpu"]["model"]
    seen = model or f"unknown ({env['cpu'].get('failure', 'the kernel names no model')})"
    if env["runner"] != "github-actions" or any_cpu:
        for scenario in selected:
            if scenario.reference_cpu is not None and model != scenario.reference_cpu:
                print(f"{scenario.id}: this CPU, {seen}, is not the reference {scenario.reference_cpu}: publish.py "
                      "will refuse its report", file=sys.stderr)
        return selected, []
    skipped = [scenario for scenario in selected if scenario.reference_cpu is not None
               and model != scenario.reference_cpu]
    return [scenario for scenario in selected if scenario not in skipped], [
        Outcome(scenario.id, era, "not-reference-cpu",
                f"this runner's CPU is {seen}, not the reference {scenario.reference_cpu}: re-run for another runner, "
                "or measure on any CPU (--any-cpu; never published)")
        for scenario in skipped for era in scenario.eras]


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def now() -> datetime:
    return datetime.now(timezone.utc)


def stamp(moment: datetime) -> str:
    return moment.isoformat(timespec="seconds").replace("+00:00", "Z")


def finish(scenario: Scenario, era: str | None, raw: Path, context: Context, out: Path, record: dict) -> Outcome:
    """Check the tool's report, then name, compress and record it; a failed check names no report."""
    outcome = Outcome(scenario.id, era, "failed")
    try:
        report = loads(raw.read_text(encoding="utf-8"))
    except ValueError as error:
        outcome.detail = f"the report is not standard JSON: {error}"
        record["validation"] = {"schema": scenario.schema, "valid": False, "checks": [outcome.detail]}
        return outcome
    site = context.host["site"]
    schema = json.loads((site / scenario.schema).read_text(encoding="utf-8"))
    strict = validate(report, schema)
    unlisted = score.unlisted_results(site, scenario.id)
    errors = validate(report, score.report_schema(site, scenario.id)) if unlisted else strict
    checks = scenario.checks(report, context, era) if isinstance(report, dict) else ["the report is not an object"]
    if isinstance(report, dict) and "implementation_commit" in schema.get("properties", {}):
        if report.get("implementation_commit") != context.commit:
            checks.append(f"implementation_commit is {report.get('implementation_commit')!r}, "
                          f"not this checkout's {context.commit}")
    outcome.entries = scenario.entries(report) if isinstance(report, dict) else None
    outcome.checks = errors[:20] + checks
    record["validation"] = {
        "schema": scenario.schema, "site_commit": context.pins["site"].spec["commit"],
        "schema_errors": len(strict), "checks": checks, "entries": outcome.entries,
        "valid": not errors and not checks,
    }
    if strict and not errors:
        # the errors are all of results the site's fixtures expect and its schema does not list
        used = {item["result"] for item in report["scenarios"]}
        record["validation"]["accepted_results"] = [result for result in unlisted if result in used]
    if errors or checks:
        outcome.detail = f"{len(errors)} schema errors, {len(checks)} failed checks"
        return outcome
    data = raw.read_bytes()
    name = report_name(report_date(report.get("generated_at"), now()), scenario.id, era, record["evaluator"])
    compressed = compressed_bytes(data)
    record.update({"report": name, "sha256": sha256_bytes(compressed), "bytes": len(compressed),
                   "json_sha256": sha256_bytes(data), "generated_at": report.get("generated_at")})
    shape = provenance.problems(record)
    if shape:
        outcome.detail = f"its provenance is not one publish.py takes: {'; '.join(shape[:5])}"
        return outcome
    (out / name).write_bytes(compressed)
    (out / provenance_name(name)).write_text(json.dumps(record, indent=2) + "\n", encoding="utf-8")
    outcome.status, outcome.report = "report", name
    return outcome


def plan(args: argparse.Namespace, checkout: Checkout, selected: list[Scenario], pins: dict) -> None:
    print(f"# dry run: nothing is built, fetched or run; Scarab {checkout.commit}"
          + (" (uncommitted changes)" if checkout.dirty else ""))
    if args.build_image:
        print(shlex.join(["docker", "build", "-f", "docker/jdk.Dockerfile", "-t", args.image, str(checkout.root)]))
    print(shlex.join(probe_command(args.image, args.owner, args.cpus, args.memory)))
    for scenario in selected:
        if scenario.reference_cpu is not None:
            print(f"# {scenario.id}: " + ("measured on any CPU" if args.any_cpu else
                                          f"on GitHub Actions, measured only on {scenario.reference_cpu}"))
    print(shlex.join(build_command(checkout, args.image, args.owner)))
    mounted = {name: f"/inputs/{pin.directory}" for name, pin in pins.items()}
    context = Context(checkout.commit, pins, {}, mounted)
    for scenario in selected:
        if not (checkout.root / scenario.source).is_file():
            print(f"# {scenario.id}: skipped, {scenario.main} is not in this checkout")
            continue
        for name in scenario.inputs:
            pin = pins[name]
            where = pin.spec.get("url") or f"https://github.com/{pin.spec['repository']} at {pin.spec['commit']}"
            print(f"# {scenario.id}: input {name} from {where} into {args.inputs / pin.directory}")
        for era in scenario.eras:
            work = args.out / "work" / label(scenario.id, era, args.evaluator)
            print(shlex.join(tool_command(scenario, era, checkout, context, "<classpath>", args.inputs, work,
                                          args.image, args.owner, args.cpus, args.memory, args.evaluator)))
            print(f"# writes {args.out}/scarab-<date>-{label(scenario.id, era, args.evaluator)}.json.gz and its "
                  ".provenance.json")


def run_one(args: argparse.Namespace, checkout: Checkout, scenario: Scenario, pins: dict, classpath: list[str],
            env: dict, build_seconds: float) -> list[Outcome]:
    """Fetch a scenario's inputs, run its tool once per era and finish each report."""
    started = now()
    clock = time.monotonic()
    host = {name: fetching.fetch(pins[name], args.inputs) for name in scenario.inputs}
    mounted = {name: f"/inputs/{pins[name].directory}" for name in scenario.inputs}
    context = Context(checkout.commit, pins, host, mounted)
    fetch_seconds = time.monotonic() - clock
    outcomes = []
    for era in scenario.eras:
        work = args.out / "work" / label(scenario.id, era, args.evaluator)
        work.mkdir(parents=True, exist_ok=True)
        raw = work / (f"report-{era}.json" if era else "report.json")
        raw.unlink(missing_ok=True)
        command = tool_command(scenario, era, checkout, context, ":".join(classpath), args.inputs, work,
                               args.image, args.owner, args.cpus, args.memory, args.evaluator)
        print(f"running {label(scenario.id, era, args.evaluator)}", file=sys.stderr)
        clock = time.monotonic()
        tool = subprocess.run(command, text=True, capture_output=True)
        run_seconds = time.monotonic() - clock
        (work / "tool.log").write_text(tool.stdout + tool.stderr, encoding="utf-8")
        if tool.returncode != 0 or not raw.is_file():
            outcomes.append(Outcome(scenario.id, era, "failed",
                                    f"the tool exited {tool.returncode}; see work/{label(scenario.id, era, args.evaluator)}/tool.log"))
            continue
        record = {
            "schemaVersion": 1, "scenario": scenario.id, "era": era, "evaluator": args.evaluator,
            "scarab": {"repository": os.environ.get("GITHUB_REPOSITORY", REPOSITORY),
                       "commit": checkout.commit, "dirty": checkout.dirty},
            "tool": {"main": scenario.main, "arguments": tool_arguments(scenario, era, context, args.evaluator),
                     "jvm": list(scenario.jvm), "exit_status": tool.returncode},
            "inputs": [pins[name].record() for name in scenario.inputs],
            "environment": env,
            "timings_seconds": {"build": round(build_seconds, 1), "fetch": round(fetch_seconds, 1),
                                "run": round(run_seconds, 1)},
            "started_at": stamp(started),
            "finished_at": stamp(now()),
        }
        clock = time.monotonic()
        outcome = finish(scenario, era, raw, context, args.out, record)
        outcome.detail = outcome.detail or f"run {run_seconds:.0f} s, checked in {time.monotonic() - clock:.1f} s"
        outcomes.append(outcome)
    return outcomes


def run_scenarios(args: argparse.Namespace, checkout: Checkout, selected: list[Scenario], pins: dict) -> list[Outcome]:
    outcomes: list[Outcome] = []
    runnable = []
    for scenario in selected:
        if (checkout.root / scenario.source).is_file():
            runnable.append(scenario)
        else:
            outcomes += [Outcome(scenario.id, era, "skipped", f"{scenario.main} is not in this checkout")
                         for era in scenario.eras]
    if not runnable:
        return outcomes
    clock = time.monotonic()
    try:
        if args.build_image or subprocess.run(["docker", "image", "inspect", args.image],
                                              capture_output=True).returncode != 0:
            subprocess.run(["docker", "build", "-f", "docker/jdk.Dockerfile", "-t", args.image, str(checkout.root)],
                           cwd=checkout.root, check=True)
    except (subprocess.CalledProcessError, OSError) as error:
        return outcomes + [Outcome(scenario.id, era, "failed", f"the image could not be built: {error}")
                           for scenario in runnable for era in scenario.eras]
    # The CPU first, in the image: a timing scenario off the reference CPU ends here, before the build.
    env = environment(args.image, args.owner, args.cpus, args.memory)
    runnable, skipped = off_reference(runnable, env, args.any_cpu)
    outcomes += skipped
    if not runnable:
        return outcomes
    try:
        prepare_cache(checkout)
        print(f"building tools at {checkout.commit} in {args.image}", file=sys.stderr)
        done = subprocess.run(build_command(checkout, args.image, args.owner), text=True, capture_output=True)
        (args.out / "work").mkdir(parents=True, exist_ok=True)
        (args.out / "work" / "build.log").write_text(done.stdout + done.stderr, encoding="utf-8")
        if done.returncode != 0:
            raise RunError(f"the tools build failed (exit {done.returncode}); see work/build.log")
        classpath = parse_classpath(done.stdout)
    except (RunError, subprocess.CalledProcessError, OSError) as error:
        return outcomes + [Outcome(scenario.id, era, "failed", str(error))
                           for scenario in runnable for era in scenario.eras]
    build_seconds = time.monotonic() - clock
    for scenario in runnable:
        if not has_class(classpath, scenario.main, checkout):
            outcomes += [Outcome(scenario.id, era, "skipped", f"{scenario.main} is not on the tools classpath")
                         for era in scenario.eras]
            continue
        try:
            outcomes += run_one(args, checkout, scenario, pins, classpath, env, build_seconds)
        except (RunError, fetching.InputError, UnsupportedSchema, ValueError, subprocess.CalledProcessError,
                OSError) as error:
            outcomes += [Outcome(scenario.id, era, "failed", f"{type(error).__name__}: {error}")
                         for era in scenario.eras]
    return outcomes


def arguments(argv: list[str]) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("scenarios", nargs="+", choices=sorted(SCENARIOS), metavar="SCENARIO",
                        help=f"one or more of {', '.join(sorted(SCENARIOS))}")
    parser.add_argument("--out", type=Path, required=True, help="where the reports, provenance and summary go")
    parser.add_argument("--inputs", type=Path, help="where the fetched inputs go (default: OUT/inputs)")
    parser.add_argument("--image", default="scarab-jdk:local", help="the JDK image (default: %(default)s)")
    parser.add_argument("--build-image", action="store_true", help="build the image even if it exists")
    parser.add_argument("--owner", default="scarab-conformance", help="owner label of the containers")
    parser.add_argument("--cpus", default="3", help="CPUs of each tool container (default: %(default)s)")
    parser.add_argument("--memory", default="8g", help="memory of each tool container (default: %(default)s)")
    parser.add_argument("--allow-dirty", action="store_true",
                        help="run with uncommitted changes (recorded; publish.py refuses such reports)")
    parser.add_argument("--any-cpu", action="store_true",
                        help="on GitHub Actions, measure a timing scenario on whatever CPU the runner has, not only "
                        "on its reference CPU (publish.py refuses a report of another CPU)")
    parser.add_argument("--evaluator", choices=sorted(EVALUATORS), default=PRODUCTION,
                        help="the Plutus evaluator the scenarios run with: "
                        + "; ".join(f"{e.id}, {e.description}" for e in EVALUATORS.values())
                        + " (default: %(default)s, the production one, whose reports the site reads)")
    parser.add_argument("--dry-run", action="store_true", help="print the plan, run nothing")
    args = parser.parse_args(argv)
    without = [name for name in args.scenarios if args.evaluator not in SCENARIOS[name].evaluators]
    if without:
        parser.error(f"{', '.join(without)} cannot be run with the evaluator {args.evaluator}")
    if not OWNER.match(args.owner):
        parser.error(f"--owner must match {OWNER.pattern}")
    args.out = args.out.resolve()
    args.inputs = (args.inputs or args.out / "inputs").resolve()
    return args


def main(argv: list[str] | None = None) -> int:
    args = arguments(sys.argv[1:] if argv is None else argv)
    selected = [SCENARIOS[name] for name in dict.fromkeys(args.scenarios)]
    pins = fetching.load_pins()
    checkout = checkout_facts(ROOT)
    if args.dry_run:
        plan(args, checkout, selected, pins)
        return 0
    if checkout.dirty and not args.allow_dirty:
        print("the checkout has uncommitted changes: a report names its commit, so commit first "
              "(or --allow-dirty for a report that is not published)", file=sys.stderr)
        return 2
    earlier = sorted(path.name for path in args.out.glob("scarab-*")) if args.out.is_dir() else []
    if earlier:
        print(f"{args.out} already holds reports ({', '.join(earlier[:4])}): give each run a fresh --out, so that "
              "publish.py takes only this run's reports", file=sys.stderr)
        return 2
    args.out.mkdir(parents=True, exist_ok=True)
    args.inputs.mkdir(parents=True, exist_ok=True)
    outcomes = run_scenarios(args, checkout, selected, pins)
    for outcome in outcomes:
        outcome.evaluator = args.evaluator
    summary = {"scarab_commit": checkout.commit, "dirty": checkout.dirty,
               "requested": [scenario.id for scenario in selected],
               "outcomes": [outcome.summary() for outcome in outcomes]}
    (args.out / "summary.json").write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
    for outcome in outcomes:
        label = outcome.scenario + (f" {outcome.era}" if outcome.era else "") + (
            "" if outcome.evaluator == PRODUCTION else f" ({outcome.evaluator})")
        print(f"{outcome.status:8} {label}: {outcome.report or outcome.detail}"
              + (f" ({outcome.entries} entries)" if outcome.entries is not None else ""))
        for check in outcome.checks:
            print(f"         {check}")
    return 1 if any(outcome.status == "failed" for outcome in outcomes) else 0


if __name__ == "__main__":
    sys.exit(main())
