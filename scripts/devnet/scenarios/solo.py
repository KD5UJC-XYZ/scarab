# SPDX-License-Identifier: Apache-2.0
"""The `solo` scenario: the Scala node forges alone on a fresh one-pool devnet (#1630).

The reference's own generator (`cardano-testnet create-env --num-pool-nodes 1`) makes a network that starts in Conway,
with every stake delegated to one pool; only the two start times are set, to a few seconds from now. The Scala node
takes that pool's keys and the topology create-env wrote for it, which has no peer, and runs with no `--peer`: no
Haskell node runs, so every block of the chain is one the Scala node forged. One ADA transfer from a genesis UTxO key
goes through the Scala node's node-to-client socket with `cardano-cli`, built, signed and submitted as a user does,
and must reach a block it forged.

The reference container only gives the Scala node its network namespace and holds the generator's output; a second
container of the reference image runs `cardano-cli` against the Scala node's socket, as the devnet's users will.
"""
import json
import shutil
import subprocess
import sys
import time
import traceback
import uuid
from cleanup import LABEL, container_labels
from ..cluster import (claim_run_dir, create_scala_container, database_mounts, freeze_classes,
                       freeze_classes_owned, open_owned_file, owns_run_dir, prepare_owned_dirs, safe_rmtree_subdir,
                       scala_container, start_reference, teardown_lock, write_owned_bytes)
from ..follower import STOP_STATUS
from ..scenarios.pool import ENDING_EVENTS, FORGE_PROBLEMS, adoption_latency, forging_counters, pool_chain
from ..scenarios.relay import SCALA_PORT
from ..util import (ENV, QUERY_PORT, REFERENCE_IMAGE, SINGLE_FOLLOWER, USER, data_root, docker, in_ref, put_file,
                    read_final_log, read_json, read_log, ref, scheduling_summary)

SOLO_MAGIC = 42  # the network magic of every private devnet the design compares (cardano-testnet's default)
POOL = 1  # the only pool create-env makes
FAUCET = "utxo1"  # the genesis UTxO key the transaction spends
PAYEE = "utxo2"  # the genesis UTxO key the transaction pays
AMOUNT = 5_000_000  # lovelace sent to the payee
CLI_BIN = "/opt/reference/bin/cardano-cli"
CLI_SOCKET = "/sock/node.socket"  # the Scala node's socket, as the CLI container mounts it
FAUCET_DIR = "/tmp/faucet"  # the keys of the transaction, in the CLI container
GENESIS_FILES = ("shelley-genesis.json", "byron-genesis.json", "alonzo-genesis.json", "conway-genesis.json",
                 "configuration.yaml")
STOP_SECONDS = 30  # `docker stop`'s grace: a node still running after it is killed, which fails the run
FETCH_FORGING = (f"import urllib.request,sys;sys.stdout.write(urllib.request.urlopen("
                 f"'http://127.0.0.1:{QUERY_PORT}/forging',timeout=10).read().decode())")


# ---------------------------------------------------------------- what the run is judged on (pure)

def chain_view(events):
    """What the Scala node's own log says of its chain: the final chain (`pool_chain`), the blocks it forged on it
    in order, and the problems of a chain only it made: a block it did not forge, one extended with another block
    number or slot than it was forged with, a block number that does not follow the one before, a `prev` that is not
    the block before, a first block that is not block 0 after the genesis, an era other than Conway."""
    forged = {e["hash"]: e for e in events if e["event"] == "forged"}
    extended = {e["block"]["hash"]: e["block"] for e in events if e["event"] == "extended"}
    chain = pool_chain(events)
    problems = []
    strangers = [h for h in chain if h not in forged]
    if strangers:
        problems.append(f"{len(strangers)} blocks of the chain were not forged by the Scala node: {strangers[:3]}")
    mine = [forged[h] for h in chain if h in forged]
    unlike = [h for h in chain if h in forged and (extended[h].get("blockNo"), extended[h].get("slot"))
              != (forged[h]["blockNo"], forged[h]["slot"])]
    if unlike:
        problems.append(f"{len(unlike)} blocks of the chain were extended with another block number or slot than "
                        f"they were forged with: {[extended[h] for h in unlike[:2]]}")
    for before, after in zip(mine, mine[1:]):
        if after["blockNo"] != before["blockNo"] + 1 or after["prev"] != before["hash"]:
            problems.append(f"block {after['blockNo']} ({after['hash'][:12]}) does not follow block "
                            f"{before['blockNo']} ({before['hash'][:12]})")
            break
    if mine and (mine[0]["prev"] is not None or mine[0]["blockNo"] != 0):
        problems.append(f"the first block of the chain is block {mine[0]['blockNo']} after "
                        f"{mine[0]['prev'] and mine[0]['prev'][:12]}, not block 0 after the genesis")
    eras = sorted({e["era"] for e in events if e["event"] == "extended"})
    if eras and eras != ["Conway"]:
        problems.append(f"the chain holds blocks of the eras {eras}, not only Conway")
    return {"chain": chain, "onChain": mine, "eras": eras, "problems": problems}


