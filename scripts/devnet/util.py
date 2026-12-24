# SPDX-License-Identifier: Apache-2.0
"""Shared constants and Docker/CLI helpers for the devnet scripts."""
import contextlib
import datetime
import json
import os
import pathlib
import shutil
import subprocess
import sys
import time
from dataclasses import dataclass


REPO = pathlib.Path(__file__).resolve().parents[2]
USER = f"{os.getuid()}:{os.getgid()}"  # containers run as the invoking user so mounted run directories stay writable
ENTRY = REPO / "scripts" / "devnet.py"  # re-invoked by the scenarios as `devnet.py --name N load ...`
REFERENCE_IMAGE = "cardano-reference-11.1.3:local"
JDK_IMAGE = "scarab-jdk:local"
FORMER_JDK_IMAGE = "cardano-scala-jdk:local"  # the image's name before the rename; used while only it exists
DATA_DIR = pathlib.Path("/tmp/scarab")
FORMER_DATA_DIR = pathlib.Path("/tmp/cardano-scala-lab")  # the data directory's name before the rename
MAGIC = 1082026
ENV = "/work/env"
QUERY_PORT = 7071
METRICS_PORT = 12798  # the Scala node's `--metrics-listen` port in the devnet (`metrics.py` reads it)
PLUTUS_VMS = ("scarab", "scalus")  # the node's `--plutus-vm` values


@dataclass(frozen=True)
class FollowerSite:
    """Where one Scala follower of a run lives: its container, its files in the run directory and its ports.

    A run's only follower (`key` None) has the names and ports runs have always had: the container `<name>-scala`,
    `follower.jsonl`, `follower-tip.json`, `follower-stop.json`, `scala-sock`, `stall`, `db`, `dump`, `classes`,
    `compare.jsonl` and `whole-state`, the query port `QUERY_PORT` and the metrics port `METRICS_PORT`. With
    several followers in one run (`e2e` with one per Plutus evaluator), each is named by its `key`, a value of
    `PLUTUS_VMS`: `<name>-scala-<key>`, `follower-<key>.jsonl`, `scala-sock-<key>` and so on. Every follower runs
    in the reference container's network namespace, so each of them also takes a query and a metrics port of its
    own: the default ones plus the position of its key in `PLUTUS_VMS`, plus one."""
    key: str | None = None

    def __post_init__(self):
        if self.key is not None and self.key not in PLUTUS_VMS:
            raise ValueError(f"a follower is keyed by a Plutus evaluator of {PLUTUS_VMS}, not {self.key!r}")

    def named(self, base):
        """`base`, suffixed with `-<key>` for a keyed follower."""
        return base if self.key is None else f"{base}-{self.key}"

    def container(self, name):
        return self.named(f"{name}-scala")

    def log(self, root):
        return root / f"{self.named('follower')}.jsonl"

    def cid_file(self, root, launch_id=None):
        """The file where `follow` writes the Docker container ID returned on creation: `follower[-<key>].cid`
        for standalone invocations, or `follower[-<key>].<launch_id>.cid` when scoped to a specific launch."""
        stem = self.named("follower")
        return root / (f"{stem}.{launch_id}.cid" if launch_id else f"{stem}.cid")

    def launch_claim(self, root, launch_id):
        """Marker written by `follow` only after it acquires `lock_file(root)` for `launch_id`."""
        return root / f"{self.named('follower')}.{launch_id}.claim"

    def launch_record(self, root, launch_id):
        """Marker written by `e2e` before spawning `follow` for `launch_id`, so an interrupted creation can be
        recovered by Docker label even if `follow` died before publishing its `.cid` file."""
        return root / f"{self.named('follower')}.{launch_id}.launch"

    def standalone_launch_record(self, root):
        """Durable launch token written by standalone `follow` before `docker create` so an interrupted creation
        can be recovered by Docker label even if the wrapper died before publishing `cid_file(root)`."""
        return root / f"{self.named('follower')}.standalone.launch"

    def classes_dir(self, root, launch_id=None):
        """Frozen classes directory for this follower: `classes[-<key>]` for standalone invocations, or
        `classes[-<key>].<launch_id>` for launch-scoped invocations so cleanup cannot delete a replacement's files."""
        stem = self.named("classes")
        return root / (f"{stem}.{launch_id}" if launch_id else stem)

    def lock_file(self, root):
        """Stable exclusive flock file outside `root` so deleting `root` never unlinks the lock inode."""
        return root.parent / f".{root.name}.{self.named('follower')}.lock"

    def final_tip(self, root):
        """The file that records the tip the follower ended on when the run stopped it (`follower.stop_followers`,
        `oracle.devnet.stop_follower`): `follower-tip.json`, or `follower-tip-<key>.json`."""
        return root / f"{self.named('follower-tip')}.json"

    def stop_record(self, root):
        """The file that records how the follower ended on the run's stop (`follower.stop_followers`):
        `follower-stop.json`, or `follower-stop-<key>.json`."""
        return root / f"{self.named('follower-stop')}.json"

    def directory(self, root, base):
        """The follower's own directory `base` of the run directory (`scala-sock`, `stall`, `db`, `dump`, ...)."""
        return root / self.named(base)

    @property
    def offset(self):
        return 0 if self.key is None else PLUTUS_VMS.index(self.key) + 1

    @property
    def query_port(self):
        return QUERY_PORT + self.offset

    @property
    def metrics_port(self):
        return METRICS_PORT + self.offset

    @property
    def role(self):
        """How messages name it: `follower`, or `<key> follower`."""
        return "follower" if self.key is None else f"{self.key} follower"


