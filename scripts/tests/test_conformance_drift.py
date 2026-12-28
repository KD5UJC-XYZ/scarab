# SPDX-License-Identifier: Apache-2.0
"""The nightly check that the published score still says what a run of today says."""
import gzip
import json
from pathlib import Path
import subprocess
import sys
import unittest
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from conformance import drift, inputs, score  # noqa: E402

PINS = inputs.load_pins()
SITE = score.Site((), {"00001": "pass", "00002": "FeeTooSmallUTxO"}, (), ())
HEAD = "f" * 40


def cbor(**results):
    return {"version": "2", "dataset_commit": PINS["cbor-dataset"].spec["commit"], "implementation_commit": "b" * 40,
            "protocol_version": "11.0",
            "results": {f"coin/valid/{name}.input.cbor": outcome for name, outcome in results.items()}}


def ledger(commit=PINS["ledger-rules-documents"].spec["commit"], **results):
    return {"version": "1", "scenario": "ledger-rules", "dataset_commit": commit,
            "scenarios": [{"id": name[1:], "result": result} for name, result in results.items()]}


def upstream(changed=(), head=HEAD):
    """GitHub, with the watched entries the same at every commit but `changed` ones, which differ at the head."""
    def api(path):
        if path.endswith("/commits/HEAD"):
            return {"sha": head}
        directory, commit = path.split("/contents/", 1)[1].split("?ref=")
        names = next(d[directory] for d in drift.WATCHED.values() if directory in d)
        return [{"name": name, "sha": commit if f"{directory}/{name}" in changed else "same"}
                for name in (*names, "README.md")]
    return api


class PinsTest(unittest.TestCase):
    def test_a_head_that_changed_nothing_watched_is_no_drift(self):
        self.assertEqual(drift.stale_pins(PINS, upstream()), [])
        self.assertEqual(drift.stale_pins(PINS, upstream({"scenarios/ledger-rules/README.md"})), [])

    def test_a_corpus_or_a_scoring_that_moved_is_named(self):
        found = drift.stale_pins(PINS, upstream({"scenarios/ledger-rules/fixtures", "dataset/conway"}))
        self.assertEqual(len(found), 2, found)
        self.assertIn("scenarios/ledger-rules/ changed in fixtures", found[0])
        self.assertIn("dataset/ changed in conway", found[1])
        self.assertEqual(len(drift.stale_pins(PINS, upstream({"scripts/build_common.py"}))), 1)

    def test_an_upstream_that_cannot_be_read_is_not_a_pass(self):
        def api(path):
            raise subprocess.CalledProcessError(1, ["gh"])
        self.assertEqual(len(drift.stale_pins(PINS, api)), len(drift.WATCHED))

    def test_every_watched_repository_is_pinned_by_commit(self):
        for name in drift.WATCHED:
            self.assertRegex(PINS[name].spec["commit"], "^[0-9a-f]{40}$")


class ReportsTest(unittest.TestCase):
    def compared(self, scenario, era, now, before):
        return drift.compared(scenario, era, now, before, SITE, PINS)

    def test_a_sample_the_published_report_meets_and_this_run_misses(self):
        found = self.compared("cbor-decoding", "conway", cbor(a="encode: no", b=True), cbor(a=True, b="decode: no"))
        self.assertEqual(len(found), 1)
        self.assertIn("misses 1 that the published report meets: `coin/valid/a.input.cbor`", found[0])
        self.assertEqual(self.compared("cbor-decoding", "conway", cbor(a=True), cbor(a="decode: no")), [])

    def test_a_fixture_lost_is_found_though_as_many_are_met(self):
        now, before = ledger(_00001="pass"), ledger(_00002="FeeTooSmallUTxO")
        self.assertIn("`00002`", self.compared("ledger-rules", None, now, before)[0])
        self.assertEqual(self.compared("ledger-rules", None, before, before), [])

    def test_a_published_report_of_another_corpus_is_to_be_replaced(self):
        found = self.compared("ledger-rules", None, ledger(_00001="pass"), ledger("a" * 40, _00001="pass"))
        self.assertIn("publish a new report", found[0])

    def test_reports_that_cannot_be_compared_are_not_a_pass(self):
        items = [{"scenario": "ledger-rules", "era": None, "status": "failed", "detail": "the tool stopped"},
                 {"scenario": "uplc-turbo", "status": "not-reference-cpu"}]
        with mock.patch.object(drift, "run_items", return_value=({}, items)):
            found = drift.regressions(Path("."), SITE, PINS, lambda name: b"")
        self.assertEqual(len(found), 1, "uplc-turbo is measured on any CPU at night, so it is not compared")
        self.assertIn("the tool stopped", found[0])

    def test_a_published_report_that_cannot_be_read_is_not_a_pass(self):
        item = {"scenario": "ledger-rules", "era": None, "status": "report"}
        with mock.patch.object(drift, "run_items", return_value=({}, [item])), \
                mock.patch.object(drift, "checked", return_value=(ledger(_00001="pass"), {})):
            self.assertEqual(len(drift.regressions(Path("."), SITE, PINS, lambda name: b"not gzip")), 1)
            good = gzip.compress(json.dumps(ledger(_00001="pass")).encode())
            self.assertEqual(drift.regressions(Path("."), SITE, PINS, lambda name: good), [])


if __name__ == "__main__":
    unittest.main()