def tips_record(samples, window):
    """The tip readings as taken, so a verdict on them can be reproduced: every reading with its unrounded send and
    answer times and the answer as the socket gave it, and which of them the observation window holds."""
    return {"readings": [{"sent": s["t"], "answered": s["end"], "tip": s.get("tip")} for s in samples],
            "window": len(window), "longestStallSeconds": longest_stall(window) if window else None}


def whole(value):
    """Whether a value of a JSON answer is a whole number (JSON's `true` is not, though Python counts it as 1)."""
    return isinstance(value, int) and not isinstance(value, bool)


def block_of(reading):
    """The block number of a tip reading, or None when it has no tip that names one."""
    tip = reading.get("tip")
    block = tip.get("block") if isinstance(tip, dict) else None
    return block if whole(block) else None


def longest_stall(samples):
    """A bound from above, in seconds, on the longest time the block number stood still over the tip readings
    (`{"t": seconds the query was sent, "end": seconds it was answered (`t` when absent), "tip": tip or None}`).
    A reading shows growth when its block number is above every one before it; a reading without a block number shows
    none. The block number seen to grow at a reading may have grown just after the reading before it was sent, and
    the next growth seen was there when that reading was answered: so each stall is bounded by the time from the
    sending of the reading before one that shows growth to the answer of the next reading that shows growth, or of the
    last reading. A reading without a block number says nothing of when the block number grew, so the reading before
    is the last one before it that showed a block number, or the first reading when none did."""
    if not samples:
        return 0.0
    start = samples[0]["t"]
    worst, since, last, seen = 0.0, start, None, None
    for s in samples:
        block = block_of(s)
        if block is None:
            continue
        if last is None or block > last:
            worst, since, last = max(worst, s.get("end", s["t"]) - since), start if seen is None else seen, block
        seen = s["t"]
    return max(worst, samples[-1].get("end", samples[-1]["t"]) - since)


# What the forger never logs on a chain it alone makes: `forgeDefect` is its own block failing a structural check.
SOLO_PROBLEMS = ("rolledBack", "lost", "error", "forgeDefect") + FORGE_PROBLEMS


