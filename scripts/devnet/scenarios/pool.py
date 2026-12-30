# SPDX-License-Identifier: Apache-2.0
"""The `pool` scenario: the Scala node as a block-producing pool among Haskell pools."""
import calendar
import contextlib
import datetime
import json
import os
import shutil
import subprocess
import sys
import threading
import time
import uuid
from cleanup import LABEL, container_labels
from .. import metrics as node_metrics
from .. import eratx, nodebuilds, ntcquery, observability, reference_tracing
from . import dynamic_forging, kes_rotate, pool_plutus
from ..cluster import (claim_run_dir, create_scala_container, database_mounts, for_node_images, freeze_classes,
                       freeze_classes_owned, install_node_images, node_images, node_path, open_owned_file, owns_run_dir,
                       prepare_owned_dirs, remove_by_cid_or_launch, safe_rmtree_subdir, scala_container,
                       start_nodes, start_reference, teardown_lock, wait_listening, write_owned_bytes)
from ..compare import Comparisons, compare_or_error, whole_failures, whole_state
from ..scenarios.relay import SCALA_PORT, log_counts, tip_at
from .. import util
from ..util import CLI, ENTRY, ENV, MAGIC, QUERY_PORT, REFERENCE_IMAGE, SINGLE_FOLLOWER, adapt_reference_config, data_root, docker, event_time, in_ref, put_file, read_json, read_log, ref, scheduling_summary, spread


# ---------------------------------------------------------------- the Scala node as a block producer

POOL_KES_SLOTS = 250   # slotsPerKESPeriod of the pool scenario (the sandbox default, 129600, never changes period)

# A scheduled slot the forger never handled: it was still on an earlier slot, and the reference's
# `knownSlotWatcher` passes over such a slot without a trace, as the Scala node does.
NOT_STARTED = "not started: the forger was still on an earlier slot"

# The forger's traces that end a slot without a block, as the reference names them; `blockFromFuture` names its
# slot `current slot`. A slot the pool does not lead logs `startLeadershipCheck` and one of these (`nodeNotLeader`,
# or the line of a check before the leader check), with `stateInfo` between them where its checks reached the KES
# key (#1742), and a led
# slot its whole sequence from `startLeadershipCheck`.
ENDING_EVENTS = ("slotIsImmutable", "blockFromFuture", "noLedgerView", "forgeStateUpdateError", "nodeCannotForge",
                 "nodeNotLeader", "forgedInvalidBlock", "didntAdoptBlock")


def handled_slots(events):
    """The slots the forger handled: each has a line of its own, `startLeadershipCheck` (every slot's), one of the
    ending traces, `adoptedBlock`, or Scarab's `forgeFailed` or `forgeDefect`. A slot passed over has none."""
    return {e["current slot"] if e["event"] == "blockFromFuture" else e["slot"] for e in events
            if e["event"] in ("startLeadershipCheck", "adoptedBlock", "forgeFailed", "forgeDefect") + ENDING_EVENTS}

# Traces that a healthy pool never logs: the run fails on any of them.
FORGE_PROBLEMS = ("forgeFailed", "forgeStateUpdateError", "nodeCannotForge", "forgedInvalidBlock")


def pool_metrics_failures(name, before, fetch):
    """The forger's Prometheus series (the Haskell node's names) against its own `/forging` counters, read before
    and after the scrape: a counter lies between the two readings."""
    got = node_metrics.scrape(name, QUERY_PORT)
    if got is None:
        return ["GET /metrics gave no answer"]
    try:
        samples = node_metrics.parse(got[1])
    except ValueError as e:
        return [f"GET /metrics is not well formed: {e}"]
    after = json.loads(docker("exec", f"{name}-scala", "python3", "-c", fetch, check=False, timeout=60).stdout)["total"]
    failures = []
    def skips(reason):
        return lambda total: total["skippedByReason"].get(reason, 0)
    for metric, of in (("cardano_node_metrics_Forge_about_to_lead_counter", lambda t: t["slotsChecked"]),
                       ("cardano_node_metrics_Forge_node_is_leader_counter", lambda t: t["leaderSlots"]),
                       ("cardano_node_metrics_Forge_node_not_leader_counter", lambda t: t["notLeader"]),
                       ("cardano_node_metrics_Forge_forged_counter", lambda t: t["forged"]),
                       ("cardano_node_metrics_Forge_adopted_counter", lambda t: t["adopted"]),
                       ("cardano_node_metrics_Forge_didnt_adopt_counter", lambda t: t["lostSlotBattles"]),
                       ("cardano_node_metrics_Forge_slot_is_immutable_counter", skips("slotIsImmutable")),
                       ("cardano_node_metrics_Forge_block_from_future_counter", skips("blockFromFuture"))):
        v = node_metrics.value(samples, metric)
        if v is None or not of(before) <= v <= of(after):
            failures.append(f"{metric} is {v}, /forging gave {of(before)} before and {of(after)} after")
    for metric in ("cardano_node_metrics_forging_enabled_int", "cardano_node_metrics_currentKESPeriod_int",
                   "cardano_node_metrics_remainingKESPeriods_int",
                   "cardano_node_metrics_operationalCertificateStartKESPeriod_int",
                   "cardano_node_metrics_operationalCertificateExpiryKESPeriod_int",
                   "cardano_node_metrics_forgedSlotLast_int"):
        if node_metrics.value(samples, metric) is None:
            failures.append(f"missing series {metric}")
    return failures


# The bytes kept of each Haskell pool's log when a run fails: the end of the run, where a failure shows.
REFERENCE_LOG_BYTES = 40_000_000


def keep_reference_logs(name, root, nodes):
    """Copy the end of each Haskell pool's log (`/work/node<n>.log` in the reference container) into the run
    directory as `reference-node<n>.log`, which the E2E workflow collects. The container, and the logs with it,
    is removed at the end of the run, so a failure that needs the pools' view (#609) is kept for diagnosis."""
    for n in nodes:
        with (root / f"reference-node{n}.log").open("w") as out:
            subprocess.run(["docker", "exec", ref(name), "tail", "-c", str(REFERENCE_LOG_BYTES), f"/work/node{n}.log"],
                           stdout=out, stderr=subprocess.DEVNULL, text=True, timeout=120, check=False)


def pool_topology(name, others, ports, container=None):
    """Each remaining Haskell pool peers with the other remaining pools and with the Scala node."""
    for n in others:
        peers = [p for m, p in ports.items() if m != n]
        groups = [{"accessPoints": [{"address": "127.0.0.1", "port": p} for p in peers],
                   "advertise": False, "behindFirewall": False, "trustable": True,
                   "diffusionMode": "InitiatorAndResponder", "hotValency": len(peers), "warmValency": len(peers)},
                  {"accessPoints": [{"address": "127.0.0.1", "port": SCALA_PORT}],
                   "advertise": False, "behindFirewall": False, "trustable": True,
                   "diffusionMode": "InitiatorAndResponder", "hotValency": 1, "warmValency": 1}]
        topology = {"bootstrapPeers": None, "localRoots": groups,
                    "publicRoots": [{"accessPoints": [], "advertise": False}], "useLedgerAfterSlot": -1}
        put_file(name, f"{ENV}/node-data/node{n}/topology.json", json.dumps(topology, indent=2), container=container)


def pool_environment(args, container=None):
    """create-env, a short KES period and a system start a few seconds ahead; returns the node ports and the genesis as the network's clock sees it."""
    in_ref(args.name, f"cardano-testnet create-env --num-pool-nodes 3 --testnet-magic {MAGIC} "
                      f"--epoch-length {args.epoch_length} --output {ENV} > /work/create-env.log 2>&1",
           container=container)
    adapt_reference_config(args.name, f"{ENV}/configuration.yaml", container=container)
    start = int(time.time()) + args.start_delay
    shelley = read_json(args.name, f"{ENV}/shelley-genesis.json", container=container)
    shelley["systemStart"] = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(start))
    shelley["slotsPerKESPeriod"] = getattr(args, "kes_slots", POOL_KES_SLOTS)
    if getattr(args, "rotate", False):
        shelley["maxKESEvolutions"] = args.max_kes_evolutions  # a small window: the rotation is what keeps the pool forging
    # The reference nodes start their clock at the Byron genesis' startTime, not at the Shelley systemStart
    # (create-env writes the Byron one a moment before this function writes the Shelley one: they used to
    # differ by whole seconds, which is the slot-clock offset of roadmap H6). Both are written here;
    # `--byron-start-offset` skews the Byron one on purpose to check that the Scala node follows the Byron one.
    byron = read_json(args.name, f"{ENV}/byron-genesis.json", container=container)
    byron["startTime"] = start + args.byron_start_offset
    k = getattr(args, "security_param", None)
    if k is not None:  # both eras' k, as cardano-testnet writes them (`Testnet/Components/Configuration.hs`)
        shelley["securityParam"] = k
        byron["protocolConsts"]["k"] = k
    put_file(args.name, f"{ENV}/byron-genesis.json", json.dumps(byron, indent=2), container=container)
    put_file(args.name, f"{ENV}/shelley-genesis.json", json.dumps(shelley, indent=2), container=container)
    # what the rest of the scenario measures slots against: the network's clock
    shelley = dict(shelley, systemStart=time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(byron["startTime"])))
    for n in (1, 2, 3):  # the load generator's wallets: the genesis keys' enterprise addresses
        in_ref(args.name, f"{CLI} address build --payment-verification-key-file {ENV}/utxo-keys/utxo{n}/utxo.vkey "
                          f"--testnet-magic {MAGIC} > {ENV}/utxo-keys/utxo{n}/utxo.addr", container=container)
    return {n: int(in_ref(args.name, f"cat {ENV}/node-data/node{n}/port", container=container).stdout) for n in (1, 2, 3)}, shelley