SINGLE_FOLLOWER = FollowerSite()
ALL_FOLLOWERS = (SINGLE_FOLLOWER, *(FollowerSite(vm) for vm in PLUTUS_VMS))  # every site a run may use


def follower_plan(plutus_vms):
    """[(site, evaluator)] of a run's followers for its `--plutus-vm` values (None or a list, in order): with none
    the run's only follower and the node's default evaluator (None), with one the only follower and that
    evaluator, with several one keyed follower per evaluator. The same evaluator twice is refused."""
    vms = list(plutus_vms or [])
    if len(set(vms)) != len(vms):
        raise SystemExit(f"--plutus-vm names each evaluator once, not {vms}")
    if len(vms) <= 1:
        return [(SINGLE_FOLLOWER, vms[0] if vms else None)]
    return [(FollowerSite(vm), vm) for vm in vms]


def _populated(path):
    """Whether `path` holds a file. A tree of empty directories, such as the `.cache/scarab` mount
    point a build container leaves in a worktree, holds none."""
    # `os.path.isdir` answers False where this user may not look; `Path.is_dir` raises there before Python 3.14
    return os.path.isdir(path) and any(not os.path.isdir(p) for p in path.rglob("*"))


def main_checkout(repo, common_dir=None):
    """The main checkout of `repo`, a linked worktree or not: the parent of the repository's common
    directory.

    `common_dir` is the output of the repository query for it (asked of the repository when
    omitted); a checkout without one resolves to itself.
    """
    if common_dir is None:
        done = subprocess.run(["git", "-C", str(repo), "rev-parse", "--git-common-dir"], text=True, capture_output=True)
        common_dir = done.stdout.strip() if done.returncode == 0 else ""
    if not common_dir:
        return repo
    common = (repo / common_dir).resolve()  # an absolute value replaces `repo`
    return common.parent if common.name == ".git" else repo


# the directories of a dependency cache a build writes in: the cache itself, the cache proper with sbt's launcher, boot
# directory, global base, Ivy home and Coursier store (`scripts/sbtw`), and the container's `HOME`
CACHE_WRITTEN = (".", "scarab", "scarab/boot", "scarab/coursier", "scarab/global", "scarab/ivy", "home")
CACHE_FIX = "set SCARAB_CACHE_DIR to a cache this user can write"


class CacheRefused(SystemExit):
    """The dependency cache cannot serve what was asked; the message says why and how to go on."""


@dataclass(frozen=True)
class DependencyCache:
    """The dependency cache a checkout resolves to, usable or not. `given`: named by `SCARAB_CACHE_DIR`; `shared`: the
    main checkout's `.cache` when the checkout is a linked worktree, else None."""
    path: pathlib.Path
    given: bool
    populated: bool
    shared: pathlib.Path | None = None


def dependency_cache(repo=REPO, env=None, common_dir=None):
    """Where the dependency cache of `repo` is, by the choice `cache_dir` describes, for a caller that needs the place
    only: nothing is refused."""
    env = os.environ if env is None else env
    if env.get("SCARAB_CACHE_DIR"):
        given = pathlib.Path(env["SCARAB_CACHE_DIR"]).resolve()
        return DependencyCache(given, True, _populated(given))
    own = repo / ".cache"
    if _populated(own):
        return DependencyCache(own, False, True)
    main = main_checkout(repo, common_dir)
    if main.resolve() == repo.resolve():
        return DependencyCache(own, False, False)
    shared = main / ".cache"
    populated = _populated(shared)
    return DependencyCache(shared if populated else own, False, populated, shared)


