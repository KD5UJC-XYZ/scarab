# SPDX-License-Identifier: Apache-2.0
"""`devnet/observability.py` on the specification's own example, and on that example with one thing wrong at a time:
each rule is shown to fail on what it is there to catch."""
import copy
import json
import pathlib
import sys
import unittest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

from devnet import observability, reference_tracing  # noqa: E402

LINES = (observability.SPECIFICATION / "canonical.jsonl").read_text().splitlines()
SCHEMAS = observability.Schemas()
HEADER = "ChainSync.Client.DownloadedHeader"
REQUEST = "BlockFetch.Client.SendFetchRequest"
FETCHED = "BlockFetch.Client.CompletedBlockFetch"


def example():
    return copy.deepcopy(observability.parse(LINES)[0])


def first(events, ns):
    return next(e for e in events if e["ns"] == ns)


def rules(events, slot_start=None):
    return {p["rule"] for p in observability.check(events, SCHEMAS, slot_start)["order"]}


class SchemaTest(unittest.TestCase):
    def test_the_example_conforms(self):
        found = observability.check(example(), SCHEMAS)
        self.assertEqual({ns: e["problems"] for ns, e in found["schema"].items() if e["problems"]}, {})
        self.assertEqual([names for names in found["absent"].values() if names], [])
        self.assertEqual(found["order"], [])

    def test_a_missing_field_a_wrong_type_and_a_whole_second_are_found(self):
        events = example()
        del first(events, HEADER)["data"]["slot"]
        first(events, REQUEST)["data"]["length"] = "1"
        first(events, FETCHED)["at"] = "2026-09-07T12:36:44Z"
        found = observability.check(events, SCHEMAS)["schema"]
        for ns, part in ((HEADER, "/data/slot: missing"), (REQUEST, "/data/length: not of type"), (FETCHED, "/at: ")):
            self.assertTrue(any(p.startswith(part) for p in found[ns]["problems"]), (ns, found[ns]))

    def test_a_form_the_reference_shares_is_no_failure_and_one_it_lacks_is(self):
        # cardano-node 11.1.3 writes a transaction's id as its first 8 hex digits, where the specification asks for 64
        added = '{"at":"2026-09-07T12:38:11.444579858Z","ns":"Mempool.AddedTx","data":{"kind":"TraceMempoolAddedTx",' \
            '"tx":{"txid":"%s"},"mempoolSize":{"bytes":210,"numTxs":1}},"sev":"Info","thread":"214","host":"node-1"}'
        ours = LINES + [added % "0a1b2c3d"]
        shared = observability.judge(ours, {"other": ours}, schemas=SCHEMAS)
        entry = shared["specification"]["schema"]["Mempool.AddedTx"]
        self.assertEqual((entry["problems"], [p.split(":")[0] for p in entry["asReference"]]), ({}, ["/data/tx/txid"]))
        self.assertFalse([f for f in shared["failures"] if f.startswith("Mempool.AddedTx")])
        alone = observability.judge(ours, {"other": LINES + [added % ("0a" * 32)]}, schemas=SCHEMAS)
        self.assertTrue([f for f in alone["failures"] if f.startswith("Mempool.AddedTx /data/tx/txid")], alone["failures"])
        # both break the same pattern, but ours is not the reference's form: no waiver
        unlike = observability.judge(LINES + [added % "not-a-txid"], {"other": LINES + [added % "abababab"]},
                                     schemas=SCHEMAS)
        self.assertTrue([f for f in unlike["failures"] if f.startswith("Mempool.AddedTx /data/tx/txid")],
                        unlike["failures"])

    def test_a_waiver_takes_only_the_values_that_break_the_schema_in_the_reference_s_form(self):
        removed = '{"at":"2026-09-07T12:38:40.148260425Z","ns":"Mempool.RemoveTxs","data":{"kind":"TraceMempoolRemoveTxs",' \
            '"txs":[%s],"mempoolSize":{"bytes":0,"numTxs":0}},"sev":"Info","thread":"54","host":"node-1"}'
        tx = '{"tx":{"txid":"%s"}}'
        # a whole id beside a cut one: only the cut one breaks the schema, and it has the reference's form
        ours = LINES + [removed % ",".join([tx % "0a1b2c3d", tx % ("0a" * 32)])]
        theirs = LINES + [removed % (tx % "abababab")]
        mixed = observability.judge(ours, {"other": theirs}, schemas=SCHEMAS)
        self.assertFalse([f for f in mixed["failures"] if f.startswith("Mempool.RemoveTxs")], mixed["failures"])
        # a snapshot's tip whose slot is not a number is not the reference's `show` of a RealPoint
        snapshot = '{"at":"2026-09-07T13:04:33.037388555Z","ns":"ChainDB.LedgerEvent.Snapshot.TookSnapshot","data":' \
            '{"enclosedTime":{"edge":"Starting"},"kind":"TookSnapshot","snapshot":{"kind":"snapshot"},"tip":"%s"},' \
            '"sev":"Info","thread":"50","host":"node-1"}'
        bad = observability.judge(LINES + [snapshot % ("RealPoint (SlotNo abc) " + "ab" * 32)],
                                  {"other": LINES + [snapshot % ("RealPoint (SlotNo 123) " + "ab" * 32)]},
                                  schemas=SCHEMAS)
        self.assertTrue([f for f in bad["failures"] if f.startswith("ChainDB.LedgerEvent.Snapshot.TookSnapshot")],
                        bad["failures"])
        # an id of digits only is the reference's form; one too short is not, nor a slot with a leading zero
        def judged(our_id, their_id):
            return observability.judge(LINES + [removed % (tx % our_id)], {"other": LINES + [removed % (tx % their_id)]},
                                       schemas=SCHEMAS)["failures"]
        self.assertFalse([f for f in judged("12345678", "abcdef01") if f.startswith("Mempool.RemoveTxs")])
        self.assertTrue([f for f in judged("7", "12345678") if f.startswith("Mempool.RemoveTxs")])
        zero = observability.judge(LINES + [snapshot % ("RealPoint (SlotNo 00123) " + "ab" * 32)],
                                   {"other": LINES + [snapshot % ("RealPoint (SlotNo 123) " + "ab" * 32)]},
                                   schemas=SCHEMAS)
        self.assertTrue([f for f in zero["failures"] if f.startswith("ChainDB.LedgerEvent.Snapshot.TookSnapshot")],
                        zero["failures"])
        good = observability.judge(LINES + [snapshot % ("RealPoint (SlotNo 124) " + "cd" * 32)],
                                   {"other": LINES + [snapshot % ("RealPoint (SlotNo 123) " + "ab" * 32)]},
                                   schemas=SCHEMAS)
        self.assertFalse([f for f in good["failures"] if f.startswith("ChainDB.LedgerEvent.Snapshot.TookSnapshot")],
                         good["failures"])

    def test_a_schema_keyword_this_reader_does_not_check_is_refused(self):
        with self.assertRaises(ValueError):
            SCHEMAS._known({"properties": {"a": {"maxLength": 3}}})

    def test_lines_that_are_not_events_are_counted_and_skipped(self):
        events, others = observability.parse(["a banner", "", "{broken", *LINES])
        self.assertEqual((len(events), others), (len(LINES), 2))

    def test_a_tier_lacks_what_the_log_lacks(self):
        events = [e for e in example() if e["ns"] != "Resources"]
        self.assertIn("Resources", observability.check(events, SCHEMAS)["absent"][1])


