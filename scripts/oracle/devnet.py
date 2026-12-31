# SPDX-License-Identifier: Apache-2.0
"""The oracle comparison on a devnet cluster: db-analyser inside the reference container against the Scala digests.

Requires a run whose follower wrote state digests (`devnet.py e2e --oracle`, `soak --oracle`, or `follow
--dump-state`) and a reference container that is still up (`--keep`). The ImmutableDB of reference node 1 is
copied inside the container (the node keeps running), db-analyser stores the ledger state at the slot of each
Scala digest, and the projection of each snapshot is compared with the digest. Only digests whose block (header
hash) is on both final chains are compared; the others are excluded with a reason (`finality`, issue 91). The
follower must have been stopped by `stop_follower`, which records its final tip for the check of its log.
"""
import json
import subprocess
import time

from devnet.cluster import NODE_BIN, OWN_NODE, node_images
from devnet.compare import matched_slots
from devnet.epochs import of_run
from devnet.nodebuilds import DEFAULT, REFERENCE_RELEASE, UnknownBuild, image_release, release_of
from devnet.util import ENV, SINGLE_FOLLOWER, docker, is_starvation_warning, put_file, read_log, ref
from . import compare, finality, ledger
from .analyse import GIVEN, IN_IMAGE, Analyser, AnalyserError, NoAnalyser, release_for, require_node

WORK = "/work/oracle"
DB = f"{WORK}/db"
NODE_DB = f"{ENV}/node-data/node1/db"
CONFIG = f"{ENV}/configuration.yaml"
HASHED_CONFIG = f"{ENV}/configuration.oracle.yaml"


def require_analyser(args):
    """Refuse a run no `db-analyser` can judge: an analyser applies the rules of its own release alone, so there has to
    be one for the build the Scala node mirrors (`analyse.ANALYSERS`), and pool 1, whose blocks it reads, has to run a
    node of that build."""
    build = getattr(args, "reference_build", None) or DEFAULT.value
    try:
        release = release_for(build, getattr(args, "analyser", None))
        image = node_images(getattr(args, "node_image", None)).get(1)
        require_node(release, REFERENCE_RELEASE if image is None else image_release(args.name, image))
    except (NoAnalyser, UnknownBuild) as error:
        raise SystemExit(f"--oracle cannot judge a run of --reference-build {build}: {error}") from error


def first_pool_release(name, container=None):
    """The `NodeRelease` of the node pool 1 runs, whose ImmutableDB the analyser reads, as that node reports it."""
    chosen = f"{NODE_BIN}/1/cardano-node"
    return release_of(docker("exec", container or ref(name), "/bin/sh", "-c",
                           f"if test -e {chosen}; then {chosen} --version; else {OWN_NODE} --version; fi").stdout)


def judge_of(name, root, analyser, container=None):
    """(the `NodeRelease` of pool 1, the analyser's `Release` that judges it and the follower), `analyser` as in `run`.
    Raises NoAnalyser or UnknownBuild when none does. The follower's builds are read from its log, which names them at
    each start, so this can be asked while it runs."""
    node = first_pool_release(name, container)
    release = release_for(node.build.value, analyser)
    require_node(release, node)
    builds = mirrored_builds(root)
    if not builds or any(session != {node.build.value} for session in builds):
        named = [", ".join(sorted(map(str, session))) or "no build" for session in builds] or "no session"
        raise NoAnalyser(f"the follower's log names {named} as what each of its starts mirrored, and pool 1 and its "
                         f"db-analyser are of {node.build.value} alone")
    return node, release


def provide_analyser(name, release, file, container=None):
    """Put `file`, the analyser of `release`, into the reference container unless its image has it, and check that what
    the container will run is the pinned one. Returns what the summary records of it."""
    target = container or ref(name)
    if release.program == GIVEN:
        docker("cp", str(file), f"{target}:{GIVEN}")
    path = docker("exec", target, "/bin/sh", "-c", f"command -v {release.program}").stdout.strip()
    found = docker("exec", target, "sha256sum", path).stdout.split()[0]
    if found != release.sha256:
        raise NoAnalyser(f"the container's {path} is not the db-analyser of {release.version}: its SHA-256 is {found}")
    return {"version": release.version, "path": path, "sha256": found, "layout": release.layout.name}


