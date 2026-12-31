# SPDX-License-Identifier: Apache-2.0
"""The builds of the reference images, and an `e2e` whose pools run another image's node, without a devnet."""
import contextlib
import fcntl
import io
import os
import pathlib
import shutil
import sys
import tempfile
import threading
import unittest
from types import SimpleNamespace
from unittest import mock

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))
import prepare_reference_image  # noqa: E402
from devnet import cluster, nodebuilds, ntceras, ntcqueries, ntcversions  # noqa: E402
from devnet.nodebuilds import NodeBuild, NodeRelease  # noqa: E402
from devnet.scenarios import e2e, pool, relay  # noqa: E402
from devnet.util import FollowerSite  # noqa: E402


def version(revision, text="cardano-node 11.2.4 - linux-x86_64 - ghc-9.6"):
    return f"{text}\ngit rev {revision}\n"


NODE_11_1 = version("938cba990357ae7c4b7f95c8f75dd9d31174bbeb", "cardano-node 11.1.3 - linux-x86_64 - ghc-9.6")
NODE_11_2 = version("206291115de9cc2c6661827e60748468062f421b")
NODE_12_0 = version("3d11801b2dbec354dfcd66943981f553a6b0093b", "cardano-node 12.0.1 - linux-x86_64 - ghc-9.6") + "software tag 0x000c0110 - 786704\n"


class BuildOfTest(unittest.TestCase):
    def test_the_revision_decides_not_the_version_text(self):
        self.assertIs(nodebuilds.release_of(NODE_11_2.replace("11.2.4", "11.1.3")), NodeRelease.V11_2_4)
        self.assertEqual([nodebuilds.release_of(out).build for out in (NODE_11_1, NODE_11_2, NODE_12_0)], list(NodeBuild))

    def test_an_unknown_node_is_refused(self):
        for out in (version("0" * 40), "cardano-node 11.2.4", "", version("206291115de9")):
            with self.subTest(out=out), self.assertRaises(nodebuilds.UnknownBuild):
                nodebuilds.release_of(out)

    def test_every_prepared_release_has_its_build(self):
        self.assertEqual({r.version for r in NodeRelease}, set(prepare_reference_image.RELEASES))
        self.assertEqual({r.version.rpartition(".")[0]: r.build.value for r in NodeRelease},
                         {b.value: b.value for b in NodeBuild})


class EraQueriesTest(unittest.TestCase):
    def test_the_table_agrees_with_what_the_other_scenarios_ask(self):
        for build, asked in nodebuilds.ERA_QUERIES.items():
            with self.subTest(build=build):
                self.assertEqual(asked.drops_retired, ntcqueries.drops_retired(build.value))
                self.assertEqual(asked.offers_legacy, ntcqueries.LEGACY_VERSION in ntcversions.versions_of(build.value))

    def options(self, **build):
        """What the battery gives `same_point` for a reference node of the build."""
        with tempfile.TemporaryDirectory() as d:
            seen = {}

            def rounds(*_args, **options):
                seen.update(options)
                raise ntcqueries.Incomparable("enough")
            battery = ntceras.EraBattery("n", pathlib.Path(d), [FollowerSite()], threading.Event(), rounds=rounds, **build)
            battery.request("alonzo")
            battery.step(battery.requests.get_nowait())
            return seen, battery.report(FollowerSite())

    def test_a_cluster_of_11_1_is_asked_everything_as_before(self):
        for build in ({}, {"build": NodeBuild.RELEASE_11_1}):
            options, report = self.options(**build)
            self.assertEqual(options, {"legacy": ntcqueries.legacy_battery, "retired": False})
            self.assertEqual((report["build"], report["notAsked"]), ("11.1", {}))
            self.assertNotIn("NOT ASKED", ntceras.table(report))

    def test_the_rows_11_2_is_not_asked_are_in_the_report(self):
        options, report = self.options(build=NodeBuild.RELEASE_11_2)
        self.assertEqual(options, {"legacy": None, "retired": True})
        rows = ["GetCurrentPParams@v20", "GetGenesisConfig@v20", "GetCBOR/GetCurrentPParams@v20",
                "GetCBOR/GetGenesisConfig@v20"]
        self.assertEqual(report["notAsked"], {era: rows for era in ntceras.ERA_NAMES.values()})
        self.assertIn(f"NOT ASKED of a 11.2 node, which does not offer their version: {sorted(rows)}",
                      ntceras.table(report))


