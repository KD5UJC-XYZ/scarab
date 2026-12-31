# SPDX-License-Identifier: Apache-2.0
"""The `ntc` scenario: the Scala node's node-to-client interface against the Haskell node's.

Three comparisons on one cluster, the Scala node following it with `--local-socket`:

  1. LocalStateQuery, byte for byte: while a transaction load runs, each round asks the Scala node for
     its volatile tip, acquires the same block on the reference node and sends every query of the
     battery (`ntcqueries`) to both; the answers must be equal CBOR. Reported per query, matched / total.
  2. `cardano-cli conway query ...` against both sockets: the commands run back to back and a pair
     counts only when the tip read before and after is the same block on both nodes, so the two
     outputs describe one state. Reported per command, matched / total.
  3. Submission: a valid transaction through the Scala socket (it must reach a block), one with the
     validity flag false (it must take its collateral on both nodes), and each
     refused transaction of `ntccases` to both nodes, comparing the raw rejection and the text
     `cardano-cli transaction submit` prints. Each transaction and prefix the reference's codec refuses
     (`ntclocal.REFUSED_SUBMISSIONS`, `REFUSED_WHOLE_SUBMISSIONS` and Byron's refused forms) must end a
     connection of its own on both nodes, and each Byron payload its decoder reads
     (`ntclocal.byron_submissions`) must get the same `MsgRejectTx` from both. Under 11.2, whose nodes read a
     transaction of Dijkstra and then read it again as the ledger's era, a payment sent under Dijkstra's index to
     each node must be accepted and reach both ledgers under its id, and one Dijkstra's decoder refuses must end
     the connection on both.
  4. Local ChainSync, byte for byte: while the load runs, both sockets are followed from Origin (the
     Scala node serves its immutable store and then its volatile chain), then from the tip, and
     again from a recent block (a backlog); the whole blocks (`#6.24(bytes)` items) must be equal.
  4b. `cardano-cli latest` as a user runs it against the Scala socket (`ntccli`): `query tip` (also with
     `CARDANO_NODE_SOCKET_PATH`), protocol-parameters, utxo, era-history, slot-number, and a
     `transaction build` with a change address (the body byte-equal to the reference node's) that is signed,
     submitted through the Scala socket and must reach a block; no connection may end for another
     reason than the client finishing.
  5. LocalTxMonitor, byte for byte: bursts of chained transactions are submitted through the Scala
     socket (it forwards them to the reference node); one snapshot of each node is walked (sizes,
     measures, every transaction, membership, also under another era's tag) and, when both hold the
     same slot and transactions, every raw answer must be equal. `cardano-cli conway query
     tx-mempool info|next-tx|tx-exists` is compared as text on both sockets, AwaitAcquire must wake
     on both, and each transaction id an era's decoder refuses, and each prefix of one it fails on before the
     id ends, must end the connection on both.
"""
import calendar
import contextlib
import enum
import itertools
import json
import os
import re
import shutil
import subprocess
import sys
import time
import uuid

from cleanup import LABEL, container_labels
from .. import cborspan, ledgercompare, ntccli, ntcquery, ntcsafety
from ..ntclocal import (DIJKSTRA, Session, backlog_follow, compare_follow, first_instruction, live_follow,
                        monitor_rounds, await_wakes, decodes_dijkstra, dijkstra_refused, reads_chunked_ids, tx_id,
                        has_tx_ids, submission_prefixes, submission_answers, byron_submissions)
from ..nodebuilds import image_build
from ..refusaltext import names_constructor
from ..cluster import (create_scala_container, database_mounts, freeze_classes, freeze_classes_owned,
                       log_copy_script, node_images, owns_run_dir, remove_by_cid_or_launch, safe_rmtree_subdir, scala_container,
                       teardown_lock, up)
from ..ntccases import CLI, Builder, corpus
from ..ntcqueries import compare_round, drops_retired
from ..ntcversions import compare_versions
from ..util import ENTRY, ENV, MAGIC, QUERY_PORT, REFERENCE_IMAGE, SINGLE_FOLLOWER, USER, data_root, docker, in_ref, query, read_log, ref
import threading

WITHDRAWAL_KEY = "/work/ntc-withdrawal"
SCALA_CLI = "/opt/reference/bin/cardano-cli"
# Further LocalTxMonitor bursts allowed when no burst snapshot was bracketed with a non-empty mempool (#517).
MONITOR_EXTRA_BURSTS = 6

# `cardano-cli conway query` commands compared as text; {addr} is a funded address, {pool} a pool id, {start} a time
# a minute into the chain (one before its start is refused)
CLI_QUERIES = [
    ("protocol-parameters", "protocol-parameters"),
    ("utxo --whole-utxo", "utxo --whole-utxo"),
    ("utxo --address", "utxo --address {addr}"),
    ("utxo --tx-in", "utxo --tx-in {txin}"),
    ("stake-distribution", "stake-distribution"),
    ("stake-pools", "stake-pools"),
    # the wire answer holds no delegators (`stakePoolStateToStakePoolParams`): both nodes print `"spsDelegators": []`
    # for pools that have delegators (the genesis delegators), which is #114
    ("pool-params", "pool-params --all-stake-pools"),
    ("pool-state", "pool-state --all-stake-pools"),
    ("stake-snapshot", "stake-snapshot --all-stake-pools"),
    ("stake-address-info", "stake-address-info --address {stake}"),
    ("gov-state", "gov-state"),
    ("drep-state", "drep-state --all-dreps"),
    ("drep-stake-distribution", "drep-stake-distribution --all-dreps"),
    ("committee-state", "committee-state"),
    ("constitution", "constitution"),
    ("ratify-state", "ratify-state"),
    ("future-pparams", "future-pparams"),
    ("treasury", "treasury"),
    ("spo-stake-distribution", "spo-stake-distribution --all-spos"),
    ("era-history", "era-history"),
    ("tip", "tip"),
    ("slot-number", "slot-number {start}"),
    ("protocol-state", "protocol-state"),
    ("ledger-state", "ledger-state"),
    # `--current` asks `GetCBOR (GetPoolDistr2 {pool})`, `--next` the whole `GetCBOR DebugEpochState`, an answer
    # that on preprod is tens of megabytes (#353); the devnet's is small, so this checks the path and the output
    ("leadership-schedule --current", "leadership-schedule {leader} --current --output-json"),
    ("leadership-schedule --next", "leadership-schedule {leader} --next --output-json"),
    # the genesis parameters, the era history, the protocol state, and the tip over a second connection's local
    # ChainSync, which sends `RequestNext` with no intersection (#924)
    ("kes-period-info", "kes-period-info --op-cert-file {opcert}"),
]

# what `leadership-schedule` and `kes-period-info` read besides the socket: the Shelley genesis, pool 1's cold and
# VRF keys and its operational certificate, copied to one directory both CLI containers can write
LEADER_DIR = "/tmp/leader"
LEADER_FILES = [f"{ENV}/shelley-genesis.json", f"{ENV}/pools-keys/pool1/cold.vkey", f"{ENV}/pools-keys/pool1/vrf.skey",
                f"{ENV}/pools-keys/pool1/opcert.cert"]
LEADER_ARGUMENTS = (f"--genesis {LEADER_DIR}/shelley-genesis.json --stake-pool-verification-key-file "
                    f"{LEADER_DIR}/cold.vkey --vrf-signing-key-file {LEADER_DIR}/vrf.skey")