def analyser_config(name, release, container=None):
    """The node configuration the analyser of `release` reads. 11.2.4's refuses one that names a genesis file without
    its hash (`key "ByronGenesisHash" not found`), and cardano-testnet writes none, so it gets a copy of the cluster's
    with the hash of each genesis file filled in; the nodes' own file is left as it is. 12.0.0's takes either and gets
    the same copy."""
    if release.program == IN_IMAGE:
        return CONFIG
    target = container or ref(name)
    settings = json.loads(docker("exec", target, "cat", CONFIG).stdout)
    for era in ("Byron", "Shelley", "Alonzo", "Conway", "Dijkstra"):
        file = settings.get(f"{era}GenesisFile")
        if file is not None and f"{era}GenesisHash" not in settings:
            hashed = (["byron", "genesis", "print-genesis-hash", "--genesis-json"] if era == "Byron"
                      else ["hash", "genesis-file", "--genesis"])
            settings[f"{era}GenesisHash"] = docker("exec", target, "cardano-cli", *hashed,
                                                   f"{ENV}/{file}").stdout.strip()
    put_file(name, HASHED_CONFIG, json.dumps(settings), container=target)
    return HASHED_CONFIG


def mirrored_builds(root, site=SINGLE_FOLLOWER):
    """The builds each start of the follower mirrored, by its own log: one set for each `started` line, of the
    `referenceBuild` lines the same start wrote before it. A start writes `plutusVm`, `referenceBuild` and `started`
    in that order (`Main.scala`), so the lines of a start that got no further than its build are no later one's: they
    are an entry of their own, as such a process may have followed blocks and lost its `started` line.
    The run's flags are not at hand for a cluster that was left up."""
    sessions, builds = [], set()
    for e in read_log(site.log(root))[0]:
        kind = e.get("event")
        if kind == "plutusVm":
            if builds:
                sessions.append(builds)
            builds = set()
        elif kind == "referenceBuild":
            builds.add(e.get("build"))
        elif kind == "started":
            sessions.append(builds)
            builds = set()
    return [*sessions, builds] if builds else sessions


def in_ref(name, script, timeout=300, container=None):
    return docker("exec", container or ref(name), "/bin/sh", "-c", script, timeout=timeout)


def copy_db(name, container=None):
    script = (f"rm -rf {WORK}; mkdir -p {DB}/ledger {DB}/volatile && cp -r {NODE_DB}/immutable {DB}/immutable "
              f"&& cp {NODE_DB}/protocolMagicId {DB}/")
    if container is None:
        in_ref(name, script)
    else:
        in_ref(name, script, container=container)


def immutable_tip_slot(name, container=None, program=IN_IMAGE, config=CONFIG):
    """Slot of the last block in the copied ImmutableDB (db-analyser --show-slot-block-no prints every block)."""
    r = docker("exec", container or ref(name), program, "--db", DB, "--config", config,
               "--in-mem", "--count-blocks", "--threshold", "1", check=False, timeout=300)
    for line in (r.stdout + r.stderr).splitlines():
        if line.startswith("ImmutableDB tip"):
            return int(line.split("SlotNo")[1].split(",")[0].strip().rstrip(")}"))
    return None


def export_snapshot(name, slot, out, container=None):
    out.mkdir(parents=True, exist_ok=True)
    target = container or ref(name)
    for f in ("meta", "state", "tables"):
        data = subprocess.run(["docker", "exec", target, "cat", f"{DB}/ledger/{slot}_db-analyser/{f}"],
                              capture_output=True, check=True).stdout
        (out / f).write_bytes(data)


def reference_blocks(name, container=None, program=IN_IMAGE, config=CONFIG):
    """The blocks of the copied ImmutableDB of reference node 1: the reference's final chain."""
    r = docker("exec", container or ref(name), program, "--db", DB, "--config", config,
               "--in-mem", "--show-slot-block-no", "--threshold", "1", check=False, timeout=300)
    if r.returncode != 0:
        raise AnalyserError(f"db-analyser --show-slot-block-no failed ({r.returncode}): {(r.stdout + r.stderr)[-1500:]}")
    return finality.reference_chain(r.stdout + r.stderr)


