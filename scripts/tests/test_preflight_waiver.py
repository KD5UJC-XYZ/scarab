# SPDX-License-Identifier: Apache-2.0
"""The local-gate check as the trusted PR workflow reads it."""
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import check_preflight_waiver as waiver
from pr_policy import PolicyError


CLAIM = "<p>Skipped local preflight per the owner's explicit approval.</p>"
TITLE = '<h2 dir="auto">Preflight waiver</h2>'
RECORD = ("<ul><li>Scope: PR <a href='/pull/8'>#8</a></li>"
          "<li>Question: Skip local preflight for this case?</li><li>Asked at: 2026-11-20T10:00:00Z</li>"
          "<li>Decision: The owner approved this PR's local gate waiver.</li>"
          "<li>Decided at: 2026-11-20T10:05:00Z</li></ul>")


class PreflightWaiverTests(unittest.TestCase):
    def test_historical_affirmative_claims_require_a_record(self):
        cases = (
            "Per the one-time exception for this session, CI gates this PR.",
            "Local preflight was skipped for this session at the owner's request, so CI gates.",
            "Not run locally, by this session's exception from the owner.",
            "Not run locally, under this session’s exception from the owner.",
            "This PR uses the rebase-validation exception.",
            "We waive the local preflight for this PR and rely on CI.",
            "For this session the owner waived the local <code>scripts/preflight --check</code>.",
            "Local preflight was waived.", "Gate exception: use last month's PR.",
            "The local gate is left to CI, by the owner's instruction.",
        )
        for case in cases:
            with self.subTest(case=case), self.assertRaisesRegex(PolicyError, "owner record"):
                waiver.check_waiver(8, "<li>" + case + "</li>")

    def test_normal_reuse_negatives_and_code_examples(self):
        for html in ["<p>Skipped local preflight per CONTRIBUTING.md after an unrelated changelog change.</p>",
                     "<li>We did not waive the local preflight. It passed.</li>",
                     "<p>No local preflight was skipped for this session. All gates passed.</p>",
                     "<p>Preflight waiver: None.</p>", "<pre><code>" + CLAIM + "</code></pre>",
                     "<p>The storage guard has a one-time exception for this storage format change.</p>"]:
            with self.subTest(html=html):
                waiver.check_waiver(8, html)

    def test_negation_stays_in_its_rendered_block_and_soft_wraps_remain_one_statement(self):
        for prior in ["<p>Schema changed? No</p>", "<h3>Schema changed? No</h3>", "<li>No</li>"]:
            with self.subTest(prior=prior), self.assertRaisesRegex(PolicyError, "owner record"):
                waiver.check_waiver(8, prior + CLAIM)
        with self.assertRaisesRegex(PolicyError, "owner record"):
            waiver.check_waiver(8, "<p>Local preflight was skipped for this\nsession at the owner's request.</p>")
        waiver.check_waiver(8, "<p>We did not\nwaive the local preflight.</p>")

    def test_only_a_complete_record_for_this_pr_counts(self):
        waiver.check_waiver(8, CLAIM + TITLE + RECORD)
        for bad in [RECORD.replace("#8", "#7"), RECORD.replace("Decision:", "Note:"),
                    RECORD.replace("10:05:00", "09:59:00"), "<h2>Gaps</h2>" + RECORD]:
            with self.subTest(bad=bad), self.assertRaisesRegex(PolicyError, "Preflight waiver"):
                waiver.check_waiver(8, CLAIM + TITLE + bad)
        for boundary in ["<h1></h1>", "<h2></h2>", "<h2><img alt='Review' src='review.svg'></h2>"]:
            with self.subTest(boundary=boundary), self.assertRaisesRegex(PolicyError, "requested gate"):
                waiver.check_waiver(8, TITLE + RECORD.replace("<li>Question:", "</ul>" + boundary + "<ul><li>Question:"))
        with self.assertRaisesRegex(PolicyError, "owner record"):
            waiver.check_waiver(8, CLAIM + "<h2>Example of a\nPreflight\nwaiver</h2>" + RECORD)

    def test_counts_the_actual_heading_across_markdown_spellings(self):
        for heading in [TITLE, "<h2>Preflight  waiver</h2>", "<h2>Preflight\nwaiver</h2>",
                        "<h2>Preflight <em>waiver</em></h2>"]:
            with self.subTest(heading=heading):
                waiver.check_waiver(8, CLAIM + heading + RECORD)
                with self.assertRaisesRegex(PolicyError, "single record"):
                    waiver.check_waiver(8, TITLE + RECORD + heading + RECORD.replace("#8", "#9"))

    def test_the_cli_requires_the_rendering_of_the_same_event_body(self):
        pr = {"number": 8, "body": "Example.\n\n## Preflight waiver\n\n..."}
        with tempfile.TemporaryDirectory() as tmp:
            event, snapshot = Path(tmp) / "event.json", Path(tmp) / "pr.json"
            event.write_text(json.dumps({"pull_request": pr}))
            def run(data):
                snapshot.write_text(json.dumps(data))
                return subprocess.run([sys.executable, waiver.__file__, event, snapshot], capture_output=True, text=True)
            self.assertEqual(run({**pr, "body_html": TITLE + RECORD}).returncode, 0)
            for data in [{**pr, "number": 9, "body_html": ""}, {**pr, "body": "edited", "body_html": ""},
                         {**pr, "body_html": CLAIM}, pr, {**pr, "body_html": None}]:
                with self.subTest(data=data):
                    self.assertNotEqual(run(data).returncode, 0)
        waiver.validate({"number": 8, "body": None}, {"number": 8, "body": None, "body_html": None})
