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
VECTORS = tuple({"id": name, "plutus_version": 3, "protocol_version": 10, "evaluation": "ok"} for name in "ab")
SITE = score.Site((), {"00001": "pass", "00002": "FeeTooSmallUTxO"}, VECTORS, ())
HEAD = "f" * 40


def cbor(**results):
    return {"version": "2", "dataset_commit": PINS["cbor-dataset"].spec["commit"], "implementation_commit": "b" * 40,
            "protocol_version": "11.0", "generated_at": "2026-12-28T00:00:00Z",
            "results": {f"coin/valid/{name}.input.cbor": outcome for name, outcome in results.items()}}


def ledger(commit=PINS["ledger-rules-documents"].spec["commit"], **results):
    return {"version": "1", "scenario": "ledger-rules", "dataset_commit": commit,
            "scenarios": [{"id": name[1:], "result": result} for name, result in results.items()]}


def vectors(**results):
    return {"version": "1", "scenario": "uplc-conformance",
            "scenarios": [{**vector, "evaluation": results[vector["id"]]} for vector in VECTORS
                          if vector["id"] in results]}


def upstream(changed=(), head=HEAD, added=()):
    """GitHub, with the watched entries the same at every commit but `changed` ones, which differ at the head."""
    def api(path):
        if path.endswith("/commits/HEAD"):
            return {"sha": head}
        directory, commit = path.split("/contents/", 1)[1].split("?ref=")
        if directory == "scenarios":
            found = [{"name": "ledger-rules", "type": "dir"}, *(added if commit == head else ())]
            return [{"sha": commit, **entry} for entry in found]
        if directory == "scenarios/block-rules":
            return [{"name": "scenario.json", "sha": commit}]
        if directory == "scenarios/drafts":
            return [{"name": "README.md", "sha": commit}]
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

    def test_a_scenario_added_to_the_site_is_named(self):
        found = drift.stale_pins(PINS, upstream(added=({"name": "block-rules", "type": "dir"},)))
        self.assertEqual(len(found), 1, found)
        self.assertIn("block-rules", found[0])
        other = ({"name": "README.md", "type": "file"}, {"name": "drafts", "type": "dir"})
        self.assertEqual(drift.stale_pins(PINS, upstream(added=other)), [], "neither is a scenario")

    def test_the_registration_and_the_byte_exact_rules_are_watched(self):
        for path in ("nodes/scarab/metadata.json", "app/Generation/EraSpec.hs"):
            self.assertEqual(len(drift.stale_pins(PINS, upstream({path}))), 1, path)

    def test_a_change_of_amarus_fixtures_is_a_note(self):
        pinned = PINS["ledger-rules-documents"].spec["commit"]
        self.assertEqual(drift.notes(PINS, lambda path: [{"sha": "a" * 40}]), [])
        found = drift.notes(PINS, lambda path: [{"sha": ("a" if f"sha={pinned}" in path else "b") * 40}])
        self.assertIn("bbbbbbbbb", found[0])
        self.assertIn("could not be read", drift.notes(PINS, lambda path: [])[0])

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
        self.assertEqual(len(found), 1, found)
        self.assertIn("misses 1 that the published report meets: `coin/valid/a.input.cbor`", found[0])
        self.assertEqual(self.compared("cbor-decoding", "conway", cbor(a=True), cbor(a="decode: no")), [])

    def test_a_fixture_lost_is_found_though_as_many_are_met(self):
        now, before = ledger(_00001="pass", _00002="pass"), ledger(_00001="other", _00002="FeeTooSmallUTxO")
        self.assertIn("`00002`", self.compared("ledger-rules", None, now, before)[0])
        self.assertEqual(self.compared("ledger-rules", None, before, before), [])

    def test_a_published_report_of_another_corpus_is_to_be_replaced(self):
        found = self.compared("ledger-rules", None, ledger(_00001="pass"), ledger("a" * 40, _00001="pass"))
        self.assertIn("publish a new report", found[0])

    def test_a_vector_lost_is_found_though_as_many_are_met(self):
        found = self.compared("uplc-conformance", None, vectors(a="no", b="ok"), vectors(a="ok", b="no"))
        self.assertEqual(len(found), 1, found)
        self.assertIn("`a (Plutus 3, protocol 10)`", found[0])

    def test_a_vector_expected_twice_and_a_version_of_another_type_are_told_apart(self):
        twice = score.Site((), {}, (VECTORS[0], VECTORS[0]), ())
        report = {**vectors(a="ok"), "scenarios": [VECTORS[0], VECTORS[0]]}
        lost = {**report, "scenarios": [{**VECTORS[0], "evaluation": "no"}, VECTORS[0]]}
        self.assertEqual(len(drift.compared("uplc-conformance", None, lost, report, twice, PINS)), 1)
        text = {**report, "scenarios": [{**VECTORS[0], "protocol_version": "10"}, VECTORS[0]]}
        self.assertIn("leaves out 1", drift.compared("uplc-conformance", None, report, text, twice, PINS)[-1])

    def test_a_published_report_that_leaves_out_what_the_run_reports_is_to_be_replaced(self):
        for scenario, now, before in (("uplc-conformance", vectors(a="ok", b="ok"), vectors(a="ok")),
                                      ("ledger-rules", ledger(_00001="pass", _00002="x"), ledger(_00001="pass")),
                                      ("ledger-rules", ledger(_00001="pass", _00002="FeeTooSmallUTxO"),
                                       ledger(_00001="pass", _00002=None))):
            found = self.compared(scenario, None, now, before)
            self.assertEqual(len(found), 1, found)
            self.assertIn("leaves out 1", found[0])

    def test_a_published_report_the_site_cannot_read_or_of_another_scope_is_refused(self):
        whole = ledger(_00001="pass")
        with self.assertRaises(score.Unreadable):
            self.compared("ledger-rules", None, whole, {"dataset_commit": whole["dataset_commit"]})
        with self.assertRaisesRegex(score.Unreadable, "era 'dijkstra'"):
            self.compared("cbor-decoding", "conway", cbor(a=True), {**cbor(a=True), "protocol_version": "12.0"})
        with self.assertRaisesRegex(ValueError, "sample scope changed"):
            self.compared("cbor-decoding", "conway", cbor(a=True), cbor(a=True, b=True))

    def test_an_outcome_the_run_does_not_have_is_not_a_pass(self):
        with mock.patch.object(drift, "run_items", return_value=({}, [])):
            found = drift.regressions(Path("."), SITE, PINS, lambda name: b"")
        self.assertEqual(len(found), 4, found)
        self.assertTrue(all("no outcome of it" in problem for problem in found))

    def test_reports_that_cannot_be_compared_are_not_a_pass(self):
        items = [{"scenario": "ledger-rules", "era": None, "status": "failed", "detail": "the tool stopped"},
                 {"scenario": "uplc-turbo", "status": "not-reference-cpu"}]
        with mock.patch.object(drift, "run_items", return_value=({}, items)):
            found = drift.regressions(Path("."), SITE, PINS, lambda name: b"")
        self.assertEqual(len(found), 4, "uplc-turbo is measured on any CPU at night, so it is not compared")
        self.assertEqual(len([problem for problem in found if "the tool stopped" in problem]), 1)

    def test_a_published_report_that_cannot_be_read_is_not_a_pass(self):
        item = {"scenario": "ledger-rules", "era": None, "status": "report"}
        with mock.patch.object(drift, "run_items", return_value=({}, [item])), \
                mock.patch.object(drift, "COMPARED", ("ledger-rules",)), \
                mock.patch.object(drift, "checked", return_value=(ledger(_00001="pass"), {})):
            self.assertEqual(len(drift.regressions(Path("."), SITE, PINS, lambda name: b"not gzip")), 1)
            good = gzip.compress(json.dumps(ledger(_00001="pass")).encode())
            self.assertEqual(drift.regressions(Path("."), SITE, PINS, lambda name: good), [])


if __name__ == "__main__":
    unittest.main()
