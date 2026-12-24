# SPDX-License-Identifier: Apache-2.0
"""The newcomer devnet's Compose file as published, and what its end-to-end check reads (`devnet_compose_check`)."""
import argparse
import contextlib
import io
import itertools
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import devnet_compose_check as c  # noqa: E402
from devnet import util  # noqa: E402


class ComposeFileCase(unittest.TestCase):
    """Each file runs as it is published: `docker compose -f oci://... up` asks about every variable it interpolates,
    and the images are pinned. The cluster file stands alone: it is published as an artifact of its own."""

    texts = {name: f.path.read_text() for name, f in c.FILES.items()}
    services = {"single": 3, "cluster": 5}  # the services that run an image

    def test_they_interpolate_nothing(self):
        for name, text in self.texts.items():
            with self.subTest(file=name):
                # `$$` is a literal `$`; any other `$` is a variable, also inside a config's content
                self.assertNotIn("$", text.replace("$$", ""))

    def test_every_image_is_pinned_by_digest(self):
        for name, text in self.texts.items():
            images = re.findall(r"^\s+image:\s*(\S+)\s*$", text, re.MULTILINE)
            self.assertEqual(len(images), self.services[name])
            for image in images:
                with self.subTest(file=name, image=image):
                    self.assertRegex(image, r"^[a-z0-9./-]+@sha256:[0-9a-f]{64}$")

    def test_the_files_pin_the_same_images(self):
        pins = {name: sorted(set(re.findall(r"^\s+image:\s*(\S+)\s*$", text, re.MULTILINE)))
                for name, text in self.texts.items()}
        self.assertEqual(pins["single"], pins["cluster"])

    def test_every_service_mounts_the_volume_and_nothing_else(self):
        for name, text in self.texts.items():
            # the items of each service's `volumes:` block, in any form (the check resolves the files with Compose too)
            lines = text.splitlines()
            mounts = []
            for i, line in enumerate(lines):
                if line == "    volumes:":
                    mounts += [item.strip() for item in itertools.takewhile(lambda l: l.startswith("      "),
                                                                            lines[i + 1:])]
            with self.subTest(file=name):
                self.assertEqual(mounts, ["- devnet:/devnet"] * self.services[name])
                self.assertNotIn("volumes_from", text)

    def test_the_specification_files_differ_only_where_the_modes_do(self):
        # the Alonzo, Conway and Dijkstra specifications and the node configuration are the same in both files
        def config(text, key):
            return re.search(rf"  {re.escape(key)}:\n    content: \|\n((?:      .*\n)+)", text).group(1)
        for key in ("alonzo.json", "conway.json", "dijkstra.json", "configuration.json"):
            with self.subTest(config=key):
                self.assertEqual(config(self.texts["single"], key), config(self.texts["cluster"], key))
        shelley = {name: json.loads("\n".join(line[6:] for line in config(text, "shelley.json").splitlines()))
                   for name, text in self.texts.items()}
        differing = {k for k in shelley["single"] if shelley["single"][k] != shelley["cluster"].get(k)}
        self.assertEqual(differing, {"activeSlotsCoeff", "securityParam"})
        for name, spec in shelley.items():
            with self.subTest(file=name):
                # k = epoch length * f / 10, cardano-testnet's rule
                self.assertEqual(spec["securityParam"], spec["epochLength"] * spec["activeSlotsCoeff"] / 10)

    def test_resolved_mounts_other_than_the_volume_are_found(self):
        model = {"services": {
            "a": {"volumes": [{"type": "volume", "source": "devnet", "target": "/devnet"}]},
            "b": {"volumes": [{"type": "bind", "source": "/srv/fixtures", "target": "/fixtures"},
                              {"type": "volume", "source": "other", "target": "/o"}]},
            "c": {"volumes_from": ["a"]}}}
        self.assertEqual(c.host_mounts(model), ["b: bind /srv/fixtures:/fixtures", "b: volume other:/o",
                                                "c: volumes_from ['a']"])
        self.assertEqual(c.host_mounts({"services": {"a": model["services"]["a"]}}), [])

    def test_the_volume_is_named_in_the_file(self):
        for name, text in self.texts.items():
            with self.subTest(file=name):
                self.assertRegex(text, r"\nvolumes:\n  devnet: \{\}\n")


