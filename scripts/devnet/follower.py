# SPDX-License-Identifier: Apache-2.0
"""The Scala follower process: run it, watch it, detect validation problems."""
import fcntl
import json
import os
import signal
import subprocess
import sys
import threading
import time
import uuid
from cleanup import LABEL
from .cluster import database_mounts, freeze_classes, scala_container
_DEFAULT_FREEZE_CLASSES = freeze_classes
from .consensus import configuration, trusted_pools, write_whole
from .util import ENTRY, FollowerSite, SINGLE_FOLLOWER, data_root, docker, is_docker_absent, read_log, stall_dump_arguments

STOP_SECONDS = 30  # `docker stop -t`: SIGTERM, a kill after this long; the node ends far sooner (issue 89)
LAUNCH_ID_ENV = "SCARAB_FOLLOW_LAUNCH_ID"
# the launch token of a standalone `follow`, for a caller that finds the container by it; `follow` makes one otherwise
STANDALONE_TOKEN_ENV = "SCARAB_FOLLOW_TOKEN"
RUN_ID_ENV = "SCARAB_FOLLOW_RUN_ID"


def given_classes(args):
    """The directory of another build's classes that the follower runs (`--classes`, `SCARAB_FOLLOW_CLASSES`), or
    None when it runs this checkout's."""
    return getattr(args, "classes", None) or os.environ.get("SCARAB_FOLLOW_CLASSES")


def own_build(args):
    """True when the follower runs the classes of this checkout, not another build's (`given_classes`)."""
    return not given_classes(args)


