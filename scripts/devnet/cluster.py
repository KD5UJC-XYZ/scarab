# SPDX-License-Identifier: Apache-2.0
"""Starting, inspecting and removing the Haskell reference cluster (plain and era-walking)."""
import contextlib
import json
import os
import pathlib
import shutil
import signal
import subprocess
import sys
import threading
import time
import uuid
from datetime import datetime, timezone
from . import util
from cleanup import LABEL, container_labels
import jit_workaround
from .util import ENV, QUERIED_SOCKET, SINGLE_FOLLOWER, cache_dir, jdk_image, MAGIC, REFERENCE_IMAGE, REPO, TX, USER, adapt_reference_config, data_root, docker, in_ref, put_file, query, read_json, ref, without_resource_statistics


# Where `up --node-image` mounts the other images' `cardano-node` and `cardano-cli` binaries and the scripts that pick
# one per pool.
NODE_BIN = "/opt/node-bin"
OWN_NODE = "/opt/reference/bin/cardano-node"
OWN_CLI = "/opt/reference/bin/cardano-cli"
POOLS = (1, 2, 3)


def reference_args(name, node_bin=None):
    """The reference container. With `node_bin` (a directory of `install_node_images`), mounted read-only at NODE_BIN,
    `CARDANO_NODE` is its node dispatcher, so the pools it names run another release's node, and NODE_BIN comes first
    on the PATH, so a `cardano-cli` that names one of their sockets is that release's; cardano-testnet's own
    `CARDANO_CLI` stays the image's."""
    mount = [] if node_bin is None else ["-v", f"{node_bin}:{NODE_BIN}:ro"]
    node = OWN_NODE if node_bin is None else f"{NODE_BIN}/cardano-node"
    path = "/opt/reference/bin:/usr/local/bin:/usr/bin:/bin"
    return ["--name", ref(name), "--pull=never", *container_labels("devnet", name),
           "--cpus=3", "--memory=6g", "--user", USER,
           "--tmpfs", f"/work:rw,exec,size=2g,uid={os.getuid()},gid={os.getgid()}", *mount,
           "-e", f"PATH={path if node_bin is None else f'{NODE_BIN}:{path}'}",
           "-e", f"CARDANO_CLI={OWN_CLI}",
           "-e", f"CARDANO_NODE={node}",
           "--entrypoint", "/bin/sh", REFERENCE_IMAGE, "-c", "sleep infinity"]


def start_reference(name, node_bin=None):
    return docker("run", "-d", *reference_args(name, node_bin))


def node_images(values, pools=POOLS):
    """`up --node-image` values as {pool: image}: `IMAGE` names every pool, `N=IMAGE` pool N; a later value for a
    pool replaces an earlier one. Raises ValueError for a pool outside `pools` or an empty image."""
    chosen = {}
    for value in values or ():
        pool, named, image = value.partition("=")
        if not named:
            pool, image = "", value
        if not image or (named and pool not in {str(p) for p in pools}):
            raise ValueError(f"--node-image {value!r}: expected IMAGE or N=IMAGE with N one of {list(pools)}")
        chosen.update({p: image for p in pools} if not named else {int(pool): image})
    return chosen


def node_path(pool, images):
    """The `cardano-node` that pool `pool` runs inside the reference container."""
    return f"{NODE_BIN}/{pool}/cardano-node" if pool in images else OWN_NODE


def node_dispatcher(images):
    """The `CARDANO_NODE` script of a cluster whose pools in `images` run another image's node. cardano-testnet starts
    each pool with its directory `node-data/node<N>/` among the arguments; anything else, `--version` among it, runs
    the image's own node, so cardano-testnet writes the configuration of its own release."""
    arms = [f'  *node-data/node{pool}/*) exec {node_path(pool, images)} "$@" ;;' for pool in sorted(images)]
    return "\n".join(["#!/bin/sh", 'case "$*" in', *arms, "esac", f'exec {OWN_NODE} "$@"', ""])


def cli_path(pool, images):
    """The `cardano-cli` that queries pool `pool`'s node inside the reference container: its own release's."""
    return f"{NODE_BIN}/{pool}/cardano-cli" if pool in images else OWN_CLI


def cli_dispatcher(images):
    """The `cardano-cli` of a cluster whose pools in `images` run another image's node. It takes the socket a command
    reads: QUERIED_SOCKET, which a query through a proxy socket such as `pinnedquery`'s sets to the node behind it, else
    the last `--socket-path` among the arguments, which `cardano-cli` prefers to its environment, else
    `CARDANO_NODE_SOCKET_PATH`. Its directory is resolved as `cd` does (`.`, `..`, a relative path; links kept;
    `CDPATH` not consulted), and left as it is when it cannot be. If that is the socket of a pool in `images`, that
    release's `cardano-cli` runs, whose node-to-client versions and answers are the node's; anything else runs the
    image's own. The arguments are passed on as given."""
    arms = [f'  */socket/node{pool}/sock) exec {cli_path(pool, images)} "$@" ;;' for pool in sorted(images)]
    return "\n".join([
        "#!/bin/sh",
        f'socket="${{{QUERIED_SOCKET}:-}}"',
        'if [ -z "$socket" ]; then',
        "  previous=",
        '  for argument in "$@"; do',
        '    case "$previous" in --socket-path) socket="$argument" ;; esac',
        '    case "$argument" in --socket-path=*) socket="${argument#--socket-path=}" ;; esac',
        '    previous="$argument"',
        "  done",
        "fi",
        '[ -n "$socket" ] || socket="${CARDANO_NODE_SOCKET_PATH:-}"',
        'case "$socket" in',
        '  */*) directory="${socket%/*}"',
        '       directory=$(CDPATH= cd -- "${directory:-/}" 2>/dev/null && pwd) &&',
        '       socket="${directory%/}/${socket##*/}" ;;',
        '  ?*) socket="$(pwd)/$socket" ;;',
        "esac",
        'case "$socket" in', *arms, "esac",
        f'exec {OWN_CLI} "$@"', ""])


