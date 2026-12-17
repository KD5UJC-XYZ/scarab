# SPDX-License-Identifier: Apache-2.0
"""The `faults` scenario (issue 224): a seeded, randomized network-fault run of the devnet.

The Scala node is pool 1 of a three-pool cluster (as in `pool`) next to two Haskell reference pools. Every
link between two nodes runs through a proxy port of its own (`netfaults.py`), so that Linux `tc netem` can
add latency and loss to one link, or cut it for a partition. A schedule drawn from `--seed` (`faultplan.py`)
also crashes and restarts the Scala node (from its database) and the Haskell pools. The properties are read
from the nodes' own state: tips, the Scala node's event log and the Haskell nodes' logs. A failure prints the
command that repeats the run.
"""
import contextlib
import gzip
import json
import shutil
import subprocess
import sys
import time
import uuid
from .. import faultplan, netfaults
from ..cluster import (claim_run_dir, database_mounts, freeze_classes, freeze_classes_owned, owns_run_dir,
                       prepare_owned_dirs, remove_by_cid_or_launch, safe_rmtree_subdir, scala_container,
                       start_reference, start_scala_container, teardown_lock, write_owned_bytes)
from ..util import ENV, QUERY_PORT, data_root, docker, in_ref, put_file, read_log, ref
from .pool import pool_environment
from .relay import SCALA_PORT, log_counts, tip_at

POOL = 1                 # the number of the pool whose keys the Scala node takes
HASKELL = {"p2": 2, "p3": 3}
# The Haskell pools' diagnostic traces, so that a failed run shows why a pool stopped following a peer: its
# peer-selection decisions, connection and inbound-governor transitions, ChainSync and BlockFetch clients
# (trace-dispatcher namespaces of cardano-node 11.1.3). `maxFrequency` bounds the fetch decisions, which the
# decision loop can emit every 10 ms. A non-empty `TraceOptions` replaces the node's default selection rather
# than adding to it, so the namespaces an empty one logged (forging, the ChainDB, the remote connection and
# inbound-governor transitions, start-up) are listed too.
NATIVE_TRACES = {
    "Forge": {"severity": "Info"},
    "ChainDB": {"severity": "Info"},
    "Net.ConnectionManager.Remote": {"severity": "Info"},
    "Net.InboundGovernor.Remote": {"severity": "Info"},
    "Startup": {"severity": "Info"},
    "Net.PeerSelection": {"severity": "Debug"},
    "Net.ConnectionManager.Local": {"severity": "Info"},
    "Net.InboundGovernor.Local": {"severity": "Info"},
    "ChainSync.Client": {"severity": "Info"},
    "BlockFetch.Client": {"severity": "Info"},
    "BlockFetch.Decision": {"severity": "Debug", "maxFrequency": 2.0},
}
# next to the cluster's configuration, whose genesis file names are relative to it
POOL_CONFIG = f"{ENV}/faults-configuration.yaml"


def pool_configuration(raw):
    """The cluster's configuration (JSON) with `NATIVE_TRACES` added, for the Haskell pools."""
    config = json.loads(raw)
    options = config.setdefault("TraceOptions", {})
    for namespace, option in NATIVE_TRACES.items():
        options.setdefault(namespace, {}).update(option)
    return json.dumps(config, indent=2)
SETTLE_POLL = 2          # seconds between tip readings while settling
SAMPLE_EVERY = 4         # seconds between tip readings during the run


def topology(own_dials):
    """A Haskell pool's topology: its peers are the proxy ports that reach the other two nodes."""
    ports = list(own_dials.values())
    return {"bootstrapPeers": None,
            "localRoots": [{"accessPoints": [{"address": "127.0.0.1", "port": p} for p in ports],
                            "advertise": False, "behindFirewall": False, "trustable": True,
                            "diffusionMode": "InitiatorAndResponder", "hotValency": len(ports), "warmValency": len(ports)}],
            "publicRoots": [{"accessPoints": [], "advertise": False}], "useLedgerAfterSlot": -1}