def follow(args):
    root = data_root(args.name)
    site = FollowerSite(getattr(args, "instance", None))
    lock_path = site.lock_file(root)
    lock_path.parent.mkdir(parents=True, exist_ok=True)
    lock_fd = os.open(lock_path, os.O_CREAT | os.O_RDWR, 0o600)
    try:
        fcntl.flock(lock_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        os.close(lock_fd)
        raise SystemExit(f"{site.role} ({site.container(args.name)}) is already running for {args.name}")
    try:
        launch_id = os.environ.get(LAUNCH_ID_ENV) or None
        run_id = os.environ.get(RUN_ID_ENV) or None
        # Under the site lock and before reading ports or writing any site files, verify that a
        # delayed e2e child still belongs to the active run and launch record.
        if run_id is not None:
            run_id_path = root / "e2e-run-id"
            if not run_id_path.exists() or run_id_path.read_text().strip() != run_id:
                raise SystemExit(f"stale {site.role} launch for superseded e2e run {run_id}")
        if launch_id is not None:
            if not site.launch_record(root, launch_id).exists():
                raise SystemExit(f"stale {site.role} launch {launch_id}: launch record is absent")
        # Before modifying classes or unlinking any CID file, verify that no previous standalone
        # container (recorded by CID or by an interrupted standalone launch token) is still present.
        for existing_cid_path in {site.cid_file(root), site.cid_file(root, launch_id)}:
            if existing_cid_path.exists():
                prev_cid = existing_cid_path.read_text().strip()
                if prev_cid:
                    insp = docker("inspect", "--format", "{{.Id}}", prev_cid, check=False)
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
                listed = docker("ps", "-aq", "--no-trunc", "--filter", f"label={LABEL}.launch={prev_token}",
                                check=False)
                if listed is None or listed.returncode != 0:
                    detail = (listed.stderr if listed is not None else "").strip() or "docker ps failed"
                    raise SystemExit(
                        f"cannot verify whether previous {site.role} launch {prev_token} is absent: {detail}"
                    )
                stranded = [line.strip() for line in (listed.stdout or "").splitlines() if line.strip()]
                if stranded:
                    write_whole(site.cid_file(root), stranded[0] + "\n")
                    raise SystemExit(
                        f"{site.role} container {stranded[0]} from interrupted launch {prev_token} is still present; "
                        f"refusing to overwrite site files"
                    )
        ports = json.loads((root / "ports.json").read_text())
        if launch_id is not None:
            site.launch_claim(root, launch_id).write_text("claimed\n")
        classes = site.classes_dir(root, launch_id)
        if freeze_classes is _DEFAULT_FREEZE_CLASSES:
            classpath = freeze_classes(root, given_classes(args), frozen=classes, docker_fn=docker)
        else:
            classpath = freeze_classes(root, given_classes(args), frozen=classes)
        log = site.log(root)
        mode = getattr(args, "consensus_mode", None)
        port = ports[str(args.node)]
        program = ["follow", "--genesis-dir", "/genesis", "--query-port", str(site.query_port)]
        if mode != "GenesisMode":
            if getattr(args, "trust_node", False):
                program += trusted_pools(root, [port], site=site)
            else:
                program += ["--peer", f"127.0.0.1:{port}"]
        program += configuration(root, mode, [port], site=site)
        plutus_vm = getattr(args, "plutus_vm", None)
        if plutus_vm is not None:
            program += ["--plutus-vm", plutus_vm]
        if own_build(args):
            # the Prometheus endpoint on a listener of its own (an older build, run for a baseline, has no such flag)
            program += ["--metrics-listen", f"127.0.0.1:{site.metrics_port}"]
            # a stall leaves its pipeline state and a fiber dump in the run directory (issue 371)
            stall_flags, stall_mount = stall_dump_arguments(root, site)
            program += stall_flags
        if args.seconds:
            program += ["--seconds", str(args.seconds)]
        mounts = [f"{root / 'genesis'}:/genesis:ro"]
        if own_build(args):
            mounts.append(stall_mount)
        if getattr(args, "db", False):
            # the chain database lives in the run directory, so a later `follow --db` restarts from its snapshot
            db = site.directory(root, "db")
            db.mkdir(exist_ok=True)
            program += ["--db", "/db", "--snapshot-every", getattr(args, "snapshot_every", None) or "1epochs"]
            mounts.extend(database_mounts(db))
        if getattr(args, "local_socket", False):
            # node-to-client, for the same-point whole-state comparison (`compare.whole_state`)
            sock = site.directory(root, "scala-sock")
            sock.mkdir(exist_ok=True)
            sock.chmod(0o777)
            program += ["--local-socket", "/sock/node.socket"]
            mounts.append(f"{sock}:/sock")
        if getattr(args, "listen", None):
            program += ["--listen", args.listen]
        voter = getattr(args, "voter_keys", None)
        if voter:
            # a pool's throwaway keys of the run: credentials read at start, votes cast with the BLS key, and blocks
            # forged only with --voter-forges
            program += ["--forge", "--vrf-skey", "/voter/vrf.skey", "--kes-skey", "/voter/kes.skey",
                        "--opcert", "/voter/opcert.cert", "--shelley-bls-key", "/voter/bls.skey"]
            if not getattr(args, "voter_forges", False):
                program += ["--start-as-non-producing-node"]
            mounts.append(f"{voter}:/voter")
        if getattr(args, "dump_state", False):
            # state digests at every epoch boundary for the db-analyser comparison (`devnet.py oracle`)
            dump = site.directory(root, "dump")
            dump.mkdir(exist_ok=True)
            program += ["--dump-state", "/dump", "--dump-state-at", "epoch-boundaries"]
            mounts.append(f"{dump}:/dump")
        command = scala_container(args, root, classpath, "xyz.kd5ujc.scarab.node.Main", program,
                                  mounts=mounts, name=site.container(args.name), classes=classes)
        effective_launch_id = launch_id
        if effective_launch_id is None:
            effective_launch_id = os.environ.get(STANDALONE_TOKEN_ENV) or uuid.uuid4().hex
            write_whole(standalone_record, effective_launch_id + "\n")
        token_labels = [
            "--label", f"{LABEL}.launch={effective_launch_id}",
            *(["--label", f"{LABEL}.run={run_id}"] if run_id is not None else []),
        ]
        create_args = [*token_labels, *(command[1:] if command[:1] == ["run"] else command)]
        cid_file = site.cid_file(root, launch_id)
        cid_file.unlink(missing_ok=True)
        cancelled = False
        previous_sigterm = None
        if threading.current_thread() is threading.main_thread():
            def on_sigterm(_signum, _frame):
                nonlocal cancelled
                cancelled = True
            previous_sigterm = signal.signal(signal.SIGTERM, on_sigterm)
        try:
            # Separate creation from start, pass the site lock fd through to `docker create` so a
            # killed wrapper keeps the site lock held until creation finishes, and defer SIGTERM
            # until `docker create` returns so cancellation never leaks an unrecorded container.
            created = docker("create", *create_args, check=False, pass_fds=(lock_fd,))
            if created.returncode != 0:
                msg = (created.stderr or created.stdout or "").strip()
                with log.open("a") as out:
                    if msg:
                        out.write(msg + "\n")
                        out.flush()
                        sys.stdout.write(msg + "\n")
                sys.exit(created.returncode)
            cid = (created.stdout or "").strip()
            if cid:
                write_whole(cid_file, cid + "\n")
            if previous_sigterm is not None:
                signal.signal(signal.SIGTERM, previous_sigterm)
                previous_sigterm = None
            if cancelled:
                if cid:
                    docker("rm", "-f", cid, check=False)
                sys.exit(143)
            with log.open("a") as out:
                proc = subprocess.Popen(["docker", "start", "-a", cid],
                                        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
                for line in proc.stdout:
                    out.write(line)
                    out.flush()
                    sys.stdout.write(line)
                sys.exit(proc.wait())
        finally:
            if previous_sigterm is not None:
                signal.signal(signal.SIGTERM, previous_sigterm)
    finally:
        os.close(lock_fd)


def start_follower(name, root, oracle=False, scala_cpus=None, consensus_mode=None, local_socket=False,
                   site=SINGLE_FOLLOWER, plutus_vm=None, launch_id=None, run_id=None, reference_build=None):
    """The `devnet.py follow` process of one follower (`site`) of the run."""
    cmd = [sys.executable, str(ENTRY), "--name", name, "follow",
           *(["--instance", site.key] if site.key is not None else []),
           *(["--plutus-vm", plutus_vm] if plutus_vm is not None else []),
           *(["--consensus-mode", consensus_mode] if consensus_mode is not None else []),
           *(["--reference-build", reference_build] if reference_build is not None else []),
           *(["--dump-state"] if oracle else []),
           *(["--local-socket"] if local_socket else []),
           *(["--scala-cpus", str(scala_cpus)] if scala_cpus is not None else [])]
    kwargs = {"stdout": subprocess.DEVNULL, "stderr": subprocess.DEVNULL}
    if launch_id is not None or run_id is not None:
        env = dict(os.environ)
        if launch_id is not None:
            env[LAUNCH_ID_ENV] = launch_id
        if run_id is not None:
            env[RUN_ID_ENV] = run_id
        kwargs["env"] = env
    return subprocess.Popen(cmd, **kwargs)


def follower_problem(root, follower, site=SINGLE_FOLLOWER):
    """A reason to abort the run if the follower at `site` died or logged an error, else None."""
    events, other = read_log(site.log(root))
    errors = [e for e in events if e["event"] == "error"]
    if errors:
        return f"{site.role} error: {errors[0].get('message', errors[0])}"
    if other:
        return f"unexpected {site.role} output: {other[0][:200]}"
    if follower.poll() is not None:
        return f"{site.role} exited with {follower.returncode}"
    return None


def stop_followers(name, root, followers, settle_seconds=2, attempts=15, node=1, containers=None, ref_container=None):
    """Stop the run's follower (`followers`: site -> `follow` process, the run's one follower) on purpose, so that its
    log is whole and its final tip recorded before it is judged (`site.final_tip`, as `oracle.devnet.stop_follower`
    records the oracle's).

    When `containers` (`{site: container_id_or_None}`) is passed, every Docker operation addresses the launch-scoped
    container ID rather than the reusable site container name so a replacement follower cannot be stopped.
    When `ref_container` is passed, reference PID lookup and SIGSTOP/SIGCONT address that recorded container ID.

    Their only peer, reference node `node`, is frozen (SIGSTOP by PID), so no block or rollback reaches them, and a
    follower's tip is taken as final once two readings of its `/tip`, `settle_seconds` apart, agree (at most
    `attempts` readings after the first): a heuristic, as a node that gets no block cannot say its tip is final. Just
    before the stop is asked for, every follower is checked again: one whose process has ended by then ended by
    itself (`endedBy` `itself`, before the freeze or while frozen), a premature exit kept with its status. The others
    are stopped with SIGTERM (`docker stop -t STOP_SECONDS`, whose own status is checked), so each node ends its
    log itself and its `follow` process writes every line; they ended on the run's request (`endedBy` `stop`). The
    node is continued in every case. A tip is recorded only for a follower that ended on the request. Each record is
    also written to the run dir (`site.stop_record`, `follower-stop.json`). Returns ({site: {"premature":
    status or None, "endedBy", "endedAt", "finalTip", "exit"}}, problems): what went wrong with the stop itself (a
    stop command that failed, a follower that did not end, a node that could not be continued); `stop_failures`
    judges the statuses."""
    from oracle import devnet as oracle_devnet

    def target_for(site):
        return site.container(name) if containers is None else containers.get(site)

    def read_tip(site):
        if containers is None:
            return oracle_devnet.follower_tip(name, site)
        target = containers.get(site)
        return None if target is None else oracle_devnet.follower_tip(name, site, container=target)

    def lookup_pid():
        return (oracle_devnet.node_pid(name, node) if ref_container is None
                else oracle_devnet.node_pid(name, node, container=ref_container))

    def send_signal(pid_, sig):
        return (oracle_devnet.signal_node(name, pid_, sig) if ref_container is None
                else oracle_devnet.signal_node(name, pid_, sig, container=ref_container))

    report = {site: {"premature": process.poll(), "endedBy": None, "endedAt": None, "finalTip": None, "exit": None}
              for site, process in followers.items()}
    for site, record in report.items():
        if record["premature"] is not None:
            record.update(endedBy="itself", endedAt="before the freeze")
        site.final_tip(root).unlink(missing_ok=True)
    problems, pid, resumed, running = [], None, True, []
    try:
        try:
            pid = lookup_pid()
        except (subprocess.TimeoutExpired, SystemExit):
            pid = None
        alive = [site for site in followers if report[site]["premature"] is None]
        if pid is not None:
            resumed = False  # from here a SIGSTOP may have been delivered, whatever docker reports
            if send_signal(pid, "STOP"):
                last, settled = {site: read_tip(site) for site in alive}, {}
                for _ in range(attempts):
                    if len(settled) == len(alive):
                        break
                    time.sleep(settle_seconds)
                    for site in alive:
                        if site not in settled:
                            now = read_tip(site)
                            if now is not None and now == last[site]:
                                settled[site] = now
                            last[site] = now
                for site, tip in settled.items():
                    report[site]["finalTip"] = tip
        # liveness again just before the request: an end until now is the follower's own, not the stop's
        for site in alive:
            status = followers[site].poll()
            if status is None:
                running.append(site)
            else:
                report[site].update(premature=status, endedBy="itself", endedAt="while frozen", finalTip=None)
        if running:
            docker_targets = [target_for(site) for site in running if target_for(site) is not None]
            for site in running:
                if target_for(site) is None:
                    followers[site].terminate()
            if docker_targets:
                try:
                    command = docker("stop", "-t", str(STOP_SECONDS), *docker_targets,
                                     check=False, timeout=STOP_SECONDS + 60)
                    if command.returncode != 0:
                        problems.append(f"docker stop of the followers returned {command.returncode}: "
                                        f"{(command.stderr or '').strip()[:300]}")
                except subprocess.TimeoutExpired:
                    problems.append(f"docker stop of the followers did not return within {STOP_SECONDS + 60} s")
        for site in running:
            try:
                report[site].update(exit=followers[site].wait(timeout=60), endedBy="stop")
            except subprocess.TimeoutExpired:
                problems.append(f"the {site.role} did not end within {STOP_SECONDS + 60} s of its stop")
    finally:
        if pid is not None and not resumed:
            resumed = any(send_signal(pid, "CONT") for _ in range(3))
    if not resumed:
        problems.append(f"reference node {node} (pid {pid}) could not be confirmed continued after SIGSTOP")
    for site, record in report.items():
        if record["endedBy"] != "stop":
            record["finalTip"] = None
        elif record["finalTip"] is not None:
            site.final_tip(root).write_text(json.dumps(record["finalTip"]))
        site.stop_record(root).write_text(json.dumps(record))
    return report, problems


# The status a follower's `follow` process ends with when the run's SIGTERM ended its node: the container's, the
# JVM's own once its shutdown hooks have run, 128 + 15. Every stop of the e2e runs so far ended so; 137 is a kill
# after `STOP_SECONDS`, and any other status is not the end of a SIGTERM.
STOP_STATUS = 143


def stop_failures(stops):
    """{site: [failure]} of a stop report (`stop_followers`): a follower that ended on the run's request with another
    status than `STOP_STATUS`, and one that ended by itself with 0, which an e2e follower never does (a premature
    end with any other status is the follower's own failure already, `summarize_e2e`)."""
    out = {}
    for site, record in stops.items():
        if record["endedBy"] == "stop" and record["exit"] != STOP_STATUS:
            killed = " (killed after the stop's limit)" if record["exit"] == 137 else ""
            out[site] = [f"the follower ended with {record['exit']} on the run's stop{killed}, not {STOP_STATUS}, the "
                         f"end of a SIGTERM"]
        elif record["endedBy"] == "itself" and record["premature"] == 0:
            out[site] = [f"the follower ended by itself with 0 {record['endedAt']}, before the run asked it to stop"]
    return out