def unwritable(cache, access=os.access):
    """The first directory of the cache at `cache` a build writes in that exists and this user cannot write, or None."""
    return next((path for path in (cache / name for name in CACHE_WRITTEN)
                 if os.path.exists(path) and not access(path, os.W_OK | os.X_OK)), None)


def build_refusal(cache, access=os.access):
    """Why a build cannot use `cache`, with the fix, or None. One that `SCARAB_CACHE_DIR` names is taken as given."""
    if cache.given:
        return None
    if not cache.populated and cache.shared is not None:
        return (f"no dependency cache: {cache.path} and the main checkout's {cache.shared} are empty or absent; build "
                f"once in the main checkout, or {CACHE_FIX}")
    blocked = unwritable(cache.path, access)
    return None if blocked is None else (f"the dependency cache {cache.path} cannot be used: this user cannot write "
                                         f"{blocked}; give it back to this user, or {CACHE_FIX}")


def cache_dir(repo=REPO, env=None, common_dir=None, access=os.access,
              notice=lambda text: print(text, file=sys.stderr)):
    """The shared dependency cache the classpath file points into (`/work/.cache/...`), for a build, which writes it.

    `SCARAB_CACHE_DIR` wins, as given; else the checkout's own `.cache` if it holds anything; else, in a
    linked worktree (whose `.cache` is only the empty mount point the build container leaves), the
    `.cache` of the main checkout. Jars are never copied into a worktree. The directory is the
    parent of the cache proper, which is `.cache/scarab` (formerly `.cache/cardano-scala-lab`, kept
    as a symlink to it after `scripts/sbtw` moved it), so both layouts resolve here and the
    classpath files' `/work/.cache/...` paths work with either name.

    A linked worktree with no populated cache, its own or the main checkout's, is refused, and so is a cache this
    user cannot write: either would fail later, inside a container and far from its cause. A main checkout with an
    empty cache is a first build, on a fresh clone or a CI runner, which fills it: its `.cache` is returned, with one
    line on stderr. `runtime_cache` is for a run, which only reads the cache, and `dependency_cache` for its place.
    """
    cache = dependency_cache(repo, env, common_dir)
    refusal = build_refusal(cache, access)
    if refusal is not None:
        raise CacheRefused(refusal)
    if not cache.given and not cache.populated:
        notice(f"the dependency cache {cache.path} is empty or absent: the first build fills it; to use another, "
               f"{CACHE_FIX}")
    return cache.path


def runtime_cache(repo=REPO, env=None, common_dir=None):
    """The dependency cache for running what was built, mounted read-only: chosen as `cache_dir` chooses it and refused
    when it is empty, one that `SCARAB_CACHE_DIR` names too, as the classpath's jars are not there; that this user
    cannot write it does not matter."""
    cache = dependency_cache(repo, env, common_dir)
    if not cache.populated:
        raise CacheRefused(f"no dependency cache to run from: {cache.path} is empty or absent; build first "
                           "(CONTRIBUTING.md), or set SCARAB_CACHE_DIR to a populated one")
    return cache.path


def data_dir(env=None, exists=pathlib.Path.exists, notice=lambda text: print(text, file=sys.stderr)):
    """The directory run data lives in: `SCARAB_DATA_DIR`, else its former name `CSL_DATA_DIR`, else
    `/tmp/scarab`. If neither variable is set, `/tmp/scarab` is absent and `/tmp/cardano-scala-lab`
    exists, the latter is used (one line on stderr), so a run directory made before the rename is
    still found.
    """
    env = os.environ if env is None else env
    chosen = env.get("SCARAB_DATA_DIR") or env.get("CSL_DATA_DIR")
    if chosen:
        return pathlib.Path(chosen)
    if not exists(DATA_DIR) and exists(FORMER_DATA_DIR):
        notice(f"using the former data directory {FORMER_DATA_DIR} ({DATA_DIR} does not exist; move it to rename)")
        return FORMER_DATA_DIR
    return DATA_DIR


def validate_run_name(name):
    """Ensure a devnet run name is a single safe path segment (never empty, `.`, `..`, or containing
    path separators or NUL bytes) so `data_root(name)` stays strictly inside the data directory."""
    if (not isinstance(name, str) or not name or name in (".", "..")
            or "/" in name or "\\" in name or "\x00" in name):
        raise SystemExit(f"invalid devnet run name: {name!r}")
    return name


