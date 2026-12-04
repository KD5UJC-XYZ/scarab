# SPDX-License-Identifier: Apache-2.0
"""The newcomer devnet's Compose file as published, and what its end-to-end check reads (`devnet_compose_check`)."""
import contextlib
import io
import json
import os
from pathlib import Path
import re
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import devnet_compose_check as c  # noqa: E402


class ComposeFileCase(unittest.TestCase):
    """The file runs as it is published: `docker compose -f oci://... up` asks about every variable it interpolates,
    and the images are pinned."""

    text = c.COMPOSE.read_text()

    def test_it_interpolates_nothing(self):
        # `$$` is a literal `$`; any other `$` is a variable, also inside a config's content
        self.assertNotIn("$", self.text.replace("$$", ""))

    def test_every_image_is_pinned_by_digest(self):
        images = re.findall(r"^\s+image:\s*(\S+)\s*$", self.text, re.MULTILINE)
        self.assertEqual(len(images), 3)
        for image in images:
            with self.subTest(image=image):
                self.assertRegex(image, r"^[a-z0-9./-]+@sha256:[0-9a-f]{64}$")

    def test_it_mounts_no_host_path(self):
        mounts = re.findall(r"^\s+-\s+(\S+):/devnet\s*$", self.text, re.MULTILINE)
        self.assertEqual(mounts, ["devnet", "devnet", "devnet"])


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
        self.assertEqual(c.said(log), ["made a new devnet", "the node is running: left"])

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


class UsageCase(unittest.TestCase):
    def test_usage_errors_exit_2(self):
        for argv in (["--build", "--image", "x"], ["--blocks", "0"], ["--port", "70000"]):
            with self.subTest(argv=argv), contextlib.redirect_stderr(io.StringIO()):
                with self.assertRaises(SystemExit) as raised:
                    c.main(argv)
                self.assertEqual(raised.exception.code, 2)

    def test_help(self):
        with contextlib.redirect_stdout(io.StringIO()) as out, self.assertRaises(SystemExit) as raised:
            c.main(["--help"])
        self.assertEqual(raised.exception.code, 0)
        self.assertIn("--first-block-timeout", out.getvalue())


if __name__ == "__main__":
    unittest.main()