def node_script(name, n, port, append=False):
    """Start a Haskell pool; the shell records its pid first, so a crash is `kill -9` of that pid and no pattern."""
    pool = f"{ENV}/pools-keys/pool{n}"
    return (f"cd {ENV} && echo $$ > /work/node{n}.pid && exec cardano-node run --config {POOL_CONFIG} "
            f"--topology {ENV}/node-data/node{n}/topology.json --database-path {ENV}/node-data/node{n}/db "
            f"--shelley-kes-key {pool}/kes.skey --shelley-vrf-key {pool}/vrf.skey "
            f"--shelley-operational-certificate {pool}/opcert.cert "
            f"--byron-delegation-certificate {pool}/byron-delegation.cert "
            f"--byron-signing-key {pool}/byron-delegate.key "
            f"--socket-path {ENV}/socket/node{n}/sock --port {port} --host-addr 127.0.0.1 "
            f"{'>>' if append else '>'} /work/node{n}.log 2>&1")


class Run:
    """The running devnet and what the schedule may do to it."""

    def __init__(self, args, root):
        self.args, self.root, self.name = args, root, args.name
        # The control arm runs pool 1 as a reference node with the same keys, port and links as the Scala node,
        # so that a schedule's outcome can be compared with the reference's own under the same faults.
        self.control = getattr(args, "pool1", "scala") == "reference"
        self.ports = {}
        self.scala = None
        self.scala_command = None
        self.scala_attempts = []
        self.current_scala_cid = ""
        self.ref_cid = ""
        self.ref_launch = ""
        self.classes_dir = None
        self.shaper = netfaults.Shaper(args.name, root / "tc")
        self.crashed = set()          # nodes down by the schedule (a node exiting otherwise is a failure)
        self.restarts = []            # the Scala restarts, for the rejoin check
        self.executed = []            # what actually ran, with the time
        self.problems = []            # a schedule action that could not be carried out
        self.aborted = False          # True once a refused/unreaped kill ends the schedule early

    def _ref_target(self):
        return self.ref_cid or ref(self.name)

    # ------------------------------------------------------------ nodes
    def start_haskell(self, node, append=False):
        n = HASKELL[node]
        target = self._ref_target()
        if self.ref_cid:
            docker("exec", target, "/bin/sh", "-c", f"mkdir -p {ENV}/socket/node{n}; rm -f {ENV}/socket/node{n}/sock")
        else:
            in_ref(self.name, f"mkdir -p {ENV}/socket/node{n}; rm -f {ENV}/socket/node{n}/sock")
        docker("exec", "-d", target, "/bin/sh", "-c", node_script(self.name, n, self.ports[n], append))

    def haskell_alive(self, node):
        """Whether the pool's recorded pid is a live process (`kill -0`; a failure answers False, it does not raise)."""
        done = docker("exec", self._ref_target(), "/bin/sh", "-c", f"kill -0 $(cat /work/node{HASKELL[node]}.pid)", check=False)
        return done.returncode == 0

    def start_scala(self):
        if self.ref_launch and not owns_run_dir(self.root, "ref.launch", self.ref_launch):
            raise SystemExit(f"{self.root} is no longer owned by launch {self.ref_launch}")
        log = (self.root / "follower.jsonl").open("a")
        attempt = {"token": uuid.uuid4().hex, "cid": "", "cleaned": False}
        self.scala_attempts.append(attempt)
        self.scala, cid, _ = start_scala_container(
            self.args, self.root, self.scala_command, stdout=log,
            launch_id=attempt["token"], expected_launch=self.ref_launch or None,
        )
        self.current_scala_cid = cid or ""
        if cid:
            attempt["cid"] = cid

    def start_pool1(self, append=False):
        """Pool 1 in the control arm: the reference node on the Scala node's port, dialling its proxy ports."""
        target = self._ref_target()
        if self.ref_cid:
            docker("exec", target, "/bin/sh", "-c", f"mkdir -p {ENV}/socket/node{POOL}; rm -f {ENV}/socket/node{POOL}/sock")
        else:
            in_ref(self.name, f"mkdir -p {ENV}/socket/node{POOL}; rm -f {ENV}/socket/node{POOL}/sock")
        docker("exec", "-d", target, "/bin/sh", "-c", node_script(self.name, POOL, SCALA_PORT, append))

    def pool1_alive(self):
        done = docker("exec", self._ref_target(), "/bin/sh", "-c", f"kill -0 $(cat /work/node{POOL}.pid)", check=False)
        return done.returncode == 0

    # ------------------------------------------------------------ faults
    def apply(self, action, t):
        op = action["op"]
        if op == "shape":
            self.shaper.shape(action["link"], action["delayMs"], action["jitterMs"], action["lossPercent"])
        elif op == "heal":
            self.shaper.heal([action["link"]])
        elif op == "kill" and action["node"] == "scala" and self.control:
            self.crashed.add("scala")
            done = docker("exec", self._ref_target(), "/bin/sh", "-c", f"kill -9 $(cat /work/node{POOL}.pid)", check=False)
            if done.returncode != 0:
                self.problems.append(f"the crash of pool 1 at {round(t, 1)} s found no live process: {done.stderr.strip()[:200]}")
        elif op == "kill" and action["node"] == "scala":
            gone = self.scala.poll()
            if gone is not None:
                self.problems.append(f"the Scala node had exited with {gone} before its scheduled crash at {round(t, 1)} s")
                self.crashed.add("scala")
                with contextlib.suppress(subprocess.TimeoutExpired):
                    self.scala.wait(timeout=5)
            else:
                target = self.current_scala_cid or ("" if self.scala_attempts else f"{self.name}-scala")
                if not target:
                    self.problems.append(f"the crash of the Scala node at {round(t, 1)} s was refused: no recorded CID")
                    self.aborted = True
                else:
                    done = docker("kill", target, check=False)
                    if done.returncode != 0:
                        self.problems.append(f"the crash of the Scala node at {round(t, 1)} s was refused: {done.stderr.strip()[:200]}")
                        self.aborted = True
                    else:
                        self.crashed.add("scala")
                        try:
                            self.scala.wait(timeout=30)
                        except subprocess.TimeoutExpired:
                            self.problems.append(f"the Scala node did not exit within 30 s of kill at {round(t, 1)} s")
                            self.aborted = True
        elif op == "kill":
            self.crashed.add(action["node"])
            done = docker("exec", self._ref_target(), "/bin/sh", "-c", f"kill -9 $(cat /work/node{HASKELL[action['node']]}.pid)", check=False)
            if done.returncode != 0:
                self.problems.append(f"the crash of {action['node']} at {round(t, 1)} s found no live process: {done.stderr.strip()[:200]}")
        elif op == "start" and action["node"] == "scala" and self.control:
            self.restarts.append({"at": round(t, 1)})
            self.start_pool1(append=True)
            self.crashed.discard("scala")
        elif op == "start" and action["node"] == "scala":
            if self.ref_launch and not owns_run_dir(self.root, "ref.launch", self.ref_launch):
                raise SystemExit(f"{self.root} is no longer owned by launch {self.ref_launch}")
            self.restarts.append({"at": round(t, 1), "eventsBefore": len(read_log(self.root / "follower.jsonl")[0])})
            if self.scala_attempts:
                prev = self.scala_attempts[-1]
                ok, _ = remove_by_cid_or_launch(prev["cid"], prev["token"], docker_fn=docker)
                if ok:
                    prev["cleaned"] = True
            else:
                docker("rm", "-f", f"{self.name}-scala", check=False)
            self.start_scala()
            self.crashed.discard("scala")
        elif op == "start":
            self.start_haskell(action["node"], append=True)
            self.crashed.discard(action["node"])
        self.executed.append({"t": round(t, 1), **action})

    def scala_lost(self):
        """The exit status of the Scala node if it ended without the schedule's crash, else None; its log outlives it."""
        if "scala" in self.crashed:
            return None
        if self.control:
            return None if self.pool1_alive() else "a dead process"
        if self.scala is None:
            return None
        return self.scala.poll()

    def tips(self):
        """(block number, hash) of every node's tip, or None for a node that does not answer."""
        if self.control:
            tip = tip_at(self.name, f"{ENV}/socket/node{POOL}/sock") if "scala" not in self.crashed else None
            out = {"scala": (tip["block"], tip["hash"]) if tip else None}
        else:
            events, _ = read_log(self.root / "follower.jsonl")
            out = {"scala": scala_tip(events)}
        for node, n in HASKELL.items():
            tip = tip_at(self.name, f"{ENV}/socket/node{n}/sock") if node not in self.crashed else None
            out[node] = (tip["block"], tip["hash"]) if tip else None
        return out


