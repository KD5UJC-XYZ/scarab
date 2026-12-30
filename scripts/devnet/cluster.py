# SPDX-License-Identifier: Apache-2.0
"""Starting, inspecting and removing the Haskell reference cluster (plain and era-walking)."""
import contextlib
import fcntl
import json
import os
import pathlib
import re
import shutil
import signal
import stat
import subprocess
import sys
import threading
import time
import uuid
from datetime import datetime, timezone
from . import util
from cleanup import LABEL, container_labels, mount_points
import jit_workaround
from .util import ALL_FOLLOWERS, ENV, QUERIED_SOCKET, SINGLE_FOLLOWER, is_docker_absent, jdk_image, MAGIC, REFERENCE_IMAGE, REPO, TX, USER, adapt_reference_config, data_root, docker, in_ref, put_file, query, read_json, ref, runtime_cache, validate_run_name, without_resource_statistics


# Where `up --node-image` mounts the other images' `cardano-node` and `cardano-cli` binaries and the scripts that pick
# one per pool.
NODE_BIN = "/opt/node-bin"
OWN_NODE = "/opt/reference/bin/cardano-node"
OWN_CLI = "/opt/reference/bin/cardano-cli"
POOLS = (1, 2, 3)


def reference_args(name, node_bin=None, launch_id=None):
    """The reference container. With `node_bin` (a directory of `install_node_images`), mounted read-only at NODE_BIN,
    `CARDANO_NODE` is its node dispatcher, so the pools it names run another release's node, and NODE_BIN comes first
    on the PATH, so a `cardano-cli` that names one of their sockets is that release's; cardano-testnet's own
    `CARDANO_CLI` stays the image's."""
    mount = [] if node_bin is None else ["-v", f"{node_bin}:{NODE_BIN}:ro"]
    node = OWN_NODE if node_bin is None else f"{NODE_BIN}/cardano-node"
    path = "/opt/reference/bin:/usr/local/bin:/usr/bin:/bin"
    launch_label = ["--label", f"{LABEL}.launch={launch_id}"] if launch_id else []
    return ["--name", ref(name), "--pull=never", *container_labels("devnet", name), *launch_label,
           "--cpus=3", "--memory=6g", "--user", USER,
           "--tmpfs", f"/work:rw,exec,size=2g,uid={os.getuid()},gid={os.getgid()}", *mount,
           "-e", f"PATH={path if node_bin is None else f'{NODE_BIN}:{path}'}",
           "-e", f"CARDANO_CLI={OWN_CLI}",
           "-e", f"CARDANO_NODE={node}",
           "--entrypoint", "/bin/sh", REFERENCE_IMAGE, "-c", "sleep infinity"]


