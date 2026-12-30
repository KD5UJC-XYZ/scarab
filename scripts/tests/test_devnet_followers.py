# SPDX-License-Identifier: Apache-2.0
"""The Scala follower of an `e2e` run: its names and ports, the comparisons with the reference (a judgment stands
once made), the run's own stop of it, the judgment of its whole log, `follow --reference-build` reaching the node's
command line, and `--plutus-vm` / `--instance` multi-follower and forging harness options.

Run from the repository root:  python3 -m unittest discover -s scripts/tests -v
"""
import contextlib
import fcntl
import hashlib
import io
import json
import os
import pathlib
import shutil
import signal
import subprocess
import sys
import tempfile
import types
import unittest
from unittest.mock import Mock, patch

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

from devnet import cli, cluster, compare, consensus, eraview, follower, ntcquery, util  # noqa: E402
from devnet.scenarios import e2e as e2e_scenario  # noqa: E402
from devnet.scenarios import pool as pool_scenario  # noqa: E402
from devnet.scenarios import pool_eras as pool_eras_scenario  # noqa: E402
from devnet.util import FollowerSite, SINGLE_FOLLOWER  # noqa: E402
from oracle.finality import Block, FollowerChain  # noqa: E402


def h(n):
    return f"{n:064x}"


def fake_cid(tag):
    return hashlib.sha256(tag.encode()).hexdigest()


def docker_inspect_json(cid, kind=None, owner=None, run=None, launch=None, invocation=None, mounts=()):
    """Render an authentic `docker inspect --format '{{json .}}'` payload (omitting absent labels, as Docker
    28.5.1 does, rather than pipe-delimited synthetic strings)."""
    labels = {}
    if kind is not None:
        labels[f"{cluster.LABEL}.kind"] = kind
    if owner is not None:
        labels[f"{cluster.LABEL}.owner"] = owner
    if run is not None:
        labels[f"{cluster.LABEL}.run"] = run
    if launch is not None:
        labels[f"{cluster.LABEL}.launch"] = launch
    if invocation is not None:
        labels[f"{cluster.LABEL}.invocation"] = invocation
    return json.dumps({
        "Id": cid,
        "Config": {"Labels": labels},
        "Mounts": [{"Type": "bind", "Source": str(src), "Destination": "/db"} for src in mounts],
    }) + "\n"


def blocks(numbers, fork=0):
    """Blocks with numbers `numbers` at slots 10 * (number + 1), hashed by number (and `fork`, for a rival chain)."""
    return [Block(10 * (n + 1), h(n + 1000 * fork), n) for n in numbers]


def log_text(chain, partial=None):
    """A follower log of one session from Origin that extends `chain`, with non-chain lines, ending with a newline
    (or with the start of a line still being written, `partial`)."""
    lines = [json.dumps({"event": "started"}), "SLF4J: a banner line", json.dumps({"event": "connected",
                                                                                 "intersection": {"origin": True}})]
    lines += [json.dumps({"event": "extended", "era": "Conway",
                          "block": {"slot": b.slot, "blockNo": b.block_no, "hash": b.hash}}) for b in chain]
    return "\n".join(lines) + "\n" + (partial or "")


def tip_of(blocks_):
    return {"slot": blocks_[-1].slot, "hash": blocks_[-1].hash}



class MockDocker:
    """Reusable Docker CLI mock backed by an in-memory container table (`cid -> {name, labels, mounts}`).

    Answers `create`, `inspect` (both `{{json .}}` and simple label format), `ps -aq --no-trunc`
    (with optional `--filter label=k=v`), and `rm -f` authentically so tests avoid repeating boilerplate.
    """

    def __init__(self, *, fail_rm=()):
        self.containers = {}
        self.calls = []
        self.removed = []
        self.fail_rm = set(fail_rm)
        self._seq = 0

    def register(self, cid, *, name=None, labels=None, mounts=()):
        self.containers[cid] = {
            "Id": cid,
            "Name": name or cid[:12],
            "Config": {"Labels": dict(labels or {})},
            "Mounts": [{"Type": "bind", "Source": str(m), "Destination": "/mount"} for m in mounts],
        }
        return cid

    def _find(self, target):
        if target in self.containers:
            return target
        for cid, info in self.containers.items():
            if info["Name"] == target:
                return cid
        return None

    def __call__(self, *args, **kwargs):
        self.calls.append(args)
        cmd = args[0] if args else ""
        if cmd == "create":
            self._seq += 1
            cid = fake_cid(f"mock-created-{self._seq}")
            name = None
            labels = {}
            i = 1
            while i < len(args):
                if args[i] == "--name" and i + 1 < len(args):
                    name = args[i + 1]
                    i += 2
                elif args[i] == "--label" and i + 1 < len(args) and "=" in args[i + 1]:
                    k, v = args[i + 1].split("=", 1)
                    labels[k] = v
                    i += 2
                else:
                    i += 1
            self.register(cid, name=name, labels=labels)
            return subprocess.CompletedProcess(args, 0, cid + "\n", "")
        if cmd == "ps":
            filt = None
            for i, a in enumerate(args):
                if a == "--filter" and i + 1 < len(args) and args[i + 1].startswith("label="):
                    filt = args[i + 1][len("label="):]
            out = []
            for cid, info in self.containers.items():
                if filt is not None:
                    k, _, v = filt.partition("=")
                    if info["Config"]["Labels"].get(k) != v:
                        continue
                out.append(cid)
            return subprocess.CompletedProcess(args, 0, ("\n".join(out) + "\n") if out else "", "")
        if cmd == "inspect":
            target = args[-1]
            cid = self._find(target)
            if cid is None:
                return subprocess.CompletedProcess(args, 1, "", f"Error: No such object: {target}")
            info = self.containers[cid]
            if "{{json .}}" in args:
                return subprocess.CompletedProcess(args, 0, json.dumps(info) + "\n", "")
            labels = info["Config"]["Labels"]
            return subprocess.CompletedProcess(
                args, 0,
                f"{labels.get(f'{cluster.LABEL}.kind', '')} {labels.get(f'{cluster.LABEL}.owner', '')}\n",
                "",
            )
        if cmd == "rm":
            target = args[-1]
            cid = self._find(target)
            if target in self.fail_rm or (cid and cid in self.fail_rm):
                return subprocess.CompletedProcess(args, 1, "", "rm refused")
            if cid is not None:
                self.removed.append(cid)
                del self.containers[cid]
            return subprocess.CompletedProcess(args, 0, "", "")
        return subprocess.CompletedProcess(args, 0, "", "")


class FollowerSiteTest(unittest.TestCase):
    def test_the_only_follower_keeps_every_name_and_port_a_run_has_had(self):
        root = pathlib.Path("/run")
        site = SINGLE_FOLLOWER
        self.assertEqual(site.container("n"), "n-scala")
        self.assertEqual(site.log(root), root / "follower.jsonl")
        self.assertEqual([site.directory(root, d).name for d in ("scala-sock", "stall", "db", "dump", "classes",
                                                                  "whole-state")],
                         ["scala-sock", "stall", "db", "dump", "classes", "whole-state"])
        self.assertEqual((site.query_port, site.metrics_port), (util.QUERY_PORT, util.METRICS_PORT))
        self.assertEqual((util.QUERY_PORT, util.METRICS_PORT), (7071, 12798))
        self.assertEqual((site.final_tip(root), site.stop_record(root)),
                         (root / "follower-tip.json", root / "follower-stop.json"))

    def test_the_port_reading_sees_a_jvm_listener_in_the_ipv6_table_after_the_ipv4_one(self):
        # a JVM's 127.0.0.1 listener is an IPv4-mapped IPv6 socket, listed in tcp6
        tcp = ("  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode\n"
               "   0: 0100007F:9C4B 00000000:0000 0A 00000000:00000000 00:00000000 00000000  1000        0 1 1\n")
        tcp6 = ("  sl  local_address                         remote_address                        st tx_queue\n"
                "   0: 0000000000000000FFFF00000100007F:1BA0 00000000000000000000000000000000:0000 0A 00000000:00000000"
                " 00:00000000 00000000  1000        0 155865501 1\n")
        self.assertEqual(cluster.listening_ports(tcp + tcp6), {0x9C4B, 0x1BA0})

    def test_keyed_followers_get_distinct_names_ports_and_directories(self):
        root = pathlib.Path("/run")
        scarab = FollowerSite("scarab")
        scalus = FollowerSite("scalus")
        self.assertEqual(scarab.container("n"), "n-scala-scarab")
        self.assertEqual(scalus.container("n"), "n-scala-scalus")
        self.assertEqual(scarab.log(root), root / "follower-scarab.jsonl")
        self.assertEqual(scalus.log(root), root / "follower-scalus.jsonl")
        self.assertEqual((scarab.final_tip(root), scalus.stop_record(root)),
                         (root / "follower-tip-scarab.json", root / "follower-stop-scalus.json"))
        self.assertEqual(len({SINGLE_FOLLOWER.query_port, scarab.query_port, scalus.query_port}), 3)
        self.assertEqual(len({SINGLE_FOLLOWER.metrics_port, scarab.metrics_port, scalus.metrics_port}), 3)
        self.assertEqual(util.follower_plan(None), [(SINGLE_FOLLOWER, None)])
        self.assertEqual(util.follower_plan(["scalus"]), [(SINGLE_FOLLOWER, "scalus")])
        self.assertEqual(util.follower_plan(["scarab", "scalus"]),
                         [(scarab, "scarab"), (scalus, "scalus")])
        with self.assertRaises(SystemExit):
            util.follower_plan(["scalus", "scalus"])
        with self.assertRaises(ValueError):
            FollowerSite("unknown")

    def test_down_removes_the_follower_and_the_reference_containers(self):
        removed = []

        def fake_docker(*a, **k):
            if a[0] == "inspect":
                target = a[-1]
                # Simulate realistic `docker inspect --format '{{json .}}'` payloads (absent `run` key omitted).
                tokens = {
                    "n-scala": docker_inspect_json("cid-n-scala", kind="devnet", owner="n", launch="tok-scala"),
                    "n-scala-scarab": docker_inspect_json("cid-n-scala-scarab", kind="devnet", owner="n", launch="tok-scarab"),
                    "n-scala-scalus": docker_inspect_json("cid-other", kind="devnet", owner="other-run", launch="tok-other"),
                    "n-cli": docker_inspect_json("cid-n-cli", kind="devnet", owner="n", launch="tok-cli"),
                    "n-ref": docker_inspect_json("cid-n-ref", kind="devnet", owner="n", launch="ref-tok-n"),
                    "n-extract-1": docker_inspect_json("cid-n-extract-1", kind="devnet", owner="n", invocation="inv-1"),
                    "n-extract-2": docker_inspect_json("cid-n-extract-2", kind="devnet", owner="n", invocation="inv-2"),
                    "n-extract-3": docker_inspect_json("cid-n-extract-3", kind="devnet", owner="n", invocation="inv-3"),
                }
                if target in tokens:
                    return types.SimpleNamespace(returncode=0, stdout=tokens[target], stderr="")
                return types.SimpleNamespace(returncode=1, stdout="", stderr=f"Error: No such object: {target}")
            if a[0] == "rm":
                removed.append(a[2])
            return types.SimpleNamespace(returncode=0, stdout="", stderr="")

        with tempfile.TemporaryDirectory() as d:
            run_root = pathlib.Path(d) / "run"
            run_root.mkdir()
            SINGLE_FOLLOWER.standalone_launch_record(run_root).write_text("tok-scala\n")
            FollowerSite("scarab").standalone_launch_record(run_root).write_text("tok-scarab\n")
            (run_root / "cli.launch").write_text("tok-cli\n")
            (run_root / "ref.launch").write_text("ref-tok-n\n")
            for pool in (1, 2, 3):
                (run_root / f"extract-{pool}.invocation").write_text(f"inv-{pool}\n")
            with patch.object(cluster, "data_root", return_value=run_root), \
                    patch.object(cluster, "docker", side_effect=fake_docker):
                cluster.down(types.SimpleNamespace(name="n"), quiet=True)
        self.assertEqual(removed,
                         ["cid-n-scala", "cid-n-scala-scarab",
                          "cid-n-cli", "cid-n-ref", "cid-n-extract-1", "cid-n-extract-2", "cid-n-extract-3"])
        self.assertNotIn("cid-other", removed)
        self.assertNotIn("n-scala-scalus", removed)


