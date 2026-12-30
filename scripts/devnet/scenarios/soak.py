# SPDX-License-Identifier: Apache-2.0
"""The `soak` scenario: follow, load and periodically compare for a fixed time: the projection, and the complete
same-point ledger state (`compare.whole_state`)."""
import json
import os
import signal
import subprocess
import sys
import time
from .. import metrics as node_metrics
from ..cluster import up
from ..compare import WHOLE_STATE_RESELECTIONS, Comparisons, compare_or_error, whole_failures, whole_state
from ..consensus import arguments, needs_database
from ..follower import own_build
from ..util import ENTRY, QUERY_PORT, data_root, docker, read_log


# stages of govextra.py that a `soak --governance-extended` of 900 s must complete
EXTENDED_STAGES = ["xfund", "xrewards", "xscriptreg", "xpc1", "xscriptvote", "xscriptwithdraw", "xvrf", "xminsize",
                   "xstuck"]


def log_events(path):
    """The JSON lines of a load process's log."""
    events = []
    for line in path.read_text().splitlines():
        if line.startswith("{"):
            try:
                events.append(json.loads(line))
            except json.JSONDecodeError:
                pass
    return events


def governance_events(root):
    """The JSON lines of govload.log."""
    return log_events(root / "govload.log")


def extended_summary(root):
    """What the extended governance scenarios did, from govload.log: stages completed, transactions the
    reference refused as expected (and any it did not), and what its ratification enacted per epoch."""
    events = governance_events(root)
    done = [e["stage"] for e in events if e.get("extended") and e.get("ok")]
    negatives = [e for e in events if "refusedAsExpected" in e]
    return {
        "stagesDone": done,
        "missingStages": [s for s in EXTENDED_STAGES if s not in done],
        "refusedAsExpected": sum(1 for e in negatives if e["refusedAsExpected"]),
        "refusedUnexpectedly": sum(1 for e in negatives if not e["refusedAsExpected"]),
        "counted": {e["counted"]: e["total"] for e in events if "counted" in e},
        "refused": sorted(e["negative"].rsplit("-", 1)[0] for e in negatives if e["refusedAsExpected"]),
        "enactedByEpoch": {e["trace"]: e["enacted"] for e in events if "trace" in e and e["enacted"]},
        "expiredByEpoch": {e["trace"]: e["expired"] for e in events if "trace" in e and e["expired"]},
    }


def scrape_metrics(name, root):
    """The Prometheus endpoint, at the end of the run while the follower is still up: on the query server and on the
    listener of its own (`--metrics-listen`), each checked against the follower log (series present, values
    consistent with the log, no validation errors)."""
    events = lambda: read_log(root / "follower.jsonl")[0]
    out = {}
    for label, port in (("queryServer", QUERY_PORT), ("listener", node_metrics.METRICS_PORT)):
        failures, samples, _ = node_metrics.scrape_and_check(name, port, events)
        out[label] = {"port": port, "series": len(samples), "failures": failures,
                      "blockNum": node_metrics.value(samples, "cardano_node_metrics_blockNum_int"),
                      "blocksApplied": node_metrics.total(samples, "scarab_blocks_applied_total"),
                      "validationErrors": node_metrics.total(samples, "scarab_validation_errors_total")}
    return out


def stop_load(process):
    """Stop a load process, which runs until then; its exit status if it had ended before, else None. One that ends
    between the look and the signal keeps its own status, which is not the signal's."""
    ended = process.poll()
    if ended is None:
        process.terminate()
        status = process.wait()
        ended = None if status == -signal.SIGTERM else status
    return ended


