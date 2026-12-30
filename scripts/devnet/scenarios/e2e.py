# SPDX-License-Identifier: Apache-2.0
"""The `e2e` scenario (and `capture-eras`): walk every era from Byron to Conway and assert the Scala node follows.

With more than one `--plutus-vm`, one follower runs per Plutus evaluator in the same cluster: each is judged as the
only one is, all are compared with the same reference blocks, and then with each other (`followers_cross_check`)."""
import contextlib
import fcntl
import json
import os
import pathlib
import re
import shutil
import subprocess
import sys
import threading
import time
import traceback
import uuid
from cleanup import LABEL
from .. import eraload, eramonitor, govextra, nodebuilds, ntceras, protocolversions, protocolwalk
from ..cluster import (POOLS, acquire_database_leases, down, find_overlapping_mounts, freeze_classes, install_node_images,
                       keep_native_evidence, node_images, node_path, reference_args, remove_by_cid_or_launch,
                       safe_rmtree_subdir, scala_container, teardown_lock, up_eras)
from ..compare import (PROJECTION_SCOPE, Comparisons, FollowerAgreement, agreement_failures, compare_era,
                       comparison_table, epoch_coverage, judge_comparisons, lsq,
                       uncovered_failures)
from ..epochs import of_run
from ..follower import follower_problem, start_follower, stop_failures, stop_followers
from ..load import start_conway_load
from ..util import (ALL_FOLLOWERS, ERAS, MAGIC, REFERENCE_IMAGE, SINGLE_FOLLOWER, TAG_ERA, data_root, docker, follower_plan,
                    is_docker_absent, read_final_log, read_log, ref, stall_evidence, starvation_warnings)


EXTENDED_WAIT = 600  # seconds the run waits past its target epoch for extended stages that apply but are not done
CONWAY_EPOCHS = 7  # Conway epochs the e2e run follows at least: bootstrap governance, the hard forks, then full governance
# The run goes on past that target until the chain is at the highest protocol version the reference supports (the walk
# of protocolwalk.py) and the checks of the versions it passed are done, within the time the walk derives from the
# governance parameters.


def blocked_stacks(threads):
    """{name: stack} of the load threads still running after they were asked to stop: where a thread that stopped
    feeding the run (a comparison that took epochs, a hung query) was blocked. Empty when every thread ended."""
    frames = sys._current_frames()
    return {name: traceback.format_stack(frames[t.ident]) for name, t in threads.items()
            if t is not None and t.is_alive() and t.ident in frames}


LOAD_JOIN_SECONDS = 90  # how long the load threads get to end once they were asked to stop
FOLLOWER_TERMINATE_SECONDS = 30  # bound parent wait after terminating a follower so a late CID is still cleaned
CLEANUP_TIMEOUT_SECONDS = 60  # shared deadline for Docker recovery calls during leftover cleanup / `down`


def ended_failure(name, why):
    """The failure for a load thread that ended before the run asked it to stop (`EraLoad.ended`)."""
    tip = why.get("tip") or {}
    at = f" in {tip.get('era')} epoch {tip.get('epoch')} at slot {tip.get('slot')}" if tip else ""
    return f"the {name} load thread ended{at} before the run asked it to stop: {why['error']}"


def join_stopped(threads, timeout=LOAD_JOIN_SECONDS):
    """Wait up to `timeout` seconds in all for the load threads (name -> thread or None) to end; the names of the ones
    still running. The run summarises and removes the containers only after this, so no thread submits to a node
    that is being removed."""
    deadline = time.monotonic() + timeout
    for t in threads.values():
        if t is not None:
            t.join(max(deadline - time.monotonic(), 0))
    return sorted(name for name, t in threads.items() if t is not None and t.is_alive())


def block_era(hex_line):
    """Era of a raw `[era tag, block]` line: the tag is the second byte (`82 <tag>`)."""
    return TAG_ERA[int(hex_line[2:4], 16)]


def capture_chain(args, root, out_name, extra=()):
    """Run CaptureMain over the whole chain of node 1 (up to 10 blocks behind its tip)."""
    ports = json.loads((root / "ports.json").read_text())
    capture_launch = uuid.uuid4().hex
    classes_dir = root / f"classes-capture-{capture_launch}"
    launch_file = root / f"capture.{capture_launch}.launch"
    cid_file = root / f"capture.{capture_launch}.cid"
    capture_cid = ""
    capture_attempted = False
    try:
        classpath = freeze_classes(root, frozen=classes_dir)
        program = ["capture", "--peer", f"127.0.0.1:{ports['1']}", "--magic", str(MAGIC),
                   "--blocks", "all", "--out", f"/run/out/{out_name}", *extra]
        command = scala_container(args, root, classpath, "xyz.kd5ujc.scarab.node.tools.CaptureMain", program,
                                  mounts=[f"{root}:/run/out"], classes=classes_dir, launch_id=capture_launch)
        create_args = [a for a in command if a != "--rm"]
        if create_args and create_args[0] == "run":
            create_args = create_args[1:]
        with teardown_lock(args.name, root) as lock_fd:
            launch_file.write_text(capture_launch + "\n")
            capture_attempted = True
            created = docker("create", *create_args, pass_fds=(lock_fd,))
            capture_cid = (created.stdout or "").strip() if created is not None else ""
            if capture_cid:
                cid_file.write_text(capture_cid + "\n")
        r = subprocess.run(["docker", "start", "--attach", capture_cid], text=True, capture_output=True, timeout=300)
        if r.returncode != 0:
            raise SystemExit(f"capture failed: {r.stderr.strip()[-600:]}")
        return [l for l in (root / out_name).read_text().split() if l]
    finally:
        removed_ok = True
        if capture_attempted:
            ok, problem = remove_by_cid_or_launch(capture_cid, capture_launch, docker_fn=docker)
            if not ok:
                removed_ok = False
                print(f"warning: capture container for launch {capture_launch} could not be confirmed removed "
                      f"({problem}); preserving {classes_dir}", file=sys.stderr, flush=True)
            else:
                for rec in (cid_file, launch_file):
                    try:
                        rec.unlink()
                    except FileNotFoundError:
                        pass
        if removed_ok:
            for problem in safe_rmtree_subdir(classes_dir, docker_fn=docker):
                print(f"warning: {problem}", file=sys.stderr, flush=True)


def capture_eras(args):
    """Capture a running up-eras chain as fixtures: every block from Origin to a few blocks into
    Conway (header validation needs every VRF output for the nonces), plus the genesis and
    configuration files the node reads. The chain tail is cut so the fixture ends deep enough that
    no captured block can be rolled back."""
    root = data_root(args.name)
    lines = capture_chain(args, root, "blocks-all.hex")
    first_conway = next((i for i, l in enumerate(lines) if block_era(l) == "conway"), None)
    if first_conway is None:
        raise SystemExit("the captured chain has no Conway block yet; wait for up-eras to finish")
    keep = lines[: first_conway + args.conway_blocks]
    out = pathlib.Path(args.out)
    (out / "genesis").mkdir(parents=True, exist_ok=True)
    (out / "blocks.hex").write_text("\n".join(keep) + "\n")
    for f in ["shelley-genesis.json", "byron-genesis.json", "alonzo-genesis.json",
              "conway-genesis.json", "configuration.yaml"]:
        shutil.copyfile(root / "genesis" / f, out / "genesis" / f)
    eras = json.loads((root / "eras.json").read_text())
    shelley = json.loads((root / "genesis" / "shelley-genesis.json").read_text())
    counts = {e: sum(1 for l in keep if block_era(l) == e) for e in ERAS}
    manifest = {"capturedAt": time.strftime("%Y-%m-%d", time.gmtime()), "blocks": len(keep), "blocksPerEra": counts,
                "eras": eras["eras"], "protocolMajorByEpoch": eras["protocolMajorByEpoch"],
                "cluster": {k: shelley[k] for k in
                            ("epochLength", "activeSlotsCoeff", "securityParam", "slotLength", "networkMagic")}}
    (out / "eras.json").write_text(json.dumps(manifest, indent=2) + "\n")
    print(json.dumps({"captured": len(keep), "blocksPerEra": counts, "out": str(out)}))