def scala_tip(events):
    """(block number, hash) of the Scala node's tip, replayed from one log snapshot with its rollbacks (the height
    and the hash of the same block), or None while it has no chain."""
    chain = []
    for e in events:
        if e["event"] == "extended":
            chain.append((e["block"]["blockNo"], e["block"]["hash"]))
        elif e["event"] == "rolledBack":
            to = e["to"].get("hash")
            if to is None:
                chain = []
            else:
                kept = [i for i, (_, h) in enumerate(chain) if h == to]
                # an unknown target leaves the tip unknown until later `extended` events rebuild a chain
                chain = chain[:kept[0] + 1] if kept else []
    return chain[-1] if chain else None


def liveness_failures(run):
    """Failures of the processes that must be running: the Scala node and the Haskell pools the schedule did not crash."""
    failures = []
    lost = run.scala_lost()
    if lost is not None:
        failures.append(f"the Scala node exited with {lost} while the cluster settled or at the end of the run")
    failures += [f"{n} exited without being crashed by the schedule" for n in HASKELL if n not in run.crashed and not run.haskell_alive(n)]
    return failures


def genesis_problems(shelley, seconds):
    """Why a genesis cannot carry a faults run of `seconds`: an epoch no longer than the randomness stabilisation
    window (4k/f slots, which a Conway start uses), or KES keys whose evolutions end before the run does. Both are
    sanity checks of the test genesis: neither node refuses such an epoch (the reference runs no genesis
    validation, and Scarab matches it, #474), but an epoch inside 4k/f never makes a reward update and its candidate
    nonce is frozen from the start, so the run would not exercise what it is meant to."""
    k, f, slot = shelley["securityParam"], shelley["activeSlotsCoeff"], shelley["slotLength"]
    problems = []
    if shelley["epochLength"] <= 4 * k / f:
        problems.append(f"epochLength {shelley['epochLength']} is not longer than 4k/f = {4 * k / f:g} slots")
    lifetime = shelley["maxKESEvolutions"] * shelley["slotsPerKESPeriod"] * slot
    if lifetime <= seconds:
        problems.append(f"the KES keys last {lifetime:g} s, not the {seconds} s of the run")
    return problems