def soak(args):
    """Fresh cluster, Scala follower, transaction load and periodic comparison."""
    root = data_root(args.name)
    if getattr(args, "oracle", False):
        from oracle import devnet as oracle_devnet
        oracle_devnet.require_analyser(args)
    up(args)
    follower = subprocess.Popen([sys.executable, str(ENTRY), "--name", args.name, "follow",
                                 *arguments(args), "--local-socket",
                                 *(["--db"] if needs_database(getattr(args, "reference_build", None)) else []),
                                 *(["--dump-state"] if getattr(args, "oracle", False) else [])],
                                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    loader = subprocess.Popen([sys.executable, str(ENTRY), "--name", args.name, "load", "--seed", str(args.seed)],
                              stdout=(root / "load.log").open("w"), stderr=subprocess.STDOUT)
    governance = subprocess.Popen([sys.executable, str(ENTRY), "--name", args.name, "govload",
                                   *(["--extended"] if getattr(args, "governance_extended", False) else [])],
                                  stdout=(root / "govload.log").open("w"), stderr=subprocess.STDOUT)
    results = []
    whole = Comparisons(root)
    scraped, load_exit, governance_exit = {}, None, None
    deadline = time.monotonic() + args.seconds
    try:
        while time.monotonic() < deadline:
            time.sleep(args.every)
            if follower.poll() is not None:
                results.append({"error": f"follower exited with {follower.returncode}"})
                break
            r = compare_or_error(args.name)
            results.append(r)
            print(json.dumps({k: r.get(k) for k in ("tip", "matched", "differenceCount", "error")}), flush=True)
            with (root / "compare.jsonl").open("a") as f:
                f.write(json.dumps(r) + "\n")
            # the follower holds only blocks the reference has, so its tip is the point; a tip that a fork has just
            # taken off the reference's chain is sampled again, within the bound (#785)
            same_point = whole_state(args.name, "conway", reselections=WHOLE_STATE_RESELECTIONS)
            whole.record_whole("conway", f"sample {len(results)}", same_point)
    finally:
        load_exit, governance_exit = stop_load(loader), stop_load(governance)
        follower_alive = follower.poll() is None
        if follower_alive and own_build(args):
            scraped = scrape_metrics(args.name, root)
        if getattr(args, "oracle", False):
            from oracle import devnet as oracle_devnet
            oracle_devnet.stop_follower(args.name, root)  # its final tip recorded for the oracle's check of its log
        else:
            docker("rm", "-f", f"{args.name}-scala", check=False)
        follower.wait()
    log, other = read_log(root / "follower.jsonl")
    summary = {
        "comparisons": len([r for r in results if "matched" in r]),
        "matched": len([r for r in results if r.get("matched")]),
        "comparisonErrors": len([r for r in results if "error" in r]),
        "firstMismatch": next((r for r in results if r.get("matched") is False or "error" in r), None),
        "wholeState": {query: per_era["conway"] for query, per_era in whole.whole.items()},
        "followerAliveAtEnd": follower_alive,
        "epochsEntered": [e["epoch"] for e in log if e.get("event") == "epoch"],
        "blocksApplied": sum(1 for e in log if e.get("event") == "extended"),
        "rollbacks": [e for e in log if e.get("event") == "rolledBack"],
        "reconnects": sum(1 for e in log if e.get("event") == "reconnecting"),
        "errors": [e for e in log if e.get("event") == "error"],
        "unparsedFollowerOutput": other[:10],
        "loadExit": load_exit,
        "governanceLoadExit": governance_exit,
        # `EraLoad.stage`: a stage that failed, or a pass that raised, is logged and does not end the process
        "governanceStagesDone": [e["stage"] for e in governance_events(root) if "stage" in e and e.get("ok")],
        # the counts `load` logs with its first submission and then regularly
        "loadSubmitted": max((e["submitted"] for e in log_events(root / "load.log") if "submitted" in e), default=0),
        "load": (root / "load.log").read_text().strip().splitlines()[-1:],
        "governanceLoad": (root / "govload.log").read_text().strip().splitlines()[-1:],
    }
    if scraped:
        summary["metrics"] = scraped
    extended = extended_summary(root) if getattr(args, "governance_extended", False) else None
    if extended is not None:
        summary["governanceExtended"] = extended
    failures = []
    if getattr(args, "oracle", False):
        from oracle import devnet as oracle_devnet
        summary["oracle"], oracle_failures = oracle_devnet.run(
            args.name, root, log=lambda m: print(json.dumps(m), flush=True), analyser=getattr(args, "analyser", None))
        summary["oracle"].pop("results", None)  # the per-epoch rows are in oracle-summary.json
        failures += oracle_failures
    (root / "summary.json").write_text(json.dumps(summary, indent=2))
    print(json.dumps(summary, indent=2))
    if not summary["comparisons"]:
        failures.append("no ledger comparison completed")
    if summary["comparisonErrors"]:
        failures.append(f"{summary['comparisonErrors']} ledger comparison errors")
    if summary["matched"] != summary["comparisons"]:
        failures.append("ledger mismatch or comparison error")
    failures += whole_failures(whole, "conway", 1)
    if summary["errors"]:
        failures.append("follower logged errors")
    if other:
        failures.append(f"unexpected follower output: {other[0][:200]}")
    if scraped:
        for label in ("queryServer", "listener"):
            failures += [f"metrics ({label}): {f}" for f in scraped.get(label, {}).get("failures", ["not scraped"])]
    for process, status, last in (("load", load_exit, summary["load"]),
                                  ("govload", governance_exit, summary["governanceLoad"])):
        if status is not None:
            failures.append(f"the {process} process ended with {status} before the run did: {last}")
    if not summary["loadSubmitted"]:
        failures.append(f"the load submitted no transaction: {summary['load']}")
    # `gfund` only pays the governance wallets, and the Plutus stages submit no governance either
    if not any(stage == "greg" or stage.startswith("gproposals") for stage in summary["governanceStagesDone"]):
        failures.append(f"the governance load submitted no registration or proposal: {summary['governanceLoad']}")
    if not follower_alive:
        failures.append("follower exited before the end")
    if extended is not None:
        if extended["refusedUnexpectedly"]:
            failures.append("a transaction the reference was expected to refuse was not refused as expected")
        if extended["missingStages"]:
            failures.append(f"extended governance stages not reached: {extended['missingStages']}")
    if failures:
        print(json.dumps({"failed": failures}), flush=True)
    sys.exit(1 if failures else 0)
