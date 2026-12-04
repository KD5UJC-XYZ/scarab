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
import time
from cleanup import container_labels
from ..cluster import database_mounts, freeze_classes, scala_container, start_reference
from ..scenarios.pool import ENDING_EVENTS, FORGE_PROBLEMS, adoption_latency, forging_counters, pool_chain
from ..scenarios.relay import SCALA_PORT
from ..util import (ENV, QUERY_PORT, REFERENCE_IMAGE, USER, data_root, docker, in_ref, put_file, read_final_log,
                    read_json, read_log, ref, scheduling_summary)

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
FETCH_FORGING = (f"import urllib.request,sys;sys.stdout.write(urllib.request.urlopen("
                 f"'http://127.0.0.1:{QUERY_PORT}/forging',timeout=10).read().decode())")


# ---------------------------------------------------------------- what the run is judged on (pure)

def chain_view(events):
    """What the Scala node's own log says of its chain: the final chain (`pool_chain`), the blocks it forged on it
    in order, and the problems of a chain only it made: a block it did not forge, a block number that does not follow
    the one before, a `prev` that is not the block before, an era other than Conway."""
    forged = {e["hash"]: e for e in events if e["event"] == "forged"}
    chain = pool_chain(events)
    problems = []
    strangers = [h for h in chain if h not in forged]
    if strangers:
        problems.append(f"{len(strangers)} blocks of the chain were not forged by the Scala node: {strangers[:3]}")
    mine = [forged[h] for h in chain if h in forged]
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


def longest_stall(samples):
    """A bound from above, in seconds, on the longest time the block number stood still over the tip readings
    (`{"t": seconds, "tip": tip or None}`): the longest time from the first reading, or one at which the block number
    had grown, to the next such reading, or to the last reading. A reading without a tip shows no growth, and the
    first tip answered counts as growth only from the first reading on."""
    if not samples:
        return 0.0
    worst, since, last = 0.0, samples[0]["t"], None
    for s in samples:
        block = s["tip"]["block"] if s.get("tip") else None
        if block is not None and (last is None or block > last):
            worst, since, last = max(worst, s["t"] - since), s["t"], block
    return round(max(worst, samples[-1]["t"] - since), 1)


# What the forger never logs on a chain it alone makes: `forgeDefect` is its own block failing a structural check.
SOLO_PROBLEMS = ("rolledBack", "lost", "error", "forgeDefect") + FORGE_PROBLEMS


def solo_failures(events, other, view, samples, window, transaction, min_blocks, stall_limit, min_epoch):
    """Everything that fails the run, from the Scala node's log (`events`, `other` its unparsed lines), its chain
    (`chain_view`), every tip reading through its socket (`samples`), those of the observation window after the
    transaction (`window`, from its first reading to its last), and the transaction's record."""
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
    tips = [s["tip"] for s in samples if s.get("tip")]
    if not tips:
        failures.append("cardano-cli query tip never answered through the Scala node's socket")
    if any(t.get("era") != "Conway" for t in tips):
        failures.append(f"query tip named the eras {sorted({t.get('era') for t in tips})}")
    numbers = {e["hash"]: e["blockNo"] for e in view["onChain"]}
    astray = [t for t in tips if numbers.get(t["hash"]) != t["block"]]
    if astray:
        failures.append(f"{len(astray)} tips the socket answered are not blocks of the node's chain: {astray[:2]}")
    watched = [s["tip"] for s in window if s.get("tip")]
    if not window or not window[0].get("tip") or not window[-1].get("tip"):
        failures.append("the observation window has no tip at its first or its last reading")
    else:
        if window[-1]["tip"]["block"] <= window[0]["tip"]["block"]:
            failures.append(f"the tip did not grow over the observation window: block {window[0]['tip']['block']} "
                            f"at its first reading, {window[-1]['tip']['block']} at its last")
        if window[-1]["tip"]["epoch"] < min_epoch:
            failures.append(f"the tip reached epoch {window[-1]['tip']['epoch']}, {min_epoch} required")
    stall = longest_stall(window)
    if watched and stall > stall_limit:
        failures.append(f"the tip did not grow for up to {stall} s of the observation window (limit {stall_limit} s)")
    if transaction.get("error"):
        failures.append(f"the transaction: {transaction['error']}")
    elif not tx_block(events, view["chain"], transaction.get("txid")):
        failures.append(f"the transaction {transaction.get('txid')} reached no Scala-forged block on its chain")
    elif not transaction.get("paid"):
        failures.append(f"query utxo did not show the payee's {AMOUNT} lovelace at {transaction['txid']}#0")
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