class FollowerProcessTest(unittest.TestCase):
    def follow(self, argv=None):
        """(program arguments, scala_container keywords, frozen directory) of `follow`: called directly, or, with
        `argv` (the arguments after `devnet.py --name n`), parsed by `devnet.py` as a run started by another run
        (`cli.RUN_MARKER`), so neither the free-space check nor the size line runs."""
        seen = {}

        def container(args, root, classpath, main, program, mounts=(), name=None, classes=None, **_kw):
            seen.update(program=cluster.node_program(args, program), mounts=mounts, name=name, classes=classes)
            if "--topology" in program:
                top = pathlib.Path(program[program.index("--topology") + 1])
                seen["topology"] = json.loads((root / "genesis" / top.name).read_text())
            return ["run"]
        process = Mock(stdout=[], wait=Mock(return_value=0))
        def fake_docker(*cmd, **kw):
            if cmd[:1] == ("create",):
                return subprocess.CompletedProcess(cmd, 0, "cid-n-scala\n", "")
            return subprocess.CompletedProcess(cmd, 0, "", "")
        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d) / "n"
            (root / "genesis").mkdir(parents=True)
            (root / "ports.json").write_text(json.dumps({"1": 3001}))
            args = types.SimpleNamespace(name="n", node=1, seconds=None, local_socket=True)
            with patch.object(follower, "data_root", return_value=root), \
                    patch.object(follower, "freeze_classes",
                                 side_effect=lambda r, previous, frozen: seen.update(frozen=frozen) or "cp"), \
                    patch.object(follower, "scala_container", side_effect=container), \
                    patch.object(follower, "docker", side_effect=fake_docker), \
                    patch.object(follower.subprocess, "Popen", return_value=process), \
                    patch.dict(os.environ, {cli.RUN_MARKER: "n"}), \
                    patch.object(sys, "argv", ["devnet.py", "--name", "n", *(argv or ())]), \
                    self.assertRaises(SystemExit):
                if argv is None:
                    follower.follow(args)
                else:
                    cli.main()
            return seen, root

    def test_the_follower_runs_with_its_ports_socket_stall_and_classes(self):
        seen, root = self.follow()
        program = seen["program"]
        self.assertEqual(program[program.index("--query-port") + 1], "7071")
        self.assertEqual(program[program.index("--metrics-listen") + 1], "127.0.0.1:12798")
        self.assertEqual(seen["name"], "n-scala")
        self.assertEqual(seen["classes"], root / "classes")
        self.assertEqual(seen["frozen"], root / "classes")
        self.assertIn(f"{root / 'scala-sock'}:/sock", seen["mounts"])
        self.assertIn(f"{root / 'stall'}:/stall", seen["mounts"])
        self.assertNotIn("--plutus-vm", program, "default run omits --plutus-vm")

    def test_a_trusted_devnet_node_reaches_the_follower_as_a_local_root(self):
        seen, _ = self.follow(["follow", "--trust-node"])
        self.assertNotIn("--peer", seen["program"])
        self.assertNotIn("--config", seen["program"])
        group, = seen["topology"]["localRoots"]
        self.assertIs(group["trustable"], True)
        self.assertEqual(group["accessPoints"], [{"address": "127.0.0.1", "port": 3001}])
        default, _ = self.follow(["follow"])
        self.assertIn("--peer", default["program"])
        self.assertNotIn("--topology", default["program"])

    def test_the_reference_build_reaches_the_nodes_command_line_as_given(self):
        # passed on as the node takes it, the value unchecked here: the node parses it (`ReferenceBuildFlag.parse`)
        for build in ("leios-rc-2026w50", "11.1", "not-a-build"):
            seen, _ = self.follow(["follow", "--reference-build", build])
            program = seen["program"]
            self.assertEqual(program[:1], ["follow"])
            self.assertEqual(program.count("--reference-build"), 1)
            self.assertEqual(program[program.index("--reference-build") + 1], build)

    def test_without_the_flag_the_node_runs_its_own_default_build(self):
        for argv in (None, ["follow"]):
            seen, _ = self.follow(argv)
            self.assertNotIn("--reference-build", seen["program"])

    def test_every_scenario_gives_its_node_the_reference_build_and_no_other_program(self):
        args = types.SimpleNamespace(name="n", reference_build="11.2")
        with patch.object(cluster, "jdk_image", return_value="scarab-jdk:test"), \
                patch.object(cluster, "runtime_cache", return_value=pathlib.Path("/c")):  # a fresh checkout has none
            def command(program):
                return cluster.scala_container(args, pathlib.Path("/run"), "/run/classes/node", "Main", program)
            self.assertEqual(command(["follow", "--db", "/db"])[-5:],
                             ["follow", "--db", "/db", "--reference-build", "11.2"])
            self.assertNotIn("--reference-build", command(["--db", "/db"]))

    def test_the_child_cli_names_no_evaluator_and_no_instance(self):
        with patch.object(follower.subprocess, "Popen") as launch:
            follower.start_follower("audit", pathlib.Path("/tmp/audit"), local_socket=True)
        self.assertEqual(launch.call_args.args[0], [
            sys.executable, str(follower.ENTRY), "--name", "audit", "follow", "--local-socket"])

    def test_the_child_cli_passes_instance_and_plutus_vm_when_requested(self):
        with patch.object(follower.subprocess, "Popen") as launch:
            follower.start_follower("audit", pathlib.Path("/tmp/audit"), local_socket=True,
                                    site=FollowerSite("scalus"), plutus_vm="scalus")
        self.assertEqual(launch.call_args.args[0], [
            sys.executable, str(follower.ENTRY), "--name", "audit", "follow",
            "--instance", "scalus", "--plutus-vm", "scalus", "--local-socket"])

    def test_follow_passes_plutus_vm_and_uses_instance_site(self):
        seen, root = self.follow(["follow", "--instance", "scalus", "--plutus-vm", "scalus"])
        program = seen["program"]
        self.assertEqual(program[program.index("--plutus-vm") + 1], "scalus")
        self.assertEqual(seen["name"], "n-scala-scalus")
        self.assertEqual(seen["classes"], root / "classes-scalus")
        self.assertEqual(program[program.index("--query-port") + 1], str(FollowerSite("scalus").query_port))

    def test_a_problem_is_the_followers_error_output_or_exit(self):
        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d)
            running = Mock(poll=Mock(return_value=None))
            SINGLE_FOLLOWER.log(root).write_text(json.dumps({"event": "started"}) + "\n")
            self.assertIsNone(follower.follower_problem(root, running))
            self.assertEqual(follower.follower_problem(root, Mock(poll=Mock(return_value=1), returncode=1)),
                             "follower exited with 1")
            SINGLE_FOLLOWER.log(root).write_text(json.dumps({"event": "error", "message": "boom"}) + "\n")
            self.assertEqual(follower.follower_problem(root, running), "follower error: boom")

    def test_duplicate_follow_does_not_disturb_live_classes_or_cid(self):
        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d) / "n"
            site = FollowerSite("scalus")
            classes = site.directory(root, "classes")
            classes.mkdir(parents=True)
            marker = classes / "live.class"
            marker.write_text("original-bytes")
            (root / "ports.json").write_text(json.dumps({"1": 3001}))
            cid = site.cid_file(root)
            cid.write_text("cid-live-123\n")
            lock_fd = os.open(site.lock_file(root), os.O_CREAT | os.O_RDWR, 0o600)
            try:
                fcntl.flock(lock_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
                args = types.SimpleNamespace(name="n", node=1, instance="scalus", seconds=None, local_socket=True)
                with patch.object(follower, "data_root", return_value=root), \
                        patch.object(follower, "freeze_classes") as freeze, \
                        patch.object(follower.subprocess, "Popen") as popen:
                    with self.assertRaises(SystemExit) as raised:
                        follower.follow(args)
                self.assertIn("already running", str(raised.exception))
                self.assertFalse(freeze.called)
                self.assertFalse(popen.called)
                self.assertEqual(marker.read_text(), "original-bytes")
                self.assertEqual(cid.read_text(), "cid-live-123\n")
            finally:
                os.close(lock_fd)

    def test_retry_standalone_follow_preserves_classes_and_cid_when_previous_container_alive_or_unknown(self):
        for case, insp in (
            ("live", subprocess.CompletedProcess(("inspect",), 0, "cid-still-live\n", "")),
            ("unknown", subprocess.CompletedProcess(("inspect",), 1, "", "dial unix /var/run/docker.sock: connect: no such file or directory")),
        ):
            with self.subTest(case=case), tempfile.TemporaryDirectory() as d:
                root = pathlib.Path(d) / "n"
                site = FollowerSite("scalus")
                classes = site.classes_dir(root)
                classes.mkdir(parents=True)
                marker = classes / "live.class"
                marker.write_text("original-bytes")
                (root / "ports.json").write_text(json.dumps({"1": 3001}))
                cid = site.cid_file(root)
                cid.write_text("cid-still-live\n")
                docker_calls = []

                def fake_docker(*a, **k):
                    docker_calls.append(a)
                    if a[:1] == ("inspect",):
                        return insp
                    return subprocess.CompletedProcess(a, 0, "", "")

                args = types.SimpleNamespace(name="n", node=1, instance="scalus", seconds=None, local_socket=True)
                with patch.object(follower, "data_root", return_value=root), \
                        patch.object(follower, "freeze_classes") as freeze, \
                        patch.object(follower, "docker", side_effect=fake_docker), \
                        patch.object(follower.subprocess, "Popen") as popen:
                    with self.assertRaises(SystemExit):
                        follower.follow(args)
                self.assertFalse(freeze.called)
                self.assertFalse(popen.called)
                self.assertEqual([c for c in docker_calls if c[:1] == ("create",)], [])
                self.assertEqual(marker.read_text(), "original-bytes")
                self.assertEqual(cid.read_text(), "cid-still-live\n")

    def test_keyed_followers_use_distinct_consensus_config_and_topology(self):
        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d) / "n"
            genesis = root / "genesis"
            genesis.mkdir(parents=True)
            (genesis / "configuration.yaml").write_text(json.dumps({"RequiresNetworkMagic": "RequiresMagic"}))
            single_flags = consensus.configuration(root, "GenesisMode", [3000])
            scarab_flags = consensus.configuration(root, "GenesisMode", [3001], site=FollowerSite("scarab"))
            scalus_flags = consensus.configuration(root, "GenesisMode", [3002], site=FollowerSite("scalus"))
            self.assertEqual(single_flags, ["--config", "/genesis/scala-consensus-configuration.json",
                                            "--topology", "/genesis/scala-consensus-topology.json"])
            self.assertEqual(scarab_flags, ["--config", "/genesis/scala-consensus-configuration-scarab.json",
                                            "--topology", "/genesis/scala-consensus-topology-scarab.json"])
            self.assertEqual(scalus_flags, ["--config", "/genesis/scala-consensus-configuration-scalus.json",
                                            "--topology", "/genesis/scala-consensus-topology-scalus.json"])
            scarab_topo = json.loads((genesis / "scala-consensus-topology-scarab.json").read_text())
            scalus_topo = json.loads((genesis / "scala-consensus-topology-scalus.json").read_text())
            self.assertEqual(scarab_topo["localRoots"][0]["accessPoints"], [{"address": "127.0.0.1", "port": 3001}])
            self.assertEqual(scalus_topo["localRoots"][0]["accessPoints"], [{"address": "127.0.0.1", "port": 3002}])

            seen_scarab, _ = self.follow(["follow", "--instance", "scarab", "--trust-node"])
            self.assertIn("/genesis/scala-consensus-topology-scarab.json", seen_scarab["program"])

    def test_follow_sigterm_during_docker_create_records_cid_and_removes_container(self):
        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d) / "n"
            (root / "genesis").mkdir(parents=True)
            (root / "ports.json").write_text(json.dumps({"1": 3001}))
            site = FollowerSite("scalus")
            launch_id = "launch-sigterm-test"
            site.launch_record(root, launch_id).write_text("launched\n")
            docker_calls = []

            def fake_docker(*cmd, **kw):
                docker_calls.append(cmd)
                if cmd[:1] == ("create",):
                    os.kill(os.getpid(), signal.SIGTERM)
                    return subprocess.CompletedProcess(cmd, 0, "cid-cancelled-123\n", "")
                return subprocess.CompletedProcess(cmd, 0, "", "")

            args = types.SimpleNamespace(name="n", node=1, instance="scalus", seconds=None, local_socket=True)
            with patch.object(follower, "data_root", return_value=root), \
                    patch.object(follower, "freeze_classes", return_value="cp"), \
                    patch.object(follower, "scala_container", return_value=["run", "--rm", "img"]), \
                    patch.object(follower, "docker", side_effect=fake_docker), \
                    patch.object(follower.subprocess, "Popen") as popen, \
                    patch.dict(os.environ, {follower.LAUNCH_ID_ENV: launch_id}):
                with self.assertRaises(SystemExit) as ended:
                    follower.follow(args)
            self.assertEqual(ended.exception.code, 143)
            self.assertEqual(site.cid_file(root, launch_id).read_text(), "cid-cancelled-123\n")
            self.assertIn(("rm", "-f", "cid-cancelled-123"), docker_calls)
            self.assertFalse(popen.called, "cancelled launch must not start the container")

    def test_follow_sigterm_at_handler_restore_boundary_does_not_start_container(self):
        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d) / "n"
            (root / "genesis").mkdir(parents=True)
            (root / "ports.json").write_text(json.dumps({"1": 3001}))
            site = FollowerSite("scalus")
            launch_id = "launch-sigterm-boundary"
            site.launch_record(root, launch_id).write_text("launched\n")
            docker_calls = []
            real_write_whole = follower.write_whole

            def write_then_sigterm(path, text):
                real_write_whole(path, text)
                os.kill(os.getpid(), signal.SIGTERM)

            def fake_docker(*cmd, **kw):
                docker_calls.append(cmd)
                if cmd[:1] == ("create",):
                    return subprocess.CompletedProcess(cmd, 0, "cid-boundary-456\n", "")
                return subprocess.CompletedProcess(cmd, 0, "", "")

            args = types.SimpleNamespace(name="n", node=1, instance="scalus", seconds=None, local_socket=True)
            with patch.object(follower, "data_root", return_value=root), \
                    patch.object(follower, "freeze_classes", return_value="cp"), \
                    patch.object(follower, "scala_container", return_value=["run", "--rm", "img"]), \
                    patch.object(follower, "docker", side_effect=fake_docker), \
                    patch.object(follower, "write_whole", side_effect=write_then_sigterm), \
                    patch.object(follower.subprocess, "Popen") as popen, \
                    patch.dict(os.environ, {follower.LAUNCH_ID_ENV: launch_id}):
                with self.assertRaises(SystemExit) as ended:
                    follower.follow(args)
            self.assertEqual(ended.exception.code, 143)
            self.assertEqual(site.cid_file(root, launch_id).read_text(), "cid-boundary-456\n")
            self.assertIn(("rm", "-f", "cid-boundary-456"), docker_calls)
            self.assertFalse(popen.called, "SIGTERM right before restore must still cancel start")

    def test_delayed_e2e_child_exits_without_claiming_replacement_site(self):
        for case, setup in (
            ("superseded-run-id", lambda r, s: ((r / "e2e-run-id").write_text("run-new\n"),
                                                s.launch_record(r, "old-launch").write_text("launched\n"))),
            ("missing-launch-record", lambda r, s: (r / "e2e-run-id").write_text("run-old\n")),
        ):
            with self.subTest(case=case), tempfile.TemporaryDirectory() as d:
                root = pathlib.Path(d) / "n"
                root.mkdir(parents=True)
                site = FollowerSite("scalus")
                setup(root, site)
                args = types.SimpleNamespace(name="n", node=1, instance="scalus", seconds=None, local_socket=True)
                with patch.object(follower, "data_root", return_value=root), \
                        patch.object(follower, "freeze_classes") as freeze, \
                        patch.object(follower, "docker") as dck, \
                        patch.dict(os.environ, {follower.RUN_ID_ENV: "run-old",
                                                follower.LAUNCH_ID_ENV: "old-launch"}):
                    with self.assertRaises(SystemExit) as raised:
                        follower.follow(args)
                self.assertIn("stale", str(raised.exception))
                self.assertFalse(freeze.called)
                self.assertFalse(dck.called)
                self.assertFalse(site.launch_claim(root, "old-launch").exists())
                self.assertFalse(site.log(root).exists())

    def test_standalone_follow_recovers_stranded_container_from_launch_record_without_overwriting_classes(self):
        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d) / "n"
            site = FollowerSite("scalus")
            classes = site.classes_dir(root)
            classes.mkdir(parents=True)
            marker = classes / "live.class"
            marker.write_text("original-standalone-classes")
            (root / "ports.json").write_text(json.dumps({"1": 3001}))
            # Previous standalone wrapper died during `docker create` after persisting launch token,
            # before publishing `follower-scalus.cid`.
            site.standalone_launch_record(root).write_text("standalone-tok-77\n")
            docker_calls = []

            def fake_docker(*a, **k):
                docker_calls.append(a)
                if a[:1] == ("ps",) and a[-1] == "label=xyz.kd5ujc.scarab.launch=standalone-tok-77":
                    return subprocess.CompletedProcess(a, 0, "cid-stranded-standalone\n", "")
                return subprocess.CompletedProcess(a, 0, "", "")

            args = types.SimpleNamespace(name="n", node=1, instance="scalus", seconds=None, local_socket=True)
            with patch.object(follower, "data_root", return_value=root), \
                    patch.object(follower, "freeze_classes") as freeze, \
                    patch.object(follower, "docker", side_effect=fake_docker):
                with self.assertRaises(SystemExit) as raised:
                    follower.follow(args)
            self.assertIn("cid-stranded-standalone", str(raised.exception))
            self.assertFalse(freeze.called)
            self.assertEqual([c for c in docker_calls if c[:1] == ("create",)], [])
            self.assertEqual(marker.read_text(), "original-standalone-classes")
            self.assertEqual(site.cid_file(root).read_text(), "cid-stranded-standalone\n")