# The same-point raw protocol battery checks ledger-state byte-exactly. CLI output also
# participates whenever its reference-before/after bracket establishes comparable state.


def minute_in(system_start):
    """The time a minute after a genesis' `systemStart`, in the whole seconds `slot-number` takes; the genesis may
    have a fraction of one."""
    start = calendar.timegm(time.strptime(re.split("[.Z]", system_start)[0], "%Y-%m-%dT%H:%M:%S"))
    return time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(start + 60))


def incomplete_cli_comparisons(results):
    """A command needs at least one bracketed observation, and every observation must match."""
    return [name for name, row in results.items()
            if not row["total"] or row["matched"] != row["total"]]


def start_scala(args, root, launch_tokens=None, expected_launch=None, ref_target=None, scala_launch=None):
    """The Scala node following pool 1 with a node-to-client socket the host can reach; returns `(process, cid)`."""
    if not expected_launch:
        raise SystemExit(f"expected_launch is required to start ntc Scala node under {root}")
    token = scala_launch or uuid.uuid4().hex
    classes_dir = root / f"classes-{token}"
    classpath = freeze_classes_owned(
        args.name, root, expected_launch, frozen=classes_dir, freeze_fn=freeze_classes
    )
    with teardown_lock(args.name, root):
        if not owns_run_dir(root, "ref.launch", expected_launch):
            raise SystemExit(f"{root} is no longer owned by launch {expected_launch}")
        sock = root / "scala-sock"
        sock.mkdir(exist_ok=True)
        sock.chmod(0o777)
        db = root / "scala-db"
        db.mkdir(exist_ok=True)
        db.chmod(0o777)
        ports = json.loads((root / "ports.json").read_text())
    program = ["follow", "--genesis-dir", "/genesis", "--query-port", str(QUERY_PORT), "--db", "/db",
               "--local-socket", "/sock/node.socket", "--peer", f"127.0.0.1:{ports['1']}"]
    command = scala_container(args, root, classpath, "xyz.kd5ujc.scarab.node.Main", program,
                              mounts=[f"{root / 'genesis'}:/genesis:ro", *database_mounts(db), f"{sock}:/sock"],
                              name=f"{args.name}-scala", classes=classes_dir, launch_id=token, ref_target=ref_target)
    scala_cid, _ = create_scala_container(
        args, root, command, launch_id=token, expected_launch=expected_launch,
        on_enroll=(lambda t: launch_tokens.append(t)) if launch_tokens is not None else None,
        docker_fn=docker,
    )
    with (root / "follower.jsonl").open("a") as log:
        return subprocess.Popen(["docker", "start", "--attach", scala_cid], stdout=log, stderr=subprocess.STDOUT, text=True), scala_cid


def start_cli_container(args, root, launch_tokens=None, expected_launch=None):
    """A long-lived container of pool 1's image (`--node-image`, else the reference image) with the Scala socket
    mounted, to run the `cardano-cli` of the release the Scala node is compared with."""
    if not expected_launch:
        raise SystemExit(f"expected_launch is required to start ntc CLI container under {root}")
    cli_launch = uuid.uuid4().hex
    with teardown_lock(args.name, root) as lock_fd:
        if not owns_run_dir(root, "ref.launch", expected_launch):
            raise SystemExit(f"{root} is no longer owned by launch {expected_launch}")
        (root / "cli.launch").write_text(cli_launch + "\n")
        if launch_tokens is not None:
            launch_tokens.append(cli_launch)
        started = docker("run", "-d", "--name", f"{args.name}-cli", "--pull=never",
                         *container_labels("devnet", args.name), "--label", f"{LABEL}.launch={cli_launch}",
                         "--user", USER, "-v", f"{root / 'scala-sock'}:/sock", "--entrypoint", "/bin/sh",
                         node_images(getattr(args, "node_image", None)).get(1, REFERENCE_IMAGE),
                         "-c", "sleep infinity", pass_fds=(lock_fd,))
        cli_cid = (started.stdout or "").strip() if started is not None else ""
        if cli_cid:
            (root / "cli.cid").write_text(cli_cid + "\n")
        return cli_cid


def share_leader_files(args):
    """Copy the files `leadership-schedule` reads from the reference container to `LEADER_DIR` in it and in the CLI
    container, so that one command text runs against both sockets."""
    for path in LEADER_FILES:
        text = docker("exec", ref(args.name), "cat", path).stdout
        target = f"{LEADER_DIR}/{os.path.basename(path)}"
        for container in (ref(args.name), f"{args.name}-cli"):
            subprocess.run(["docker", "exec", "-i", container, "/bin/sh", "-c",
                            f"mkdir -p {LEADER_DIR} && cat > {target}"], input=text, text=True, check=True)


def cli(args, which, text, timeout=90):
    """(exit code, stdout + stderr) of `cardano-cli conway <text>` against one node's socket."""
    if which == "h":
        script = f"{CLI} {text} --testnet-magic {MAGIC} --socket-path {ENV}/socket/node1/sock"
        r = docker("exec", ref(args.name), "/bin/sh", "-c", script, check=False, timeout=timeout)
    else:
        r = docker("exec", f"{args.name}-cli", "/bin/sh", "-c",
                   f"{SCALA_CLI} conway {text} --testnet-magic {MAGIC} --socket-path /sock/node.socket",
                   check=False, timeout=timeout)
    return r.returncode, (r.stdout + r.stderr).strip()


def point_of(args, which, root):
    """The volatile tip as (slot, hash hex), through LocalStateQuery."""
    try:
        if which == "h":
            session = ntcquery.LocalStateQuery(ref(args.name), f"{ENV}/socket/node1/sock", MAGIC)
        else:
            session = ntcquery.LocalStateQuery(None, str(root / "scala-sock" / "node.socket"), MAGIC, host=True)
        with session as s:
            s.acquire()
            p = s.query_raw([3])
            return (p[0], p[1].hex()) if p else None
    except (RuntimeError, EOFError, OSError):
        return None


def wait_following(args, root, scala, seconds=180):
    log = root / "follower.jsonl"
    deadline = time.monotonic() + seconds
    sock = root / "scala-sock" / "node.socket"
    while time.monotonic() < deadline:
        events, _ = read_log(log)
        if sock.exists() and sum(1 for e in events if e["event"] == "extended") >= 5:
            return
        if scala.poll() is not None:
            raise SystemExit(f"the Scala node exited with {scala.returncode}; see {log}")
        time.sleep(1)
    raise SystemExit("the Scala node did not follow the chain within the time limit")


def settle(args, root, seconds=90):
    """Wait until both nodes have the same tip."""
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        h, s = point_of(args, "h", root), point_of(args, "s", root)
        if h and s and h == s:
            return h
        time.sleep(0.5)
    return None


