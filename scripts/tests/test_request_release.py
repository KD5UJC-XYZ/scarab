# SPDX-License-Identifier: Apache-2.0
"""A merge into a release branch asks for one release: of the proposal it brought, at the reviewed proposal's version and channel."""
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import check_ci_parity
from publication_common import PublicationError
from publication_policy import CHANNELS
import request_release

CUT, MAIN, OTHER, SOURCE = "a" * 40, "b" * 40, "c" * 40, "d" * 40
WORKFLOWS = Path(__file__).resolve().parents[2] / ".github" / "workflows"


class GitHub:
    def __init__(self, tip=CUT, tags=()):
        self.refs = {"/git/ref/heads/release/alpha": tip, "/git/ref/heads/main": MAIN,
                     **{"/git/ref/tags/" + tag: at for tag, at in dict(tags).items()}}
        self.sent = []

    def optional(self, path):
        return {"object": {"sha": self.refs[path]}} if path in self.refs else None

    def get(self, path):
        return self.optional(path)

    def repo_path(self, suffix):
        return suffix

    def request(self, method, path, payload):
        self.sent.append((method, path, payload))
        return {"html_url": "https://github.example/runs/7"} if payload.get("return_run_details") else None


class RequestTest(unittest.TestCase):
    def ask(self, github, branch="release/alpha", enabled=True, version="0.3.0-alpha.1", channel="alpha", new=True, **kwargs):
        return request_release.request(github, {"enabled": enabled},
                                       lambda cut: (SOURCE, {"version": version, "channel": channel}, new and cut == CUT),
                                       branch, CUT, **kwargs)

    def test_a_push_asks_unless_a_later_one_brought_another_proposal(self):
        for later, asks in [((SOURCE, False), True), ((MAIN, True), False), ((MAIN, False), False)]:
            with self.subTest(later):
                github = GitHub(tip=OTHER)
                held = {CUT: (SOURCE, {"version": "0.3.0-alpha.1", "channel": "alpha"}, True), OTHER: (later[0], {}, later[1])}
                said = request_release.request(github, {"enabled": True}, held.__getitem__, "release/alpha", CUT)
                self.assertEqual((bool(github.sent), "moved on" in said), (asks, not asks))

    def test_it_starts_the_reservation_on_main_with_the_inputs_the_workflow_takes(self):
        github = GitHub()
        said = self.ask(github)
        self.assertIn("asked for the release v0.3.0-alpha.1", said)
        self.assertIn("approval in https://github.example/runs/7", said)
        (method, path, payload), = github.sent
        self.assertEqual((method, path, payload["ref"]),
                         ("POST", "/actions/workflows/release-publication.yml/dispatches", "main"))
        self.assertEqual(payload["inputs"], {"operation": "reserve", "source": SOURCE, "tag": "v0.3.0-alpha.1",
                                             "channel": "alpha", "trusted-source": MAIN})
        publication = check_ci_parity.read_yaml((WORKFLOWS / request_release.WORKFLOW).read_text(encoding="utf-8"))
        inputs = publication["on"]["workflow_dispatch"]["inputs"]
        self.assertLessEqual(set(payload["inputs"]), set(inputs))
        self.assertLessEqual({key for key, spec in inputs.items() if str(spec.get("required")).lower() == "true"},
                             set(payload["inputs"]))

    def test_it_asks_for_nothing_when_there_is_nothing_to_release(self):
        for github, kwargs, said in [(GitHub(), {"enabled": False}, "not switched on"),
                                     (GitHub(tags={"v0.3.0-alpha.1": SOURCE}), {}, "reserved for this proposal"),
                                     (GitHub(), {"dry_run": True}, "would ask")]:
            with self.subTest(said):
                self.assertIn(said, self.ask(github, **kwargs))
                self.assertEqual(github.sent, [])

    def test_a_proposal_for_another_channel_or_none_is_an_error(self):
        github = GitHub()
        with self.assertRaisesRegex(PublicationError, "not release/alpha"):
            self.ask(github, version="0.3.0-beta.1", channel="beta")
        with self.assertRaisesRegex(PublicationError, "not taken"):
            self.ask(GitHub(tags={"v0.3.0-alpha.1": OTHER}))
        with self.assertRaisesRegex(PublicationError, "brought no new proposal"):
            self.ask(github, new=False)
        with self.assertRaisesRegex(PublicationError, "start from a release"):
            self.ask(github, branch="main")
        self.assertEqual(github.sent, [])

    def test_every_channel_has_its_branch_in_the_workflow(self):
        workflow = check_ci_parity.read_yaml((WORKFLOWS / "release-request.yml").read_text(encoding="utf-8"))
        self.assertEqual(set(workflow["on"]["push"]["branches"]), {"release/" + channel for channel in CHANNELS})
        self.assertEqual(workflow["permissions"], {"contents": "read", "actions": "write"})


if __name__ == "__main__":
    unittest.main()