def solo_failures(events, other, view, samples, window, transaction, min_blocks, stall_limit, min_epoch):
    """Everything that fails the run, from the Scala node's log (`events`, `other` its unparsed lines), its chain
    (`chain_view`), every tip reading through its socket (`samples`; a reading's `tip` is None when the query failed,
    else what it answered), those of the observation window after the transaction (`window`, from its first reading
    to its last), and the transaction's record (`paid` only once `query utxo` was asked)."""
    counts = {}
    for e in events:
        counts[e["event"]] = counts.get(e["event"], 0) + 1
    failures = []
    if not counts.get("forgeStarted"):
        failures.append("the Scala node never started its forger (no forgeStarted)")
    forged = counts.get("forged", 0)
    adopted = {e["block"]["hash"] for e in events if e["event"] == "adopted"}
    if len(view["onChain"]) < min_blocks:
        failures.append(f"{len(view['onChain'])} Scala-forged blocks on its chain, {min_blocks} required "
                        f"({forged} forged, {len(adopted)} adopted)")
    failures += view["problems"]
    for kind in SOLO_PROBLEMS:
        if counts.get(kind):
            failures.append(f"{counts[kind]} {kind} events: {[e for e in events if e['event'] == kind][:2]}")
    opened = [e for e in events if e["event"] == "connection" and e.get("what") == "opened"]
    if opened:
        failures.append(f"the Scala node opened node-to-node connections with no peer configured: {opened[:2]}")
    if other:
        failures.append(f"unexpected Scala output: {other[0][:200]}")
    if not any(e["event"] == "shutdownSnapshot" and e.get("written") for e in events):
        failures.append("the Scala node stopped without a shutdown snapshot")
    answers = [s["tip"] for s in samples if s.get("tip") is not None]
    if not answers:
        failures.append("cardano-cli query tip never answered through the Scala node's socket")
    eras = [a.get("era") for a in answers if a.get("era") != "Conway"]
    if eras:
        failures.append(f"query tip named eras other than Conway: {eras[:3]}")
    numbers = {e["hash"]: e["blockNo"] for e in view["onChain"]}
    astray = [a for a in answers if block_of({"tip": a}) is None or not isinstance(a.get("hash"), str)
              or numbers.get(a["hash"]) != a["block"]]
    if astray:
        failures.append(f"{len(astray)} tips the socket answered are not blocks of the node's chain: {astray[:2]}")
    malformed = [a for a in answers if not whole(a.get("slot")) or not whole(a.get("epoch"))]
    if malformed:
        failures.append(f"{len(malformed)} tips the socket answered lack a whole slot or epoch: {malformed[:2]}")
    first, last = (block_of(window[0]), block_of(window[-1])) if window else (None, None)
    if first is None or last is None:
        failures.append("the observation window has no tip at its first or its last reading")
    else:
        if last <= first:
            failures.append(f"the tip did not grow over the observation window: block {first} at its first reading, "
                            f"{last} at its last")
        epoch = window[-1]["tip"].get("epoch")
        if not whole(epoch) or epoch < min_epoch:
            failures.append(f"the tip reached epoch {epoch}, {min_epoch} required")
    stall = longest_stall(window)
    if first is not None and stall > stall_limit:
        failures.append(f"the tip may not have grown for {stall:.2f} s of the observation window "
                        f"(limit {stall_limit} s)")
    if transaction.get("error"):
        failures.append(f"the transaction: {transaction['error']}")
    elif not tx_block(events, view["chain"], transaction.get("txid")):
        failures.append(f"the transaction {transaction.get('txid')} reached no Scala-forged block on its chain")
    elif "paid" not in transaction:
        failures.append(f"the transaction {transaction['txid']} reached a block only after the wait for it ended, "
                        f"so query utxo was not asked")
    elif not transaction["paid"]:
        failures.append(f"query utxo did not show the payee's {AMOUNT} lovelace at {transaction['txid']}#0")
    return failures


def stop_failures(stop):
    """Why the stop of the Scala node (`stop`: `docker stop`'s exit status as `stopExit`, the seconds it took, and
    the node's own exit status as `exitCode`, None while it had not ended) was not the end of a SIGTERM."""
    failures = []
    if stop["stopExit"] != 0:
        failures.append(f"docker stop exited with {stop['stopExit']}")
    if stop["seconds"] >= STOP_SECONDS:
        failures.append(f"the Scala node did not end within {STOP_SECONDS} s of SIGTERM ({stop['seconds']:.1f} s)")
    if stop["exitCode"] != STOP_STATUS:
        failures.append(f"the Scala node ended with {stop['exitCode']} on the run's stop, not {STOP_STATUS}, the end "
                        f"of a SIGTERM")
    return failures


def tx_block(events, chain, txid):
    """The `forged` event of the block on `chain` that holds `txid`, or None."""
    on = set(chain)
    return next((e for e in events if e["event"] == "forged" and txid in e["txs"] and e["hash"] in on), None)


def wait_until(condition, timeout, clock=time.monotonic, pause=time.sleep, every=1.0):
    """The first true value of `condition()` within `timeout` seconds, or None: one past the deadline is not taken,
    and no pause goes past it."""
    deadline = clock() + timeout
    while True:
        got = condition()
        if clock() > deadline:
            return None
        if got:
            return got
        left = deadline - clock()
        if left <= 0:
            return None
        pause(min(every, left))


