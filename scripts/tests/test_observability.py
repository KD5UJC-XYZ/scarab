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

    def test_a_schema_difference_is_reported_and_fails_nothing(self):
        # cardano-node 11.1.3 writes a transaction's id as its first 8 hex digits, where the draft asks for 64
        added = '{"at":"2026-09-07T12:38:11.444579858Z","ns":"Mempool.AddedTx","data":{"kind":"TraceMempoolAddedTx",' \
            '"tx":{"txid":"%s"},"mempoolSize":{"bytes":210,"numTxs":1}},"sev":"Info","thread":"214","host":"node-1"}'
        # whether the Haskell pool's line has the difference too (8 digits) or not (64): reported, never failing
        for theirs in ("abababab", "ab" * 32):
            with self.subTest(theirs=theirs):
                report = observability.judge(LINES + [added % "0a1b2c3d"], {"other": LINES + [added % theirs]},
                                             schemas=SCHEMAS)
                self.assertIn("/data/tx/txid: does not match ^[0-9a-f]{64}$",
                              report["specification"]["schema"]["Mempool.AddedTx"]["problems"])
                self.assertFalse([f for f in report["failures"] if f.startswith("Mempool.AddedTx")],
                                 report["failures"])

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

    def test_work_ahead_of_its_slot_is_within_the_lead(self):
        events = example()
        check = first(events, "Forge.Loop.StartLeadershipCheck")
        ahead = {"StartLeadershipCheck no more than 50 ms before its slot"}
        self.assertEqual(rules(events, lambda slot: observability.at(check) + 0.05) & ahead, set())
        self.assertEqual(rules(events, lambda slot: observability.at(check) + 0.051) & ahead, ahead)

    def test_a_block_adopted_before_its_slot_has_left_the_node(self):
        events = example()
        adopted = observability.at(first(events, "Forge.Loop.AdoptedBlock"))
        self.assertNotIn("AdoptedBlock no earlier than its slot", rules(events, lambda slot: adopted))
        self.assertIn("AdoptedBlock no earlier than its slot", rules(events, lambda slot: adopted + 0.001))

    def test_a_forged_block_adopted_or_sent_before_its_slot_has_left_the_node(self):
        events = example()
        forged = first(events, "Forge.Loop.ForgedBlock")
        block, slot = forged["data"]["block"], observability.slot_of(forged)
        for step in ("adopted", "sent"):
            times = {"adopted": {}, "sent": {}, step: {block: 100.0}}
            self.assertEqual(observability.leaving_problems(events, times, lambda s: 100.0), [])
            self.assertEqual(observability.leaving_problems(events, times, None), [])
            self.assertEqual(observability.leaving_problems(events, times, lambda s: None), [],
                             "a slot whose start is not known is skipped")
            found = observability.leaving_problems(events, times, lambda s: 100.5)
            self.assertEqual([(p["rule"], p["block"], p["slot"]) for p in found],
                             [(f"{step} no earlier than its slot", block, slot)])

    def test_a_header_offered_before_its_slot_has_left_the_node_whether_the_server_waited_or_not(self):
        events = example()
        forged = first(events, "Forge.Loop.ForgedBlock")
        block, slot = forged["data"]["block"], observability.slot_of(forged)
        update = {**first(events, "ChainSync.ServerHeader.Update")}
        for waited in (True, False):
            offer = {**update, "at": "2026-01-01T00:00:01.000000Z",
                     "data": {**update["data"], "addBlock": f"{block}@{slot}", "blockingRead": waited, "risingEdge": True}}
            times = {"adopted": {}, "sent": {}}
            start = observability.at(offer)
            self.assertEqual(observability.leaving_problems(events + [offer], times, lambda s: start), [])
            found = observability.leaving_problems(events + [offer], times, lambda s: start + 0.005)
            self.assertEqual([(p["rule"], p["block"]) for p in found], [("announced no earlier than its slot", block)])

    def test_a_slot_whose_start_is_not_known_is_left_out_of_the_judgement(self):
        events = example()
        header = first(events, HEADER)
        unknown = observability.slot_of(header)
        known = observability.at(header) - 1
        report = observability.judge(LINES, {"other": LINES}, schemas=SCHEMAS,
                                     slot_start=lambda s: None if s == unknown else known)
        self.assertIn("propagationMs", report["comparison"])

    def test_a_block_discarded_at_the_onset_counts_as_the_nodes_own(self):
        discarded = {"at": "2026-01-01T00:00:00.000000Z", "ns": "Scarab.Forge.ForgeDiscarded", "sev": "Debug",
                     "data": {"slot": 4207, "reason": "blockContext", "hash": "cd" * 32}}
        nothing = {**discarded, "data": {**discarded["data"], "hash": None}}
        times = {"adopted": {}, "sent": {"cd" * 32: 100.0}}
        found = observability.leaving_problems([discarded, nothing], times, lambda s: 100.01)
        self.assertEqual([(p["rule"], p["block"], p["slot"]) for p in found],
                         [("sent no earlier than its slot", "cd" * 32, 4207)])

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