def summarize_e2e(events, other, expected, exit_code, plutus_vm=None):
    """Assertions and the summary over the follower's JSON log; returns (summary, failures). With `plutus_vm`
    (the `--plutus-vm` the follower was given) the evaluator its start logged (`plutusVm`) must be that one, and
    `plutusCrypto` must be logged if and only if `plutus_vm == 'scalus'`."""
    failures = []
    started = [e for e in events if e["event"] == "started"]
    transitions = []
    for e in events:
        if e["event"] != "eraTransition":
            continue
        t = {"from": e["from"], "to": e["to"], "epoch": e["epoch"], "slot": e["slot"], "block": e["block"]["blockNo"]}
        if transitions and transitions[-1]["to"] == t["to"] and any(
                x["event"] == "rolledBack" and transitions[-1]["slot"] <= x["from"]["slot"] for x in events):
            transitions[-1] = t  # the first block of the era was rolled back and the era entered again
        else:
            transitions.append(t)
    per_era = {e: {"blocks": 0, "firstEpoch": None, "lastEpoch": None, "headers": 0, "leaderThreshold": 0,
                   "overlay": 0, "leaderUnchecked": 0, "signatureVerified": 0, "offSchedule": 0, "transactions": 0,
                   "boundary": 0} for e in ERAS}
    for e in events:
        if e["event"] == "extended":
            r = per_era[e["era"].lower()]
            r["blocks"] += 1
            r["firstEpoch"] = e["epoch"] if r["firstEpoch"] is None else r["firstEpoch"]
            r["lastEpoch"] = e["epoch"]
        elif e["event"] == "epochValidated":
            r = per_era[e["era"].lower()]
            r["headers"] += e["headers"]
            if e["era"] == "Byron":
                r["boundary"] += e["boundary"]
                r["signatureVerified"] += e["signatureVerified"]
                r["offSchedule"] += e["offSchedule"]
                r["transactions"] += e["transactions"]
            else:
                r["leaderThreshold"] += e["thresholdChecked"]
                r["overlay"] += e["overlay"]
                r["leaderUnchecked"] += e["leaderUnchecked"]
    errors = [e for e in events if e["event"] == "error"]
    validation = [e for e in errors if e.get("kind") == "ValidationError"]
    fatal = [e for e in errors if e.get("kind") != "ValidationError"]
    summary = {
        "transitions": transitions,
        "expectedTransitions": expected,
        "blocksPerEra": per_era,
        "blocksApplied": sum(r["blocks"] for r in per_era.values()),
        "lastEpoch": max((e["epoch"] for e in events if e["event"] == "extended"), default=None),
        "validationErrors": validation,
        "fatalErrors": fatal,
        "unparsedOutput": other[:20],
        "rollbacks": sum(1 for e in events if e["event"] == "rolledBack"),
        "reconnects": sum(1 for e in events if e["event"] == "reconnecting"),
        "followerExit": exit_code,
        "ledgerComparison": {"status": "not run"},
    }
    if not started:
        failures.append("the follower never started")
    if [t["to"].lower() for t in transitions] != [x["era"] for x in expected]:
        failures.append(f"era transitions {[t['to'] for t in transitions]} differ from "
                        f"{[x['era'] for x in expected]}")
    else:
        for t, x in zip(transitions, expected):
            if t["epoch"] != x["epoch"]:
                failures.append(f"{x['era']} began in epoch {t['epoch']}, expected {x['epoch']}")
    if transitions and transitions[0]["from"] is not None:
        failures.append("the first transition must start from no era")
    for t, prev in zip(transitions[1:], transitions):
        if t["from"] is None or t["from"].lower() != prev["to"].lower():
            failures.append(f"transition to {t['to']} does not follow {prev['to']}")
    for era in ERAS:
        if per_era[era]["blocks"] == 0:
            failures.append(f"no {era} block was applied")
    byron = per_era["byron"]
    if byron["offSchedule"]:
        failures.append(f"{byron['offSchedule']} Byron blocks were not made by the round-robin leader of their slot")
    if byron["boundary"] == 0 or byron["signatureVerified"] == 0:
        failures.append("Byron epoch 0 was not validated (no boundary block or no verified signature)")
    if validation:
        failures.append(f"{len(validation)} validation errors: {validation[0]['message']}")
    if fatal:
        failures.append(f"{len(fatal)} fatal errors: {fatal[0]['message']}")
    if other:
        failures.append(f"unexpected non-JSON output: {other[0][:200]}")
    if exit_code not in (None, 0):
        failures.append(f"the follower exited with {exit_code}")
    if plutus_vm is not None:
        chosen = [e.get("vm") for e in events if e["event"] == "plutusVm"]
        summary["plutusVm"] = chosen
        if chosen != [plutus_vm]:
            failures.append(f"the follower logged the Plutus evaluators {chosen} at its start, not [{plutus_vm!r}]")
        crypto = [e for e in events if e["event"] == "plutusCrypto"]
        summary["plutusCryptoEvents"] = len(crypto)
        if plutus_vm == "scalus" and not crypto:
            failures.append("the scalus follower logged no plutusCrypto verification event at start-up")
        elif plutus_vm == "scarab" and crypto:
            failures.append(f"the scarab follower unexpectedly logged {len(crypto)} plutusCrypto events")
    return summary, failures


def run_verdict(failed, incomplete):
    """The run's verdict: `failed` when anything failed, else `incomplete` when a gate is incomplete (CNF-2: a
    missing implementation is not a pass), else `passed`."""
    return "failed" if failed else "incomplete" if incomplete else "passed"


def exit_status(failures, left_out):
    """0 also for a run whose only outcome is the battery's incomplete rows: its ratchet makes a failure of a set that
    grows and of a row treated as answered that falls back (`ntceras.ratchet`). No ratchet holds what the load left
    out, so that exits 1."""
    return 1 if failures or left_out else 0


def eras_run_through(eras, last):
    """The names of the eras whose cases (`eracases`) a run has to have when its chain got to epoch `last`, whatever
    epoch it was asked for: each of `eras` ([{"era", "epoch"}] in order) that ended before it, and Conway when it ran for
    `CONWAY_EPOCHS`."""
    ends = [e["epoch"] for e in eras[1:]] + [eras[-1]["epoch"] + CONWAY_EPOCHS]
    return [e["era"] for e, end in zip(eras, ends) if end <= last]


def last_epoch(logs, tip):
    """The last epoch the chain of a run was seen in: by the blocks the followers applied (`logs`, the events of each)
    and by `tip`, the load's last reading of the reference's, or None."""
    applied = [e["epoch"] for events in logs for e in events if e["event"] == "extended"]
    return max([*applied, (tip or {}).get("epoch") or 0])


def judge_cases(cases, eras, logs, tip):
    """What a run is held to by its cases, a `eracases.Cases`: (the eras it was not held to, the cases left out, the ones
    the reference decided otherwise), over the eras its chain went through (`last_epoch`)."""
    held = eras_run_through(eras, last_epoch(logs, tip))
    return [e["era"] for e in eras if e["era"] not in held], *cases.judge(held)


def not_held_line(eras):
    """What a run that was not held to the cases of `eras` prints beside its verdict, or None."""
    return (f"NOT HELD: the run was too short to owe the cases of {', '.join(eras)}; it is no full coverage"
            if eras else None)


def reached(events, target):
    """Whether the follower log `events` applied a block of Conway epoch `target` or later."""
    applied = [e["epoch"] for e in events if e["event"] == "extended" and e["era"] == "Conway"]
    return bool(applied) and max(applied) >= target


def stop_reason(kind, sites, keyed):
    """Why the wait ended (`stoppedBecause`): `kind`, and with several followers the ones it is about."""
    return kind if not keyed else f"{kind}: {', '.join(site.key for site in sites)}"


def block_json(block):
    return None if block is None else {"slot": block.slot, "blockNo": block.block_no, "hash": block.hash}


def chain_agreement(chains, k):
    """Whether the followers' final chains (key -> `finality.FollowerChain`) agree: (report, failures).

    The followers stop a moment apart and a slot battle at the tip is normal, so their tips need not be equal.
    Every chain runs from genesis and a header hash fixes the chain before it, so two chains agree when one of them
    has at most `k` blocks after their last common block: those are its volatile part, which a node may still roll
    back, and its immutable tip is then on the other chain (the rule `finality.final_chains_agree` judges the
    oracle's chains by). The first follower's chain is set against each other one."""
    keys = list(chains)
    report = {"securityParam": k,
              "tips": {key: dict(block_json(c.tip) or {}, blocks=len(c.blocks)) for key, c in chains.items()},
              "pairs": []}
    failures = [f"the {key} follower's log holds no chain" for key, c in chains.items() if not c.blocks]
    first = chains[keys[0]]
    for key in keys[1:]:
        other = chains[key]
        common = next((i for i, (a, b) in enumerate(zip(first.blocks, other.blocks)) if a.hash != b.hash),
                      min(len(first.blocks), len(other.blocks)))
        beyond = {keys[0]: len(first.blocks) - common, key: len(other.blocks) - common}
        agreed = min(beyond.values()) <= k
        report["pairs"].append({"followers": [keys[0], key], "commonBlocks": common,
                                "lastCommon": block_json(first.blocks[common - 1]) if common else None,
                                "beyondCommon": beyond, "agreed": agreed})
        if not agreed:
            failures.append(f"the {keys[0]} and {key} followers' final chains diverge: {beyond[keys[0]]} and "
                            f"{beyond[key]} blocks after their last common block "
                            f"{block_json(first.blocks[common - 1]) if common else 'Origin'}, more than k = {k}")
    return report, failures