def query_rounds(args, root, stats, until, every, ledger_states=None, switched=None):
    """Same-point rounds (`compare_round`) until `until`, counted per query in `stats`; `switched`, when given,
    collects each point the reference refused as not on its chain, the ones a later point made up for too."""
    rounds = 0
    while time.monotonic() < until:
        try:
            point, results = compare_round(args.name, f"{ENV}/socket/node1/sock",
                                           str(root / "scala-sock" / "node.socket"), dump_dir=root,
                                           ledger_states=ledger_states, switched=switched,
                                           retired=drops_retired(args.reference_build))
        except (RuntimeError, EOFError, OSError) as e:
            print(json.dumps({"round": "failed", "error": str(e)[:200]}), flush=True)
            time.sleep(1)
            continue
        rounds += 1
        # a round whose sessions were not acquired has no point, and counts its one row as not matched
        slot = point[0] if point else None
        for label, implemented, matched, n_ref, n_scala in results:
            row = stats.setdefault(label, {"implemented": implemented, "matched": 0, "total": 0, "lastDiff": None})
            row["total"] += 1
            if matched:
                row["matched"] += 1
            else:
                row["lastDiff"] = {"slot": slot, "referenceBytes": n_ref, "scalaBytes": n_scala}
        print(json.dumps({"round": rounds, "slot": slot, "matched": sum(1 for r in results if r[2]),
                          "queries": len(results)}), flush=True)
        for label, implemented, matched, n_ref, n_scala in results:
            if implemented and not matched:
                print(json.dumps({"differs": label, "slot": slot, "referenceBytes": n_ref,
                                  "scalaBytes": n_scala}), flush=True)
        time.sleep(every)
    return rounds


def cli_comparison(args, root, subjects, attempts=20, patience=120):
    """Run each command against both sockets until a pair is bracketed by identical tips. A pair that failed alike
    compared nothing and is run again for `patience` seconds, more than two of the devnet's epochs: the next epoch's
    leadership schedule, for one, is past the horizon until the tip is close enough to it. Two failures that differ
    are a difference at once."""
    out = {}
    for label, text in subjects:
        record = {"matched": 0, "total": 0, "unbracketed": 0}
        outcome, deadline = None, time.monotonic() + patience
        while record["unbracketed"] < attempts and (outcome is None or time.monotonic() < deadline):
            before = (point_of(args, "h", root), point_of(args, "s", root))
            h, s = cli(args, "h", text), cli(args, "s", text)
            after = (point_of(args, "h", root), point_of(args, "s", root))
            if not (before[0] and before[0] == before[1] == after[0] == after[1]):
                record["unbracketed"] += 1
                continue
            outcome = (h, s)
            if h[0] == 0 or h != s:
                break
            record["failedAlike"] = record.get("failedAlike", 0) + 1
        if outcome is not None:
            record["total"] = 1
            # a command that failed compared nothing, however alike the two failures are
            record["matched"] = int(outcome[0] == outcome[1] and outcome[0][0] == 0)
            if not record["matched"]:
                record["exitCodes"] = {"reference": outcome[0][0], "scala": outcome[1][0]}
                record["equalTexts"] = outcome[0][1] == outcome[1][1]
                record["reference"] = outcome[0][1][:400]
                record["scala"] = outcome[1][1][:400]
        out[label] = record
        print(json.dumps({"cli": label, **{k: v for k, v in record.items() if k in ("matched", "total", "unbracketed", "failedAlike")}}),
              flush=True)
    return out


def submit_cli(args, which, tx):
    """Submit the same signed bytes that a local cardano-cli user would submit on this socket."""
    container = ref(args.name) if which == "h" else f"{args.name}-cli"
    text = json.dumps({"type": "Tx ConwayEra", "description": "", "cborHex": tx.hex()})
    ntccli.put(container, "/tmp/tx.json", text)
    return cli(args, which, "transaction submit --tx-file /tmp/tx.json")


def rendered(text):
    """The error line `cardano-cli` prints (without its call stack)."""
    return next((l for l in text.splitlines() if l.startswith("Error:")), text.splitlines()[0] if text else "")


def reasons(args, root, tx):
    """The raw rejection of each node for one transaction, over LocalTxSubmission."""
    got = {}
    for which in ("h", "s"):
        try:
            if which == "h":
                session = ntcquery.LocalStateQuery(ref(args.name), f"{ENV}/socket/node1/sock", MAGIC)
            else:
                session = ntcquery.LocalStateQuery(None, str(root / "scala-sock" / "node.socket"), MAGIC, host=True)
            with session as s:
                got[which] = s.submit(tx)
        except (RuntimeError, EOFError, OSError) as e:
            got[which] = f"ERR {e}".encode()
    return got


def failures(reason):
    """The byte spans of the failures of a rejection `[[era, [failure, ...]]]`, in order (None if it is not one)."""
    try:
        outer = cborspan.children(reason, 0)
        era_and_failures = cborspan.children(reason, outer[0][0])
        return [reason[a:b] for a, b in cborspan.children(reason, era_and_failures[1][0])]
    except (cborspan.Malformed, IndexError, TypeError):
        return None


def first_failure(reason):
    """The bytes of the first failure of a rejection (None if it is not one)."""
    listed = failures(reason)
    return listed[0] if listed else None


def bracketed(before, after):
    """Both nodes held the same tip before and after the submissions: each judged the transaction at the
    slot after that tip (`MempoolState`; the reference's `tickLedgerState`, ouroboros-consensus 82ecba32
    Mempool/Impl/Common.hs), so a refusal that names the
    current slot (`OutsideValidityIntervalUTxO`) carries the same slot from both."""
    return before[0] is not None and before[0] == before[1] == after[0] == after[1]


class Refusal(enum.Enum):
    """How one refusal compares with the reference's."""
    EXACT = "exact"  # raw bytes and text equal
    DIFFERS = "differs"
    TRACKED_DIVERGENCE = "trackedDivergence"  # the case's `Divergence`, exactly as declared
    DIVERGENCE_RESOLVED = "divergenceResolved"  # declared divergent, but the refusals are now equal
    UNBRACKETED = "unbracketed"  # no submission with one tip on both nodes: nothing compared

    @property
    def passes(self):
        return self in (Refusal.EXACT, Refusal.TRACKED_DIVERGENCE)


def judge_refusal(case, raw, text):
    """The comparison of one case from the raw rejections and the `cardano-cli` texts of a bracketed
    submission. Pure. A case without a `Divergence` must be equal in raw bytes and text; a divergent one must
    have equal first failures, exactly the failure counts it declares and unequal whole refusals."""
    ref_failures, scala_failures = failures(raw["h"]), failures(raw["s"])
    raw_equal = raw["h"] == raw["s"]
    text_equal = rendered(text["h"]) == rendered(text["s"])
    row = {"rawEqual": raw_equal, "textEqual": text_equal,
           "referenceFailures": None if ref_failures is None else len(ref_failures),
           "scalaFailures": None if scala_failures is None else len(scala_failures)}
    d = case.divergence
    if d is None:
        outcome = Refusal.EXACT if raw_equal and text_equal else Refusal.DIFFERS
    elif raw_equal and text_equal:
        outcome = Refusal.DIVERGENCE_RESOLVED
    else:
        first_equal = ref_failures is not None and scala_failures is not None and bool(ref_failures) \
            and bool(scala_failures) and ref_failures[0] == scala_failures[0]
        first_text_equal = rendered(text["h"]).split(" :| ")[0] == rendered(text["s"]).split(" :| ")[0]
        counts = (row["referenceFailures"], row["scalaFailures"]) == (d.reference_failures, d.scala_failures)
        outcome = Refusal.TRACKED_DIVERGENCE if first_equal and first_text_equal and counts else Refusal.DIFFERS
        row.update({"issue": d.issue, "firstFailureEqual": first_equal,
                    "firstTextEqual": first_text_equal, "declaredFailures": [d.reference_failures, d.scala_failures]})
    return outcome, row