@contextlib.contextmanager
def teardown_lock(name, root=None):
    """Acquire the stable outside-`root` per-name lock that `down` and `e2e` hold, yielding its open file
    descriptor so callers can pass `pass_fds=(lock_fd,)` through `docker create` / `docker run`."""
    from .scenarios import e2e as e2e_scenario
    target_root = root if root is not None else data_root(name)
    lock_path = e2e_scenario.e2e_lock_file(target_root)
    target_root.parent.mkdir(parents=True, exist_ok=True)
    lock_fd = os.open(lock_path, os.O_CREAT | os.O_RDWR, 0o600)
    try:
        try:
            fcntl.flock(lock_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise SystemExit(f"another run or teardown already owns {name}")
        yield lock_fd
    finally:
        os.close(lock_fd)


def claim_run_dir(name, root, marker_file="ref.launch", token=None, exist_message=None, subdirs=()):
    """Atomically claim `root`, publish its ownership token, and create any initial `subdirs` under
    `teardown_lock` so a concurrent `down` cannot leave a delayed `mkdir` recreating an unmarked root."""
    validate_run_name(name)
    claimed = token or uuid.uuid4().hex
    with teardown_lock(name, root):
        if root.is_symlink():
            raise SystemExit(f"refusing symlinked devnet run directory: {root}")
        if root.exists():
            raise SystemExit(exist_message or f"{root} exists; run `devnet.py --name {name} down` first")
        root.mkdir(parents=True, exist_ok=False)
        for sub in subdirs:
            if isinstance(sub, tuple):
                sub_name, mode = sub
                sub_path = root / sub_name
                sub_path.mkdir(parents=True, exist_ok=True, mode=mode)
                sub_path.chmod(mode)
            else:
                (root / sub).mkdir(parents=True, exist_ok=True)
        (root / marker_file).write_text(claimed + "\n")
    return claimed


def start_reference(name, node_bin=None, root=None, launch_id=None, expect_launch=False):
    target_root = root if root is not None else data_root(name)
    token = launch_id or uuid.uuid4().hex
    with teardown_lock(name, target_root) as lock_fd:
        if expect_launch:
            if not owns_run_dir(target_root, "ref.launch", token):
                raise SystemExit(f"{target_root} is no longer owned by launch {token}")
        else:
            target_root.mkdir(parents=True, exist_ok=True)
            (target_root / "ref.launch").write_text(token + "\n")
        result = docker("run", "-d", *reference_args(name, node_bin, launch_id=token), pass_fds=(lock_fd,))
        cid = (result.stdout or "").strip() if result is not None else ""
        if cid:
            (target_root / "ref.cid").write_text(cid + "\n")
        return result


def node_images(values, pools=POOLS):
    """`up --node-image` values as {pool: image}: `IMAGE` names every pool, `N=IMAGE` pool N; a later value for a
    pool replaces an earlier one. REFERENCE_IMAGE is no other image: its pools run the reference container's own node,
    as those not named do. Raises ValueError for a pool outside `pools` or an empty image."""
    chosen = {}
    for value in values or ():
        pool, named, image = value.partition("=")
        if not named:
            pool, image = "", value
        if not image or (named and pool not in {str(p) for p in pools}):
            raise ValueError(f"--node-image {value!r}: expected IMAGE or N=IMAGE with N one of {list(pools)}")
        chosen.update({p: image for p in pools} if not named else {int(pool): image})
    return {pool: image for pool, image in chosen.items() if image != REFERENCE_IMAGE}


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
def created_container(name, image, pool, out=None, root=None, expected_launch=None, held_lock=None):
    """A container of `image` that never runs, named `extraction_container(name, pool)` and labelled as devnet
    `name`'s and with an id of this call's own. It is created inside the guarded block, and the block's end removes
    the containers that carry that id, so an interruption at any point (before `docker create` returns included) or a
    SIGTERM still removes it, and a `create` refused because another run holds the name (the same devnet name under
    another data directory) removes nothing of that run's; `down` removes one that a SIGKILL left. A caller that holds
    `teardown_lock`'s file itself, as `e2e` does for its whole run, gives its descriptor as `held_lock`."""
    container = extraction_container(name, pool)
    invocation_id = uuid.uuid4().hex
    own = f"{LABEL}.invocation={invocation_id}"
    target_root = root if root is not None else data_root(name)
    with terminated_as_exit():
        try:
            with (teardown_lock(name, target_root) if held_lock is None
                  else contextlib.nullcontext(held_lock)) as lock_fd:
                if expected_launch is not None and not owns_run_dir(target_root, "ref.launch", expected_launch):
                    raise SystemExit(f"{target_root} is no longer owned by launch {expected_launch}")
                if target_root.is_dir():
                    (target_root / f"extract-{pool}.invocation").write_text(invocation_id + "\n")
                created = docker("create", "--pull=never", "--name", container, *container_labels("devnet", name),
                                 "--label", own, image, "/bin/true", pass_fds=(lock_fd,))
                cid = (created.stdout or "").strip() if created is not None else ""
                if cid and target_root.is_dir():
                    (target_root / f"extract-{pool}.cid").write_text(cid + "\n")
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


# The genesis file of `up --node-image`'s pools that the reference image's `cardano-testnet` cannot write for them.
DIJKSTRA_GENESIS = "dijkstra-genesis.json"
# Prints the Dijkstra genesis `create-env` of the image's own release writes, and nothing for a release before 12.0.
DIJKSTRA_GENESIS_SCRIPT = f"""set -e
version=$({OWN_NODE} --version)
version=${{version#cardano-node }}
major=${{version%%.*}}
[ "$major" -ge 12 ] || exit 0
CARDANO_CLI={OWN_CLI} CARDANO_NODE={OWN_NODE} /opt/reference/bin/cardano-testnet create-env --output /tmp/env >&2
cat /tmp/env/{DIJKSTRA_GENESIS}"""


def dijkstra_genesis(name, image):
    """The Dijkstra genesis a node of `image` needs, or None where it needs none. cardano-node 12.0.0 always reads the
    file its configuration names (cardano-node d9ee5c7a `Cardano/Node/Protocol/Cardano.hs:135-138`), in a form that
    11.1.3's `cardano-testnet` does not write (it lacks `minPoolMargin`, cardano-ledger 89d02d31
    `Cardano/Ledger/Dijkstra/PParams.hs:450`), so it comes from the image's own `create-env`. The 11.x releases read it only with `ExperimentalHardForksEnabled`, which the devnet's configuration does not set."""
    written = docker("run", "--rm", "--pull=never", "--network=none", *container_labels("devnet", name), "--user", USER,
                     "-e", "HOME=/tmp", "--entrypoint", "/bin/sh", image, "-c", DIJKSTRA_GENESIS_SCRIPT).stdout
    return written if written.strip() else None


def for_node_images(name, container=None):
    """Fit the environment `create-env` wrote to the releases of `--node-image`, and return the names of the genesis
    files the Scala node then needs beside the four every release reads. With a pool of 12.0 or later: that release's
    Dijkstra genesis (`dijkstra_genesis`), and no `ExperimentalProtocolsEnabled`. 11.1.3's `create-env` sets that key,
    and under it an 11.x node offers version 16 with a Peras flag, which 12.0.0 reads without one, so the two refuse
    each other (ouroboros-network e1d9cb90 `Cardano/Network/NodeToNode/Version.hs:86-117, 158-234`); the released
    configurations do not set it."""
    written = in_ref(name, f"cat {NODE_BIN}/{DIJKSTRA_GENESIS}", check=False, container=container)
    if written.returncode != 0:
        return ()
    put_file(name, f"{ENV}/{DIJKSTRA_GENESIS}", written.stdout, container=container)
    path = f"{ENV}/configuration.yaml"
    config = {k: v for k, v in read_json(name, path, container=container).items() if k != "ExperimentalProtocolsEnabled"}
    put_file(name, path, json.dumps(config, indent=2), container=container)
    return (DIJKSTRA_GENESIS,)


def install_node_images(name, root, images, expected_launch=None, held_lock=None):
    """Copy the `cardano-node` and `cardano-cli` of each image in `images` ({pool: image}) to `root/node-bin/<pool>/`,
    beside the dispatchers and the Dijkstra genesis one of them needs, and return that directory, to mount at
    NODE_BIN. `held_lock` as in `created_container`."""
    target = root / "node-bin"
    for pool, image in images.items():
        if expected_launch is not None:
            with teardown_lock(name, root):
                if not owns_run_dir(root, "ref.launch", expected_launch):
                    raise SystemExit(f"{root} is no longer owned by launch {expected_launch}")
                (target / str(pool)).mkdir(parents=True, exist_ok=True)
        else:
            (target / str(pool)).mkdir(parents=True)
        with created_container(name, image, pool, root=root, expected_launch=expected_launch,
                               held_lock=held_lock) as created:
            if expected_launch is not None:
                with teardown_lock(name, root):
                    if not owns_run_dir(root, "ref.launch", expected_launch):
                        raise SystemExit(f"{root} is no longer owned by launch {expected_launch}")
                    docker("cp", f"{created}:{OWN_NODE}", str(target / str(pool) / "cardano-node"))
                    docker("cp", f"{created}:{OWN_CLI}", str(target / str(pool) / "cardano-cli"))
            else:
                docker("cp", f"{created}:{OWN_NODE}", str(target / str(pool) / "cardano-node"))
                docker("cp", f"{created}:{OWN_CLI}", str(target / str(pool) / "cardano-cli"))
    genesis = next(filter(None, (dijkstra_genesis(name, image) for image in sorted(set(images.values())))), None)
    texts = [("cardano-node", node_dispatcher(images)), ("cardano-cli", cli_dispatcher(images)),
             *([] if genesis is None else [(DIJKSTRA_GENESIS, genesis)])]
    for file, script in texts:
        put = target / file
        if expected_launch is not None:
            with teardown_lock(name, root):
                if not owns_run_dir(root, "ref.launch", expected_launch):
                    raise SystemExit(f"{root} is no longer owned by launch {expected_launch}")
                put.write_text(script)
                put.chmod(0o755)
        else:
            put.write_text(script)
            put.chmod(0o755)
    return target


def up(args, launch_id=None):
    root = data_root(args.name)
    if root.exists():
        raise SystemExit(f"{root} exists; run `devnet.py down` first")
    try:
        images = node_images(getattr(args, "node_image", None))
    except ValueError as error:
        raise SystemExit(str(error))
    ref_launch = claim_run_dir(
        args.name, root, token=launch_id,
        exist_message=f"{root} exists; run `devnet.py down` first",
        subdirs=("genesis",),
    )
    ref_started = start_reference(
        args.name,
        install_node_images(args.name, root, images, expected_launch=ref_launch) if images else None,
        launch_id=ref_launch,
        expect_launch=True,
    )
    stdout = getattr(ref_started, "stdout", None)
    ref_cid = stdout.strip() if isinstance(stdout, str) else ""
    ref_target = ref_cid or ref(args.name)
    in_ref(args.name, f"cardano-testnet create-env --num-pool-nodes 3 --testnet-magic {MAGIC} "
                      f"--output {ENV} > /work/create-env.log 2>&1", container=ref_target)
    adapt_reference_config(args.name, f"{ENV}/configuration.yaml", container=ref_target)
    further = for_node_images(args.name, container=ref_target) if images else ()
    logic = getattr(args, "tx_submission_logic", None)
    if logic:
        from .reference_tracing import with_tx_submission_logic
        config = with_tx_submission_logic(read_json(args.name, f"{ENV}/configuration.yaml", container=ref_target), logic)
        put_file(args.name, f"{ENV}/configuration.yaml", json.dumps(config, indent=2), container=ref_target)
    ports = {n: int(in_ref(args.name, f"cat {ENV}/node-data/node{n}/port", container=ref_target).stdout) for n in (1, 2, 3)}
    with teardown_lock(args.name, root):
        if not owns_run_dir(root, "ref.launch", ref_launch):
            raise SystemExit(f"{root} is no longer owned by launch {ref_launch}")
        (root / "ports.json").write_text(json.dumps(ports))
    docker("exec", "-d", ref_target, "/bin/sh", "-c",
           f"cd {ENV} && cardano-testnet cardano --node-env {ENV} > /work/cluster.log 2>&1")
    deadline = time.monotonic() + 120
    while time.monotonic() < deadline:
        try:
            tip = query(args.name, "tip", container=ref_target)
            if tip.get("block", 0) > 0:
                # Copy genesis only now: starting the cluster rewrites systemStart. Bytes must be
                # exact because the initial Praos nonce is the hash of the Shelley genesis file.
                genesis_bytes = {}
                for f in ["shelley-genesis.json", "byron-genesis.json", "alonzo-genesis.json",
                          "conway-genesis.json", "configuration.yaml", *further]:
                    genesis_bytes[f] = subprocess.run(["docker", "exec", ref_target, "cat", f"{ENV}/{f}"],
                                                      capture_output=True, check=True).stdout
                nodes = {n: in_ref(args.name, f"{node_path(n, images)} --version", container=ref_target).stdout.splitlines()[0]
                         for n in POOLS}
                with teardown_lock(args.name, root):
                    if not owns_run_dir(root, "ref.launch", ref_launch):
                        raise SystemExit(f"{root} is no longer owned by launch {ref_launch}")
                    for f, raw in genesis_bytes.items():
                        (root / "genesis" / f).write_bytes(raw)
                    (root / "nodes.json").write_text(json.dumps(nodes))
                print(json.dumps({"up": True, "ports": ports, "tip": tip, "root": str(root), "nodes": nodes}))
                return ref_cid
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


def era_tip(name, node=1, container=None):
    cmd = f"cardano-cli query tip {util.SOCKET.replace('node1', f'node{node}')}"
    r = in_ref(name, cmd, container=container) if container is not None else in_ref(name, cmd)
    return json.loads(r.stdout)


def prepare_eras_env(name, args, container=None):
    """Rewrite the generated Conway-only environment so the chain starts in Byron and walks the eras.

    cardano-testnet itself cannot supervise a Byron start (its block watcher aborts with "Byron era is
    not supported"), so this only borrows `create-env` and the node command lines.
    """
    def run_in(cmd):
        return in_ref(name, cmd, container=container) if container is not None else in_ref(name, cmd)

    def read_j(path):
        return read_json(name, path, container=container) if container is not None else read_json(name, path)

    def put_f(path, text):
        return put_file(name, path, text, container=container) if container is not None else put_file(name, path, text)

    run_in(f"cardano-testnet create-env --num-pool-nodes 3 --testnet-magic {MAGIC} "
           f"--epoch-length {args.epoch_length} --active-slots-coeff {args.active_slots_coeff} "
           f"--output {ENV} > /work/create-env.log 2>&1")
    start = int(time.time()) + 10
    cfg_raw = place_hard_forks(read_j(f"{ENV}/configuration.yaml"), era_plan(args), args.byron_epochs)
    config = (without_resource_statistics(name, cfg_raw, container=container)
              if container is not None else without_resource_statistics(name, cfg_raw))
    put_f(f"{ENV}/configuration.yaml", json.dumps(config, indent=2))
    byron = read_j(f"{ENV}/byron-genesis.json")
    byron["startTime"] = start
    byron["blockVersionData"]["slotDuration"] = str(args.byron_slot_ms)
    put_f(f"{ENV}/byron-genesis.json", json.dumps(byron, indent=2))
    shelley = read_j(f"{ENV}/shelley-genesis.json")
    shelley.pop("extraConfig")  # funds and pools are only read from here when the chain starts in Conway
    shelley["systemStart"] = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(start))
    shelley["protocolParams"]["protocolVersion"] = {"major": ERA_PLAN[0][1], "minor": 0}
    shelley["protocolParams"]["minUTxOValue"] = getattr(args, "min_utxo_value", 0)
    # The overlay (decentralisation = 1) is the only block source until the pools hold stake, so the
    # genesis delegates are the pool operators themselves: the same cold, VRF and KES keys serve both.
    delegs = {}
    for n in (1, 2, 3):
        genesis_hash = run_in(f"cardano-cli conway genesis key-hash --verification-key-file "
                              f"{ENV}/genesis-keys/genesis{n}/key.vkey").stdout.strip()
        pool_hash = run_in(f"cardano-cli conway stake-pool id --output-format hex --cold-verification-key-file "
                           f"{ENV}/pools-keys/pool{n}/cold.vkey").stdout.strip()
        vrf_hash = run_in(f"cardano-cli conway node key-hash-VRF --verification-key-file "
                          f"{ENV}/pools-keys/pool{n}/vrf.vkey").stdout.strip()
        delegs[genesis_hash] = {"delegate": pool_hash, "vrf": vrf_hash}
    shelley["genDelegs"] = delegs
    put_f(f"{ENV}/shelley-genesis.json", json.dumps(shelley, indent=2))
    return shelley