class OrderTest(unittest.TestCase):
    def test_a_header_after_its_request_is_out_of_order(self):
        events = example()
        block = first(events, HEADER)["data"]["block"]
        request = first(events, REQUEST)
        request["data"]["head"] = block
        request["at"] = "2026-01-01T00:00:00.000001Z"
        self.assertIn("noticed before requested", rules(events))

    def test_a_check_before_its_slot(self):
        events = example()
        check = first(events, "Forge.Loop.StartLeadershipCheck")
        self.assertEqual(rules(events, lambda slot: observability.at(check) - 1), set())
        self.assertIn("StartLeadershipCheck no earlier than its slot",
                      rules(events, lambda slot: observability.at(check) + 1))

    def test_resources_off_their_period(self):
        one = first(example(), "Resources")
        ticks = [{**one, "at": f"2026-09-07T12:36:{s:02d}.500000Z"} for s in range(0, 10)]
        self.assertEqual(observability.sampling_problems(ticks), [])
        self.assertIn("Resources every 1000 ms", {p["rule"] for p in observability.sampling_problems(ticks[::2])})

    def test_resources_that_stop_early(self):
        one = first(example(), "Resources")
        ticks = [{**one, "at": f"2026-09-07T12:36:{s:02d}.500000Z"} for s in range(0, 5)]
        later = {**first(example(), HEADER), "at": "2026-09-07T12:36:59.500000Z"}
        self.assertEqual([p["rule"] for p in observability.stopped_sampling(ticks + [later])],
                         ["Resources until the end"])
        self.assertEqual(observability.stopped_sampling(ticks), [])