class PlutusVmOptionsTest(unittest.TestCase):
    def test_scala_container_opens_jdk_internal_util_for_scalus(self):
        args = types.SimpleNamespace(name="n", scala_cpus=2)
        with patch.object(cluster, "jdk_image", return_value="scarab-jdk:test"), \
                patch.object(cluster, "runtime_cache", return_value=pathlib.Path("/c")):  # a fresh checkout has none
            cmd = cluster.scala_container(args, pathlib.Path("/run"), "/run/classes/node",
                                          "xyz.kd5ujc.scarab.node.Main", ["follow"])
        self.assertIn("--add-opens=java.base/jdk.internal.util=ALL-UNNAMED", cmd)
        self.assertIn("xyz.kd5ujc.scarab.kind=devnet", cmd)
        self.assertIn("xyz.kd5ujc.scarab.owner=n", cmd)

    def test_e2e_cleanup_removes_only_recorded_follower_cids(self):
        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d) / "e2e-fail"
            args = types.SimpleNamespace(
                name="n", oracle=False, scala_cpus=2, no_load=True, no_compare=True,
                keep=False, timeout=60, until_epoch=7, min_comparisons=3, plutus_vms=["scarab", "scalus"],
            )
            docker_calls = []

            def fail_before_followers(*a, **k):
                raise RuntimeError("reference startup failed before followers started")

            with patch.object(e2e_scenario, "data_root", return_value=root), \
                    patch.object(e2e_scenario, "up_eras", side_effect=fail_before_followers), \
                    patch.object(e2e_scenario, "keep_native_evidence", return_value={"kept": [], "notKept": {}}), \
                    patch.object(e2e_scenario, "docker", side_effect=lambda *a, **k: docker_calls.append(a)), \
                    contextlib.redirect_stdout(io.StringIO()):
                with self.assertRaises(RuntimeError):
                    e2e_scenario.e2e(args)
            removed_before = [c[2] for c in docker_calls if c[:2] == ("rm", "-f")]
            self.assertEqual(removed_before, [], "must not remove ref or followers before creation")

            # A name collision during docker create of ref never queries or removes the colliding container,
            # and retrying e2e afterwards also issues zero removals against the colliding container.
            root_ref = pathlib.Path(d) / "e2e-ref-collision"
            docker_calls.clear()

            def collision_docker(*a, **k):
                docker_calls.append(a)
                if a[:1] == ("create",):
                    raise SystemExit("Conflict. The container name /n-ref is already in use")
                if a[:1] == ("ps",):
                    return subprocess.CompletedProcess(a, 0, "", "")
                if a[:1] == ("inspect",):
                    # Real same-name winner from another SCARAB_DATA_DIR carries exact `devnet n` labels!
                    return types.SimpleNamespace(returncode=0, stdout="devnet n\n", stderr="")
                return types.SimpleNamespace(returncode=0, stdout="", stderr="")

            def call_acquire(a, on_nodes_up, on_pools_ready, on_tick, acquire=None):
                acquire(a.name, root_ref)

            with patch.object(e2e_scenario, "data_root", return_value=root_ref), \
                    patch.object(e2e_scenario, "up_eras", side_effect=call_acquire), \
                    patch.object(e2e_scenario, "keep_native_evidence") as keep_ev, \
                    patch.object(e2e_scenario, "docker", side_effect=collision_docker), \
                    contextlib.redirect_stdout(io.StringIO()):
                with self.assertRaises(SystemExit):
                    e2e_scenario.e2e(args)
                self.assertEqual([c for c in docker_calls if c[:2] == ("rm", "-f")], [])
                self.assertFalse(keep_ev.called, "must not query colliding ref container for evidence")
                # Retry after the collision wrote e2e-summary.json: must still issue zero docker rm calls
                docker_calls.clear()
                with self.assertRaises(SystemExit):
                    e2e_scenario.e2e(args)
            self.assertEqual([c for c in docker_calls if c[:2] == ("rm", "-f")], [])

            # A concurrent invocation that loses the run-directory race must not delete the winner's classes
            # or remove the winner's follower CIDs.
            root_race = pathlib.Path(d) / "e2e-race"
            winner_classes = FollowerSite("scalus").directory(root_race, "classes")
            winner_classes.mkdir(parents=True)
            (winner_classes / "live.class").write_text("winner")
            FollowerSite("scalus").cid_file(root_race).write_text("cid-winner-scalus\n")
            docker_calls.clear()
            with patch.object(e2e_scenario, "data_root", return_value=root_race), \
                    patch.object(e2e_scenario, "docker", side_effect=lambda *a, **k: docker_calls.append(a)), \
                    contextlib.redirect_stdout(io.StringIO()):
                with self.assertRaises(SystemExit):
                    e2e_scenario.e2e(args)
            self.assertEqual(docker_calls, [])
            self.assertTrue((winner_classes / "live.class").exists())
            self.assertEqual(FollowerSite("scalus").cid_file(root_race).read_text(), "cid-winner-scalus\n")

            # When this invocation started one follower that claimed its site and recorded a launch-scoped CID
            # before aborting, remove only that CID.
            root2 = pathlib.Path(d) / "e2e-partial"
            docker_calls.clear()

            def start_one_then_fail(a, on_nodes_up, on_pools_ready, on_tick, acquire=None):
                on_nodes_up(root2)
                raise RuntimeError("scalus follower failed")

            started_once = [0]
            scarab_cid_999 = fake_cid("cid-scarab-999")
            scarab_lid = {}

            def fake_start_follower(name, r, **kw):
                started_once[0] += 1
                if started_once[0] == 1:
                    site_ = kw["site"]
                    launch_id = kw["launch_id"]
                    scarab_lid["id"] = launch_id
                    site_.launch_claim(r, launch_id).write_text("claimed\n")
                    site_.cid_file(r, launch_id).write_text(scarab_cid_999 + "\n")
                    return FakeFollower()
                raise RuntimeError("second follower failed to launch")

            def scarab_docker(*a, **k):
                docker_calls.append(a)
                if a[:1] == ("inspect",) and "{{json .}}" in a:
                    return subprocess.CompletedProcess(
                        a, 0, docker_inspect_json(scarab_cid_999, kind="devnet", owner="n", launch=scarab_lid.get("id")), ""
                    )
                return subprocess.CompletedProcess(a, 0, "", "")

            with patch.object(e2e_scenario, "data_root", return_value=root2), \
                    patch.object(e2e_scenario, "up_eras", side_effect=start_one_then_fail), \
                    patch.object(e2e_scenario, "start_follower", side_effect=fake_start_follower), \
                    patch.object(e2e_scenario, "keep_native_evidence", return_value={"kept": [], "notKept": {}}), \
                    patch.object(e2e_scenario, "docker", side_effect=scarab_docker), \
                    contextlib.redirect_stdout(io.StringIO()):
                with self.assertRaises(RuntimeError):
                    e2e_scenario.e2e(args)
            removed = [c[2] for c in docker_calls if c[:2] == ("rm", "-f")]
            self.assertIn(scarab_cid_999, removed)
            self.assertNotIn("n-scala-scarab", removed)
            self.assertNotIn("n-scala-scalus", removed)

    def test_e2e_per_name_lock_blocks_concurrent_retry_before_cleaning_winner(self):
        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d) / "e2e-locked"
            root.mkdir()
            (root / "e2e-summary.json").write_text('{"passed": false}\n')
            (root / "ref.cid").write_text("cid-winner-ref\n")
            lock_fd = os.open(e2e_scenario.e2e_lock_file(root), os.O_CREAT | os.O_RDWR, 0o600)
            try:
                fcntl.flock(lock_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
                args = types.SimpleNamespace(
                    name="n", oracle=False, scala_cpus=2, no_load=True, no_compare=True,
                    keep=False, timeout=60, until_epoch=7, min_comparisons=3, plutus_vms=None,
                )
                docker_calls = []
                with patch.object(e2e_scenario, "data_root", return_value=root), \
                        patch.object(e2e_scenario, "docker", side_effect=lambda *a, **k: docker_calls.append(a)):
                    with self.assertRaises(SystemExit) as raised:
                        e2e_scenario.e2e(args)
                self.assertIn("already owns", str(raised.exception))
                self.assertEqual(docker_calls, [])
                self.assertTrue((root / "e2e-summary.json").exists())
                self.assertEqual((root / "ref.cid").read_text(), "cid-winner-ref\n")
            finally:
                os.close(lock_fd)

    def test_e2e_unclaimed_follower_launch_does_not_clean_live_standalone_follower(self):
        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d) / "e2e-standalone"
            args = types.SimpleNamespace(
                name="n", oracle=False, scala_cpus=2, no_load=True, no_compare=True,
                keep=False, timeout=60, until_epoch=7, min_comparisons=3, plutus_vms=["scarab", "scalus"],
            )
            docker_calls = []
            scalus_site = FollowerSite("scalus")
            live_classes = scalus_site.directory(root, "classes")

            def fail_after_unclaimed_launch(a, on_nodes_up, on_pools_ready, on_tick, acquire=None):
                # Simulate a standalone `follow --instance scalus` already holding the site while e2e's
                # launcher exits without writing the per-launch claim file.
                live_classes.mkdir(parents=True)
                (live_classes / "live.class").write_text("standalone-bytes")
                scalus_site.cid_file(root).write_text("cid-standalone-scalus\n")
                on_nodes_up(root)
                raise RuntimeError("follower failed to acquire site lock")

            def fake_start(name, r, **kw):
                proc = FakeFollower()
                proc.code = 1  # exited on flock contention without writing launch_claim
                return proc

            with patch.object(e2e_scenario, "data_root", return_value=root), \
                    patch.object(e2e_scenario, "up_eras", side_effect=fail_after_unclaimed_launch), \
                    patch.object(e2e_scenario, "start_follower", side_effect=fake_start), \
                    patch.object(e2e_scenario, "keep_native_evidence", return_value={"kept": [], "notKept": {}}), \
                    patch.object(e2e_scenario, "docker", side_effect=lambda *a, **k: docker_calls.append(a)), \
                    contextlib.redirect_stdout(io.StringIO()):
                with self.assertRaises(RuntimeError):
                    e2e_scenario.e2e(args)
            self.assertEqual([c for c in docker_calls if c[:2] == ("rm", "-f")], [])
            self.assertEqual((live_classes / "live.class").read_text(), "standalone-bytes")
            self.assertEqual(scalus_site.cid_file(root).read_text(), "cid-standalone-scalus\n")

    def test_e2e_replacement_follower_classes_survive_after_original_child_exits(self):
        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d) / "e2e-replacement"
            args = types.SimpleNamespace(
                name="n", oracle=False, scala_cpus=2, no_load=True, no_compare=True,
                keep=False, timeout=60, until_epoch=7, min_comparisons=3, plutus_vms=["scarab", "scalus"],
            )
            docker_calls = []
            scalus_site = FollowerSite("scalus")
            captured_launch = {}

            def run_with_replacement(a, on_nodes_up, on_pools_ready, on_tick, acquire=None):
                on_nodes_up(root)
                # Original E2E scalus child claimed its launch_id and exited; a replacement standalone
                # follower then acquired the site and populated un-scoped classes-scalus + follower-scalus.cid.
                repl_classes = scalus_site.classes_dir(root)
                repl_classes.mkdir(parents=True)
                (repl_classes / "replacement.class").write_text("replacement-live")
                scalus_site.cid_file(root).write_text(fake_cid("cid-replacement-scalus") + "\n")
                raise RuntimeError("abort after replacement started")

            def fake_start(name, r, **kw):
                site_ = kw["site"]
                launch_id = kw["launch_id"]
                captured_launch[site_] = launch_id
                site_.launch_claim(r, launch_id).write_text("claimed\n")
                launch_classes = site_.classes_dir(r, launch_id)
                launch_classes.mkdir(parents=True)
                (launch_classes / "old.class").write_text("old-launch")
                site_.cid_file(r, launch_id).write_text(fake_cid(f"cid-old-{site_.key}") + "\n")
                proc = FakeFollower()
                proc.code = 1
                return proc

            def ok_docker(*a, **k):
                docker_calls.append(a)
                if a[:1] == ("inspect",) and "{{json .}}" in a:
                    cid = a[-1]
                    lid = next((l for s, l in captured_launch.items() if fake_cid(f"cid-old-{s.key}") == cid), None)
                    return subprocess.CompletedProcess(
                        a, 0, docker_inspect_json(cid, kind="devnet", owner="n", launch=lid), ""
                    )
                return subprocess.CompletedProcess(a, 0, "", "")

            with patch.object(e2e_scenario, "data_root", return_value=root), \
                    patch.object(e2e_scenario, "up_eras", side_effect=run_with_replacement), \
                    patch.object(e2e_scenario, "start_follower", side_effect=fake_start), \
                    patch.object(e2e_scenario, "keep_native_evidence", return_value={"kept": [], "notKept": {}}), \
                    patch.object(e2e_scenario, "docker", side_effect=ok_docker), \
                    contextlib.redirect_stdout(io.StringIO()):
                with self.assertRaises(RuntimeError):
                    e2e_scenario.e2e(args)
            removed = [c[2] for c in docker_calls if c[:2] == ("rm", "-f")]
            self.assertIn(fake_cid("cid-old-scalus"), removed)
            self.assertNotIn(fake_cid("cid-replacement-scalus"), removed)
            self.assertFalse(scalus_site.classes_dir(root, captured_launch[scalus_site]).exists())
            self.assertEqual((scalus_site.classes_dir(root) / "replacement.class").read_text(), "replacement-live")
            self.assertEqual(scalus_site.cid_file(root).read_text(), fake_cid("cid-replacement-scalus") + "\n")

    def test_e2e_finalization_retains_classes_until_launch_container_confirmed_absent(self):
        scalus_site = FollowerSite("scalus")
        with tempfile.TemporaryDirectory() as d:
            # Case A: `--keep` when wrapper died while its launch-scoped container is still running:
            # must NOT call `docker rm -f` and MUST retain `classes_dir`.
            root_keep = pathlib.Path(d) / "e2e-keep"
            args_keep = types.SimpleNamespace(
                name="n", oracle=False, scala_cpus=2, no_load=True, no_compare=True,
                keep=True, timeout=60, until_epoch=7, min_comparisons=3, plutus_vms=["scarab", "scalus"],
            )
            captured_keep = {}
            keep_calls = []

            def start_dead_wrapper(captured):
                def _start(name, r, **kw):
                    site_ = kw["site"]
                    launch_id = kw["launch_id"]
                    captured[site_] = launch_id
                    site_.launch_claim(r, launch_id).write_text("claimed\n")
                    cls = site_.classes_dir(r, launch_id)
                    cls.mkdir(parents=True)
                    (cls / "live.class").write_text("needed-by-jvm")
                    site_.cid_file(r, launch_id).write_text(fake_cid(f"cid-alive-{site_.key}") + "\n")
                    proc = FakeFollower()
                    proc.code = 137  # wrapper died while Docker container still lives
                    return proc
                return _start

            alive_scalus_cid = fake_cid("cid-alive-scalus")

            def alive_keep_docker(*a, **k):
                keep_calls.append(a)
                if a[:1] == ("ps",):
                    return subprocess.CompletedProcess(a, 0, alive_scalus_cid + "\n", "")
                if a[:1] == ("inspect",):
                    if "{{json .}}" in a:
                        cid = a[-1]
                        lid = next((l for s, l in captured_keep.items() if fake_cid(f"cid-alive-{s.key}") == cid), None)
                        return subprocess.CompletedProcess(
                            a, 0, docker_inspect_json(cid, kind="devnet", owner="n", launch=lid), ""
                        )
                    return subprocess.CompletedProcess(a, 0, "devnet n\n", "")
                return subprocess.CompletedProcess(a, 0, "", "")

            with patch.object(e2e_scenario, "data_root", return_value=root_keep), \
                    patch.object(e2e_scenario, "up_eras",
                                 side_effect=lambda a, on_nodes_up, *_, **kw: (on_nodes_up(root_keep), (_ for _ in ()).throw(RuntimeError("abort")))), \
                    patch.object(e2e_scenario, "start_follower", side_effect=start_dead_wrapper(captured_keep)), \
                    patch.object(e2e_scenario, "keep_native_evidence", return_value={"kept": [], "notKept": {}}), \
                    patch.object(e2e_scenario, "docker", side_effect=alive_keep_docker), \
                    contextlib.redirect_stdout(io.StringIO()):
                with self.assertRaises(RuntimeError):
                    e2e_scenario.e2e(args_keep)
            self.assertEqual([c for c in keep_calls if c[:2] == ("rm", "-f")], [])
            self.assertEqual((scalus_site.classes_dir(root_keep, captured_keep[scalus_site]) / "live.class").read_text(),
                             "needed-by-jvm")

            # Case B: `keep=False` when `docker rm -f` fails to remove the surviving container:
            # must retain `classes_dir` rather than deleting it out from under the running JVM.
            root_stuck = pathlib.Path(d) / "e2e-stuck"
            args_stuck = types.SimpleNamespace(
                name="n", oracle=False, scala_cpus=2, no_load=True, no_compare=True,
                keep=False, timeout=60, until_epoch=7, min_comparisons=3, plutus_vms=["scarab", "scalus"],
            )
            captured_stuck = {}
            stuck_events = []

            def stuck_rm_docker(*a, **k):
                stuck_events.append(a[:2])
                if a[:1] == ("ps",):
                    return subprocess.CompletedProcess(a, 0, alive_scalus_cid + "\n", "")
                if a[:2] == ("rm", "-f"):
                    return subprocess.CompletedProcess(a, 1, "", "permission denied")
                if a[:1] == ("inspect",):
                    if "{{json .}}" in a:
                        cid = a[-1]
                        lid = next((l for s, l in captured_stuck.items() if fake_cid(f"cid-alive-{s.key}") == cid), None)
                        return subprocess.CompletedProcess(
                            a, 0, docker_inspect_json(cid, kind="devnet", owner="n", launch=lid), ""
                        )
                    return subprocess.CompletedProcess(a, 0, "devnet n\n", "")
                return subprocess.CompletedProcess(a, 0, "", "")

            with patch.object(e2e_scenario, "data_root", return_value=root_stuck), \
                    patch.object(e2e_scenario, "up_eras",
                                 side_effect=lambda a, on_nodes_up, *_, **kw: (on_nodes_up(root_stuck), (_ for _ in ()).throw(RuntimeError("abort")))), \
                    patch.object(e2e_scenario, "start_follower", side_effect=start_dead_wrapper(captured_stuck)), \
                    patch.object(e2e_scenario, "keep_native_evidence", return_value={"kept": [], "notKept": {}}), \
                    patch.object(e2e_scenario, "docker", side_effect=stuck_rm_docker), \
                    contextlib.redirect_stdout(io.StringIO()):
                with self.assertRaises(RuntimeError):
                    e2e_scenario.e2e(args_stuck)
            self.assertIn(("rm", "-f"), stuck_events)
            self.assertEqual((scalus_site.classes_dir(root_stuck, captured_stuck[scalus_site]) / "live.class").read_text(),
                             "needed-by-jvm")

            # Case C: Pending `docker create` still holds `site.lock_file(root)` (inherited via `pass_fds`)
            # when `_finalize_follower_site` runs and Docker has not published a CID or label yet:
            # must probe the site lock and retain `classes_dir`.
            root_busy = pathlib.Path(d) / "e2e-busy-lock"
            launch_busy = "launch-pending-create"
            cls_busy = scalus_site.classes_dir(root_busy, launch_busy)
            cls_busy.mkdir(parents=True)
            (cls_busy / "pending.class").write_text("pending-create")
            lock_path = scalus_site.lock_file(root_busy)
            lock_path.parent.mkdir(parents=True, exist_ok=True)
            busy_fd = os.open(lock_path, os.O_CREAT | os.O_RDWR, 0o600)
            try:
                fcntl.flock(busy_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
                with patch.object(e2e_scenario, "docker",
                                  return_value=subprocess.CompletedProcess(("ps",), 0, "", "")):
                    e2e_scenario._finalize_follower_site(root_busy, scalus_site, launch_busy, keep=False)
                self.assertEqual((cls_busy / "pending.class").read_text(), "pending-create")
            finally:
                os.close(busy_fd)

    def test_clean_e2e_leftover_removes_the_container_an_image_was_being_copied_out_of(self):
        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d) / "leftover"
            root.mkdir()
            (root / "e2e-summary.json").write_text("{}\n")
            (root / "e2e-run-id").write_text("run-123\n")
            (root / "extract-2.invocation").write_text("a" * 32 + "\n")
            left, removed = fake_cid("extraction"), []

            def docker(*args, **_):
                if args[0] == "rm":
                    removed.append(args[-1])
                listed = args[0] == "ps" and any(f"invocation={'a' * 32}" in str(a) for a in args) and not removed
                return subprocess.CompletedProcess(args, 0, left + "\n" if listed else "", "")
            with patch.object(e2e_scenario, "docker", side_effect=docker):
                e2e_scenario.clean_e2e_leftover("n", root)
            self.assertEqual((set(removed), root.exists()), ({left}, False))

    def test_clean_e2e_leftover_holds_outside_site_locks_through_rmtree(self):
        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d) / "leftover"
            root.mkdir()
            (root / "e2e-summary.json").write_text("{}\n")
            (root / "e2e-run-id").write_text("run-123\n")
            for site in util.ALL_FOLLOWERS:
                self.assertNotIn(root, site.lock_file(root).parents, "site lock must live outside removable root")
            locks_held_during_rmtree = []
            real_rmtree = shutil.rmtree

            def spy_rmtree(path, *a, **k):
                for site in util.ALL_FOLLOWERS:
                    fd = os.open(site.lock_file(root), os.O_RDWR)
                    try:
                        try:
                            fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
                            locks_held_during_rmtree.append(False)
                        except BlockingIOError:
                            locks_held_during_rmtree.append(True)
                    finally:
                        os.close(fd)
                return real_rmtree(path, *a, **k)

            with patch.object(e2e_scenario, "docker", return_value=subprocess.CompletedProcess(("ps",), 0, "", "")), \
                    patch.object(e2e_scenario.shutil, "rmtree", side_effect=spy_rmtree):
                e2e_scenario.clean_e2e_leftover("n", root)
            self.assertEqual(locks_held_during_rmtree, [True] * len(util.ALL_FOLLOWERS))
            self.assertFalse(root.exists())

    def test_clean_e2e_leftover_recovers_surviving_own_follower_but_refuses_unrelated_follower(self):
        with tempfile.TemporaryDirectory() as d:
            # 1. Surviving interrupted e2e-owned follower holds its site lock: removing its recorded
            # launch-scoped CID allows it to exit and release the lock, so cleanup succeeds.
            root_own = pathlib.Path(d) / "own-surviving"
            root_own.mkdir()
            (root_own / "e2e-run-id").write_text("run-own-1\n")
            site = FollowerSite("scalus")
            own_scalus_cid = fake_cid("cid-own-scalus")
            site.cid_file(root_own, "launch1").write_text(own_scalus_cid + "\n")
            lock_fd = os.open(site.lock_file(root_own), os.O_CREAT | os.O_RDWR, 0o600)
            fcntl.flock(lock_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
            released = [False]
            calls = []

            def fake_docker(*a, **k):
                calls.append(a)
                if a[:1] == ("inspect",) and "{{json .}}" in a and a[-1] == own_scalus_cid:
                    return subprocess.CompletedProcess(
                        a, 0, docker_inspect_json(own_scalus_cid, kind="devnet", owner="n", run="run-own-1", launch="launch1"), ""
                    )
                if a[:3] == ("rm", "-f", own_scalus_cid) and not released[0]:
                    os.close(lock_fd)
                    released[0] = True
                return subprocess.CompletedProcess(a, 0, "", "")

            try:
                with patch.object(e2e_scenario, "docker", side_effect=fake_docker):
                    e2e_scenario.clean_e2e_leftover("n", root_own)
            finally:
                if not released[0]:
                    os.close(lock_fd)
            self.assertIn(("rm", "-f", own_scalus_cid), calls)
            self.assertFalse(root_own.exists())

            # 2. Unrelated standalone follower holds its site lock (no launch-scoped CID): cleanup refuses
            # without calling docker rm against it and preserves root.
            root_unrelated = pathlib.Path(d) / "unrelated-live"
            root_unrelated.mkdir()
            (root_unrelated / "e2e-run-id").write_text("run-own-2\n")
            site.cid_file(root_unrelated).write_text(fake_cid("cid-standalone-scalus") + "\n")
            lock_fd2 = os.open(site.lock_file(root_unrelated), os.O_CREAT | os.O_RDWR, 0o600)
            fcntl.flock(lock_fd2, fcntl.LOCK_EX | fcntl.LOCK_NB)
            calls2 = []
            try:
                with patch.object(e2e_scenario, "docker",
                                  side_effect=lambda *a, **k: calls2.append(a) or subprocess.CompletedProcess(a, 0, "", "")):
                    with self.assertRaises(SystemExit) as raised:
                        e2e_scenario.clean_e2e_leftover("n", root_unrelated)
            finally:
                os.close(lock_fd2)
            # 3. Dead standalone follower wrapper (no flock held) whose Docker container still exists
            # preserves root and its mounted DB directory without calling docker rm.
            root_dead_wrapper = pathlib.Path(d) / "dead-wrapper-live-container"
            root_dead_wrapper.mkdir()
            (root_dead_wrapper / "e2e-run-id").write_text("run-own-3\n")
            db_marker = root_dead_wrapper / "db-scalus" / "marker"
            db_marker.parent.mkdir()
            db_marker.write_text("live-db-bytes")
            live_standalone_cid = fake_cid("cid-live-standalone")
            site.cid_file(root_dead_wrapper).write_text(live_standalone_cid + "\n")
            calls3 = []

            def live_standalone_docker(*a, **k):
                calls3.append(a)
                if a[:1] == ("ps",):
                    return subprocess.CompletedProcess(a, 0, "", "")
                if a[:1] == ("inspect",) and a[-1] == live_standalone_cid:
                    return subprocess.CompletedProcess(a, 0, "devnet n\n", "")
                return subprocess.CompletedProcess(a, 0, "", "")

            with patch.object(e2e_scenario, "docker", side_effect=live_standalone_docker):
                with self.assertRaises(SystemExit) as raised:
                    e2e_scenario.clean_e2e_leftover("n", root_dead_wrapper)
            self.assertIn(f"standalone scalus follower container {live_standalone_cid} still exists", str(raised.exception))
            self.assertEqual([c for c in calls3 if c[:2] == ("rm", "-f")], [])
            self.assertEqual(db_marker.read_text(), "live-db-bytes")

    def test_first_down_from_fresh_data_dir_does_not_remove_e2e_labelled_containers(self):
        with tempfile.TemporaryDirectory() as d:
            fresh_root = pathlib.Path(d) / "n"
            removed = []

            def e2e_labelled_docker(*a, **k):
                if a[:1] == ("inspect",):
                    target = a[-1]
                    return subprocess.CompletedProcess(
                        a, 0, docker_inspect_json(f"cid-{target}", kind="devnet", owner="n", run="run-other-worktree"), ""
                    )
                if a[:2] == ("rm", "-f"):
                    removed.append(a[2])
                return subprocess.CompletedProcess(a, 0, "", "")

            with patch.object(cluster, "data_root", return_value=fresh_root), \
                    patch.object(cluster, "docker", side_effect=e2e_labelled_docker):
                cluster.down(types.SimpleNamespace(name="n"), quiet=True)
            for protected in ("n-ref", "n-scala", "n-scala-scarab", "n-scala-scalus",
                              "cid-n-ref", "cid-n-scala", "cid-n-scala-scarab", "cid-n-scala-scalus"):
                self.assertNotIn(protected, removed)

            # When `docker inspect` fails (e.g. daemon unreachable), `down` must NOT fall back to name-based
            # `rm -f` and must preserve an existing local run directory.
            existing_root = pathlib.Path(d) / "existing-non-e2e"
            existing_root.mkdir()
            (existing_root / "ports.json").write_text("{}\n")
            failed_removed = []

            def failing_inspect_docker(*a, **k):
                if a[:1] == ("inspect",):
                    return subprocess.CompletedProcess(a, 1, "", "Cannot connect to the Docker daemon")
                if a[:2] == ("rm", "-f"):
                    failed_removed.append(a[2])
                return subprocess.CompletedProcess(a, 0, "", "")

            with patch.object(cluster, "data_root", return_value=existing_root), \
                    patch.object(cluster, "docker", side_effect=failing_inspect_docker):
                with self.assertRaises(SystemExit) as raised:
                    cluster.down(types.SimpleNamespace(name="n"), quiet=True)
            self.assertIn("cannot complete down", str(raised.exception))
            for protected in ("n-ref", "n-scala", "n-scala-scarab", "n-scala-scalus"):
                self.assertNotIn(protected, failed_removed)
            self.assertTrue((existing_root / "ports.json").exists())

            # Two worktrees with different SCARAB_DATA_DIRs and the same `--name n`: Worktree A starts its
            # reference container (`start_reference` holds the per-name lock + passes `pass_fds`, records
            # `ref.launch` + `ref.cid`, and labels `n-ref`), a live pool producer (`n-scala`), a CLI helper
            # (`n-cli`), an extraction container (`n-extract-1`), and a keyed follower (`n-scala-scalus`).
            # Worktree B's `down` must remove NONE of Worktree A's containers (labelled or legacy-unlabelled),
            # while Worktree A's `down` removes all of them.
            root_a = pathlib.Path(d) / "worktree-a" / "n"
            root_b = pathlib.Path(d) / "worktree-b" / "n"
            seen_start_args = []
            seen_start_fds = []

            def start_ref_docker(*a, **k):
                seen_start_args.append(a)
                fds = k.get("pass_fds") or ()
                seen_start_fds.append(fds)
                # While `docker run` is pending, the per-name lock must be held so a concurrent `down` fails
                # instead of deleting `root_a` and losing `ref.cid`.
                probe = os.open(e2e_scenario.e2e_lock_file(root_a), os.O_RDWR)
                try:
                    with self.assertRaises(BlockingIOError):
                        fcntl.flock(probe, fcntl.LOCK_EX | fcntl.LOCK_NB)
                finally:
                    os.close(probe)
                return subprocess.CompletedProcess(a, 0, "cid-a-ref\n", "")

            # Also verifies the `peers.py` path where `root_a` does not exist prior to `start_reference`.
            with patch.object(cluster, "data_root", return_value=root_a), \
                    patch.object(cluster, "docker", side_effect=start_ref_docker):
                cluster.start_reference("n")
            ref_launch_a = (root_a / "ref.launch").read_text().strip()
            self.assertTrue(ref_launch_a)
            self.assertEqual((root_a / "ref.cid").read_text().strip(), "cid-a-ref")
            self.assertIn(f"{cluster.LABEL}.launch={ref_launch_a}", seen_start_args[0])
            self.assertEqual(len(seen_start_fds[0]), 1)
            SINGLE_FOLLOWER.standalone_launch_record(root_a).write_text("tok-pool-a\n")
            FollowerSite("scalus").standalone_launch_record(root_a).write_text("tok-worktree-a\n")
            (root_a / "cli.launch").write_text("tok-cli-a\n")
            (root_a / "extract-1.invocation").write_text("inv-ext1-a\n")
            removed_b, removed_a = [], []

            def two_dir_docker(bucket, lines):
                def _run(*a, **k):
                    if a[:1] == ("inspect",):
                        if a[-1] in lines:
                            return subprocess.CompletedProcess(a, 0, lines[a[-1]], "")
                        return subprocess.CompletedProcess(a, 1, "", f"Error: No such object: {a[-1]}")
                    if a[:2] == ("rm", "-f"):
                        bucket.append(a[2])
                    return subprocess.CompletedProcess(a, 0, "", "")
                return _run

            labelled_a = {
                "n-scala": docker_inspect_json("cid-a-pool", kind="devnet", owner="n", launch="tok-pool-a"),
                "n-scala-scalus": docker_inspect_json("cid-a-scalus", kind="devnet", owner="n", launch="tok-worktree-a"),
                "n-cli": docker_inspect_json("cid-a-cli", kind="devnet", owner="n", launch="tok-cli-a"),
                "n-ref": docker_inspect_json("cid-a-ref", kind="devnet", owner="n", launch=ref_launch_a),
                "n-extract-1": docker_inspect_json("cid-a-extract1", kind="devnet", owner="n", invocation="inv-ext1-a"),
            }
            unlabelled_foreign = {
                "n-scala": docker_inspect_json("cid-a-pool", kind="devnet", owner="n"),
                "n-cli": docker_inspect_json("cid-a-cli", kind="devnet", owner="n"),
                "n-ref": docker_inspect_json("cid-a-ref", kind="devnet", owner="n"),
                "n-extract-1": docker_inspect_json("cid-a-extract1", kind="devnet", owner="n"),
            }

            with patch.object(cluster, "data_root", return_value=root_b), \
                    patch.object(cluster, "docker", side_effect=two_dir_docker(removed_b, labelled_a)):
                cluster.down(types.SimpleNamespace(name="n"), quiet=True)
            self.assertEqual(removed_b, [])

            # Even legacy unlabelled foreign producer, CLI, ref, and extraction containers are preserved by Worktree B
            # when Worktree B's `root_b` is absent.
            removed_b_legacy = []
            with patch.object(cluster, "data_root", return_value=root_b), \
                    patch.object(cluster, "docker", side_effect=two_dir_docker(removed_b_legacy, unlabelled_foreign)):
                cluster.down(types.SimpleNamespace(name="n"), quiet=True)
            self.assertEqual(removed_b_legacy, [])

            # When `root` DOES exist and a live legacy follower has NO ownership labels at all (`Labels: {}`)
            # and bind-mounts `legacy_root/db` — EVEN when its exact CID is recorded in `follower.cid` or
            # carries a mismatched launch token — `down` must NEITHER remove it NOR delete `legacy_root`.
            legacy_root = pathlib.Path(d) / "legacy-run" / "n"
            (legacy_root / "db").mkdir(parents=True)
            (legacy_root / "db" / "marker").write_text("legacy-db-live")
            SINGLE_FOLLOWER.cid_file(legacy_root).write_text("cid-legacy-bare\n")
            fully_unlabelled_legacy = {
                "n-scala": docker_inspect_json("cid-legacy-bare", mounts=[legacy_root / "db"]),
            }
            removed_legacy = []
            with patch.object(cluster, "data_root", return_value=legacy_root), \
                    patch.object(cluster, "docker", side_effect=two_dir_docker(removed_legacy, fully_unlabelled_legacy)):
                with self.assertRaises(SystemExit) as raised:
                    cluster.down(types.SimpleNamespace(name="n"), quiet=True)
            self.assertIn("preserving", str(raised.exception))
            self.assertEqual(removed_legacy, [])
            self.assertEqual((legacy_root / "db" / "marker").read_text(), "legacy-db-live")

            mismatched_token_mount = {
                "n-scala": docker_inspect_json("cid-other-tok", kind="devnet", owner="n", launch="tok-other",
                                               mounts=[legacy_root / "db"]),
            }
            removed_mismatch = []
            with patch.object(cluster, "data_root", return_value=legacy_root), \
                    patch.object(cluster, "docker", side_effect=two_dir_docker(removed_mismatch, mismatched_token_mount)):
                with self.assertRaises(SystemExit) as raised:
                    cluster.down(types.SimpleNamespace(name="n"), quiet=True)
            self.assertIn("preserving", str(raised.exception))
            self.assertEqual(removed_mismatch, [])
            self.assertEqual((legacy_root / "db" / "marker").read_text(), "legacy-db-live")

            # Also verify `<name>-scala-cli-check` is covered by Worktree A's teardown and protected from Worktree B.
            (root_a / "cli-check.launch").write_text("tok-cli-check-a\n")
            labelled_a["n-scala-cli-check"] = docker_inspect_json(
                "cid-a-cli-check", kind="devnet", owner="n", launch="tok-cli-check-a"
            )

            with patch.object(cluster, "data_root", return_value=root_a), \
                    patch.object(cluster, "docker", side_effect=two_dir_docker(removed_a, labelled_a)):
                cluster.down(types.SimpleNamespace(name="n"), quiet=True)
            self.assertEqual(
                set(removed_a),
                {"cid-a-pool", "cid-a-scalus", "cid-a-cli", "cid-a-cli-check", "cid-a-ref", "cid-a-extract1"},
            )
            self.assertFalse(root_a.exists())

    def test_cli_rejects_empty_run_name_and_defaults_when_omitted(self):
        dispatched = []
        with patch.object(sys, "argv", ["devnet.py", "--name", "", "down"]), \
                patch.object(cli, "down", side_effect=lambda a: dispatched.append(a.name)):
            with self.assertRaises(SystemExit) as err:
                cli.main()
        self.assertIn("invalid devnet run name", str(err.exception))
        self.assertEqual(dispatched, [])

        with patch.object(sys, "argv", ["devnet.py", "down"]), \
                patch.object(cli, "down", side_effect=lambda a: dispatched.append(a.name)):
            cli.main()
        self.assertEqual(dispatched, ["scarab-devnet"])

    def test_down_and_e2e_guard_run_names_symlinks_evidence_mounts_and_db_leases(self):
        with tempfile.TemporaryDirectory() as d:
            base = pathlib.Path(d) / "data"
            base.mkdir()
            archived = pathlib.Path(d) / "archived-run"
            archived.mkdir()
            (archived / "e2e-run-id").write_text("archived-id\n")
            (archived / "keep.txt").write_text("preserve")
            mock_docker = MockDocker()

            # 1. Invalid run names and symlinked run roots are refused before touching Docker.
            with patch.object(util, "data_dir", return_value=base), \
                    patch.object(cluster, "docker", side_effect=mock_docker), \
                    patch.object(e2e_scenario, "docker", side_effect=mock_docker):
                for bad in ("../archived-run", str(archived)):
                    with self.assertRaises(SystemExit):
                        cluster.down(types.SimpleNamespace(name=bad), quiet=True)
                    with self.assertRaises(SystemExit):
                        e2e_scenario.e2e(types.SimpleNamespace(name=bad, plutus_vms=None, oracle=False))
                os.symlink(archived, base / "symrun")
                with self.assertRaisesRegex(SystemExit, "symlinked"):
                    cluster.down(types.SimpleNamespace(name="symrun"), quiet=True)
                with self.assertRaisesRegex(SystemExit, "symlinked"):
                    e2e_scenario.e2e(types.SimpleNamespace(name="symrun", plutus_vms=None, oracle=False))
            self.assertEqual(mock_docker.calls, [])
            self.assertEqual((archived / "keep.txt").read_text(), "preserve")

            # 2. Unrelated dirs with ordinary filenames or malformed markers are preserved by `down` & `e2e`.
            for label, mk in (
                ("db-only", lambda r: (r / "db").mkdir()),
                ("classes-only", lambda r: (r / "classes").mkdir()),
                ("empty-summary", lambda r: (r / "e2e-summary.json").write_text("")),
                ("dir-summary", lambda r: (r / "e2e-summary.json").mkdir()),
                ("bad-launch", lambda r: (r / "follower.tok1.launch").write_text("notes\n")),
            ):
                target = base / label
                target.mkdir()
                (target / "notes.txt").write_text("keep")
                mk(target)
                with patch.object(util, "data_dir", return_value=base), \
                        patch.object(cluster, "docker", side_effect=MockDocker()), \
                        patch.object(e2e_scenario, "docker", side_effect=MockDocker()):
                    with self.assertRaisesRegex(SystemExit, "no devnet ownership evidence"):
                        cluster.down(types.SimpleNamespace(name=label), quiet=True)
                    with self.assertRaisesRegex(SystemExit, "not an e2e leftover"):
                        e2e_scenario.e2e(types.SimpleNamespace(name=label, plutus_vms=None, oracle=False))
                self.assertEqual((target / "notes.txt").read_text(), "keep")

            # 3. Unrecorded container bind-mounting `root` (or parent) preserves `root` in both `down` and `e2e`.
            unrec = base / "unrec"
            (unrec / "db").mkdir(parents=True)
            (unrec / "db" / "sentinel").write_text("live")
            (unrec / "ref.launch").write_text("tok-unrec\n")
            mount_docker = MockDocker()
            mount_docker.register(fake_cid("independent"), mounts=(unrec.parent,))
            with patch.object(util, "data_dir", return_value=base), \
                    patch.object(cluster, "docker", side_effect=mount_docker):
                with self.assertRaisesRegex(SystemExit, "bind-mounts"):
                    cluster.down(types.SimpleNamespace(name="unrec"), quiet=True)
            (unrec / "e2e-run-id").write_text("run-unrec\n")
            with self.assertRaisesRegex(SystemExit, "bind-mounts"):
                e2e_scenario.clean_e2e_leftover("unrec", unrec, docker_fn=mount_docker)
            self.assertEqual((unrec / "db" / "sentinel").read_text(), "live")

            # 4. Active host POSIX `fcntl.lockf` database lease blocks deletion in both `down` and `e2e`.
            leased = base / "leased"
            (leased / "scala-db").mkdir(parents=True)
            (leased / "scala-db" / "sentinel").write_text("leased")
            (leased / "ref.launch").write_text("tok-leased\n")
            lock_file = leased / ".scala-db.scarab-lock"
            lock_file.write_text("")
            holder_code = (
                "import fcntl, os, sys\n"
                "fd = os.open(sys.argv[1], os.O_RDWR)\n"
                "fcntl.lockf(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)\n"
                "sys.stdout.write('LOCKED\\n'); sys.stdout.flush()\n"
                "sys.stdin.read()\n"
            )
            holder = subprocess.Popen(
                [sys.executable, "-c", holder_code, str(lock_file)],
                stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True,
            )
            try:
                self.assertEqual(holder.stdout.readline().strip(), "LOCKED")
                with patch.object(util, "data_dir", return_value=base), \
                        patch.object(cluster, "docker", side_effect=MockDocker()):
                    with self.assertRaisesRegex(SystemExit, "database lease"):
                        cluster.down(types.SimpleNamespace(name="leased"), quiet=True)
                (leased / "e2e-run-id").write_text("run-leased\n")
                with self.assertRaisesRegex(SystemExit, "database lease"):
                    e2e_scenario.clean_e2e_leftover("leased", leased, docker_fn=MockDocker())
                self.assertEqual((leased / "scala-db" / "sentinel").read_text(), "leased")
            finally:
                holder.stdin.close()
                holder.wait(timeout=5)

    def test_e2e_recovery_verifies_full_cid_and_labels_before_removal(self):
        with tempfile.TemporaryDirectory() as d:
            for bad_cid in ("other-container", "deadbeef"):
                r_bad = pathlib.Path(d) / f"bad-{bad_cid}"
                r_bad.mkdir()
                (r_bad / "e2e-run-id").write_text("run-bad\n")
                (r_bad / "ref.cid").write_text(bad_cid + "\n")
                md = MockDocker()
                with patch.object(e2e_scenario, "docker", side_effect=md):
                    with self.assertRaisesRegex(SystemExit, "malformed container ID"):
                        e2e_scenario.clean_e2e_leftover("n", r_bad)
                self.assertEqual(md.removed, [])

            r_mis = pathlib.Path(d) / "mismatched"
            r_mis.mkdir()
            (r_mis / "e2e-run-id").write_text("run-expected\n")
            foreign_cid = fake_cid("foreign-run")
            (r_mis / "ref.cid").write_text(foreign_cid + "\n")
            md2 = MockDocker()
            md2.register(foreign_cid, labels={f"{cluster.LABEL}.run": "run-DIFFERENT"})
            with patch.object(e2e_scenario, "docker", side_effect=md2):
                with self.assertRaisesRegex(SystemExit, "refusing to remove"):
                    e2e_scenario.clean_e2e_leftover("n", r_mis)
            self.assertEqual(md2.removed, [])
            self.assertTrue(r_mis.exists())

    def test_freeze_classes_guards_mounts_and_source_overlap(self):
        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d) / "cls-guard"
            cls_dir = root / "classes"
            (cls_dir / "node").mkdir(parents=True)
            (cls_dir / "node" / "Main.class").write_bytes(b"pinned")
            (root / "ports.json").write_text(json.dumps({"1": 4001}))

            # 1. Source/destination overlap refused before deleting input.
            alias = pathlib.Path(d) / "cls-alias"
            os.symlink(cls_dir, alias)
            with patch.object(cluster, "class_sources",
                              return_value=(["/work/node/classes"], [("node", alias / "node")])):
                with self.assertRaisesRegex(SystemExit, "overlaps source"):
                    cluster.freeze_classes(root, previous=alias, frozen=cls_dir)
            self.assertEqual((cls_dir / "node" / "Main.class").read_bytes(), b"pinned")

            # 2. Standalone `follow` refuses to erase mounted `root/classes`.
            md = MockDocker()
            md.register(fake_cid("other-mount"), mounts=(cls_dir,))
            src = pathlib.Path(d) / "src-node"
            src.mkdir()
            (src / "Main.class").write_bytes(b"new")
            args_f = types.SimpleNamespace(
                name="cls-guard", instance=None, launch_id=None, node=1, seconds=0,
                classes=None, plutus_vm=None, consensus_mode=None, trust_node=False,
                reference_build=None, db=False, local_socket=False, listen=None,
                voter_keys=None, dump_state=False,
            )
            with patch.object(util, "data_dir", return_value=pathlib.Path(d)), \
                    patch.object(follower, "docker", side_effect=md), \
                    patch.object(cluster, "docker", side_effect=md), \
                    patch.object(cluster, "class_sources", return_value=(["/work/node/classes"], [("node", src)])):
                with self.assertRaisesRegex(SystemExit, "refusing to replace frozen classes"):
                    follower.follow(args_f)
            self.assertEqual((cls_dir / "node" / "Main.class").read_bytes(), b"pinned")

    def test_pool_eras_ownership_occupied_site_and_capture_cleanup(self):
        with tempfile.TemporaryDirectory() as d:
            # 1. `pool_eras` through real `cluster.up_eras` passes captured CID and refuses writes on ownership loss.
            root_pe = pathlib.Path(d) / "pe-real"
            md = MockDocker()
            seen_containers = []

            def replace_on_prepare(name, a, container=None):
                seen_containers.append(container)
                (root_pe / "ref.launch").write_text("replacement-launch\n")
                (root_pe / "ports.json").write_text('{"replacement": 9999}')
                return {"epochLength": 100, "slotLength": 1, "protocolParams": {"keyDeposit": 0, "poolDeposit": 0}}

            args_pe = types.SimpleNamespace(
                name="pe-real", keep=False, check_era="babbage", plutus_vm=None, byron_epochs=0,
                epoch_length=100, active_slots_coeff=0.2, byron_slot_ms=1000, stall_seconds=30,
                shelley_epochs=1, min_utxo_value=0, pool_margin="0", final_era=None,
            )
            with patch.object(util, "data_dir", return_value=pathlib.Path(d)), \
                    patch.object(pool_eras_scenario, "docker", side_effect=md), \
                    patch.object(cluster, "docker", side_effect=md), \
                    patch.object(cluster, "prepare_eras_env", side_effect=replace_on_prepare), \
                    patch.object(pool_eras_scenario, "in_ref", return_value=types.SimpleNamespace(stdout="4001\n")), \
                    patch.object(pool_eras_scenario, "pool_topology"), \
                    patch.object(pool_eras_scenario, "start_nodes", return_value={1: 4001, 2: 4002}), \
                    contextlib.redirect_stderr(io.StringIO()):
                with self.assertRaisesRegex(SystemExit, "no longer owned"):
                    pool_eras_scenario.pool_eras(args_pe)
            self.assertTrue(seen_containers and seen_containers[0])
            self.assertEqual((root_pe / "ports.json").read_text(), '{"replacement": 9999}')

            # 2. `prepare_owned_dirs` refuses creating `scala-db` or sibling lease after ownership loss.
            root_pd = pathlib.Path(d) / "pd"
            root_pd.mkdir()
            (root_pd / "ref.launch").write_text("new-owner\n")
            with self.assertRaisesRegex(SystemExit, "no longer owned"):
                cluster.prepare_owned_dirs("pd", root_pd, "old-owner", [(root_pd / "scala-db", 0o777)],
                                           db=root_pd / "scala-db")
            self.assertFalse((root_pd / "scala-db").exists())

            # 3. `capture_chain` removes its recorded container and private classes on timeout.
            root_cap = pathlib.Path(d) / "cap"
            root_cap.mkdir()
            (root_cap / "ports.json").write_text(json.dumps({"1": 4001}))
            md_cap = MockDocker()
            with patch.object(e2e_scenario, "freeze_classes",
                              side_effect=lambda r, frozen=None, **kw: (frozen / "node").mkdir(parents=True) or "cp"), \
                    patch.object(e2e_scenario, "scala_container", return_value=["run", "--rm", "img"]), \
                    patch.object(e2e_scenario, "docker", side_effect=md_cap), \
                    patch.object(cluster, "docker", side_effect=md_cap), \
                    patch.object(e2e_scenario.subprocess, "run",
                                 side_effect=subprocess.TimeoutExpired(["docker"], 300)):
                with self.assertRaises(subprocess.TimeoutExpired):
                    e2e_scenario.capture_chain(types.SimpleNamespace(name="cap"), root_cap, "blocks.hex")
            self.assertEqual(len(md_cap.removed), 1)
            self.assertEqual(list(root_cap.glob("classes-capture-*")), [])
            self.assertEqual(list(root_cap.glob("capture.*")), [])

            # 4. `e2e._finalize_follower_site` bounds its mount scan to the shared deadline.
            root_dl = pathlib.Path(d) / "dl"
            site_dl = FollowerSite("scarab")
            (site_dl.classes_dir(root_dl, "tok-dl") / "node").mkdir(parents=True)

            def timeout_ps(*a, **k):
                if a[:1] == ("ps",) and not any("--filter" in str(x) for x in a):
                    raise subprocess.TimeoutExpired(["docker", "ps"], k.get("timeout", 0))
                return subprocess.CompletedProcess(a, 0, "", "")

            with patch.object(e2e_scenario, "docker", side_effect=timeout_ps), \
                    patch.object(cluster, "docker", side_effect=timeout_ps):
                unresolved = e2e_scenario._finalize_follower_site(root_dl, site_dl, "tok-dl", keep=False, timeout=5.0)
            self.assertTrue(unresolved and "timed out" in unresolved[0]["error"])
            self.assertTrue(site_dl.classes_dir(root_dl, "tok-dl").is_dir())

    def test_security_param_requires_matching_byron_and_shelley_k(self):
        from oracle import devnet as oracle_devnet
        sites = [FollowerSite("scarab"), FollowerSite("scalus")]
        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d) / "unequal-k"
            (root / "genesis").mkdir(parents=True)
            (root / "genesis" / "byron-genesis.json").write_text(json.dumps({"protocolConsts": {"k": 2}}))
            (root / "genesis" / "shelley-genesis.json").write_text(json.dumps({"securityParam": 10}))
            with self.assertRaisesRegex(ValueError, "inconsistent genesis security parameter"):
                oracle_devnet.security_param(root)
            # When Byron and Shelley agree on k = 2, cross-check enforces k = 2.
            (root / "genesis" / "shelley-genesis.json").write_text(json.dumps({"securityParam": 2}))
            self.assertEqual(oracle_devnet.security_param(root), 2)
            # Followers diverge at block 1 and each extends 3 blocks past common block 0 (> k = 2).
            common = blocks([0])
            chain_a = common + blocks([1, 2, 3], fork=1)
            chain_b = common + blocks([1, 2, 3], fork=2)
            for site, chain in ((sites[0], chain_a), (sites[1], chain_b)):
                site.log(root).write_text(log_text(chain))
                site.final_tip(root).write_text(json.dumps(tip_of(chain)))
            report, failures = e2e_scenario.followers_cross_check(root, sites, {}, agreement=None)
            self.assertEqual(report["finalChain"]["securityParam"], 2)
            self.assertFalse(report["finalChain"]["pairs"][0]["agreed"])
            self.assertTrue(any("more than k = 2" in f for f in failures), failures)

    def test_non_e2e_down_acquires_site_locks_rereads_tokens_and_preserves_root_while_locked(self):
        scalus_site = FollowerSite("scalus")
        with tempfile.TemporaryDirectory() as d:
            # Case A: Concurrent `follow` publishes `standalone.launch` and creates `cid-racy` AFTER `down`'s
            # first token read (so Phase 1 skips it as unknown) and exits before Phase 2 acquires site locks.
            # Phase 2 acquires site locks, rereads local tokens, removes `cid-racy`, and then deletes `root`.
            root_race = pathlib.Path(d) / "race-exit" / "n"
            root_race.mkdir(parents=True)
            removed_race = []
            published = [False]

            def racy_docker(*a, **k):
                if a[:1] == ("inspect",):
                    target = a[-1]
                    if target == "n-scala-scalus":
                        if not published[0]:
                            published[0] = True
                            scalus_site.standalone_launch_record(root_race).write_text("tok-racy\n")
                            scalus_site.cid_file(root_race).write_text("cid-racy\n")
                        if "cid-racy" in removed_race:
                            return subprocess.CompletedProcess(a, 1, "", f"Error: No such object: {target}")
                        return subprocess.CompletedProcess(
                            a, 0, docker_inspect_json("cid-racy", kind="devnet", owner="n", launch="tok-racy"), ""
                        )
                    return subprocess.CompletedProcess(a, 1, "", f"Error: No such object: {target}")
                if a[:2] == ("rm", "-f"):
                    removed_race.append(a[2])
                return subprocess.CompletedProcess(a, 0, "", "")

            with patch.object(cluster, "data_root", return_value=root_race), \
                    patch.object(cluster, "docker", side_effect=racy_docker):
                cluster.down(types.SimpleNamespace(name="n"), quiet=True)
            self.assertIn("cid-racy", removed_race)
            self.assertFalse(root_race.exists())

            # Case B: Concurrent `follow` still holds `scalus`'s site lock during `down`: `down` must fail
            # without deleting `root`, preserving classes and recovery records for the live follower.
            root_locked = pathlib.Path(d) / "race-locked" / "n"
            cls_dir = scalus_site.classes_dir(root_locked)
            cls_dir.mkdir(parents=True)
            (cls_dir / "live.class").write_text("live-standalone")
            scalus_site.standalone_launch_record(root_locked).write_text("tok-locked\n")
            lock_path = scalus_site.lock_file(root_locked)
            lock_path.parent.mkdir(parents=True, exist_ok=True)
            lock_fd = os.open(lock_path, os.O_CREAT | os.O_RDWR, 0o600)
            try:
                fcntl.flock(lock_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
                removed_locked = []

                def locked_docker(*a, **k):
                    if a[:1] == ("inspect",):
                        return subprocess.CompletedProcess(a, 1, "", f"Error: No such object: {a[-1]}")
                    if a[:2] == ("rm", "-f"):
                        removed_locked.append(a[2])
                    return subprocess.CompletedProcess(a, 0, "", "")

                with patch.object(cluster, "data_root", return_value=root_locked), \
                        patch.object(cluster, "docker", side_effect=locked_docker):
                    with self.assertRaises(SystemExit) as raised:
                        cluster.down(types.SimpleNamespace(name="n"), quiet=True)
                self.assertIn("scalus follower is still running", str(raised.exception))
                self.assertEqual((cls_dir / "live.class").read_text(), "live-standalone")
                self.assertEqual(scalus_site.standalone_launch_record(root_locked).read_text().strip(), "tok-locked")
            finally:
                os.close(lock_fd)

    def test_clean_e2e_leftover_enforces_shared_deadline_and_preserves_records_on_timeout(self):
        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d) / "cleanup-timeout"
            root.mkdir()
            (root / "e2e-run-id").write_text("run-timeout-1\n")
            slow_ref_cid = fake_cid("cid-slow-ref")
            (root / "ref.cid").write_text(slow_ref_cid + "\n")
            seen_timeouts = []

            def slow_docker(*a, **k):
                seen_timeouts.append(k.get("timeout"))
                raise subprocess.TimeoutExpired(cmd="docker", timeout=k.get("timeout"))

            with patch.object(e2e_scenario, "docker", side_effect=slow_docker):
                with self.assertRaises(SystemExit) as raised:
                    e2e_scenario.clean_e2e_leftover("n", root, timeout=5.0)
            self.assertIn("timed out", str(raised.exception))
            self.assertTrue(seen_timeouts)
            self.assertTrue(all(t is not None and t <= 5.0 for t in seen_timeouts))
            self.assertTrue((root / "e2e-run-id").exists())
            self.assertEqual((root / "ref.cid").read_text(), slow_ref_cid + "\n")

    def test_legacy_cleanup_preserves_live_standalone_follower_after_wrapper_exits(self):
        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d) / "legacy-standalone"
            root.mkdir()
            (root / "e2e-summary.json").write_text("{}\n")
            db_marker = root / "db-scalus" / "marker"
            db_marker.parent.mkdir()
            db_marker.write_text("legacy-live-db")
            legacy_sc_cid = fake_cid("cid-legacy-standalone")
            FollowerSite("scalus").cid_file(root).write_text(legacy_sc_cid + "\n")
            calls = []

            def fake_docker(*a, **k):
                calls.append(a)
                if a[:1] == ("inspect",):
                    if a[-1] == legacy_sc_cid:
                        return subprocess.CompletedProcess(a, 0, "devnet n\n", "")
                    return subprocess.CompletedProcess(a, 1, "", f"Error: No such object: {a[-1]}")
                return subprocess.CompletedProcess(a, 0, "", "")

            with patch.object(e2e_scenario, "docker", side_effect=fake_docker):
                with self.assertRaises(SystemExit) as raised:
                    e2e_scenario.clean_e2e_leftover("n", root)
            self.assertIn(f"standalone scalus follower container {legacy_sc_cid} still exists", str(raised.exception))
            self.assertEqual([c for c in calls if c[:2] == ("rm", "-f")], [])
            self.assertEqual(db_marker.read_text(), "legacy-live-db")

    def test_clean_e2e_leftover_repeats_label_lookup_under_site_locks(self):
        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d) / "mid-cleanup-publish"
            root.mkdir()
            (root / "e2e-run-id").write_text("run-mid-1\n")
            FollowerSite("scalus").launch_record(root, "launch-mid-1").write_text("launched\n")
            ps_counts = {"launch": 0}
            removed = []
            mid_cid = fake_cid("cid-published-mid-cleanup")

            def fake_docker(*a, **k):
                if a[:1] == ("ps",):
                    if a[-1] == "label=xyz.kd5ujc.scarab.launch=launch-mid-1":
                        ps_counts["launch"] += 1
                        if ps_counts["launch"] == 1:
                            return subprocess.CompletedProcess(a, 0, "", "")  # before site lock: not yet visible
                        return subprocess.CompletedProcess(a, 0, mid_cid + "\n", "")
                    return subprocess.CompletedProcess(a, 0, "", "")
                if a[:1] == ("inspect",) and "{{json .}}" in a and a[-1] == mid_cid:
                    return subprocess.CompletedProcess(
                        a, 0, docker_inspect_json(mid_cid, kind="devnet", owner="n", run="run-mid-1", launch="launch-mid-1"), ""
                    )
                if a[:2] == ("rm", "-f"):
                    removed.append(a[2])
                return subprocess.CompletedProcess(a, 0, "", "")

            with patch.object(e2e_scenario, "docker", side_effect=fake_docker):
                e2e_scenario.clean_e2e_leftover("n", root)
            self.assertEqual(ps_counts["launch"], 2)
            self.assertEqual(removed, [mid_cid])
            self.assertFalse(root.exists())

    def test_pending_docker_create_keeps_e2e_lock_held_after_parent_dies(self):
        with tempfile.TemporaryDirectory() as d:
            # 1. Verify production e2e.acquire passes the live locked per-name e2e fd via pass_fds to `docker create`
            root = pathlib.Path(d) / "pending-create"
            held_child = {}

            def spawn_on_create(*a, **k):
                if a[:1] == ("create",):
                    fds = k.get("pass_fds", ())
                    self.assertEqual(len(fds), 1, "e2e docker create must inherit per-name lock fd")
                    held_child["proc"] = subprocess.Popen(
                        [sys.executable, "-c", "import sys; sys.stdin.read()"],
                        stdin=subprocess.PIPE, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                        pass_fds=fds,
                    )
                    raise RuntimeError("parent died before docker create returned")
                return subprocess.CompletedProcess(a, 0, "", "")

            args = types.SimpleNamespace(
                name="n", oracle=False, scala_cpus=2, no_load=True, no_compare=True,
                keep=False, timeout=60, until_epoch=7, min_comparisons=3, plutus_vms=None,
            )
            try:
                with patch.object(e2e_scenario, "data_root", return_value=root), \
                        patch.object(e2e_scenario, "up_eras",
                                     side_effect=lambda a, *_, acquire=None, **kw: acquire(a.name, root)), \
                        patch.object(e2e_scenario, "keep_native_evidence", return_value={"kept": [], "notKept": {}}), \
                        patch.object(e2e_scenario, "docker", side_effect=spawn_on_create), \
                        contextlib.redirect_stdout(io.StringIO()):
                    with self.assertRaises(RuntimeError):
                        e2e_scenario.e2e(args)
                # Parent closed its own lock_fd in `finally:`, yet child still holds the inherited flock!
                docker_calls = []
                with patch.object(e2e_scenario, "data_root", return_value=root), \
                        patch.object(e2e_scenario, "docker", side_effect=lambda *a, **k: docker_calls.append(a)):
                    with self.assertRaises(SystemExit) as raised:
                        e2e_scenario.e2e(args)
                self.assertIn("already owns", str(raised.exception))
                self.assertEqual(docker_calls, [])
                self.assertTrue((root / "e2e-run-id").exists())
            finally:
                if "proc" in held_child:
                    held_child["proc"].stdin.close()
                    held_child["proc"].wait(timeout=10)

            # 2. Verify production follower.follow passes the live locked site fd via pass_fds to `docker create`
            root_f = pathlib.Path(d) / "pending-follow-create"
            (root_f / "genesis").mkdir(parents=True)
            (root_f / "ports.json").write_text(json.dumps({"1": 3001}))
            follow_child = {}

            def spawn_on_follow_create(*a, **k):
                if a[:1] == ("create",):
                    fds = k.get("pass_fds", ())
                    self.assertEqual(len(fds), 1, "follower docker create must inherit site lock fd")
                    follow_child["proc"] = subprocess.Popen(
                        [sys.executable, "-c", "import sys; sys.stdin.read()"],
                        stdin=subprocess.PIPE, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                        pass_fds=fds,
                    )
                    raise RuntimeError("follower parent died mid-create")
                return subprocess.CompletedProcess(a, 0, "", "")

            fargs = types.SimpleNamespace(name="n", node=1, instance="scalus", seconds=None, local_socket=True)
            try:
                with patch.object(follower, "data_root", return_value=root_f), \
                        patch.object(follower, "freeze_classes", return_value="cp"), \
                        patch.object(follower, "scala_container", return_value=["run", "--rm", "img"]), \
                        patch.object(follower, "docker", side_effect=spawn_on_follow_create):
                    with self.assertRaises(RuntimeError):
                        follower.follow(fargs)
                # Site lock must remain held while follower's docker create subprocess is still alive
                with patch.object(follower, "data_root", return_value=root_f):
                    with self.assertRaises(SystemExit) as raised:
                        follower.follow(fargs)
                self.assertIn("already running", str(raised.exception))
            finally:
                if "proc" in follow_child:
                    follow_child["proc"].stdin.close()
                    follow_child["proc"].wait(timeout=10)

    def test_keep_native_evidence_uses_recorded_ref_cid_and_records_unavailable_when_gone(self):
        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d) / "ev"
            seen_cmds = []

            def fake_sub_run(cmd, **k):
                seen_cmds.append(cmd)
                return subprocess.CompletedProcess(cmd, 1, "", b"Error: No such container: cid-orig-ref"
                                                   if isinstance(k.get("stderr"), int) and not k.get("text") else
                                                   "Error: No such container: cid-orig-ref")

            with patch.object(cluster.subprocess, "run", side_effect=fake_sub_run):
                report = cluster.keep_native_evidence("n", root, container="cid-orig-ref")
            self.assertTrue(seen_cmds)
            for cmd in seen_cmds:
                self.assertIn("cid-orig-ref", cmd)
                self.assertNotIn("n-ref", cmd)
            obs = json.loads((root / "reference-observations.json").read_text())
            self.assertIn("error", obs["container"])
            self.assertEqual(report["kept"], ["reference-observations.json"])
            self.assertEqual(set(report["notKept"]), {f"reference-{e}" for e in cluster.NATIVE_LOGS})

    def test_oracle_premature_exit_bounds_docker_rm_and_writes_summary(self):
        from oracle import devnet as oracle_devnet
        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d) / "oracle-premature-timeout"
            args = types.SimpleNamespace(
                name="n", oracle=True, scala_cpus=2, no_load=True, no_compare=True,
                keep=False, timeout=60, until_epoch=GREEN_TARGET, min_comparisons=3, plutus_vms=None,
            )
            rm_timeouts = []
            premature_cid = fake_cid("cid-premature-oracle")
            oracle_ref_cid = fake_cid("cid-oracle-ref")
            premature_lid = {}

            def fake_start(name, r, **kw):
                site_ = kw["site"]
                lid = kw["launch_id"]
                premature_lid["id"] = lid
                site_.log(r).write_text(green_log())
                site_.launch_claim(r, lid).write_text("claimed\n")
                site_.cid_file(r, lid).write_text(premature_cid + "\n")
                proc = FakeFollower()
                proc.code = 1
                return proc

            def fake_up_eras(a, on_nodes_up, on_pools_ready, on_tick, acquire=None):
                acquire(a.name, root)
                (root / "eras.json").write_text(json.dumps({"eras": [{"era": e.lower(), "epoch": n}
                                                                     for e, n in ERA_EPOCHS]}))
                (root / "genesis" / "configuration.yaml").write_text(json.dumps(
                    {f"Test{e}HardForkAtEpoch": n for e, n in ERA_EPOCHS[1:]}))
                (root / "genesis" / "shelley-genesis.json").write_text(json.dumps({"securityParam": 3}))
                on_nodes_up(root)

            def slow_rm_docker(*a, **k):
                if a[:1] == ("create",):
                    return subprocess.CompletedProcess(a, 0, oracle_ref_cid + "\n", "")
                if a[:1] == ("inspect",) and "{{json .}}" in a and a[-1] == premature_cid:
                    return subprocess.CompletedProcess(
                        a, 0, docker_inspect_json(premature_cid, kind="devnet", owner="n", launch=premature_lid.get("id")), ""
                    )
                if a[:2] == ("rm", "-f"):
                    rm_timeouts.append((a[2], k.get("timeout")))
                    raise subprocess.TimeoutExpired(cmd="docker rm", timeout=k.get("timeout"))
                return subprocess.CompletedProcess(a, 0, "", "")

            with patch.object(e2e_scenario, "data_root", return_value=root), \
                    patch.object(e2e_scenario, "up_eras", side_effect=fake_up_eras), \
                    patch.object(e2e_scenario, "start_follower", side_effect=fake_start), \
                    patch.object(e2e_scenario, "keep_native_evidence", return_value={"kept": [], "notKept": {}}) as keep_ev, \
                    patch.object(e2e_scenario, "docker", side_effect=slow_rm_docker), \
                    patch.object(oracle_devnet, "run", return_value=({"digests": 0}, [])), \
                    patch.object(e2e_scenario.time, "sleep"), \
                    contextlib.redirect_stdout(io.StringIO()), self.assertRaises(SystemExit):
                e2e_scenario.e2e(args)
            self.assertTrue((root / "e2e-summary.json").exists())
            self.assertTrue(any(cid == premature_cid and t is not None for cid, t in rm_timeouts))
            self.assertEqual(keep_ev.call_args.kwargs.get("container"), oracle_ref_cid)

    def test_terminate_follower_stays_bounded_when_docker_rm_times_out(self):
        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d) / "rm-timeout"
            root.mkdir()
            site = FollowerSite("scalus")
            launch_id = "launch-rm-timeout"
            site.launch_claim(root, launch_id).write_text("claimed\n")
            site.cid_file(root, launch_id).write_text("cid-stalled-rm\n")

            class StuckFollower(FakeFollower):
                def __init__(self):
                    super().__init__()
                    self.terminated = False
                    self.killed = False

                def terminate(self):
                    self.terminated = True

                def kill(self):
                    self.killed = True
                    self.code = -9

                def wait(self, timeout=None):
                    if not self.killed:
                        raise subprocess.TimeoutExpired(cmd="follow", timeout=timeout)
                    return self.code

            proc = StuckFollower()
            seen_timeouts = []

            def slow_rm(*a, **k):
                seen_timeouts.append(k.get("timeout"))
                raise subprocess.TimeoutExpired(cmd="docker rm", timeout=k.get("timeout"))

            with patch.object(e2e_scenario, "docker", side_effect=slow_rm):
                code = e2e_scenario._terminate_follower(root, site, proc, {site: launch_id}, timeout=5.0)
            self.assertEqual(code, -9)
            self.assertTrue(proc.terminated)
            self.assertTrue(proc.killed)
            self.assertTrue(all(t is not None and t <= 5.0 for t in seen_timeouts))
            self.assertEqual(site.cid_file(root, launch_id).read_text(), "cid-stalled-rm\n")

    def test_oracle_helpers_address_recorded_ref_container_id(self):
        from oracle import devnet as oracle_devnet
        calls = []

        def fake_docker(*a, **k):
            calls.append(a)
            if "db-analyser" in a and "--count-blocks" in a:
                return subprocess.CompletedProcess(a, 0, "ImmutableDB tip: SlotNo 10\n", "")
            if "db-analyser" in a and "--show-slot-block-no" in a:
                return subprocess.CompletedProcess(a, 0, "", "")
            return subprocess.CompletedProcess(a, 0, "", "")

        sub_calls = []

        def fake_sub_run(cmd, **k):
            sub_calls.append(cmd)
            return subprocess.CompletedProcess(cmd, 0, b"bytes", b"")

        with tempfile.TemporaryDirectory() as d, \
                patch.object(oracle_devnet, "docker", side_effect=fake_docker), \
                patch.object(oracle_devnet.subprocess, "run", side_effect=fake_sub_run):
            oracle_devnet.copy_db("n", container="cid-ref-42")
            self.assertEqual(oracle_devnet.immutable_tip_slot("n", container="cid-ref-42"), 10)
            oracle_devnet.reference_blocks("n", container="cid-ref-42")
            oracle_devnet.export_snapshot("n", 10, pathlib.Path(d) / "snap", container="cid-ref-42")
        self.assertTrue(all(c[1] == "cid-ref-42" for c in calls if c[:1] == ("exec",)))
        self.assertTrue(all(cmd[2] == "cid-ref-42" for cmd in sub_calls))

    def test_clean_e2e_leftover_recovers_stranded_containers_by_run_and_launch_labels(self):
        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d) / "stranded"
            root.mkdir()
            (root / "e2e-run-id").write_text("run-stranded-abc\n")
            FollowerSite("scalus").launch_record(root, "launch-stranded-xyz").write_text("launched\n")
            calls = []
            stranded_sc_cid = fake_cid("cid-stranded-scalus")
            stranded_ref_cid = fake_cid("cid-stranded-ref")

            def fake_docker(*a, **k):
                calls.append(a)
                if a[:1] == ("ps",):
                    filt = a[-1]
                    if filt == "label=xyz.kd5ujc.scarab.launch=launch-stranded-xyz":
                        return subprocess.CompletedProcess(a, 0, stranded_sc_cid + "\n", "")
                    if filt == "label=xyz.kd5ujc.scarab.run=run-stranded-abc":
                        return subprocess.CompletedProcess(a, 0, stranded_ref_cid + "\n", "")
                if a[:1] == ("inspect",) and "{{json .}}" in a:
                    if a[-1] == stranded_sc_cid:
                        return subprocess.CompletedProcess(
                            a, 0, docker_inspect_json(stranded_sc_cid, kind="devnet", owner="n",
                                                      run="run-stranded-abc", launch="launch-stranded-xyz"), ""
                        )
                    if a[-1] == stranded_ref_cid:
                        return subprocess.CompletedProcess(
                            a, 0, docker_inspect_json(stranded_ref_cid, kind="devnet", owner="n", run="run-stranded-abc"), ""
                        )
                return subprocess.CompletedProcess(a, 0, "", "")

            with patch.object(e2e_scenario, "docker", side_effect=fake_docker):
                e2e_scenario.clean_e2e_leftover("n", root)
            removed = [c[2] for c in calls if c[:2] == ("rm", "-f")]
            self.assertEqual(removed, [stranded_sc_cid, stranded_ref_cid])
            self.assertFalse(root.exists())

    def test_clean_e2e_leftover_preserves_records_on_rm_failure_and_checks_legacy_labels(self):
        with tempfile.TemporaryDirectory() as d:
            # 1. Surviving recorded container preserves root and ref.cid
            root_stuck = pathlib.Path(d) / "stuck"
            root_stuck.mkdir()
            (root_stuck / "e2e-summary.json").write_text("{}\n")
            (root_stuck / "ref.cid").write_text(fake_cid("cid-stuck-ref") + "\n")

            def stuck_docker(*a, **k):
                if a[:2] == ("rm", "-f"):
                    return subprocess.CompletedProcess(a, 1, "", "permission denied")
                if a[:1] == ("inspect",):
                    return subprocess.CompletedProcess(a, 0, "devnet n\n", "")
                return subprocess.CompletedProcess(a, 0, "", "")

            with patch.object(e2e_scenario, "docker", side_effect=stuck_docker):
                with self.assertRaises(SystemExit) as raised:
                    e2e_scenario.clean_e2e_leftover("n", root_stuck)
            self.assertIn("still exists", str(raised.exception))
            self.assertTrue((root_stuck / "ref.cid").exists())

            # 2. Legacy leftover without e2e-run-id or ref.cid cleans root when no containers exist
            root_legacy_clean = pathlib.Path(d) / "legacy-clean"
            root_legacy_clean.mkdir()
            (root_legacy_clean / "e2e-summary.json").write_text("{}\n")
            legacy_calls = []

            def absent_legacy_docker(*a, **k):
                legacy_calls.append(a)
                if a[:1] == ("inspect",):
                    return subprocess.CompletedProcess(a, 1, "", f"Error: No such object: {a[-1]}")
                return subprocess.CompletedProcess(a, 0, "", "")

            with patch.object(e2e_scenario, "docker", side_effect=absent_legacy_docker):
                e2e_scenario.clean_e2e_leftover("n", root_legacy_clean)
            self.assertEqual([c for c in legacy_calls if c[:2] == ("rm", "-f")], [])
            self.assertFalse(root_legacy_clean.exists())

            # 3. Legacy leftover without e2e-run-id refuses even if n-ref carries `devnet n` labels,
            # because another worktree with a different SCARAB_DATA_DIR can own that container.
            for label, owner_out in (("same-name-other-dir", "devnet n\n"), ("other-owner", "devnet other\n")):
                with self.subTest(legacy_collision=label):
                    root_foreign = pathlib.Path(d) / f"legacy-{label}"
                    root_foreign.mkdir()
                    (root_foreign / "e2e-summary.json").write_text("{}\n")
                    foreign_calls = []

                    def foreign_legacy_docker(*a, **k):
                        foreign_calls.append(a)
                        if a[:1] == ("inspect",):
                            if a[-1] == "n-ref":
                                return subprocess.CompletedProcess(a, 0, owner_out, "")
                            return subprocess.CompletedProcess(a, 1, "", f"Error: No such object: {a[-1]}")
                        return subprocess.CompletedProcess(a, 0, "", "")

                    with patch.object(e2e_scenario, "docker", side_effect=foreign_legacy_docker):
                        with self.assertRaises(SystemExit) as raised:
                            e2e_scenario.clean_e2e_leftover("n", root_foreign)
                    self.assertIn("cannot prove ownership", str(raised.exception))
                    self.assertEqual([c for c in foreign_calls if c[:2] == ("rm", "-f")], [])
                    self.assertTrue((root_foreign / "e2e-summary.json").exists())

    def test_down_and_e2e_retry_on_interrupted_current_run_use_recorded_cids_only(self):
        with tempfile.TemporaryDirectory() as d:
            # 1. Explicit `down` on a current-format e2e run (with e2e-run-id, no summary, no ref.cid)
            # never touches another worktree's live `n-ref` carrying `devnet n` labels.
            root_down = pathlib.Path(d) / "interrupted-down"
            root_down.mkdir()
            (root_down / "e2e-run-id").write_text("run-interrupted-1\n")
            own_down_cid = fake_cid("cid-own-scalus-down")
            (root_down / "follower-scalus.launch1.cid").write_text(own_down_cid + "\n")
            down_calls = []

            def fake_down_docker(*a, **k):
                down_calls.append(a)
                if a[:1] == ("inspect",) and "{{json .}}" in a and a[-1] == own_down_cid:
                    return subprocess.CompletedProcess(
                        a, 0, docker_inspect_json(own_down_cid, kind="devnet", owner="n",
                                                  run="run-interrupted-1", launch="launch1"), ""
                    )
                return subprocess.CompletedProcess(a, 0, "", "")

            with patch.object(cluster, "data_root", return_value=root_down), \
                    patch.object(cluster, "docker", side_effect=fake_down_docker):
                cluster.down(types.SimpleNamespace(name="n"), quiet=True)
            self.assertEqual([c for c in down_calls if c[:2] == ("rm", "-f")], [("rm", "-f", own_down_cid)])
            self.assertFalse(root_down.exists())

            # 1b. A second `down` after current-format cleanup deleted root is an idempotent no-op (zero Docker calls).
            down_calls.clear()
            with patch.object(cluster, "data_root", return_value=root_down), \
                    patch.object(cluster, "docker", side_effect=fake_down_docker):
                cluster.down(types.SimpleNamespace(name="n"), quiet=True)
            self.assertEqual(down_calls, [])

            # 1c. Explicit `down` on a legacy `e2e-summary.json`-only root refuses when `n-ref` exists
            # (even with `devnet n` labels), issuing zero `docker rm -f` calls and preserving root.
            root_legacy_down = pathlib.Path(d) / "legacy-down"
            root_legacy_down.mkdir()
            (root_legacy_down / "e2e-summary.json").write_text("{}\n")
            legacy_down_calls = []

            def legacy_down_docker(*a, **k):
                legacy_down_calls.append(a)
                if a[:1] == ("inspect",):
                    if a[-1] == "n-ref":
                        return subprocess.CompletedProcess(a, 0, "devnet n\n", "")
                    return subprocess.CompletedProcess(a, 1, "", f"Error: No such object: {a[-1]}")
                return subprocess.CompletedProcess(a, 0, "", "")

            with patch.object(cluster, "data_root", return_value=root_legacy_down), \
                    patch.object(cluster, "docker", side_effect=legacy_down_docker):
                with self.assertRaises(SystemExit) as raised:
                    cluster.down(types.SimpleNamespace(name="n"), quiet=True)
            self.assertIn("cannot prove ownership", str(raised.exception))
            self.assertEqual([c for c in legacy_down_calls if c[:2] == ("rm", "-f")], [])
            self.assertTrue((root_legacy_down / "e2e-summary.json").exists())

            # 2. Retrying `e2e` on an interrupted current-format run (e2e-run-id, no e2e-summary.json)
            # cleans only recorded CIDs and does not reject with "run down".
            root_retry = pathlib.Path(d) / "interrupted-retry"
            root_retry.mkdir()
            (root_retry / "e2e-run-id").write_text("run-interrupted-2\n")
            retry_calls = []

            def collision_docker(*a, **k):
                retry_calls.append(a)
                if a[:1] == ("create",):
                    raise SystemExit("Conflict. The container name /n-ref is already in use")
                if a[:1] == ("ps",):
                    return subprocess.CompletedProcess(a, 0, "", "")
                return subprocess.CompletedProcess(a, 0, "devnet n\n", "")

            args = types.SimpleNamespace(
                name="n", oracle=False, scala_cpus=2, no_load=True, no_compare=True,
                keep=False, timeout=60, until_epoch=7, min_comparisons=3, plutus_vms=None,
            )
            with patch.object(e2e_scenario, "data_root", return_value=root_retry), \
                    patch.object(e2e_scenario, "up_eras",
                                 side_effect=lambda a, *_, acquire=None, **kw: acquire(a.name, root_retry)), \
                    patch.object(e2e_scenario, "keep_native_evidence", return_value={"kept": [], "notKept": {}}), \
                    patch.object(e2e_scenario, "docker", side_effect=collision_docker), \
                    contextlib.redirect_stdout(io.StringIO()):
                with self.assertRaises(SystemExit):
                    e2e_scenario.e2e(args)
            self.assertEqual([c for c in retry_calls if c[:2] == ("rm", "-f")], [])

    def test_stop_followers_targets_launch_scoped_cid_not_reusable_name(self):
        from oracle import devnet as oracle_devnet
        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d) / "stop-cid"
            root.mkdir()
            site = FollowerSite("scalus")
            tip_calls, pid_calls, sig_calls, docker_calls = [], [], [], []

            def fake_tip(name, site_=SINGLE_FOLLOWER, container=None):
                tip_calls.append((name, site_, container))
                return {"slot": 10, "hash": "aa" * 32}

            def fake_pid(name, node, container=None):
                pid_calls.append((name, node, container))
                return 42

            def fake_sig(name, pid, sig, container=None):
                sig_calls.append((name, pid, sig, container))
                return True

            with patch.object(oracle_devnet, "node_pid", side_effect=fake_pid), \
                    patch.object(oracle_devnet, "signal_node", side_effect=fake_sig), \
                    patch.object(oracle_devnet, "follower_tip", side_effect=fake_tip), \
                    patch.object(follower, "docker", create=True,
                                 side_effect=lambda *a, **k: docker_calls.append(a) or done(a)), \
                    patch.object(follower.time, "sleep"):
                follower.stop_followers("n", root, {site: FakeFollower()},
                                        containers={site: "cid-orig-scalus"},
                                        ref_container="cid-orig-ref")
            self.assertTrue(all(c == "cid-orig-scalus" for _, _, c in tip_calls))
            self.assertEqual(pid_calls, [("n", 1, "cid-orig-ref")])
            self.assertEqual(sig_calls, [("n", 42, "STOP", "cid-orig-ref"), ("n", 42, "CONT", "cid-orig-ref")])
            self.assertEqual(docker_calls, [("stop", "-t", "30", "cid-orig-scalus")])

    def test_oracle_shutdown_with_no_cid_uses_bounded_wait_and_cleans_late_cid(self):
        from oracle import devnet as oracle_devnet
        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d) / "oracle-nocid"
            args = types.SimpleNamespace(
                name="n", oracle=True, scala_cpus=2, no_load=True, no_compare=True,
                keep=False, timeout=60, until_epoch=GREEN_TARGET, min_comparisons=3, plutus_vms=None,
            )
            docker_calls = []

            class HangingNoCidFollower(FakeFollower):
                def __init__(self, site_, launch_id_):
                    super().__init__()
                    self.site_ = site_
                    self.launch_id_ = launch_id_
                    self.killed = False
                    self.waits = 0

                def terminate(self):
                    pass

                def kill(self):
                    self.killed = True
                    self.code = -9

                def wait(self, timeout=None):
                    self.waits += 1
                    if timeout is not None and self.waits == 1:
                        self.site_.launch_claim(root, self.launch_id_).write_text("claimed\n")
                        self.site_.cid_file(root, self.launch_id_).write_text(fake_cid("cid-oracle-late") + "\n")
                        raise subprocess.TimeoutExpired(cmd="follow", timeout=timeout)
                    return self.code

            holder = {}
            oracle_late_cid = fake_cid("cid-oracle-late")
            oracle_ref2_cid = fake_cid("cid-oracle-ref-2")

            def fake_start(name, r, **kw):
                site_ = kw["site"]
                site_.log(r).write_text(green_log())
                proc = HangingNoCidFollower(site_, kw["launch_id"])
                holder["proc"] = proc
                return proc

            def fake_up_eras(a, on_nodes_up, on_pools_ready, on_tick, acquire=None):
                acquire(a.name, root)
                (root / "eras.json").write_text(json.dumps({"eras": [{"era": e.lower(), "epoch": n}
                                                                     for e, n in ERA_EPOCHS]}))
                (root / "genesis" / "configuration.yaml").write_text(json.dumps(
                    {f"Test{e}HardForkAtEpoch": n for e, n in ERA_EPOCHS[1:]}))
                (root / "genesis" / "shelley-genesis.json").write_text(json.dumps({"securityParam": 3}))
                on_nodes_up(root)

            def fake_docker(*a, **k):
                docker_calls.append(a)
                if a[:1] == ("create",):
                    return subprocess.CompletedProcess(a, 0, oracle_ref2_cid + "\n", "")
                if a[:1] == ("inspect",) and "{{json .}}" in a and a[-1] == oracle_late_cid:
                    return subprocess.CompletedProcess(
                        a, 0, docker_inspect_json(oracle_late_cid, kind="devnet", owner="n",
                                                  launch=holder["proc"].launch_id_), ""
                    )
                return subprocess.CompletedProcess(a, 0, "", "")

            with patch.object(e2e_scenario, "data_root", return_value=root), \
                    patch.object(e2e_scenario, "up_eras", side_effect=fake_up_eras), \
                    patch.object(e2e_scenario, "start_follower", side_effect=fake_start), \
                    patch.object(e2e_scenario, "keep_native_evidence", return_value={"kept": [], "notKept": {}}), \
                    patch.object(e2e_scenario, "docker", side_effect=fake_docker), \
                    patch.object(oracle_devnet, "stop_follower") as oracle_stop, \
                    patch.object(oracle_devnet, "run", return_value=({"digests": 0}, [])), \
                    patch.object(e2e_scenario.time, "sleep"), \
                    contextlib.redirect_stdout(io.StringIO()), self.assertRaises(SystemExit):
                e2e_scenario.e2e(args)
            self.assertFalse(oracle_stop.called)
            self.assertTrue(holder["proc"].killed)
            self.assertIn(("rm", "-f", oracle_late_cid), docker_calls)

    def test_e2e_bounded_wait_removes_late_cid_when_terminated_follower_hangs(self):
        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d) / "e2e-hang"
            args = types.SimpleNamespace(
                name="n", oracle=False, scala_cpus=2, no_load=True, no_compare=True,
                keep=False, timeout=60, until_epoch=7, min_comparisons=3, plutus_vms=None,
            )
            docker_calls = []
            late_999_cid = fake_cid("cid-late-999")

            class HangingFollower(FakeFollower):
                def __init__(self, site_, launch_id_):
                    super().__init__()
                    self.site_ = site_
                    self.launch_id_ = launch_id_
                    self.killed = False
                    self.waits = 0

                def terminate(self):
                    pass  # simulates child still running docker start after SIGTERM

                def kill(self):
                    self.killed = True
                    self.code = -9

                def wait(self, timeout=None):
                    self.waits += 1
                    if timeout is not None and self.waits == 1:
                        self.site_.launch_claim(root, self.launch_id_).write_text("claimed\n")
                        self.site_.cid_file(root, self.launch_id_).write_text(late_999_cid + "\n")
                        raise subprocess.TimeoutExpired(cmd="follow", timeout=timeout)
                    return self.code

            holder = {}

            def fake_start(name, r, **kw):
                proc = HangingFollower(kw["site"], kw["launch_id"])
                holder["proc"] = proc
                return proc

            def abort_after_nodes(a, on_nodes_up, on_pools_ready, on_tick, acquire=None):
                on_nodes_up(root)
                raise RuntimeError("abort while follower still creating container")

            def late_docker(*a, **k):
                docker_calls.append(a)
                if a[:1] == ("inspect",) and "{{json .}}" in a and a[-1] == late_999_cid:
                    return subprocess.CompletedProcess(
                        a, 0, docker_inspect_json(late_999_cid, kind="devnet", owner="n",
                                                  launch=holder["proc"].launch_id_), ""
                    )
                return subprocess.CompletedProcess(a, 0, "", "")

            with patch.object(e2e_scenario, "data_root", return_value=root), \
                    patch.object(e2e_scenario, "up_eras", side_effect=abort_after_nodes), \
                    patch.object(e2e_scenario, "start_follower", side_effect=fake_start), \
                    patch.object(e2e_scenario, "keep_native_evidence", return_value={"kept": [], "notKept": {}}), \
                    patch.object(e2e_scenario, "docker", side_effect=late_docker), \
                    contextlib.redirect_stdout(io.StringIO()):
                with self.assertRaises(RuntimeError):
                    e2e_scenario.e2e(args)
            self.assertTrue(holder["proc"].killed)
            self.assertIn(("rm", "-f", late_999_cid), docker_calls)

            # 4. Inconclusive docker inspect (transport error containing "no such" or empty stderr) preserves root
            for label, inspect_err in (
                ("daemon-socket-missing", "dial unix /var/run/docker.sock: connect: no such file or directory"),
                ("empty-stderr", ""),
            ):
                with self.subTest(inspect_error=label):
                    root_err = pathlib.Path(d) / f"inconclusive-{label}"
                    root_err.mkdir()
                    (root_err / "e2e-summary.json").write_text("{}\n")
                    (root_err / "e2e-run-id").write_text("run-inconclusive\n")
                    unknown_ref_cid = fake_cid("cid-unknown-ref")
                    (root_err / "ref.cid").write_text(unknown_ref_cid + "\n")

                    def err_docker(*a, **k):
                        if a[:2] == ("rm", "-f"):
                            return subprocess.CompletedProcess(a, 1, "", "daemon error")
                        if a[:1] == ("inspect",):
                            return subprocess.CompletedProcess(a, 1, "", inspect_err)
                        return subprocess.CompletedProcess(a, 0, "", "")

                    with patch.object(e2e_scenario, "docker", side_effect=err_docker):
                        with self.assertRaises(SystemExit) as raised:
                            e2e_scenario.clean_e2e_leftover("n", root_err)
                    self.assertIn("before removal", str(raised.exception))
                    self.assertTrue((root_err / "ref.cid").exists())

    @patch.object(cluster, "runtime_cache", new=lambda: pathlib.Path("/c"))  # a fresh checkout has none
    def test_pool_shipping_cli_refusal_check(self):
        args = types.SimpleNamespace(name="n", scala_cpus=2)
        calls = []
        seen_fds = []

        def fake_docker(*cmd, **kwargs):
            calls.append(cmd)
            if cmd[0] == "create":
                seen_fds.append(kwargs.get("pass_fds") or ())
                return types.SimpleNamespace(returncode=0, stdout="cid-123\n", stderr="")
            if cmd[0] == "start":
                return types.SimpleNamespace(returncode=2, stdout=pool_scenario.SCALUS_FORGING_REFUSAL, stderr="")
            return types.SimpleNamespace(returncode=0, stdout="", stderr="")

        with tempfile.TemporaryDirectory() as d:
            run_root = pathlib.Path(d) / "n"
            run_root.mkdir()
            with patch.object(cluster, "jdk_image", return_value="scarab-jdk:test"), \
                    patch.object(pool_scenario, "docker", side_effect=fake_docker):
                ok, detail = pool_scenario.verify_shipping_cli_refuses_scalus_forging(
                    args, run_root, "cp", ["follow", "--forge", "--plutus-vm", "scalus"], [])
            self.assertTrue(ok)
            self.assertTrue(detail["refused"])
            self.assertFalse(detail["timedOut"])
            self.assertEqual(detail["exitCode"], 2)
            self.assertEqual(calls[0][0], "create")
            self.assertEqual(len(seen_fds[0]), 1)
            recorded_launch = (run_root / "cli-check.launch").read_text().strip()
            self.assertTrue(recorded_launch)
            self.assertIn(f"{cluster.LABEL}.launch={recorded_launch}", calls[0])
            self.assertEqual((run_root / "cli-check.cid").read_text().strip(), "cid-123")
            self.assertEqual(calls[-1], ("rm", "-f", "cid-123"))

            calls.clear()

            def fake_timeout(*cmd, **kwargs):
                calls.append(cmd)
                if cmd[0] == "create":
                    return types.SimpleNamespace(returncode=0, stdout="cid-timeout\n", stderr="")
                if cmd[0] == "start":
                    raise subprocess.TimeoutExpired(cmd="docker start", timeout=60, output=b"started")
                return types.SimpleNamespace(returncode=0, stdout="", stderr="")

            with patch.object(cluster, "jdk_image", return_value="scarab-jdk:test"), \
                    patch.object(pool_scenario, "docker", side_effect=fake_timeout):
                ok, detail = pool_scenario.verify_shipping_cli_refuses_scalus_forging(
                    args, run_root, "cp", ["follow", "--forge", "--plutus-vm", "scalus"], [])
            self.assertFalse(ok)
            self.assertFalse(detail["refused"])
            self.assertTrue(detail["timedOut"])
            self.assertIsNone(detail["exitCode"])
            self.assertEqual(calls[-1], ("rm", "-f", "cid-timeout"))

    def test_pool_eras_conway_wait_polls_until_conway_block_adopted(self):
        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d) / "pe"
            args = types.SimpleNamespace(name="pe", byron_epochs=0, check_era=["shelley", "conway"],
                                         plutus_vm="scarab", max_starvation_warnings=None, scala_cpus=2)
            forged_shelley = bytes.fromhex("11" * 32)
            forged_conway = bytes.fromhex("22" * 32)
            reads = iter([
                [(10, forged_shelley, b"\x82\x02\x00")],
                [(10, forged_shelley, b"\x82\x02\x00"), (20, forged_conway, b"\x82\x07\x00")],
            ])
            events = [
                {"event": "plutusVm", "vm": "scarab"},
                {"event": "forged", "hash": forged_shelley.hex()},
                {"event": "forged", "hash": forged_conway.hex()},
            ]

            def fake_up_eras(a, on_nodes_up, on_tick, start_pools, acquire):
                root.mkdir(parents=True)
                SINGLE_FOLLOWER.log(root).write_text("".join(json.dumps(e) + "\n" for e in events))

            def fake_decode(raw, pos):
                if pos == 0:
                    return types.SimpleNamespace(value=raw), 0
                return raw[1], 0

            with patch.object(pool_eras_scenario, "data_root", return_value=root), \
                    patch.object(pool_eras_scenario, "up_eras", side_effect=fake_up_eras), \
                    patch.object(pool_eras_scenario.ntclocal, "Session") as session_cls, \
                    patch.object(pool_eras_scenario.ntclocal, "chain_from_origin", side_effect=lambda _: next(reads)), \
                    patch.object(pool_eras_scenario.ntclocal, "decode", side_effect=fake_decode), \
                    patch.object(pool_eras_scenario.time, "monotonic", side_effect=[100.0, 101.0]), \
                    patch.object(pool_eras_scenario.time, "sleep") as slept, \
                    contextlib.redirect_stdout(io.StringIO()):
                pool_eras_scenario.pool_eras(args)
            self.assertEqual(slept.call_count, 1)
            self.assertEqual(slept.call_args.args[0], pool_eras_scenario.CONWAY_POLL_SECONDS)
            for call in session_cls.call_args_list:
                self.assertEqual(call.kwargs.get("until"), 100.0 + pool_eras_scenario.CONWAY_WAIT_SECONDS)

    def test_pool_eras_conway_wait_bounds_session_sleep_and_stops_on_deadline(self):
        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d) / "pe-expire"
            args = types.SimpleNamespace(name="pe-expire", byron_epochs=0, check_era=["shelley", "conway"],
                                         plutus_vm="scarab", max_starvation_warnings=None, scala_cpus=2)
            forged_shelley = bytes.fromhex("11" * 32)
            events = [
                {"event": "plutusVm", "vm": "scarab"},
                {"event": "forged", "hash": forged_shelley.hex()},
            ]

            def fake_up_eras(a, on_nodes_up, on_tick, start_pools, acquire):
                root.mkdir(parents=True)
                SINGLE_FOLLOWER.log(root).write_text("".join(json.dumps(e) + "\n" for e in events))

            def fake_decode(raw, pos):
                if pos == 0:
                    return types.SimpleNamespace(value=raw), 0
                return raw[1], 0

            polls = 0

            def fake_chain(_):
                nonlocal polls
                polls += 1
                if polls == 1:
                    return [(10, forged_shelley, b"\x82\x02\x00")]
                raise ntcquery.Deadline("conway observation window expired")

            with patch.object(pool_eras_scenario, "data_root", return_value=root), \
                    patch.object(pool_eras_scenario, "up_eras", side_effect=fake_up_eras), \
                    patch.object(pool_eras_scenario.ntclocal, "Session") as session_cls, \
                    patch.object(pool_eras_scenario.ntclocal, "chain_from_origin", side_effect=fake_chain), \
                    patch.object(pool_eras_scenario.ntclocal, "decode", side_effect=fake_decode), \
                    patch.object(pool_eras_scenario.subprocess, "run",
                                 return_value=types.SimpleNamespace(stdout="", returncode=0)), \
                    patch.object(pool_eras_scenario.time, "monotonic",
                                 side_effect=[100.0, 100.0 + pool_eras_scenario.CONWAY_WAIT_SECONDS - 1.2]), \
                    patch.object(pool_eras_scenario.time, "sleep") as slept, \
                    contextlib.redirect_stdout(io.StringIO()):
                with self.assertRaises(SystemExit) as raised:
                    pool_eras_scenario.pool_eras(args)
            self.assertIn("per-era reference adoption gate failed", str(raised.exception))
            self.assertEqual(polls, 2)
            self.assertEqual(slept.call_count, 1)
            self.assertAlmostEqual(slept.call_args.args[0], 1.2, places=6)
            for call in session_cls.call_args_list:
                self.assertEqual(call.kwargs.get("until"), 100.0 + pool_eras_scenario.CONWAY_WAIT_SECONDS)

    def test_pool_persists_failed_verdict_when_scalus_launch_setup_raises(self):
        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d) / "pool-err"
            args = types.SimpleNamespace(
                name="pool-err", pool=3, keep=True, plutus_vm="scalus", scala_flags="", scala_cpus=2,
                node_image=None, rotate=False, observability=None, dynamic=False,
            )
            fake_collector = Mock()
            fake_collector.start.return_value = fake_collector

            def fake_freeze(r, previous=None, frozen=None, module="node"):
                if module == "tools":
                    raise OSError("disk full copying tools classes")
                return "node-cp"

            with patch.object(pool_scenario, "data_root", return_value=root), \
                    patch.object(pool_scenario, "start_reference"), \
                    patch.object(pool_scenario, "host_load", return_value=(0.1, 0.1, 0.1)), \
                    patch.object(pool_scenario, "pool_environment",
                                 return_value=({1: 3001, 2: 3002, 3: 3003}, {"slotLength": 0.1})), \
                    patch.object(pool_scenario, "pool_trace_options"), \
                    patch.object(pool_scenario, "pool_topology"), \
                    patch.object(pool_scenario.subprocess, "run",
                                 return_value=types.SimpleNamespace(stdout=b"{}", returncode=0)), \
                    patch.object(pool_scenario, "start_nodes"), \
                    patch.object(pool_scenario, "in_ref",
                                 return_value=types.SimpleNamespace(stdout="cardano-node 11.1.3\n")), \
                    patch.object(pool_scenario, "ScheduleCollector", return_value=fake_collector), \
                    patch.object(pool_scenario, "wait_listening"), \
                    patch.object(pool_scenario, "freeze_classes", side_effect=fake_freeze), \
                    patch.object(pool_scenario, "verify_shipping_cli_refuses_scalus_forging",
                                 return_value=(True, {"refused": True, "exitCode": 2, "timedOut": False})), \
                    patch.object(pool_scenario, "docker") as pool_docker, \
                    patch.object(pool_scenario, "keep_reference_logs"), \
                    contextlib.redirect_stdout(io.StringIO()):
                with self.assertRaisesRegex(OSError, "disk full copying tools classes"):
                    pool_scenario.pool(args)
            persisted = json.loads((root / "pool-summary.json").read_text())
            self.assertFalse(persisted["passed"])
            self.assertEqual(persisted["verdict"], "failed")
            self.assertIn("OSError: disk full copying tools classes", persisted["error"])
            self.assertEqual(persisted["shippingCliForgingRefused"]["refused"], True)
            # Producer container was never created: teardown must never force-remove `pool-err-scala`
            removed_targets = [c.args[2] for c in pool_docker.call_args_list if c.args[:2] == ("rm", "-f")]
            self.assertNotIn("pool-err-scala", removed_targets)

    def test_follower_agreement_and_chain_agreement(self):
        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d)
            sites = [FollowerSite("scarab"), FollowerSite("scalus")]
            agr = compare.FollowerAgreement(root, sites)
            for era in util.ERAS[1:]:
                sample = compare.Sample({"tip": {"slot": 10, "hash": h(1)}, "matched": True}, "digest-1")
                agr.record(era, "start", [sample, sample])
                # Two additional mixed-point comparisons (followers judged at different blocks -> notCompared)
                agr.record(era, "mid", [
                    compare.Sample({"tip": {"slot": 11, "hash": h(2)}, "matched": True}, "digest-2"),
                    compare.Sample({"tip": {"slot": 12, "hash": h(3)}, "matched": True}, "digest-3"),
                ])
                agr.record(era, "end", [
                    compare.Sample({"tip": {"slot": 13, "hash": h(4)}, "matched": True}, "digest-4"),
                    compare.Sample({"tip": {"slot": 14, "hash": h(5)}, "matched": True}, "digest-5"),
                ])
            self.assertEqual(compare.agreement_failures(agr.per_era, minimum=1), [])
            self.assertEqual(len(compare.agreement_failures(agr.per_era, minimum=3)), 6)
            agr.record("conway", "diff", [
                compare.Sample({"tip": {"slot": 20, "hash": h(2)}, "matched": True}, "digest-a"),
                compare.Sample({"tip": {"slot": 20, "hash": h(2)}, "matched": True}, "digest-b"),
            ])
            self.assertEqual(len(compare.agreement_failures(agr.per_era, minimum=1)), 1)

        chain_a = FollowerChain(blocks(range(10)), 0)
        chain_b = FollowerChain(blocks(range(8)) + blocks(range(8, 10), fork=1), 0)
        report, failures = e2e_scenario.chain_agreement({"scarab": chain_a, "scalus": chain_b}, k=3)
        self.assertEqual(failures, [])
        self.assertTrue(report["pairs"][0]["agreed"])
        report2, failures2 = e2e_scenario.chain_agreement({"scarab": chain_a, "scalus": chain_b}, k=1)
        self.assertEqual(len(failures2), 1)
        self.assertFalse(report2["pairs"][0]["agreed"])