def write_keys(root, name, container=None, expected_launch=None):
    """The Scala pool's keys, from the reference environment (the Haskell node of this pool is never started)."""
    target = container or ref(name)
    if expected_launch is not None:
        prepare_owned_dirs(name, root, expected_launch, [(root / "keys", 0o700)])
    else:
        (root / "keys").mkdir(mode=0o700)
    for key in ("vrf.skey", "kes.skey", "opcert.cert"):
        raw = subprocess.run(["docker", "exec", target, "cat", f"{ENV}/pools-keys/pool{POOL}/{key}"],
                             capture_output=True, check=True).stdout
        mode = 0o600 if key == "kes.skey" else 0o400   # the node writes the evolved KES key back
        if expected_launch is not None:
            write_owned_bytes(name, root, expected_launch, root / "keys" / key, raw, mode=mode)
        else:
            path = root / "keys" / key
            path.write_bytes(raw)
            path.chmod(mode)


def load_plan(args, shelley):
    inputs = (shelley["securityParam"], shelley["activeSlotsCoeff"], shelley["slotLength"])
    if args.schedule:
        plan = json.loads(open(args.schedule).read())
        problem = faultplan.validate(plan)
        if problem:
            raise SystemExit(f"{args.schedule}: {problem}")
        return plan
    return faultplan.generate(args.seed, args.duration, *inputs)