class OverrideCase(unittest.TestCase):
    def test_the_port_alone(self):
        self.assertEqual(c.override(13001, None),
                         'services:\n  scarab:\n    ports: !override\n      - "127.0.0.1:13001:3001"\n')

    def test_an_image_is_named_and_never_pulled(self):
        text = c.override(13002, "scarab-devnet-check:x")
        self.assertIn('    image: "scarab-devnet-check:x"\n    pull_policy: never\n', text)
        self.assertTrue(text.endswith('      - "127.0.0.1:13002:3001"\n'))


class ReadingCase(unittest.TestCase):
    def test_containers_one_object_per_line_or_one_array(self):
        rows = [{"Service": "genesis", "State": "exited", "ExitCode": 0},
                {"Service": "scarab", "State": "running", "ExitCode": 0}]
        for text in ("\n".join(json.dumps(r) for r in rows) + "\n", json.dumps(rows), ""):
            with self.subTest(text=text[:20]):
                got = c.containers(text)
                self.assertEqual(got, {r["Service"]: r for r in rows} if text else {})

    def test_ended_only_once_exited(self):
        self.assertEqual(c.ended({"State": "exited", "ExitCode": 143}), 143)
        self.assertIsNone(c.ended({"State": "running", "ExitCode": 0}))
        self.assertIsNone(c.ended(None))

    def test_said_keeps_the_genesis_service_lines_in_order(self):
        log = "scarab-devnet: made a new devnet\n\nScarab devnet ...\nscarab-devnet: the node is running: left\n"
        self.assertEqual(c.said(log, "scarab-devnet: "), ["made a new devnet", "the node is running: left"])
        cluster = "scarab-devnet-cluster: made a new devnet\n  x scarab-devnet: not at the start\n"
        self.assertEqual(c.said(cluster, "scarab-devnet-cluster: "), ["made a new devnet"])
        self.assertEqual(c.said(cluster, "scarab-devnet: "), [])

    def test_issuers_of_a_protocol_state(self):
        state = json.dumps({"lastSlot": 9, "oCertCounters": {"aa": 0, "bb": 1}})
        self.assertEqual(c.issuers(state), {"aa", "bb"})
        for answer in ("{}", "[]", "oops", json.dumps({"oCertCounters": []})):
            with self.subTest(answer=answer):
                self.assertEqual(c.issuers(answer), set())

    def test_events_skip_lines_that_are_not_json_objects(self):
        log = '{"event":"forged","slot":0}\nnot json\n[1]\n{"event":"adopted"}\n{"event":"forged","slot":1}\n'
        self.assertEqual([e["slot"] for e in c.events(log, "forged")], [0, 1])

    def test_block_of_a_tip(self):
        self.assertEqual(c.block('{"block": 7, "era": "Conway"}'), 7)
        for answer in ('{"era": "Conway"}', '{"block": true}', '{"block": "7"}', "[]", "oops"):
            with self.subTest(answer=answer):
                self.assertIsNone(c.block(answer))

    def test_lovelace_and_payment(self):
        utxo = json.dumps({"a#0": {"address": "addr1", "value": {"lovelace": 5_000_000}},
                           "a#1": {"address": "addr2", "value": {"lovelace": 7}}})
        self.assertEqual(c.lovelace(utxo), 5_000_007)
        self.assertTrue(c.pays(utxo, "addr1"))
        self.assertFalse(c.pays(utxo, "addr2"))
        self.assertFalse(c.pays("{}", "addr1"))


class WaitCase(unittest.TestCase):
    def test_the_first_true_value_and_a_failure_naming_what_was_awaited(self):
        now = [0.0]
        answers = iter([None, 0, 5])
        self.assertEqual(c.wait_for("x", lambda: next(answers), timeout=10, clock=lambda: now[0],
                                    pause=lambda s: now.__setitem__(0, now[0] + s)), 5)
        now[0] = 0.0
        with self.assertRaisesRegex(c.Failed, "the tip: not within 3 s"):
            c.wait_for("the tip", lambda: None, timeout=3, clock=lambda: now[0],
                       pause=lambda s: now.__setitem__(0, now[0] + s))

    def test_a_true_value_that_came_after_the_time_is_a_failure(self):
        now = [0.0]

        def slow():
            now[0] += 30
            return 1
        with self.assertRaisesRegex(c.Failed, "not within 1 s"):
            c.wait_for("x", slow, timeout=1, clock=lambda: now[0], pause=lambda s: None)