class SameBlockComparisonTest(unittest.TestCase):
    """Pre-Conway: the follower is compared with the one reference block an attempt reads, a judgment stands once
    made, and a follower that did not answer is asked again (at the next attempt's block)."""
    STATE = {"epoch": 7, "utxo": {}, "rewardUpdate": None, "params": {}, "ppup": {},
             "mir": {"reserves": {}, "treasury": {}, "deltaReserves": 0, "deltaTreasury": 0}}

    def compare(self, states, attempts=1):
        """(sample, the follower's reads by slot) of one pre-Conway comparison: attempt `n` reads the reference at
        slot 123 + n, and `states` maps a slot to what the follower answers there (absent for no answer)."""
        reads, slots = [], iter(range(123, 123 + attempts))
        session = Mock()
        context = Mock(__enter__=Mock(return_value=session), __exit__=Mock(return_value=False))

        def reference(*args):
            slot = next(slots)
            return {"slot": slot, "hash": f"block-{slot}"}, json.loads(json.dumps(self.STATE))

        def state(name, tip, site=SINGLE_FOLLOWER):
            reads.append(tip["slot"])
            answer = states.get(tip["slot"])
            return None if answer is None else json.loads(json.dumps(answer))
        with patch.object(compare, "protocol_parameters", return_value={}), \
                patch.object(compare, "lsq", return_value=context), \
                patch.object(eraview, "reference_pre_conway", side_effect=reference), \
                patch.object(compare, "scala_state", side_effect=state), \
                patch.object(compare.time, "sleep"):
            samples = compare.compare_pre_conway_followers("n", "alonzo", (SINGLE_FOLLOWER,), attempts=attempts)
        self.assertEqual(len(samples), 1)
        return samples[0], reads

    def test_the_follower_is_asked_at_the_block_the_reference_was_read_at(self):
        sample, reads = self.compare({123: self.STATE})
        self.assertEqual(reads, [123])
        self.assertTrue(sample.result["matched"], sample.result)
        self.assertEqual(sample.result["tip"]["slot"], 123)

    def test_a_follower_that_differs_is_a_mismatch(self):
        sample, _ = self.compare({123: dict(self.STATE, epoch=8)})
        self.assertFalse(sample.result["matched"])

    def test_a_judged_follower_is_not_asked_again(self):
        sample, reads = self.compare({123: self.STATE, 124: self.STATE}, attempts=2)
        self.assertEqual(reads, [123], "a judged follower is not asked again")
        self.assertTrue(sample.result["matched"])

    def test_a_follower_that_never_reaches_the_block_has_an_error(self):
        sample, reads = self.compare({}, attempts=2)
        # each attempt asks the follower a few times while it has not reached the block (`awaited_state`)
        self.assertEqual(sorted(set(reads)), [123, 124], "an attempt the follower did not answer is followed by another")
        self.assertEqual(sample, compare.Sample({"error": "no stable comparison within the attempts"}))

    def test_a_difference_is_never_retried_away(self):
        # the follower answers wrongly at the first block; at the next it would answer rightly: the difference stands
        sample, reads = self.compare({123: dict(self.STATE, epoch=8), 124: self.STATE}, attempts=2)
        self.assertFalse(sample.result["matched"], sample.result)
        self.assertEqual(sample.result["tip"]["slot"], 123)
        self.assertEqual(reads, [123])

    def test_a_follower_that_answers_only_at_a_later_block_is_judged_there(self):
        sample, reads = self.compare({124: self.STATE}, attempts=2)
        self.assertEqual(sorted(set(reads)), [123, 124])
        self.assertTrue(sample.result["matched"])
        self.assertEqual(sample.result["tip"]["slot"], 124)