# ---------------------------------------------------------------- the network, the node and the CLI

def solo_environment(args, container=None):
    """create-env for one pool on `SOLO_MAGIC`, both start times set `--start-delay` seconds from now; the Shelley
    genesis as the run reads it."""
    in_ref(args.name, f"cardano-testnet create-env --num-pool-nodes 1 --testnet-magic {SOLO_MAGIC} "
                      f"--epoch-length {args.epoch_length} --slot-length {args.slot_length:g} "
                      f"--active-slots-coeff {args.active_slots_coeff:g} --output {ENV} > /work/create-env.log 2>&1",
           timeout=120, container=container)
    start = int(time.time()) + args.start_delay
    shelley = read_json(args.name, f"{ENV}/shelley-genesis.json", container=container)
    shelley["systemStart"] = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(start))
    byron = read_json(args.name, f"{ENV}/byron-genesis.json", container=container)
    byron["startTime"] = start  # the reference's clock starts at the Byron genesis' start (see `pool_environment`)
    put_file(args.name, f"{ENV}/byron-genesis.json", json.dumps(byron, indent=2), container=container)
    put_file(args.name, f"{ENV}/shelley-genesis.json", json.dumps(shelley, indent=2), container=container)
    return shelley


def copy_out(name, path, target, mode=None, container=None, root=None, expected_launch=None):
    """The bytes of `path` in the reference container, written to `target` on the host. When `root`
    and `expected_launch` are given, verifies `ref.launch` ownership under `teardown_lock` before writing."""
    raw = subprocess.run(["docker", "exec", container or ref(name), "cat", path],
                         capture_output=True, check=True).stdout
    if root is not None and expected_launch is not None:
        write_owned_bytes(name, root, expected_launch, target, raw, mode=mode)
    else:
        target.write_bytes(raw)
        if mode is not None:
            target.chmod(mode)


def start_cli(args, root, created, launch_tokens=None, expected_launch=None, container=None):
    """A container of the reference image with the Scala node's socket mounted and `CARDANO_NODE_SOCKET_PATH` set,
    to run `cardano-cli` in, and the faucet's and the payee's keys in it; its CID joins `created` once created."""
    cli_launch = uuid.uuid4().hex
    with teardown_lock(args.name, root) as lock_fd:
        if expected_launch is not None and not owns_run_dir(root, "ref.launch", expected_launch):
            raise SystemExit(f"{root} is no longer owned by launch {expected_launch}")
        (root / "cli.launch").write_text(cli_launch + "\n")
        if launch_tokens is not None:
            launch_tokens.append(cli_launch)
        started = docker("run", "-d", "--name", f"{args.name}-cli", "--pull=never",
                         *container_labels("devnet", args.name), "--label", f"{LABEL}.launch={cli_launch}",
                         "--user", USER, "-v", f"{root / 'scala-sock'}:/sock",
                         "-e", f"CARDANO_NODE_SOCKET_PATH={CLI_SOCKET}",
                         "--entrypoint", "/bin/sh", REFERENCE_IMAGE, "-c", "sleep infinity", pass_fds=(lock_fd,))
        cli_cid = (started.stdout or "").strip() if started is not None else ""
        if cli_cid:
            (root / "cli.cid").write_text(cli_cid + "\n")
            created.append(cli_cid)
    for who in (FAUCET, PAYEE):
        for key in ("utxo.skey", "utxo.vkey") if who == FAUCET else ("utxo.vkey",):
            text = in_ref(args.name, f"cat {ENV}/utxo-keys/{who}/{key}", container=container).stdout
            subprocess.run(["docker", "exec", "-i", cli_cid or f"{args.name}-cli", "/bin/sh", "-c",
                            f"mkdir -p {FAUCET_DIR}/{who} && cat > {FAUCET_DIR}/{who}/{key}"],
                           input=text, text=True, check=True)


def cli(args, text, timeout=90):
    """(exit code, stdout, stderr) of `cardano-cli latest <text>` in the CLI container."""
    r = docker("exec", f"{args.name}-cli", "/bin/sh", "-c", f"{CLI_BIN} latest {text}", check=False, timeout=timeout)
    return r.returncode, r.stdout.strip(), r.stderr.strip()