class FakeDevnet:
    """A `Devnet` that records the Compose commands it is given."""

    def __init__(self):
        self.calls = []

    def compose(self, *args, **options):
        self.calls.append(args[0])
        return subprocess.CompletedProcess(args, 0, stdout="a log\n", stderr="")


class TeardownCase(unittest.TestCase):
    def test_the_project_is_removed_even_when_the_logs_cannot_be_saved(self):
        devnet = FakeDevnet()
        with tempfile.TemporaryDirectory() as d, mock.patch.object(c, "remains", return_value=[]):
            where = Path(d) / "a-file"
            where.write_text("")
            problems = c.teardown(devnet, "p", where, {})
        self.assertIn("down", devnet.calls)
        self.assertEqual(len(problems), 1)
        self.assertIn("the logs were not saved", problems[0])

    def test_a_listing_docker_did_not_give_is_no_proof_of_removal(self):
        failed = subprocess.CompletedProcess([], 1, stdout="", stderr="cannot connect")
        summary = {}
        with mock.patch.object(c.subprocess, "run", return_value=failed):
            problems = c.teardown(FakeDevnet(), "p", None, summary)
        self.assertEqual(len(problems), 1)
        self.assertIn("not confirmed", problems[0])
        self.assertNotIn("teardown", summary)

    def test_a_down_that_fails_removes_the_project_by_its_label(self):
        class Failing(FakeDevnet):
            def compose(self, *args, **options):
                self.calls.append(args[0])
                return subprocess.CompletedProcess(args, 1 if args[0] == "down" else 0, stdout="", stderr="no registry")
        with mock.patch.object(c, "forget") as forgotten, mock.patch.object(c, "remains", return_value=[]):
            problems = c.teardown(Failing(), "p", None, {})
        forgotten.assert_called_once_with("p")
        self.assertEqual(len(problems), 1)
        self.assertIn("down exited with 1", problems[0])

    def test_what_is_left_is_a_problem(self):
        with mock.patch.object(c, "remains", return_value=["abc"]):
            problems = c.teardown(FakeDevnet(), "p", None, {})
        self.assertEqual(problems, ["left after down: ['abc']"])


class NewestCase(unittest.TestCase):
    def test_exactly_one_file_written_since(self):
        with tempfile.TemporaryDirectory() as d:
            old, new = Path(d) / "old.jar", Path(d) / "new.jar"
            old.write_text("o")
            new.write_text("n")
            os.utime(old, (100, 100))
            os.utime(new, (300, 300))
            self.assertEqual(c.newest([old, new], 200), new)
            with self.assertRaisesRegex(c.Failed, "found \\[\\]"):
                c.newest([old, new], 400)
            with self.assertRaises(c.Failed):
                c.newest([old, new], 0)


class PublishedCase(unittest.TestCase):
    """`--oci`: a published artifact, by digest, in place of a file of the checkout."""

    ref = "oci://ghcr.io/kd5ujc-xyz/scarab-devnet@sha256:" + "ab" * 32

    def test_sources_by_file(self):
        self.assertEqual(c.sources([f"cluster={self.ref}"]), {"cluster": self.ref})
        self.assertEqual(c.sources(None), {})

    def test_a_tag_another_file_or_a_repeat_is_refused(self):
        for values in (["single=oci://ghcr.io/kd5ujc-xyz/scarab-devnet:alpha"], [f"other={self.ref}"],
                       [f"single={self.ref}", f"single={self.ref}"], [self.ref]):
            with self.subTest(values=values), self.assertRaises(ValueError):
                c.sources(values)

    def test_an_image_of_the_run_or_a_file_choice_with_a_published_artifact_is_refused(self):
        for extra in (["--build"], ["--image", "scarab:local"], ["--file", "cluster"]):
            with self.subTest(extra=extra), contextlib.redirect_stderr(io.StringIO()):
                with self.assertRaises(SystemExit) as raised:
                    c.main(["--oci", f"single={self.ref}", *extra])
                self.assertEqual(raised.exception.code, 2)

    def test_informational_lines_are_no_warning(self):
        stderr = ('time="x" level=info msg="fetch failed after status: 500 Internal Server Error"\n'
                  'WARN[0000] a real warning\n')
        self.assertEqual(c.warnings(stderr), "WARN[0000] a real warning")
        self.assertEqual(c.warnings('time="x" level=info msg="y"\n\n'), "")