def submissions(args, root, attempts=20):
    """Each refused case through both sockets, raw (LocalTxSubmission) and as text (`cardano-cli`), repeated
    until one round of the four submissions is bracketed by one tip on both nodes. Returns (Refusal, row) per
    case; the row is the JSON evidence, with the outcome's value."""
    cases = corpus(args.name, f"{ENV}/socket/node1/sock", args.reference_build)
    results = []
    for case in cases:
        unbracketed, raw, text = 0, None, None
        for _ in range(attempts):
            before = (point_of(args, "h", root), point_of(args, "s", root))
            got = reasons(args, root, case.tx)
            printed = {w: submit_cli(args, w, case.tx) for w in ("h", "s")}
            after = (point_of(args, "h", root), point_of(args, "s", root))
            if bracketed(before, after):
                raw, text = got, {w: printed[w][1] for w in ("h", "s")}
                break
            unbracketed += 1
        if raw is None:
            outcome, row = Refusal.UNBRACKETED, {"rawEqual": False, "textEqual": False}
            named = False
        else:
            outcome, row = judge_refusal(case, raw, text)
            named = names_constructor(text["h"], case.ledger_rule)
        row = {"case": case.label, "rule": case.ledger_rule, "outcome": outcome.value, "passes": outcome.passes,
               "referenceNamesRule": named, "unbracketed": unbracketed, **row}
        if raw is not None and case.label.startswith(("withdrawal-network", "script-integrity")):
            row["referenceRaw"] = raw["h"].hex()  # kept as a test vector of the failure encoding
        if raw is not None and outcome is not Refusal.EXACT:
            row["reference"] = rendered(text["h"])[:500]
            row["scala"] = rendered(text["s"])[:500]
        results.append((outcome, row))
        print(json.dumps(row), flush=True)
    return results


def submission_summary(results):
    """The headline of the refusal comparison from (Refusal, row) pairs: how many cases are exactly equal, and
    every case compared under a tracked divergence (by its first failure) with its issue."""
    rows = [row for _, row in results]
    return {"cases": len(results),
            "exact": sum(outcome is Refusal.EXACT for outcome, _ in results),
            "rawEqual": sum(r["rawEqual"] for r in rows),
            "textEqual": sum(r["textEqual"] for r in rows),
            "referenceNamedTheRule": sum(r["referenceNamesRule"] for r in rows),
            "trackedDivergences": [{k: row.get(k) for k in ("case", "issue", "referenceFailures", "scalaFailures")}
                                   for outcome, row in results if outcome is Refusal.TRACKED_DIVERGENCE],
            "differences": [row for outcome, row in results if not outcome.passes]}


def valid_submission(args, root):
    """A valid transaction through the Scala socket: it must be accepted and reach a block. The
    wallets the load used may have transactions in flight, so a refusal for spent inputs tries
    the next wallet."""
    from ..ntccases import Builder
    b = Builder(args.name, f"{ENV}/socket/node1/sock")
    target = b.sh(f"{CLI} address build --payment-verification-key-file {ENV}/utxo-keys/utxo1/utxo.vkey "
                  f"--testnet-magic {MAGIC}")
    result = {}
    for number in (3, 2, 1):
        w = b.wallet(number)
        tx = b.tx(w, outs=[(target, 12345678), (w["addr"], w["lovelace"] - 200000 - 12345678)])
        txid = in_ref(args.name, f"{CLI} transaction txid --tx-file /work/case{b.n}.signed --output-text").stdout.strip()
        code, output = submit_cli(args, "s", tx)
        accepted = code == 0
        included = False
        deadline = time.monotonic() + 60
        while accepted and time.monotonic() < deadline:
            utxo = in_ref(args.name, f"{CLI} query utxo --tx-in {txid}#0 --testnet-magic {MAGIC} "
                                     f"--socket-path {ENV}/socket/node1/sock --output-json").stdout
            if json.loads(utxo):
                included = True
                break
            time.sleep(1)
        result = {"txid": txid, "wallet": number, "acceptedByScala": accepted, "reachedABlock": included,
                  "output": output[:300]}
        if accepted:
            break
        result["referenceHolds"] = cli(args, "h", f"query utxo --tx-in {w['txin']} --output-json")[1][:200]
        result["scalaHolds"] = cli(args, "s", f"query utxo --tx-in {w['txin']} --output-json")[1][:200]
        result["tips"] = {"reference": point_of(args, "h", root), "scala": point_of(args, "s", root)}
        print(json.dumps({"validSubmissionRetry": result}), flush=True)
    return result


def require_dijkstra_reference(args):
    """SystemExit when the Scala node is to be sent transactions of Dijkstra (`decodes_dijkstra`) and pool 1, whose
    answers are the reference, does not run the cardano-node of `--reference-build`."""
    if not decodes_dijkstra(args.reference_build):
        return
    image = node_images(getattr(args, "node_image", None)).get(1, REFERENCE_IMAGE)
    build = image_build(args.name, image).value
    if build != args.reference_build:
        raise SystemExit(f"pool 1 runs a cardano-node of {build} and the Scala node mirrors {args.reference_build}: ntc "
                         f"compares the two, so give --node-image of a cardano-node {args.reference_build}")


ACCEPTED = b"\x81\x01"  # `MsgAcceptTx`, as the reference writes it


def dijkstra_submission(openers, txs, holds, seconds=90):
    """A payment that Dijkstra's and Conway's decoders both read, sent under Dijkstra's index to each node, one of its
    own to each (`txs`), so that neither node has met the transaction before. Each has to answer it with `MsgAcceptTx`
    on a connection of `openers`, and in one round of queries within `seconds` both ledgers have to hold both outputs,
    under the ids of the bodies (`holds(node, output, timeout)`). `openers`, `txs` and the result go by node, "h" and "s"."""
    result = {}
    for which, opener in openers.items():
        row = result[which] = {"txid": tx_id_of(txs[which]), "accepted": False, "heldBy": []}
        try:
            with opener() as session:
                refusal = session.submit(txs[which], era_index=DIJKSTRA)
                row["reply"] = session.last_raw.hex()
                row["accepted"] = refusal is None and session.last_raw == ACCEPTED
        except (RuntimeError, EOFError, OSError, AssertionError) as error:
            row["error"] = repr(error)
    deadline = time.monotonic() + seconds
    accepted = [row for row in result.values() if row["accepted"]]
    # every round asks both ledgers for both outputs again: a block may be rolled back between two rounds
    while accepted and time.monotonic() < deadline:
        for row in accepted:
            row["heldBy"] = []
            for node in "hs":
                try:
                    if holds(node, f"{row['txid']}#0", max(deadline - time.monotonic(), 0.001)):
                        row["heldBy"].append(node)
                except subprocess.TimeoutExpired:
                    row["unanswered"] = sorted({*row.get("unanswered", []), node})
        if all(row["heldBy"] == ["h", "s"] for row in accepted):
            break
        time.sleep(max(min(1, deadline - time.monotonic()), 0))
    return result


def holds_output(args, which, txin, timeout):
    """Whether the ledger of the node `which` has the output `txin`; a query that fails is no."""
    status, text = cli(args, which, f"query utxo --tx-in {txin} --output-json", timeout=timeout)
    try:
        return status == 0 and txin in json.loads(text)
    except ValueError:
        return False