class ConwayComparisonTest(unittest.TestCase):
    """Conway (`compare_followers_detailed`): the reference read through its query bundle and whole UTxO, the
    follower judged against that block as in the earlier eras."""
    NONCES = {k: "00" for k in ("epochNonce", "evolvingNonce", "candidateNonce", "labNonce", "lastEpochBlockNonce",
                                "oCertCounters")}
    VIEW = {"epoch": 9, "dreps": {}, "blocksCurrent": {}, "blocksBefore": {}, "stakeDistrib": {"total": 1, "pools": {}}}
    STATE = {**VIEW, "utxo": {}, "gov": {}, "protocolState": NONCES, "accounts": {}}

    def compare(self, states, attempts=1):
        """((sample, failures), the follower's reads by slot) of one Conway comparison: attempt `n` reads the reference
        at slot 400 + n, and `states` maps a slot to the follower's answer there."""
        reads, slots = [], iter(range(400, 400 + attempts))

        def bundle(name):
            slot = next(slots)
            tip = {"slot": slot, "block": slot // 2, "epoch": 9, "hash": f"block-{slot}"}
            return {"tip": tip, "ls": {}, "utxo": {}, "protocol": self.NONCES, "gov": {}, "committee": {},
                    "drep": {}}, None

        def state(name, tip, site=SINGLE_FOLLOWER):
            reads.append(tip["slot"])
            answer = states.get(tip["slot"])
            return None if answer is None else json.loads(json.dumps(answer))
        with patch.object(compare, "query_bundle", side_effect=bundle), \
                patch.object(compare, "reference_utxo", return_value=({}, [])), \
                patch.object(compare, "utxo_sources_agree", return_value=True), \
                patch.object(compare, "reference_view", side_effect=lambda ls, utxo: json.loads(json.dumps(self.VIEW))), \
                patch.object(compare.govview, "reference_gov", return_value={}), \
                patch.object(compare.govview, "scala_gov", return_value={"prevGovActionIds": []}), \
                patch.object(compare, "scala_state", side_effect=state), \
                patch.object(compare.time, "sleep"):
            samples, failures = compare.compare_followers_detailed("n", (SINGLE_FOLLOWER,), attempts=attempts,
                                                                   scala_wait=1)
        self.assertEqual(len(samples), 1)
        return (samples[0], failures), reads

    def test_the_follower_is_judged_against_the_block_the_bundle_was_read_at(self):
        (sample, failures), reads = self.compare({400: self.STATE})
        self.assertEqual(failures, [])
        self.assertEqual(reads, [400])
        self.assertTrue(sample.result["matched"], sample.result)
        self.assertEqual(sample.result["tip"]["slot"], 400)
        self.assertEqual(sorted(sample.result["scalaOnlyKeys"]), ["accounts"])

    def test_a_difference_is_never_retried_away(self):
        (sample, _), reads = self.compare({400: dict(self.STATE, epoch=8), 401: self.STATE}, attempts=2)
        self.assertFalse(sample.result["matched"], sample.result)
        self.assertEqual(sample.result["differences"][0]["path"], "/epoch")
        self.assertEqual(sample.result["tip"]["slot"], 400)
        self.assertEqual(reads, [400])

    def test_a_follower_that_never_reaches_a_block_has_an_error(self):
        (sample, _), reads = self.compare({}, attempts=2)
        self.assertEqual(reads, [400, 401])
        self.assertEqual(sample.result["error"], "scala node never reached the reference tip")
        self.assertIs(sample.result["reached"], False, "the scenarios stop comparing on this mark, not on the text")
        self.assertEqual(sample.result["tip"]["slot"], 401)

    def test_a_follower_that_answers_only_at_a_later_block_is_judged_there(self):
        (sample, _), _ = self.compare({401: self.STATE}, attempts=2)
        self.assertTrue(sample.result["matched"])
        self.assertEqual(sample.result["tip"]["slot"], 401)


class CompareEraTest(unittest.TestCase):
    def test_compare_era_records_the_follower_with_one_reading_and_then_its_whole_state(self):
        recorded = []
        tally = types.SimpleNamespace(site=SINGLE_FOLLOWER, record=lambda era, label, r: recorded.append(r),
                                      record_whole=lambda era, label, r: recorded.append(("whole", r)))
        whole = []
        with patch.object(compare, "compare_followers_detailed",
                          return_value=([compare.Sample({"matched": True})], None)) as reading, \
                patch.object(compare, "whole_state",
                             side_effect=lambda name, era, site, reselections: whole.append((site, reselections))
                             or {}):
            compare.compare_era("n", "conway", "mid", [tally])
        self.assertEqual(reading.call_count, 1)
        self.assertEqual(reading.call_args.args[1], [SINGLE_FOLLOWER])
        self.assertEqual(recorded, [{"matched": True}, ("whole", {})])
        # the follower's same-point state at its own tip, a tip a fork invalidated sampled again within the bound
        self.assertEqual(whole, [(SINGLE_FOLLOWER, compare.WHOLE_STATE_RESELECTIONS)])

    def test_the_tally_writes_compare_jsonl(self):
        with tempfile.TemporaryDirectory() as d:
            self.assertEqual(compare.Comparisons(pathlib.Path(d)).file, pathlib.Path(d) / "compare.jsonl")

    def test_the_whole_state_is_asked_on_the_followers_socket(self):
        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d)
            with patch.object(compare.util, "data_root", return_value=root):
                self.assertEqual(compare.whole_state("n", "conway"),
                                 {"skipped": "the Scala node has no node-to-client socket"})