def security_param(root):
    """Hard-fork consensus rollback bound `k`: Byron's `protocolConsts.k` and Shelley's
    `securityParam` must agree when both genesis files are present (ouroboros-consensus `82ecba32`,
    `Ouroboros/Consensus/Cardano/Node.hs:847`, `k = assert (kByron == kShelley) kByron`)."""
    byron = root / "genesis" / "byron-genesis.json"
    shelley = root / "genesis" / "shelley-genesis.json"
    byron_k = json.loads(byron.read_text())["protocolConsts"]["k"] if byron.exists() else None
    shelley_k = json.loads(shelley.read_text())["securityParam"] if shelley.exists() else None
    if byron_k is not None and shelley_k is not None:
        if byron_k != shelley_k:
            raise ValueError(
                f"inconsistent genesis security parameter k: byron={byron_k} != shelley={shelley_k}"
            )
        return byron_k
    if byron_k is not None:
        return byron_k
    if shelley_k is not None:
        return shelley_k
    raise FileNotFoundError(f"neither byron-genesis.json nor shelley-genesis.json found under {root / 'genesis'}")


def dumped_epoch(dump):
    """The ledger epoch the digest records (the state after its block), or None when the file has none."""
    try:
        return json.loads(dump.path.read_text()).get("epoch")
    except (OSError, ValueError):
        return None


FINAL_TIP = "follower-tip.json"


def benign(line):
    """Known non-chain output of the follower: the SLF4J banner and the runtime's starvation warnings."""
    return line.startswith("SLF4J") or is_starvation_warning(line)


def byron_epoch_slots(root):
    """Slots of a Byron epoch, ten times the Byron `k`, or None without a Byron genesis."""
    genesis = root / "genesis" / "byron-genesis.json"
    return 10 * json.loads(genesis.read_text())["protocolConsts"]["k"] if genesis.exists() else None


def follower_chain(root, site=SINGLE_FOLLOWER):
    """The follower's final chain, rebuilt from its log (`follower.jsonl`, the log of the follower `site`) and checked
    against its recorded final tip (`FINAL_TIP`, `site.final_tip`)."""
    events = finality.parse_log(site.log(root).read_text(errors="strict"), benign)
    chain = finality.FollowerChain.from_events(events, byron_epoch_slots(root))
    recorded = site.final_tip(root)
    chain.check_final_tip(json.loads(recorded.read_text()) if recorded.exists() else None)
    return chain


def follower_tip(name, site=SINGLE_FOLLOWER, container=None):
    """The follower's tip ({slot, hash}) from its query server's `/tip` (of the follower `site`), or None when it
    does not answer. When `container` (a launch-scoped container ID) is supplied, execs that exact container."""
    url = f"http://127.0.0.1:{site.query_port}/tip"
    script = f"import urllib.request,sys;sys.stdout.write(urllib.request.urlopen('{url}',timeout=10).read().decode())"
    try:
        r = docker("exec", container or site.container(name), "python3", "-c", script, check=False, timeout=30)
    except subprocess.TimeoutExpired:
        return None
    try:
        point = json.loads(r.stdout)["point"] if r.returncode == 0 else None
    except (ValueError, KeyError, TypeError):
        return None
    return {"slot": point["slot"], "hash": point["hash"]} if isinstance(point, dict) and "hash" in point else None


def is_node_run(args, database):
    """Whether `args`, a process's arguments joined by spaces, are a `cardano-node run` on `database` (followed by a
    space). The program is matched by its file name: a cluster's shell starts `cardano-node run`, and
    `cardano-testnet` (the plain `up` cluster) starts `/opt/reference/bin/cardano-node run`. The shell that started
    the node is not matched, although its arguments hold the same command line."""
    argv = args.split()
    return (len(argv) >= 2 and argv[0].rsplit("/", 1)[-1] == "cardano-node" and argv[1] == "run"
            and database in args + " ")


def node_pid(name, node, container=None):
    """The PID, inside the reference container, of reference node `node`'s `cardano-node run` (by its database
    path), or None unless exactly one process matches."""
    script = 'for p in /proc/[0-9]*; do echo "${p#/proc/} $(tr "\\0" " " < $p/cmdline 2>/dev/null)"; done'
    listing = (in_ref(name, script, timeout=30) if container is None
               else in_ref(name, script, timeout=30, container=container))
    database = f"{NODE_DB.replace('node1', f'node{node}')} "
    rows = [line.split(None, 1) for line in listing.stdout.splitlines()]
    found = [int(pid) for pid, args in (row for row in rows if len(row) == 2) if is_node_run(args, database)]
    return found[0] if len(found) == 1 else None


def signal_node(name, pid, sig, container=None):
    """Send `sig` (STOP, CONT) to `pid` in the reference container; True when docker confirms it."""
    try:
        return docker("exec", container or ref(name), "/bin/sh", "-c", f"kill -{sig} {pid}", check=False,
                      timeout=30).returncode == 0
    except subprocess.TimeoutExpired:
        return False