def solo_environment(args):
    """create-env for one pool on `SOLO_MAGIC`, both start times set `--start-delay` seconds from now; the Shelley
    genesis as the run reads it."""
    in_ref(args.name, f"cardano-testnet create-env --num-pool-nodes 1 --testnet-magic {SOLO_MAGIC} "
                      f"--epoch-length {args.epoch_length} --slot-length {args.slot_length:g} "
                      f"--active-slots-coeff {args.active_slots_coeff:g} --output {ENV} > /work/create-env.log 2>&1",
           timeout=120)
    start = int(time.time()) + args.start_delay
    shelley = read_json(args.name, f"{ENV}/shelley-genesis.json")
    shelley["systemStart"] = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(start))
    byron = read_json(args.name, f"{ENV}/byron-genesis.json")
    byron["startTime"] = start  # the reference's clock starts at the Byron genesis' start (see `pool_environment`)
    put_file(args.name, f"{ENV}/byron-genesis.json", json.dumps(byron, indent=2))
    put_file(args.name, f"{ENV}/shelley-genesis.json", json.dumps(shelley, indent=2))
    return shelley


def copy_out(name, path, target, mode=None):
    """The bytes of `path` in the reference container, written to `target` on the host."""
    raw = subprocess.run(["docker", "exec", ref(name), "cat", path], capture_output=True, check=True).stdout
    target.write_bytes(raw)
    if mode is not None:
        target.chmod(mode)


def start_cli(args, root):
    """A container of the reference image with the Scala node's socket mounted and `CARDANO_NODE_SOCKET_PATH` set,
    to run `cardano-cli` in, and the faucet's and the payee's keys in it."""
    docker("run", "-d", "--name", f"{args.name}-cli", "--pull=never", *container_labels("devnet", args.name),
           "--user", USER, "-v", f"{root / 'scala-sock'}:/sock", "-e", f"CARDANO_NODE_SOCKET_PATH={CLI_SOCKET}",
           "--entrypoint", "/bin/sh", REFERENCE_IMAGE, "-c", "sleep infinity")
    for who in (FAUCET, PAYEE):
        for key in ("utxo.skey", "utxo.vkey") if who == FAUCET else ("utxo.vkey",):
            text = in_ref(args.name, f"cat {ENV}/utxo-keys/{who}/{key}").stdout
            subprocess.run(["docker", "exec", "-i", f"{args.name}-cli", "/bin/sh", "-c",
                            f"mkdir -p {FAUCET_DIR}/{who} && cat > {FAUCET_DIR}/{who}/{key}"],
                           input=text, text=True, check=True)


def cli(args, text, timeout=90):
    """(exit code, stdout, stderr) of `cardano-cli latest <text>` in the CLI container."""
    r = docker("exec", f"{args.name}-cli", "/bin/sh", "-c", f"{CLI_BIN} latest {text}", check=False, timeout=timeout)
    return r.returncode, r.stdout.strip(), r.stderr.strip()


def tip(args):
    """`query tip` through the Scala node's socket, or None while it cannot answer."""
    code, out, _ = cli(args, f"query tip --testnet-magic {SOLO_MAGIC}", timeout=30)
    try:
        answer = json.loads(out) if code == 0 else None
    except json.JSONDecodeError:
        return None
    return answer if isinstance(answer, dict) and "hash" in answer else None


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


STOP_SECONDS = 30  # `docker stop`'s grace: a node still running after it is killed, which fails the run