def followers_cross_check(root, sites, entries, agreement):
    """The followers of one run against each other, once the run has stopped them: (report, failures).

    The report repeats, per follower, whether it reached the target epoch and how many validation and fatal errors
    it logged (each is a failure of that follower's own already), and holds the tally of their projected states at
    the reference blocks where all were compared (`FollowerAgreement`, judged with the comparisons). The check of
    its own is that their final chains agree (`chain_agreement`). Each chain is rebuilt from the follower's whole
    log by the oracle's rules (`oracle.devnet.follower_chain`: every line complete, every event one chain) and must
    end at the final tip recorded when the run stopped it (`stop_followers`); a log that does not, or a follower
    without a recorded tip, fails the check, since a shorter chain could hide a divergence. Never raises."""
    keys = [site.key for site in sites]
    report = {"followers": keys,
              "reachedTarget": {key: entries.get(key, {}).get("reachedTarget") for key in keys},
              "validationErrors": {key: len(entries.get(key, {}).get("validationErrors", [])) for key in keys},
              "fatalErrors": {key: len(entries.get(key, {}).get("fatalErrors", [])) for key in keys},
              "projected": agreement.report() if agreement is not None else None}
    failures, chains = [], {}
    try:
        from oracle import devnet as oracle_devnet
        from oracle import finality
        k = oracle_devnet.security_param(root)
    except Exception as e:  # a run that failed early may lack the genesis: never replace its failure
        report["finalChain"] = {"error": repr(e)[:400]}
        failures.append(f"the followers' final chains cannot be judged without the genesis: {e!r}")
        report["failures"] = failures
        return report, failures
    for site in sites:
        try:
            chains[site.key] = oracle_devnet.follower_chain(root, site)
        except (finality.ChainRebuildError, OSError, ValueError) as e:
            failures.append(f"the {site.key} follower's final chain cannot be rebuilt from its log: {e}")
    if len(chains) == len(sites):
        report["finalChain"], chain_failures = chain_agreement(chains, k)
        failures += chain_failures
    else:
        report["finalChain"] = {"rebuilt": sorted(chains)}
    report["failures"] = failures
    return report, failures


def follower_cid(root, site, launch_id=None):
    """The container ID written by `follow` (`--cidfile`) once Docker created its container, or None."""
    return recorded_cid(site.cid_file(root, launch_id))


def follower_claimed(root, site, launch_ids):
    """Whether the `follow` process launched by this invocation acquired `site`'s lock."""
    launch_id = launch_ids.get(site)
    return launch_id is not None and site.launch_claim(root, launch_id).exists()


def e2e_lock_file(root):
    """Stable per-name lock file outside `root` so cleanup of `root` never unlinks the lock inode."""
    return root.parent / f".{root.name}.e2e-lock"


FULL_CID_RE = re.compile(r"^[0-9a-f]{64}$")
_TOKEN_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")
_FOLLOWER_STEMS = frozenset(site.named("follower") for site in ALL_FOLLOWERS)


def recorded_cid(path):
    """Read a full 64-hex Docker container ID from a non-symlink regular file, or None."""
    if path.is_symlink() or not path.is_file():
        return None
    try:
        cid = path.read_text().strip()
    except (OSError, UnicodeDecodeError):
        return None
    return cid if FULL_CID_RE.fullmatch(cid) else None


def recorded_token(path):
    """Read a single non-empty ownership token from a non-symlink regular file, or None."""
    if path.is_symlink() or not path.is_file():
        return None
    try:
        token = path.read_text().strip()
    except (OSError, UnicodeDecodeError):
        return None
    return token if _TOKEN_RE.fullmatch(token) else None


def has_valid_e2e_marker(root):
    """True only when `root` carries a valid non-symlink `e2e-run-id` token file or a valid
    non-symlink `e2e-summary.json` JSON object file."""
    if root.is_symlink() or not root.is_dir():
        return False
    if recorded_token(root / "e2e-run-id") is not None:
        return True
    summary = root / "e2e-summary.json"
    if summary.is_symlink() or not summary.is_file():
        return False
    try:
        parsed = json.loads(summary.read_text())
    except (OSError, UnicodeDecodeError, json.JSONDecodeError):
        return False
    return isinstance(parsed, dict)


def _docker_within(run_docker, deadline, *args):
    """Run `run_docker(*args, check=False, timeout=...)` within `deadline`, returning `(result, error)`."""
    if deadline is not None:
        left = deadline - time.monotonic()
        if left <= 0:
            return None, f"cleanup deadline expired before docker {' '.join(args[:2])}"
        try:
            return run_docker(*args, check=False, timeout=left), None
        except subprocess.TimeoutExpired:
            return None, f"docker {' '.join(args[:2])} timed out during cleanup"
    try:
        return run_docker(*args, check=False), None
    except subprocess.TimeoutExpired:
        return None, f"docker {' '.join(args[:2])} timed out during cleanup"


def _inspect_owner(container, docker_fn=None, deadline=None):
    """Return `(exists, owner_tag, error)` for `container`."""
    run_docker = docker if docker_fn is None else docker_fn
    fmt = f'{{{{index .Config.Labels "{LABEL}.kind"}}}} {{{{index .Config.Labels "{LABEL}.owner"}}}}'
    r, timeout_err = _docker_within(run_docker, deadline, "inspect", "--format", fmt, container)
    if timeout_err is not None:
        return False, None, timeout_err
    if r is None:
        return False, None, f"docker inspect {container} returned no result"
    if r.returncode == 0:
        return True, (r.stdout or "").strip(), None
    stderr = (r.stderr or "").strip()
    if is_docker_absent(stderr, container):
        return False, None, None
    return False, None, f"docker inspect {container} failed: {stderr or f'exit {r.returncode}'}"


def _verify_container_identity(cid, docker_fn=None, deadline=None, expected_run=None, expected_launch=None):
    """Inspect `cid` as JSON and verify its full ID and expected run/launch label before removal.
    Returns `(present, error)`: `(False, None)` when already absent, `(True, None)` when verified."""
    run_docker = docker if docker_fn is None else docker_fn
    r, timeout_err = _docker_within(run_docker, deadline, "inspect", "--format", "{{json .}}", cid)
    if timeout_err is not None:
        return False, f"could not inspect {cid} before removal ({timeout_err})"
    if r is None:
        return False, f"docker inspect {cid} returned no result before removal"
    if r.returncode != 0:
        stderr = (r.stderr or "").strip()
        if is_docker_absent(stderr, cid):
            return False, None
        return False, f"docker inspect {cid} failed before removal: {stderr or f'exit {r.returncode}'}"
    try:
        info = json.loads((r.stdout or "").strip())
    except json.JSONDecodeError:
        return False, f"docker inspect {cid} returned unexpected output before removal"
    if not isinstance(info, dict) or (info.get("Id") or "").strip() != cid:
        return False, f"docker inspect {cid} returned mismatched container ID before removal"
    config = info.get("Config") if isinstance(info.get("Config"), dict) else {}
    labels = config.get("Labels") if isinstance(config.get("Labels"), dict) else {}
    actual_run = (labels.get(f"{LABEL}.run") or "").strip()
    actual_launch = (labels.get(f"{LABEL}.launch") or "").strip()
    if expected_launch is not None:
        if actual_launch != expected_launch:
            return False, (
                f"container {cid} has launch label {actual_launch!r}, expected {expected_launch!r}; "
                f"refusing to remove"
            )
        if expected_run is not None and actual_run and actual_run != expected_run:
            return False, (
                f"container {cid} has run label {actual_run!r}, expected {expected_run!r}; "
                f"refusing to remove"
            )
    elif expected_run is not None:
        if actual_run != expected_run:
            return False, (
                f"container {cid} has run label {actual_run!r}, expected {expected_run!r}; "
                f"refusing to remove"
            )
    return True, None