def settle(run, seconds, before):
    """Poll until every node reports the same tip hash and a block newer than its baseline, at most `seconds`;
    returns the last tips and the baselines. `before` holds the tips when the faults were healed; a node that
    had no answer then takes its first answer as the baseline, so it too must advance. The Scala node must stay
    alive: its tip is read from its log, which a dead process leaves behind, so an exit ends the wait (the caller
    reports it)."""
    base = dict(before)
    deadline = time.monotonic() + seconds
    tips = run.tips()
    while True:
        base.update({n: t for n, t in tips.items() if base.get(n) is None and t is not None})
        if (run.scala_lost() is not None
                or not (faultplan.convergence_failures(tips) or faultplan.progress_failures(base, tips))
                or time.monotonic() >= deadline):
            return tips, base
        time.sleep(SETTLE_POLL)
        tips = run.tips()


def start_scala_pool(args, root, run):
    """Pool 1 as the Scala node: the frozen classes in the reference namespace, with pool 1's keys; returns once
    the cluster and the Scala node are running."""
    classes_dir = root / f"classes-{uuid.uuid4().hex}"
    run.classes_dir = classes_dir
    classpath = freeze_classes_owned(
        args.name, root, run.ref_launch, frozen=classes_dir, freeze_fn=freeze_classes
    )
    db = root / "scala-db"
    db_mounts = prepare_owned_dirs(args.name, root, run.ref_launch, [(db, 0o777)], db=db)
    program = ["follow", "--genesis-dir", "/genesis", "--query-port", str(QUERY_PORT),
               "--listen", f"127.0.0.1:{SCALA_PORT}", "--db", "/db",
               "--forge", "--vrf-skey", "/keys/vrf.skey", "--kes-skey", "/keys/kes.skey", "--opcert", "/keys/opcert.cert"]
    for port in netfaults.peer_ports("scala").values():
        program += ["--peer", f"127.0.0.1:{port}"]
    run.scala_command = scala_container(args, root, classpath, "xyz.kd5ujc.scarab.node.Main", program,
                                        mounts=[f"{root / 'genesis'}:/genesis:ro", *db_mounts, f"{root / 'keys'}:/keys"],
                                        name=f"{args.name}-scala", classes=classes_dir, ref_target=run.ref_cid or None)
    run.start_scala()
    log = root / "follower.jsonl"
    deadline = time.monotonic() + 180
    while time.monotonic() < deadline:
        tip = tip_at(args.name, f"{ENV}/socket/node2/sock")
        counts, _, _ = log_counts(log)
        if tip and tip["block"] > 0 and counts.get("forgeStarted") and counts.get("extended"):
            break
        if run.scala.poll() is not None:
            raise SystemExit(f"the Scala node exited with {run.scala.returncode}; see {log}")
        time.sleep(1)
    else:
        raise SystemExit("the cluster or the Scala node did not come up within 180 s")