def solo(args):
    """A one-pool network the Scala node forges alone; see the module's docstring."""
    root = data_root(args.name)
    if root.exists():
        raise SystemExit(f"{root} exists; run `devnet.py --name {args.name} down` first")
    names = {"ref": ref(args.name), "scala": f"{args.name}-scala", "cli": f"{args.name}-cli"}
    present = [n for n in names.values() if docker("container", "inspect", n, check=False).returncode == 0]
    if present:
        raise SystemExit(f"containers {present} exist; run `devnet.py --name {args.name} down` first")
    (root / "genesis").mkdir(parents=True)
    (root / "keys").mkdir(mode=0o700)
    failures, summary, scala, output, samples, window, transaction = [], {}, None, None, [], [], {}
    created = []  # the containers this run made: the only ones it removes
    completed = False  # the run reached its verdict; any other way out is a failure
    log = root / "follower.jsonl"
    began = time.monotonic()

    def sample(into=samples):
        reading = {"t": round(time.monotonic() - began, 1), "tip": tip(args)}
        samples.append(reading)
        if into is not samples:
            into.append(reading)
        return reading["tip"]
    try:
        try:
            created.append(names["ref"])
            start_reference(args.name)
            shelley = solo_environment(args)
            for f in GENESIS_FILES:
                copy_out(args.name, f"{ENV}/{f}", root / "genesis" / f)
            # the topology create-env wrote for its one node: no root, no peer
            copy_out(args.name, f"{ENV}/node-data/node1/topology.json", root / "genesis" / "topology.json")
            for key in ("vrf.skey", "kes.skey", "opcert.cert"):  # the node writes the evolved KES key back
                copy_out(args.name, f"{ENV}/pools-keys/pool{POOL}/{key}", root / "keys" / key,
                         0o600 if key == "kes.skey" else 0o400)
            classpath = freeze_classes(root)
            db = root / "scala-db"
            db.mkdir()
            db.chmod(0o777)
            sockets = root / "scala-sock"
            sockets.mkdir(mode=0o777)
            sockets.chmod(0o777)
            program = ["follow", "--genesis-dir", "/genesis", "--topology", "/genesis/topology.json",
                       "--query-port", str(QUERY_PORT), "--listen", f"127.0.0.1:{SCALA_PORT}", "--db", "/db",
                       "--local-socket", "/ipc/node.socket", "--forge", "--vrf-skey", "/keys/vrf.skey",
                       "--kes-skey", "/keys/kes.skey", "--opcert", "/keys/opcert.cert"]
            command = scala_container(args, root, classpath, "xyz.kd5ujc.scarab.node.Main", program,
                                      mounts=[f"{root / 'genesis'}:/genesis:ro", *database_mounts(db),
                                              f"{root / 'keys'}:/keys", f"{sockets}:/ipc"], name=names["scala"])
            command = command[:1] + container_labels("devnet", args.name) + command[1:]
            created.append(names["scala"])
            output = log.open("a")
            scala = subprocess.Popen(["docker", *command], stdout=output, stderr=subprocess.STDOUT, text=True)
            created.append(names["cli"])
            start_cli(args, root)
            print(json.dumps({"started": True, "systemStart": shelley["systemStart"], "magic": SOLO_MAGIC}),
                  flush=True)

            def blocks_made():
                if scala.poll() is not None:
                    raise SystemExit(f"the Scala node exited with {scala.returncode}; see {log}")
                on_chain = chain_view(read_log(log)[0])["onChain"]
                return len(on_chain) >= args.min_blocks and on_chain
            if not wait_until(blocks_made, args.first_blocks_timeout):
                raise SystemExit(f"the Scala node did not forge {args.min_blocks} blocks on its chain within "
                                 f"{args.first_blocks_timeout} s")
            sample()
            print(json.dumps({"forgedAlone": args.min_blocks, "tip": samples[-1]["tip"]}), flush=True)
            transaction = submit_transfer(args)
            print(json.dumps({"transaction": transaction}), flush=True)
            if "error" not in transaction:
                def landed():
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
                if scala.poll() is not None:
                    failures.append(f"the Scala node exited with {scala.returncode} during the observation window")
                    break
                reading = sample(window)
                print(json.dumps({"t": window[-1]["t"], "tip": reading and
                                  (reading["epoch"], reading["slot"], reading["block"])}), flush=True)
                left = stop - time.monotonic()
                if left <= 0:
                    break
                time.sleep(min(args.every, left))
            forger, unread = forging_counters(args.name, FETCH_FORGING)
            summary["forgerStats"] = forger["total"] if forger else unread
            if scala.poll() is not None:
                failures.append(f"the Scala node exited with {scala.returncode} before it was stopped")
            stopping = time.monotonic()
            docker("stop", "-t", str(STOP_SECONDS), names["scala"], check=False, timeout=STOP_SECONDS + 60)
            try:
                scala.wait(timeout=60)
            except subprocess.TimeoutExpired:
                failures.append("the Scala node's container did not end within 60 s of `docker stop`")
            stopped = round(time.monotonic() - stopping, 1)
            if stopped >= STOP_SECONDS:
                failures.append(f"the Scala node did not end within {STOP_SECONDS} s of SIGTERM ({stopped} s)")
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
                "tips": {"readings": len(samples), "longestStallSeconds": longest_stall(window),
                         "window": [[s["t"]] + ([s["tip"][k] for k in ("epoch", "slot", "block")] if s["tip"] else [])
                                    for s in window]},
                "transaction": transaction,
                "stop": {"seconds": stopped, "exitCode": scala.returncode},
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
        finally:
            if not completed and not failures:
                failures.append("the run ended before its verdict")
            summary["failures"] = failures
            summary["passed"] = completed and not failures
            if root.exists():
                (root / "solo-summary.json").write_text(json.dumps(summary, indent=2))
            print(json.dumps(summary, indent=2), flush=True)
    finally:
        # released whatever happened above: only what this run created, and the reference container unless --keep
        mine = [n for n in created if n != names["ref"] or not args.keep]
        if mine:
            docker("rm", "-f", *mine, check=False)
        if scala is not None:
            scala.wait()
        if output is not None:
            output.close()
        if not args.keep:
            shutil.rmtree(root / "classes", ignore_errors=True)
            shutil.rmtree(root / "keys", ignore_errors=True)
    raise SystemExit(0 if completed and not failures else 1)