def dijkstra_failures(result):
    """Failures of a `dijkstra_submission`: a node that was sent none or did not accept its own, a ledger without one,
    or one transaction for both nodes."""
    failures = []
    for which, node in (("h", "the reference"), ("s", "the Scala node")):
        row = result.get(which)
        if row is None or not (row["accepted"] and row["heldBy"] == ["h", "s"]):
            failures.append(f"a payment sent as Dijkstra's to {node} was not accepted and held by both ledgers: {row}")
    if len({row["txid"] for row in result.values()}) != len(result):
        failures.append(f"both nodes were sent the same payment as Dijkstra's: {result}")
    return failures


def fund_submission_inputs(args):
    """Fund the private outputs before the load starts. The load and the monitor never select these addresses."""
    b = Builder(args.name, ntccli.REFERENCE_SOCKET)
    source = b.wallet(1)
    amount = 20_000_000
    wallets = {}
    dijkstra = ("dijkstra-h", "dijkstra-s") if decodes_dijkstra(args.reference_build) else ()
    for role in ("spend", "collateral", "payer", *dijkstra):
        key = f"/work/ntc-{role}"
        b.sh(f"{CLI} address key-gen --verification-key-file {key}.vkey --signing-key-file {key}.skey")
        addr = b.sh(f"{CLI} address build --payment-verification-key-file {key}.vkey --testnet-magic {MAGIC}")
        wallets[role] = {"addr": addr, "skey": f"{key}.skey", "lovelace": amount}
    # A peer first applies the transaction with its flag true. A zero withdrawal must therefore be the full
    # reward balance, and its account vote-delegated. This account has no stake delegation and earns no rewards.
    b.sh(f"{CLI} stake-address key-gen --verification-key-file {WITHDRAWAL_KEY}.vkey "
         f"--signing-key-file {WITHDRAWAL_KEY}.skey")
    deposit = query(args.name, "protocol-parameters")["stakeAddressDeposit"]
    cert = b.cert(f"stake-address registration-and-vote-delegation-certificate "
                  f"--stake-verification-key-file {WITHDRAWAL_KEY}.vkey --always-abstain --key-reg-deposit-amt {deposit}")
    fee = 200_000
    outputs = [(wallet["addr"], amount) for wallet in wallets.values()]
    outputs.append((source["addr"], source["lovelace"] - deposit - fee - amount * len(wallets)))
    tx = b.tx(source, fee=fee, outs=outputs, extra=cert, sign=[source["skey"], f"{WITHDRAWAL_KEY}.skey"])
    txid = tx_id_of(tx)
    code, output = submit_cli(args, "h", tx)
    if code:
        raise SystemExit(f"could not fund the ntc submission inputs: {output}")
    for index, wallet in enumerate(wallets.values()):
        wallet["txin"] = f"{txid}#{index}"
    inputs = {wallet["txin"] for wallet in wallets.values()}
    query_inputs = " ".join(f"--tx-in {txin}" for txin in sorted(inputs))
    deadline = time.monotonic() + 60
    while time.monotonic() < deadline:
        if inputs == query(args.name, f"utxo {query_inputs} --output-json").keys():
            return wallets
        time.sleep(1)
    raise SystemExit(f"the reference chain did not confirm the ntc funding transaction {txid}")


def collateral_effects(held, spend, collateral, returned):
    """The invalid transaction took its collateral and retained its ordinary input on both ledgers."""
    snapshots = (held["h"], held["s"])
    return {"collateralTaken": all(collateral not in ins and returned in ins for ins in snapshots),
            "spendKept": all(spend in ins for ins in snapshots)}


def flagged_submission(args, spend, collateral):
    """Submit only through Scarab. Both ledgers must show this transaction took collateral and kept its spend."""
    from ..ntccases import FAILS, script_tx
    b = Builder(args.name, ntccli.REFERENCE_SOCKET)
    tx, collateral_in = script_tx(b, spend, collateral, FAILS, invalid=True, withdrawal_key=WITHDRAWAL_KEY)
    txid = tx_id_of(tx)
    # script_tx has two regular outputs; only an included invalid transaction creates the collateral return at #2.
    returned = f"{txid}#2"
    code, output = submit_cli(args, "s", tx)
    result = {"txid": txid, "spend": spend["txin"], "collateral": collateral_in, "collateralReturn": returned,
              "acceptedByScala": code == 0, "output": output, "collateralTaken": False, "spendKept": False}
    deadline = time.monotonic() + 90
    command = f"query utxo --tx-in {collateral_in} --tx-in {returned} --tx-in {spend['txin']} --output-json"
    while code == 0 and time.monotonic() < deadline:
        held = {}
        try:
            for which in ("h", "s"):
                status, text = cli(args, which, command)
                if status:
                    raise ValueError(f"exit {status}: {text}")
                utxo = json.loads(text)
                if not isinstance(utxo, dict):
                    raise ValueError("expected a UTxO JSON object")
                held[which] = sorted(utxo)
        except (ValueError, OSError, subprocess.SubprocessError) as error:
            result["queryError"] = {"node": which, "error": str(error)}
            break
        result["observedInputs"] = held
        result.update(collateral_effects(held, spend["txin"], collateral_in, returned))
        if result["collateralTaken"] and result["spendKept"]:
            return result
        time.sleep(1)
    # The reference producer logs to a file inside the cardano-testnet container, not to Docker stdout.
    try:
        log = in_ref(args.name, log_copy_script(f"{ENV}/logs/node1/stdout.log"), check=False)
        if log.returncode == 0:
            (data_root(args.name) / "reference-node1.log").write_text(log.stdout)
        else:
            result["referenceLogError"] = log.stderr.strip()
    except (OSError, subprocess.SubprocessError) as error:
        result["referenceLogError"] = str(error)
    # The forwarding verdict is final. A direct submission now distinguishes a refusal at the reference tip
    # from a transaction it could accept, without helping a successful run reach its block.
    try:
        ref_code, ref_output = submit_cli(args, "h", tx)
        result["referenceAfterFailure"] = {"exit": ref_code, "output": ref_output}
    except (OSError, subprocess.SubprocessError) as error:
        result["referenceAfterFailure"] = {"error": str(error)}
    return result


def open_h(args):
    return Session(ref(args.name), f"{ENV}/socket/node1/sock", MAGIC)


def open_s(root):
    return Session(None, str(root / "scala-sock" / "node.socket"), MAGIC, host=True)


def chain_sync_comparison(args, root, out):
    """Local ChainSync on both sockets: from Origin (the Scala node reads its immutable store, then its
    volatile chain), from the tip as it moves, and from a recent block (served as a backlog)."""
    def opener_h():
        return open_h(args)

    def opener_s():
        return open_s(root)

    try:
        # no FindIntersect first, as `query kes-period-info` asks for the tip (#924)
        out["noIntersection"] = {"reference": first_instruction(opener_h), "scala": first_instruction(opener_s)}
        out["fromOrigin"] = compare_follow(opener_h, opener_s, None, args.chain_sync_blocks, 150)
        live = live_follow(lambda: point_of(args, "s", root),
                           lambda tip: compare_follow(opener_h, opener_s, (tip[0], bytes.fromhex(tip[1])), 12, 150))
        if live:
            out["live"] = live
        if "live" in out:
            backlog = backlog_follow(out["live"]["points"],
                                     lambda point: compare_follow(opener_h, opener_s, point, 4, 60))
            if backlog:
                out["backlog"] = backlog
    except Exception as e:  # noqa: BLE001 - reported as a failure of the scenario
        out["error"] = repr(e)
    for key in ("fromOrigin", "live", "backlog"):
        if key in out:
            out[key].pop("points", None)
    print(json.dumps({"chainSync": out}), flush=True)