class E2eImagesTest(unittest.TestCase):
    IMAGES = {"own": NODE_11_1, "ref:11.2": NODE_11_2, "ref:12.0": NODE_12_0}

    def started(self, reference_build, node_image, oracle=False):
        """The images and builds `e2e` starts its run with, or its refusal."""
        def docker(*args, **_):
            return SimpleNamespace(stdout=self.IMAGES[args[args.index("--entrypoint") + 2]])
        with tempfile.TemporaryDirectory() as d, mock.patch.object(nodebuilds, "docker", docker), \
                mock.patch.object(e2e, "REFERENCE_IMAGE", "own"), mock.patch.object(cluster, "REFERENCE_IMAGE", "own"), \
                mock.patch.object(e2e, "data_root", lambda _name: pathlib.Path(d) / "run"), \
                mock.patch.object(e2e, "_run_e2e") as run:
            e2e.e2e(SimpleNamespace(name="n", oracle=oracle, reference_build=reference_build, node_image=node_image))
            return run.call_args.kwargs["images"], run.call_args.kwargs["builds"]

    def test_the_pools_run_what_the_images_hold(self):
        old, new = NodeBuild.RELEASE_11_1, NodeBuild.RELEASE_11_2
        self.assertEqual(self.started(None, None), ({}, {1: old, 2: old, 3: old}))
        self.assertEqual(self.started("11.2", ["ref:11.2"]), ({n: "ref:11.2" for n in (1, 2, 3)},
                                                              {1: new, 2: new, 3: new}))
        self.assertEqual(self.started("11.1", ["2=ref:11.2"]), ({2: "ref:11.2"}, {1: old, 2: new, 3: old}))

    def test_the_scala_node_mirrors_the_node_it_is_compared_with(self):
        for build, images in ((None, ["ref:11.2"]), ("11.2", None), ("11.2", ["2=ref:11.2"])):
            with self.subTest(build=build, images=images), self.assertRaisesRegex(SystemExit, "pool 1 runs"):
                self.started(build, images)

    def test_a_12_0_image_is_refused_on_any_pool(self):
        for build, images in (("12.0", ["ref:12.0"]), (None, ["3=ref:12.0"])):
            with self.subTest(images=images), self.assertRaisesRegex(SystemExit, "does not run a cardano-node of 12.0"):
                self.started(build, images)

    def test_the_oracle_is_refused_for_another_build_or_node(self):
        for build, images in (("11.2", ["ref:11.2"]), ("11.2", None), (None, ["1=ref:11.2"])):
            with self.subTest(build=build, images=images), self.assertRaisesRegex(SystemExit, "cannot judge a run"):
                self.started(build, images, oracle=True)
        self.assertEqual(self.started(None, ["2=ref:11.2"], oracle=True)[0], {2: "ref:11.2"})


class PoolSplitTest(unittest.TestCase):
    """`pool` starts in Conway with stake in its genesis, on which 11.1 and 11.2 pay different rewards."""
    OUTPUT = {pool.REFERENCE_IMAGE: NODE_11_1, "eleven-two": NODE_11_2, "twelve": NODE_12_0,
              "other": version("0" * 40)}

    def start(self, *node_image):
        """The images `pool` asked for their version, up to where it claims its run directory (or refuses)."""
        asked = []

        def docker(*argv, **_):
            asked.append(argv[-2])
            return SimpleNamespace(stdout=self.OUTPUT[argv[-2]])

        class Claimed(Exception):
            pass
        with tempfile.TemporaryDirectory() as d, mock.patch.object(nodebuilds, "docker", docker), \
                mock.patch.object(pool, "data_root", lambda name: pathlib.Path(d) / name), \
                mock.patch.object(pool, "claim_run_dir", side_effect=Claimed):
            with self.assertRaises(Claimed):
                pool.pool(SimpleNamespace(name="t", pool=1, node_image=list(node_image) or None))
        return asked

    def test_11_1_and_11_2_are_refused_before_anything_starts(self):
        for images in (["2=eleven-two"], ["3=eleven-two"]):
            with self.subTest(images=images), self.assertRaisesRegex(SystemExit, "disagree on this cluster's genesis"):
                self.start(*images)

    def test_a_cluster_of_one_release_starts_without_being_asked(self):
        self.assertEqual(self.start(), [])
        self.assertEqual(self.start("eleven-two"), [])

    def test_the_scala_nodes_own_pool_is_not_counted(self):
        self.assertEqual(self.start("2=eleven-two", "3=eleven-two"), [])

    def test_other_mixes_start_as_before(self):
        for images in (["2=twelve"], ["2=eleven-two", "3=twelve"], ["2=other"]):
            with self.subTest(images=images):
                self.assertEqual(len(self.start(*images)), 2)