def extraction_container(name, pool):
    """The name of the container `up --node-image` copies pool `pool`'s `cardano-node` out of."""
    return f"{name}-extract-{pool}"


@contextlib.contextmanager
def terminated_as_exit():
    """Within the block, SIGTERM raises SystemExit(143), so that `finally` clauses run instead of the process ending
    at once; the previous handler is put back after. Only the main thread can set a handler; elsewhere nothing
    changes."""
    if threading.current_thread() is not threading.main_thread():
        yield
        return

    def stop(signum, _frame):
        raise SystemExit(128 + signum)
    previous = signal.signal(signal.SIGTERM, stop)
    try:
        yield
    finally:
        signal.signal(signal.SIGTERM, previous)


def remove_container(container, image, name, out=None):
    """Remove `container` if it exists. A failure, an exception of the removal itself included, is reported on `out`
    and not raised, so that it never replaces the error that ended the block; the container's label lets
    `cleanup.py --owner name` remove it later."""
    try:
        removed = docker("rm", "-f", container, check=False)
        gone = removed.returncode == 0 or "No such container" in removed.stderr
        problem = None if gone else removed.stderr.strip()
    except (OSError, subprocess.SubprocessError) as error:
        problem = repr(error)
    if problem:
        print(f"container {container} of {image} was not removed ({problem}); "
              f"`python3 scripts/cleanup.py --owner {name} --apply` removes it", file=out or sys.stderr, flush=True)


@contextlib.contextmanager
def created_container(name, image, pool, out=None):
    """A container of `image` that never runs, named `extraction_container(name, pool)` and labelled as devnet
    `name`'s and with an id of this call's own. It is created inside the guarded block, and the block's end removes
    the containers that carry that id, so an interruption at any point (before `docker create` returns included) or a
    SIGTERM still removes it, and a `create` refused because another run holds the name (the same devnet name under
    another data directory) removes nothing of that run's; `down` removes one that a SIGKILL left."""
    container = extraction_container(name, pool)
    own = f"{LABEL}.invocation={uuid.uuid4().hex}"
    with terminated_as_exit():
        try:
            docker("create", "--pull=never", "--name", container, *container_labels("devnet", name), "--label", own,
                   image, "/bin/true")
            yield container
        finally:
            try:
                listed = docker("ps", "-aq", "--no-trunc", "--filter", f"label={own}", check=False)
                problem = None if listed.returncode == 0 else listed.stderr.strip()
            except (OSError, subprocess.SubprocessError) as error:
                listed, problem = None, repr(error)
            if problem is not None:
                # the name alone may be another run's: nothing is removed by it
                print(f"the container {container} of {image} could not be looked up ({problem}); "
                      f"`python3 scripts/cleanup.py --owner {name} --apply` removes it", file=out or sys.stderr, flush=True)
            else:
                for each in listed.stdout.split():
                    remove_container(each, image, name, out)


def install_node_images(name, root, images):
    """Copy the `cardano-node` and `cardano-cli` of each image in `images` ({pool: image}) to `root/node-bin/<pool>/`,
    beside the dispatchers, and return that directory, to mount at NODE_BIN."""
    target = root / "node-bin"
    for pool, image in images.items():
        (target / str(pool)).mkdir(parents=True)
        with created_container(name, image, pool) as created:
            docker("cp", f"{created}:{OWN_NODE}", str(target / str(pool) / "cardano-node"))
            docker("cp", f"{created}:{OWN_CLI}", str(target / str(pool) / "cardano-cli"))
    for tool, script in (("cardano-node", node_dispatcher(images)), ("cardano-cli", cli_dispatcher(images))):
        put = target / tool
        put.write_text(script)
        put.chmod(0o755)
    return target


def up(args):
    root = data_root(args.name)
    if root.exists():
        raise SystemExit(f"{root} exists; run `devnet.py down` first")
    try:
        images = node_images(getattr(args, "node_image", None))
    except ValueError as error:
        raise SystemExit(str(error))
    (root / "genesis").mkdir(parents=True)
    start_reference(args.name, install_node_images(args.name, root, images) if images else None)
    in_ref(args.name, f"cardano-testnet create-env --num-pool-nodes 3 --testnet-magic {MAGIC} "
                      f"--output {ENV} > /work/create-env.log 2>&1")
    adapt_reference_config(args.name, f"{ENV}/configuration.yaml")
    logic = getattr(args, "tx_submission_logic", None)
    if logic:
        from .reference_tracing import with_tx_submission_logic
        config = with_tx_submission_logic(read_json(args.name, f"{ENV}/configuration.yaml"), logic)
        put_file(args.name, f"{ENV}/configuration.yaml", json.dumps(config, indent=2))
    ports = {n: int(in_ref(args.name, f"cat {ENV}/node-data/node{n}/port").stdout) for n in (1, 2, 3)}
    (root / "ports.json").write_text(json.dumps(ports))
    docker("exec", "-d", ref(args.name), "/bin/sh", "-c",
           f"cd {ENV} && cardano-testnet cardano --node-env {ENV} > /work/cluster.log 2>&1")
    deadline = time.monotonic() + 120
    while time.monotonic() < deadline:
        try:
            tip = query(args.name, "tip")
            if tip.get("block", 0) > 0:
                # Copy genesis only now: starting the cluster rewrites systemStart. Bytes must be
                # exact because the initial Praos nonce is the hash of the Shelley genesis file.
                for f in ["shelley-genesis.json", "byron-genesis.json", "alonzo-genesis.json",
                          "conway-genesis.json", "configuration.yaml"]:
                    raw = subprocess.run(["docker", "exec", ref(args.name), "cat", f"{ENV}/{f}"],
                                         capture_output=True, check=True).stdout
                    (root / "genesis" / f).write_bytes(raw)
                nodes = {n: in_ref(args.name, f"{node_path(n, images)} --version").stdout.splitlines()[0]
                         for n in POOLS}
                (root / "nodes.json").write_text(json.dumps(nodes))
                print(json.dumps({"up": True, "ports": ports, "tip": tip, "root": str(root), "nodes": nodes}))
                return
        except (SystemExit, json.JSONDecodeError):
            pass
        time.sleep(2)
    raise SystemExit("reference cluster produced no block within 120 s; see /work/cluster.log")