def remove_follower(name, timeout=60, container=None):
    """Remove the follower's container; True only when it is confirmed gone."""
    target = container or f"{name}-scala"
    ps_filter = f"id={container}" if container else f"name=^{target}$"
    try:
        removed = docker("rm", "-f", target, check=False, timeout=timeout)
        left = docker("ps", "-aq", "--filter", ps_filter, check=False, timeout=30)
    except subprocess.TimeoutExpired:
        return False
    return removed.returncode == 0 and left.returncode == 0 and not left.stdout.strip()


def stop_follower(name, root, settle_seconds=2, attempts=15, node=1, remove_timeout=60, resume_attempts=3,
                  container=None, ref_container=None):
    """Stop the follower, recording its final tip in `root/follower-tip.json`.

    The follower's only peer, reference node `node`, is stopped (SIGSTOP, by PID; the other two nodes keep the
    chain growing), so no block or rollback reaches the follower; the tip is final once two readings of its `/tip`
    `settle_seconds` apart agree. The follower is then removed and the node continued, both in cleanup: SIGCONT is
    sent whenever a SIGSTOP may have been delivered, even after an error or a timeout. The tip is recorded only
    with the follower confirmed gone; without it the comparison fails (`Cause.NO_FINAL_TIP`). Raises SystemExit
    when the follower is not confirmed gone or the node not confirmed continued."""
    recorded = root / FINAL_TIP
    recorded.unlink(missing_ok=True)
    pid, tip, removed, resumed = None, None, False, True
    try:
        try:
            pid = (node_pid(name, node) if ref_container is None
                   else node_pid(name, node, container=ref_container))
        except (subprocess.TimeoutExpired, SystemExit):
            pid = None
        if pid is not None:
            resumed = False  # from here a SIGSTOP may have been delivered, whatever docker reports
            stopped = (signal_node(name, pid, "STOP") if ref_container is None
                       else signal_node(name, pid, "STOP", container=ref_container))
            if stopped:
                last = follower_tip(name, container=container)
                for _ in range(attempts):
                    time.sleep(settle_seconds)
                    now = follower_tip(name, container=container)
                    if now is not None and now == last:
                        tip = now
                        break
                    last = now
    finally:
        removed = remove_follower(name, remove_timeout, container=container)
        if pid is not None:
            resumed = any(
                (signal_node(name, pid, "CONT") if ref_container is None
                 else signal_node(name, pid, "CONT", container=ref_container))
                for _ in range(resume_attempts)
            )
    if not removed:
        raise SystemExit(f"the follower container {container or f'{name}-scala'} could not be confirmed removed")
    if not resumed:
        raise SystemExit(f"reference node {node} (pid {pid}) could not be confirmed continued after SIGSTOP")
    if tip is not None:
        recorded.write_text(json.dumps(tip))


NO_DIGESTS = "the follower wrote no state digests (was it started with --dump-state?)"


def require_judgeable(name, root, analyser):
    """NoAnalyser or UnknownBuild unless `run` can compare the follower's digests, as far as can be told while it still
    runs: there are some, an analyser judges both nodes (`judge_of`), and the container runs the pinned one."""
    if not finality.load(root / "dump"):
        raise NoAnalyser(NO_DIGESTS)
    _, release = judge_of(name, root, analyser)
    provide_analyser(name, release, analyser)