class RelayImageTest(unittest.TestCase):
    """`relay --node-image`: the cluster's pools, and the Haskell relay behind the Scala node, on another image."""

    def node_of(self, *node_image):
        """The command that starts the Haskell relay."""
        started = []
        args = SimpleNamespace(name="t", relay_mode="InitiatorAndResponder", node_image=list(node_image) or None)
        with mock.patch.object(relay, "in_ref"), mock.patch.object(relay, "put_file"), \
                mock.patch.object(relay, "read_json", return_value={}), \
                mock.patch.object(relay, "docker", lambda *argv, **_: started.append(argv[-1])):
            relay.start_haskell_relay(args)
        return started[0]

    def test_the_haskell_relay_runs_pool_1s_node(self):
        self.assertIn("&& /opt/reference/bin/cardano-node run ", self.node_of())
        self.assertIn("&& /opt/node-bin/1/cardano-node run ", self.node_of("eleven-two"))
        self.assertIn("&& /opt/reference/bin/cardano-node run ", self.node_of("2=eleven-two"))

    def test_pools_of_11_1_and_11_2_are_refused_before_anything_starts(self):
        output = {relay.REFERENCE_IMAGE: NODE_11_1, "eleven-two": NODE_11_2}
        with mock.patch.object(nodebuilds, "docker", lambda *argv, **_: SimpleNamespace(stdout=output[argv[-2]])), \
                mock.patch.object(relay, "up") as up, self.assertRaisesRegex(SystemExit, "genesis stake"):
            relay.relay(SimpleNamespace(name="t", node_image=["2=eleven-two"]))
        up.assert_not_called()


    def test_a_relay_whose_cluster_does_not_start_leaves_no_binaries(self):
        """`up` copies the binaries, then fails before the Scala node's start has a token."""
        with tempfile.TemporaryDirectory() as t:
            root = pathlib.Path(t)

            def up(*_, **__):
                (root / "node-bin" / "1").mkdir(parents=True)
                raise SystemExit("no block within 120 s")
            with mock.patch.object(relay, "data_root", return_value=root), mock.patch.object(relay, "up", up), \
                    mock.patch.object(nodebuilds, "refuse_split"), \
                    mock.patch.object(relay, "remove_by_cid_or_launch", return_value=(True, None)), \
                    mock.patch.object(relay, "owns_run_dir", return_value=True), \
                    mock.patch.object(relay, "teardown_lock", lambda *_: contextlib.nullcontext()), \
                    mock.patch.object(relay, "safe_rmtree_subdir", lambda path, **_: shutil.rmtree(path) or []), \
                    contextlib.redirect_stdout(io.StringIO()), self.assertRaises(SystemExit):
                relay.relay(SimpleNamespace(name="t", node_image=["eleven-two"], keep=False))
            self.assertEqual([p.name for p in root.iterdir()], ["relay-summary.json"])


class HeldLockTest(unittest.TestCase):
    """`e2e` holds the lock of its devnet name for its whole run, so the copies are made under that descriptor."""

    @contextlib.contextmanager
    def held(self, root):
        path = e2e.e2e_lock_file(root)
        lock = os.open(path, os.O_CREAT | os.O_RDWR, 0o600)
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            yield lock
        finally:
            os.close(lock)

    def test_the_images_are_copied_under_the_lock_the_caller_holds(self):
        passed = []

        def docker(*args, **options):
            if args[0] == "cp":
                pathlib.Path(args[2]).write_bytes(b"node")
            passed.extend(options.get("pass_fds", ()))
            return SimpleNamespace(stdout="", stderr="", returncode=0)
        with tempfile.TemporaryDirectory() as d, mock.patch.object(cluster, "docker", docker):
            root = pathlib.Path(d) / "run"
            root.mkdir()
            with self.held(root) as lock:
                target = cluster.install_node_images("n", root, {1: "ref:11.2"}, held_lock=lock)
                self.assertTrue((target / "1" / "cardano-node").exists())
                self.assertIn(lock, passed)
                with self.assertRaisesRegex(SystemExit, "already owns"):
                    cluster.install_node_images("n", root, {2: "ref:11.2"})


if __name__ == "__main__":
    unittest.main()