# ---------------------------------------------------------------- era-walking cluster

# One epoch per step after the Byron epochs: (era, protocol major version at the start of the epoch).
# Alonzo and Babbage get a second epoch because each spans two protocol versions on mainnet.
ERA_PLAN = [("shelley", 2), ("allegra", 3), ("mary", 4), ("alonzo", 5), ("alonzo", 6),
            ("babbage", 7), ("babbage", 8), ("conway", 9)]


def era_plan(args):
    """ERA_PLAN with `--shelley-epochs` epochs at protocol 2. The pools produce blocks from the third
    epoch (the overlay is switched off in the second, the pool distribution lags two boundaries), so
    with three Shelley epochs the pre-Allegra reward rules pay out: blocks of epoch 3, the update made
    in epoch 4 under the epoch 3 parameters (protocol 2), paid at the boundary into epoch 5. With
    `--final-era`, the plan ends with that era's last step and the chain stays in it."""
    n = getattr(args, "shelley_epochs", 1)
    plan = [ERA_PLAN[0]] * n + ERA_PLAN[1:]
    final = getattr(args, "final_era", None)
    if final:
        plan = plan[:max(i for i, (era, _) in enumerate(plan) if era == final) + 1]
    return plan


def place_hard_forks(config, plan, byron_epochs):
    """The node configuration with a `Test<Era>HardForkAtEpoch` at the first epoch of each era of `plan`, and
    none for an era the plan does not reach."""
    first = {}
    for i, (era, _) in enumerate(plan):
        first.setdefault(era, byron_epochs + i)
    placed = dict(config)
    for era in ("shelley", "allegra", "mary", "alonzo", "babbage", "conway"):
        if era in first:
            placed[f"Test{era.capitalize()}HardForkAtEpoch"] = first[era]
        else:
            placed.pop(f"Test{era.capitalize()}HardForkAtEpoch", None)
    return placed


STABILITY_FACTOR = 6  # a protocol-parameter update must land 2 * 3k/f slots before the epoch ends


def era_tip(name, node=1):
    r = in_ref(name, f"cardano-cli query tip {util.SOCKET.replace('node1', f'node{node}')}")
    return json.loads(r.stdout)


def prepare_eras_env(name, args):
    """Rewrite the generated Conway-only environment so the chain starts in Byron and walks the eras.

    cardano-testnet itself cannot supervise a Byron start (its block watcher aborts with "Byron era is
    not supported"), so this only borrows `create-env` and the node command lines.
    """
    in_ref(name, f"cardano-testnet create-env --num-pool-nodes 3 --testnet-magic {MAGIC} "
                 f"--epoch-length {args.epoch_length} --active-slots-coeff {args.active_slots_coeff} "
                 f"--output {ENV} > /work/create-env.log 2>&1")
    start = int(time.time()) + 10
    config = without_resource_statistics(
        name, place_hard_forks(read_json(name, f"{ENV}/configuration.yaml"), era_plan(args), args.byron_epochs))
    put_file(name, f"{ENV}/configuration.yaml", json.dumps(config, indent=2))
    byron = read_json(name, f"{ENV}/byron-genesis.json")
    byron["startTime"] = start
    byron["blockVersionData"]["slotDuration"] = str(args.byron_slot_ms)
    put_file(name, f"{ENV}/byron-genesis.json", json.dumps(byron, indent=2))
    shelley = read_json(name, f"{ENV}/shelley-genesis.json")
    shelley.pop("extraConfig")  # funds and pools are only read from here when the chain starts in Conway
    shelley["systemStart"] = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(start))
    shelley["protocolParams"]["protocolVersion"] = {"major": ERA_PLAN[0][1], "minor": 0}
    shelley["protocolParams"]["minUTxOValue"] = getattr(args, "min_utxo_value", 0)
    # The overlay (decentralisation = 1) is the only block source until the pools hold stake, so the
    # genesis delegates are the pool operators themselves: the same cold, VRF and KES keys serve both.
    delegs = {}
    for n in (1, 2, 3):
        genesis_hash = in_ref(name, f"cardano-cli conway genesis key-hash --verification-key-file "
                                    f"{ENV}/genesis-keys/genesis{n}/key.vkey").stdout.strip()
        pool_hash = in_ref(name, f"cardano-cli conway stake-pool id --output-format hex --cold-verification-key-file "
                                 f"{ENV}/pools-keys/pool{n}/cold.vkey").stdout.strip()
        vrf_hash = in_ref(name, f"cardano-cli conway node key-hash-VRF --verification-key-file "
                                f"{ENV}/pools-keys/pool{n}/vrf.vkey").stdout.strip()
        delegs[genesis_hash] = {"delegate": pool_hash, "vrf": vrf_hash}
    shelley["genDelegs"] = delegs
    put_file(name, f"{ENV}/shelley-genesis.json", json.dumps(shelley, indent=2))
    return shelley


def start_nodes(name, which=(1, 2, 3)):
    ports = {}
    for n in which:
        ports[n] = int(in_ref(name, f"cat {ENV}/node-data/node{n}/port").stdout)
        in_ref(name, f"mkdir -p {ENV}/socket/node{n}")
        pool = f"{ENV}/pools-keys/pool{n}"
        docker("exec", "-d", ref(name), "/bin/sh", "-c",
               f"cd {ENV} && exec \"$CARDANO_NODE\" run --config {ENV}/configuration.yaml "
               f"--topology {ENV}/node-data/node{n}/topology.json --database-path {ENV}/node-data/node{n}/db "
               f"--shelley-kes-key {pool}/kes.skey --shelley-vrf-key {pool}/vrf.skey "
               f"--shelley-operational-certificate {pool}/opcert.cert "
               f"--byron-delegation-certificate {pool}/byron-delegation.cert "
               f"--byron-signing-key {pool}/byron-delegate.key "
               f"--socket-path {ENV}/socket/node{n}/sock --port {ports[n]} --host-addr 127.0.0.1 "
               f"> /work/node{n}.log 2>&1")
    return ports