class FollowerChainTest(unittest.TestCase):
    """`oracle.devnet.follower_chain`: the follower's final chain, rebuilt from its whole log and checked against the
    final tip the run's stop recorded; a log that is cut or does not end there cannot pass for the chain."""
    CHAIN = blocks(range(10))

    def rebuild(self, log, tip=None):
        from oracle import devnet as oracle_devnet
        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d)
            SINGLE_FOLLOWER.log(root).write_text(log)
            if tip is not None:
                SINGLE_FOLLOWER.final_tip(root).write_text(json.dumps(tip))  # as the run's stop records it
            return oracle_devnet.follower_chain(root)

    def assert_refused(self, log, tip, reason):
        from oracle import finality
        with self.assertRaises(finality.ChainRebuildError) as refused:
            self.rebuild(log, tip)
        self.assertEqual(refused.exception.cause.value, reason, str(refused.exception))

    def test_a_whole_log_that_ends_at_its_final_tip_is_the_chain(self):
        chain = self.rebuild(log_text(self.CHAIN), tip_of(self.CHAIN))
        self.assertEqual([b.hash for b in chain.blocks], [b.hash for b in self.CHAIN])

    def test_a_cut_last_line_is_refused(self):
        lines = log_text(self.CHAIN).split("\n")
        self.assert_refused("\n".join(lines[:-2]) + "\n" + lines[-2][:25], tip_of(self.CHAIN), "partialLine")

    def test_a_log_that_ends_before_its_final_tip_is_refused(self):
        self.assert_refused(log_text(self.CHAIN[:-1]), tip_of(self.CHAIN), "finalTip")

    def test_a_log_without_a_recorded_final_tip_is_refused(self):
        self.assert_refused(log_text(self.CHAIN), None, "noFinalTip")

    def test_a_log_that_is_not_one_chain_is_refused(self):
        broken = blocks([0, 1, 3])  # block 2 is missing
        self.assert_refused(log_text(broken), tip_of(broken), "discontinuous")