def tip(args):
    """What `query tip` through the Scala node's socket answered (`{"unreadable": text}` for an answer that is not a
    JSON object), or None when the query failed: an answer that names no block of the chain is judged, not dropped."""
    code, out, _ = cli(args, f"query tip --testnet-magic {SOLO_MAGIC}", timeout=30)
    if code != 0:
        return None
    try:
        answer = json.loads(out)
    except json.JSONDecodeError:
        answer = None
    return answer if isinstance(answer, dict) else {"unreadable": out[:200]}


def submit_transfer(args):
    """An ADA transfer from the faucet's genesis UTxO to the payee: the input read with `query utxo`, the body made
    with `transaction build`, both through the Scala node's socket, signed with the faucet's key and submitted through
    the same socket. Returns its record; an `error` when a step failed."""
    record = {}
    keys = f"{FAUCET_DIR}/{FAUCET}"
    addresses = {}
    for who in (FAUCET, PAYEE):
        code, out, err = cli(args, f"address build --payment-verification-key-file {FAUCET_DIR}/{who}/utxo.vkey "
                                   f"--testnet-magic {SOLO_MAGIC}")
        if code:
            return {"error": f"address build: {err[:300]}"}
        addresses[who] = out
    code, out, err = cli(args, f"query utxo --address {addresses[FAUCET]} --testnet-magic {SOLO_MAGIC} --output-json")
    if code:
        return {"error": f"query utxo: {err[:300]}"}
    utxo = json.loads(out)
    if not utxo:
        return {"error": f"the faucet {addresses[FAUCET]} holds no UTxO"}
    record["payee"] = addresses[PAYEE]
    record["input"] = sorted(utxo)[0]
    record["inputLovelace"] = utxo[record["input"]]["value"]["lovelace"]
    steps = (("build", f"transaction build --tx-in {record['input']} --tx-out {addresses[PAYEE]}+{AMOUNT} "
                       f"--change-address {addresses[FAUCET]} --testnet-magic {SOLO_MAGIC} --out-file /tmp/solo.body"),
             ("sign", f"transaction sign --tx-body-file /tmp/solo.body --signing-key-file {keys}/utxo.skey "
                      f"--out-file /tmp/solo.signed"),
             ("txid", "transaction txid --tx-file /tmp/solo.signed --output-text"),
             ("submit", f"transaction submit --tx-file /tmp/solo.signed --testnet-magic {SOLO_MAGIC}"))
    for step, text in steps:
        code, out, err = cli(args, text)
        record[f"{step}Exit"] = code
        if code:
            return {**record, "error": f"transaction {step}: {(err or out)[:300]}"}
        if step == "txid":
            record["txid"] = out.split()[0]
        if step == "build":
            record["buildOutput"] = out[:200]
    return record


def pays(answer, txid, payee):
    """Whether a `query utxo --output-json` answer holds `<txid>#0` paying `AMOUNT` lovelace to `payee`."""
    output = answer.get(f"{txid}#0") if isinstance(answer, dict) else None
    return (isinstance(output, dict) and output.get("address") == payee
            and output.get("value", {}).get("lovelace") == AMOUNT)


def paid(args, txid, payee):
    """Whether `query utxo --tx-in <txid>#0` through the Scala node's socket shows the payee's lovelace (`pays`)."""
    code, out, _ = cli(args, f"query utxo --tx-in {txid}#0 --testnet-magic {SOLO_MAGIC} --output-json")
    try:
        return code == 0 and pays(json.loads(out), txid, payee)
    except json.JSONDecodeError:
        return False


def present(names):
    """Those of `names` (container names or full IDs) that are containers, from one listing of every container
    Docker answered; SystemExit when it did not answer, since then no name is known to be free, or gone."""
    listing = docker("container", "ls", "--all", "--no-trunc", "--format", "{{.ID}} {{.Names}}", check=False, timeout=60)
    if listing.returncode != 0:
        raise SystemExit(f"docker container ls failed: {listing.stderr.strip()[:200]}")
    there = set(listing.stdout.replace(",", " ").split())
    return [n for n in names if n in there]