def faults(args):
    """Fresh 3-pool cluster, the Scala node as pool 1, the schedule of `--seed` over `--duration` seconds, then
    heal and settle; the run fails on a property violation. Exit status 0 only if every property held."""
    root = data_root(args.name)
    if root.exists():
        raise SystemExit(f"{root} exists; run `devnet.py --name {args.name} down` first")
    ref_launch = claim_run_dir(
        args.name, root, exist_message=f"{root} exists; run `devnet.py --name {args.name} down` first",
        subdirs=("genesis", ("proxy", 0o777), "tc"),
    )
    run = Run(args, root)
    run.ref_launch = ref_launch
    failures, summary, plan = [], {}, None
    completed = False    # set only after every check has run; an aborted run never reports `passed`
    started = None
    ref_attempt = {"token": ref_launch, "cid": "", "attempted": False}
    proxy_attempt = {"token": "", "cid": "", "attempted": False, "cleaned": False}
    try:
        ref_attempt["attempted"] = True
        ref_started = start_reference(args.name, launch_id=ref_launch, expect_launch=True)
        stdout = getattr(ref_started, "stdout", None)
        ref_cid = stdout.strip() if isinstance(stdout, str) else ""
        ref_attempt["cid"] = ref_cid
        if ref_cid:
            run.ref_cid = ref_cid
            run.shaper.target = ref_cid
        ref_target = ref_cid or ref(args.name)
        run.ports, shelley = pool_environment(args, container=ref_cid) if ref_cid else pool_environment(args)
        problems = genesis_problems(shelley, args.start_delay + args.duration + args.settle)
        if problems:
            raise SystemExit("; ".join(problems))
        write_owned_bytes(args.name, root, ref_launch, root / "ports.json", json.dumps(run.ports))
        plan = load_plan(args, shelley)
        write_owned_bytes(args.name, root, ref_launch, root / "fault-schedule.json", faultplan.render(plan))
        print(json.dumps({"seed": plan["seed"], "duration": plan["duration"], "episodes": len(plan["episodes"]),
                          "schedule": str(root / "fault-schedule.json"),
                          "replay": faultplan.replay_command(args.name, plan, args.schedule)}), flush=True)
        node_ports = {"p2": run.ports[2], "p3": run.ports[3]}
        for node, n in HASKELL.items():
            if ref_cid:
                put_file(args.name, f"{ENV}/node-data/node{n}/topology.json",
                         json.dumps(topology(netfaults.peer_ports(node)), indent=2), container=ref_cid)
            else:
                put_file(args.name, f"{ENV}/node-data/node{n}/topology.json",
                         json.dumps(topology(netfaults.peer_ports(node)), indent=2))
        for f in ["shelley-genesis.json", "byron-genesis.json", "alonzo-genesis.json", "conway-genesis.json", "configuration.yaml"]:
            raw = subprocess.run(["docker", "exec", ref_target, "cat", f"{ENV}/{f}"], capture_output=True, check=True).stdout
            write_owned_bytes(args.name, root, ref_launch, root / "genesis" / f, raw)
            if f == "configuration.yaml":
                if ref_cid:
                    put_file(args.name, POOL_CONFIG, pool_configuration(raw), container=ref_cid)
                else:
                    put_file(args.name, POOL_CONFIG, pool_configuration(raw))
        write_keys(root, args.name, container=ref_target, expected_launch=ref_launch)
        run.shaper.install()
        proxy_attempt["token"] = uuid.uuid4().hex
        proxy_attempt["attempted"] = True
        proxy_cid = netfaults.start_proxies(
            args.name, root, node_ports, launch_id=proxy_attempt["token"],
            ref_target=run.ref_cid or None, expected_launch=ref_launch,
        ) or ""
        proxy_attempt["cid"] = proxy_cid
        for node in HASKELL:
            run.start_haskell(node)
        if run.control:
            put_file(args.name, f"{ENV}/node-data/node{POOL}/topology.json",
                     json.dumps(topology(netfaults.peer_ports("scala")), indent=2))
            run.start_pool1()
            deadline = time.monotonic() + 180
            while time.monotonic() < deadline:
                tips = [tip_at(args.name, f"{ENV}/socket/node{n}/sock") for n in (POOL, 2)]
                if all(t and t["block"] > 0 for t in tips):
                    break
                if not run.pool1_alive():
                    raise SystemExit("pool 1 (reference) exited during start-up; see its log")
                time.sleep(1)
            else:
                raise SystemExit("the cluster did not come up within 180 s")
        else:
            start_scala_pool(args, root, run)
        print(json.dumps({"up": True, "pool1": "reference" if run.control else "scala", "ports": run.ports}), flush=True)
        # ------------------------------------------------ the schedule
        started = time.monotonic()
        pending = list(plan["actions"])
        samples = []
        next_sample = 0
        while True:
            t = time.monotonic() - started
            while pending and pending[0]["at"] <= t:
                action = pending.pop(0)
                run.apply(action, t)
                print(json.dumps({"t": round(t, 1), "do": action}), flush=True)
                if run.aborted:
                    raise SystemExit(run.problems[-1])
            if t >= next_sample:
                next_sample = t + SAMPLE_EVERY
                tips = run.tips()
                samples.append({"t": round(t, 1), "heights": {n: v and v[0] for n, v in tips.items()}})
                print(json.dumps({"t": round(t, 1), "tips": {n: v and (v[0], v[1][:10]) for n, v in tips.items()}}), flush=True)
            lost = run.scala_lost()
            if lost is not None:
                failures.append(f"pool 1 (reference) exited at {round(t, 1)} s" if run.control
                                else f"the Scala node exited with {lost} at {round(t, 1)} s")
                break
            if t >= plan["duration"] and not pending:
                break
            time.sleep(1)
        run.shaper.heal()
        healed = run.tips()
        final, baseline = settle(run, args.settle, healed)
        pools = {**HASKELL, **({"pool1": POOL} if run.control else {})}
        events, other = ([], []) if run.control else read_log(root / "follower.jsonl")
        text = "" if run.control else (root / "follower.jsonl").read_text(errors="replace")
        logs = {n: in_ref(args.name, f"cat /work/node{pools[n]}.log").stdout for n in pools}
        k = plan["inputs"]["k"]
        failures += run.problems
        failures += faultplan.growth_failures(samples, plan["quiet"])
        failures += faultplan.convergence_failures(final)
        failures += faultplan.progress_failures(baseline, final)
        failures += [f"{n} is still down at the end of the run" for n in sorted(run.crashed)]
        # the Scala node's own event log is read only when it is pool 1; the control arm reports those checks as
        # not applicable rather than passed
        if not run.control:
            failures += faultplan.rollback_failures(events, k)
            failures += faultplan.scala_failures(events, other, text)
            failures += faultplan.rejoin_failures(run.restarts, events)
        failures += faultplan.haskell_failures(logs, [])
        counts = {}
        for e in events:
            counts[e["event"]] = counts.get(e["event"], 0) + 1
        summary = {
            "seed": plan["seed"], "duration": plan["duration"], "inputs": plan["inputs"], "pool1": "reference" if run.control else "scala",
            "notApplicable": ["rollback depth", "Scala node log", "rejoin after restart"] if run.control else [],
            "episodes": [{key: e[key] for key in e if key in ("kind", "start", "end", "links", "node", "groups")}
                         for e in plan["episodes"]],
            "executedActions": len(run.executed),
            "finalTips": {n: v and {"block": v[0], "hash": v[1]} for n, v in final.items()},
            "restarts": run.restarts,
            "deepestRollback": max((e["depth"] for e in events if e["event"] == "rolledBack"), default=0),
            "scalaEvents": {key: counts.get(key, 0) for key in ("extended", "rolledBack", "reconnecting", "stalled", "error",
                                                                "forged", "adopted", "lost")},
            "samples": len(samples),
        }
        # the log collection above took a while: every process must still be running right before the teardown
        failures += [f for f in liveness_failures(run) if f not in failures]
        completed = True
    except SystemExit as e:
        failures.append(str(e))
    except BaseException as e:
        # a timeout, a failed copy or a bug: the receipt records it and the exception still propagates
        failures.append(f"the run aborted before its checks finished: {type(e).__name__}: {e}")
        raise
    finally:
        # Outer guaranteed cleanup ensures lock contention (`SystemExit`) or diagnostic timeouts
        # never skip CID/token removal for any enrolled container attempt.
        wait_timed_out = False
        try:
            if ref_attempt["cid"] and owns_run_dir(root, "ref.launch", ref_launch):
                try:
                    with teardown_lock(args.name, root):
                        if owns_run_dir(root, "ref.launch", ref_launch):
                            run.shaper.remove()
                except (Exception, SystemExit) as e:   # the namespace goes with its container anyway
                    print(f"tc cleanup failed: {e}", file=sys.stderr)
            for attempt in run.scala_attempts:
                if not attempt.get("cleaned"):
                    ok, _ = remove_by_cid_or_launch(attempt["cid"], attempt["token"], docker_fn=docker)
                    if ok:
                        attempt["cleaned"] = True
            if proxy_attempt["attempted"] and not proxy_attempt.get("cleaned"):
                ok, _ = remove_by_cid_or_launch(proxy_attempt["cid"], proxy_attempt["token"], docker_fn=docker)
                if ok:
                    proxy_attempt["cleaned"] = True
            if run.scala is not None:
                try:
                    run.scala.wait(timeout=30)
                except subprocess.TimeoutExpired:
                    run.scala.kill()
                    with contextlib.suppress(subprocess.TimeoutExpired):
                        run.scala.wait(timeout=5)
                    wait_timed_out = True
            ref_target = ref_attempt["cid"]
            if plan is not None and ref_target and docker("inspect", ref_target, check=False).returncode == 0:
                # Setup may fail before a pool creates its log. Diagnostic collection must not hide
                # that failure or prevent the summary and remaining cleanup.
                collected_logs = {}
                for n in [*HASKELL.values(), *([POOL] if run.control else [])]:
                    result = docker("exec", ref_target, "/bin/sh", "-c",
                                    f"tail -c 200000 /work/node{n}.log", check=False, timeout=60)
                    whole_text = None
                    # a failure keeps the whole log: the traces that explain it are seldom in the tail
                    if failures:
                        whole = docker("exec", ref_target, "cat", f"/work/node{n}.log", check=False, timeout=300)
                        whole_text = whole.stdout
                    collected_logs[n] = (result.stdout, whole_text)
                try:
                    if owns_run_dir(root, "ref.launch", ref_launch):
                        with teardown_lock(args.name, root):
                            if owns_run_dir(root, "ref.launch", ref_launch):
                                for n, (tail_text, whole_text) in collected_logs.items():
                                    (root / f"node{n}.log").write_text(tail_text)
                                    if whole_text is not None:
                                        with gzip.open(root / f"node{n}.log.gz", "wt") as out:
                                            out.write(whole_text)
                except (Exception, SystemExit) as e:
                    print(f"diagnostic log write skipped: {e}", file=sys.stderr)
        finally:
            unconfirmed = []
            for attempt in run.scala_attempts:
                if not attempt.get("cleaned"):
                    ok, problem = remove_by_cid_or_launch(attempt["cid"], attempt["token"], docker_fn=docker)
                    if ok:
                        attempt["cleaned"] = True
                    else:
                        unconfirmed.append(f"scala {attempt['cid'] or attempt['token']} ({problem})")
            if proxy_attempt["attempted"] and not proxy_attempt.get("cleaned"):
                ok, problem = remove_by_cid_or_launch(proxy_attempt["cid"], proxy_attempt["token"], docker_fn=docker)
                if ok:
                    proxy_attempt["cleaned"] = True
                else:
                    unconfirmed.append(f"proxy {proxy_attempt['cid'] or proxy_attempt['token']} ({problem})")
            if wait_timed_out:
                unconfirmed.append("scala attach process timed out")
            if not args.keep and ref_attempt["attempted"]:
                ok, problem = remove_by_cid_or_launch(ref_attempt["cid"], ref_attempt["token"], docker_fn=docker)
                if not ok:
                    unconfirmed.append(f"reference {ref_attempt['cid'] or ref_attempt['token']} ({problem})")
            if unconfirmed:
                summary["unresolvedContainers"] = unconfirmed
                for item in unconfirmed:
                    failures.append(f"container cleanup unresolved: {item}")
            summary["failures"] = failures
            summary["completed"] = completed
            summary["passed"] = completed and not failures
            if plan is not None:
                summary["replay"] = faultplan.replay_command(args.name, plan, args.schedule)
            try:
                if owns_run_dir(root, "ref.launch", ref_launch):
                    with teardown_lock(args.name, root):
                        if owns_run_dir(root, "ref.launch", ref_launch):
                            (root / "faults-summary.json").write_text(json.dumps(summary, indent=2))
                            if not args.keep and not unconfirmed and run.classes_dir is not None:
                                for problem in safe_rmtree_subdir(run.classes_dir, docker_fn=docker):
                                    print(f"warning: {problem}", file=sys.stderr)
            except (Exception, SystemExit) as e:
                print(f"summary/cleanup write skipped: {e}", file=sys.stderr)
            print(json.dumps(summary, indent=2))
            if failures and plan is not None:
                print(f"FAILED; repeat with: {faultplan.replay_command(args.name, plan, args.schedule)}", file=sys.stderr)
    sys.exit(0 if summary["passed"] else 1)