class StopFollowersTest(unittest.TestCase):
    """`follower.stop_followers`: the run's own stop, after which the follower's log is whole and its tip known."""
    A, B = {"slot": 5, "hash": "a"}, {"slot": 6, "hash": "b"}
    docker_status = 0

    def stop(self, tips, process, pid=42, resumes=True, on_freeze=None):
        """(the follower's record, problems, signals, docker calls, root) of a stop whose `/tip` readings of the
        follower are `tips` (in order); `on_freeze` runs when the node is frozen."""
        from oracle import devnet as oracle_devnet
        signals, calls, readings = [], [], iter(tips)

        def signal(name, pid_, sig):
            signals.append(sig)
            if sig == "STOP" and on_freeze is not None:
                on_freeze()
            return sig == "STOP" or resumes

        def tip(name, site):
            self.assertIs(site, SINGLE_FOLLOWER)
            return next(readings, None)
        d = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, d, True)
        root = pathlib.Path(d)
        with patch.object(oracle_devnet, "node_pid", return_value=pid), \
                patch.object(oracle_devnet, "signal_node", side_effect=signal), \
                patch.object(oracle_devnet, "follower_tip", side_effect=tip), \
                patch.object(follower, "docker", side_effect=lambda *a, **k: calls.append(a) or done(a, self.docker_status)), \
                patch.object(follower.time, "sleep"):
            report, problems = follower.stop_followers("n", root, {SINGLE_FOLLOWER: process})
        self.assertEqual(list(report), [SINGLE_FOLLOWER])
        self.report = report
        return report[SINGLE_FOLLOWER], problems, signals, calls, root

    def test_the_tip_is_final_once_two_readings_agree_and_is_recorded_once_the_follower_ended(self):
        record, problems, signals, calls, root = self.stop([self.A, self.B, self.B], FakeFollower())
        self.assertEqual(problems, [])
        self.assertEqual(signals, ["STOP", "CONT"])
        self.assertEqual(calls, [("stop", "-t", "30", "n-scala")])
        stopped = {"premature": None, "endedBy": "stop", "endedAt": None, "exit": 143}
        self.assertEqual(record, {**stopped, "finalTip": self.B})
        self.assertEqual(json.loads(SINGLE_FOLLOWER.final_tip(root).read_text()), self.B)
        self.assertEqual(json.loads(SINGLE_FOLLOWER.stop_record(root).read_text()), {**stopped, "finalTip": self.B})
        self.assertEqual(follower.stop_failures(self.report), {})

    def test_a_follower_that_had_ended_is_reported_and_not_stopped(self):
        ended = FakeFollower()
        ended.code = 1
        record, _, _, calls, root = self.stop([self.A, self.A], ended)
        self.assertEqual(record, {"premature": 1, "endedBy": "itself", "endedAt": "before the freeze",
                                  "finalTip": None, "exit": None})
        self.assertEqual(calls, [])
        self.assertFalse(SINGLE_FOLLOWER.final_tip(root).exists())
        self.assertEqual(follower.stop_failures(self.report), {}, "an exit with 1 is the follower's own failure")

    def test_a_follower_that_ends_while_frozen_ended_by_itself_and_is_not_stopped(self):
        ending = FakeFollower()
        record, _, _, calls, root = self.stop([self.A, self.A], ending, on_freeze=lambda: setattr(ending, "code", 0))
        self.assertEqual(record, {"premature": 0, "endedBy": "itself", "endedAt": "while frozen",
                                  "finalTip": None, "exit": None})
        self.assertEqual(calls, [])
        self.assertFalse(SINGLE_FOLLOWER.final_tip(root).exists())
        self.assertEqual(follower.stop_failures(self.report)[SINGLE_FOLLOWER],
                         ["the follower ended by itself with 0 while frozen, before the run asked it to stop"])

    def test_a_stop_command_that_fails_is_a_problem(self):
        self.docker_status = 1
        _, problems, _, _, _ = self.stop([self.A, self.A], FakeFollower())
        self.assertEqual(problems, ["docker stop of the followers returned 1: "])

    def test_an_end_on_the_stop_with_another_status_than_a_sigterms_fails(self):
        for status, more in ((1, ""), (0, ""), (137, " (killed after the stop's limit)")):
            with self.subTest(status=status):
                self.stop([self.A, self.A], FakeFollower(stop_status=status))
                self.assertEqual(follower.stop_failures(self.report), {SINGLE_FOLLOWER: [
                    f"the follower ended with {status} on the run's stop{more}, not 143, the end of a SIGTERM"]})

    def test_a_tip_that_never_settles_is_not_recorded(self):
        moving = [{"slot": n, "hash": str(n)} for n in range(20)]
        record, problems, _, _, root = self.stop(moving, FakeFollower())
        self.assertIsNone(record["finalTip"])
        self.assertFalse(SINGLE_FOLLOWER.final_tip(root).exists())
        self.assertEqual(problems, [])  # a missing tip fails where a recorded one is needed (`follower_chain`)

    def test_without_the_node_to_freeze_the_follower_is_still_stopped_but_no_tip_is_recorded(self):
        record, problems, signals, calls, _ = self.stop([self.A, self.A], FakeFollower(), pid=None)
        self.assertEqual((signals, problems), ([], []))
        self.assertEqual(calls, [("stop", "-t", "30", "n-scala")])
        self.assertIsNone(record["finalTip"])

    def test_a_node_that_cannot_be_continued_is_a_problem(self):
        _, problems, signals, _, _ = self.stop([self.A, self.A], FakeFollower(), resumes=False)
        self.assertEqual(signals, ["STOP", "CONT", "CONT", "CONT"])
        self.assertEqual(problems, ["reference node 1 (pid 42) could not be confirmed continued after SIGSTOP"])