def data_root(name):
    validate_run_name(name)
    base = data_dir()
    root = base / name
    if root.is_symlink():
        raise SystemExit(f"refusing symlinked devnet run directory: {root}")
    if base.exists() and root.exists():
        resolved_base = base.resolve()
        resolved_root = root.resolve()
        if resolved_root.parent != resolved_base or resolved_root == resolved_base:
            raise SystemExit(f"refusing devnet run directory outside {resolved_base}: {root}")
    return root


GIB = 1 << 30


@dataclass(frozen=True)
class LowDiskSpace:
    """The file system that holds `path` has `free` bytes, fewer than the `required` margin."""
    path: pathlib.Path
    free: int
    required: int

    def message(self):
        return (f"not enough free space for a devnet run: {human_bytes(self.free)} free on the file system of "
                f"{self.path}, the margin is {human_bytes(self.required)} (lower it with --min-free-gib, 0 skips "
                f"the check, or set SCARAB_DATA_DIR to a larger file system)")


def existing_ancestor(path):
    """`path` or its nearest ancestor that exists: a run directory may not have been created yet."""
    return next(p for p in (path, *path.parents) if p.exists())


def free_space_shortfall(path, required, usage=shutil.disk_usage):
    """A `LowDiskSpace` when the file system of `path` has less than `required` bytes free, else None."""
    where = existing_ancestor(path)
    free = usage(where).free
    return LowDiskSpace(where, free, required) if free < required else None


def tree_size(path):
    """Bytes the tree under `path` occupies on disk (as `du`), symbolic links not followed, entries that
    cannot be read skipped; None when `path` does not exist."""
    if not path.exists():
        return None
    total = 0
    stack = [path]
    while stack:
        current = stack.pop()
        with contextlib.suppress(OSError):
            stat = current.lstat()
            total += stat.st_blocks * 512
            if current.is_dir() and not current.is_symlink():
                stack.extend(current.iterdir())
    return total


def human_bytes(count):
    """`count` bytes in the largest binary unit that keeps it at least 1, one decimal."""
    value, unit = float(count), "B"
    for larger in ("KiB", "MiB", "GiB", "TiB"):
        if value < 1024:
            break
        value, unit = value / 1024, larger
    return f"{value:.0f} {unit}" if unit == "B" else f"{value:.1f} {unit}"


def jdk_image(present=None):
    """The JDK image to run the node in: `scarab-jdk:local`, or the former `cardano-scala-jdk:local`
    while only that one exists on this machine (`present` tells whether a tag exists).
    """
    present = present or (lambda tag: subprocess.run(["docker", "image", "inspect", tag], capture_output=True).returncode == 0)
    return FORMER_JDK_IMAGE if not present(JDK_IMAGE) and present(FORMER_JDK_IMAGE) else JDK_IMAGE


def is_docker_absent(stderr, target):
    """True only when Docker explicitly reports that container/object `target` does not exist.

    Transport errors (e.g. `dial unix: no such file or directory`), interrupted calls (empty stderr),
    and unrelated messages return False so ownership records are preserved.
    """
    text = (stderr or "").strip()
    if not text:
        return False
    lowered = text.lower()
    target_low = target.lower()
    return (
        f"no such object: {target_low}" in lowered
        or f"no such container: {target_low}" in lowered
    )


def docker(*args, check=True, capture=True, timeout=None, pass_fds=()):
    kwargs = {"text": True, "capture_output": capture, "timeout": timeout}
    if pass_fds:
        kwargs["pass_fds"] = pass_fds
    result = subprocess.run(["docker", *args], **kwargs)
    if check and result.returncode != 0:
        raise SystemExit(f"docker {' '.join(args[:3])} failed: {result.stderr.strip()}")
    return result


def ref(name):
    return f"{name}-ref"


# the longest script `in_ref` passes as `sh -c`'s argument: Linux caps one argument at 128 KiB
# (MAX_ARG_STRLEN), and `docker exec` fails with `Argument list too long` above it
SCRIPT_ARGUMENT_BYTES = 64 * 1024