def listening_ports(proc_net_tcp):
    """The local ports in the LISTEN state (`0A`) of a `/proc/net/tcp` text."""
    ports = set()
    for line in proc_net_tcp.splitlines()[1:]:
        fields = line.split()
        if len(fields) > 3 and fields[3] == "0A":
            ports.add(int(fields[1].rsplit(":", 1)[1], 16))
    return ports


def wait_listening(name, ports, seconds=120):
    """Wait until each of `ports` is listening in the reference container's network namespace. Read from
    `/proc/net/tcp`, so no probe connection reaches the nodes. A node dialled before it listens refuses the
    connection, and the dialler's backoff can outlast its first leader slot, after which it forges a fork from
    genesis (issue 609)."""
    deadline = time.monotonic() + seconds
    pending = set(ports)
    while time.monotonic() < deadline:
        pending -= listening_ports(in_ref(name, "cat /proc/net/tcp").stdout)
        if not pending:
            return
        time.sleep(0.2)
    raise SystemExit(f"the reference nodes did not listen on {sorted(pending)} within {seconds} s")


class EraWalkFailed(SystemExit):
    """The era walk cannot follow its plan: it missed a planned epoch, no tip could be read, or the chain stopped
    growing. The walk ends with this reason instead of waiting for an epoch that has passed (#1113); a run that
    meets it fails, never passes (CNF-2)."""