ERA_EPOCHS = [("Byron", 0), ("Shelley", 1), ("Allegra", 2), ("Mary", 3), ("Alonzo", 4), ("Babbage", 5), ("Conway", 6)]
GREEN_TARGET = 7  # the Conway epoch a green mocked run reaches


def green_blocks(fork=0, rival_from=None):
    """(era, epoch, Block) of a chain through every era to Conway epoch `GREEN_TARGET`: two Byron blocks, one in
    each later era's first epoch, three in Conway. From block number `rival_from` on, the hashes are those of the
    rival chain `fork`."""
    plan = [("Byron", 0), ("Byron", 0)] + [(era, epoch) for era, epoch in ERA_EPOCHS[1:]] + \
        [("Conway", 6), ("Conway", GREEN_TARGET), ("Conway", GREEN_TARGET)]
    return [(era, epoch, Block(10 * n, h(n + (1000 * fork if rival_from is not None and n >= rival_from else 0)), n))
            for n, (era, epoch) in enumerate(plan)]


def green_log(chain=None, extra=()):
    """A follower log that is green on its own: every era entered at its epoch, Byron epoch 0 validated, `chain`
    (`green_blocks()` by default) extended, then the events of `extra`, each line complete."""
    events = [{"event": "started"}, {"event": "connected", "intersection": {"origin": True}}]
    previous = None
    for era, epoch, b in chain or green_blocks():
        block = {"slot": b.slot, "blockNo": b.block_no, "hash": b.hash}
        if era != previous:
            events.append({"event": "eraTransition", "from": previous, "to": era, "epoch": epoch, "slot": b.slot,
                           "block": block})
            previous = era
        events.append({"event": "extended", "era": era, "epoch": epoch, "block": block})
        if (era, b.block_no) == ("Byron", 1):
            events.append({"event": "epochValidated", "era": "Byron", "epoch": 0, "headers": 2, "boundary": 1,
                           "signatureVerified": 1, "offSchedule": 0, "transactions": 0})
    return "".join(json.dumps(e) + "\n" for e in [*events, *extra])


def done(command, status=0):
    """The completed `docker` command `command`, with `status`."""
    import subprocess
    return subprocess.CompletedProcess(command, status, "", "")


class FakeFollower:
    """A follower's `follow` process: running until it is waited for after its stop, then ended with `stop_status`
    (143, the end of a SIGTERM, by default). `on_stop` runs when it ends, as what a node logs while it shuts down."""

    def __init__(self, on_stop=None, stop_status=143):
        self.code, self.on_stop, self.stop_status = None, on_stop, stop_status

    def poll(self):
        return self.code

    def terminate(self):
        if self.code is None:
            self.code = -15

    @property
    def returncode(self):
        return self.code

    def wait(self, timeout=None):
        if self.code is None:
            if self.on_stop is not None:
                self.on_stop()
            self.code = self.stop_status
        return self.code


class GreenRunTest(unittest.TestCase):
    """`e2e()` driven through a mocked run that is green unless a test makes it otherwise: the cluster, the
    container and the reference node's freeze are replaced, the follower's log is written by the test."""

    def run_e2e(self, log=None, on_stop=None, exited=None, after_walk=None, oracle=None, stop_status=143,
                plutus_vms=None):
        """(summary, exit status) of one mocked run. `log` is the follower's log text, `after_walk` the events it logs
        once the era walk is over (while the run waits for its target), `exited` the status it ends with then, before
        the run stops it, `on_stop` what it logs while it is stopped (events, or raw text) and `stop_status` the
        status it ends with on the stop. `oracle`, when given, is the (summary, failures) of the db-analyser
        comparison of an `--oracle` run, whose own stop of the follower is replaced too (`self.order` records the
        oracle's steps)."""
        processes = {}
        follower_lids = {}
        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d) / "run"
            site = SINGLE_FOLLOWER

            def start(name, root_, **kwargs):
                site_ = kwargs.get("site", SINGLE_FOLLOWER)
                vm_ = kwargs.get("plutus_vm")
                launch_id = kwargs.get("launch_id")
                if log is not None:
                    text = log[site_.key] if isinstance(log, dict) else log
                else:
                    extra = []
                    if vm_ is not None:
                        extra.append({"event": "plutusVm", "vm": vm_})
                    if vm_ == "scalus":
                        extra.append({"event": "plutusCrypto", "platform": "linux_64"})
                    text = green_log(extra=extra)
                site_.log(root).write_text(text)
                if launch_id is not None:
                    site_.launch_claim(root, launch_id).write_text("claimed\n")
                fol_cid = fake_cid(f"cid-{site_.container(name)}")
                follower_lids[fol_cid] = launch_id
                site_.cid_file(root, launch_id).write_text(fol_cid + "\n")
                processes[site_] = FakeFollower(
                    None if on_stop is None else lambda s=site_: self.append(s.log(root), on_stop),
                    stop_status)
                return processes[site_]

            def up_eras(args, on_nodes_up, on_pools_ready, on_tick, acquire=None):
                if acquire is not None:
                    acquire(args.name, root)
                else:
                    (root / "genesis").mkdir(parents=True)
                (root / "eras.json").write_text(json.dumps({"eras": [{"era": e.lower(), "epoch": n}
                                                                     for e, n in ERA_EPOCHS]}))
                (root / "genesis" / "configuration.yaml").write_text(json.dumps(
                    {f"Test{e}HardForkAtEpoch": n for e, n in ERA_EPOCHS[1:]}))
                (root / "genesis" / "shelley-genesis.json").write_text(json.dumps({"securityParam": 3}))
                on_nodes_up(root)
                on_tick({})
                for s in processes:
                    self.append(s.log(root), after_walk or [])
                    processes[s].code = exited

            def tip(name, site_=SINGLE_FOLLOWER, container=None):
                extended = [json.loads(l) for l in site_.log(root).read_text().splitlines()
                            if l.startswith('{"event": "extended"')]
                return {k: extended[-1]["block"][k] for k in ("slot", "hash")} if extended else None
            args = types.SimpleNamespace(name="n", oracle=oracle is not None, scala_cpus=2, no_load=True,
                                         no_compare=True, keep=False, timeout=60, until_epoch=GREEN_TARGET,
                                         min_comparisons=3, plutus_vms=plutus_vms)
            from oracle import devnet as oracle_devnet
            self.docker, self.order = [], []

            def oracle_stop(name, root_, container=None, ref_container=None):
                self.order.append(("stop", container, ref_container))

            def oracle_run(name, root_, log, ref_container=None, analyser=None):
                self.order.append(("run", site.log(root).read_text().count('"event": "error"'), ref_container))
                return json.loads(json.dumps(oracle[0])), list(oracle[1])
            green_ref_cid = fake_cid("cid-n-ref")

            def e2e_docker(*a, **k):
                self.docker.append(a)
                if a[:1] == ("create",):
                    return subprocess.CompletedProcess(a, 0, green_ref_cid + "\n", "")
                if a[:1] == ("inspect",) and "{{json .}}" in a:
                    cid = a[-1]
                    return subprocess.CompletedProcess(
                        a, 0, docker_inspect_json(cid, kind="devnet", owner="n", launch=follower_lids.get(cid)), ""
                    )
                return done(a)

            self.ref_signals = []

            def fake_pid(name, node, container=None):
                self.ref_signals.append(("pid", container))
                return 42

            def fake_sig(name, pid, sig, container=None):
                self.ref_signals.append((sig, container))
                return True

            with patch.object(e2e_scenario, "data_root", return_value=root), \
                    patch.object(e2e_scenario, "up_eras", side_effect=up_eras), \
                    patch.object(e2e_scenario, "start_follower", side_effect=start), \
                    patch.object(e2e_scenario, "keep_native_evidence", return_value={"kept": [], "notKept": {}}), \
                    patch.object(e2e_scenario, "docker", side_effect=e2e_docker), \
                    patch.object(follower, "docker", create=True,
                                 side_effect=lambda *a, **k: self.docker.append(a) or done(a)), \
                    patch.object(oracle_devnet, "node_pid", side_effect=fake_pid), \
                    patch.object(oracle_devnet, "signal_node", side_effect=fake_sig), \
                    patch.object(oracle_devnet, "follower_tip", side_effect=tip), \
                    patch.object(oracle_devnet, "stop_follower", side_effect=oracle_stop), \
                    patch.object(oracle_devnet, "run", side_effect=oracle_run), \
                    patch.object(e2e_scenario.time, "sleep"), \
                    contextlib.redirect_stdout(io.StringIO()), self.assertRaises(SystemExit) as ended:
                e2e_scenario.e2e(args)
            summary = json.loads((root / "e2e-summary.json").read_text())
        return summary, ended.exception.code

    @staticmethod
    def append(path, events):
        """Append `events` to a log, each a complete line, or `events` as it is when it is text."""
        with path.open("a") as out:
            out.write(events if isinstance(events, str) else "".join(json.dumps(e) + "\n" for e in events))

    # the keys of the summary of a run with no load and no comparisons, pinned so that no change adds one; `incomplete`
    # and `verdict` are the run's incomplete gates and its verdict (#924)
    SINGLE_SUMMARY = {"transitions", "expectedTransitions", "blocksPerEra", "blocksApplied", "lastEpoch",
                      "validationErrors", "fatalErrors", "unparsedOutput", "rollbacks", "reconnects", "followerExit",
                      "ledgerComparison", "blockedThreads", "endedThreads", "stoppedBecause", "cpuStarvationWarnings",
                      "targetConwayEpoch", "failures", "incomplete", "verdict", "passed", "nodes"}

    def test_the_mocked_run_is_green(self):
        summary, code = self.run_e2e()
        self.assertEqual((summary["failures"], summary["passed"], code), ([], True, 0))
        self.assertEqual((summary["verdict"], summary["incomplete"]), ("passed", []))

    def test_an_incomplete_gate_is_not_a_pass(self):
        self.assertEqual(e2e_scenario.run_verdict(False, []), "passed")
        self.assertEqual(e2e_scenario.run_verdict(False, ["node-to-client battery: 1 incomplete rows"]), "incomplete")
        self.assertEqual(e2e_scenario.run_verdict(True, ["node-to-client battery: 1 incomplete rows"]), "failed")

    def test_the_follower_keeps_the_summary_layout(self):
        summary, _ = self.run_e2e()
        self.assertEqual(set(summary), self.SINGLE_SUMMARY)
        for key in ("followers", "crossCheck", "plutusVm", "reachedTarget", "followerStop"):
            self.assertNotIn(key, summary)
        self.assertEqual(summary["followerExit"], None, "the stop the run asked for is no exit of the follower's")
        self.assertIn(("stop", "-t", "30", fake_cid("cid-n-scala")), self.docker)
        self.assertEqual(self.ref_signals, [
            ("pid", fake_cid("cid-n-ref")), ("STOP", fake_cid("cid-n-ref")), ("CONT", fake_cid("cid-n-ref"))
        ])
        self.assertEqual([c for c in self.docker if c[:2] == ("rm", "-f")],
                         [("rm", "-f", fake_cid("cid-n-scala")), ("rm", "-f", fake_cid("cid-n-ref"))])

    def test_a_failed_run_also_keeps_the_references_evidence(self):
        error = {"event": "error", "kind": "LedgerFailure", "message": "late"}
        summary, code = self.run_e2e(on_stop=[error])
        self.assertEqual(code, 1)
        self.assertEqual(set(summary), self.SINGLE_SUMMARY | {"referenceEvidence"})

    def test_an_error_during_the_walk_or_the_wait_fails_the_run(self):
        error = {"event": "error", "kind": "ValidationError", "message": "bad block"}
        with self.subTest(when="during the era walk"):
            summary, code = self.run_e2e(log=green_log(extra=[error]))
            self.assertEqual(code, 1)
            self.assertEqual(summary["failures"], ["follower error: bad block"])
        with self.subTest(when="while the run waits for its target"):
            summary, code = self.run_e2e(after_walk=[error])
            self.assertEqual(code, 1)
            self.assertEqual(summary["failures"], ["1 validation errors: bad block",
                                                   "stopped without reaching Conway epoch 7: error"])

    def test_an_error_logged_after_the_wait_fails_the_run(self):
        # what the follower logs once the wait for the target is over, up to its stop, is judged with the rest
        summary, code = self.run_e2e(on_stop=[{"event": "error", "kind": "LedgerFailure", "message": "late"}])
        self.assertEqual(code, 1)
        self.assertEqual(summary["failures"], ["1 fatal errors: late"])

    def test_an_oracle_run_stops_its_follower_with_the_oracle_and_judges_its_whole_log_first(self):
        oracle = ({"digests": 3, "compared": 3, "results": [{"slot": 1}]}, [])
        summary, code = self.run_e2e(oracle=oracle)
        self.assertEqual((summary["failures"], code), ([], 0))
        self.assertEqual(self.order, [
            ("stop", fake_cid("cid-n-scala"), fake_cid("cid-n-ref")), ("run", 0, fake_cid("cid-n-ref"))
        ])
        self.assertEqual(summary["oracle"], {"digests": 3, "compared": 3})  # the rows stay in oracle-summary.json
        self.assertFalse(any(c[0] == "stop" for c in self.docker), "the oracle's own stop, not the run's")
        # If the original child already exited before stop, oracle_devnet.stop_follower is skipped (no name-based rm)
        summary_exited, code_exited = self.run_e2e(oracle=oracle, exited=1)
        self.assertEqual(code_exited, 1)
        self.assertFalse(any(step[0] == "stop" for step in self.order))
        late = [{"event": "error", "kind": "LedgerFailure", "message": "late"}]
        summary, code = self.run_e2e(oracle=({"digests": 3}, ["oracle: 1 digest differs"]), on_stop=late)
        self.assertEqual(code, 1)
        self.assertEqual(summary["failures"], ["1 fatal errors: late", "oracle: 1 digest differs"])

    def test_an_end_on_the_stop_with_another_status_fails_the_run(self):
        for status, expected in (
                (137, ["the follower ended with 137 on the run's stop (killed after the stop's limit), not 143, the "
                       "end of a SIGTERM"]),
                (1, ["the follower ended with 1 on the run's stop, not 143, the end of a SIGTERM"]),
                (0, ["the follower ended with 0 on the run's stop, not 143, the end of a SIGTERM"])):
            with self.subTest(status=status):
                summary, code = self.run_e2e(stop_status=status)
                self.assertEqual((summary["failures"], code), (expected, 1))

    def test_a_last_line_cut_while_stopping_fails_and_is_still_judged(self):
        cut = json.dumps({"event": "error", "kind": "LedgerFailure", "message": "at the end"})  # no newline
        summary, code = self.run_e2e(on_stop=cut)
        self.assertEqual(code, 1)
        self.assertEqual(summary["failures"][:2], [
            "1 fatal errors: at the end", f"the follower's log ends in a line without its newline: {cut}"])

    def test_dual_follower_e2e_cross_checks_both_vms(self):
        summary, code = self.run_e2e(plutus_vms=["scarab", "scalus"])
        self.assertEqual((summary["failures"], summary["passed"], code), ([], True, 0))
        self.assertEqual(set(summary["followers"]), {"scarab", "scalus"})
        self.assertEqual(summary["followers"]["scarab"]["plutusVm"], ["scarab"])
        self.assertEqual(summary["followers"]["scarab"]["plutusCryptoEvents"], 0)
        self.assertEqual(summary["followers"]["scalus"]["plutusVm"], ["scalus"])
        self.assertEqual(summary["followers"]["scalus"]["plutusCryptoEvents"], 1)
        self.assertTrue(summary["crossCheck"]["finalChain"]["pairs"][0]["agreed"])

    def test_scalus_follower_without_plutus_crypto_event_fails(self):
        summary, code = self.run_e2e(
            log=green_log(extra=[{"event": "plutusVm", "vm": "scalus"}]),
            plutus_vms=["scalus"],
        )
        self.assertEqual(code, 1)
        self.assertIn("the scalus follower logged no plutusCrypto verification event at start-up",
                      summary["failures"])

    def test_oracle_refuses_multiple_followers(self):
        args = types.SimpleNamespace(name="n", oracle=True, scala_cpus=2, no_load=True,
                                     no_compare=True, keep=False, timeout=60, until_epoch=GREEN_TARGET,
                                     min_comparisons=3, plutus_vms=["scarab", "scalus"])
        with self.assertRaises(SystemExit) as ended:
            e2e_scenario.e2e(args)
        self.assertIn("--oracle takes one follower", str(ended.exception))

    def test_a_follower_that_ended_before_the_stop_is_a_premature_exit(self):
        summary, code = self.run_e2e(exited=1)
        self.assertEqual(code, 1)
        self.assertEqual(summary["failures"], ["the follower exited with 1",
                                               "stopped without reaching Conway epoch 7: follower exited"])
        self.assertEqual(summary["followerExit"], 1)
        self.assertNotIn(("stop", "-t", "30", "n-scala"), self.docker, "an ended follower is not stopped")


if __name__ == "__main__":
    unittest.main()