def pool_chain(events):
    """The Scala node's final chain (block hashes in order), replayed from `extended` and `rolledBack`."""
    chain = []
    for e in events:
        if e["event"] == "extended":
            chain.append(e["block"]["hash"])
        elif e["event"] == "rolledBack":
            to = e["to"].get("hash")
            if to is None:
                chain = []
            elif to in chain:
                chain = chain[:chain.index(to) + 1]
    return chain


def pool_blocks_made(comparisons, pool_id):
    """Blocks of `pool_id` on the reference chain, per epoch: the final count of a finished epoch is the
    `blocksBefore` of the next one; the last epoch's is the largest `blocksCurrent` seen."""
    final, partial = {}, {}
    for c in comparisons:
        epoch = c["tip"]["epoch"]
        partial[epoch] = max(partial.get(epoch, 0), c["blocksCurrent"].get(pool_id, 0))
        if epoch > 0:
            final[epoch - 1] = c["blocksBefore"].get(pool_id, 0)
    per_epoch = {e: final.get(e, partial.get(e, 0)) for e in sorted(set(partial) | set(final))}
    return per_epoch


def final_comparisons(compare, attempts=3):
    """The records of the last comparison at the settled tip: up to `attempts` tries, stopping at the first that
    took a comparison or found the Scala node never reaching the reference (`unreached`), which a new try would only
    find again after the same retries. Every failed try stays in the list, so a later success does not erase an
    incomplete one."""
    records = []
    for _ in range(attempts):
        records.append(compare())
        if "error" not in records[-1] or unreached(records[-1], "the final comparison"):
            break
    return records


def unreached(comparison, label):
    """The failure of a comparison in which the Scala node never answered for the reference's block, or None. The
    comparison has already waited out its retries (`compare.compare_followers_detailed`); a node that has left the
    pools' chain or stopped would make every comparison after it wait them out again (#1742), so the run takes no
    more and fails here."""
    if comparison.get("reached") is not False:
        return None
    tip = comparison.get("tip") or {}
    return (f"{label}: the Scala node's /state never answered for the reference's block {tip.get('block')} "
            f"(slot {tip.get('slot')}) within the comparison's retries (a node off the pools' chain or stopped, or "
            f"one whose query failed); the run takes no more comparisons")


def leadership_schedule(name, socket, pool_number):
    """The slots the pool leads in the epoch of `socket`'s node, from the reference node's own
    `query leadership-schedule --current` (the oracle for the Scala forger), or None when it cannot answer."""
    keys = f"{ENV}/pools-keys/pool{pool_number}"
    r = docker("exec", ref(name), "/bin/sh", "-c",
               f"cardano-cli conway query leadership-schedule --testnet-magic {MAGIC} --socket-path {socket} "
               f"--genesis {ENV}/shelley-genesis.json --stake-pool-verification-key-file {keys}/cold.vkey "
               f"--vrf-signing-key-file {keys}/vrf.skey --current --output-json", check=False, timeout=60)
    try:
        return [int(e["slotNumber"]) for e in json.loads(r.stdout)]
    except (json.JSONDecodeError, KeyError, TypeError):
        return None


def slot_at(shelley, stamp):
    """The slot of an ISO timestamp of the log (the pool scenario's genesis has one slot length throughout)."""
    system_start = calendar.timegm(time.strptime(shelley["systemStart"], "%Y-%m-%dT%H:%M:%SZ"))
    at = datetime.datetime.fromisoformat(stamp.replace("Z", "+00:00")).timestamp()
    return int((at - system_start) / shelley["slotLength"])