def in_ref(name, script, timeout=60, check=True, container=None):
    """Run `script` with `/bin/sh` in the reference container. A script longer than one argument may be
    (`SCRIPT_ARGUMENT_BYTES`), such as the submission of many load transactions, is written to a file of
    the container first, run from it, and removed."""
    target = container or ref(name)
    if len(script.encode()) <= SCRIPT_ARGUMENT_BYTES:
        return docker("exec", target, "/bin/sh", "-c", script, check=check, timeout=timeout)
    path = f"/tmp/in-ref-{os.getpid()}-{time.monotonic_ns()}.sh"
    # the upload as the run: within `timeout`, and its failure the caller's to read when `check` is off
    upload = subprocess.run(["docker", "exec", "-i", target, "/bin/sh", "-c", f"cat > {path}"],
                            input=script, text=True, capture_output=True, timeout=timeout)
    if upload.returncode != 0:
        docker("exec", target, "rm", "-f", path, check=False, timeout=timeout)
        if check:
            raise SystemExit(f"cannot write {path}: {upload.stderr.strip()}")
        return upload
    return docker("exec", target, "/bin/sh", "-c", f"/bin/sh {path}; status=$?; rm -f {path}; exit $status",
                  check=check, timeout=timeout)


def query(name, kind, node=1, container=None):
    out = in_ref(name, f"cardano-cli conway query {kind} --testnet-magic {MAGIC} "
                       f"--socket-path {ENV}/socket/node{node}/sock", container=container).stdout
    return json.loads(out)


TX = "/work/tx"


def put_file(name, path, text, container=None):
    target = container or ref(name)
    r = subprocess.run(["docker", "exec", "-i", target, "/bin/sh", "-c", f"cat > {path}"],
                       input=text, text=True, capture_output=True)
    if r.returncode != 0:
        raise SystemExit(f"cannot write {path}: {r.stderr.strip()}")


def read_json(name, path, container=None):
    return json.loads(in_ref(name, f"cat {path}", container=container).stdout)



def without_resource_statistics(name, config, container=None):
    """The reference node's configuration, unchanged where its kernel has per-task I/O accounting.

    cardano-node starts a linked thread that reads `/proc/self/io` every `TraceOptionResourceFrequency`
    milliseconds (default 1000), and the thread's exception stops the node
    (cardano-node 11.1.3, `Cardano/Node/Tracing/Tracers/Resources.hs:23-36`). A kernel built without
    `CONFIG_TASKSTATS` has no `/proc/<pid>/io`: the WSL 6.18.54.1 kernel of WSL 3.0.3, fixed in 6.18.58.1
    (WSL 3.0.5). There, and only there, the frequency is set to 0, which the node takes as "no resource
    statistics" and starts no thread; nothing else about the node changes. The check runs in the reference
    container, whose kernel is the one that matters (Docker Desktop's is not the WSL distribution's)."""
    if in_ref(name, "test -e /proc/self/io", check=False, container=container).returncode == 0:
        return config
    print(json.dumps({"referenceResourceStatistics": "off",
                      "reason": "the kernel has no /proc/self/io (CONFIG_TASKSTATS is not set)"}), flush=True)
    return dict(config, TraceOptionResourceFrequency=0)


def adapt_reference_config(name, path, container=None):
    """Rewrite the reference configuration at `path` with [[without_resource_statistics]] when the kernel needs it."""
    config = read_json(name, path, container=container)
    adapted = without_resource_statistics(name, config, container=container)
    if adapted is not config:
        put_file(name, path, json.dumps(adapted, indent=2), container=container)


CLI = "cardano-cli conway"
# The variable that names the node a `cardano-cli` command queries when its socket is a proxy's (`cluster.cli_dispatcher`).
QUERIED_SOCKET = "DEVNET_QUERIED_SOCKET"
SOCKET = f"--testnet-magic {MAGIC} --socket-path {ENV}/socket/node1/sock"
LOAD = "/work/load"


# ---------------------------------------------------------------- era fixtures and e2e

ERAS = ["byron", "shelley", "allegra", "mary", "alonzo", "babbage", "conway"]
TAG_ERA = {0: "byron", 1: "byron", 2: "shelley", 3: "allegra", 4: "mary", 5: "alonzo", 6: "babbage", 7: "conway"}


# cats-effect prints this when the host starves the JVM of CPU (e.g. several clusters at once);
# it is a scheduling hint, not a node failure, so scenarios count it instead of failing on it.
STARVATION_MARKERS = ("Your app's responsiveness to a new asynchronous event", "starvation-and-tuning")


def is_starvation_warning(line):
    if line.lstrip().startswith("{"):
        try:
            return json.loads(line).get("event") == "cpuStarvation"
        except json.JSONDecodeError:
            return False
    return line.startswith("cpu starvation: clock drift ") or any(m in line for m in STARVATION_MARKERS)