class EraDriver:
    """Submits the transactions that move the chain through the eras and records each transition.

    Shelley: one transaction spends the Byron genesis balances into three staked addresses and
    registers three pools. The update proposals then raise the protocol version once per epoch (the
    Test<Era>HardForkAtEpoch flags place the era boundaries, the proposals make the ledger report the
    matching version) and, in the Allegra epoch, switch off the overlay so the pools take over.
    """

    def __init__(self, args, shelley):
        self.args, self.name = args, args.name
        self.plan = era_plan(args)
        self.key_deposit = shelley["protocolParams"]["keyDeposit"]
        self.epoch_length = shelley["epochLength"]
        self.pool_deposit = shelley["protocolParams"]["poolDeposit"]
        self.done = set()
        self.on_pools_ready = None
        self.timeline = []
        self.last_block = None
        self.protocol = {}
        self.address = {n: in_ref(self.name, f"cardano-cli conway address build --testnet-magic {MAGIC} "
                                             f"--payment-verification-key-file {ENV}/stake-delegators/delegator{n}/payment.vkey "
                                             f"--stake-verification-key-file {ENV}/stake-delegators/delegator{n}/staking.vkey"
                                  ).stdout.strip() for n in (1, 2, 3)}
        in_ref(self.name, f"mkdir -p {TX}")

    def utxo(self, address):
        out = in_ref(self.name, f"cardano-cli query utxo --address {address} {util.SOCKET} --output-json").stdout
        return {k: v["value"]["lovelace"] for k, v in json.loads(out).items()}

    def submit(self, era, build, label):
        """Build with `compatible <era> ... signed-transaction`, submit, and wait for the inputs to be spent."""
        r = in_ref(self.name, f"{build} && cardano-cli conway transaction submit {util.SOCKET} --tx-file {TX}/{label}.tx")
        return r

    def byron_inputs(self):
        inputs = []
        for n in (1, 2, 3):
            raw = f"{ENV}/pools-keys/pool{n}/byron-delegate.key"
            key = f"{TX}/byron{n}.skey"  # the raw delegate key as a Byron payment text envelope, for bootstrap witnesses
            in_ref(self.name, f"cardano-cli key convert-byron-key --byron-payment-key-type "
                              f"--byron-signing-key-file {raw} --out-file {key}")
            addr = in_ref(self.name, f"cardano-cli byron key signing-key-address --byron-formats --testnet-magic {MAGIC} "
                                     f"--secret {raw}").stdout.splitlines()[0].strip()
            (txin, lovelace), = self.utxo(addr).items()
            inputs.append((txin, lovelace, key, addr))
        return inputs

    def setup_pools(self, era):
        """Spend the Byron balances into three base addresses; register stake keys, pools, delegations."""
        inputs = self.byron_inputs()
        fee = 300_000
        deposits = 3 * self.key_deposit + 3 * self.pool_deposit
        spendable = sum(i[1] for i in inputs) - fee - deposits
        outs = [spendable // 3 + spendable % 3, spendable // 3, spendable // 3]
        certs = []
        cli = f"cardano-cli compatible {era}"
        # --cross-rewards: pool 1 pays its leader reward to delegator 2 (a member of pool 2, which delegator 1
        # owns) and pool 2 pays to delegator 3 (who owns and leads pool 3), so accounts earn several rewards
        cross = getattr(self.args, "cross_rewards", False)
        owner_of = {1: 1, 2: 1, 3: 3} if cross else {1: 1, 2: 2, 3: 3}
        reward_of = {1: 2, 2: 3, 3: 3} if cross else {1: 1, 2: 2, 3: 3}
        for n in (1, 2, 3):
            d, pool = f"{ENV}/stake-delegators/delegator{n}", f"{ENV}/pools-keys/pool{n}"
            owner = f"{ENV}/stake-delegators/delegator{owner_of[n]}"
            reward = f"{ENV}/stake-delegators/delegator{reward_of[n]}"
            in_ref(self.name, f"{cli} stake-address registration-certificate --stake-verification-key-file {d}/staking.vkey "
                              f"--out-file {TX}/reg{n}.cert && "
                              f"{cli} stake-pool registration-certificate --cold-verification-key-file {pool}/cold.vkey "
                              f"--vrf-verification-key-file {pool}/vrf.vkey --pool-pledge 0 --pool-cost 0 "
                              f"--pool-margin {getattr(self.args, 'pool_margin', '0')} "
                              f"--pool-reward-account-verification-key-file {reward}/staking.vkey "
                              f"--pool-owner-stake-verification-key-file {owner}/staking.vkey --testnet-magic {MAGIC} "
                              f"--out-file {TX}/pool{n}.cert && "
                              f"{cli} stake-address stake-delegation-certificate --stake-verification-key-file {d}/staking.vkey "
                              f"--cold-verification-key-file {pool}/cold.vkey --out-file {TX}/deleg{n}.cert")
        for kind in ("reg", "pool", "deleg"):
            certs += [f"--certificate-file {TX}/{kind}{n}.cert" for n in (1, 2, 3)]
        signers = [f"--signing-key-file {i[2]} --address {i[3]}" for i in inputs]
        signers += [f"--signing-key-file {ENV}/stake-delegators/delegator{n}/staking.skey" for n in (1, 2, 3)]
        signers += [f"--signing-key-file {ENV}/pools-keys/pool{n}/cold.skey" for n in (1, 2, 3)]
        build = (f"{cli} transaction signed-transaction {' '.join('--tx-in ' + i[0] for i in inputs)} "
                 f"{' '.join(f'--tx-out {self.address[n]}+{outs[n - 1]}' for n in (1, 2, 3))} "
                 f"{' '.join(certs)} {' '.join(signers)} --testnet-magic {MAGIC} --fee {fee} --out-file {TX}/setup.tx")
        r = self.submit(era, build, "setup")
        if r.returncode != 0:
            raise SystemExit(f"pool setup transaction failed: {r.stderr.strip()[:600]}")
        self.wait_spent(self.address[1], None, [i[0] for i in inputs])
        if self.on_pools_ready:
            self.on_pools_ready()

    def wait_spent(self, address, _unused, spent, timeout=60):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            utxo = self.utxo(self.address[1]) if address == self.address[1] else self.utxo(address)
            if utxo and not any(s in utxo for s in spent):
                return
            time.sleep(0.5)
        raise SystemExit("transaction was not confirmed within 60 s")

    def propose(self, era, epoch, major, decentralise):
        """One update proposal from all three genesis delegates, adopted at the next epoch boundary."""
        cli = f"cardano-cli compatible {era}"
        keys = " ".join(f"--genesis-verification-key-file {ENV}/genesis-keys/genesis{n}/key.vkey" for n in (1, 2, 3))
        extra = " --decentralization-parameter 0" if decentralise else ""
        if major == 7:
            # create-env starts in Conway and places V2 in extraConfig; real hard forks do not
            # read that testnet-only field. Install V2 in the protocol-6 proposal so the first
            # Babbage epoch can evaluate it. Retain the original V1 model in the same update.
            genesis = read_json(self.name, f"{ENV}/alonzo-genesis.json")
            models = {**genesis["costModels"], "PlutusV2": genesis["extraConfig"]["costModels"]["PlutusV2"]}
            put_file(self.name, f"{TX}/babbage-cost-models.json", json.dumps(models))
            extra += f" --cost-model-file {TX}/babbage-cost-models.json"
        # a step that stays at the same protocol version proposes only the parameter change
        version = f"--protocol-major-version {major} --protocol-minor-version 0" if major else ""
        in_ref(self.name, f"{cli} governance action create-protocol-parameters-update --epoch {epoch} {keys} "
                          f"{version}{extra} --out-file {TX}/pp{major or 'same'}-{epoch}.proposal")
        (txin, lovelace), = sorted(self.utxo(self.address[1]).items(), key=lambda kv: -kv[1])[:1]
        fee = 300_000
        signers = [f"--signing-key-file {ENV}/stake-delegators/delegator1/payment.skey"]
        signers += [f"--signing-key-file {ENV}/pools-keys/pool{n}/cold.skey" for n in (1, 2, 3)]
        build = (f"{cli} transaction signed-transaction --tx-in {txin} --tx-out {self.address[1]}+{lovelace - fee} "
                 f"--update-proposal-file {TX}/pp{major or 'same'}-{epoch}.proposal {' '.join(signers)} --testnet-magic {MAGIC} "
                 f"--fee {fee} --out-file {TX}/pp{major or 'same'}-{epoch}.tx")
        r = self.submit(era, build, f"pp{major or 'same'}-{epoch}")
        if r.returncode != 0:
            raise SystemExit(f"update proposal for protocol {major} failed: {r.stderr.strip()[:600]}")
        self.wait_spent(self.address[1], None, [txin])

    def proposal(self, index):
        """The update proposal planned epoch `index` submits, as `(major, decentralise)` with `major` None when the
        version stays, or None when it submits none."""
        plan = self.plan
        if index + 1 >= len(plan):
            return None
        decentralise = index == 1
        major = plan[index + 1][1]
        if major == plan[index][1] and not decentralise:
            return None
        return (major if major != plan[index][1] else None, decentralise)

    def acts_in(self, index):
        """Whether the walk must see planned epoch `index`: the pools are set up in the first, a proposal is submitted
        in some, and the walk ends in the last. Any other epoch may pass unseen."""
        return index == 0 or index == len(self.plan) - 1 or self.proposal(index) is not None

    def step(self, tip):
        """Act on one tip observation; return True once the final era's first block is seen."""
        era, epoch = tip["era"].lower(), tip["epoch"]
        index = epoch - self.args.byron_epochs
        if not self.timeline or self.timeline[-1]["era"] != era:
            self.timeline.append({"era": era, "epoch": epoch, "slot": tip["slot"], "block": tip["block"],
                                  "hash": tip["hash"], "previousBlock": self.last_block})
            print(json.dumps({"era": era, "epoch": epoch, "slot": tip["slot"], "hash": tip["hash"]}), flush=True)
        if index < 0 or ("epoch", epoch) in self.done:
            return False
        # an epoch the walk must act in cannot be made good once it has passed unseen, nor can a tip past the plan
        missed = [self.args.byron_epochs + i for i in range(min(index, len(self.plan)))
                  if self.acts_in(i) and ("epoch", self.args.byron_epochs + i) not in self.done]
        if missed:
            raise EraWalkFailed(f"the era walk missed planned epoch {missed[0]}: the first tip seen after it is {tip}")
        if index >= len(self.plan):
            raise EraWalkFailed(f"the era walk passed its plan's last epoch, {self.args.byron_epochs + len(self.plan) - 1}, "
                                f"without reaching {self.plan[-1][0]}: {tip}")
        self.done.add(("epoch", epoch))
        pv = json.loads(in_ref(self.name, f"cardano-cli query protocol-parameters {util.SOCKET}").stdout)["protocolVersion"]
        self.protocol[epoch] = pv["major"]
        print(json.dumps({"epoch": epoch, "era": era, "protocolMajor": pv["major"]}), flush=True)
        if index == 0:
            self.setup_pools(era)
        proposal = self.proposal(index)
        if proposal is not None:
            if tip["slotInEpoch"] > self.epoch_length - STABILITY_FACTOR * 5 / self.args.active_slots_coeff - 20:
                raise SystemExit(f"epoch {epoch} is too far gone to submit an update proposal: {tip}")
            major, decentralise = proposal
            self.propose(era, epoch, major, decentralise=decentralise)
        return index == len(self.plan) - 1 and era == self.plan[-1][0]


def schedule_seconds(args, byron, shelley):
    """How long the chain takes from its start to the end of the plan's last epoch, read from its genesis files: the
    Byron epochs (10k slots each) and the planned Shelley-based ones."""
    byron_epoch = 10 * byron["protocolConsts"]["k"] * int(byron["blockVersionData"]["slotDuration"]) / 1000
    return args.byron_epochs * byron_epoch + len(era_plan(args)) * shelley["epochLength"] * shelley["slotLength"]


def walk(args, driver, read_tip, bound, on_tick=None, clock=time.monotonic, pause=time.sleep):
    """Feed `driver` the tip until its plan is done. It ends with `EraWalkFailed` when no tip can be read, or the chain
    does not grow, for `args.stall_seconds`; when the driver misses an epoch it must act in; and when the walk is not
    done within `bound` seconds, whatever the tips say (#1113). The bound is checked between steps: each command a step
    runs has a timeout of its own (`in_ref`'s 60 s, `wait_spent`'s 60 s), so a walk overruns it by at most one step,
    and a walk whose last step reaches the plan's end has finished, however long that step took."""
    start = read = grew = clock()
    last = None
    while True:
        if clock() - start > bound:
            raise EraWalkFailed(f"the era walk did not finish within {bound:.0f} s, the era schedule's length and the "
                                f"stall bound" + (f"; the last tip was {last}" if last else ""))
        try:
            tip = read_tip()
        except (SystemExit, json.JSONDecodeError, subprocess.TimeoutExpired):
            tip = None
        if tip is None or "slot" not in tip:
            if clock() - read > args.stall_seconds:
                raise EraWalkFailed(f"no tip could be read for {args.stall_seconds} s"
                                    + (f"; the last was {last}" if last else ""))
            pause(0.5)
            continue
        read = clock()
        if last is None or tip["block"] != last["block"]:
            grew = read
        elif read - grew > args.stall_seconds:
            raise EraWalkFailed(f"no new block for {args.stall_seconds} s at {tip}")
        if on_tick:
            on_tick(tip)
        finished = driver.step(tip)
        driver.last_block = tip["block"]
        last = tip
        if finished:
            return
        pause(0.4)


def up_eras(args, on_nodes_up=None, on_pools_ready=None, on_tick=None, start_pools=None, acquire=None):
    """Start the era-walking cluster and drive it to the first Conway block. `on_nodes_up(root)` runs
    once the nodes answer (the e2e starts its follower there) and `on_pools_ready(driver)` once the
    pools are registered (the e2e starts its load there)."""
    root = data_root(args.name)
    if acquire is None:
        if root.exists():
            raise SystemExit(f"{root} exists; run `devnet.py down` first")
        (root / "genesis").mkdir(parents=True)
        start_reference(args.name)
    else:
        acquire(args.name, root)
    shelley = prepare_eras_env(args.name, args)
    ports = (start_pools or start_nodes)(args.name)
    (root / "ports.json").write_text(json.dumps(ports))
    deadline = time.monotonic() + 90
    while True:
        try:
            era_tip(args.name)
            break
        except (SystemExit, json.JSONDecodeError, subprocess.TimeoutExpired):
            if time.monotonic() > deadline:
                raise SystemExit("reference nodes did not answer queries within 90 s; see /work/node1.log")
            time.sleep(1)
    for f in ["shelley-genesis.json", "byron-genesis.json", "alonzo-genesis.json",
              "conway-genesis.json", "configuration.yaml"]:
        raw = subprocess.run(["docker", "exec", ref(args.name), "cat", f"{ENV}/{f}"],
                             capture_output=True, check=True).stdout
        (root / "genesis" / f).write_bytes(raw)
    driver = EraDriver(args, shelley)
    if on_pools_ready:
        driver.on_pools_ready = lambda: on_pools_ready(driver)
    if on_nodes_up:
        on_nodes_up(root)
    byron = json.loads((root / "genesis" / "byron-genesis.json").read_text())
    walk(args, driver, lambda: era_tip(args.name), schedule_seconds(args, byron, shelley) + args.stall_seconds, on_tick)
    summary = {"up": True, "root": str(root), "ports": ports, "eras": driver.timeline,
               "protocolMajorByEpoch": driver.protocol}
    (root / "eras.json").write_text(json.dumps(summary, indent=2))
    print(json.dumps(summary))


def tip(args):
    print(json.dumps(query(args.name, "tip", args.node)))


def class_sources(previous=None):
    """The checkout's runtime classpath, as its Docker build wrote it, and the compiled classes it names, as
    (module, directory); refused when the build has not written the one or the other. Reads only, so a scenario can
    ask before it starts a cluster. `previous` as in `freeze_classes`."""
    written = REPO / "node/target/runtime-classpath.txt"
    if not written.is_file():
        raise SystemExit(f"no {written}; run node/runtimeClasspathFile in the checkout's Docker build")
    classpath = written.read_text().strip().split(":")
    sources = []
    for entry in classpath:
        if entry.endswith("/classes"):
            path = pathlib.PurePosixPath(entry)
            if not path.is_relative_to("/work"):
                raise SystemExit(f"classpath classes must be built under /work: {entry}; "
                                 "run node/runtimeClasspathFile in the checkout's Docker build")
            relative = path.relative_to("/work")
            module = relative.parts[0]
            source = pathlib.Path(previous) / module if previous else REPO / relative
            if not source.is_dir() or not any(source.rglob("*.class")):
                raise SystemExit(f"missing compiled classes: {source}; "
                                 "run node/runtimeClasspathFile in the checkout's Docker build")
            sources.append((module, source))
    if not sources:
        raise SystemExit("runtime classpath contains no compiled classes; run node/runtimeClasspathFile")
    return classpath, sources


def freeze_classes(root, previous=None, frozen=None):
    """Copy the compiled classes so later builds cannot change code under a running node.

    Returns the container classpath (the copy is mounted at /run/classes). With `previous`, the
    directory of a copy made earlier (`<run dir>/classes` of a run of another build) is used instead of the
    checkout's classes, for explicit comparisons of pinned builds. This does not imply that the
    current node supports an earlier build's persisted formats; snapshot retirement is independent.
    The copy goes to `frozen`, `<run dir>/classes` by default; it is replaced, so two nodes that run at once
    each need a directory of their own (`scala_container`'s `classes`).
    """
    classpath, sources = class_sources(previous)
    frozen = frozen if frozen is not None else root / "classes"
    shutil.rmtree(frozen, ignore_errors=True)
    for module, source in sources:
        shutil.copytree(source, frozen / module)
    entries = []
    for entry in classpath:
        if entry.endswith("/classes"):
            module = entry[len("/work/"):].split("/")[0]
            entries.append(f"/run/classes/{module}")
        else:
            entries.append(entry)
    return ":".join(entries)


def database_mounts(db):
    """Bind the database and the same stable sibling lease used by host-side commands.

    `/db` has an unwritable container parent; binding the lease explicitly preserves coordination
    with an offline tool that opens the host database path without granting access to its parent.
    """
    canonical = db.resolve()
    lock = canonical.with_name(f".{canonical.name}.scarab-lock")
    with lock.open("a"):
        pass
    return [f"{db}:/db", f"{lock}:/.db.scarab-lock"]


def scala_container(args, root, classpath, main_class, program_args, mounts=(), name=None, cpus=None, classes=None):
    """`docker run` arguments for a JVM of the frozen classes in the reference network namespace.

    The container gets `cpus` CPUs, else `--scala-cpus` of the scenario, else 2. The frozen classes are those of
    `classes`, `<run dir>/classes` by default (`freeze_classes`).
    """
    cpus = cpus if cpus is not None else getattr(args, "scala_cpus", 2)
    # MALLOC_ARENA_MAX=2: glibc's per-thread arenas fragment (roadmap K6); also set in the image
    command = ["run", "--rm", "--pull=never", "--network", f"container:{ref(args.name)}",
               f"--cpus={cpus}", "--memory=2g", "--user", USER, "-e", "MALLOC_ARENA_MAX=2",
               "-v", f"{REPO}:/work:ro", "-v", f"{cache_dir()}:/work/.cache:ro",
               "-v", f"{classes if classes is not None else root / 'classes'}:/run/classes:ro"]
    if name:
        command += ["--name", name]
    for mount in mounts:
        command += ["-v", mount]
    # G1 with a short pause goal also with one CPU, where the JVM would pick the serial collector:
    # a collector pause stops every thread, so it is the timers' lateness (roadmap D8).
    # Scala 3.3's lazy vals use sun.misc.Unsafe, on which Java 25 warns (docker/candidate.Dockerfile);
    # from a classpath the JAR's Enable-Native-Access attribute does not apply, so the flag says it.
    # The JIT workaround of #1521 (jit_workaround.py): every JVM that runs Scarab's code takes it.
    jvm = ["-Xmx768m", "-XX:+UseG1GC", "-XX:MaxGCPauseMillis=20",
           "--sun-misc-unsafe-memory-access=allow", "--enable-native-access=ALL-UNNAMED", *jit_workaround.OPTIONS]
    return command + ["--entrypoint", "java", jdk_image(), *jvm, "-cp", classpath, main_class, *program_args]


# ---------------------------------------------------------------- evidence a failed run keeps

EVIDENCE_BYTES = 8_000_000  # each end of a native log a failed run keeps: a bootstrap stall is at its start
EVIDENCE_SECONDS = 300  # the whole capture's budget: a run that already failed must not wait on a wedged daemon
# the three nodes' own logs and the `create-env` run that wrote their genesis; the plain `up` path also writes
# `cluster.log`, which a `cardano-testnet`-supervised cluster has and the era walk does not
NATIVE_LOGS = ("node1.log", "node2.log", "node3.log", "create-env.log")


def log_copy_script(path):
    """Shell that writes one log of the reference container to stdout: whole when it is at most twice
    `EVIDENCE_BYTES`, else its head, a line saying how much is missing, and its tail. The head matters: a
    bootstrap stall is diagnosed at the start of the log, which a tail alone loses (#293)."""
    limit = 2 * EVIDENCE_BYTES
    return (f"n=$(wc -c < {path}) || exit 1; "
            f"if [ \"$n\" -le {limit} ]; then cat {path}; else "
            f"head -c {EVIDENCE_BYTES} {path}; printf '\\n[%s of %s bytes omitted]\\n' $((n - {limit})) $n; "
            f"tail -c {EVIDENCE_BYTES} {path}; fi")


def _native_observations(name, deadline):
    """What the cluster itself still says about the run, before it is removed: the container's state, each node's
    tip answer (or the error), and the clock and era plan the nodes started from - what a chain stalled at the
    initial Byron EBB is measured against. Each part is best effort; a part that cannot be read is an error, and
    no read waits past `deadline`.

    Every value here is read from a file or a command that a stalled cluster may have left half-written, so a
    part is never trusted to have the shape it should: a genesis that parses to `null` is an error for that part,
    not an exception out of the capture."""
    def shell(argv):
        """(stdout, None), or (None, why) when the command cannot be run or fails."""
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            return None, "capture time budget spent"
        try:
            r = subprocess.run(argv, capture_output=True, text=True, timeout=max(1, min(60, remaining)))
        except (OSError, subprocess.SubprocessError) as error:
            return None, repr(error)
        return (r.stdout, None) if r.returncode == 0 else (None, (r.stderr or r.stdout).strip() or f"exit {r.returncode}")

    def read(path):
        out, error = shell(["docker", "exec", ref(name), "cat", path])
        if out is None:
            raise OSError(f"{path}: {error}")
        value = json.loads(out)
        if not isinstance(value, dict):
            raise ValueError(f"{path}: not a JSON object")
        return value

    observations = {"readAt": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")}
    out, error = shell(["docker", "inspect", "--format", "{{.State.Status}} {{.State.StartedAt}}", ref(name)])
    observations["container"] = out.strip() if out and out.strip() else {"error": error or "no state answered"}
    observations["nodes"] = {}
    for n in (1, 2, 3):
        out, error = shell(["docker", "exec", ref(name), "cardano-cli", "conway", "query", "tip",
                            "--testnet-magic", str(MAGIC), "--socket-path", f"{ENV}/socket/node{n}/sock"])
        try:
            observations["nodes"][f"node{n}"] = json.loads(out) if out is not None else {"error": error}
        except ValueError:
            observations["nodes"][f"node{n}"] = {"unparsed": out}
    observations["startup"] = _startup(name, read)
    return observations


def _startup(name, read):
    """The clock and era plan the reference nodes started from.

    Each file is read on its own, because this runs against a cluster that may still be writing: a genesis that
    parses to `null`, or a `configuration.yaml` that is still the YAML `create-env` writes before it rewrites it,
    must cost only its own part - the start times are what a chain stalled at the initial EBB is measured
    against."""

    def part(path):
        """(value, None), or ({}, why) when that file cannot be read as a JSON object."""
        try:
            return read(path), None
        except Exception as error:  # a half-written file can fail as anything; it must not cost the other parts
            return {}, repr(error)

    shelley, shelley_error = part(f"{ENV}/shelley-genesis.json")
    byron, byron_error = part(f"{ENV}/byron-genesis.json")
    config, config_error = part(f"{ENV}/configuration.yaml")
    started = {}
    for label, error in (("shelley", shelley_error), ("byron", byron_error), ("config", config_error)):
        if error is not None:
            started[f"{label}Error"] = error
    if shelley_error is None:
        started.update({
            "shelleySystemStart": shelley.get("systemStart"), "slotLength": shelley.get("slotLength"),
            "epochLength": shelley.get("epochLength"), "activeSlotsCoeff": shelley.get("activeSlotsCoeff"),
            "securityParam": shelley.get("securityParam"),
            "protocolMajor": ((shelley.get("protocolParams") or {}).get("protocolVersion") or {}).get("major")})
    if byron_error is None:
        started.update({"byronStartTime": byron.get("startTime"),
                        "byronSlotDuration": (byron.get("blockVersionData") or {}).get("slotDuration")})
    if config_error is None:
        started["hardForkAtEpoch"] = {k: v for k, v in config.items()
                                      if k.startswith("Test") and k.endswith("HardForkAtEpoch")}
    return started


def keep_native_evidence(name, root):
    """Keep the reference cluster's own evidence in the run directory before the container - and the tmpfs its
    logs live on - is removed (#293): each native log, and the startup and tip observations of the cluster.

    Best effort by design: every part is attempted, each failure is recorded in the returned report, and nothing
    here raises, because this runs in the cleanup of a failed run whose own failure and cause must survive even
    when the diagnostics cannot be read. A copy that fails is removed rather than left as a short log that reads
    like the whole one, and its stderr is kept so a missing log and a broken shell read differently.

    The pool scenario's `keep_reference_logs` keeps the tail of node 2 and 3's logs under the same names for its
    own failed runs (#609); the depth differs on purpose - a bootstrap stall is at the start of a log, which a
    tail keeps none of.

    The observations are taken first: they are the cheapest part and the one `referenceEvidence` is keyed on, so a
    wedged `docker exec` on a log must not spend the budget before them."""
    root.mkdir(parents=True, exist_ok=True)
    deadline = time.monotonic() + EVIDENCE_SECONDS
    report = {"kept": [], "notKept": {}}
    observations = root / "reference-observations.json"
    if time.monotonic() > deadline:
        report["notKept"][observations.name] = "capture time budget spent"
    else:
        try:
            observations.write_text(json.dumps(_native_observations(name, deadline), indent=2) + "\n")
            report["kept"].append(observations.name)
        except Exception as error:  # the evidence must never cost the run its own failure
            report["notKept"][observations.name] = repr(error)
            with contextlib.suppress(OSError):
                observations.unlink()
    for entry in NATIVE_LOGS:
        out = root / f"reference-{entry}"
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            report["notKept"][out.name] = "capture time budget spent"
            continue
        try:
            with out.open("w") as handle:
                r = subprocess.run(["docker", "exec", ref(name), "/bin/sh", "-c", log_copy_script(f"/work/{entry}")],
                                   stdout=handle, stderr=subprocess.PIPE, timeout=max(1, min(120, remaining)))
        except Exception as error:  # one unreadable log must not cost the other files their entry
            report["notKept"][out.name] = repr(error)
            with contextlib.suppress(OSError):
                out.unlink()
            continue
        if r.returncode == 0:
            report["kept"].append(out.name)
        else:
            why = r.stderr or ""
            why = why.decode("utf-8", "replace") if isinstance(why, bytes) else why
            why = why.strip()[:400]
            report["notKept"][out.name] = f"exit {r.returncode}" + (f": {why}" if why else "")
            with contextlib.suppress(OSError):
                out.unlink()
    return report


def down(args, quiet=False):
    # the Scala node, and the containers `up --node-image` copies binaries out of, should a SIGKILL have left one
    for c in (SINGLE_FOLLOWER.container(args.name), f"{args.name}-cli", ref(args.name),
              *(extraction_container(args.name, pool) for pool in POOLS)):
        docker("rm", "-f", c, check=False)
    shutil.rmtree(data_root(args.name), ignore_errors=True)
    if not quiet:
        print(json.dumps({"down": True}))