def slot_clock(events, shelley):
    """How the Scala node's slot clock stands against the reference nodes', in milliseconds after the slot's start
    by the genesis: when the Scala node adopted a block it forged (`forgeLatencyMs`, the `adopted` line: the block is
    forged ahead of its slot, but in a KES period's first slot at its onset, and handed over at the slot's onset, so
    normally a few ms, #1101) and when it received a
    block another pool forged (`arrivalMs`, normally a few ms). A forge latency of a second or more either way with
    normal arrivals means the Scala node believes it is another slot than the network does, so its leader slots
    find the tip already past them and are silently skipped."""
    system_start = calendar.timegm(time.strptime(shelley["systemStart"], "%Y-%m-%dT%H:%M:%SZ"))
    length = shelley["slotLength"]

    def late(e, slot):
        at = datetime.datetime.fromisoformat(e["at"].replace("Z", "+00:00")).timestamp()
        return (at - system_start - slot * length) * 1000

    def median(values):
        values = sorted(values)
        return round(values[len(values) // 2]) if values else None

    mine = {e["hash"] for e in events if e["event"] == "forged"}
    return {"forgeLatencyMs": median([late(e, e["block"]["slot"]) for e in events if e["event"] == "adopted"]),
            "arrivalMs": median([late(e, e["block"]["slot"]) for e in events
                                 if e["event"] == "extended" and e["block"]["hash"] not in mine])}


COLD_FIRST_BLOCK_MS = 5000  # the first block's own bound: a JVM that has not forged yet took 1.5 to 1.6 s (#1471)


def adoption_latency(events):
    """The slot-start-to-adoption latency of the blocks the node forged and adopted (`adopted`'s `latencyMs`), in
    slot order, split where the JVM stops being cold: `first`, the first such block of the run, whose adoption
    is by code that has not run before (#1471; a block forged before it and lost at the handover does not
    count), and `later`, every one after it. `first` is None when the node adopted no block of its own."""
    ordered = [e["latencyMs"] for e in sorted((e for e in events if e["event"] == "adopted"),
                                              key=lambda e: e["block"]["slot"])]
    return {"first": ordered[0] if ordered else None, "later": ordered[1:]}


def adoption_failures(latency, budget, counted=None):
    """What `adoption_latency` holds over its bounds: a later block over `budget` ms, or the first one over
    `COLD_FIRST_BLOCK_MS`; and `counted`, the forger's own maximum, when it is over `budget` and above every
    latency of the log: a block whose `adopted` line the log does not hold (the counter is written first)."""
    first, slowest = latency["first"], max(latency["later"], default=None)
    logged = max([v for v in (first, slowest) if v is not None], default=0)
    return ([f"the node's first adopted block took {first} ms from its slot's start to adoption (bound "
             f"{COLD_FIRST_BLOCK_MS} ms for the first block it adopts)"]
            if first is not None and first > COLD_FIRST_BLOCK_MS else []) + (
        [f"a block took {slowest} ms from its slot's start to adoption (budget {budget:.0f} ms)"]
        if slowest is not None and slowest > budget else []) + (
        [f"the forger counted a block of {counted} ms from its slot's start to adoption that the log does not "
         f"hold (budget {budget:.0f} ms)"]
        if counted is not None and counted > budget and counted > logged + 1 else [])


FORGE_PHASES = ("toForged", "checkToForgedBlock", "leaderToForgedBlock", "forgedToAdopted", "adoptedLatency")


def forge_timing(events, shelley, kinds=None):
    """What the forger took in the slots it forged in, in milliseconds, per block: when the block was built,
    relative to its slot's onset by the genesis (`toForged`, the time of `forged`, which keeps the time it was made:
    negative for a block built ahead of its slot, #1101); from `startLeadershipCheck` to `forgedBlock` of the same
    slot, which does not depend on the slot clock (`checkToForgedBlock`); from `nodeIsLeader` to `forgedBlock`: the
    tick, the mempool's revalidation and selection, the body and the signature (`leaderToForgedBlock`); from
    `forged` to `adoptedBlock`: for a block built ahead of its slot the wait for the onset, then the node's own rules
    on the block and its commit (`forgedToAdopted`); and `adopted`'s own `latencyMs`, the slot's onset to the
    adoption, which is how late the block was handed over and adopted (`adoptedLatency`; the handover itself has no
    line). Each as `spread`, over every forged block and, given
    `kinds` ({hash: kind}, `pool_plutus.block_kinds`), over the blocks of each kind (`withPlutus`, `withoutPlutus`,
    `unknown`; a block `kinds` does not name is unknown)."""
    system_start = calendar.timegm(time.strptime(shelley["systemStart"], "%Y-%m-%dT%H:%M:%SZ"))
    first = {}
    for e in events:
        if e["event"] in ("startLeadershipCheck", "nodeIsLeader", "forgedBlock", "adoptedBlock"):
            first.setdefault((e["event"], e["slot"]), event_time(e))
    latency = {e["block"]["hash"]: e["latencyMs"] for e in events if e["event"] == "adopted"}

    def gap(start, end):
        return None if start is None or end is None else (end - start) * 1000
    blocks = []
    for e in events:
        if e["event"] != "forged":
            continue
        slot, at = e["slot"], event_time(e)
        blocks.append((e["hash"], {
            "toForged": (at - system_start - slot * shelley["slotLength"]) * 1000,
            "checkToForgedBlock": gap(first.get(("startLeadershipCheck", slot)), first.get(("forgedBlock", slot))),
            "leaderToForgedBlock": gap(first.get(("nodeIsLeader", slot)), first.get(("forgedBlock", slot))),
            "forgedToAdopted": gap(at, first.get(("adoptedBlock", slot))),
            "adoptedLatency": latency.get(e["hash"])}))

    def phases(subset):
        return {k: spread([b[k] for _, b in subset if b[k] is not None]) for k in FORGE_PHASES}
    timing = {"all": phases(blocks)}
    if kinds is not None:
        for kind in (pool_plutus.WITH_PLUTUS, pool_plutus.WITHOUT_PLUTUS, pool_plutus.UNKNOWN):
            timing[kind] = phases([b for b in blocks if kinds.get(b[0], pool_plutus.UNKNOWN) == kind])
    return timing


def rules_timing(name):
    """From one scrape of the Scala node's `/metrics`, the mean time of its own block rules over every block it
    applied, received or forged (`scarab_block_apply_seconds`), and of slot start to adoption of the blocks it
    forged (`scarab_forge_adoption_seconds`), in ms with their counts; None when the scrape fails."""
    got = node_metrics.scrape(name, QUERY_PORT)
    if got is None:
        return None
    try:
        samples = node_metrics.parse(got[1])
    except ValueError:
        return None

    def mean(metric):
        total, count = node_metrics.value(samples, f"{metric}_sum"), node_metrics.value(samples, f"{metric}_count")
        return {"count": int(count), "meanMs": round(total / count * 1000, 1)} if count and total is not None else None
    return {"blockApply": mean("scarab_block_apply_seconds"), "forgeAdoption": mean("scarab_forge_adoption_seconds")}


def pool_trace_options(name, options=None, container=None):
    """Give the Haskell pools, before they start, `options`, or else `reference_tracing.POOL_TRACE_OPTIONS`: the
    defaults of cardano-node 11.1.3 and `InvalidBlock`. A reference of another version is refused, as its defaults
    may differ, and so is a configuration that already sets trace options."""
    version = (in_ref(name, "cardano-node --version", container=container)
               if container is not None else in_ref(name, "cardano-node --version")).stdout
    if not version.startswith(f"cardano-node {reference_tracing.REFERENCE_VERSION} "):
        raise SystemExit(f"the pool scenarios' trace options are the defaults of cardano-node "
                         f"{reference_tracing.REFERENCE_VERSION}; the reference is {version.strip()[:80]!r}")
    path = f"{ENV}/configuration.yaml"
    try:
        raw_cfg = read_json(name, path, container=container) if container is not None else read_json(name, path)
        config = reference_tracing.pool_configuration(raw_cfg, options)
    except ValueError as e:
        raise SystemExit(str(e)) from e
    if container is not None:
        put_file(name, path, json.dumps(config, indent=2), container=container)
    else:
        put_file(name, path, json.dumps(config, indent=2))


def read_reference_log(name, n):
    """The lines of Haskell pool `n`'s log, or None when it cannot be read. The reference image has no grep; the log
    is read through `cat`."""
    with subprocess.Popen(["docker", "exec", ref(name), "cat", f"/work/node{n}.log"], stdout=subprocess.PIPE,
                          stderr=subprocess.DEVNULL, text=True, errors="replace") as read:
        lines = list(read.stdout)
    return lines if read.returncode == 0 else None


# Seconds the final read of the Haskell pools' logs may wait for its barrier (`drain_reference_logs`).
DRAIN_TIMEOUT = 240
REJECTED_TX = "Mempool.RejectedTx"


def observability_report(root, name, others, shelley, tier):
    """The Scala node's log in the reference's format (`observability/scala.jsonl`) against the performance
    observability specification up to `tier` and against the Haskell pools' logs, which are kept beside it. Both run
    with the workbench's trace options. The report is `observability.json`."""
    directory = root / "observability"
    start = calendar.timegm(time.strptime(shelley["systemStart"], "%Y-%m-%dT%H:%M:%SZ"))
    references = {f"pool{n}": read_reference_log(name, n) for n in others}
    for node, lines in references.items():
        (directory / f"{node}.jsonl").write_text("".join(lines or []))
    ours = (directory / "scala.jsonl").read_text().splitlines()
    report = observability.judge(ours, references, lambda slot: start + slot * shelley["slotLength"],
                                 tiers=range(1, tier + 1), whole=True)
    (root / "observability.json").write_text(json.dumps(report, indent=2))
    return report


def marker_transaction():
    """A transaction every pool refuses, as it spends an output that does not exist, and that no other run makes:
    (its bytes, the first eight hex digits of its id, which a pool's `Mempool.RejectedTx` trace shows as `tx.txid`)."""
    key = eratx.Key(json.dumps({"cborHex": "5820" + os.urandom(32).hex()}))
    tx, txid = eratx.build_tx("conway", [(os.urandom(32).hex(), 0)],
                              [eratx.tx_out("conway", eratx.enterprise_address(key.hash), 2_000_000)], 200_000, [key])
    return tx, txid[:8]


def marker_seen(lines, marker):
    """Whether the lines of a pool's log hold its `Mempool.RejectedTx` trace of the transaction `marker` names."""
    for line in lines:
        if marker not in line or REJECTED_TX not in line:
            continue
        try:
            entry = json.loads(line)
        except ValueError:
            continue
        tx = entry.get("data", {}).get("tx") if isinstance(entry, dict) and isinstance(entry.get("data"), dict) else None
        if entry.get("ns") == REJECTED_TX and isinstance(tx, dict) and tx.get("txid") == marker:
            return True
    return False


def drain_reference_logs(nodes, height, tip_of, submit, read, haskell_ports, cutoff, timeout=DRAIN_TIMEOUT,
                         pause=1.0):
    """({pool: `reference_tracing.log_view`}, None) of the Haskell pools' logs once they hold every trace a pool made
    of what the Scala node sent, or (None, why). The Scala node has stopped at `cutoff` (the forging cutoff), so
    `height`, the highest block number it forged, is final.
      1. Each pool's tip (`tip_of`) is past it: chain selection validates none of its blocks again, as none can be a
         better candidate than the pool's chain (and a block queued earlier was selected on before the tip moved).
      2. Each pool's log (`read`, None when unreadable) shows every connection with the Scala node ended by the
         connection handler's error (`reference_tracing.scala_sessions`): its ChainSync client, which validates the
         Scala node's headers whatever the pool's tip, has then ended.
      3. Each pool refuses a transaction made for the purpose (`submit`, which returns its marker), and its log is read
         until that refusal's `Mempool.RejectedTx` is in it: a pool writes its traces in the order it made them,
         through one queue and one writer (trace-dispatcher 2.13 `Tracer/Standard.hs`), so every earlier trace is in
         the log too."""
    deadline = time.monotonic() + timeout
    for n in nodes:
        while not ((tip := tip_of(n)) and tip["block"] > height):
            if time.monotonic() > deadline:
                return None, f"pool{n} did not pass block {height}, the Scala node's last, within {timeout} s"
            time.sleep(pause)
    sessions = {}
    for n in nodes:
        while True:
            lines = read(n)
            if lines is None:
                return None, f"the log of pool{n} could not be read"
            still, sessions[n] = reference_tracing.scala_sessions(lines, haskell_ports, cutoff)
            if not still:
                break
            if time.monotonic() > deadline:
                return None, f"pool{n} still shows connections with the Scala node open after {timeout} s: {still}"
            time.sleep(pause)
    views = {}
    for n in nodes:
        marker = submit(n)
        while True:
            lines = read(n)
            if lines is None:
                return None, f"the log of pool{n} could not be read"
            if marker_seen(lines, marker):
                views[f"pool{n}"] = {**reference_tracing.log_view(lines), "scalaConnectionsEnded": sessions[n]}
                break
            if time.monotonic() > deadline:
                return None, f"the log of pool{n} did not show the refusal of the marker {marker} within {timeout} s"
            time.sleep(pause)
    return views, None


def submit_marker(name, n):
    """Submit a `marker_transaction` to Haskell pool `n` over LocalTxSubmission; its marker."""
    tx, marker = marker_transaction()
    try:
        with ntcquery.LocalStateQuery(ref(name), f"{ENV}/socket/node{n}/sock", MAGIC, deadline=60) as session:
            session.submit(tx)
    except (RuntimeError, EOFError, OSError) as e:  # the drain then waits for a trace that does not come, and says so
        print(json.dumps({"markerNotSubmitted": n, "error": repr(e)[:200]}), flush=True)
    return marker


def reference_invalid_blocks(views):
    """{pool: the lines of its log that refuse something the Scala node sent, or a block} of the pools with any."""
    return {pool: v["invalid"] for pool, v in views.items() if v["invalid"]}


class ScheduleCollector:
    """Takes the leadership schedule of every epoch from the cluster's start to the forging cutoff, in a thread of its
    own: every `every` seconds it gives the observer's tip (`read_tip`) to `take`, which asks for the schedule of an
    epoch it has none of. The reference answers `--current` only, and the scenario's own flow blocks for minutes at a
    time (the start, the join gate, the Plutus load's last round, the settling, the comparisons) while the Scala node
    forges. A reading that fails is the next one's to make; an epoch it never reaches is reported as absent."""

    def __init__(self, read_tip, take, every=2.0):
        self.read_tip, self.take, self.every = read_tip, take, every
        self.errors = []
        self.stopping = threading.Event()
        self.thread = threading.Thread(target=self.run, daemon=True)

    def start(self):
        self.thread.start()
        return self

    def run(self):
        while not self.stopping.is_set():
            try:
                self.take(self.read_tip())
            except (Exception, SystemExit) as e:  # the collector's boundary: recorded, and the next reading goes on
                self.errors.append(repr(e)[:200])
            self.stopping.wait(self.every)

    def stop(self, timeout=90):
        """Stop after the reading under way; past `timeout` the thread is left to end on its own."""
        self.stopping.set()
        self.thread.join(timeout)


def settled_tips(name, nodes, timeout=90, pause=1.0):
    """{pool: tip} of the Haskell pools once they agree on the tip, or the last reading after `timeout` s."""
    deadline = time.monotonic() + timeout
    tips = {}
    while time.monotonic() < deadline:
        tips = {f"pool{n}": tip_at(name, f"{ENV}/socket/node{n}/sock") for n in nodes}
        if all(tips.values()) and len({t["hash"] for t in tips.values()}) == 1:
            break
        time.sleep(pause)
    return tips


def forging_counters(name, fetch):
    """The forger's own counters (`GET /forging`, read inside the Scala container by the script `fetch`), or (None,
    what came instead)."""
    got = docker("exec", f"{name}-scala", "python3", "-c", fetch, check=False, timeout=60)
    try:
        return json.loads(got.stdout), None
    except ValueError:
        return None, f"{got.stdout[:100]!r} {got.stderr[:200]!r}"


def wait_joined(name, log, socket, timeout=pool_plutus.JOIN_TIMEOUT):
    """Seconds until blocks and transactions crossed between the Haskell pools and the Scala node both ways
    (`pool_plutus.joined`), the observer's tip read at `socket` and the Scala node's events from `log`."""
    began, tips = time.monotonic(), set()
    while time.monotonic() - began < timeout:
        tip = tip_at(name, socket)
        if tip:
            tips.add(tip["hash"])
        if pool_plutus.joined(log_counts(log)[1], tips):
            return round(time.monotonic() - began, 1)
        time.sleep(1)
    raise SystemExit(f"blocks and transactions did not cross between the Haskell pools and the Scala node both ways "
                     f"within {timeout} s: no Plutus load")


def missed_leader_slots(events, schedules, shelley, excluded=None, until=None):
    """Check the Scala pool's forging against the reference node's `leadership-schedule`.

    A scheduled slot is accounted for when the pool forged in it, or when another pool's block occupies the slot
    (a slot battle it could not win, or a block that arrived first). Only the window in which the forger ran counts:
    from the slot after its first synced block to two slots before `until` (an ISO time: the forging cutoff, when the
    scenario stopped the node; the events of its shutdown come later and do not lengthen the window) or, without it,
    before the last log line, and without the slots of `excluded` (first, last; last None: to the end), when forging
    was disabled. Returns a dict with the scheduled count in the window, the
    missed slots, the slots lost to another pool's block, and the epochs of the window without a schedule."""
    forged = {e["hash"]: e["slot"] for e in events if e["event"] == "forged"}
    others = {e["block"]["slot"] for e in events if e["event"] == "extended" and e["block"]["hash"] not in forged}
    first = next((slot_at(shelley, e["at"]) for e in events if e["event"] == "extended"), None)
    if first is None:
        return {"window": None, "scheduled": 0, "missed": [], "missedReasons": {}, "occupied": [], "absentEpochs": []}
    window = (first + 1, slot_at(shelley, until if until is not None else events[-1]["at"]) - 2)
    length = shelley["epochLength"]
    # The run ends at a time, not at an epoch boundary, so its last epoch may be only a few seconds long: the
    # reference node's schedule for it may not have been read yet (the query is retried at every sample). That
    # tail is left out of the window rather than failing the run; every earlier epoch of the window needs one.
    if window[1] // length not in schedules and window[1] // length > window[0] // length:
        window = (window[0], (window[1] // length) * length - 1)
    scheduled = sorted(s for slots in schedules.values() for s in slots if window[0] <= s <= window[1]
                       and not (excluded and excluded[0] <= s and (excluded[1] is None or s <= excluded[1])))
    mine = set(forged.values())
    started = handled_slots(events)
    # the trace that ended each slot the loop started without a block, by the reference's name
    ended = {e["current slot"] if e["event"] == "blockFromFuture" else e["slot"]: e["event"]
             for e in events if e["event"] in ENDING_EVENTS}
    ended |= {e["slot"]: f"forgeFailed: {e['kind']}" for e in events if e["event"] == "forgeFailed"}

    def reason(s):
        return ended.get(s, "not reported" if s in started else NOT_STARTED)
    return {"window": list(window), "scheduled": len(scheduled),
            "missed": [s for s in scheduled if s not in mine and s not in others],
            "missedReasons": {s: reason(s) for s in scheduled if s not in mine and s not in others},
            "occupied": [s for s in scheduled if s not in mine and s in others],
            "absentEpochs": [e for e in range(window[0] // length, window[1] // length + 1) if e not in schedules]}


def host_load():
    """The host's load average (1 and 5 minutes) and CPU count: a 0.1 s slot on one CPU is only a fair test on a host
    that is not oversubscribed."""
    one, five = open("/proc/loadavg").read().split()[:2]
    return {"load1": float(one), "load5": float(five), "cpus": os.cpu_count()}


def overloaded(*loads):
    return any(l["load1"] > l["cpus"] for l in loads)


def kes_rotate_scenario(args):
    """`pool` with unattended KES rotation (`scripts/pool/rotate_kes.py`, see `scenarios/kes_rotate.py`)."""
    args.rotate = True
    pool(args)


def dynamic_forging_scenario(args):
    """`pool` with forging switched off and on again by SIGHUP (see `scenarios/dynamic_forging.py`)."""
    args.dynamic = True
    pool(args)


SHIPPING_MAIN = "xyz.kd5ujc.scarab.node.Main"
DEVNET_SCALUS_FORGE_MAIN = "xyz.kd5ujc.scarab.tools.DevnetScalusForgeMain"
SCALUS_FORGING_REFUSAL = "--forge cannot be used with --plutus-vm scalus"


def verify_shipping_cli_refuses_scalus_forging(args, root, node_classpath, program, mounts,
                                               expected_launch=None, ref_target=None, enroll=None, classes=None):
    """Assert that the shipping `Main` CLI still refuses `--forge` combined with `--plutus-vm scalus`
    (exit status 2 and `ConfigProblem.PlutusVmForgingUnsupported`) before the devnet-only test entry point
    runs (ADR 0027, amendment of 2026-12-14).

    Serializes creation with `teardown_lock`, verifies `ref.launch == expected_launch` when given
    (never recreating a removed root), records `cli-check.launch` and `cli-check.cid` in `root`,
    joins the acquired reference container CID when `ref_target` is given, and removes the created
    container by ID (or launch label on interrupted create) in `finally`."""
    check_launch = uuid.uuid4().hex
    command = scala_container(args, root, node_classpath, SHIPPING_MAIN, program, mounts=mounts,
                              name=f"{args.name}-scala-cli-check",
                              classes=classes if classes is not None else root / "classes",
                              launch_id=check_launch, ref_target=ref_target)
    state = {"cid": "", "token": check_launch, "removed": False, "problem": None}
    attempted = False
    try:
        with teardown_lock(args.name, root) as lock_fd:
            if expected_launch is not None:
                if not owns_run_dir(root, "ref.launch", expected_launch):
                    raise SystemExit(f"{root} is no longer owned by launch {expected_launch}")
            else:
                root.mkdir(parents=True, exist_ok=True)
            (root / "cli-check.launch").write_text(check_launch + "\n")
            attempted = True
            if enroll is not None:
                enroll(state)
            cid = docker("create", *container_labels("devnet", args.name), *command[1:],
                         pass_fds=(lock_fd,)).stdout.strip()
            state["cid"] = cid
            if cid:
                (root / "cli-check.cid").write_text(cid + "\n")
        result = docker("start", "--attach", state["cid"], check=False, timeout=60)
        combined = ((result.stdout or "") + "\n" + (result.stderr or "")).strip()
        refused = result.returncode == 2 and SCALUS_FORGING_REFUSAL in combined
        return refused, {"refused": refused, "exitCode": result.returncode, "timedOut": False,
                         "outputHead": combined[:400]}
    except subprocess.TimeoutExpired as exc:
        out = exc.output.decode("utf-8", "replace") if isinstance(exc.output, bytes) else (exc.output or "")
        err = exc.stderr.decode("utf-8", "replace") if isinstance(exc.stderr, bytes) else (exc.stderr or "")
        combined = (out + "\n" + err).strip()
        return False, {"refused": False, "exitCode": None, "timedOut": True, "outputHead": combined[:400]}
    finally:
        if attempted:
            ok, problem = remove_by_cid_or_launch(state["cid"], check_launch, docker_fn=docker)
            state["removed"] = ok
            state["problem"] = problem


def pool(args):
    """Fresh 3-pool cluster in which pool `--pool` is the Scala node. Its Haskell node is never started
    (so no two producers ever hold the keys), the other two pools get the Scala node in their topology, and
    the Scala node follows them and forges with the pool's VRF key, KES key and operational certificate."""
    root = data_root(args.name)
    if root.exists():
        raise SystemExit(f"{root} exists; run `devnet.py --name {args.name} down` first")
    ours = args.pool
    others = [n for n in (1, 2, 3) if n != ours]
    try:
        images = node_images(getattr(args, "node_image", None), pools=tuple(others))
    except ValueError as error:
        raise SystemExit(str(error))
    nodebuilds.refuse_split({n: images.get(n, REFERENCE_IMAGE) for n in others},
                            lambda image: nodebuilds.image_build(args.name, image))
    ref_launch = claim_run_dir(
        args.name, root, exist_message=f"{root} exists; run `devnet.py --name {args.name} down` first",
        subdirs=("genesis", ("keys", 0o700)),
    )
    ref_cid = ""
    try:
        ref_started = start_reference(
            args.name,
            install_node_images(args.name, root, images, expected_launch=ref_launch) if images else None,
            launch_id=ref_launch,
            expect_launch=True,
        )
        stdout = getattr(ref_started, "stdout", None)
        ref_cid = stdout.strip() if isinstance(stdout, str) else ""
    except BaseException:
        # Early failure during `start_reference` (e.g. interrupted run or failed `ref.cid` write):
        # clean up by launch token so an already-created reference container cannot leak, and preserve
        # `root` (with `ref.launch`) if absence cannot be confirmed.
        if not args.keep:
            ok, problem = remove_by_cid_or_launch(ref_cid, ref_launch, docker_fn=docker)
            if not ok:
                print(f"warning: reference container for launch {ref_launch} could not be confirmed removed "
                      f"({problem}); preserving {root}", file=sys.stderr, flush=True)
            elif owns_run_dir(root, "ref.launch", ref_launch):
                with teardown_lock(args.name, root):
                    if owns_run_dir(root, "ref.launch", ref_launch):
                        for problem in safe_rmtree_subdir(root / "node-bin", docker_fn=docker):
                            print(f"warning: {problem}", file=sys.stderr, flush=True)
        raise
    observer = others[0]
    util.SOCKET = f"--testnet-magic {MAGIC} --socket-path {ENV}/socket/node{observer}/sock"
    failures, summary, scala, scala_cid, scala_launch, loader, plutus, plutus_evidence, joined_after = [], {}, None, None, None, None, None, None, None
    cli_check_states = []
    frozen_dirs = []
    nodes = {}  # the release each Haskell pool runs, once they are started
    rotate = getattr(args, "rotate", False)  # the kes-rotate scenario: this run with the rotation driver
    sockets_dir = "ipc" if rotate else "scala-sock"  # the Scala node's node-to-client socket, in the run dir
    driver = kes_rotate.Driver(args, root) if rotate else None
    observed_tier = getattr(args, "observability", None)  # the tier the node's log is held to, if at all
    toggle = None  # the dynamic-forging scenario: the credential files moved away and back
    load_at_start = host_load()
    comparisons, samples = [], []
    stranded = None  # the failure of a comparison the Scala node never reached (`unreached`): no more are taken
    whole = Comparisons(root)

    def compare_whole(label):
        # the Scala node forges: a block it has just made may not be the reference's yet, so the point is the
        # reference's tip, and the Scala node is asked again while it has not reached it
        socket = root / sockets_dir / "node.socket"
        whole.record_whole("conway", label,
                           whole_state(args.name, "conway", scala_socket=socket, anchor="reference", attempts=10))

    schedules = {}  # epoch -> the slots the oracle says the Scala pool leads

    def take_schedule(seen):
        # the reference answers `--current` only: the collector asks for the epoch of each tip it reads
        if seen and seen["epoch"] not in schedules:
            got = leadership_schedule(args.name, f"{ENV}/socket/node{observer}/sock", ours)
            if got is not None:
                schedules[seen["epoch"]] = got
                print(json.dumps({"schedule": {"epoch": seen["epoch"], "slots": len(got)}}), flush=True)
    completed = False  # the run reached its verdict; an exception other than SystemExit leaves this False
    collector = None
    ref_target = ref_cid or ref(args.name)
    try:
        ports, shelley = pool_environment(args, container=ref_cid) if ref_cid else pool_environment(args)
        further = for_node_images(args.name, container=ref_cid or None) if images else ()
        trace_opts = reference_tracing.WORKBENCH_TRACE_OPTIONS if observed_tier else None
        if ref_cid:
            pool_trace_options(args.name, trace_opts, container=ref_cid)
        else:
            pool_trace_options(args.name, trace_opts)
        write_owned_bytes(args.name, root, ref_launch, root / "ports.json", json.dumps(ports))
        if ref_cid:
            pool_topology(args.name, others, {n: ports[n] for n in others}, container=ref_cid)
        else:
            pool_topology(args.name, others, {n: ports[n] for n in others})
        for f in ["shelley-genesis.json", "byron-genesis.json", "alonzo-genesis.json",
                  "conway-genesis.json", "configuration.yaml", *further]:
            raw = subprocess.run(["docker", "exec", ref_target, "cat", f"{ENV}/{f}"],
                                 capture_output=True, check=True).stdout
            write_owned_bytes(args.name, root, ref_launch, root / "genesis" / f, raw)
        if rotate:
            kes_rotate.install_keys(args, root, ours)
        else:
            for key in ("vrf.skey", "kes.skey", "opcert.cert"):
                raw = subprocess.run(["docker", "exec", ref_target, "cat", f"{ENV}/pools-keys/pool{ours}/{key}"],
                                     capture_output=True, check=True).stdout
                write_owned_bytes(
                    args.name, root, ref_launch, root / "keys" / key, raw,
                    mode=0o600 if key == "kes.skey" else 0o400,  # the node writes the evolved KES key back
                )
        if ref_cid:
            start_nodes(args.name, tuple(others), container=ref_cid)
        else:
            start_nodes(args.name, tuple(others))
        # the first line of each Haskell pool's `--version`: the release it runs
        nodes = {n: in_ref(args.name, f"{node_path(n, images)} --version", container=ref_cid or None).stdout.splitlines()[0]
                 for n in others}
        print(json.dumps({"nodes": nodes}), flush=True)
        summary["nodes"] = nodes  # kept by a run that fails before its verdict too
        # every epoch's schedule, from now to the forging cutoff
        collector = ScheduleCollector(lambda: tip_at(args.name, f"{ENV}/socket/node{observer}/sock"),
                                      take_schedule).start()
        # the Scala node dials the pools at once: it starts only once they listen (issue 609)
        wait_listening(args.name, [ports[n] for n in others])
        scala_launch = uuid.uuid4().hex
        node_classes = root / f"classes-{scala_launch}"
        frozen_dirs.append(node_classes)
        classpath = freeze_classes_owned(
            args.name, root, ref_launch, frozen=node_classes, freeze_fn=freeze_classes
        )
        db = root / "scala-db"
        sockets = root / sockets_dir
        owned_dirs = [(db, 0o777)]
        if not rotate:
            owned_dirs.append((sockets, 0o777))
        if observed_tier:
            owned_dirs.append((root / "observability", 0o777))
        db_mounts = prepare_owned_dirs(args.name, root, ref_launch, owned_dirs, db=db)
        program = ["follow", "--genesis-dir", "/genesis", "--query-port", str(QUERY_PORT),
                   "--listen", f"127.0.0.1:{SCALA_PORT}", "--db", "/db",
                   "--forge", "--vrf-skey", "/keys/vrf.skey",
                   "--kes-skey", "/keys/current/kes.skey" if rotate else "/keys/kes.skey",
                   "--opcert", "/keys/current/node.cert" if rotate else "/keys/opcert.cert"]
        # node-to-client for the same-point complete comparison (`whole_state`); the rotation driver uses it too
        program += ["--local-socket", "/ipc/node.socket"]
        for n in others:
            program += ["--peer", f"127.0.0.1:{ports[n]}"]
        mounts = [f"{root / 'genesis'}:/genesis:ro", *db_mounts, f"{root / 'keys'}:/keys", f"{sockets}:/ipc"]
        if observed_tier:
            mounts.append(f"{root / 'observability'}:/observability")
            # one file for the whole run: the report needs every line of it
            program += ["--log-file", "/observability/scala.jsonl", "--log-file-format", "cardano",
                        "--log-file-size", "8G", "--log-severity", "file:*=Debug"]
        plutus_vm = getattr(args, "plutus_vm", None)
        if plutus_vm is not None:
            program += ["--plutus-vm", plutus_vm]
        program += args.scala_flags.split()
        cli_refusal = None
        if plutus_vm == "scalus":
            refused_ok, cli_refusal = verify_shipping_cli_refuses_scalus_forging(
                args, root, classpath, program, mounts,
                expected_launch=ref_launch, ref_target=ref_cid or None,
                enroll=cli_check_states.append, classes=node_classes,
            )
            summary["shippingCliForgingRefused"] = cli_refusal
            print(json.dumps({"shippingCliForgingRefused": cli_refusal}), flush=True)
            if not refused_ok:
                raise SystemExit(
                    f"shipping Main CLI did not refuse --forge with --plutus-vm scalus as required: {cli_refusal}")
            tools_classes = root / f"classes-tools-{scala_launch}"
            frozen_dirs.append(tools_classes)
            launch_classpath = freeze_classes_owned(
                args.name, root, ref_launch, frozen=tools_classes, module="tools", freeze_fn=freeze_classes
            )
            main_class = DEVNET_SCALUS_FORGE_MAIN
            launch_classes = tools_classes
        else:
            launch_classpath = classpath
            main_class = SHIPPING_MAIN
            launch_classes = node_classes
        command = scala_container(args, root, launch_classpath, main_class, program, mounts=mounts,
                                  name=f"{args.name}-scala", classes=launch_classes, launch_id=scala_launch,
                                  ref_target=ref_cid or None)
        log = root / "follower.jsonl"
        if getattr(args, "dynamic", False):
            toggle = dynamic_forging.Toggle(args, root, log)
        # Hold teardown lock + follower site lock across ownership verification, live-follower checks,
        # token publication, creation, and CID recording so a delayed `pool` cannot attach to or
        # overwrite a replacement run or live standalone follower.
        scala_cid, _ = create_scala_container(
            args, root, command, launch_id=scala_launch, expected_launch=ref_launch, docker_fn=docker,
        )
        with open_owned_file(args.name, root, ref_launch, log, "a") as out:
            scala = subprocess.Popen(["docker", "start", "--attach", scala_cid],
                                     stdout=out, stderr=subprocess.STDOUT, text=True)
        if toggle:
            toggle.during_startup(scala)
        deadline = time.monotonic() + 180
        while time.monotonic() < deadline:
            tip = tip_at(args.name, f"{ENV}/socket/node{observer}/sock")
            counts, _, _ = log_counts(log)
            if tip and tip["block"] > 0 and counts.get("forgeStarted") and counts.get("extended"):
                break
            if scala.poll() is not None:
                raise SystemExit(f"the Scala node exited with {scala.returncode}; see {log}")
            time.sleep(1)
        else:
            raise SystemExit("the cluster or the Scala node did not come up within 180 s")
        print(json.dumps({"up": True, "ports": ports, "pool": ours, "observer": observer}), flush=True)
        if driver:
            driver.start()
        loader = subprocess.Popen([sys.executable, str(ENTRY), "--name", args.name, "load", "--seed", str(args.seed),
                                   "--socket", f"{ENV}/socket/node{observer}/sock", "--interval", str(args.interval),
                                   "--stats-every", "5"],
                                  stdout=(root / "load.log").open("w"), stderr=subprocess.STDOUT)
        if getattr(args, "plutus_load", False):
            joined_after = wait_joined(args.name, log, f"{ENV}/socket/node{observer}/sock")
            print(json.dumps({"plutusLoadStarts": {"joinedAfterSeconds": joined_after}}), flush=True)
            # funded from the delegator of a Haskell pool: the Scala pool's stake is left as it is
            plutus = pool_plutus.Runner.against(args.name, root, f"{ENV}/socket/node{observer}/sock",
                                                str(sockets / "node.socket"), others[-1]).start()
        started = time.monotonic()
        stop = started + args.seconds
        next_compare = started + 20
        while time.monotonic() < stop:
            time.sleep(args.every)
            if scala.poll() is not None:
                failures.append(f"the Scala node exited with {scala.returncode}")
                break
            sample = {"t": round(time.monotonic() - started, 1)}
            for n in others:
                sample[f"pool{n}"] = tip_at(args.name, f"{ENV}/socket/node{n}/sock")
            samples.append(sample)
            if toggle:
                toggle.due(time.monotonic() - started)
            counts, _, _ = log_counts(log)
            print(json.dumps({"t": sample["t"], **{k: v and (v["epoch"], v["block"], v["hash"][:10])
                                                  for k, v in sample.items() if k != "t"},
                              **{k: counts.get(k, 0) for k in ("forged", "adopted", "lost")}}), flush=True)
            if time.monotonic() >= next_compare:
                next_compare = time.monotonic() + args.compare_every
                r = compare_or_error(args.name)
                comparisons.append(r)
                print(json.dumps({k: r.get(k) for k in ("tip", "matched", "differenceCount", "error")}), flush=True)
                if stranded := unreached(r, f"sample {len(comparisons)}"):
                    failures.append(stranded)
                    print(json.dumps({"stopped": stranded}), flush=True)
                    break
                compare_whole(f"sample {len(comparisons)}")
        loader.terminate()
        loader.wait()
        loader = None
        if plutus:
            plutus_evidence = plutus.finish()
        if driver:
            driver.stop()
        # let the chain settle; every node must agree on the tip
        def settled():
            return settled_tips(args.name, others)

        if not stranded:
            final = settled()
            for r in final_comparisons(lambda: compare_or_error(args.name)):
                comparisons.append(r)
                print(json.dumps({k: r.get(k) for k in ("tip", "matched", "differenceCount", "error")}), flush=True)
                if stranded := unreached(r, "the final comparison"):
                    failures.append(stranded)
            if not stranded:
                compare_whole("final")
        final = settled()
        time.sleep(3)
        # the forger's own per-epoch counters (H5), from the query server (the Scala container's loopback)
        fetch = (f"import urllib.request,sys;sys.stdout.write(urllib.request.urlopen("
                 f"'http://127.0.0.1:{QUERY_PORT}/forging',timeout=10).read().decode())")
        forging_stats, unread = forging_counters(args.name, fetch)
        if unread:
            failures.append(f"GET /forging gave no JSON: {unread}")
        # what only the running Scala node answers, before the forging cutoff
        metric_failures = pool_metrics_failures(args.name, forging_stats["total"], fetch) if forging_stats else []
        rules = rules_timing(args.name)
        # the collector's last reading, then one more, so that the epoch of the cutoff has its schedule
        collector.stop()
        take_schedule(tip_at(args.name, f"{ENV}/socket/node{observer}/sock"))
        # the counters the log is held against, read again right before the cutoff (the scrapes took a while)
        at_cutoff = forging_counters(args.name, fetch)[0] or forging_stats
        # the forging cutoff: the Scala node stops (SIGTERM, as an operator stops it), so its log holds every block it
        # forged and none comes after; the pools' logs are then read behind a barrier (`drain_reference_logs`)
        cutoff = datetime.datetime.now(datetime.timezone.utc).isoformat().replace("+00:00", "Z")
        docker("stop", "-t", "30", scala_cid, check=False, timeout=90)
        try:
            scala.wait(timeout=60)
        except subprocess.TimeoutExpired:
            failures.append("inconclusive: the Scala node did not stop at the forging cutoff")
        events, other = read_log(log)
        counts = {}
        for e in events:
            counts[e["event"]] = counts.get(e["event"], 0) + 1
        pool_id = next(e["pool"] for e in events if e["event"] == "forgeStarted")
        forged = [e for e in events if e["event"] == "forged"]
        adopted = {e["block"]["hash"] for e in events if e["event"] == "adopted"}
        lost = [e for e in events if e["event"] == "lost"]
        chain = pool_chain(events)
        on_chain = [e for e in forged if e["hash"] in set(chain)]
        taken = [c for c in comparisons if "matched" in c]  # an error record has no reference view to count from
        per_epoch = pool_blocks_made(taken, pool_id)
        haskell_count = sum(per_epoch.values())
        last_compared = taken[-1]["tip"]["hash"] if taken else None
        forged_hashes = {e["hash"] for e in forged}
        upto_compared = (len([h for h in chain[:chain.index(last_compared) + 1] if h in forged_hashes])
                         if last_compared in chain else None)
        # expected share: slots the Scala node could forge in, times its win probability at its stake
        f = shelley["activeSlotsCoeff"]
        stake_fraction = [e["stake"] / e["totalStake"] for e in forged if e["totalStake"]]
        sigma = sum(stake_fraction) / len(stake_fraction) if stake_fraction else 0
        first_slot = min((e["slot"] for e in forged), default=None)
        started_event = next(e for e in events if e["event"] == "forgeStarted")
        system_start = calendar.timegm(time.strptime(shelley["systemStart"], "%Y-%m-%dT%H:%M:%SZ"))
        started_at = datetime.datetime.fromisoformat(started_event["at"].replace("Z", "+00:00")).timestamp()
        tip_slot = max((c["tip"]["slot"] for c in taken), default=0)
        active_slots = max(0, tip_slot - max(0, int((started_at - system_start) / shelley["slotLength"])))
        expected = active_slots * (1 - (1 - f) ** sigma)
        tolerance = 4 * expected ** 0.5 + 2
        txs = [t for e in on_chain for t in e["txs"]]
        mempool_added = {e["tx"] for e in events if e["event"] == "mempoolAdded"}
        relative = sorted({e["relativeKesPeriod"] for e in forged})
        kes_periods = sorted({e["kesPeriod"] for e in forged})
        fork_depth = max((e["depth"] for e in events if e["event"] == "rolledBack"), default=0)
        consecutive, worst = 0, 0
        for sample_ in samples:
            tips = [sample_.get(f"pool{n}") for n in others]
            consecutive = consecutive + 1 if all(tips) and len({t["hash"] for t in tips}) > 1 else 0
            worst = max(worst, consecutive)
        scala_tip = chain[-1] if chain else None
        k = shelley["securityParam"]
        load_lines = (root / "load.log").read_text().strip().splitlines()
        load_stats = next((json.loads(l) for l in reversed(load_lines) if l.startswith("{") and "submitted" in l), {})
        matched = [c for c in comparisons if c.get("matched")]
        disabled = toggle.excluded(lambda at: slot_at(shelley, at)) if toggle else None
        oracle = missed_leader_slots(events, schedules, shelley, excluded=disabled, until=cutoff)
        vm = next((e.get("vm") for e in events if e["event"] == "plutusVm"), None)
        plutus_crypto_events = counts.get("plutusCrypto", 0)
        height = max((e["blockNo"] for e in forged), default=-1)
        logs, undrained = drain_reference_logs(
            others, height, lambda n: tip_at(args.name, f"{ENV}/socket/node{n}/sock"),
            lambda n: submit_marker(args.name, n), lambda n: read_reference_log(args.name, n),
            {ports[n] for n in others}, cutoff)
        if undrained:
            failures.append(f"inconclusive: the Haskell pools' logs were not read behind the barrier: {undrained}")
            logs = {}
        # the blocks as the observing Haskell pool holds them after the cutoff, for the validity flags of the load
        observed = None
        if plutus:
            try:
                observed = pool_plutus.read_chain(args.name, f"{ENV}/socket/node{observer}/sock")
            except (RuntimeError, EOFError, OSError) as e:
                failures.append(f"the observer's chain could not be read: {e!r}")
        # the Scala-forged blocks a Haskell pool named as invalid, and those one took as its tip
        refused = set().union(*(v.get("refused", set()) for v in logs.values()))
        adopted_by_pools = set().union(*(v.get("tips", set()) for v in logs.values()))
        # each forged block by its own contents, a lost one too
        kinds = None if plutus_evidence is None else pool_plutus.block_kinds(forged, observed, plutus_evidence)
        adoption = adoption_latency(events)
        summary = {
            "nodes": nodes,
            "oracle": {**oracle, "scheduleCollectorErrors": collector.errors[:5]},
            "pool": {"id": pool_id, "number": ours, "stakeFraction": round(sigma, 4)},
            "slotsPerKesPeriod": POOL_KES_SLOTS,
            "forging": {"forged": len(forged), "adopted": len(adopted), "lost": len(lost),
                        "onFinalChain": len(on_chain), "kesEvolved": counts.get("kesEvolved", 0),
                        **{k_: counts.get(k_, 0) for k_ in ("startLeadershipCheck", "didntAdoptBlock",
                                                           "noLedgerView", "slotIsImmutable", "blockFromFuture",
                                                           "kesFileAbsent", "kesWrittenByRename")
                           + FORGE_PROBLEMS}},
            "haskellBlocksMadeByPool": {"total": haskell_count, "perEpoch": per_epoch,
                                        "scalaBlocksOnChainUpToLastComparedTip": upto_compared},
            "expectedBlocks": round(expected, 1), "tolerance": round(tolerance, 1), "activeSlots": active_slots,
            "kes": {"relativePeriodsUsed": relative, "absolutePeriodsUsed": kes_periods,
                    "periodBoundariesCrossed": max(0, len(relative) - 1)},
            "transactions": {"inScalaForgedBlocks": len(txs), "distinctTxs": len(set(txs)),
                             "alsoSeenInScalaMempool": len(set(txs) & mempool_added),
                             "blocksWithTxs": sum(1 for e in on_chain if e["txs"]),
                             "loadSubmitted": load_stats.get("submitted")},
            "comparisons": {"total": len(comparisons), "matched": len(matched),
                            "mismatched": [c for c in comparisons if c.get("matched") is False][:2],
                            "errors": [c for c in comparisons if "error" in c][:2]},
            "forks": {"deepestRollback": fork_depth, "k": k, "longestDisagreementSamples": worst,
                      "finalTips": {n: v and (v["block"], v["hash"][:12]) for n, v in final.items()},
                      "scalaTip": scala_tip and scala_tip[:12]},
            "scalaEvents": {k_: counts.get(k_, 0) for k_ in ("extended", "rolledBack", "reconnecting", "error",
                                                             "inbound", "mempoolAdded", "mempoolAdopted",
                                                             "mempoolRejected", "mempoolDropped")},
            "unparsedScalaOutput": other[:10],
            "scheduling": scheduling_summary(events, log, args),
            "slotClock": slot_clock(events, shelley),
            "forgerStats": forging_stats,
            "plutusVm": vm,
            "plutusCryptoEvents": plutus_crypto_events,
            **({"shippingCliForgingRefused": cli_refusal} if cli_refusal is not None else {}),
            "adoptionLatency": {"firstBlockMs": adoption["first"], "laterBlocksMs": spread(adoption["later"])},
            "forgeTiming": {**forge_timing(events, shelley, kinds), "rules": rules},
            "referenceInvalidBlocks": reference_invalid_blocks(logs),
            "referenceLogCounts": {pool: v.get("counts") for pool, v in logs.items()},
            "referenceLogDrain": {"cutoff": cutoff, "scalaLastBlockNo": height, "drained": not undrained,
                                  "unattributedRefusals": {pool: v["unattributed"] for pool, v in logs.items()},
                                  "scalaConnectionsEnded": {pool: v["scalaConnectionsEnded"] for pool, v in logs.items()}},
        }
        if observed_tier:
            report = observability_report(root, args.name, others, shelley, observed_tier)
            summary["observability"] = {"tier": observed_tier, "lines": report["lines"],
                                        "propagationMs": report["comparison"]["propagationMs"],
                                        "unwitnessed": report["comparison"]["unwitnessed"]}
            failures += [f"observability: {f}" for f in report["failures"]]
        if forging_stats:
            # A sanity bound, not a performance benchmark: a block is adopted within ten slots of its
            # slot's start. The slowest block is one outlier on a shared CI runner (passing runs saw
            # up to 462 ms against a mean near 25 ms at 100 ms slots). The node's first block is held
            # to its own bound, since where the schedule puts it decides how cold the JVM still is (#1471).
            budget = 10 * shelley["slotLength"] * 1000
            # the counters were read right before the cutoff: the node may have forged one more block since
            last = at_cutoff["total"]
            if not 0 <= len(forged) - last["forged"] <= 2 or last["leaderSlots"] < last["forged"]:
                failures.append(f"the forger's counters ({last['forged']} forged of {last['leaderSlots']} led slots) "
                                f"disagree with the log ({len(forged)} forged blocks)")
            if not 0 <= len(adopted) - last["adopted"] <= 2:
                failures.append(f"the forger's counters say {last['adopted']} adopted, the log {len(adopted)}")
            failures += adoption_failures(adoption, budget, forging_stats["total"]["forgeLatencyMs"]["max"])
            print(json.dumps({"forgerStats": forging_stats}), flush=True)
            failures += [f"metrics: {f}" for f in metric_failures]
        if not forged:
            failures.append("the Scala node forged no block")
        if len(adopted) < len(forged) - len(lost):
            failures.append("a forged block is neither adopted nor lost")
        if forged and haskell_count == 0:
            failures.append("the Haskell ledger shows no block made by the Scala pool")
        if oracle["missed"]:
            failures.append(f"{len(oracle['missed'])} of {oracle['scheduled']} scheduled leader slots were neither "
                            f"forged nor taken by another block: {dict(list(oracle['missedReasons'].items())[:10])}")
        if oracle["absentEpochs"] or not oracle["scheduled"]:
            failures.append(f"no leadership schedule for epochs {oracle['absentEpochs']} "
                            f"({oracle['scheduled']} scheduled slots in the window)")
        if len(on_chain) < 0.8 * len(forged) - 1:
            failures.append(f"only {len(on_chain)} of {len(forged)} forged blocks are on the final chain")
        if upto_compared != haskell_count:
            failures.append(f"Scala has {upto_compared} of its blocks on the chain up to the last compared tip, "
                            f"the Haskell ledger counts {haskell_count}")
        if not txs:
            failures.append("no transaction was included in a Scala-forged block")
        if plutus_vm is not None and vm != plutus_vm:
            failures.append(f"the Scala node logged the Plutus evaluator {vm!r}, the run asked for {plutus_vm!r}")
        if plutus_vm == "scalus" and plutus_crypto_events == 0:
            failures.append("the scalus pool logged no plutusCrypto verification event at start-up")
        if plutus_vm == "scarab" and plutus_crypto_events > 0:
            failures.append(f"the scarab pool unexpectedly logged {plutus_crypto_events} plutusCrypto events")
        if summary["referenceInvalidBlocks"]:
            failures.append(f"a Haskell pool's log traces an invalid block or could not be read: "
                            f"{summary['referenceInvalidBlocks']}")
        if plutus and observed is not None:
            plutus_failures, summary["plutus"] = pool_plutus.check(plutus_evidence, observed, forged, events, refused,
                                                                   adopted_by_pools)
            summary["plutus"]["joinedAfterSeconds"] = joined_after
            failures += [f"plutus: {f}" for f in plutus_failures]
        if len(relative) < 2:
            failures.append("the KES key stayed in one period")
        if not (all(final.values()) and len({t["hash"] for t in final.values()}) == 1):
            failures.append(f"the Haskell pools disagree about the tip at the end: {summary['forks']['finalTips']}")
        if final.get(f"pool{observer}") and final[f"pool{observer}"]["hash"] not in chain:
            failures.append("the Haskell tip is not on the Scala node's chain")
        if fork_depth > k:
            failures.append(f"a rollback of {fork_depth} blocks (k = {k})")
        if worst > 3:
            failures.append(f"the Haskell pools disagreed about the tip for {worst} samples in a row")
        if len(matched) < args.min_comparisons or any(c.get("matched") is False or "error" in c for c in comparisons):
            failures.append(f"ledger comparisons: {len(matched)} matched of {len(comparisons)} "
                            f"(need {args.min_comparisons}, none may differ)")
        summary["wholeState"] = {query: per_era["conway"] for query, per_era in whole.whole.items()}
        failures += whole_failures(whole, "conway", args.min_comparisons)
        if rotate:
            rotation_failures, summary["kesRotation"] = kes_rotate.check(args, root, events, forged, on_chain, counts,
                                                                       driver, observer)
            failures += [f"rotation: {f}" for f in rotation_failures]
        if toggle:
            toggle_failures, summary["dynamicForging"] = toggle.check(events, schedules,
                                                                      lambda at: slot_at(shelley, at))
            failures += [f"dynamic forging: {f}" for f in toggle_failures]
        if counts.get("error"):
            failures.append(f"{counts['error']} error events in the Scala log")
        for problem in FORGE_PROBLEMS:
            if counts.get(problem):
                failures.append(f"{counts[problem]} {problem} events: "
                                f"{[e for e in events if e['event'] == problem][:2]}")
        if other:
            failures.append(f"unexpected Scala output: {other[0][:200]}")
        clock = summary["slotClock"]
        if oracle["missed"] and clock["forgeLatencyMs"] is not None and abs(clock["forgeLatencyMs"]) > 500:
            failures.append(f"the Scala node's slot clock is {clock['forgeLatencyMs']} ms behind the genesis' while the "
                            f"reference's blocks arrive {clock['arrivalMs']} ms into their slots: its leader slots find the "
                            f"tip already past them (not a scheduling problem; see roadmap D8)")
        limit = getattr(args, "max_starvation_warnings", None)
        if limit is not None and summary["scheduling"]["cpuStarvationWarnings"] > limit:
            failures.append(f"{summary['scheduling']['cpuStarvationWarnings']} cats-effect CPU-starvation warnings "
                            f"(allowed {limit}) with the Scala node on {args.scala_cpus} CPUs")
        completed = True
    except SystemExit as e:
        failures.append(str(e))
    except Exception as e:
        summary["error"] = f"{type(e).__name__}: {e}"
        raise
    finally:
        scala_cleaned = False
        scala_ok = True
        scala_problem = None
        unconfirmed = []
        try:
            if collector is not None:
                collector.stop(timeout=5)
            if loader is not None:
                loader.terminate()
            if plutus is not None:
                plutus.load.stop.set()
            if driver:
                driver.stop()
            if scala_cid or scala_launch:
                scala_ok, scala_problem = remove_by_cid_or_launch(scala_cid, scala_launch, docker_fn=docker)
                scala_cleaned = True
            if scala is not None:
                try:
                    scala.wait(timeout=30)
                except subprocess.TimeoutExpired:
                    scala.kill()
                    with contextlib.suppress(subprocess.TimeoutExpired):
                        scala.wait(timeout=5)
            # Capture reference logs BEFORE removing the reference container (while it is still alive).
            if failures or not completed:
                try:
                    if owns_run_dir(root, "ref.launch", ref_launch):
                        with teardown_lock(args.name, root):
                            if owns_run_dir(root, "ref.launch", ref_launch):
                                try:
                                    keep_reference_logs(args.name, root, others)
                                except (OSError, subprocess.SubprocessError) as e:  # evidence only: never hides the run's verdict
                                    print(json.dumps({"referenceLogsNotKept": repr(e)}), flush=True)
                except (Exception, SystemExit) as e:
                    print(f"reference log capture skipped: {e}", file=sys.stderr, flush=True)
        finally:
            if (scala_cid or scala_launch) and not scala_cleaned:
                scala_ok, scala_problem = remove_by_cid_or_launch(scala_cid, scala_launch, docker_fn=docker)
            if (scala_cid or scala_launch) and not scala_ok:
                unconfirmed.append(f"scala {scala_cid or scala_launch} ({scala_problem})")
            if not args.keep:
                for st in cli_check_states:
                    if not st.get("removed"):
                        st_ok, st_problem = remove_by_cid_or_launch(st["cid"], st["token"], docker_fn=docker)
                        if not st_ok:
                            unconfirmed.append(f"cli-check {st['token']} ({st_problem})")
                ok, problem = remove_by_cid_or_launch(ref_cid, ref_launch, docker_fn=docker)
                if not ok:
                    unconfirmed.append(f"reference {ref_launch} ({problem})")
            if unconfirmed:
                summary["unresolvedContainers"] = unconfirmed
                for item in unconfirmed:
                    failures.append(f"container cleanup unresolved: {item}")
                print(f"warning: container(s) could not be confirmed removed ({'; '.join(unconfirmed)}); "
                      f"preserving {root}", file=sys.stderr, flush=True)
            passed = completed and not failures
            summary["schedules"] = {str(e): v for e, v in schedules.items()}
            summary["failures"] = failures
            summary["passed"] = passed
            summary["host"] = {"atStart": load_at_start, "atEnd": host_load()}
            # misses that are all "the forger was busy" on an oversubscribed host say nothing about the slot clock
            busy_only = (summary.get("oracle", {}).get("missed") and
                         set(summary["oracle"]["missedReasons"].values()) == {NOT_STARTED} and
                         all("scheduled leader slots were neither" in f for f in failures))
            inconclusive = bool(failures) and busy_only and overloaded(load_at_start, summary["host"]["atEnd"])
            summary["verdict"] = ("inconclusive: host overloaded (load average above the CPU count) and the only misses are "
                                  "slots the forger was busy for" if inconclusive else
                                  "passed" if passed else "failed")
            try:
                if owns_run_dir(root, "ref.launch", ref_launch):
                    with teardown_lock(args.name, root):
                        if owns_run_dir(root, "ref.launch", ref_launch):
                            (root / "pool-summary.json").write_text(json.dumps(summary, indent=2))
                            if not args.keep and not unconfirmed:
                                for subdir in (*frozen_dirs, root / "keys", root / "cold", root / "node-bin"):
                                    for problem in safe_rmtree_subdir(subdir, docker_fn=docker):
                                        print(f"warning: {problem}", file=sys.stderr, flush=True)
            except (Exception, SystemExit) as e:
                print(f"summary/cleanup write skipped: {e}", file=sys.stderr, flush=True)
            print(json.dumps(summary, indent=2))
    sys.exit(0 if not failures else 2 if inconclusive else 1)