def _remove_and_confirm(target, docker_fn=None, deadline=None, expected_run=None, expected_launch=None):
    """Verify full CID (and expected run/launch labels when given), remove Docker container `target`,
    and confirm it is absent, returning an error string if verification or removal fails."""
    if not isinstance(target, str) or not FULL_CID_RE.fullmatch(target):
        return f"refusing to remove invalid container ID {target!r}"
    run_docker = docker if docker_fn is None else docker_fn
    if expected_run is not None or expected_launch is not None:
        present, verify_err = _verify_container_identity(
            target, docker_fn=run_docker, deadline=deadline,
            expected_run=expected_run, expected_launch=expected_launch,
        )
        if verify_err is not None:
            return verify_err
        if not present:
            return None
    r, timeout_err = _docker_within(run_docker, deadline, "rm", "-f", target)
    if timeout_err is not None:
        return f"could not remove {target} ({timeout_err})"
    if r is not None and r.returncode == 0:
        return None
    exists, _, err = _inspect_owner(target, docker_fn=run_docker, deadline=deadline)
    if err is not None:
        return f"could not confirm removal of {target} ({err})"
    if exists:
        detail = ((r.stderr if r is not None else "") or "").strip()
        return f"container {target} still exists after docker rm -f" + (f" ({detail})" if detail else "")
    return None


def _check_legacy_container_absent(container, name, problems, docker_fn=None, deadline=None):
    """For a legacy leftover without CID records, verify `container` is absent rather than removing by name.

    A container carrying `devnet <name>` labels may belong to another worktree using a different
    `SCARAB_DATA_DIR`, so name-based removal cannot prove ownership.
    """
    exists, owner_tag, err = _inspect_owner(container, docker_fn=docker_fn, deadline=deadline)
    if err is not None:
        problems.append(err)
    elif exists:
        problems.append(
            f"container {container} still exists (labels: {owner_tag or 'none'}); "
            f"legacy leftover cannot prove ownership across data directories"
        )


def _containers_by_label(label_filter, docker_fn=None, deadline=None):
    """Return `(cids, error)` for Docker containers carrying `label_filter`."""
    run_docker = docker if docker_fn is None else docker_fn
    r, timeout_err = _docker_within(run_docker, deadline, "ps", "-aq", "--no-trunc",
                                    "--filter", f"label={label_filter}")
    if timeout_err is not None:
        return [], timeout_err
    if r is None:
        return [], f"docker ps --filter label={label_filter} returned no result"
    if r.returncode != 0:
        detail = (r.stderr or "").strip() or f"exit {r.returncode}"
        return [], f"docker ps --filter label={label_filter} failed: {detail}"
    return [line.strip() for line in (r.stdout or "").splitlines() if line.strip()], None


def _acquire_site_locks(root, wait_seconds=0.0, action="clean e2e leftover"):
    """Acquire exclusive non-blocking flocks on all stable follower site locks outside `root`.

    When `wait_seconds > 0` (used only after stopping an interrupted run's own follower container so its
    dying `follow` process has a brief moment to close its lock), polls up to `wait_seconds` before failing.
    Returns the open file descriptors (which the caller MUST hold through deletion and close in `finally`),
    or raises `SystemExit` if any follower currently holds a site lock.
    """
    root.parent.mkdir(parents=True, exist_ok=True)
    deadline = time.monotonic() + wait_seconds
    held = []
    try:
        for site in ALL_FOLLOWERS:
            fd = os.open(site.lock_file(root), os.O_CREAT | os.O_RDWR, 0o600)
            while True:
                try:
                    fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
                    break
                except BlockingIOError:
                    if time.monotonic() >= deadline:
                        os.close(fd)
                        raise SystemExit(f"cannot {action} {root}: {site.role} is still running")
                    time.sleep(0.05)
            held.append(fd)
        return held
    except BaseException:
        for fd in held:
            os.close(fd)
        raise


def _parse_launch_file(path):
    """Extract `(site_stem, launch_id)` from `follower[-<key>].<launch_id>.launch`, or None."""
    parts = path.name.split(".")
    if len(parts) == 3 and parts[2] == "launch" and parts[1]:
        return parts[0], parts[1]
    return None


def _bounded_rm(cid, deadline):
    """Remove `cid` and confirm absence within `deadline`, returning True only if confirmed absent."""
    return _remove_and_confirm(cid, docker_fn=docker, deadline=deadline) is None