def write_owned_bytes(name, root, expected_launch, path, data, mode=None):
    """Write `data` (bytes or str) to `path` under `teardown_lock` only if `root / 'ref.launch'`
    still matches `expected_launch`, preventing a delayed run from overwriting a replacement run's files."""
    if not expected_launch:
        raise SystemExit(f"expected_launch is required to write {path}")
    raw = data.encode() if isinstance(data, str) else data
    with teardown_lock(name, root):
        if not owns_run_dir(root, "ref.launch", expected_launch):
            raise SystemExit(f"{root} is no longer owned by launch {expected_launch}")
        if mode is not None:
            fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, mode)
            try:
                os.fchmod(fd, mode)
                with os.fdopen(fd, "wb") as handle:
                    fd = None
                    handle.write(raw)
            finally:
                if fd is not None:
                    os.close(fd)
        else:
            path.write_bytes(raw)


def open_owned_file(name, root, expected_launch, path, mode="a"):
    """Open `path` under `teardown_lock` only if `root / 'ref.launch'` still matches `expected_launch`,
    ensuring the opened file descriptor belongs to this launch rather than a replacement run."""
    if not expected_launch:
        raise SystemExit(f"expected_launch is required to open {path}")
    with teardown_lock(name, root):
        if not owns_run_dir(root, "ref.launch", expected_launch):
            raise SystemExit(f"{root} is no longer owned by launch {expected_launch}")
        return path.open(mode)


def prepare_owned_dirs(name, root, expected_launch, dirs, db=None):
    """Hold `teardown_lock`, verify `root / 'ref.launch'` still matches `expected_launch`, create
    each directory in `dirs` (applying `chmod(mode)` when given), and when `db` is provided create
    its sibling lease via `database_mounts(db)` and return those mounts."""
    if not expected_launch:
        raise SystemExit(f"expected_launch is required to prepare directories under {root}")
    with teardown_lock(name, root):
        if not owns_run_dir(root, "ref.launch", expected_launch):
            raise SystemExit(f"{root} is no longer owned by launch {expected_launch}")
        for entry in dirs:
            path, mode = entry if isinstance(entry, tuple) else (entry, None)
            if mode is not None:
                path.mkdir(mode=mode)
                path.chmod(mode)
            else:
                path.mkdir()
        return database_mounts(db) if db is not None else []