def starvation_warnings(path):
    """Count structured Node.CpuStarvation events and the older plain-text runtime warnings."""
    if not path.exists():
        return 0
    return sum(1 for line in path.read_text(errors="replace").split("\n") if is_starvation_warning(line))


def scheduling_summary(events, log, args=None):
    """What the node measured about its own scheduling (D8): the epoch lines of the follower log carry
    `scheduling.maxTimerLatenessMs` and `scheduling.longestStepMs`; the cats-effect starvation warnings are counted."""
    windows = [e["scheduling"] for e in events if isinstance(e.get("scheduling"), dict)]
    longest = max(windows, key=lambda w: w.get("longestStepMs", 0), default={})
    return {
        "scalaCpus": getattr(args, "scala_cpus", None),
        "cpuStarvationWarnings": starvation_warnings(log),
        "epochWindows": len(windows),
        "maxTimerLatenessMs": max((w.get("maxTimerLatenessMs", 0) for w in windows), default=None),
        "timersLateOver100Ms": sum(w.get("timersLateOver100Ms", 0) for w in windows),
        "longestStepMs": longest.get("longestStepMs"),
        "longestStep": longest.get("longestStep"),
    }


def event_time(event):
    """The `at` of a Scala node log event, in seconds since 1970."""
    return datetime.datetime.fromisoformat(event["at"].replace("Z", "+00:00")).timestamp()


def spread(values, digits=0):
    """n, median, 95th percentile, maximum and mean of `values`, rounded to `digits` decimals, or None without
    values."""
    values = sorted(values)
    if not values:
        return None

    def rounded(x):
        return round(x, digits) if digits else round(x)
    return {"n": len(values), "median": rounded(values[len(values) // 2]),
            "p95": rounded(values[min(len(values) - 1, int(0.95 * len(values)))]), "max": rounded(values[-1]),
            "mean": rounded(sum(values) / len(values))}


def read_log(path):
    """(events, other lines) of the follower log while the follower runs; CPU-starvation warnings are not counted as
    other, and a last line without its newline is left out, as one still being written (`read_final_log` reads the
    log of a follower that has ended)."""
    events, other = [], []
    if path.exists():
        text = path.read_text(errors="replace")
        lines = text.split("\n")[:-1]  # a last line without newline is still being written
        for line in lines:
            if line.startswith("{"):
                try:
                    events.append(json.loads(line))
                    continue
                except json.JSONDecodeError:
                    pass
            if line.strip() and not line.startswith("SLF4J") and not is_starvation_warning(line):
                other.append(line)
    return events, other


def read_final_log(path):
    """(events, other lines, unterminated) of the log of a follower that has ended, as `read_log`, but its last line
    without a newline is not one being written: it is a cut line, returned as `unterminated` (None when the log
    ends with its newline). A cut line that is still a whole JSON object is among the events too, so what it says is
    judged as well."""
    events, other = read_log(path)
    last = path.read_text(errors="replace").split("\n")[-1] if path.exists() else ""
    if not last:
        return events, other, None
    try:
        event = json.loads(last) if last.startswith("{") else None
    except json.JSONDecodeError:
        event = None
    return (events + [event] if isinstance(event, dict) else events), other, last


def stall_dump_arguments(root, site=SINGLE_FOLLOWER):
    """(node arguments, volume) that turn on the node's stall diagnostics (`--stall-dump`, issue
    371): a stall of the follower writes the runtime's fiber dump into `<run>/stall` (the stall directory of
    `site`), next to its `stallState` event in the follower log."""
    directory = site.directory(root, "stall")
    directory.mkdir(exist_ok=True)
    directory.chmod(0o777)
    return ["--stall-dump", "/stall"], f"{directory}:/stall"


def stall_evidence(root, site=SINGLE_FOLLOWER):
    """What a run keeps of a follower stall: its `stalled`, `stallState` and `stallDump` events and the fiber
    dumps (name and size; the files stay in `<run>/stall`, the stall directory of `site`), or None when the
    follower never stalled."""
    events, _ = read_log(site.log(root))
    kept = [e for e in events if e.get("event") in ("stalled", "stallState", "stallDump")]
    stall = site.directory(root, "stall")
    dumps = sorted(stall.glob("fiber-dump-*.txt")) if stall.is_dir() else []
    if not kept and not dumps:
        return None
    return {"events": kept, "fiberDumps": [{"file": str(d.relative_to(root)), "bytes": d.stat().st_size}
                                           for d in dumps]}