def _finalize_follower_site(root, site, launch_id, keep, timeout=FOLLOWER_TERMINATE_SECONDS):
    """Remove (unless `keep`) any launch-scoped container for `(site, launch_id)` and delete its
    bind-mounted `classes` directory ONLY while holding `site`'s outside-`root` lock and after every
    container for `launch_id` (by recorded CID and Docker launch label) is confirmed absent.

    Returns a list of unresolved cleanup records (`[]` when all containers are confirmed absent or
    when `keep` is True). If `site`'s lock is still held while `not keep`, retains `classes` and
    reports the unresolved site."""
    deadline = time.monotonic() + timeout
    removed_cids = set()
    unresolved = []
    if not keep:
        cid = follower_cid(root, site, launch_id)
        labeled_cids, err = _containers_by_label(f"{LABEL}.launch={launch_id}", deadline=deadline)
        if err is not None:
            unresolved.append({"site": site.key, "launch": launch_id, "error": err})
            return unresolved  # cannot confirm launch-scoped containers are absent: retain classes
        for target in dict.fromkeys([*([] if cid is None else [cid]), *labeled_cids]):
            rm_err = _remove_and_confirm(target, deadline=deadline, expected_launch=launch_id)
            if rm_err is not None:
                unresolved.append({"site": site.key, "launch": launch_id, "cid": target, "error": rm_err})
            else:
                removed_cids.add(target)
        if unresolved:
            return unresolved
    lock_path = site.lock_file(root)
    lock_path.parent.mkdir(parents=True, exist_ok=True)
    lock_fd = os.open(lock_path, os.O_CREAT | os.O_RDWR, 0o600)
    try:
        try:
            fcntl.flock(lock_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            if not keep:
                unresolved.append({
                    "site": site.key, "launch": launch_id,
                    "error": f"follower site lock for {site.key} is still held after termination",
                })
            return unresolved  # pending `docker create` or live `follow` still owns the site: retain classes
        cid = follower_cid(root, site, launch_id)
        labeled_cids, err = _containers_by_label(f"{LABEL}.launch={launch_id}", deadline=deadline)
        if err is not None:
            if not keep:
                unresolved.append({"site": site.key, "launch": launch_id, "error": err})
            return unresolved
        targets = list(dict.fromkeys([*([] if cid is None else [cid]), *labeled_cids]))
        if keep:
            for target in targets:
                exists, _, inspect_err = _inspect_owner(target, deadline=deadline)
                if inspect_err is not None or exists:
                    return []
        else:
            pending = [t for t in targets if t not in removed_cids or t in labeled_cids]
            for target in pending:
                rm_err = _remove_and_confirm(target, deadline=deadline, expected_launch=launch_id)
                if rm_err is not None:
                    unresolved.append({"site": site.key, "launch": launch_id, "cid": target, "error": rm_err})
            if unresolved:
                return unresolved
            if pending:
                remaining, err2 = _containers_by_label(f"{LABEL}.launch={launch_id}", deadline=deadline)
                if err2 is not None:
                    unresolved.append({"site": site.key, "launch": launch_id, "error": err2})
                    return unresolved
                if remaining:
                    for rem in remaining:
                        unresolved.append({
                            "site": site.key, "launch": launch_id, "cid": rem,
                            "error": f"container {rem} still listed for launch {launch_id} after removal",
                        })
                    return unresolved
        rm_problems = safe_rmtree_subdir(
            site.classes_dir(root, launch_id), docker_fn=docker, deadline=deadline
        )
        if rm_problems:
            return [{"site": site.key, "launch": launch_id, "error": "; ".join(rm_problems)}]
        return []
    finally:
        os.close(lock_fd)


def _terminate_follower(root, site, proc, launch_ids, timeout=FOLLOWER_TERMINATE_SECONDS):
    """Stop `proc` within one shared `timeout` deadline covering both Docker removal and child reaping.

    If the deadline expires, `proc.kill()` is still attempted with a bounded reap and any recorded CID file
    remains on disk so a subsequent retry or `down` can clean it.
    """
    deadline = time.monotonic() + timeout
    cid = (follower_cid(root, site, launch_ids[site])
           if follower_claimed(root, site, launch_ids) else None)
    if cid is not None:
        if not _bounded_rm(cid, deadline):
            proc.terminate()
    else:
        proc.terminate()
    try:
        exit_code = proc.wait(timeout=max(deadline - time.monotonic(), 0.0))
    except subprocess.TimeoutExpired:
        late_cid = (follower_cid(root, site, launch_ids[site])
                    if follower_claimed(root, site, launch_ids) else None)
        if late_cid is not None and late_cid != cid:
            _bounded_rm(late_cid, deadline)
        proc.kill()
        try:
            exit_code = proc.wait(timeout=max(deadline - time.monotonic(), 1.0))
        except subprocess.TimeoutExpired:
            exit_code = proc.poll()
    if cid is None and follower_claimed(root, site, launch_ids):
        late_cid = follower_cid(root, site, launch_ids[site])
        if late_cid is not None:
            _bounded_rm(late_cid, deadline)
    return exit_code


def _check_standalone_cids_absent(root, seen_cids, problems, docker_fn=None, deadline=None):
    """Inspect standalone follower CIDs (`follower.cid`, `follower-<key>.cid`) and interrupted standalone launch
    tokens while site locks are held.

    Standalone followers are never force-removed by e2e cleanup; if a standalone container still exists in
    Docker (even after its Python wrapper exited and released its flock) or cannot be inspected, record a
    problem so `root` and any mounted DB directories are preserved.
    """
    for site in ALL_FOLLOWERS:
        standalone_cid = recorded_cid(site.cid_file(root))
        if standalone_cid is not None and standalone_cid not in seen_cids:
            exists, _, err = _inspect_owner(standalone_cid, docker_fn=docker_fn, deadline=deadline)
            if err is not None:
                problems.append(f"could not inspect standalone {site.role} container {standalone_cid} ({err})")
            elif exists:
                problems.append(f"standalone {site.role} container {standalone_cid} still exists")
        standalone_launch = recorded_token(site.standalone_launch_record(root))
        if standalone_launch is not None:
            found, err = _containers_by_label(f"{LABEL}.launch={standalone_launch}",
                                              docker_fn=docker_fn, deadline=deadline)
            if err is not None:
                problems.append(f"could not inspect standalone {site.role} launch {standalone_launch} ({err})")
            elif any(cid not in seen_cids for cid in found):
                live = next(cid for cid in found if cid not in seen_cids)
                problems.append(f"standalone {site.role} container {live} still exists")


def _parse_cid_file(path):
    """Extract `(site_stem, launch_id)` from `follower[-<key>].<launch_id>.cid`, or None."""
    parts = path.name.split(".")
    if (len(parts) == 3 and parts[0] in _FOLLOWER_STEMS and parts[2] == "cid"
            and parts[1] != "standalone" and _TOKEN_RE.fullmatch(parts[1])):
        return parts[0], parts[1]
    return None


def _clean_current_run_containers(root, run_id, seen_cids, problems, docker_fn=None, deadline=None):
    """Remove recorded launch-scoped CIDs, `ref.cid`, and any stranded run/launch-labelled containers
    after verifying full CID format and expected run/launch labels. Returns True if at least one
    follower or run-labelled container was removed."""
    stopped_any = False
    for pool in POOLS:  # a container an image's node was being copied out of (`cluster.created_container`)
        token = recorded_token(root / f"extract-{pool}.invocation")
        if token is None:
            continue
        found, err = _containers_by_label(f"{LABEL}.invocation={token}", docker_fn=docker_fn, deadline=deadline)
        problems.extend(e for e in (err, *(_remove_and_confirm(cid, docker_fn=docker_fn, deadline=deadline)
                                           for cid in found)) if e is not None)
    for path in sorted(root.glob("follower*.*.cid")):
        parsed_cid = _parse_cid_file(path)
        if parsed_cid is None:
            continue
        _, launch_id = parsed_cid
        cid = recorded_cid(path)
        if cid is None:
            problems.append(f"malformed container ID record {path}")
            continue
        if cid not in seen_cids:
            seen_cids.add(cid)
            err = _remove_and_confirm(
                cid, docker_fn=docker_fn, deadline=deadline,
                expected_run=run_id, expected_launch=launch_id,
            )
            if err is not None:
                problems.append(err)
            else:
                stopped_any = True
    for launch_path in sorted(root.glob("follower*.*.launch")):
        parsed = _parse_launch_file(launch_path)
        if parsed is None or parsed[1] == "standalone":
            continue
        if launch_path.is_symlink() or not launch_path.is_file():
            continue
        stem, launch_id = parsed
        if stem not in _FOLLOWER_STEMS or not _TOKEN_RE.fullmatch(launch_id):
            continue
        cid_path = root / f"{stem}.{launch_id}.cid"
        if recorded_cid(cid_path) is None:
            found, err = _containers_by_label(f"{LABEL}.launch={launch_id}",
                                              docker_fn=docker_fn, deadline=deadline)
            if err is not None:
                problems.append(err)
            for cid in found:
                if cid not in seen_cids:
                    seen_cids.add(cid)
                    rm_err = _remove_and_confirm(
                        cid, docker_fn=docker_fn, deadline=deadline,
                        expected_run=run_id, expected_launch=launch_id,
                    )
                    if rm_err is not None:
                        problems.append(rm_err)
                    else:
                        stopped_any = True
    ref_cid_path = root / "ref.cid"
    if ref_cid_path.exists() or ref_cid_path.is_symlink():
        ref_cid = recorded_cid(ref_cid_path)
        if ref_cid is None:
            problems.append(f"malformed container ID record {ref_cid_path}")
        elif ref_cid not in seen_cids:
            seen_cids.add(ref_cid)
            err = _remove_and_confirm(
                ref_cid, docker_fn=docker_fn, deadline=deadline, expected_run=run_id,
            )
            if err is not None:
                problems.append(err)
    elif run_id:
        found, err = _containers_by_label(f"{LABEL}.run={run_id}", docker_fn=docker_fn, deadline=deadline)
        if err is not None:
            problems.append(err)
        for cid in found:
            if cid not in seen_cids:
                seen_cids.add(cid)
                rm_err = _remove_and_confirm(
                    cid, docker_fn=docker_fn, deadline=deadline, expected_run=run_id,
                )
                if rm_err is not None:
                    problems.append(rm_err)
                else:
                    stopped_any = True
    return stopped_any


def clean_e2e_leftover(name, root, docker_fn=None, timeout=CLEANUP_TIMEOUT_SECONDS):
    """Remove containers owned by a previous `e2e` run in `root`, then remove `root`.

    All Docker operations share a single `timeout` deadline so a stalled daemon cannot hold the per-name e2e
    lock indefinitely; if the deadline expires, `root` and all ownership records are preserved for retry.
    """
    if root.is_symlink():
        raise SystemExit(f"refusing symlinked devnet run directory: {root}")
    if not has_valid_e2e_marker(root):
        raise SystemExit(f"{root} has no valid e2e ownership marker; refusing to delete")
    deadline = time.monotonic() + timeout
    problems = []
    run_id = recorded_token(root / "e2e-run-id") or ""
    current_format = bool(run_id)
    seen_cids = set()
    stopped_own_follower = False

    if current_format:
        # Step 1 (under the per-name e2e lock, before acquiring site locks): stop containers positively
        # belonging to this interrupted run so any surviving e2e-owned `follow` child exits cleanly.
        stopped_own_follower = _clean_current_run_containers(root, run_id, seen_cids, problems,
                                                             docker_fn=docker_fn, deadline=deadline)

    # Step 2: Acquire and hold all stable outside-root site locks across final sweeps and rmtree.
    wait_budget = min(5.0, max(deadline - time.monotonic(), 0.0)) if stopped_own_follower else 0.0
    site_locks = _acquire_site_locks(root, wait_seconds=wait_budget)
    try:
        if current_format:
            # Repeat both CID and run/launch label lookups under the site locks so a container whose
            # `docker create` finished between Step 1 and lock acquisition cannot be stranded.
            _clean_current_run_containers(root, run_id, seen_cids, problems,
                                          docker_fn=docker_fn, deadline=deadline)
            _check_standalone_cids_absent(root, seen_cids, problems,
                                          docker_fn=docker_fn, deadline=deadline)
        else:
            launch_cids = sorted(root.glob("follower*.*.cid"))
            for path in launch_cids:
                parsed_cid = _parse_cid_file(path)
                if parsed_cid is None:
                    continue
                _, launch_id = parsed_cid
                cid = recorded_cid(path)
                if cid is None:
                    problems.append(f"malformed container ID record {path}")
                    continue
                if cid not in seen_cids:
                    seen_cids.add(cid)
                    err = _remove_and_confirm(
                        cid, docker_fn=docker_fn, deadline=deadline, expected_launch=launch_id,
                    )
                    if err is not None:
                        problems.append(err)
            _check_standalone_cids_absent(root, seen_cids, problems,
                                          docker_fn=docker_fn, deadline=deadline)
            ref_cid_path = root / "ref.cid"
            if ref_cid_path.exists() or ref_cid_path.is_symlink():
                ref_cid = recorded_cid(ref_cid_path)
                if ref_cid is None:
                    problems.append(f"malformed container ID record {ref_cid_path}")
                else:
                    err = _remove_and_confirm(ref_cid, docker_fn=docker_fn, deadline=deadline)
                    if err is not None:
                        problems.append(err)
            else:
                _check_legacy_container_absent(ref(name), name, problems,
                                               docker_fn=docker_fn, deadline=deadline)
            if not launch_cids and not any(site.cid_file(root).exists() for site in ALL_FOLLOWERS):
                for site in ALL_FOLLOWERS:
                    _check_legacy_container_absent(site.container(name), name, problems,
                                                   docker_fn=docker_fn, deadline=deadline)
        if not problems and root.exists():
            problems.extend(
                find_overlapping_mounts(root, docker_fn=docker if docker_fn is None else docker_fn, deadline=deadline)
            )
        if problems:
            raise SystemExit(f"cannot clean e2e leftover {root}: {'; '.join(problems)}")
        if root.exists():
            with acquire_database_leases(root):
                shutil.rmtree(root)
    finally:
        for fd in site_locks:
            os.close(fd)


def reference_evidence(name, root, container=None):
    """`summary["referenceEvidence"]`: what of the reference cluster's native evidence the run kept before its
    container was removed. The capture is best effort and cannot change the run's verdict: a capture that fails
    is reported next to the run's own failures, which it neither replaces nor adds to (#293)."""
    try:
        return (keep_native_evidence(name, root) if container is None
                else keep_native_evidence(name, root, container=container))
    except Exception as error:  # this runs in the cleanup of a failed run: the capture must not replace its failure
        return {"kept": [], "notKept": {"all": repr(error)}}


def e2e(args):
    """Era-walking cluster with one or more Scala followers from the first block and era-appropriate load.

    Each follower starts as soon as the nodes answer, so the Scala ledger tracks the reference
    through every era; during each epoch the load generator submits that era's transactions and the
    ledgers are compared at several points (see `compare_pre_conway`, `compare_once`). At each era step a thread
    of its own asks the same-point node-to-client battery of each follower's local socket and of the reference
    (`ntceras.EraBattery`)."""
    root = data_root(args.name)
    plan = follower_plan(getattr(args, "plutus_vms", None))
    sites = [site for site, _ in plan]
    keyed = len(plan) > 1
    if args.oracle and keyed:
        raise SystemExit("--oracle takes one follower; pass at most one --plutus-vm")
    if args.oracle:
        from oracle import devnet as oracle_devnet
        oracle_devnet.require_analyser(args)
    try:
        images = node_images(getattr(args, "node_image", None))
        builds = nodebuilds.e2e_builds({pool: nodebuilds.image_build(args.name, image) for pool, image in images.items()},
                                       nodebuilds.image_build(args.name, REFERENCE_IMAGE) if images
                                       else nodebuilds.DEFAULT,
                                       getattr(args, "reference_build", None))
    except ValueError as error:
        raise SystemExit(str(error))
    root.parent.mkdir(parents=True, exist_ok=True)
    lock_fd = os.open(e2e_lock_file(root), os.O_CREAT | os.O_RDWR, 0o600)
    try:
        fcntl.flock(lock_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        os.close(lock_fd)
        raise SystemExit(f"another e2e run already owns {args.name}")
    try:
        _run_e2e(args, root, plan, sites, keyed, lock_fd=lock_fd, images=images, builds=builds)
    finally:
        os.close(lock_fd)


def _run_e2e(args, root, plan, sites, keyed, lock_fd=None, images=None, builds=None):
    """The run itself. `images` ({pool: image}) are the pools that run another image's node, `builds`
    ({pool: NodeBuild}) what each pool runs."""
    images = images or {}
    asked_build = (builds or {}).get(1, nodebuilds.DEFAULT)
    nodes = {}  # the first line of each pool's `cardano-node --version`, once the reference container runs
    if root.is_symlink():
        raise SystemExit(f"refusing symlinked devnet run directory: {root}")
    if root.exists():
        if not has_valid_e2e_marker(root):
            raise SystemExit(f"{root} exists and is not an e2e leftover; run `devnet.py --name {args.name} down`")
        clean_e2e_leftover(args.name, root)  # leftovers of an earlier e2e run (including interrupted ones)
    # Claim the run directory atomically before entering cleanup scope so an invocation that loses a concurrent
    # race never touches the winner's classes, CID files, summary, or containers.
    try:
        root.mkdir(parents=True, exist_ok=False)
    except FileExistsError:
        raise SystemExit(f"{root} already exists; another run claimed this devnet name")
    # Record run identity before any Docker call so retries know this run uses CID/label ownership records
    # and never fall back to name-based removal on a same-name collision across SCARAB_DATA_DIRs.
    run_id = uuid.uuid4().hex
    (root / "e2e-run-id").write_text(run_id + "\n")
    followers = {site: None for site in sites}  # site -> its `follow` process
    launch_ids = {}  # site -> per-launch token passed to `start_follower`
    ref_id = None  # Docker container ID returned by `docker create` once this run owns the reference container
    ref_attempted = False  # True once `docker create` for the reference container has been attempted
    loader, worker, conway_load = None, None, None
    battery = None  # the node-to-client battery at each era step (`ntceras`), with the load and the comparisons
    late = []  # load threads that did not end within LOAD_JOIN_SECONDS of the request to stop
    tallies, agreement = {}, None
    summary, failures = {}, []
    # the incomplete gates (CNF-2), no failure and not a pass: the queries the Scala node does not answer yet, which the
    # battery's ratchet holds, and what the load left out, which nothing else does
    incomplete, left_out = [], []
    not_held = []  # the eras a shorter run was not held to the cases of
    state = {"last_check": 0.0}

    def tagged(site, items):
        return [f"{site.key}: {text}" for text in items] if keyed else list(items)

    def entry(site):
        return summary.setdefault("followers", {}).setdefault(site.key, {}) if keyed else summary

    try:
        tallies = {site: Comparisons(root, site) for site in sites}
        agreement = FollowerAgreement(root, sites) if keyed else None

        def nodes_up(_root):
            for site, vm in plan:
                launch_id = uuid.uuid4().hex
                launch_ids[site] = launch_id
                site.launch_record(root, launch_id).write_text("launched\n")
                followers[site] = start_follower(args.name, root, oracle=args.oracle, scala_cpus=args.scala_cpus,
                                                 consensus_mode=getattr(args, "consensus_mode", None),
                                                 reference_build=getattr(args, "reference_build", None),
                                                 local_socket=True, site=site, plutus_vm=vm, launch_id=launch_id,
                                                 run_id=run_id)

        def pools_ready(driver):
            nonlocal loader, worker, battery
            if args.no_load:
                return
            loader = eraload.EraLoad(args.name, lambda: lsq(args.name), log=lambda m: print(json.dumps(m), flush=True))
            loader.reference_node = {"node": nodes.get(1, ""), "image": images.get(1, REFERENCE_IMAGE)}
            loader.dynamic_forks = True  # the protocol walk drives the Conway versions
            # LocalTxMonitor once per era on the primary follower's local socket and the reference's (#934)
            scala_socket = str(sites[0].directory(root, "scala-sock") / "node.socket")
            loader.monitor = lambda era: eramonitor.walk(
                loader, era, scala_socket, rereads=nodebuilds.ERA_QUERIES[asked_build].rereads_later)
            loader.ready.set()
            if not args.no_compare:
                battery = ntceras.EraBattery(args.name, root, sites, loader.stop,
                                             log=lambda m: print(json.dumps(m), flush=True), build=asked_build)
                battery.thread.start()

            def compare_and_ask(era, label):
                compare_era(args.name, era, label, list(tallies.values()), agreement=agreement)
                if label == "after-batch":
                    battery.request(era)  # on the battery's own thread: the walk goes on
            compare = (lambda era, label: None) if args.no_compare else compare_and_ask

            def conway_hook():
                nonlocal conway_load
                conway_load = start_conway_load(args, root, loader)
                # the base governance rounds keep the chain's pace however long a comparison of the worker takes:
                # the protocol walk's hops from version 10 wait for their DRep delegations and committee (#451)
                loader.start_governance()
                loader.start_extended(full=False)  # script credentials, pool reward accounts, B5 refusals
            worker = threading.Thread(target=loader.run, args=(compare, conway_hook), daemon=True)
            worker.start()

        def on_tick(_tip):
            if time.monotonic() - state["last_check"] > 4:
                state["last_check"] = time.monotonic()
                for site, follower in followers.items():
                    problem = follower_problem(root, follower, site) if follower is not None else None
                    if problem:
                        raise SystemExit(problem)

        def acquire(name, path):
            nonlocal ref_id, ref_attempted
            genesis_dir = path / "genesis"
            if genesis_dir.exists():
                raise SystemExit(f"{genesis_dir} already exists; run `devnet.py down` first")
            genesis_dir.mkdir(parents=True, exist_ok=False)
            create_kwargs = {"pass_fds": (lock_fd,)} if lock_fd is not None else {}
            ref_attempted = True
            node_bin = install_node_images(name, path, images, held_lock=lock_fd) if images else None
            created = docker("create", "--label", f"{LABEL}.run={run_id}", *reference_args(name, node_bin),
                             **create_kwargs).stdout.strip()
            if created:
                ref_id = created
                (path / "ref.cid").write_text(ref_id + "\n")
            docker("start", ref_id)
            for n in POOLS:
                nodes[n] = docker("exec", ref_id, node_path(n, images), "--version").stdout.partition("\n")[0]
            print(json.dumps({"nodes": nodes}), flush=True)
            return ref_id, ""

        up_eras(args, on_nodes_up=nodes_up, on_pools_ready=pools_ready, on_tick=on_tick, acquire=acquire)
        eras = json.loads((root / "eras.json").read_text())
        config = json.loads((root / "genesis" / "configuration.yaml").read_text())
        expected = []
        for t in eras["eras"]:
            epoch = 0 if t["era"] == "byron" else config[f"Test{t['era'].capitalize()}HardForkAtEpoch"]
            if epoch != t["epoch"]:
                raise SystemExit(f"eras.json puts {t['era']} at epoch {t['epoch']}, configuration at {epoch}")
            expected.append({"era": t["era"], "epoch": epoch})
        target = args.until_epoch if args.until_epoch is not None else expected[-1]["epoch"] + CONWAY_EPOCHS
        deadline = time.monotonic() + args.timeout
        reason = "timeout"
        extended_wait = None  # when the target epoch was reached with extended stages still running
        while time.monotonic() < deadline:
            time.sleep(2)
            logs = {site: read_log(site.log(root)) for site in sites}
            erred = [site for site, (events, other) in logs.items()
                     if other or any(e["event"] == "error" for e in events)]
            if erred:
                reason = stop_reason("error", erred, keyed)
                break
            exited = [site for site in sites if followers[site].poll() is not None]
            if exited:
                reason = stop_reason("follower exited", exited, keyed)
                break
            if all(reached(events, target) for events, _ in logs.values()):
                ext = loader.ext if loader is not None else None
                # the chain is still on its way to the reference's highest version: the walk has a time of its own
                if ext is not None and ext.walk is not None and ext.walk.pending() and not ext.walk.overdue():
                    continue
                # the extended stages that apply (a protocol version reached late) get a time of their own
                if ext is not None and govextra.extended_pending(ext):
                    extended_wait = extended_wait or time.monotonic()
                    if time.monotonic() - extended_wait < EXTENDED_WAIT:
                        continue
                # let the worker finish the comparisons of the epoch before the target one
                reason = "reached"
                break
        if loader is not None:
            loader.stop.set()
        load_threads = {} if loader is None else {
            "worker": worker, "governance": loader.governance_thread, "extended": loader.ext_thread,
            "ntcEras": battery.thread if battery is not None else None}
        late = join_stopped(load_threads)
        blocked = {} if loader is None else blocked_stacks(load_threads)
        if conway_load is not None:
            conway_load.terminate()  # it submits to the node the stop below freezes
        # the followers are stopped on purpose before they are judged, so the verdict is over each one's whole log
        # (an error or an exit after the wait above counts) and its final tip is recorded (`stop_followers`)
        follower_cids = {
            site: (follower_cid(root, site, launch_ids[site]) if follower_claimed(root, site, launch_ids) else None)
            for site in sites
        }
        if args.oracle:
            from oracle import devnet as oracle_devnet
            premature = followers[SINGLE_FOLLOWER].poll()
            single_cid = follower_cids[SINGLE_FOLLOWER]
            if premature is not None:
                # The original child already exited: never call name-based removal that could hit a replacement,
                # and keep removal bounded so a stalled daemon cannot block summary persistence.
                if single_cid is not None:
                    _bounded_rm(single_cid, time.monotonic() + FOLLOWER_TERMINATE_SECONDS)
                stops = {SINGLE_FOLLOWER: {"premature": premature, "endedBy": "itself",
                                           "endedAt": "before the freeze", "finalTip": None,
                                           "exit": followers[SINGLE_FOLLOWER].wait()}}
            else:
                # the oracle removes the follower by force (`docker rm -f`) once its final tip is recorded: the
                # status of that end is not judged, the log it left is
                if single_cid is not None:
                    oracle_devnet.stop_follower(args.name, root, container=single_cid, ref_container=ref_id)
                    try:
                        exit_code = followers[SINGLE_FOLLOWER].wait(timeout=FOLLOWER_TERMINATE_SECONDS)
                    except subprocess.TimeoutExpired:
                        followers[SINGLE_FOLLOWER].kill()
                        try:
                            exit_code = followers[SINGLE_FOLLOWER].wait(timeout=1.0)
                        except subprocess.TimeoutExpired:
                            exit_code = followers[SINGLE_FOLLOWER].poll()
                else:
                    exit_code = _terminate_follower(root, SINGLE_FOLLOWER, followers[SINGLE_FOLLOWER], launch_ids)
                stops = {SINGLE_FOLLOWER: {"premature": premature, "endedBy": "oracle",
                                           "endedAt": None, "finalTip": None,
                                           "exit": exit_code}}
            stop_problems = []
        else:
            stops, stop_problems = stop_followers(args.name, root, followers, containers=follower_cids,
                                                  ref_container=ref_id)
        ended_badly = stop_failures(stops)
        judged = {}
        for site, vm in plan:
            # the follower has ended: its log is complete, and a last line without its newline is a cut one
            events, other, unterminated = read_final_log(site.log(root))
            # an end before the stop is the follower's own failure, and so is an end on the stop with another status
            # than a SIGTERM gives; a follower given a `--plutus-vm` must log that evaluator at its start, whether it
            # is the run's only follower or one of several (a run without the flag runs the node's default, unchecked)
            own, own_failures = summarize_e2e(events, other, expected, stops[site]["premature"], plutus_vm=vm)
            own_failures += ended_badly.get(site, [])
            if unterminated is not None:
                own_failures.append(f"the follower's log ends in a line without its newline: {unterminated[:200]}")
            if keyed:
                own["followerStop"] = {k: stops[site][k] for k in ("endedBy", "endedAt", "exit", "finalTip")}
                own["reachedTarget"] = reached(events, target)
            judged[site] = (own, own_failures)
        if keyed:
            summary = {"followers": {site.key: own for site, (own, _) in judged.items()}}
            failures = [text for site, (_, own_failures) in judged.items() for text in tagged(site, own_failures)]
        else:
            summary, failures = judged[SINGLE_FOLLOWER]
        failures += stop_problems
        ended = {} if loader is None else dict(loader.ended)
        # a load thread that ended early is the cause of what the run then misses (comparisons, stages): first
        failures[:0] = [ended_failure(name, why) for name, why in sorted(ended.items())]
        if late:
            failures.append(f"load threads still running {LOAD_JOIN_SECONDS} s after they were asked to stop: {late}")
        summary["blockedThreads"] = blocked
        summary["endedThreads"] = ended
        summary["stoppedBecause"] = reason
        for site in sites:
            entry(site)["cpuStarvationWarnings"] = starvation_warnings(site.log(root))
        summary["targetConwayEpoch"] = target
        if reason != "reached":
            failures.append(f"stopped without reaching Conway epoch {target}: {reason}")
        if not args.no_compare:
            for site, tally in tallies.items():
                failures += tagged(site, judge_comparisons(tally, args.min_comparisons, loader is not None))
                if loader is not None:
                    applied = [e["block"]["slot"] for e in read_log(site.log(root))[0] if e["event"] == "extended"]
                    covered = entry(site)["wholeStateEpochs"] = epoch_coverage(
                        tally, of_run(root), target if reason == "reached" else 0, max(applied, default=0))
                    failures += tagged(site, uncovered_failures(covered))
            if battery is not None:
                for site in sites:
                    failures += tagged(site, battery.failures(site))
                    incomplete += tagged(site, battery.incomplete(site))
            if agreement is not None:
                failures += agreement_failures(agreement.per_era, minimum=args.min_comparisons)
        if keyed:
            # the followers have stopped: their logs hold their final chains, ending at their recorded final tips
            summary["crossCheck"], cross_failures = followers_cross_check(root, sites, summary["followers"], agreement)
            failures += cross_failures
        if args.oracle:
            summary["oracle"], oracle_failures = oracle_devnet.run(
                args.name, root, log=lambda m: print(json.dumps(m), flush=True), ref_container=ref_id,
                analyser=getattr(args, "analyser", None))
            summary["oracle"].pop("results", None)  # the per-epoch rows are in oracle-summary.json
            failures += oracle_failures
        if loader is not None:
            from ..eraplutus import coverage_failures
            failures += coverage_failures(loader.plutus_evidence)
            try:
                loader.settle_cases()
            except Exception as e:  # the cases then stay unjudged, and are left out
                failures.append(f"the blocks that hold the load's cases could not be read: {e!r}")
            not_held, cases_left_out, decided_otherwise = judge_cases(
                loader.cases, expected, [read_log(site.log(root))[0] for site in sites], loader.tip)
            failures += decided_otherwise
            left_out += [f"the load gave up {what}" for what in loader.abandoned] + cases_left_out
            failures += eramonitor.failures(loader.monitor_evidence)
            left_out += eramonitor.incomplete(loader.monitor_evidence,
                                              [e["era"] for e in expected if e["era"] in eramonitor.ORDER])
            from ..eraauxiliary import coverage_failures as auxiliary_coverage_failures
            failures += auxiliary_coverage_failures(loader.auxiliary_evidence)
        if loader is not None and loader.ext is not None:
            extended_failures, not_applicable = govextra.extended_outcome(
                loader.ext.results, loader.ext.done, loader.ext.max_protocol, loader.stats.get("negativeUnexpected", 0))
            failures += extended_failures
            summary["extended"] = {"done": sorted(loader.ext.done), "results": loader.ext.results,
                                   "maxProtocol": loader.ext.max_protocol, "notApplicable": not_applicable,
                                   "versionChecks": protocolversions.version_check_report(
                                       loader.ext.results, loader.ext.done, loader.ext.max_protocol)}
            if loader.ext.walk is not None:
                summary["protocol"] = loader.ext.walk.summary()
                failures += protocolwalk.walk_failures(loader.ext.walk)
        elif loader is not None:
            failures.append("the extended governance stages never started")
        if loader is not None and loader.stats.get("unexpected"):
            failures.append(f"{loader.stats['unexpected']} submissions that must be rejected were accepted or "
                            f"rejected for another reason: {[e for e in loader.evidence if e['verdict'] != 'expected'][:3]}")
    except SystemExit as e:
        failures.append(str(e))
    finally:
        if loader is not None:
            loader.stop.set()
            # an exceptional exit reaches here with the threads running: end them before the containers go
            still = join_stopped({"worker": worker, "governance": loader.governance_thread,
                                  "extended": loader.ext_thread,
                                  "ntcEras": battery.thread if battery is not None else None})
            unreported = [name for name in still if name not in late]
            if unreported:
                failures.append(f"load threads still running {LOAD_JOIN_SECONDS} s after they were asked to stop: "
                                f"{unreported}")
        if conway_load is not None:
            conway_load.terminate()
        for site, proc in followers.items():
            if proc is not None and proc.poll() is None:
                _terminate_follower(root, site, proc, launch_ids)
        for site, tally in tallies.items():
            entry(site)["ledgerComparison"] = {"scope": PROJECTION_SCOPE, "perEra": tally.per_era,
                                               "mismatches": tally.mismatches,
                                               # complete same-point states but the UTxO (#433, #677)
                                               "wholeState": tally.whole}
        if battery is not None:
            for site in sites:
                entry(site)["ntcEras"] = battery.report(site)
        if keyed and "crossCheck" not in summary:
            summary["crossCheck"] = {"skipped": "the run ended before its followers were stopped and judged"}
        if loader is not None:
            summary["load"] = loader.stats
            summary["loadEvidence"] = loader.evidence
            summary["cases"] = loader.cases.report()
            summary["leftOut"] = left_out
            summary["casesNotHeld"] = not_held
            summary["casesNotJudged"] = loader.cases.not_judged()
            summary["legacyPlutus"] = loader.plutus_evidence
            summary["auxiliaryPlutus"] = loader.auxiliary_evidence
            summary["refusals"] = loader.refusal_evidence
            summary["localTxMonitor"] = loader.monitor_evidence
            # whether each expected refusal was exactly the expected failure list, or held others too
            summary["refusalMatches"] = {"mustReject": eraload.match_counts(loader.must_reject_matches),
                                         "expectRejected": eraload.match_counts(loader.negative_matches)}
        summary["nodes"] = nodes
        # each follower's stall evidence (state events, fiber dumps) stays with the run's summary
        for site in sites:
            evidence = stall_evidence(root, site) if root.exists() else None
            if evidence is not None:
                entry(site)["stallDiagnostics"] = evidence
        # the reference container and the tmpfs its logs live on go with the run: keep the native side's own
        # evidence first, before the summary is written and that container removed (the Scala nodes' containers,
        # removed higher up in this `finally` when they were still running). A run that passed keeps none; anything
        # that failed, or ended with an exception no failure recorded, keeps what can still be read.
        if (failures or sys.exc_info()[0] is not None) and ref_id is not None:
            summary["referenceEvidence"] = reference_evidence(args.name, root, container=ref_id)
        # Retain each launch-scoped `classes` directory until its launch-scoped container is confirmed
        # absent; under `--keep`, never remove containers and keep classes while a container still exists.
        # Run container finalization BEFORE publishing `e2e-summary.json` and the verdict so any
        # unresolved container removal is recorded in the summary and fails the run.
        unresolved = []
        for site in sites:
            if follower_claimed(root, site, launch_ids):
                unresolved.extend(_finalize_follower_site(root, site, launch_ids[site], keep=bool(args.keep)))
        if not args.keep:
            ref_deadline = time.monotonic() + FOLLOWER_TERMINATE_SECONDS
            if ref_id:
                err = _remove_and_confirm(ref_id, docker_fn=docker, deadline=ref_deadline)
                if err is not None:
                    unresolved.append({"cid": ref_id, "error": err})
            elif ref_attempted:
                cids, err = _containers_by_label(f"{LABEL}.run={run_id}", docker_fn=docker, deadline=ref_deadline)
                if err is not None:
                    unresolved.append({"run": run_id, "error": err})
                for cid in cids:
                    rm_err = _remove_and_confirm(cid, docker_fn=docker, deadline=ref_deadline)
                    if rm_err is not None:
                        unresolved.append({"cid": cid, "error": rm_err})
            if images and not unresolved:  # the pools' own binaries, which only that container used
                for problem in safe_rmtree_subdir(root / "node-bin", docker_fn=docker):
                    print(f"warning: {problem}", file=sys.stderr, flush=True)
        if unresolved:
            summary["unresolvedContainers"] = unresolved
            for item in unresolved:
                failures.append(f"container cleanup unresolved: {item['error']}")
        # a run that ends by an exception with nothing in `failures` has failed too: the summary must not say
        # `passed` beside a kept evidence block and a traceback (#293)
        failed = bool(failures) or sys.exc_info()[0] is not None
        summary["failures"] = failures
        # an incomplete gate is not a pass (CNF-2): the run's verdict says so, and so does `passed`
        summary["incomplete"] = incomplete + left_out
        summary["verdict"] = run_verdict(failed, summary["incomplete"])
        summary["passed"] = summary["verdict"] == "passed"
        root.mkdir(parents=True, exist_ok=True)
        (root / "e2e-summary.json").write_text(json.dumps(summary, indent=2))
        print(json.dumps(summary, indent=2))
        for site, tally in tallies.items():
            if keyed:
                print(f"{site.role}:")
            print(comparison_table(tally))
            if battery is not None:
                print(ntceras.table(battery.report(site)))
        if not_held:
            print(not_held_line(not_held), flush=True)
        if summary["verdict"] == "incomplete":
            print(f"INCOMPLETE: no failure, and not a pass: {'; '.join(incomplete + left_out)}", flush=True)
    sys.exit(exit_status(failures, left_out))