def mempool_chain(builder, wallet_number, count, start=None):
    """`count` chained transactions of one wallet: each spends the output of the one before it, so all of
    them are valid in one mempool. `start` (txin, lovelace) continues an earlier chain of the wallet."""
    return chain_from(builder, wallet_number, count, start)[0]


def chain_from(builder, wallet_number, count, start=None):
    """`mempool_chain` and the (txin, lovelace) of its last output, from which a later chain continues."""
    from ..ntclocal import raw_tx_id
    w = builder.wallet(wallet_number)
    txin, lovelace = start or (w["txin"], w["lovelace"])
    txs = []
    for _ in range(count):
        tx = builder.tx({**w, "txin": txin, "lovelace": lovelace}, fee=200000)
        txs.append(tx)
        txin, lovelace = f"{raw_tx_id(tx).hex()}#0", lovelace - 200000
    return txs, (txin, lovelace)


def extra_bursts(builder, chains, count, sampled):
    """Further bursts while `sampled()` is false, that is while no `cardano-cli` snapshot was bracketed with a
    non-empty mempool: a block can empty both pools before a snapshot runs (#517). Each continues a wallet's
    chain in `chains` (wallet -> (txs, end)); at most MONITOR_EXTRA_BURSTS."""
    for extra in range(MONITOR_EXTRA_BURSTS):
        if sampled():
            return
        wallet = extra % 3 + 1
        chains[wallet] = chain_from(builder, wallet, count, start=chains[wallet][1])
        yield chains[wallet][0]


def cli_script(args, which, commands):
    """The `(exit code, output)` of several `cardano-cli conway` commands run in one `docker exec` against one
    socket."""
    if which == "h":
        calls = [f"{CLI} {c} --testnet-magic {MAGIC} --socket-path {ENV}/socket/node1/sock 2>&1" for c in commands]
        container = ref(args.name)
    else:
        calls = [f"{SCALA_CLI} conway {c} --testnet-magic {MAGIC} --socket-path /sock/node.socket 2>&1" for c in commands]
        container = f"{args.name}-cli"
    script = "; ".join(f'{call}; echo "@@@$?@@@"' for call in calls)
    r = docker("exec", container, "/bin/sh", "-c", script, check=False, timeout=120)
    return cli_answers(r.stdout)


def cli_answers(text):
    """The `(exit code, output)` pairs of `cli_script`'s output: each command's output, then its code between marks."""
    parts = text.split("@@@")
    return [(int(code), output.strip()) for output, code in zip(parts[::2], parts[1::2])]


def cli_mempool(args, ident):
    """`cardano-cli conway query tx-mempool info | next-tx | tx-exists` on both sockets, run at the same
    time (one `docker exec` each): counted when `info` is the same on both before and after, so the
    mempool did not change in between, and then every output must be equal. Two commands that fail alike are no
    answer, and never equal."""
    labels = ["info", "next-tx", "tx-exists held", "tx-exists absent", "info after"]
    commands = ["query tx-mempool info", "query tx-mempool next-tx", f"query tx-mempool tx-exists {ident}",
                f"query tx-mempool tx-exists {'0' * 64}", "query tx-mempool info"]
    outputs = {}
    threads = [threading.Thread(target=lambda w=w: outputs.__setitem__(w, cli_script(args, w, commands))) for w in "hs"]
    for t in threads:
        t.start()
    for t in threads:
        t.join()
    h, s = outputs["h"], outputs["s"]
    complete = len(h) == len(s) == len(commands)

    def equal(i):
        return h[i][0] == 0 and h[i] == s[i]
    bracketed = complete and equal(0) and equal(len(commands) - 1) and h[0] == h[-1]
    return {"bracketed": bracketed, "nonEmpty": complete and equal(0) and '"numberOfTxs": 0' not in h[0][1],
            "equal": {label: equal(i) for i, label in enumerate(labels)} if complete else {},
            "exitCodes": {"h": [code for code, _ in h], "s": [code for code, _ in s]},
            "answers": {label: [h[i][1][:160], s[i][1][:160]] for i, label in enumerate(labels)} if complete
            else {"h": h, "s": s}}


def monitor_comparison(args, root, out):
    """LocalTxMonitor on both sockets: empty mempools, then bursts of chained transactions submitted
    through the Scala socket (it forwards them to the reference node)."""
    builder = Builder(args.name, f"{ENV}/socket/node1/sock")
    chains = {n: chain_from(builder, n, args.monitor_burst) for n in (1, 2, 3)}
    bursts = [chains[n][0] for n in (1, 2, 3)]
    stats = {"rounds": 0, "comparable": 0, "nonEmpty": 0, "differences": [], "maxTxs": 0}
    clis = []
    chunked = reads_chunked_ids(args.reference_build)

    extra = extra_bursts(builder, chains, args.monitor_burst,
                         lambda: any(c.get("bracketed") and c.get("nonEmpty") for c in clis))
    with open_h(args) as h, open_s(root) as s:
        monitor_rounds(h, s, time.monotonic() + 4, stats=stats, reads_chunked=chunked)
        out["quiet"] = {"comparable": stats["comparable"], "rounds": stats["rounds"]}
        clis.append({"state": "quiet", **cli_mempool(args, "0" * 64)})
        for number, burst in enumerate(itertools.chain(bursts, extra), 1):
            with open_s(root) as submitter:
                refused = [r for r in (submitter.submit(tx) for tx in burst) if r is not None]
            ids = [tx_id_of(tx) for tx in burst]
            before = stats["nonEmpty"]
            deadline = time.monotonic() + 30
            # The transactions reach the reference node by TxSubmission2, which it paces itself (it pulls
            # them a request at a time, a fraction of a second behind the Scala node): the cardano-cli
            # queries start only once the monitor sees the whole burst in the reference node, so that
            # `info` before and after can agree. They run while the monitor keeps polling; a block may
            # still empty the pools first.
            submitted = time.monotonic()
            monitor_rounds(h, s, submitted + 10, stats=stats, reads_chunked=chunked,
                           stop=lambda: stats["last"][0] == len(burst))
            settle = time.monotonic() - submitted
            attempt = {}
            cli_thread = threading.Thread(target=lambda: attempt.update(cli_mempool(args, ids[0])))
            cli_thread.start()
            monitor_rounds(h, s, deadline, stats=stats, reads_chunked=chunked,
                           stop=lambda: stats["nonEmpty"] > before + 2 and stats["last"] == (0, 0))
            cli_thread.join()
            clis.append({"state": f"burst {number}", "secondsToFill": round(settle, 2), **attempt})
            print(json.dumps({"monitorBurst": number, "refused": len(refused), "rounds": stats["rounds"],
                              "comparable": stats["comparable"], "nonEmpty": stats["nonEmpty"]}), flush=True)
    out.update({"rounds": stats["rounds"], "comparable": stats["comparable"], "nonEmpty": stats["nonEmpty"],
                "heldFound": stats.get("heldFound", {}),
                "maxTxs": stats["maxTxs"], "differences": stats["differences"][:5], "cli": clis})
    # AwaitAcquire: after one acquire, both wait; a transaction through the Scala socket changes both pools
    extra = mempool_chain(builder, 1, 1)
    with open_h(args) as h2, open_s(root) as s2:
        def trigger():
            time.sleep(1)
            with open_s(root) as submitter:
                submitter.submit(extra[0])
        first, answers = await_wakes(h2, s2, trigger)
    out["awaitAcquire"] = {"slotsHeld": list(first), "answers": {k: v for k, v in answers.items()}}
    # transaction ids each era's decoder refuses, each on a connection of its own (#924)
    out["hasTxIds"], out["hasTxFailures"] = has_tx_ids(
        lambda: bounded(open_h(args)), lambda: bounded(open_s(root)), reads_chunked=chunked)
    print(json.dumps({"monitor": out}, default=str), flush=True)