class ComparisonTest(unittest.TestCase):
    def test_a_log_agrees_with_itself(self):
        report = observability.judge(LINES, {"other": LINES}, schemas=SCHEMAS)
        self.assertEqual(report["comparison"]["facts"], [])
        self.assertEqual([e["problems"] for e in report["comparison"]["namespaces"].values() if e["problems"]], [])

    def test_a_field_a_severity_and_a_fact_that_differ_are_named(self):
        events = example()
        header = first(events, HEADER)
        header["data"]["slot"] += 1
        first(events, FETCHED)["sev"] = "Debug"
        del first(events, REQUEST)["data"]["length"]
        report = observability.judge([json.dumps(e) for e in events], {"other": LINES}, schemas=SCHEMAS)
        text = "\n".join(report["failures"])
        for part in (f"{HEADER} slot of {header['data']['block']}", f"{FETCHED}: severity ['Debug']",
                     f"{REQUEST}: field length is missing"):
            self.assertIn(part, text)

    def test_a_namespace_the_reference_never_wrote_is_unwitnessed_and_fails(self):
        others = [line for line in LINES if json.loads(line)["ns"] != REQUEST]
        report = observability.judge(LINES, {"other": others}, schemas=SCHEMAS)
        self.assertIn(REQUEST, report["comparison"]["unwitnessed"])
        self.assertIn(f"{REQUEST}: no reference line to compare with", report["failures"])

    def test_a_missing_or_empty_reference_log_fails(self):
        for references, missing in (({"pool1": None, "pool2": LINES}, "pool1"), ({"pool1": []}, "pool1"),
                                    ({}, "any pool")):
            self.assertIn(f"no log of {missing}",
                          observability.judge(LINES, references, schemas=SCHEMAS)["failures"], references)

    def test_lines_of_the_nodes_own_log_that_are_not_events_fail(self):
        self.assertEqual([f for f in observability.judge(LINES + ["{cut off"], {"other": LINES}, schemas=SCHEMAS)
                          ["failures"] if "not events" in f], [])
        self.assertIn("2 lines are not events",
                      observability.judge(LINES + ["oops", "{cut off"], {"other": LINES}, schemas=SCHEMAS)["failures"])

    def test_a_switch_is_compared_with_the_references_switches_for_the_same_reason(self):
        ns = "ChainDB.AddBlockEvent.SwitchedToAFork"

        def switch(**reason):
            return {"ns": ns, "sev": "Notice", "data": {"kind": "k", "reason": reason}}
        longer, tie = switch(reason="Longer", our="1"), switch(reason="VRFTiebreak", our="1", era="Conway")
        entry = observability.namespace_entry(ns, [longer, tie], [tie])
        self.assertEqual((entry["problems"], entry["unwitnessedVariants"]), ([], ["Longer"]))
        short = switch(reason="VRFTiebreak", our="1")
        self.assertEqual(observability.namespace_entry(ns, [short], [tie])["problems"], ["field reason.era is missing"])

    def test_locli_needs_the_keys_the_haskell_node_writes(self):
        # the specification renames the block context's keys; locli still reads the Haskell node's
        self.assertEqual(sorted(ns for ns, e in observability.locli_problems(example()).items() if e["missing"]),
                         ["Forge.Loop.BlockContext"])


class TracingTest(unittest.TestCase):
    def test_the_pools_keep_every_trace_the_scenario_reads_under_the_workbench_options(self):
        for namespace, severity in reference_tracing.READ.items():
            self.assertTrue(reference_tracing.emitted(reference_tracing.WORKBENCH_TRACE_OPTIONS, namespace, severity),
                            namespace)

    def test_the_options_asked_for_are_the_ones_written(self):
        given = {"TraceOptions": {}, "Protocol": "Cardano"}
        self.assertEqual(
            reference_tracing.pool_configuration(given, reference_tracing.WORKBENCH_TRACE_OPTIONS)["TraceOptions"],
            reference_tracing.WORKBENCH_TRACE_OPTIONS)


if __name__ == "__main__":
    unittest.main()