def run(name, root, log=print, wait_seconds=240, ref_container=None, analyser=None):
    """Compare every digest in `root/dump` whose block is on both final chains (`finality`); returns (summary
    dict, failures list). The summary counts the compared, matched and excluded digests and names the reason
    for each exclusion; `results` holds one row per digest. `analyser` is the file of the `db-analyser` for a build
    the reference image's own does not judge (`analyse.release_for`)."""
    dumps = finality.load(root / "dump")
    if not dumps:
        return {"digests": 0}, [NO_DIGESTS]
    try:
        follower = follower_chain(root)
    except (finality.ChainRebuildError, OSError, ValueError) as e:
        return {"digests": len(dumps)}, [f"oracle: the follower's final chain cannot be rebuilt from its log: {e}"]
    try:
        _, release = judge_of(name, root, analyser, ref_container)
        used = provide_analyser(name, release, analyser, ref_container)
        config = analyser_config(name, release, ref_container)
    except (NoAnalyser, UnknownBuild) as e:
        return {"digests": len(dumps)}, [f"oracle: {e}"]
    log({"oracle": "analyser", **used})
    k = security_param(root)
    newest = max(d.slot for d in dumps)
    deadline = time.monotonic() + wait_seconds
    while True:
        if ref_container is None:
            copy_db(name)
            tip = immutable_tip_slot(name, program=release.program, config=config)
        else:
            copy_db(name, container=ref_container)
            tip = immutable_tip_slot(name, container=ref_container, program=release.program, config=config)
        if tip is not None and tip >= newest:
            break
        if time.monotonic() > deadline:
            log({"oracle": "immutable tip behind the newest digest", "tip": tip})
            break
        time.sleep(10)
    try:
        chain = reference_blocks(name, container=ref_container, program=release.program, config=config)
    except (AnalyserError, subprocess.SubprocessError) as e:
        return {"digests": len(dumps)}, [f"oracle: the reference's final chain cannot be listed: {e!r}"]
    try:
        finality.check_reference(chain, tip)
    except finality.ChainRebuildError as e:
        return {"digests": len(dumps)}, [f"oracle: the reference's ImmutableDB listing is not one chain: {e}"]
    reference = {b.hash: b for b in chain}
    agree = finality.final_chains_agree(chain, follower, k)
    ref_target = ref_container or ref(name)
    analyser = Analyser(lambda args: ["docker", "exec", ref_target, release.program, *args], DB,
                        config, threshold=1)
    scratch = root / "oracle"
    results = []
    previous = None
    for dump in sorted(dumps):
        verdict = finality.classify(dump, reference, tip, follower, k, agree)
        entry = {"slot": dump.slot, "hash": dump.hash, "epoch": dumped_epoch(dump), "verdict": verdict,
                 "followerDepth": follower.depth(dump.hash),
                 "referenceBlock": finality.first_reference_block(chain, dump.slot)}
        if verdict is finality.Verdict.COMPARE:
            entry.update(compare_one(analyser, name, dump, previous, scratch, ref_container=ref_container,
                                     layout=release.layout))
            previous = entry.get("stored", previous)
        results.append(entry)
        log({"oracle": dump.slot, "hash": dump.hash[:16], "verdict": verdict.value, "epoch": entry.get("epoch"),
             "era": entry.get("era"), "matched": entry.get("matched"), "differences": entry.get("differenceCount"),
             "error": entry.get("error"),
             **({"notProjected": entry["notProjected"]} if "notProjected" in entry else {})})
    summary, failures = finality.summarize(results, len(dumps), k, tip, follower.tip, agree)
    summary["boundaries"], missing = finality.boundary_coverage(results, follower.blocks, of_run(root),
                                                                matched_slots(root / "compare.jsonl"))
    failures += missing
    summary["analyser"] = used
    (root / "oracle-summary.json").write_text(json.dumps(summary, indent=2))
    return summary, failures


def compare_one(analyser, name, dump, previous, scratch, ref_container=None, layout=ledger.Layout.NODE_11_1):
    """Store the reference state after the digest's block, project it and compare; returns the row's fields."""
    entry = {}
    try:
        stored = analyser.store(dump.slot, analyse_from=previous)
        if stored is not None:
            entry["stored"] = stored
        if stored != dump.slot:
            # the block is on the reference's immutable chain, so the first block at or after its slot is that block
            entry["error"] = f"db-analyser stored the state at slot {stored}, the digest is at {dump.slot}"
            return entry
        out = scratch / f"{dump.slot}-{dump.hash}"
        if ref_container is None:
            export_snapshot(name, dump.slot, out)
        else:
            export_snapshot(name, dump.slot, out, container=ref_container)
        reference = ledger.reduced(out, layout=layout)
        if reference["point"]["hash"] != dump.hash:
            entry["error"] = f"the reference state at slot {dump.slot} is after block {reference['point']['hash']}"
        differences = compare.compare_files(reference, dump.path)
        entry["era"] = reference["era"]
        entry["ledgerEpoch"] = reference["epoch"]
        entry["utxoSize"] = reference["utxo"]["count"]
        if "notProjected" in reference:
            entry["notProjected"] = reference["notProjected"]
        entry["matched"] = not differences and "error" not in entry
        entry["differenceCount"] = len(differences)
        entry["differences"] = [{"path": p, "reference": str(a)[:300], "scala": str(b)[:300]}
                                for p, a, b in differences[:25]]
    except (AnalyserError, subprocess.SubprocessError, OSError, ValueError, AssertionError, KeyError, IndexError) as e:
        import traceback
        entry["error"] = repr(e)
        entry["traceback"] = traceback.format_exc()[-1200:]
    return entry