def bounded(session, seconds=30):
    """`session` with a deadline: a node that neither answers nor closes fails the probe, not the run."""
    session.deadline = seconds
    return session


def tx_id_of(tx):
    from ..ntclocal import raw_tx_id
    return raw_tx_id(tx).hex()


def ntc(args):
    require_dijkstra_reference(args)
    root = data_root(args.name)
    ref_launch = uuid.uuid4().hex
    ref_cid = ""
    scala, scala_cid, scala_launch, cli_cid, loaders, launch_tokens = None, "", "", "", [], []
    failures, summary = [], {}
    completed = False
    try:
        ref_cid = up(args, launch_id=ref_launch) or ""
        scala_launch = uuid.uuid4().hex
        scala, scala_cid = start_scala(
            args, root, launch_tokens=launch_tokens,
            expected_launch=ref_launch, ref_target=ref_cid or None, scala_launch=scala_launch,
        )
        cli_cid = start_cli_container(
            args, root,
            launch_tokens=launch_tokens,
            expected_launch=ref_launch,
        )
        wait_following(args, root, scala)
        submission_inputs = fund_submission_inputs(args)
        for command in (["load", "--seed", str(args.seed), "--interval", "0.2"], ["govload"]):
            log = root / f"{command[0]}.log"
            loaders.append(subprocess.Popen([sys.executable, str(ENTRY), "--name", args.name, *command],
                                            stdout=log.open("w"), stderr=subprocess.STDOUT))
        stats, ledger_states, switched = {}, {}, []
        started = time.monotonic()
        # let the load build some state (stake, pools, DReps, proposals) before the first round
        time.sleep(args.warmup)
        chain_sync = {}
        follower_thread = threading.Thread(target=chain_sync_comparison, args=(args, root, chain_sync))
        follower_thread.start()
        rounds = query_rounds(args, root, stats, started + args.seconds, args.every, ledger_states, switched)
        follower_thread.join(300)
        for loader in loaders:
            loader.terminate()
            loader.wait()
        loaders = []
        print(json.dumps({"settled": settle(args, root)}), flush=True)
        genesis = json.loads(in_ref(args.name, f"cat {ENV}/shelley-genesis.json").stdout)
        versions = compare_versions(args.name, f"{ENV}/socket/node1/sock",
                                   str(root / "scala-sock" / "node.socket"), root, genesis["securityParam"],
                                   reference_build=args.reference_build)
        print(json.dumps({"queryVersions": versions}), flush=True)
        if versions["matched"] != versions["compared"] or not all(versions["boundary"].values()):
            failures.append("node-to-client answers at the negotiated versions differ")
        # the last queries describe the final state, and the CLI comparisons run on a quiet pool of wallets
        info = {}
        funded = json.loads(in_ref(args.name, f"{CLI} query utxo --whole-utxo --testnet-magic {MAGIC} "
                                              f"--socket-path {ENV}/socket/node1/sock --output-json").stdout)
        info["txin"] = next(iter(funded))
        info["addr"] = next(v["address"] for v in funded.values())
        delegator = f"{ENV}/stake-delegators/delegator1/staking.vkey"
        info["stake"] = in_ref(args.name, f"{CLI} stake-address build --stake-verification-key-file {delegator} "
                                          f"--testnet-magic {MAGIC}").stdout.strip()
        info["start"] = minute_in(genesis["systemStart"])
        info["leader"] = LEADER_ARGUMENTS
        info["opcert"] = f"{LEADER_DIR}/opcert.cert"
        share_leader_files(args)
        commands = [(label, "query " + text.format(**info)) for label, text in CLI_QUERIES]
        cli_results = cli_comparison(args, root, commands)
        sub_results = submissions(args, root)
        valid = valid_submission(args, root)
        print(json.dumps({"validSubmission": valid}), flush=True)
        flagged = flagged_submission(args, submission_inputs["spend"], submission_inputs["collateral"])
        print(json.dumps({"flaggedSubmission": flagged}), flush=True)
        # what a user runs against the Scala socket: queries, then build, sign and submit
        mark = len(read_log(root / "follower.jsonl")[0])
        user_queries = ntccli.queries(args, info["addr"], info["txin"])
        user_build = ntccli.build_and_submit(args, submission_inputs["payer"], submission_inputs["spend"]["addr"])
        user_closes = ntccli.unexpected_closes(read_log(root / "follower.jsonl")[0][mark:])
        print(json.dumps({"userCli": {"build": user_build, "closes": len(user_closes)}}), flush=True)
        failures.extend(ntccli.failures(user_queries, user_build, user_closes))
        safety, safety_failures = ntcsafety.run(lambda: open_h(args), lambda: open_s(root))
        failures.extend(safety_failures)
        print(json.dumps({"querySafety": safety}), flush=True)
        # transactions and prefixes the reference's codec refuses, each on a connection of its own (#924), and
        # Byron's payloads sent whole: forms their kind's decoder refuses end the connection, and the ones it reads
        # get the era mismatch from both nodes
        byron_refused, byron_answered = byron_submissions()
        dijkstra, refused = {}, dict(byron_refused)
        if decodes_dijkstra(args.reference_build):
            payer = Builder(args.name, ntccli.REFERENCE_SOCKET)
            payments = {w: payer.tx(submission_inputs[f"dijkstra-{w}"]) for w in "hs"}
            dijkstra = dijkstra_submission({"h": lambda: bounded(open_h(args)), "s": lambda: bounded(open_s(root))},
                                           payments, lambda *output: holds_output(args, *output))
            failures.extend(dijkstra_failures(dijkstra))
            print(json.dumps({"dijkstraSubmission": dijkstra}), flush=True)
            refused.update(dijkstra_refused(payments["h"]))
        prefixes, prefix_failures = submission_prefixes(lambda: bounded(open_h(args)), lambda: bounded(open_s(root)),
                                                        refused)
        failures.extend(prefix_failures)
        print(json.dumps({"submissionPrefixes": prefixes}), flush=True)
        answers, answer_failures = submission_answers(lambda: bounded(open_h(args)), lambda: bounded(open_s(root)),
                                                      byron_answered)
        failures.extend(answer_failures)
        print(json.dumps({"submissionAnswers": answers}), flush=True)
        monitor = {}
        try:
            monitor_comparison(args, root, monitor)
        except (RuntimeError, EOFError, OSError, AssertionError) as e:
            monitor["error"] = repr(e)

        gaps = {k: v for k, v in stats.items() if not v["implemented"]}
        summary = {
            "rounds": rounds,
            "queryVersions": versions,
            "queries": {"matched": sum(v["matched"] for v in stats.values()),
                        "total": sum(v["total"] for v in stats.values()),
                        "perQuery": {k: f"{v['matched']}/{v['total']}" for k, v in sorted(stats.items())},
                        "notImplemented": {k: f"{v['matched']}/{v['total']}" for k, v in sorted(gaps.items())},
                        # the Scala node's tips the reference refused as not on its chain, each asked again at a
                        # new tip; a round that got none it held counts under `LOST_ROUND`
                        "pointsSwitched": {"count": len(switched), "last": switched[-3:]}},
            "cli": {k: (f"{v['matched']}/{v['total']}" if v["total"] else f"unbracketed x{v['unbracketed']}")
                    for k, v in cli_results.items()},
            "cliDetails": {k: v for k, v in cli_results.items() if not v["total"] or v["matched"] != v["total"]},
            "submissions": submission_summary(sub_results),
            "ledgerState": {"comparison": "byte-exact", "perQuery": ledger_states},
            "validSubmission": valid,
            "flaggedSubmission": flagged,
            "userCli": {"queries": user_queries, "build": user_build,
                        "unexpectedCloses": [c["reason"] for c in user_closes]},
            "chainSync": chain_sync,
            "txMonitor": monitor,
            "querySafety": safety,
            "submissionPrefixes": prefixes,
            "submissionAnswers": answers,
            **({"dijkstraSubmission": dijkstra} if dijkstra else {}),
        }
        mismatched = [k for k, v in stats.items() if v["matched"] != v["total"]]
        if mismatched:
            failures.append(f"queries that differ from the reference: {mismatched}")
        if not rounds:
            failures.append("no comparison round completed")
        for label in ledgercompare.LABELS:
            row = ledger_states.get(label)
            if row is None or row.get("matched") != row.get("answers") or row.get("problems"):
                failures.append(f"{label} does not exactly match the reference: {row}")
        badcli = incomplete_cli_comparisons(cli_results)
        if badcli:
            failures.append(f"cardano-cli outputs that differ: {badcli}")
        if any(not r["referenceNamesRule"] for _, r in sub_results):
            failures.append("a refusal was not the rule the case is built for (the case is wrong)")
        if any(not outcome.passes for outcome, _ in sub_results):
            failures.append("a rejection differs from the reference's, was never bracketed by one tip, or a "
                            "tracked divergence no longer holds (remove its exemption): "
                            f"{[(r['case'], r['outcome']) for outcome, r in sub_results if not outcome.passes]}")
        if not (valid["acceptedByScala"] and valid["reachedABlock"]):
            failures.append(f"the valid transaction did not reach a block: {valid}")
        if not (flagged["acceptedByScala"] and flagged["collateralTaken"] and flagged["spendKept"]):
            failures.append(f"the transaction with the flag false did not take its collateral: {flagged}")
        for key in ("fromOrigin", "live", "backlog"):
            part = chain_sync.get(key)
            if part is None or part["differing"] or part["compared"] == 0 or part["scala"]["error"] \
                    or part["reference"]["error"] or not part["sameFirstInstruction"] \
                    or part["scala"]["first"][0] != 3:
                failures.append(f"local ChainSync {key}: {part}")
        if chain_sync.get("error"):
            failures.append(f"local ChainSync: {chain_sync['error']}")
        bare = chain_sync.get("noIntersection")
        if bare is None or any(bare[key]["first"] != [3, "[]"] for key in ("reference", "scala")):
            failures.append(f"local ChainSync: the first instruction without an intersection is not a roll-back "
                            f"to Origin on both nodes: {bare}")
        if monitor.get("error") or monitor.get("differences") or monitor.get("nonEmpty", 0) < 3:
            failures.append(f"LocalTxMonitor: {json.dumps(monitor, default=str)[:600]}")
        missed = {k: v for k, v in monitor.get("heldFound", {}).items() if v["bothTrue"] != v["asked"]}
        if missed or "in Babbage" not in monitor.get("heldFound", {}):
            failures.append(f"LocalTxMonitor: a held id not found on both nodes: {monitor.get('heldFound')}")
        if "hasTxFailures" not in monitor or monitor["hasTxFailures"]:
            failures.append(f"LocalTxMonitor HasTx ids: {monitor.get('hasTxFailures')}")
        wake = monitor.get("awaitAcquire", {}).get("answers", {})
        if not all(isinstance(wake.get(k), int) for k in ("h", "s")):
            failures.append(f"AwaitAcquire did not wake on both nodes: {wake}")
        counted = [c for c in monitor.get("cli", []) if c["bracketed"]]
        if not any(c["nonEmpty"] for c in counted) or any(not all(c["equal"].values()) for c in counted):
            failures.append(f"tx-mempool cardano-cli outputs: {monitor.get('cli')}")
        completed = True
    except SystemExit as exc:
        failures.append(str(exc))
    except Exception as exc:
        summary["error"] = f"{type(exc).__name__}: {exc}"
        failures.append(f"{type(exc).__name__}: {exc}")
        raise
    finally:
        for loader in loaders:
            loader.terminate()
        unconfirmed = []
        handled_tokens = set()
        if scala_cid:
            ok, problem = remove_by_cid_or_launch(scala_cid, scala_launch, docker_fn=docker)
            if scala_launch:
                handled_tokens.add(scala_launch)
            if not ok:
                unconfirmed.append(f"scala {scala_cid} ({problem})")
        cli_token = next((t for t in launch_tokens if t != scala_launch), "")
        if cli_cid:
            ok, problem = remove_by_cid_or_launch(cli_cid, cli_token, docker_fn=docker)
            if cli_token:
                handled_tokens.add(cli_token)
            if not ok:
                unconfirmed.append(f"cli {cli_cid} ({problem})")
        for token in launch_tokens:
            if token not in handled_tokens:
                ok, problem = remove_by_cid_or_launch("", token, docker_fn=docker)
                if not ok:
                    unconfirmed.append(f"launch {token} ({problem})")
        if scala is not None:
            try:
                scala.wait(timeout=30)
            except subprocess.TimeoutExpired:
                scala.kill()
                with contextlib.suppress(subprocess.TimeoutExpired):
                    scala.wait(timeout=5)
                unconfirmed.append("scala attach process timed out")
        if unconfirmed:
            summary["unresolvedContainers"] = unconfirmed
            for item in unconfirmed:
                failures.append(f"container cleanup unresolved: {item}")
        if completed and (root / "follower.jsonl").is_file():
            # every adopted block names the tip its peer announced, never Origin or none (#924)
            extended = [e for e in read_log(root / "follower.jsonl")[0] if e["event"] == "extended"]
            unannounced = sum(1 for e in extended if e.get("peerTip") in (None, {"origin": True}))
            summary["peerTip"] = {"extended": len(extended), "nullOrOrigin": unannounced}
            if not extended or unannounced:
                failures.append(f"extended.peerTip is null or Origin on {unannounced} of {len(extended)} lines")
        summary["failures"] = failures
        summary["passed"] = completed and not failures
        try:
            if owns_run_dir(root, "ref.launch", ref_launch):
                with teardown_lock(args.name, root):
                    if owns_run_dir(root, "ref.launch", ref_launch):
                        (root / "ntc-summary.json").write_text(json.dumps(summary, indent=2))
                        if not unconfirmed and scala_launch:
                            for problem in safe_rmtree_subdir(root / f"classes-{scala_launch}", docker_fn=docker):
                                print(f"warning: {problem}", file=sys.stderr, flush=True)
        except (Exception, SystemExit) as exc:
            print(f"summary/cleanup write skipped: {exc}", file=sys.stderr, flush=True)
        print(json.dumps(summary, indent=2))
    if failures:
        print(json.dumps({"failed": failures}), flush=True)
    sys.exit(0 if summary["passed"] else 1)