class CacheCase(unittest.TestCase):
    def test_a_refused_dependency_cache_is_a_failure_of_the_run_with_its_summary(self):
        with tempfile.TemporaryDirectory() as logs, contextlib.redirect_stdout(io.StringIO()), \
                mock.patch.object(util, "build_refusal", return_value="no usable cache"), \
                mock.patch.object(c.signal, "signal"):
            args = argparse.Namespace(project="p", build=True, keep_image=False, image=None, logs=Path(logs))
            self.assertEqual(c.owned(args, []), 1)
            summary = json.loads((Path(logs) / "summary.json").read_text())
        self.assertFalse(summary["passed"])
        self.assertIn("no usable cache", summary["failures"][0])


class UsageCase(unittest.TestCase):
    def test_usage_errors_exit_2(self):
        for argv in (["--build", "--image", "x"], ["--blocks", "0"], ["--port", "70000"]):
            with self.subTest(argv=argv), contextlib.redirect_stderr(io.StringIO()):
                with self.assertRaises(SystemExit) as raised:
                    c.main(argv)
                self.assertEqual(raised.exception.code, 2)

    def test_a_name_compose_would_not_take_as_given_is_refused(self):
        for project in ("", "Scarab", "-x", "a b"):
            with self.subTest(project=project), contextlib.redirect_stderr(io.StringIO()):
                with self.assertRaises(SystemExit) as raised:
                    c.main(["--project", project])
                self.assertEqual(raised.exception.code, 2)

    def test_logs_that_are_a_file_are_refused(self):
        with tempfile.NamedTemporaryFile() as f, contextlib.redirect_stderr(io.StringIO()):
            with self.assertRaises(SystemExit) as raised:
                c.main(["--logs", f.name])
            self.assertEqual(raised.exception.code, 2)

    def test_a_project_another_check_holds_is_refused(self):
        project = f"held-{os.getpid()}"
        path = Path(tempfile.gettempdir()) / f"scarab-devnet-check-{project}-single.lock"
        with path.open("w") as held, mock.patch.object(c, "remains") as listed, \
                contextlib.redirect_stderr(io.StringIO()) as err:
            c.fcntl.flock(held, c.fcntl.LOCK_EX | c.fcntl.LOCK_NB)
            try:
                self.assertEqual(c.main(["--project", project]), 2)
            finally:
                path.unlink(missing_ok=True)
        listed.assert_not_called()
        self.assertIn("another check runs", err.getvalue())

    def test_a_volume_of_the_projects_name_that_compose_did_not_make_is_the_projects(self):
        listings = iter(["", "", "", "x_devnet\nscarab-devnet_devnet\n"])
        with mock.patch.object(c, "run", side_effect=lambda *a, **k: subprocess.CompletedProcess(a, 0, next(listings))):
            self.assertEqual(c.remains("x"), ["x_devnet"])

    def test_a_free_port(self):
        self.assertTrue(0 < c.free_port() < 65536)

    def test_a_project_that_has_containers_or_volumes_is_refused_before_anything_runs(self):
        with mock.patch.object(c, "remains", return_value=["abc"]), mock.patch.object(c, "check") as checked, \
                mock.patch.object(c, "teardown") as removed, contextlib.redirect_stderr(io.StringIO()) as err:
            self.assertEqual(c.main(["--project", "scarab-devnet"]), 2)
        checked.assert_not_called()
        removed.assert_not_called()
        self.assertIn("already has containers or volumes", err.getvalue())

    def test_help(self):
        with contextlib.redirect_stdout(io.StringIO()) as out, self.assertRaises(SystemExit) as raised:
            c.main(["--help"])
        self.assertEqual(raised.exception.code, 0)
        self.assertIn("--first-block-timeout", out.getvalue())


if __name__ == "__main__":
    unittest.main()