def release(names, kept, launch_tokens=()):
    """Remove the created container IDs `names` (plus any container matching `launch_tokens` from an
    interrupted create) except those in `kept`, returning reasons any target could not be confirmed gone.

    A lookup failure or timeout for one launch token is recorded and never aborts removal of known CIDs."""
    targets = list(dict.fromkeys(names))
    problems = []
    for token in launch_tokens:
        try:
            listed = docker("ps", "-aq", "--no-trunc", "--filter", f"label={LABEL}.launch={token}",
                            check=False, timeout=60)
        except (SystemExit, subprocess.SubprocessError, OSError) as e:
            problems.append(f"could not look up launch token {token} during cleanup: {e}")
            continue
        if listed is None or listed.returncode != 0:
            detail = ((listed.stderr if listed is not None else "") or "").strip() or "docker ps failed"
            problems.append(f"could not look up launch token {token} during cleanup: {detail}")
            continue
        for cid in (line.strip() for line in (listed.stdout or "").splitlines() if line.strip()):
            if cid not in targets:
                targets.append(cid)
    gone = [n for n in targets if n not in kept]
    if not gone:
        return problems
    try:
        docker("rm", "-f", *gone, check=False, timeout=120)
        left = present(gone)
    except (SystemExit, subprocess.SubprocessError, OSError) as e:
        problems.append(f"the run could not confirm the removal of its containers {gone}: {e}")
        return problems
    if left:
        problems.append(f"the run could not remove its containers {left}")
    return problems