def start_nodes(name, which=(1, 2, 3), container=None):
    target = container or ref(name)
    ports = {}
    for n in which:
        ports[n] = int(in_ref(name, f"cat {ENV}/node-data/node{n}/port", container=container).stdout)
        in_ref(name, f"mkdir -p {ENV}/socket/node{n}", container=container)
        pool = f"{ENV}/pools-keys/pool{n}"
        docker("exec", "-d", target, "/bin/sh", "-c",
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

    container = None

    def __init__(self, args, shelley, container=None):
        self.args, self.name, self.container = args, args.name, container
        self.plan = era_plan(args)
        self.key_deposit = shelley["protocolParams"]["keyDeposit"]
        self.epoch_length = shelley["epochLength"]
        self.pool_deposit = shelley["protocolParams"]["poolDeposit"]
        self.done = set()
        self.on_pools_ready = None
        self.timeline = []
        self.last_block = None
        self.protocol = {}
        self.address = {n: self._in_ref(f"cardano-cli conway address build --testnet-magic {MAGIC} "
                                        f"--payment-verification-key-file {ENV}/stake-delegators/delegator{n}/payment.vkey "
                                        f"--stake-verification-key-file {ENV}/stake-delegators/delegator{n}/staking.vkey"
                                        ).stdout.strip() for n in (1, 2, 3)}
        self._in_ref(f"mkdir -p {TX}")

    def _in_ref(self, cmd):
        return in_ref(self.name, cmd, container=self.container) if self.container is not None else in_ref(self.name, cmd)

    def utxo(self, address):
        out = self._in_ref(f"cardano-cli query utxo --address {address} {util.SOCKET} --output-json").stdout
        return {k: v["value"]["lovelace"] for k, v in json.loads(out).items()}

    def submit(self, era, build, label):
        """Build with `compatible <era> ... signed-transaction`, submit, and wait for the inputs to be spent."""
        r = self._in_ref(f"{build} && cardano-cli conway transaction submit {util.SOCKET} --tx-file {TX}/{label}.tx")
        return r

    def byron_inputs(self):
        inputs = []
        for n in (1, 2, 3):
            raw = f"{ENV}/pools-keys/pool{n}/byron-delegate.key"
            key = f"{TX}/byron{n}.skey"  # the raw delegate key as a Byron payment text envelope, for bootstrap witnesses
            self._in_ref(f"cardano-cli key convert-byron-key --byron-payment-key-type "
                         f"--byron-signing-key-file {raw} --out-file {key}")
            addr = self._in_ref(f"cardano-cli byron key signing-key-address --byron-formats --testnet-magic {MAGIC} "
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
            self._in_ref(f"{cli} stake-address registration-certificate --stake-verification-key-file {d}/staking.vkey "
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
            genesis = (read_json(self.name, f"{ENV}/alonzo-genesis.json", container=self.container)
                       if self.container is not None else read_json(self.name, f"{ENV}/alonzo-genesis.json"))
            models = {**genesis["costModels"], "PlutusV2": genesis["extraConfig"]["costModels"]["PlutusV2"]}
            if self.container is not None:
                put_file(self.name, f"{TX}/babbage-cost-models.json", json.dumps(models), container=self.container)
            else:
                put_file(self.name, f"{TX}/babbage-cost-models.json", json.dumps(models))
            extra += f" --cost-model-file {TX}/babbage-cost-models.json"
        # a step that stays at the same protocol version proposes only the parameter change
        version = f"--protocol-major-version {major} --protocol-minor-version 0" if major else ""
        self._in_ref(f"{cli} governance action create-protocol-parameters-update --epoch {epoch} {keys} "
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
    ref_cid, ref_launch = "", ""
    if acquire is None:
        ref_launch = claim_run_dir(
            args.name, root, marker_file="ref.launch",
            exist_message=f"{root} exists; run `devnet.py down` first",
            subdirs=("genesis",),
        )
        started = start_reference(args.name, launch_id=ref_launch, expect_launch=True)
        stdout = getattr(started, "stdout", None)
        ref_cid = stdout.strip() if isinstance(stdout, str) else ""
    else:
        acquired = acquire(args.name, root)
        if isinstance(acquired, tuple) and len(acquired) == 2:
            ref_cid, ref_launch = acquired[0] or "", acquired[1] or ""
        elif isinstance(acquired, dict):
            ref_cid = acquired.get("cid") or ""
            ref_launch = acquired.get("launch") or ""
    ref_target = ref_cid or ref(args.name)

    def write_host(path, data):
        if ref_launch:
            write_owned_bytes(args.name, root, ref_launch, path, data)
        elif isinstance(data, str):
            path.write_text(data)
        else:
            path.write_bytes(data)

    shelley = prepare_eras_env(args.name, args, container=ref_cid or None)
    if start_pools is not None:
        ports = start_pools(args.name)
    else:
        ports = start_nodes(args.name, container=ref_cid) if ref_cid else start_nodes(args.name)
    write_host(root / "ports.json", json.dumps(ports))
    deadline = time.monotonic() + 90
    while True:
        try:
            era_tip(args.name, container=ref_cid or None)
            break
        except (SystemExit, json.JSONDecodeError, subprocess.TimeoutExpired):
            if time.monotonic() > deadline:
                raise SystemExit("reference nodes did not answer queries within 90 s; see /work/node1.log")
            time.sleep(1)
    for f in ["shelley-genesis.json", "byron-genesis.json", "alonzo-genesis.json",
              "conway-genesis.json", "configuration.yaml"]:
        raw = subprocess.run(["docker", "exec", ref_target, "cat", f"{ENV}/{f}"],
                             capture_output=True, check=True).stdout
        write_host(root / "genesis" / f, raw)
    driver = EraDriver(args, shelley, container=ref_cid or None)
    if on_pools_ready:
        driver.on_pools_ready = lambda: on_pools_ready(driver)
    if on_nodes_up:
        on_nodes_up(root)
    byron = json.loads((root / "genesis" / "byron-genesis.json").read_text())
    walk(args, driver, lambda: era_tip(args.name, container=ref_cid or None),
         schedule_seconds(args, byron, shelley) + args.stall_seconds, on_tick)
    summary = {"up": True, "root": str(root), "ports": ports, "eras": driver.timeline,
               "protocolMajorByEpoch": driver.protocol}
    write_host(root / "eras.json", json.dumps(summary, indent=2))
    print(json.dumps(summary))


def tip(args):
    print(json.dumps(query(args.name, "tip", args.node)))


def class_sources(previous=None, module="node"):
    """The checkout's runtime classpath for `module` (`node` by default, or `tools` for devnet-only test entry
    points), as its Docker build wrote it, and the compiled classes it names, as (module, directory); refused when
    the build has not written the one or the other. Reads only, so a scenario can ask before it starts a cluster.
    `previous` as in `freeze_classes`."""
    written = REPO / f"{module}/target/runtime-classpath.txt"
    if not written.is_file():
        raise SystemExit(f"no {written}; run {module}/runtimeClasspathFile in the checkout's Docker build")
    classpath = written.read_text().strip().split(":")
    sources = []
    for entry in classpath:
        if entry.endswith("/classes") or entry.endswith("/test-classes"):
            path = pathlib.PurePosixPath(entry)
            if not path.is_relative_to("/work"):
                raise SystemExit(f"classpath classes must be built under /work: {entry}; "
                                 f"run {module}/runtimeClasspathFile in the checkout's Docker build")
            relative = path.relative_to("/work")
            sub = relative.parts[0]
            kind = "test-classes" if entry.endswith("/test-classes") else "classes"
            key = f"{sub}-{kind}" if kind == "test-classes" else sub
            source = pathlib.Path(previous) / key if previous else REPO / relative
            if not source.is_dir() or not any(source.rglob("*.class")):
                raise SystemExit(f"missing compiled classes: {source}; "
                                 f"run {module}/runtimeClasspathFile in the checkout's Docker build")
            sources.append((key, source))
    if not sources:
        raise SystemExit(f"runtime classpath contains no compiled classes; run {module}/runtimeClasspathFile")
    return classpath, sources


def freeze_classes(root, previous=None, frozen=None, module="node", docker_fn=None, mount_points_fn=None):
    """Copy the compiled classes so later builds cannot change code under a running node.

    Returns the container classpath (the copy is mounted at /run/classes). With `previous`, the
    directory of a copy made earlier (`<run dir>/classes` of a run of another build) is used instead of the
    checkout's classes, for explicit comparisons of pinned builds. This does not imply that the
    current node supports an earlier build's persisted formats; snapshot retirement is independent.
    The copy goes to `frozen`, `<run dir>/classes` by default; an existing destination is removed
    through `safe_rmtree_subdir` (checking symlinks, host/Docker mounts, and active leases) and
    replacement aborts on refusal.
    """
    classpath, sources = class_sources(previous, module=module)
    frozen = frozen if frozen is not None else root / "classes"
    resolved_frozen = frozen.resolve()
    for _, source in sources:
        resolved_source = source.resolve()
        if (resolved_source == resolved_frozen
                or resolved_frozen in resolved_source.parents
                or resolved_source in resolved_frozen.parents):
            raise SystemExit(
                f"refusing to replace frozen classes at {frozen}: destination overlaps source {source}"
            )
    if frozen.exists() or frozen.is_symlink():
        problems = safe_rmtree_subdir(frozen, docker_fn=docker_fn, mount_points_fn=mount_points_fn)
        if problems:
            raise SystemExit(f"refusing to replace frozen classes at {frozen}: {'; '.join(problems)}")
    for key, source in sources:
        shutil.copytree(source, frozen / key)
    entries = []
    for entry in classpath:
        if entry.endswith("/classes") or entry.endswith("/test-classes"):
            sub = entry[len("/work/"):].split("/")[0]
            key = f"{sub}-test-classes" if entry.endswith("/test-classes") else sub
            entries.append(f"/run/classes/{key}")
        else:
            entries.append(entry)
    return ":".join(entries)


def freeze_classes_owned(name, root, expected_launch, previous=None, frozen=None, module="node", freeze_fn=None):
    """Hold `teardown_lock` and verify `root / 'ref.launch'` still matches `expected_launch` before
    replacing `frozen` (default `<root>/classes`) via `freeze_classes`, preventing a delayed run from
    deleting classes mounted by a replacement run."""
    if not expected_launch:
        raise SystemExit(f"expected_launch is required to freeze classes under {root}")
    run_freeze = freeze_classes if freeze_fn is None else freeze_fn
    with teardown_lock(name, root):
        if not owns_run_dir(root, "ref.launch", expected_launch):
            raise SystemExit(f"{root} is no longer owned by launch {expected_launch}")
        return run_freeze(root, previous=previous, frozen=frozen, module=module)


def database_mounts(db):
    """Bind the database and the same stable sibling lease used by host-side commands.

    `/db` has an unwritable container parent; binding the lease explicitly preserves coordination
    with an offline tool that opens the host database path without granting access to its parent.
    Opens the lease with `O_NOFOLLOW | O_NONBLOCK` and verifies regular-file status via `fstat`
    so a FIFO cannot block startup and a dangling symlink cannot create its referent."""
    canonical = db.resolve()
    lock = canonical.with_name(f".{canonical.name}.scarab-lock")
    try:
        fd = os.open(lock, os.O_CREAT | os.O_RDWR | os.O_NOFOLLOW | os.O_NONBLOCK, 0o600)
    except OSError as exc:
        raise SystemExit(f"cannot open database lock path {lock}: {exc}")
    try:
        if not stat.S_ISREG(os.fstat(fd).st_mode):
            raise SystemExit(f"database lock path {lock} is not a regular file")
    finally:
        os.close(fd)
    return [f"{db}:/db", f"{lock}:/.db.scarab-lock"]


def node_program(args, program):
    """`program`, the arguments of a JVM of Scarab's, with the scenario's `--reference-build` where it runs the node
    (`follow`): the value as given, which the node checks; without it, the node's default."""
    build = getattr(args, "reference_build", None)
    return program if build is None or program[:1] != ["follow"] else [*program, "--reference-build", build]


def scala_container(args, root, classpath, main_class, program_args, mounts=(), name=None, cpus=None, classes=None,
                    launch_id=None, ref_target=None):
    """`docker run` arguments for a JVM of the frozen classes in the reference network namespace.

    The container gets `cpus` CPUs, else `--scala-cpus` of the scenario, else 2. The frozen classes are those of
    `classes`, `<run dir>/classes` by default (`freeze_classes`). Pure command builder; callers use
    `create_scala_container` (or `follower.follow`) to publish tokens under lock.
    """
    program_args = node_program(args, program_args)
    cpus = cpus if cpus is not None else getattr(args, "scala_cpus", 2)
    # MALLOC_ARENA_MAX=2: glibc's per-thread arenas fragment (roadmap K6); also set in the image
    launch_label = ["--label", f"{LABEL}.launch={launch_id}"] if launch_id else []
    command = ["run", "--rm", "--pull=never", *container_labels("devnet", args.name), *launch_label,
               "--network", f"container:{ref_target or ref(args.name)}",
               f"--cpus={cpus}", "--memory=2g", "--user", USER, "-e", "MALLOC_ARENA_MAX=2",
               "-v", f"{REPO}:/work:ro", "-v", f"{runtime_cache()}:/work/.cache:ro",
               "-v", f"{classes if classes is not None else root / 'classes'}:/run/classes:ro"]
    if name:
        command += ["--name", name]
    for mount in mounts:
        command += ["-v", mount]
    # G1 with a short pause goal also with one CPU, where the JVM would pick the serial collector:
    # a collector pause stops every thread, so it is the timers' lateness (roadmap D8).
    # Scala 3.3's lazy vals use sun.misc.Unsafe, on which Java 25 warns (docker/candidate.Dockerfile);
    # from a classpath the JAR's Enable-Native-Access and Add-Opens attributes do not apply, so the flags say them
    # (jdk.internal.util is needed when `--plutus-vm scalus` loads scalus-crypto-jni via native-lib-loader).
    # The JIT workaround of #1521 (jit_workaround.py): every JVM that runs Scarab's code takes it.
    jvm = ["-Xmx768m", "-XX:+UseG1GC", "-XX:MaxGCPauseMillis=20",
           "--sun-misc-unsafe-memory-access=allow", "--enable-native-access=ALL-UNNAMED",
           "--add-opens=java.base/jdk.internal.util=ALL-UNNAMED", *jit_workaround.OPTIONS]
    return command + ["--entrypoint", "java", jdk_image(), *jvm, "-cp", classpath, main_class, *program_args]


def create_scala_container(args, root, command, launch_id=None, site=SINGLE_FOLLOWER, extra_args=(),
                           expected_launch=None, on_enroll=None, docker_fn=None):
    """Acquire `teardown_lock` and the follower site lock, verify no live standalone follower owns
    `site` (preserving its CID and recovery launch token), publish a launch token for `site`,
    invoke `on_enroll(token)` if given, create the Docker container (passing the lock fds via
    `pass_fds`), and record the created CID in `site.cid_file(root)`. When `expected_launch` is set,
    verifies `root / 'ref.launch'` still matches it under the lock before writing or creating.
    Returns `(cid, launch_id)`."""
    run_docker = docker if docker_fn is None else docker_fn
    token = launch_id or uuid.uuid4().hex
    body = list(command[1:] if command[:1] == ["run"] else command)
    has_label = any(isinstance(arg, str) and arg.startswith(f"{LABEL}.launch=") for arg in body)
    label_args = [] if has_label else ["--label", f"{LABEL}.launch={token}"]
    with teardown_lock(args.name, root) as lock_fd:
        if expected_launch is not None and not owns_run_dir(root, "ref.launch", expected_launch):
            raise SystemExit(f"{root} is no longer owned by launch {expected_launch}")
        site_lock_path = site.lock_file(root)
        site_lock_path.parent.mkdir(parents=True, exist_ok=True)
        site_fd = os.open(site_lock_path, os.O_CREAT | os.O_RDWR | os.O_NOFOLLOW | os.O_NONBLOCK, 0o600)
        try:
            try:
                fcntl.flock(site_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except BlockingIOError:
                raise SystemExit(f"{site.role} is already running for {args.name}; refusing to overwrite site files")
            cid_path = site.cid_file(root)
            if cid_path.exists():
                prev_cid = cid_path.read_text().strip()
                if prev_cid:
                    insp = run_docker("inspect", "--format", "{{.Id}}", prev_cid, check=False)
                    if insp is not None and insp.returncode == 0:
                        raise SystemExit(
                            f"{site.role} container {prev_cid} is still present for {args.name}; "
                            f"refusing to overwrite site files"
                        )
                    if insp is None or not is_docker_absent(insp.stderr, prev_cid):
                        detail = (insp.stderr if insp is not None else "").strip() or "inspect failed"
                        raise SystemExit(
                            f"cannot verify whether previous {site.role} container {prev_cid} is absent: {detail}"
                        )
            standalone_record = site.standalone_launch_record(root)
            if standalone_record.exists():
                prev_token = standalone_record.read_text().strip()
                if prev_token:
                    listed = run_docker("ps", "-aq", "--no-trunc", "--filter",
                                        f"label={LABEL}.launch={prev_token}", check=False)
                    if listed is None or listed.returncode != 0:
                        detail = (listed.stderr if listed is not None else "").strip() or "docker ps failed"
                        raise SystemExit(
                            f"cannot verify whether previous {site.role} launch {prev_token} is absent: {detail}"
                        )
                    stranded = [line.strip() for line in (listed.stdout or "").splitlines() if line.strip()]
                    if stranded:
                        raise SystemExit(
                            f"{site.role} container {stranded[0]} from previous launch {prev_token} is still present; "
                            f"refusing to overwrite site files"
                        )
            standalone_record.write_text(token + "\n")
            if on_enroll is not None:
                on_enroll(token)
            cid = run_docker("create", *extra_args, *label_args, *body, pass_fds=(lock_fd, site_fd)).stdout.strip()
            if cid:
                cid_path.write_text(cid + "\n")
            return cid, token
        finally:
            os.close(site_fd)


def start_scala_container(args, root, command, stdout=None, launch_id=None, site=SINGLE_FOLLOWER,
                          stderr=subprocess.STDOUT, text=True, expected_launch=None, log_path=None):
    """Create a Scala container under `teardown_lock` + site lock and start it attached, returning
    `(Popen, cid, token)`. Prefer passing `log_path` over an already-opened `stdout` so the log
    file is opened (in append mode) only after container creation succeeds."""
    cid, token = create_scala_container(args, root, command, launch_id=launch_id, site=site,
                                        expected_launch=expected_launch)
    out = stdout
    opened = None
    if out is None and log_path is not None:
        opened = pathlib.Path(log_path).open("a")
        out = opened
    try:
        proc = subprocess.Popen(["docker", "start", "--attach", cid], stdout=out, stderr=stderr, text=text)
    finally:
        if opened is not None:
            opened.close()
    return proc, cid, token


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


def _native_observations(name, deadline, container=None):
    """What the cluster itself still says about the run, before it is removed: the container's state, each node's
    tip answer (or the error), and the clock and era plan the nodes started from - what a chain stalled at the
    initial Byron EBB is measured against. Each part is best effort; a part that cannot be read is an error, and
    no read waits past `deadline`.

    Every value here is read from a file or a command that a stalled cluster may have left half-written, so a
    part is never trusted to have the shape it should: a genesis that parses to `null` is an error for that part,
    not an exception out of the capture."""
    target = container or ref(name)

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
        out, error = shell(["docker", "exec", target, "cat", path])
        if out is None:
            raise OSError(f"{path}: {error}")
        value = json.loads(out)
        if not isinstance(value, dict):
            raise ValueError(f"{path}: not a JSON object")
        return value

    observations = {"readAt": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")}
    out, error = shell(["docker", "inspect", "--format", "{{.State.Status}} {{.State.StartedAt}}", target])
    observations["container"] = out.strip() if out and out.strip() else {"error": error or "no state answered"}
    observations["nodes"] = {}
    for n in (1, 2, 3):
        out, error = shell(["docker", "exec", target, "cardano-cli", "conway", "query", "tip",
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


def keep_native_evidence(name, root, container=None):
    """Keep the reference cluster's own evidence in the run directory before the container - and the tmpfs its
    logs live on - is removed (#293): each native log, and the startup and tip observations of the cluster.

    When `container` (a recorded container ID) is supplied, every Docker inspect/exec targets that exact container
    so a replacement container reusing `ref(name)` can never supply its evidence.

    Best effort by design: every part is attempted, each failure is recorded in the returned report, and nothing
    here raises, because this runs in the cleanup of a failed run whose own failure and cause must survive even
    when the diagnostics cannot be read. A copy that fails is removed rather than left as a short log that reads
    like the whole one, and its stderr is kept so a missing log and a broken shell read differently.

    The pool scenario's `keep_reference_logs` keeps the tail of node 2 and 3's logs under the same names for its
    own failed runs (#609); the depth differs on purpose - a bootstrap stall is at the start of a log, which a
    tail keeps none of.

    The observations are taken first: they are the cheapest part and the one `referenceEvidence` is keyed on, so a
    wedged `docker exec` on a log must not spend the budget before them."""
    target = container or ref(name)
    root.mkdir(parents=True, exist_ok=True)
    deadline = time.monotonic() + EVIDENCE_SECONDS
    report = {"kept": [], "notKept": {}}
    observations = root / "reference-observations.json"
    if time.monotonic() > deadline:
        report["notKept"][observations.name] = "capture time budget spent"
    else:
        try:
            obs = (_native_observations(name, deadline) if container is None
                   else _native_observations(name, deadline, container=container))
            observations.write_text(json.dumps(obs, indent=2) + "\n")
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
                r = subprocess.run(["docker", "exec", target, "/bin/sh", "-c", log_copy_script(f"/work/{entry}")],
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


def owns_run_dir(root, marker_file, expected_token):
    """True iff `root` still exists and `root / marker_file` holds `expected_token`."""
    path = root / marker_file
    return path.is_file() and path.read_text().strip() == expected_token


def remove_by_cid_or_launch(cid, launch_token, docker_fn=None, timeout=60):
    """Remove `cid` if known, else look up containers carrying `xyz.kd5ujc.scarab.launch=<launch_token>`
    and remove them. Never removes by reusable container name. Bounded by `timeout` seconds across
    lookup and removal. Returns `(confirmed_absent, problem)`."""
    run_docker = docker if docker_fn is None else docker_fn
    deadline = None if timeout is None else time.monotonic() + timeout

    def remaining():
        if deadline is None:
            return None
        left = deadline - time.monotonic()
        if left <= 0:
            raise subprocess.TimeoutExpired(["docker"], timeout)
        return left

    targets = [cid] if cid else []
    if not targets and launch_token:
        try:
            left = remaining()
            kw = {"check": False} if left is None else {"check": False, "timeout": left}
            listed = run_docker("ps", "-aq", "--no-trunc", "--filter",
                                f"label={LABEL}.launch={launch_token}", **kw)
        except (SystemExit, subprocess.SubprocessError, OSError) as exc:
            return False, f"could not look up launch token {launch_token}: {exc}"
        if listed is None or getattr(listed, "returncode", 0) != 0:
            detail = (getattr(listed, "stderr", "") or "").strip() if listed is not None else "no result"
            return False, f"could not look up launch token {launch_token}: {detail}"
        targets = [line.strip() for line in (getattr(listed, "stdout", "") or "").splitlines() if line.strip()]
    for target in targets:
        try:
            left = remaining()
            kw = {"check": False} if left is None else {"check": False, "timeout": left}
            removed = run_docker("rm", "-f", target, **kw)
        except (SystemExit, subprocess.SubprocessError, OSError) as exc:
            return False, f"could not remove {target} (launch {launch_token}): {exc}"
        if removed is not None and getattr(removed, "returncode", 0) != 0:
            detail = (getattr(removed, "stderr", "") or "").strip()
            if not is_docker_absent(detail, target):
                return False, f"could not remove {target} (launch {launch_token}): {detail}"
    return True, None


_TOKEN_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")
_FOLLOWER_STEMS = frozenset(site.named("follower") for site in ALL_FOLLOWERS)


def _read_regular_token(path):
    """Read a single non-empty ownership token from a non-symlink regular file, or None."""
    if path.is_symlink() or not path.is_file():
        return None
    try:
        token = path.read_text().strip()
    except (OSError, UnicodeDecodeError):
        return None
    return token if _TOKEN_RE.fullmatch(token) else None


def _local_ownership_records(root):
    """Locally recorded reference, CLI, proxy, extraction, capture, and follower CIDs, launch tokens,
    and invocation tokens inside `root` (empty when absent). Every record must be a non-symlink regular
    file with valid token/CID content."""
    cids, launches, invocations = set(), set(), set()
    if root.is_symlink() or not root.is_dir():
        return cids, launches, invocations
    for cid_name in ("ref.cid", "cli.cid", "cli-check.cid", "proxy.cid",
                     *(f"extract-{pool}.cid" for pool in POOLS)):
        cid = _read_regular_token(root / cid_name)
        if cid:
            cids.add(cid)
    for token_name in ("ref.launch", "cli.launch", "cli-check.launch", "proxy.launch",
                       *(f"extract-{pool}.launch" for pool in POOLS)):
        token = _read_regular_token(root / token_name)
        if token:
            launches.add(token)
    for inv_name in (*(f"extract-{pool}.invocation" for pool in POOLS),):
        token = _read_regular_token(root / inv_name)
        if token:
            invocations.add(token)
    for site in ALL_FOLLOWERS:
        cid = _read_regular_token(site.cid_file(root))
        if cid:
            cids.add(cid)
        token = _read_regular_token(site.standalone_launch_record(root))
        if token:
            launches.add(token)
    for path in root.glob("follower*.*.cid"):
        parts = path.name.split(".")
        if len(parts) == 3 and parts[0] in _FOLLOWER_STEMS and parts[2] == "cid":
            cid = _read_regular_token(path)
            if cid:
                cids.add(cid)
    for path in root.glob("follower*.*.launch"):
        parts = path.name.split(".")
        if (len(parts) == 3 and parts[0] in _FOLLOWER_STEMS and parts[2] == "launch"
                and parts[1] != "standalone" and _TOKEN_RE.fullmatch(parts[1])
                and not path.is_symlink() and path.is_file()):
            try:
                body = path.read_text().strip()
            except (OSError, UnicodeDecodeError):
                body = ""
            if body == "launched":
                launches.add(parts[1])
    for path in root.glob("capture.*.cid"):
        cid = _read_regular_token(path)
        if cid:
            cids.add(cid)
    for path in root.glob("capture.*.launch"):
        parts = path.name.split(".")
        if len(parts) == 3 and parts[0] == "capture" and parts[2] == "launch" and _TOKEN_RE.fullmatch(parts[1]):
            token = _read_regular_token(path)
            if token == parts[1]:
                launches.add(token)
    return cids, launches, invocations


def _local_ownership_tokens(root):
    """Set of locally recorded CIDs and combined launch/invocation tokens inside `root`."""
    cids, launches, invocations = _local_ownership_records(root)
    return cids, launches | invocations


def _follower_recorded_cids(root):
    """Recorded follower/producer CIDs inside `root` (for Phase 1 stop even if renamed)."""
    cids = set()
    if root.is_symlink() or not root.is_dir():
        return cids
    for site in ALL_FOLLOWERS:
        cid = _read_regular_token(site.cid_file(root))
        if cid:
            cids.add(cid)
    for path in root.glob("follower*.*.cid"):
        parts = path.name.split(".")
        if len(parts) == 3 and parts[0] in _FOLLOWER_STEMS and parts[2] == "cid":
            cid = _read_regular_token(path)
            if cid:
                cids.add(cid)
    return cids


def _mounts_reference_root(info, root):
    """True when any bind mount recorded in `docker inspect` JSON `info` points at or inside `root`."""
    if not root.exists():
        return False
    try:
        resolved_root = root.resolve()
    except OSError:
        resolved_root = root
    for mount in info.get("Mounts") or ():
        src = mount.get("Source") if isinstance(mount, dict) else None
        if not src:
            continue
        try:
            src_path = pathlib.Path(src).resolve()
        except OSError:
            src_path = pathlib.Path(src)
        if src_path == resolved_root or resolved_root in src_path.parents or src_path in resolved_root.parents:
            return True
    return False


def find_host_mounts(root, mount_points_fn=None):
    """Check the host mount table (`/proc/self/mountinfo` via `cleanup.mount_points`) for any mount
    point at or beneath `root`. Fails closed if the mount table cannot be read so `shutil.rmtree`
    never descends into a mounted host filesystem or bind mount."""
    if not root.exists():
        return []
    try:
        resolved_root = root.resolve()
    except OSError:
        resolved_root = root
    read_mounts = mount_points if mount_points_fn is None else mount_points_fn
    try:
        points = read_mounts()
    except (OSError, ValueError) as exc:
        return [f"could not read host mount points before deleting {root}: {exc}"]
    problems = []
    for mp in points:
        if not mp:
            continue
        try:
            mp_path = pathlib.Path(mp).resolve()
        except OSError:
            mp_path = pathlib.Path(mp)
        if mp_path == resolved_root or resolved_root in mp_path.parents:
            problems.append(f"host mount point {mp} is at or inside {root}; preserving {root}")
    return problems


def find_overlapping_mounts(root, docker_fn=None, deadline=None, mount_points_fn=None):
    """Check both the host mount table and all remaining Docker containers for mounts overlapping
    `root` (host mounts at or inside `root`; Docker bind mounts at, above, or inside `root`). Fails
    closed if mountinfo, container listing, or inspection fails so `rmtree(root)` never crosses a
    host mount or deletes files visible to a surviving container."""
    if not root.exists():
        return []
    problems = find_host_mounts(root, mount_points_fn=mount_points_fn)
    run_docker = docker if docker_fn is None else docker_fn

    def call(*args):
        kwargs = {"check": False}
        if deadline is not None:
            left = deadline - time.monotonic()
            if left <= 0:
                raise subprocess.TimeoutExpired(["docker", *args], 0)
            kwargs["timeout"] = left
        return run_docker(*args, **kwargs)

    try:
        listed = call("ps", "-aq", "--no-trunc")
    except (SystemExit, subprocess.SubprocessError, OSError) as exc:
        return problems + [f"could not list containers before deleting {root}: {exc}"]
    if listed is None or getattr(listed, "returncode", 0) != 0:
        detail = (getattr(listed, "stderr", "") or "").strip() if listed is not None else "no result"
        return problems + [f"could not list containers before deleting {root}: {detail or 'error'}"]
    cids = [line.strip() for line in (getattr(listed, "stdout", "") or "").splitlines() if line.strip()]
    for cid in cids:
        try:
            inspected = call("inspect", "--format", "{{json .}}", cid)
        except subprocess.TimeoutExpired as exc:
            problems.append(f"could not inspect container {cid} before deleting {root}: {exc}")
            break
        except (SystemExit, subprocess.SubprocessError, OSError) as exc:
            problems.append(f"could not inspect container {cid} before deleting {root}: {exc}")
            continue
        if inspected is None:
            problems.append(f"docker inspect {cid} returned no result before deleting {root}")
            continue
        if getattr(inspected, "returncode", 0) != 0:
            stderr = (getattr(inspected, "stderr", "") or "").strip()
            if is_docker_absent(stderr, cid):
                continue
            problems.append(f"docker inspect {cid} failed before deleting {root}: {stderr or f'exit {inspected.returncode}'}")
            continue
        try:
            info = json.loads((getattr(inspected, "stdout", "") or "").strip())
        except json.JSONDecodeError:
            problems.append(f"docker inspect {cid} returned unexpected output before deleting {root}")
            continue
        if not isinstance(info, dict):
            problems.append(f"docker inspect {cid} returned unexpected output before deleting {root}")
            continue
        if _mounts_reference_root(info, root):
            problems.append(f"container {cid} bind-mounts {root} and was not removed; preserving {root}")
    return problems


def safe_rmtree_subdir(path, docker_fn=None, mount_points_fn=None, deadline=None):
    """Delete a scenario-owned subdirectory ONLY if it is not a symlink, neither the host mount
    table nor any surviving Docker container mounts `path` or an overlapping path, and no host
    process holds a `.scarab-lock` lease (database or KES key lock) inside or beside `path`.
    Preserves `path` and returns a non-empty list of problem strings on any overlap, contention,
    symlink, timeout, or I/O failure."""
    if not path.exists() and not path.is_symlink():
        return []
    if path.is_symlink():
        return [f"{path} is a symlink; preserving"]
    problems = find_overlapping_mounts(
        path, docker_fn=docker_fn, deadline=deadline, mount_points_fn=mount_points_fn
    )
    if problems:
        return problems
    try:
        with acquire_database_leases(path):
            shutil.rmtree(path)
    except (OSError, SystemExit) as exc:
        return [f"could not remove {path}: {exc}"]
    return []


@contextlib.contextmanager
def acquire_database_leases(root):
    """Coordinate recursive deletion of `root` with host-side `DatabaseOwnership` leases via POSIX
    `fcntl.lockf` (compatible with JVM `FileChannel.tryLock`):
    1. Create/open and exclusively lock the stable sibling lease outside `root`
       (`root.parent / f".{root.name}.scarab-lock"`) FIRST, before scanning `root`. Any host
       `DatabaseOwnership.resource` opening a first-time database beneath `root` probes ancestor
       sibling leases before and after acquiring its own lease, so no new lease can start after
       this point.
    2. Scan `root.rglob(".*.scarab-lock")` and exclusively lock every existing lease inside `root`,
       holding all descriptors (including the outside-the-tree sibling lease) through deletion.
    Raises `SystemExit` and preserves `root` on contention or non-regular lock entries."""
    held = []
    seen_inodes = set()

    def lock_one(lock_path, create=False):
        if create:
            flags = os.O_CREAT | os.O_RDWR | os.O_NOFOLLOW | os.O_NONBLOCK
            try:
                fd = os.open(lock_path, flags, 0o600)
            except OSError as exc:
                raise SystemExit(f"cannot open database lease {lock_path} ({exc}); preserving {root}")
        else:
            try:
                st = os.lstat(lock_path)
            except FileNotFoundError:
                return
            except OSError as exc:
                raise SystemExit(f"cannot inspect database lease {lock_path} ({exc}); preserving {root}")
            if not stat.S_ISREG(st.st_mode):
                raise SystemExit(f"database lease {lock_path} is not a regular file; preserving {root}")
            key = (st.st_dev, st.st_ino)
            if key in seen_inodes:
                return
            try:
                fd = os.open(lock_path, os.O_RDWR | os.O_NOFOLLOW | os.O_NONBLOCK)
            except FileNotFoundError:
                return
            except OSError as exc:
                raise SystemExit(f"cannot open database lease {lock_path} ({exc}); preserving {root}")
        held.append(fd)
        try:
            fst = os.fstat(fd)
            if not stat.S_ISREG(fst.st_mode):
                raise SystemExit(f"database lease {lock_path} is not a regular file; preserving {root}")
            key = (fst.st_dev, fst.st_ino)
            if key in seen_inodes:
                return
            seen_inodes.add(key)
            fcntl.lockf(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise SystemExit(f"database lease {lock_path} is held by another process; preserving {root}")
        except OSError as exc:
            raise SystemExit(f"cannot lock database lease {lock_path} ({exc}); preserving {root}")

    try:
        # 1. Stable lock outside `root` FIRST, before scanning inner `.scarab-lock` files.
        sibling = root.parent / f".{root.name}.scarab-lock"
        if root.parent.is_dir():
            lock_one(sibling, create=True)
        # 2. Every existing `.scarab-lock` inside `root`, locked while `sibling` is held.
        if root.is_dir():
            for lock_path in sorted(root.rglob(".*.scarab-lock")):
                lock_one(lock_path, create=False)
        yield
    finally:
        for fd in held:
            os.close(fd)


def _remove_non_e2e_by_cid(container, owner, root, require_owner=False, require_local=False,
                           local_cids=(), local_launches=(), removed_cids=None):
    """Inspect `container` atomically as JSON (`docker inspect --format '{{json .}}'`) and remove ONLY its
    inspected CID if it is not an e2e container (`xyz.kd5ujc.scarab.run`), not a launch/invocation-labelled
    container belonging to another `SCARAB_DATA_DIR`, and (when `require_local`) matched by a local CID or
    launch/invocation token in `root`.

    When an unlabelled legacy container (even with no `kind`/`owner` labels) exists alongside an existing
    `root` — or bind-mounts a path inside `root` — never removes it and returns an error so `down` preserves
    `root` instead of deleting live bind-mounted files.
    """
    r = docker("inspect", "--format", "{{json .}}", container, check=False)
    if r is None:
        return False, f"docker inspect {container} returned no result"
    if r.returncode != 0:
        stderr = (r.stderr or "").strip()
        if is_docker_absent(stderr, container):
            return False, None
        return False, f"docker inspect {container} failed: {stderr or f'exit {r.returncode}'}"
    try:
        info = json.loads((r.stdout or "").strip())
    except json.JSONDecodeError:
        return False, f"docker inspect {container} returned unexpected output"
    if not isinstance(info, dict) or not isinstance(info.get("Id"), str) or not info["Id"].strip():
        return False, f"docker inspect {container} returned unexpected output"
    cid = info["Id"].strip()
    config = info.get("Config") if isinstance(info.get("Config"), dict) else {}
    labels = config.get("Labels") if isinstance(config.get("Labels"), dict) else {}
    kind = (labels.get(f"{LABEL}.kind") or "").strip()
    owner_label = (labels.get(f"{LABEL}.owner") or "").strip()
    run_label = (labels.get(f"{LABEL}.run") or "").strip()
    launch_label = (labels.get(f"{LABEL}.launch") or "").strip()
    invocation_label = (labels.get(f"{LABEL}.invocation") or "").strip()
    def leave_in_place(reason=None):
        if _mounts_reference_root(info, root):
            return False, (
                f"container {cid} ({container}) bind-mounts {root} and was not removed"
                + (f" ({reason})" if reason else "")
                + f"; preserving {root}"
            )
        return False, None

    if run_label:
        return leave_in_place("e2e run label")
    token = launch_label or invocation_label
    local_match = (cid in local_cids) or (bool(token) and token in local_launches)
    if token and not local_match:
        return leave_in_place("mismatched launch/invocation token")
    if require_owner and (kind != "devnet" or owner_label != owner):
        different_owner = kind == "devnet" and owner_label and owner_label != owner
        if different_owner:
            return leave_in_place("different devnet owner")
        if _mounts_reference_root(info, root):
            return leave_in_place("missing owner label")
        if require_local and not local_match and root.exists():
            return False, (
                f"container {cid} ({container}) has no local ownership record matching {root}; "
                f"preserving {root}"
            )
        return False, None
    if require_local and not local_match:
        if _mounts_reference_root(info, root):
            return leave_in_place("no local ownership record")
        if root.exists():
            return False, (
                f"container {cid} ({container}) has no local ownership record matching {root}; "
                f"preserving {root}"
            )
        return False, None
    removed = docker("rm", "-f", cid, check=False)
    if removed is not None and removed.returncode == 0:
        if removed_cids is not None:
            removed_cids.add(cid)
        return True, None
    check = docker("inspect", "--format", "{{.Id}}", cid, check=False)
    if check is not None and check.returncode != 0 and is_docker_absent(check.stderr, cid):
        if removed_cids is not None:
            removed_cids.add(cid)
        return True, None
    detail = ((removed.stderr if removed is not None else "") or "").strip()
    return False, f"container {cid} ({container}) could not be confirmed removed" + (f" ({detail})" if detail else "")


_SCENARIO_SUMMARIES = (
    "e2e-summary.json", "pool-summary.json", "solo-summary.json", "faults-summary.json", "ntc-summary.json",
    "relay-summary.json", "peercut-summary.json", "governor-summary.json",
    "inbound-flood-summary.json", "peer-sharing-summary.json",
)


def _is_regular_json_object(path):
    if path.is_symlink() or not path.is_file():
        return False
    try:
        parsed = json.loads(path.read_text())
    except (OSError, UnicodeDecodeError, json.JSONDecodeError):
        return False
    return isinstance(parsed, dict)


def _has_devnet_evidence(root, local_cids, all_local_tokens, removed_cids):
    """True only when `root` carries a run-specific ownership record (recorded CID, launch/invocation
    token, or removed devnet container) or corroborated legacy Scarab devnet evidence (a Cardano
    genesis pair, a valid scenario summary JSON object, or `ports.json` corroborated by another
    devnet artifact). Ordinary directory/file names such as `db/`, `classes/`, or `follower*` alone
    never qualify."""
    if removed_cids or local_cids or all_local_tokens:
        return True
    if root.is_symlink() or not root.is_dir():
        return False
    genesis = root / "genesis"
    if not genesis.is_symlink() and genesis.is_dir():
        shelley = genesis / "shelley-genesis.json"
        if not shelley.is_symlink() and shelley.is_file():
            for peer in ("byron-genesis.json", "configuration.yaml", "config.json"):
                cand = genesis / peer
                if not cand.is_symlink() and cand.is_file():
                    return True
    for rel in _SCENARIO_SUMMARIES:
        if _is_regular_json_object(root / rel):
            return True
    if _is_regular_json_object(root / "ports.json"):
        for peer in ("nodes.json", "eras.json"):
            if _is_regular_json_object(root / peer):
                return True
        for rel in ("genesis/shelley-genesis.json", "follower.jsonl",
                    "follower-scarab.jsonl", "follower-scalus.jsonl"):
            cand = root / rel
            if not cand.is_symlink() and cand.is_file():
                return True
        scala_db = root / "scala-db"
        if not scala_db.is_symlink() and scala_db.is_dir():
            return True
    return False


def down(args, quiet=False):
    from .scenarios import e2e as e2e_scenario
    root = data_root(args.name)
    if root.is_symlink():
        raise SystemExit(f"refusing symlinked devnet run directory: {root}")
    if root.exists() and root.resolve() == root.parent.resolve():
        raise SystemExit(f"refusing to remove {root}: path is not contained under its parent")
    lock_path = e2e_scenario.e2e_lock_file(root)
    had_e2e_lock = lock_path.exists()
    root.parent.mkdir(parents=True, exist_ok=True)
    lock_fd = os.open(lock_path, os.O_CREAT | os.O_RDWR, 0o600)
    try:
        try:
            fcntl.flock(lock_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise SystemExit(f"another e2e run already owns {args.name}")
        if root.is_symlink():
            raise SystemExit(f"refusing symlinked devnet run directory: {root}")
        if e2e_scenario.has_valid_e2e_marker(root):
            # Any e2e run directory with a valid run-id or JSON summary marker: route through
            # `clean_e2e_leftover` so name-based removal can never touch another worktree's cluster.
            e2e_scenario.clean_e2e_leftover(args.name, root, docker_fn=docker)
            if not quiet:
                print(json.dumps({"down": True}))
            return
        if not root.exists() and had_e2e_lock:
            # Repeated `down` after an e2e run was already cleaned: idempotent no-op.
            if not quiet:
                print(json.dumps({"down": True}))
            return
        # Phase 1: Stop currently known local followers/producers (by name and recorded CID, so a
        # renamed follower still exits and releases its site lock).
        local_cids, local_launches, local_invocations = _local_ownership_records(root)
        all_local_tokens = local_launches | local_invocations
        problems = []
        removed_sites = set()
        removed_cids = set()
        for site in ALL_FOLLOWERS:
            did_remove, err = _remove_non_e2e_by_cid(
                site.container(args.name), args.name, root,
                require_owner=True, require_local=True,
                local_cids=local_cids, local_launches=all_local_tokens,
                removed_cids=removed_cids,
            )
            if did_remove:
                removed_sites.add(site)
            if err is not None:
                problems.append(err)
        for fcid in sorted(_follower_recorded_cids(root)):
            if fcid in removed_cids:
                continue
            did_remove, err = _remove_non_e2e_by_cid(
                fcid, args.name, root,
                require_owner=True, require_local=True,
                local_cids=local_cids, local_launches=all_local_tokens,
                removed_cids=removed_cids,
            )
            if did_remove:
                removed_sites.add(fcid)
            if err is not None:
                problems.append(err)
        # Phase 2: Acquire every follower site lock and hold them through final ownership reread, final sweep,
        # and `shutil.rmtree(root)`. If a concurrent `follow` launch still holds a site lock, this raises
        # `SystemExit` and preserves `root` (its classes and recovery records).
        site_lock_fds = e2e_scenario._acquire_site_locks(
            root, wait_seconds=2.0 if removed_sites else 0.0, action="complete down for"
        )
        try:
            refreshed_cids, refreshed_launches, refreshed_invocations = _local_ownership_records(root)
            refreshed_tokens = refreshed_launches | refreshed_invocations
            tokens_changed = (refreshed_cids != local_cids) or (refreshed_tokens != all_local_tokens)
            local_cids = refreshed_cids
            local_launches = refreshed_launches
            local_invocations = refreshed_invocations
            all_local_tokens = refreshed_tokens
            has_local_tokens = bool(local_cids or all_local_tokens)
            if tokens_changed or has_local_tokens:
                for site in ALL_FOLLOWERS:
                    if tokens_changed or site not in removed_sites:
                        _, err = _remove_non_e2e_by_cid(
                            site.container(args.name), args.name, root,
                            require_owner=True, require_local=True,
                            local_cids=local_cids, local_launches=all_local_tokens,
                            removed_cids=removed_cids,
                        )
                        if err is not None:
                            problems.append(err)
            for target_name in (
                f"{args.name}-cli",
                f"{args.name}-scala-cli-check",
                f"{args.name}-proxy",
                ref(args.name),
                *(extraction_container(args.name, pool) for pool in POOLS),
            ):
                _, err = _remove_non_e2e_by_cid(
                    target_name, args.name, root,
                    require_owner=True, require_local=True,
                    local_cids=local_cids, local_launches=all_local_tokens,
                    removed_cids=removed_cids,
                )
                if err is not None:
                    problems.append(err)
            # Directly inspect every locally recorded CID (catches renamed containers whose bind
            # mounts still reference `root` or that still belong to this run).
            for cid in sorted(local_cids):
                if cid in removed_cids:
                    continue
                _, err = _remove_non_e2e_by_cid(
                    cid, args.name, root,
                    require_owner=True, require_local=True,
                    local_cids=local_cids, local_launches=all_local_tokens,
                    removed_cids=removed_cids,
                )
                if err is not None:
                    problems.append(err)
            # Resolve every locally recorded launch and invocation token via Docker label lookup
            # so a renamed container or one whose CID file was never written is still inspected.
            for label_key, token_set in (("launch", local_launches), ("invocation", local_invocations)):
                for token in sorted(token_set):
                    try:
                        listed = docker("ps", "-aq", "--no-trunc", "--filter",
                                        f"label={LABEL}.{label_key}={token}", check=False)
                    except (SystemExit, subprocess.SubprocessError, OSError) as exc:
                        problems.append(f"could not look up {label_key} token {token}: {exc}")
                        continue
                    if listed is None or getattr(listed, "returncode", 0) != 0:
                        detail = (getattr(listed, "stderr", "") or "").strip() if listed is not None else "no result"
                        problems.append(f"could not look up {label_key} token {token}: {detail}")
                        continue
                    for cid in (line.strip() for line in (getattr(listed, "stdout", "") or "").splitlines() if line.strip()):
                        if cid in removed_cids:
                            continue
                        _, err = _remove_non_e2e_by_cid(
                            cid, args.name, root,
                            require_owner=True, require_local=True,
                            local_cids=local_cids, local_launches=all_local_tokens,
                            removed_cids=removed_cids,
                        )
                        if err is not None:
                            problems.append(err)
            if not problems and root.exists():
                if not _has_devnet_evidence(root, local_cids, all_local_tokens, removed_cids):
                    problems.append(f"{root} has no devnet ownership evidence; refusing to delete")
                else:
                    problems.extend(find_overlapping_mounts(root, docker_fn=docker))
            if problems:
                if root.exists():
                    raise SystemExit(f"cannot complete down for {root}: {'; '.join(problems)}")
            elif root.exists():
                with acquire_database_leases(root):
                    try:
                        shutil.rmtree(root)
                    except OSError as exc:
                        raise SystemExit(f"cannot complete down for {root}: {exc}")
                if root.exists():
                    raise SystemExit(f"cannot complete down for {root}: directory still exists")
        finally:
            for fd in site_lock_fds:
                os.close(fd)
        if not quiet:
            print(json.dumps({"down": True}))
    finally:
        os.close(lock_fd)