def solo(args):
    """A one-pool network the Scala node forges alone; see the module's docstring."""
    root = data_root(args.name)
    if root.exists():
        raise SystemExit(f"{root} exists; run `devnet.py --name {args.name} down` first")
    names = {"ref": ref(args.name), "scala": f"{args.name}-scala", "cli": f"{args.name}-cli"}
    taken = present(names.values())
    if taken:
        raise SystemExit(f"containers {taken} exist; run `devnet.py --name {args.name} down` first")
    ref_launch = claim_run_dir(
        args.name, root, exist_message=f"{root} exists; run `devnet.py --name {args.name} down` first",
        subdirs=("genesis", ("keys", 0o700)),
    )
    failures, summary, scala, output, samples, window, transaction = [], {}, None, None, [], [], {}
    created, launch_tokens = [], []  # CIDs and launch tokens this run made: never remove by reusable name
    ref_cid, scala_cid, scala_launch = "", "", ""
    classes_dir = None
    completed = False  # the run reached its verdict; any other way out is a failure
    log = root / "follower.jsonl"
    began = time.monotonic()

    def sample(into=samples):
        reading = {"t": time.monotonic() - began, "tip": tip(args)}
        reading["end"] = time.monotonic() - began
        samples.append(reading)
        if into is not samples:
            into.append(reading)
        return reading["tip"]

    def running():
        if scala.poll() is not None:
            raise SystemExit(f"the Scala node exited with {scala.returncode}; see {log}")
    try:
        launch_tokens.append(ref_launch)
        ref_started = start_reference(args.name, launch_id=ref_launch, expect_launch=True)
        ref_cid = (ref_started.stdout or "").strip() if ref_started is not None else ""
        if ref_cid:
            created.append(ref_cid)
        ref_target = ref_cid or ref(args.name)
        shelley = solo_environment(args, container=ref_cid) if ref_cid else solo_environment(args)
        for f in GENESIS_FILES:
            copy_out(args.name, f"{ENV}/{f}", root / "genesis" / f,
                     container=ref_target, root=root, expected_launch=ref_launch)
        # the topology create-env wrote for its one node: no root, no peer
        copy_out(args.name, f"{ENV}/node-data/node1/topology.json", root / "genesis" / "topology.json",
                 container=ref_target, root=root, expected_launch=ref_launch)
        for key in ("vrf.skey", "kes.skey", "opcert.cert"):  # the node writes the evolved KES key back
            copy_out(args.name, f"{ENV}/pools-keys/pool{POOL}/{key}", root / "keys" / key,
                     0o600 if key == "kes.skey" else 0o400,
                     container=ref_target, root=root, expected_launch=ref_launch)
        scala_launch = uuid.uuid4().hex
        classes_dir = root / f"classes-{scala_launch}"
        classpath = freeze_classes_owned(
            args.name, root, ref_launch, frozen=classes_dir, freeze_fn=freeze_classes
        )
        db = root / "scala-db"
        sockets = root / "scala-sock"
        db_mounts = prepare_owned_dirs(args.name, root, ref_launch, [(db, 0o777), (sockets, 0o777)], db=db)
        program = ["follow", "--genesis-dir", "/genesis", "--topology", "/genesis/topology.json",
                   "--query-port", str(QUERY_PORT), "--listen", f"127.0.0.1:{SCALA_PORT}", "--db", "/db",
                   "--local-socket", "/ipc/node.socket", "--forge", "--vrf-skey", "/keys/vrf.skey",
                   "--kes-skey", "/keys/kes.skey", "--opcert", "/keys/opcert.cert"]
        command = scala_container(args, root, classpath, "xyz.kd5ujc.scarab.node.Main", program,
                                  mounts=[f"{root / 'genesis'}:/genesis:ro", *db_mounts,
                                          f"{root / 'keys'}:/keys", f"{sockets}:/ipc"], name=names["scala"],
                                  classes=classes_dir, launch_id=scala_launch, ref_target=ref_cid or None)
        scala_cid, _ = create_scala_container(
            args, root, command, launch_id=scala_launch, expected_launch=ref_launch,
            on_enroll=launch_tokens.append, docker_fn=docker,
        )
        if scala_cid:
            created.append(scala_cid)
        output = open_owned_file(args.name, root, ref_launch, log, "a")
        scala = subprocess.Popen(["docker", "start", "--attach", scala_cid], stdout=output, stderr=subprocess.STDOUT,
                                 text=True)
        first_blocks_by = time.monotonic() + args.first_blocks_timeout
        start_cli(args, root, created, launch_tokens=launch_tokens, expected_launch=ref_launch,
                  container=ref_cid or None)
        print(json.dumps({"started": True, "systemStart": shelley["systemStart"], "magic": SOLO_MAGIC}), flush=True)

        def blocks_made():
            running()
            on_chain = chain_view(read_log(log)[0])["onChain"]
            return len(on_chain) >= args.min_blocks and on_chain
        if not wait_until(blocks_made, max(0.0, first_blocks_by - time.monotonic())):
            raise SystemExit(f"the Scala node did not forge {args.min_blocks} blocks on its chain within "
                             f"{args.first_blocks_timeout} s of its start")
        sample()
        print(json.dumps({"forgedAlone": args.min_blocks, "tip": samples[-1]["tip"]}), flush=True)
        transaction = submit_transfer(args)
        print(json.dumps({"transaction": transaction}), flush=True)
        if "error" not in transaction:
            def landed():
                running()
                sample()
                events = read_log(log)[0]
                return tx_block(events, chain_view(events)["chain"], transaction["txid"])
            block = wait_until(landed, args.tx_timeout, every=args.every)
            if block:
                transaction["block"] = {k: block[k] for k in ("slot", "blockNo", "hash")}
                transaction["paid"] = paid(args, transaction["txid"], transaction["payee"])
        # the observation window: the tip read through the socket every `--every` seconds, and once at its end
        stop = time.monotonic() + args.seconds
        while True:
            running()
            reading = sample(window)
            print(json.dumps({"t": round(window[-1]["t"], 1), "block": block_of(window[-1]),
                              "epoch": reading.get("epoch") if reading else None}), flush=True)
            left = stop - time.monotonic()
            if left <= 0:
                break
            time.sleep(min(args.every, left))
        forger, unread = forging_counters(args.name, FETCH_FORGING)
        summary["forgerStats"] = forger["total"] if forger else unread
        running()
        stopping = time.monotonic()
        stopped = docker("stop", "-t", str(STOP_SECONDS), scala_cid or names["scala"], check=False,
                         timeout=STOP_SECONDS + 60)
        try:
            scala.wait(timeout=60)
        except subprocess.TimeoutExpired:
            pass
        stop_record = {"stopExit": stopped.returncode, "seconds": time.monotonic() - stopping,
                       "exitCode": scala.poll()}
        failures += stop_failures(stop_record)
        events, other, cut = read_final_log(log)
        if cut is not None:
            failures.append(f"the Scala node's log ends in a cut line: {cut[:200]}")
        view = chain_view(events)
        counts = {}
        for e in events:
            counts[e["event"]] = counts.get(e["event"], 0) + 1
        adoption = adoption_latency(events)
        first = view["onChain"][0] if view["onChain"] else None
        scheduling = scheduling_summary(events, log, args)
        summary.update({
            "network": {"magic": SOLO_MAGIC, "pools": 1, "systemStart": shelley["systemStart"],
                        **{k: shelley[k] for k in ("slotLength", "activeSlotsCoeff", "epochLength",
                                                    "securityParam", "slotsPerKESPeriod")},
                        "protocolVersion": shelley["protocolParams"]["protocolVersion"],
                        "eras": view["eras"]},
            "forging": {"forged": counts.get("forged", 0), "adopted": counts.get("adopted", 0),
                        "lost": counts.get("lost", 0), "onChain": len(view["onChain"]),
                        "firstBlock": first and {"slot": first["slot"], "blockNo": first["blockNo"],
                                                 "secondsAfterSystemStart": first["slot"] * shelley["slotLength"]},
                        "firstAdoptionMs": adoption["first"],
                        **{k: counts.get(k, 0) for k in ("forgeStarted", "startLeadershipCheck", "kesEvolved")
                           + ENDING_EVENTS + SOLO_PROBLEMS}},
            "chain": {"length": len(view["chain"]), "tip": view["chain"][-1][:16] if view["chain"] else None,
                      "problems": view["problems"]},
            "tips": tips_record(samples, window),
            "transaction": transaction,
            "stop": {**stop_record, "seconds": round(stop_record["seconds"], 1),
                     "shutdownSnapshot": counts.get("shutdownSnapshot", 0)},
            "scalaEvents": {k: counts.get(k, 0) for k in ("extended", "rolledBack", "error", "connection",
                                                         "inbound", "mempoolAdded", "mempoolRejected")},
            "scheduling": scheduling,
            "unparsedScalaOutput": other[:10],
        })
        failures += solo_failures(events, other, view, samples, window, transaction, args.min_blocks,
                                  args.stall_limit, args.min_epoch)
        limit = args.max_starvation_warnings
        if limit is not None and scheduling["cpuStarvationWarnings"] > limit:
            failures.append(f"{scheduling['cpuStarvationWarnings']} cats-effect CPU-starvation warnings "
                            f"(allowed {limit}) with the Scala node on {args.scala_cpus} CPUs")
        completed = True
    except SystemExit as e:
        failures.append(str(e))
    except (subprocess.SubprocessError, OSError, ValueError, KeyError) as e:
        traceback.print_exc(file=sys.stderr)
        failures.append(f"the run stopped on {type(e).__name__}: {str(e)[:300]}")
    finally:
        # whatever happened above: only the container IDs this run created, and the verdict once they are gone
        kept = [ref_cid] if (args.keep and ref_cid) else []
        release_problems = release(created, kept, launch_tokens=launch_tokens)
        failures += release_problems
        wait_timed_out = False
        if scala is not None:
            try:
                scala.wait(timeout=60)
            except subprocess.TimeoutExpired:
                scala.kill()
                wait_timed_out = True
                failures.append("the Scala node's `docker run` did not end within 60 s of its container's removal")
        if output is not None:
            output.close()
        if not completed and not failures:
            failures.append("the run ended before its verdict")
        summary.setdefault("tips", tips_record(samples, window))
        summary["failures"] = failures
        summary["passed"] = completed and not failures
        cleanup_confirmed = not release_problems and not wait_timed_out
        if owns_run_dir(root, "ref.launch", ref_launch):
            with teardown_lock(args.name, root):
                if owns_run_dir(root, "ref.launch", ref_launch):
                    if not args.keep and cleanup_confirmed:
                        for subdir in (*([classes_dir] if classes_dir is not None else []), root / "keys"):
                            for problem in safe_rmtree_subdir(subdir, docker_fn=docker):
                                print(f"warning: {problem}", file=sys.stderr, flush=True)
                    (root / "solo-summary.json").write_text(json.dumps(summary, indent=2))
        print(json.dumps(summary, indent=2), flush=True)
    raise SystemExit(0 if summary["passed"] else 1)
