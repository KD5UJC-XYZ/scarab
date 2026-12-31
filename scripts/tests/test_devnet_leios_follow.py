# SPDX-License-Identifier: Apache-2.0
"""Unit tests for `leios-traffic --follow` (`devnet/scenarios/leios_follow.py`, #73): the severities read from
`EventKind.scala`, the follower's selected chain rebuilt from its log, the store tool's lines, the judge of the
follower and the command line. No Docker.

Run from the repository root:  python3 -m unittest discover -s scripts/tests -v
"""
import itertools
import json
import os
import pathlib
import re
import subprocess
import sys
import tempfile
import unittest
from types import SimpleNamespace
from unittest import mock
from unittest.mock import patch

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

from devnet import cbor, cli, cluster, ntclocal, ntcquery  # noqa: E402
from devnet.leios_traces import TRANSLATED  # noqa: E402
from devnet.nodebuilds import NodeBuild, NodeRelease  # noqa: E402
from devnet.scenarios import leios_elections as elections  # noqa: E402
from devnet.scenarios import leios_follow as lf  # noqa: E402
from devnet.scenarios import leios_traffic as lt  # noqa: E402

KINDS = {"extended": "Info", "rolledBack": "Info", "error": "Error", "fatal": "Error", "serverError": "Critical",
         "reconnecting": "Warning"}


def reference(*blocks):
    """Described reference blocks from (announces, certifies) pairs, block numbers from 0, slots 10 apart."""
    out, prev = [], None
    for n, (announces, certifies) in enumerate(blocks):
        out.append({"era": "dijkstra", "blockNo": n, "slot": 10 * n, "hash": f"h{n}", "prevHash": prev,
                    "announces": announces, "ebSize": 70 if announces else None, "certifies": certifies,
                    "signers": 4 if certifies else None})
        prev = f"h{n}"
    return out


def extended(b):
    return {"event": "extended", "block": {"slot": b["slot"], "blockNo": b["blockNo"], "hash": b["hash"]},
            "era": "Dijkstra"}


def matched():
    return {"slot": 30, "era": "dijkstra", "answers": {"DebugNewEpochState": {"matched": True},
                                                       "GetUTxOWhole": {"matched": True}}}


class SeverityTest(unittest.TestCase):
    def test_the_severities_are_the_event_kinds(self):
        source = ("  case Extended extends EventKind(Area.Chain, Severity.Info)\n"
                  "  case BlockNoVerdict extends EventKind(Area.Chain, Severity.Error)\n"
                  "  case ServerError extends EventKind(Area.Net, Severity.Critical)\n")
        self.assertEqual(lf.severities(source),
                         {"extended": "Info", "blockNoVerdict": "Error", "serverError": "Critical"})

    def test_the_node_source_names_its_error_kinds(self):
        table = lf.severities(lf.EVENT_KINDS.read_text())
        self.assertEqual(table["extended"], "Info")
        self.assertIn(table["error"], lf.FAILING)
        self.assertIn(table["blockNoVerdict"], lf.FAILING)


class EffectiveSeverityTest(unittest.TestCase):
    def test_level_override_then_kind(self):
        kinds = {"slf4j": "Info", "ledgerPeers": "Info", "inbound": "Info", "error": "Error"}
        self.assertEqual(lf.effective_severity({"event": "slf4j", "level": "Error"}, kinds), "Error")
        self.assertEqual(lf.effective_severity({"event": "ledgerPeers", "action": "snapshotVerificationFailed"},
                                                kinds), "Error")
        self.assertEqual(lf.effective_severity({"event": "inbound", "state": "refused"}, kinds), "Warning")
        self.assertEqual(lf.effective_severity({"event": "inbound", "state": "closed"}, kinds), "Info")
        self.assertEqual(lf.effective_severity({"event": "error"}, kinds), "Error")

    def test_every_raising_override_of_the_node_is_in_the_table(self):
        """Each `.at(Severity.Error)` (or above) of the node's log code is an entry of `OVERRIDES`: a new one fails
        here until the table holds it."""
        log = lf.REPO / "node/src/main/scala/xyz/kd5ujc/scarab/node/log"
        sites = sum(len(re.findall(r"\.at\(Severity\.(?:Error|Critical|Alert|Emergency)\)", f.read_text()))
                    for f in log.glob("*.scala"))
        self.assertEqual(sites, sum(1 for s in lf.OVERRIDES.values() if s in lf.FAILING))

    def test_live_polling_uses_the_same_severities(self):
        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d)
            (root / "follower.jsonl").write_text(
                json.dumps({"event": "ledgerPeers", "action": "snapshotVerificationFailed"}) + "\n")

            class Alive:
                def poll(self):
                    return None
            self.assertIn("snapshotVerificationFailed", lf.problem(root, Alive(), {"ledgerPeers": "Info"}))


class StoreCheckCleanupTest(unittest.TestCase):
    def test_a_timeout_removes_the_helper_by_its_id_and_the_class_copies(self):
        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d)
            tools = root / "tools-src"
            (tools / "x").mkdir(parents=True)
            (tools / "x" / "LeiosStoreCheckMain.class").write_bytes(b"")
            calls = []

            def runner(argv, **kw):
                calls.append(argv)
                if argv[1] == "run":
                    cid = argv[argv.index("--cidfile") + 1]
                    pathlib.Path(cid).write_text("abc123\n")
                    raise subprocess.TimeoutExpired(argv, kw.get("timeout"))
                return subprocess.CompletedProcess(argv, 0, "", "")

            def frozen(root_, previous, frozen=None):
                frozen.mkdir(parents=True)
                return "cp"

            args = SimpleNamespace(name="n")
            with patch.object(lf, "TOOLS_CLASSES", tools), patch.object(lf, "freeze_classes", frozen), \
                    patch.object(lf, "database_mounts", lambda db: []), \
                    patch.object(lf, "scala_container", lambda *a, **k: ["run", "--rm", "--name", "n-leios-store"]):
                found, problems = lf.store_check(args, root, [(7, "ab")], run=runner)
            self.assertEqual(found, {})
            self.assertIn("did not end within", problems[0])
            self.assertEqual(calls[-1], ["docker", "rm", "-f", "abc123"])
            for left in ("tools-classes", "check-classes", "leios-store.cid"):
                self.assertFalse((root / left).exists(), left)

    def test_an_interruption_before_the_id_removes_the_helper_by_its_name(self):
        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d)
            tools = root / "tools-src"
            tools.mkdir()
            (tools / "LeiosStoreCheckMain.class").write_bytes(b"")
            calls = []

            def runner(argv, **kw):
                calls.append(argv)
                if argv[1] == "run":
                    raise KeyboardInterrupt
                return subprocess.CompletedProcess(argv, 0, "", "")

            with patch.object(lf, "TOOLS_CLASSES", tools), \
                    patch.object(lf, "freeze_classes", lambda r, p, frozen=None: frozen.mkdir() or "cp"), \
                    patch.object(lf, "database_mounts", lambda db: []), \
                    patch.object(lf, "scala_container", lambda *a, **k: ["run", "--rm"]):
                with self.assertRaises(KeyboardInterrupt):
                    lf.store_check(SimpleNamespace(name="n"), root, [(7, "ab")], run=runner)
            self.assertEqual(calls[-1], ["docker", "rm", "-f", "n-leios-store"])
            self.assertFalse((root / "check-classes").exists())


class SelectedChainTest(unittest.TestCase):
    def test_a_roll_back_cuts_the_chain_to_its_point(self):
        r = reference((None, False), (None, False), (None, False))
        fork = {"slot": 25, "blockNo": 2, "hash": "f2"}
        events = [extended(r[0]), extended(r[1]), {"event": "extended", "block": fork},
                  {"event": "rolledBack", "from": fork, "to": {"slot": 10, "hash": "h1"}, "depth": 1},
                  extended(r[2])]
        self.assertEqual([b["hash"] for b in lf.selected_chain(events)], ["h0", "h1", "h2"])
        self.assertEqual(lf.tip_block(events), 2)

    def test_a_roll_back_to_a_point_not_on_the_chain_is_reported(self):
        r = reference((None, False), (None, False))
        chain, unknown = lf.follower_chain([extended(r[0]), extended(r[1]),
                                            {"event": "rolledBack", "to": {"slot": 3, "hash": "zz"}}])
        self.assertEqual((chain, unknown), ([], [{"slot": 3, "hash": "zz"}]))

    def test_a_roll_back_to_origin_empties_it(self):
        r = reference((None, False))
        self.assertEqual(lf.selected_chain([extended(r[0]), {"event": "rolledBack", "to": {"slot": None}}]), [])
        self.assertIsNone(lf.tip_block([]))


class RestartTest(unittest.TestCase):
    """`--follow-restart` (#1566): a restart resumes the chain its earlier run logged, the run picks a certifying
    block still within `k` of the follower's tip, and the judge reads the restart's park, forgetting and refetch."""

    def test_a_restart_resumes_the_logged_chain_less_the_blocks_it_dropped(self):
        r = reference((None, False), ("e1", False), (None, True), (None, False))
        events = [extended(b) for b in r] + [
            {"event": "volatileResumed", "resumed": 1, "dropped": 2, "millis": 3},
            extended(r[2]), extended(r[3])]
        self.assertEqual([b["hash"] for b in lf.selected_chain(events)], ["h0", "h1", "h2", "h3"])
        # a first start, which resumes nothing and drops nothing, changes nothing
        self.assertEqual(
            lf.selected_chain([{"event": "volatileResumed", "resumed": 0, "dropped": 0, "millis": 1}, extended(r[0])]),
            [{"slot": 0, "blockNo": 0, "hash": "h0"}])

    def test_the_certified_slots_are_read_from_the_reference_traces(self):
        lines = ['{"at":"t","data":{"kind":"LeiosBlockCertified","atSlot":120,"ebSlot":100,"ebHash":"eb1"}}',
                 '{"data":{"kind":"LeiosVoted"}}', "not json",
                 '{"kind":"LeiosBlockCertified","atSlot":"130","ebHash":"eb2"}']
        self.assertEqual(lt.certified_blocks(lines, False), {120: "eb1", 130: "eb2"})

    def test_the_target_is_a_certifying_block_within_k_of_the_tip(self):
        chain = [{"slot": 10 * n, "blockNo": n, "hash": f"h{n}"} for n in range(10)]
        # within k - 1 of the tip, so a tip one block further at the stop leaves it within k
        self.assertEqual([b["hash"] for b in lt.restart_target(chain, {60: "eb", 20: "old"}, 5)], ["h6"])
        self.assertEqual(lt.restart_target(chain, {50: "eb"}, 5), [])
        self.assertEqual(lt.restart_target(chain, {50: "eb"}, 6)[0]["hash"], "h5")
        self.assertEqual(lt.restart_target([], {20: "old"}, 5), [])

    def _restart(self):
        # the reference chain: e2 announced by h2, certified by h3; the first run logged h0..h4, immutable to h1
        r = reference((None, False), (None, False), ("e2", False), (None, True), (None, False))
        logged = [extended(b)["block"] for b in r]
        restart = {"logged": logged, "targets": [logged[3]]}
        after = [{"event": "immutableOpened", "tip": {"slot": 10, "blockNo": 1, "hash": "h1"}},
                 {"event": "volatileResumed", "resumed": 1, "dropped": 2, "millis": 5},
                 {"event": "forgotLeiosCertBlocks", "count": 1}, extended(r[3]), extended(r[4])]
        return r, restart, after

    def test_the_restart_verdict_needs_the_target_parked_selected_again_and_its_closure_fetched(self):
        r, restart, after = self._restart()
        store = {(20, "e2"): {"closureTxs": 4}}
        self.assertEqual(lt.restart_verdict(after, store, restart, r)["problems"], [])
        self.assertIn("is not in the store after the restart",
                      lt.restart_verdict(after, {(20, "e2"): {"closureTxs": None}}, restart, r)["problems"][0])
        forgot_none = [e | {"count": 0} if e["event"] == "forgotLeiosCertBlocks" else e for e in after]
        self.assertEqual(lt.restart_verdict(forgot_none, store, restart, r)["verdict"], "failed")

    def test_a_drop_of_another_block_than_the_target_fails(self):
        # the start dropped only h4: the target h3 stayed selected, never parked, though every count looks right
        r, restart, after = self._restart()
        other = [{"event": "immutableOpened", "tip": {"slot": 10, "blockNo": 1, "hash": "h1"}},
                 {"event": "volatileResumed", "resumed": 2, "dropped": 1, "millis": 5},
                 {"event": "forgotLeiosCertBlocks", "count": 1}, extended(r[4])]
        problems = lt.restart_verdict(other, {(20, "e2"): {"closureTxs": 4}}, restart, r)["problems"]
        self.assertTrue(any("not among the blocks the start dropped" in p for p in problems), problems)
        self.assertTrue(any("was not selected again" in p for p in problems), problems)

    def test_a_replay_that_stops_before_the_certifying_block_fails(self):
        # dropping from h2, the announcing parent, is no park at the certifying block
        r, restart, after = self._restart()
        early = [e | {"resumed": 0, "dropped": 3} if e["event"] == "volatileResumed" else e for e in after]
        early = early + [extended(r[2])]
        problems = lt.restart_verdict(early, {(20, "e2"): {"closureTxs": 4}}, restart, r)["problems"]
        self.assertTrue(any("which certifies nothing" in p for p in problems), problems)

    def _cut(self):
        # e1 announced by h1, certified by h2, immutable in the first run; e4 announced by h4, certified by h5, the
        # target. The store removed, the start cuts the immutable chain before h2, and the log h4..h6 resumes nothing
        r = reference((None, False), ("e1", False), (None, True), (None, False), ("e4", False), (None, True),
                      (None, False))
        logged = [extended(b)["block"] for b in r]
        restart = {"logged": logged, "targets": [logged[5]]}
        after = [{"event": "immutableOpened", "tip": {"slot": 10, "blockNo": 1, "hash": "h1"}},
                 {"event": "immutableIncomplete", "block": {"slot": 20, "blockNo": 2, "hash": "h2"}},
                 {"event": "volatileResumed", "resumed": 0, "dropped": 3, "millis": 5},
                 {"event": "forgotLeiosCertBlocks", "count": 1}] + [extended(b) for b in r[2:]]
        return r, restart, after

    def test_a_restart_that_cut_the_immutable_chain_at_a_certifying_block_passes(self):
        r, restart, after = self._cut()
        verdict = lt.restart_verdict(after, {(40, "e4"): {"closureTxs": 4}}, restart, r)
        self.assertEqual(verdict["problems"], [])
        self.assertEqual(verdict["cut"]["hash"], "h2")

    def test_the_log_of_a_restart_that_cut_its_immutable_chain_is_read_whole(self):
        r, restart, after = self._cut()
        first = [extended(b) for b in r]
        self.assertEqual([b["hash"] for b in lf.selected_chain(first + after)], [b["hash"] for b in r])

    def test_blocks_resumed_after_a_cut_stay_in_the_log(self):
        r, restart, after = self._cut()
        first = [extended(b) for b in r[:4]]
        resumed = [{"event": "immutableIncomplete", "block": {"slot": 20, "blockNo": 2, "hash": "h2"}},
                   {"event": "volatileResumed", "resumed": 2, "dropped": 0, "millis": 5}, extended(r[4])]
        self.assertEqual([b["hash"] for b in lf.selected_chain(first + resumed)], ["h0", "h1", "h2", "h3", "h4"])

    def test_a_restart_that_lost_an_immutable_block_or_dropped_too_few_after_its_cut_fails(self):
        r, restart, after = self._restart()
        store = {(20, "e2"): {"closureTxs": 4}}
        # the first run made h2 immutable; the start opened at h1 with no cut and resumed h2 from its log
        lost = [{"event": "immutableOpened", "tip": {"slot": 10, "blockNo": 1, "hash": "h1"}},
                {"event": "volatileResumed", "resumed": 1, "dropped": 2, "millis": 5},
                {"event": "forgotLeiosCertBlocks", "count": 1}, extended(r[3]), extended(r[4])]
        problems = lt.restart_verdict(lost, store, restart | {"immutable_slot": 20}, r)["problems"]
        self.assertTrue(any("below the immutable tip the first run left" in p for p in problems), problems)
        r, restart, after = self._cut()
        fewer = [e | {"dropped": 2} if e["event"] == "volatileResumed" else e for e in after]
        problems = lt.restart_verdict(fewer, {(40, "e4"): {"closureTxs": 4}}, restart | {"immutable_slot": 30},
                                      r)["problems"]
        self.assertTrue(any("after its cut the restart resumed 0 and dropped 2" in p for p in problems), problems)
        self.assertEqual(lt.restart_verdict(after, {(40, "e4"): {"closureTxs": 4}}, restart | {"immutable_slot": 30},
                                            r)["problems"], [])

    def test_a_restart_that_skipped_the_cut_or_opened_elsewhere_fails(self):
        r, restart, after = self._cut()
        store = {(40, "e4"): {"closureTxs": 4}}
        # no cut, though the immutable chain up to h3 holds the certifying h2
        skipped = [{"event": "immutableOpened", "tip": {"slot": 30, "blockNo": 3, "hash": "h3"}},
                   {"event": "volatileResumed", "resumed": 0, "dropped": 3, "millis": 5},
                   {"event": "forgotLeiosCertBlocks", "count": 1}] + [extended(b) for b in r[4:]]
        problems = lt.restart_verdict(skipped, store, restart, r)["problems"]
        self.assertTrue(any("the start cut nothing" in p for p in problems), problems)
        # no cut, opened below the certifying h2 that the first run had made immutable
        unreported = [e for e in after if e["event"] != "immutableIncomplete"]
        unreported = [e | {"dropped": 5} if e["event"] == "volatileResumed" else e for e in unreported]
        problems = lt.restart_verdict(unreported, store, restart | {"immutable_slot": 30}, r)["problems"]
        self.assertTrue(any("the start cut nothing" in p for p in problems), problems)
        self.assertEqual(lt.immutable_slot([{"event": "scheduledGC", "slot": 20}, {"event": "scheduledGC", "slot": 30},
                                            {"event": "extended"}]), 30)
        self.assertIsNone(lt.immutable_slot([]))
        # the cut's height, another hash
        other = [e | {"tip": {"slot": 10, "blockNo": 1, "hash": "x1"}} if e["event"] == "immutableOpened" else e
                 for e in after]
        problems = lt.restart_verdict(other, store, restart, r)["problems"]
        self.assertTrue(any("the start opened at x1" in p for p in problems), problems)

    def test_a_cut_at_a_block_that_certifies_nothing_or_a_resume_after_it_fails(self):
        r, restart, after = self._cut()
        store = {(40, "e4"): {"closureTxs": 4}}
        elsewhere = [e | {"block": {"slot": 30, "blockNo": 3, "hash": "h3"}}
                     if e["event"] == "immutableIncomplete" else e for e in after]
        problems = lt.restart_verdict(elsewhere, store, restart, r)["problems"]
        self.assertTrue(any("not at the first certifying block" in p for p in problems), problems)
        # a later certifying block, or a tip that is not the block before the cut
        later = [e | {"block": {"slot": 50, "blockNo": 5, "hash": "h5"}}
                 if e["event"] == "immutableIncomplete" else e for e in after]
        problems = lt.restart_verdict(later, store, restart, r)["problems"]
        self.assertTrue(any("not at the first certifying block" in p for p in problems), problems)
        lower = [e | {"tip": {"slot": 0, "blockNo": 0, "hash": "h0"}} if e["event"] == "immutableOpened" else e
                 for e in after]
        problems = lt.restart_verdict(lower, store, restart, r)["problems"]
        self.assertTrue(any("not at the one before its cut" in p for p in problems), problems)
        resumed = [e | {"resumed": 1, "dropped": 2} if e["event"] == "volatileResumed" else e for e in after]
        problems = lt.restart_verdict(resumed, store, restart, r)["problems"]
        self.assertTrue(any("after its cut the restart resumed 1" in p for p in problems), problems)

    def test_a_tip_is_a_target_when_k_is_one(self):
        chain = [{"slot": 10 * n, "blockNo": n, "hash": f"h{n}"} for n in range(3)]
        self.assertEqual([b["hash"] for b in lt.restart_target(chain, {20: "eb"}, 1)], ["h2"])

    def test_a_resume_that_does_not_account_for_the_logged_blocks_fails(self):
        r, restart, after = self._restart()
        short = [e | {"resumed": 0} if e["event"] == "volatileResumed" else e for e in after]
        problems = lt.restart_verdict(short, {(20, "e2"): {"closureTxs": 4}}, restart, r)["problems"]
        self.assertTrue(any("resumed 0 and dropped 2" in p for p in problems), problems)

    def test_a_target_off_the_reference_chain_fails(self):
        r, restart, after = self._restart()
        restart = restart | {"targets": [restart["logged"][4]]}
        after = after + [extended(r[4])]
        problems = lt.restart_verdict(after, {(20, "e2"): {"closureTxs": 4}}, restart, r)["problems"]
        self.assertTrue(any("is not a certifying block of the reference chain" in p for p in problems), problems)

    def test_the_restart_needs_follow_alone(self):
        for extra in ({"follow": False}, {"follow_vote": 2}, {"follow_forge": 2}):
            args = SimpleNamespace(**({"follow_restart": True, "follow": True, "follow_vote": None,
                                       "follow_forge": None} | extra))
            with self.assertRaises(SystemExit):
                lt.leios_traffic(args)

    def test_a_closure_the_run_removed_below_the_immutable_tip_is_no_problem(self):
        r = reference(("e0", False), (None, True), ("e2", False), (None, True))
        scala = [extended(b)["block"] for b in r]
        store = {(20, "e2"): {"body": True, "closureTxs": 3}}
        judged = lf.judge_follower(r, scala, store, [], [], KINDS, 5, removed_upto=1)
        self.assertFalse([p for p in judged["problems"] if "closure" in p], judged["problems"])
        strict = lf.judge_follower(r, scala, store, [], [], KINDS, 5)
        self.assertTrue([p for p in strict["problems"] if "closure of EB" in p], strict["problems"])


class RequireClassesTest(unittest.TestCase):
    """A run with a follower is refused before its cluster starts when the checkout's build lacks what it runs."""
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.tmp = pathlib.Path(tmp.name)
        self.tools = self.tmp / "tools"
        self.started = []
        for patched in (patch.object(cluster, "REPO", self.tmp), patch.object(lf, "TOOLS_CLASSES", self.tools),
                        patch.object(lt, "data_root", lambda name: self.tmp / "run"),
                        patch.object(lt, "start_reference", lambda *a, **k: self.started.append(a)),
                        patch.dict("os.environ")):
            patched.start()
            self.addCleanup(patched.stop)
        os.environ.pop("SCARAB_FOLLOW_CLASSES", None)

    def refusal(self):
        with self.assertRaises(SystemExit) as refused:
            lt.leios_traffic(SimpleNamespace(name="t", follow=True))
        self.assertEqual(self.started, [])
        self.assertFalse((self.tmp / "run").exists())
        return str(refused.exception)

    def test_no_runtime_classpath_then_no_store_check(self):
        self.assertIn("run node/runtimeClasspathFile", self.refusal())
        classes = self.tmp / "node/target/classes"
        classes.mkdir(parents=True)
        (classes / "Main.class").write_bytes(b"compiled")
        (self.tmp / "node/target/runtime-classpath.txt").write_text("/work/node/target/classes")
        self.assertIn("run tools/compile", self.refusal())
        main = self.tools / "xyz/kd5ujc/scarab/node/tools"
        main.mkdir(parents=True)
        (self.tools / "LeiosStoreCheckMain.class").write_bytes(b"compiled")
        (main / "LeiosStoreCheckMain$.class").write_bytes(b"compiled")
        self.assertIn("run tools/compile", self.refusal())
        (main / "LeiosStoreCheckMain.class").write_bytes(b"compiled")
        lf.require_classes(SimpleNamespace())

    def test_another_builds_classes_stand_in_for_the_checkouts_unless_the_store_is_checked(self):
        (self.tmp / "node/target").mkdir(parents=True)
        (self.tmp / "node/target/runtime-classpath.txt").write_text("/work/node/target/classes")
        pinned = self.tmp / "pinned"
        (pinned / "node").mkdir(parents=True)
        (pinned / "node/Main.class").write_bytes(b"compiled")
        with patch.dict("os.environ", {"SCARAB_FOLLOW_CLASSES": str(pinned)}):
            lf.require_classes(SimpleNamespace(), store_check=False)
            with self.assertRaisesRegex(SystemExit, "missing compiled classes"):
                lf.require_classes(SimpleNamespace())

    def test_leios_elections_is_refused_the_same_and_judges_no_run(self):
        with patch.object(elections, "judge_run", lambda *a: self.fail("there is no run to judge")), \
                patch.object(elections, "data_root", lambda name: self.tmp / "run"), \
                self.assertRaisesRegex(SystemExit, "run node/runtimeClasspathFile"):
            elections.leios_elections(SimpleNamespace(name="t", forger=2))

    def test_a_run_directory_made_by_another_run_meanwhile_is_not_judged(self):
        def made_meanwhile(args):
            (self.tmp / "run").mkdir()

        with patch.object(elections, "judge_run", lambda *a: self.fail("the run is another's")), \
                patch.object(elections, "data_root", lambda name: self.tmp / "run"), \
                patch.object(lf, "require_classes", made_meanwhile), patch.object(lt, "dijkstra_plan", lambda *a: None), \
                self.assertRaisesRegex(lt.NotStarted, "run exists"):
            elections.leios_elections(SimpleNamespace(name="t", forger=2, dijkstra_epoch=1, genesis_protocol_major=9))
        self.assertEqual(list((self.tmp / "run").iterdir()), [])


class NearTipTest(unittest.TestCase):
    """The wait before the ledger states are compared, on a follower whose log, process, reference and clock are stood
    in for: each query of the reference takes `query` seconds, and a sleep what it asks."""
    def wait(self, follower, reference, seconds=60.0, query=7.0, ended=None):
        logged, self.timeouts, self.now, queried = [], [], 0.0, []
        tips, references = iter(follower), iter(reference)

        def reference_tip(timeout):
            self.timeouts.append(timeout)
            self.now += query
            queried.append(ended)
            return next(references)

        def sleep(asked):
            self.now += asked

        with patch.object(lf, "problem", lambda *a: queried[-1] if queried else None), \
                patch.object(lf, "read_log", lambda path: ([], [])), \
                patch.object(lf, "tip_block", lambda events: next(tips)), \
                patch.object(lf.time, "sleep", sleep), patch.object(lf.time, "monotonic", lambda: self.now):
            result = lf.near_tip(pathlib.Path("run"), None, {}, reference_tip, seconds, logged.append)
        return result, logged, list(tips)

    def test_it_waits_until_the_follower_is_within_a_block_of_the_reference_as_it_moves(self):
        self.assertEqual(self.wait([None, 179, 184, 185, 190], [185, None, 186, 186, 186]), (None, [], [190]))
        self.assertEqual(self.timeouts, [60.0, 52.0, 44.0, 36.0])

    def test_a_follower_still_behind_is_logged_and_left_to_the_comparison(self):
        result, logged, _ = self.wait([179] * 9, [186] * 9)
        self.assertIsNone(result)
        self.assertEqual(logged, [{"followerBehind": {"tip": 179, "referenceTip": 186, "seconds": 60.0}}])
        self.assertEqual((self.timeouts[-1], self.now), (4.0, 63.0), "the last query is given the time left")

    def test_the_wait_ends_at_its_limit_and_with_no_time_left_looks_once(self):
        self.assertEqual(self.wait([179] * 3, [186] * 3, seconds=1.0, query=0.9)[0], None)
        self.assertEqual((self.timeouts, self.now), ([1.0], 1.0))
        self.assertEqual(self.wait([186], [186], seconds=0.0, query=0.5), (None, [], []))
        self.assertEqual(self.timeouts, [1.0])

    def test_a_follower_that_ended_during_the_query_failed_however_near_its_tip_is(self):
        self.assertEqual(self.wait([186], [186], ended="the follower ended with 143"),
                         ("the follower ended with 143", [], []))


class FollowEndTest(unittest.TestCase):
    """The order of the follower's end: the load's block, the reference's tip, the ledger states, the version
    queries, the refused submission, the stop."""
    def end(self, caught=None, near=None, left=100.0):
        calls = []

        def step(name, result):
            return lambda *a, **k: (calls.append(name), result)[1]

        def near_tip(root, process, kinds, reference_tip, seconds, log):
            calls.append(("near_tip", reference_tip(5), seconds))
            return near

        with patch.multiple(lf, catch_up=step("catch_up", caught), near_tip=near_tip, stop=step("stop", 143),
                            ledger_state=step("ledger_state", matched()), final_log=lambda root: ([], []),
                            version_queries=step("version_queries", QUERIED),
                            refused_submission=lambda name, root, tx, fee: (calls.append(("refused", tx, fee)), REFUSED)[1]), \
                patch.object(lt, "refused_transaction", step("build", (b"tx", None))), \
                patch.object(lt, "tip", lambda name, timeout: {"block": 190}), \
                patch.object(lt.time, "monotonic", lambda: 1000.0):
            ended = lt._follow_end(SimpleNamespace(name="t", follow_node=1, follow_catch_up=300), pathlib.Path("run"),
                                   None, {}, 180, None, lambda m: None, 1000.0 + left)
        return calls, ended

    def test_the_ledger_states_are_compared_once_the_follower_is_at_the_tip(self):
        calls, ended = self.end()
        self.assertEqual(calls, ["catch_up", ("near_tip", 190, 100.0), "ledger_state", "version_queries", "build",
                                 ("refused", b"tx", 1000), "stop"])
        self.assertEqual((ended["failure"], ended["ledgerState"], ended["versionQueries"], ended["refusedSubmission"]),
                         (None, matched(), QUERIED, REFUSED))
        self.assertEqual(self.end(left=900.0)[0][1], ("near_tip", 190, 300))
        self.assertEqual(self.end(left=-5.0)[0][1], ("near_tip", 190, 0.0))

    def test_a_follower_that_failed_is_not_compared(self):
        self.assertEqual(self.end(caught="late")[0], ["catch_up", "stop"])
        calls, ended = self.end(near="ended")
        self.assertEqual(calls, ["catch_up", ("near_tip", 190, 100.0), "stop"])
        self.assertEqual((ended["failure"], ended["ledgerState"], ended["versionQueries"], ended["refusedSubmission"]),
                         ("ended", None, None, None))


REFUSED = {"answers": {"fee-too-small": {"equal": True}}, "problems": []}
QUERIED = {"point": {"slot": 1}, "versions": {}}


class RefusedSubmissionTest(unittest.TestCase):
    """#1597: the follower's end submits a transaction both nodes refuse to both sockets; the answers judge it."""

    # the reason rc-2026w51's node 1 and the follower answered on the devnet of 2026-12-21: a fee of 1000 refused
    FEE = "8202818207818201820182008205821903e81a00028129"
    # MEMPOOL's `AllInputsAreSpent`, which the reference can answer before LEDGER runs
    SPENT = "8202818207818103"

    def submit(self, rows, tx=bytes.fromhex("84a0a0f5f6")):
        sent = {}

        def answers(open_h, open_s, items):
            sent.update(items)
            row = dict(rows)
            row["equal"] = row["reference"].get("reply") is not None and \
                row["reference"].get("reply") == row["scala"].get("reply")
            problems = [] if row["equal"] and row["reference"]["reply"].startswith("8202") else ["differ"]
            return {"fee-too-small": row}, problems

        with patch.object(lf.ntclocal, "submission_answers", answers):
            return lf.refused_submission("t", pathlib.Path("run"), tx, 1000), sent

    def replied(self, reply):
        return {"reference": {"closed": False, "reply": reply}, "scala": {"closed": False, "reply": reply}}

    def test_the_submission_is_the_signed_transaction_in_dijkstra_at_its_tag(self):
        result, sent = self.submit(self.replied(self.FEE))
        self.assertEqual(sent, {"fee-too-small": bytes.fromhex("8207d818458" "4a0a0f5f6")})
        self.assertEqual(result["problems"], [])

    def test_the_fee_refusal_is_read_from_the_reply(self):
        self.assertTrue(lf.fee_refusal(self.FEE, 1000))
        self.assertFalse(lf.fee_refusal(self.FEE, 999))
        self.assertFalse(lf.fee_refusal(self.SPENT, 1000))
        # a fee refusal beside another failure is still the fee's
        self.assertTrue(lf.fee_refusal("8202818207828103" + self.FEE[12:], 1000))
        self.assertFalse(lf.fee_refusal("82028182068182018201820082058219" "03e81a00028129", 1000))
        self.assertFalse(lf.fee_refusal("8202", 1000))
        self.assertFalse(lf.fee_refusal("zz", 1000))

    def test_equal_answers_of_another_refusal_fail(self):
        result, _ = self.submit(self.replied(self.SPENT))
        self.assertEqual(len(result["problems"]), 1)
        self.assertIn("not the fee of 1000", result["problems"][0])
        self.assertEqual(lf.submission_verdict(result)["problems"], result["problems"])

    def test_a_probe_that_never_sent_the_transaction_is_incomplete(self):
        for stage in ("open", "send"):
            rows = {"reference": {"closed": False, "stage": stage, "error": "FileNotFoundError()"},
                    "scala": {"closed": False, "reply": self.FEE}}
            result, _ = self.submit(rows)
            self.assertEqual(result["kind"], "unsent")
            verdict = lf.submission_verdict(result)
            self.assertEqual((verdict["problems"], len(verdict["incomplete"])), ([], 1))

    def test_a_node_that_closed_after_the_transaction_fails(self):
        rows = {"reference": {"closed": False, "reply": self.FEE}, "scala": {"closed": True}}
        result, _ = self.submit(rows)
        self.assertNotIn("error", result)
        self.assertEqual(lf.submission_verdict(result)["problems"], ["differ"])
        timed = {"reference": {"closed": False, "reply": self.FEE},
                 "scala": {"closed": False, "timedOut": True, "stage": "reply", "error": "Deadline()"}}
        self.assertEqual(lf.submission_verdict(self.submit(timed)[0])["problems"], ["differ"])

    def test_a_harness_error_is_a_result(self):
        def broken(open_h, open_s, items):
            raise OSError("no socket")

        with patch.object(lf.ntclocal, "submission_answers", broken):
            result = lf.refused_submission("t", pathlib.Path("run"), b"\x80", 1000)
        self.assertEqual(result["kind"], "harness")

    def test_differing_answers_fail_and_a_missing_comparison_is_incomplete(self):
        self.assertEqual(lf.submission_verdict(REFUSED), {"problems": [], "incomplete": []})
        self.assertEqual(lf.submission_verdict({"answers": {}, "problems": ["differ"]}),
                         {"problems": ["differ"], "incomplete": []})
        for result in (None, {"error": "x", "kind": "build"}):
            verdict = lf.submission_verdict(result)
            self.assertEqual(verdict["problems"], [])
            self.assertEqual(len(verdict["incomplete"]), 1)


class StoreLinesTest(unittest.TestCase):
    def test_rows_and_errors(self):
        found, errors = lf.store_lines('{"slot":7,"hash":"ab","body":true,"closureTxs":3,"closureDigest":"d"}\n'
                                       '{"slot":9,"hash":"ab","body":false,"closureTxs":null}\n'
                                       '{"slot":9,"hash":"cd","body":false,"closureTxs":null}\n'
                                       '{"error":"closed"}\nnoise\n')
        absent = {"body": False, "closureTxs": None, "closureDigest": None}
        self.assertEqual(found, {(7, "ab"): {"body": True, "closureTxs": 3, "closureDigest": "d"},
                                 (9, "ab"): absent, (9, "cd"): absent})
        self.assertEqual(errors, ['{"error":"closed"}', "noise"])


class JudgeFollowerTest(unittest.TestCase):
    def setUp(self):
        self.ref = reference((None, False), ("eb1", False), (None, True), (None, False))
        self.store = {(10, "eb1"): {"body": True, "closureTxs": 12}}

    def judge(self, scala=None, store=None, events=None, other=(), whole="matched", exit_code=143):
        scala = self.ref if scala is None else scala
        events = [extended(b) for b in scala] if events is None else events
        return lf.judge_follower(self.ref, scala, self.store if store is None else store, events, list(other), KINDS,
                                 5, whole=matched() if whole == "matched" else whole, exit_code=exit_code,
                                 monitor=matched_monitor(), queries=matched_queries())

    def test_the_reference_chain_with_its_certified_closure_passes(self):
        v = self.judge()
        self.assertEqual(v["verdict"], "passed", v["problems"])
        self.assertEqual((v["blocksFollowed"], v["announcedEbs"], v["ebClosuresHeld"], v["certifyingBlocksApplied"]),
                         (4, 1, 1, 1))
        self.assertEqual(v["certifying"], [{"block": 2, "slot": 20, "eb": "eb1", "closureTxs": 12}])

    def test_a_certified_closure_missing_from_the_store_fails(self):
        v = self.judge(store={(10, "eb1"): {"body": True, "closureTxs": None}})
        self.assertEqual(v["verdict"], "failed")
        self.assertIn("not complete in its store (body held)", v["problems"][0])

    def test_a_tip_off_the_chain_within_k_is_a_fork_at_the_stop_and_incomplete(self):
        scala = self.ref[:3] + [{"slot": 35, "blockNo": 3, "hash": "f3"}]
        v = self.judge(scala=scala)
        self.assertEqual(v["verdict"], "incomplete", v["problems"])
        self.assertEqual(v["forkAtStop"], {"blockNo": 3, "slot": 35, "hash": "f3"})
        self.assertIn("a fork at the stop", v["incomplete"][0])
        self.assertEqual(v["certifyingBlocksApplied"], 1, "the matched prefix holds the certifying block")

    def test_a_missing_certifying_block_is_neither_applied_nor_a_pass(self):
        follower = [self.ref[0], self.ref[1], self.ref[3]]
        v = self.judge(scala=follower)
        self.assertNotEqual(v["verdict"], "passed")
        self.assertIn("a gap in the follower's chain", v["incomplete"][0])
        self.assertEqual((v["certifyingBlocksApplied"], v["certifying"], v["blocksOnReferenceChain"]), (0, [], 2))

    def test_a_chain_matched_by_block_number_but_not_from_origin_is_not_a_pass(self):
        v = self.judge(scala=self.ref[1:])
        self.assertNotEqual(v["verdict"], "passed")
        self.assertEqual(v["blocksOnReferenceChain"], 0)

    def test_a_roll_back_to_a_point_not_held_is_incomplete(self):
        v = lf.judge_follower(self.ref, self.ref, self.store, [extended(b) for b in self.ref], [], KINDS, 5,
                              whole=matched(), exit_code=143, unrecognised=[{"slot": 7, "hash": "x"}])
        self.assertEqual(v["verdict"], "incomplete")
        self.assertIn("a point its log does not show it holding", v["incomplete"][0])

    def test_a_fork_deeper_than_k_fails(self):
        scala = [self.ref[0]] + [{"slot": 10 * n + 5, "blockNo": n, "hash": f"f{n}"} for n in range(1, 8)]
        v = self.judge(scala=scala)
        self.assertEqual(v["verdict"], "failed")
        self.assertIn("is not the reference's, 6 blocks below its tip", v["problems"][0])

    def test_an_error_line_or_unparsed_output_fails(self):
        events = [extended(b) for b in self.ref] + [{"event": "error", "kind": "ValidationError", "message": "m"}]
        self.assertIn("the follower logged error", self.judge(events=events)["problems"][0])
        self.assertIn("unparsed follower output", self.judge(other=["Exception in thread"])["problems"][0])

    def test_a_library_error_and_an_error_override_fail(self):
        base = [extended(b) for b in self.ref]
        library = {"event": "slf4j", "logger": "x", "level": "Error", "message": "m", "thrown": None}
        ledger = {"event": "ledgerPeers", "action": "snapshotVerificationFailed", "reason": "r"}
        for line in (library, ledger):
            v = self.judge(events=base + [line])
            self.assertEqual(v["verdict"], "failed", line)
            self.assertIn(f"the follower logged {line['event']}", v["problems"][0])
        quiet = [{"event": "slf4j", "level": "Info"}, {"event": "ledgerPeers", "action": "snapshotVerified"}]
        self.assertEqual(self.judge(events=base + quiet)["verdict"], "passed")

    def test_warnings_are_counted_not_failed(self):
        events = [extended(b) for b in self.ref] + [{"event": "reconnecting"}] * 2
        v = self.judge(events=events)
        self.assertEqual((v["verdict"], v["warnings"]), ("passed", {"reconnecting": 2}))

    def test_an_exit_other_than_the_stop_fails(self):
        self.assertIn("ended with 1", self.judge(exit_code=1)["problems"][0])

    def test_a_ledger_state_not_compared_is_incomplete_and_a_difference_fails(self):
        v = self.judge(whole={"error": "the acquired state is of era 7", "kind": "defect", "stage": "anchor-query"})
        self.assertEqual(v["verdict"], "incomplete")
        differs = matched()
        differs["answers"]["DebugNewEpochState"] = {"matched": False, "problems": ["bytes differ"]}
        self.assertEqual(self.judge(whole=differs)["verdict"], "failed")

    def test_no_certifying_block_on_the_chain_is_incomplete(self):
        v = self.judge(scala=self.ref[:2])
        self.assertEqual(v["verdict"], "incomplete")
        self.assertEqual(v["certifying"], [])

    def test_no_block_fails(self):
        self.assertIn("applied no block", self.judge(scala=[], events=[])["problems"][0])


class RefusedRequestsTest(unittest.TestCase):
    EB, OTHER = "ab" * 32, "cd" * 32
    AT = "2026-12-13T19:58:46.724213241Z"
    STARTED = {"event": "started", "at": "2026-12-13T19:50:00.1Z"}

    def line(self, error=None, port=59522, kind="LeiosInvalidRequest", **peer):
        """A reference node's line as cardano-node writes it."""
        return json.dumps({"at": self.AT, "ns": "Consensus.LeiosPeer.InvalidRequest", "sev": "Warning", "data": {
            "error": error or f"ExnLeiosUnknownBlockRequested (10, {self.EB})", "kind": kind,
            "peer": peer or {"connectionId": f"127.0.0.1:3001 127.0.0.1:{port}"}}})

    def txs(self, offsets="[0]"):
        return self.line(f"ExnLeiosUnknownTxsRequested (10, {self.EB}) {offsets}")

    def announced(self, connection=1, at="2026-12-13T19:58:46.6Z"):
        return {"event": "leiosNotifyAnnouncement", "at": at, "connection": connection}

    def offer(self, slot=10, eb=None, part="body", connection=1, at="2026-12-13T19:58:46.64Z"):
        return {"event": "leiosNotifyOffer", "at": at, "connection": connection, "slot": slot,
                "ebHash": eb or self.EB, "part": part}

    def judge(self, line, events, certifies=False, certified=frozenset(), counts=None, one_peer=True):
        ref = reference((None, False), (self.EB, False), (None, certifies))
        return lf.refused_verdict({1: lf.refused_requests([line], [3001, 3002], False)}, [self.STARTED, *events], ref,
                                  certified, counts, one_peer)

    def outcome(self, *args, **kw):
        """Which of the verdict's lists the one refusal is in."""
        v = self.judge(*args, **kw)
        self.assertEqual(sum(len(found) for found in v.values()), 1, v)
        return next(name for name, found in v.items() if found)

    def test_the_followers_refusals_are_read_and_another_nodes_left_out(self):
        got = lf.refused_requests([self.line(), self.line(port=3002), self.line(kind="LeiosBlockRequested"), "noise",
                                   "LeiosInvalidRequest cut off", self.txs("[0,3]")], [3001, 3002], False)
        block = {"at": self.AT, "slot": 10, "ebHash": self.EB}
        self.assertEqual(got, [{**block, "request": "ExnLeiosUnknownBlockRequested"},
                               {**block, "request": "ExnLeiosUnknownTxsRequested", "offsets": [0, 3]}])

    def test_a_request_for_what_the_connection_offered_is_explained(self):
        v = self.judge(self.line(), [self.announced(), self.offer()])
        self.assertEqual((v["problems"], v["incomplete"]), ([], []))
        self.assertEqual([(r["node"], r["slot"], r["ebHash"]) for r in v["explained"]], [(1, 10, self.EB)])
        # the offer's line comes after the refusal's time: the fetch logic knew the offer before its line
        late = self.offer(at="2026-12-13T19:58:46.73Z")
        self.assertEqual(self.outcome(self.line(), [self.announced(), late]), "explained")

    def test_a_request_for_what_was_not_offered_is_a_problem(self):
        for name, events in (("no offer", []), ("another slot", [self.offer(slot=11)]),
                             ("another block", [self.offer(eb=self.OTHER)]), ("the closure", [self.offer(part="closure")])):
            with self.subTest(name):
                self.assertEqual(self.outcome(self.line(), [self.announced(), *events]), "problems")
        self.assertEqual(self.outcome(self.txs(), [self.announced(), self.offer()]), "problems")
        self.assertEqual(self.outcome(self.txs(), [self.announced(), self.offer(part="closure")]), "explained")

    def test_an_offer_of_another_connection_does_not_count(self):
        before = [self.announced(at="2026-12-13T19:58:40Z"), self.offer(at="2026-12-13T19:58:40.1Z")]
        now = [self.announced(2), self.offer(slot=11, connection=2)]
        after = [self.announced(3, "2026-12-13T19:58:50Z"), self.offer(connection=3, at="2026-12-13T19:58:50.1Z")]
        self.assertEqual(self.outcome(self.line(), [*before, *now]), "problems")
        self.assertEqual(self.outcome(self.line(), [*now, *after]), "problems")
        self.assertEqual(self.outcome(self.line(), [*before, *now, self.offer(connection=2)]), "explained")
        # a restart numbers its connections from one again
        again = [self.STARTED, self.announced(), self.offer(slot=11)]
        self.assertEqual(self.outcome(self.line(), [*before, *again]), "problems")
        # nor does one count after a restart that has logged no offer of its own yet
        self.assertEqual(self.outcome(self.line(), [*before, {**self.STARTED, "at": "2026-12-13T19:58:45Z"}]),
                         "problems")

    def test_with_more_peers_every_connection_since_the_start_counts(self):
        events = [self.announced(at="2026-12-13T19:58:40Z"), self.offer(at="2026-12-13T19:58:40.1Z"),
                  self.announced(2), self.offer(slot=11, connection=2)]
        self.assertEqual(self.outcome(self.line(), events, one_peer=False), "explained")
        self.assertEqual(self.outcome(self.line(), [*events[:2], self.STARTED, *events[2:]], one_peer=False),
                         "problems")

    def test_an_offset_the_endorser_block_does_not_have_is_a_problem(self):
        counts = lf.forged_counts([json.dumps({"at": self.AT, "ns": "Consensus.LeiosKernel.BlockForged", "data": {
            "closureSize": 55372, "ebSize": 149, "hash": self.EB, "kind": "LeiosBlockForged", "numTxs": 4,
            "slot": 10}})], False)
        self.assertEqual(counts, {self.EB: 4})
        events = [self.announced(), self.offer(part="closure")]
        self.assertEqual(self.outcome(self.txs("[3]"), events, counts=counts), "explained")
        self.assertEqual(self.outcome(self.txs("[3,4]"), events, counts=counts), "problems")

    def test_an_rc_2026w50_block_certified_after_a_cut_short_on_a_fork_is_incomplete(self):
        # the certified point named by `EndorserBlockCutShort` (`leios_traces.CUT_SHORT`), not `Certifying`; the
        # lines compact, as the node writes them
        cut = json.dumps({"at": self.AT, "ns": "Forge.Loop.EndorserBlockCutShort", "data": {
            "kind": "TraceEndorserBlockCutShort", "slot": 10, "endorserBlock": self.EB}}, separators=(",", ":"))
        forged = json.dumps({"at": self.AT, "ns": "Forge.Loop.ForgedBlock", "data": {
            "kind": "TraceForgedBlock", "slot": 30, "block": "b30", "certifiedEndorserBlock": self.EB}},
            separators=(",", ":"))
        certified = lf.certified_points([cut, forged], True)
        self.assertEqual(certified, {(10, self.EB)})
        self.assertEqual(lf.certified_points([cut, forged], False), set())
        self.assertEqual(self.outcome(self.line(), [], certified=certified), "incomplete")

    def test_a_block_certified_on_a_fork_without_an_offer_is_incomplete(self):
        certified = lf.certified_points([json.dumps({"data": {"kind": "LeiosBlockCertified", "atSlot": 30, "ebSlot": 10,
                                                              "ebHash": self.EB}}), "noise LeiosBlockCertified"], False)
        self.assertEqual(certified, {(10, self.EB)})
        self.assertEqual(self.outcome(self.line(), [], certified=certified), "incomplete")
        self.assertEqual(self.outcome(self.line(), [self.announced(), self.offer()], certified=certified), "explained")
        self.assertEqual(self.outcome(self.line(), [], certified={(11, self.EB)}), "problems")

    def test_a_refusal_of_a_block_the_chain_certifies_is_incomplete(self):
        self.assertEqual(self.outcome(self.line(), [self.announced(), self.offer()], certifies=True), "incomplete")
        self.assertEqual(self.outcome(self.txs("[4]"), [], certifies=True, counts={self.EB: 4}), "problems")

    def test_what_the_follower_forged_is_read_from_its_log(self):
        events = [{"event": "leiosBlockForged", "slot": 10, "hash": self.EB, "numTxs": 4},
                  {"event": "leiosBlockCertified", "atSlot": 30, "ebSlot": 10, "ebHash": self.EB}, self.offer()]
        self.assertEqual(lf.forged_by_follower(events), ({(10, self.EB)}, {self.EB: 4}))

    def test_a_trace_without_a_peer_or_a_point_is_a_problem(self):
        for line in (self.line("ExnLeiosSomethingElse"), self.line(connection="127.0.0.1"),
                     self.line(connectionId="127.0.0.1:3001")):
            with self.subTest(line):
                self.assertEqual(self.outcome(line, [self.announced(), self.offer()]), "problems")


class CommonChainTest(unittest.TestCase):
    def test_the_part_every_node_holds(self):
        r = reference((None, False), (None, False), (None, False))
        self.assertEqual(lt.common_chain({1: r, 2: r[:2]}), r[:2])
        self.assertEqual(lt.common_chain({}), [])


class EraTest(unittest.TestCase):
    def test_dijkstra_is_admitted_only_when_asked(self):
        class Session:
            def query_raw(self, query):
                self.last_raw = cbor.enc([4, 7])

        with self.assertRaises(RuntimeError):
            ntcquery.acquired_shelley_era(Session())
        self.assertEqual(ntcquery.acquired_shelley_era(Session(), lf.LEIOS_ERAS), 7)


class CliTest(unittest.TestCase):
    def test_follow_is_off_by_default_and_names_its_node(self):
        seen = {}
        with patch.object(sys, "argv", ["devnet.py", "leios-traffic"]), \
                patch.object(cli, "run", lambda args: seen.update(vars(args))):
            cli.main()
        self.assertEqual((seen["follow"], seen["follow_node"], seen["scala_cpus"]), (False, 1, 2))
        with patch.object(sys, "argv", ["devnet.py", "leios-traffic", "--follow", "--follow-node", "2"]), \
                patch.object(cli, "run", lambda args: seen.update(vars(args))):
            cli.main()
        self.assertEqual((seen["follow"], seen["follow_node"]), (True, 2))

    def test_the_follower_runs_the_leios_build_with_its_store_and_socket(self):
        command = lf.follower_command("n", 2, 2)
        self.assertEqual(command[2:5], ["--name", "n", "follow"])
        for flag in (["--reference-build", "leios"], ["--db"], ["--local-socket"], ["--node", "2"]):
            self.assertTrue(any(command[i:i + len(flag)] == flag for i in range(len(command))), flag)

    def test_another_builds_classes_get_the_leios_builds_own_name(self):
        # classes of another build may predate the alias `leios`; they get the name the build had all along
        command = lf.follower_command("n", 2, 2, own_classes=False)
        flag = ["--reference-build", lf.refusalcorpus.LEIOS]
        self.assertTrue(any(command[i:i + 2] == flag for i in range(len(command))), command)
        self.assertNotIn("leios", command)

    def test_beside_a_release_the_follower_mirrors_that_releases_build(self):
        self.assertEqual(lf.RELEASE_BUILDS, {r.revision: "12.0" for r in NodeRelease if r.build is NodeBuild.RELEASE_12_0})
        for revision, own in itertools.product(lf.RELEASE_BUILDS, (True, False)):
            self.assertEqual((lt.committee_delay(revision), lt.samples_adaptive_endorsements(revision), TRANSLATED[revision]),
                             (3, False, True))
            release = lf.RELEASE_BUILDS[revision]
            command = lf.follower_command("n", 2, 2, own_classes=own, release=release)
            self.assertEqual(command[command.index("--reference-build") + 1], "12.0")
        with patch.object(lf, "running_reference", lambda _: ("image", "644be6202a64dda12d2d622b90a712af0aeccc6d")), \
                patch.object(lf.subprocess, "Popen", lambda command, **_: command):
            started = lf.start(SimpleNamespace(name="n", follow_node=1, scala_cpus=2, launches=[]))
        self.assertEqual(started[started.index("--reference-build") + 1], "leios")

    def test_a_forging_follower_not_running_when_the_networks_clock_starts_is_too_late(self):
        def started(at):
            return {"event": "started", "at": f"1970-01-01T00:{at}Z"}
        error, kinds = {"event": "blockNoVerdict"}, {"blockNoVerdict": "Error", "noLedgerView": "Error"}
        running, ended = SimpleNamespace(poll=lambda: None), SimpleNamespace(poll=lambda: 1)
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            (root / "genesis").mkdir()
            (root / "genesis" / "shelley-genesis.json").write_text('{"systemStart": "1970-01-01T00:01:40Z"}')
            for name, process, logs, now, late in (
                    ("in time", running, [[], [started("00:48.194249")]], 49, False),
                    ("in time, its line read after the clock's start", running, [[], [started("01:39.900")]], 109, False),
                    ("in time, then an error", running, [[started("00:48.100"), {"event": "noLedgerView"}]], 130, False),
                    ("started after the clock", running, [[started("01:40.500")]], 101, True),
                    ("not started", running, [[]], 110, True),
                    ("an error before it started", running, [[error]], 130, False),
                    ("the follower ended", ended, [[]], 130, False),
                    ("the run's time ended", running, [[]], 41, False)):
                reads, last = iter(logs), logs[-1]
                with self.subTest(name), patch.object(lf.time, "sleep"), \
                        patch.object(lf.time, "time", return_value=now), \
                        patch.object(lf.time, "monotonic", return_value=now), \
                        patch.object(lf, "problem", lambda r, p, k: lf.failing(last, k) or p.poll()), \
                        patch.object(lf, "read_log", lambda _: (next(reads), [])):
                    self.assertEqual(lf.late_start(root, process, kinds, 40 if now == 41 else 999) is not None, late)
                    self.assertEqual(list(reads), [])

    def test_a_voting_follower_listens_and_is_given_the_pools_keys(self):
        command = lf.follower_command("n", 2, 2, ("127.0.0.1:3101", "/run/voter"))
        self.assertEqual(command[-4:], ["--listen", "127.0.0.1:3101", "--voter-keys", "/run/voter"])
        self.assertNotIn("--listen", lf.follower_command("n", 2, 2))

    def test_a_forging_follower_is_not_started_as_non_producing(self):
        command = lf.follower_command("n", 2, 2, ("127.0.0.1:3101", "/run/voter"), forges=True)
        self.assertEqual(command[-5:], ["--listen", "127.0.0.1:3101", "--voter-keys", "/run/voter", "--voter-forges"])
        self.assertNotIn("--voter-forges", lf.follower_command("n", 2, 2, ("127.0.0.1:3101", "/run/voter")))
        self.assertNotIn("--trust-node", command)
        trusted = lf.follower_command("n", 2, 2, ("127.0.0.1:3101", "/run/voter"), forges=True, trust_node=True)
        self.assertEqual(trusted, command + ["--trust-node"])



LABELS = list(lf.version_query_set(7, []))
# The block point a `version_queries` run acquired, as `compare.point_json` records it
POINT = {"slot": 1, "hash": "ab" * 32}


def full_run(reference="81", scala="81", point=None):
    """A version's run of `version_queries` with every query answered, `reference` and `scala` the answers."""
    return {"point": POINT if point is None else point, "answers": {k: [reference, scala] for k in LABELS}}


def matched_queries():
    """A `version_queries` result whose answers match at both versions, at one point."""
    return {"point": POINT, "era": 7, "versions": {str(v): full_run() for v in lf.QUERY_VERSIONS}}


# The reference's example Dijkstra transaction (ouroboros-consensus ee9649b0, the `GenTx_Dijkstra` golden of
# `CardanoNodeToClientVersion19`): its mempool form, and its block form with the flag `true`
EXAMPLE_MEMPOOL = bytes.fromhex("83a300d901028001800200a0f6")
EXAMPLE_BLOCK = bytes.fromhex("84a300d901028001800200a0f6f5")


def next_tx_reply(tx):
    """The raw `[6, [7, #6.24(tx)]]` reply (hex) of a Dijkstra transaction's bytes."""
    return (b"\x82\x06" + cbor.enc([7, cbor.Tag(24, tx)])).hex()


def matched_monitor():
    """A `monitor_comparison` result whose replies match: the example in its block form on both nodes."""
    return {"txId": ntclocal.raw_tx_id(EXAMPLE_MEMPOOL).hex(), "scala": [next_tx_reply(EXAMPLE_BLOCK)],
            "reference": [next_tx_reply(EXAMPLE_BLOCK)]}


class MonitorVerdictTest(unittest.TestCase):
    """`monitor_verdict` and the judge's use of it (#1873)."""

    def result(self, scala, reference):
        return {"txId": ntclocal.raw_tx_id(EXAMPLE_MEMPOOL).hex(), "scala": scala, "reference": reference}

    def test_the_same_block_form_on_both_nodes_matches(self):
        v = lf.monitor_verdict(self.result([next_tx_reply(EXAMPLE_BLOCK)], [next_tx_reply(EXAMPLE_BLOCK)]))
        self.assertEqual(v["status"], "matched", v)
        self.assertEqual((v["detail"]["era"], v["detail"]["blockForm"], v["detail"]["flag"]), (7, True, "f5"))

    def test_the_id_is_read_from_either_form(self):
        self.assertEqual(ntclocal.tx_id(bytes.fromhex(next_tx_reply(EXAMPLE_BLOCK))[2:]),
                         ntclocal.tx_id(bytes.fromhex(next_tx_reply(EXAMPLE_MEMPOOL))[2:]))

    def test_the_mempool_form_against_the_block_form_differs(self):
        v = lf.monitor_verdict(self.result([next_tx_reply(EXAMPLE_MEMPOOL)], [next_tx_reply(EXAMPLE_BLOCK)]))
        self.assertEqual(v["status"], "differs")

    def test_a_transaction_one_node_did_not_list_is_not_compared(self):
        v = lf.monitor_verdict(self.result([next_tx_reply(EXAMPLE_BLOCK)], []))
        self.assertEqual(v, {"status": "not compared", "detail": {"txId": self.result([], [])["txId"],
                                                                  "notListedBy": ["reference"]}})
        self.assertEqual(lf.monitor_verdict({"error": "x"})["status"], "not compared")
        self.assertEqual(lf.monitor_verdict(None)["status"], "not compared")

    def judge(self, monitor):
        ref = reference((None, False), ("eb1", False), (None, True), (None, False))
        return lf.judge_follower(ref, ref, {(10, "eb1"): {"body": True, "closureTxs": 12}},
                                 [extended(b) for b in ref], [], KINDS, 5, whole=matched(), exit_code=143,
                                 monitor=monitor, queries=matched_queries())

    def test_the_judge_fails_a_difference_and_does_not_pass_an_uncompared_monitor(self):
        same = self.result([next_tx_reply(EXAMPLE_BLOCK)], [next_tx_reply(EXAMPLE_BLOCK)])
        self.assertEqual(self.judge(same)["verdict"], "passed")
        differs = self.result([next_tx_reply(EXAMPLE_MEMPOOL)], [next_tx_reply(EXAMPLE_BLOCK)])
        self.assertEqual(self.judge(differs)["verdict"], "failed")
        self.assertEqual(self.judge({"error": "x"})["verdict"], "incomplete")
        # no comparison made is no pass either (CNF-2)
        self.assertEqual(self.judge(None)["txMonitor"], {"status": "not compared", "detail": "not asked"})
        self.assertEqual(self.judge(None)["verdict"], "incomplete")

    def test_a_malformed_follower_reply_is_a_difference_kept_and_never_raises(self):
        untagged = (b"\x82\x06" + cbor.enc([7, EXAMPLE_BLOCK])).hex()  # the item without its tag 24
        v = lf.monitor_verdict(self.result([untagged], [next_tx_reply(EXAMPLE_BLOCK)]))
        self.assertEqual(v["status"], "differs")
        self.assertEqual(v["detail"]["malformedScalaReplies"], [untagged])
        self.assertEqual(self.judge(self.result([untagged], [next_tx_reply(EXAMPLE_BLOCK)]))["verdict"], "failed")
        # the reference's malformed reply: no comparison, not a pass
        w = lf.monitor_verdict(self.result([next_tx_reply(EXAMPLE_BLOCK)], ["8206"]))
        self.assertEqual((w["status"], w["detail"]["malformedReferenceReplies"]), ("not compared", ["8206"]))

    def test_a_load_transaction_counts_as_delivered_only_if_the_reference_holds_it(self):
        listed = self.result([next_tx_reply(EXAMPLE_BLOCK)], [next_tx_reply(EXAMPLE_BLOCK)])
        self.assertTrue(lf.delivered(listed | {"referenceSubmission": "8202"}))  # refused, but listed
        unlisted = self.result([next_tx_reply(EXAMPLE_BLOCK)], [])
        self.assertTrue(lf.delivered(unlisted | {"referenceSubmission": "accepted"}))
        self.assertFalse(lf.delivered(unlisted | {"referenceSubmission": "8202"}))
        self.assertFalse(lf.delivered({"error": "x", "txId": listed["txId"]}))
        self.assertFalse(lf.delivered({"skipped": "no socket"}))

    def test_a_reply_not_in_tag_24_is_malformed_whatever_transaction_it_carries(self):
        other = bytes.fromhex("84a300d901028001800201a0f6f5")  # another transaction: a fee of 1
        tag25 = (b"\x82\x06" + cbor.enc([7, cbor.Tag(25, other)])).hex()
        trailing = next_tx_reply(EXAMPLE_BLOCK) + "00"
        for bad in (tag25, trailing):
            v = lf.monitor_verdict(self.result([bad, next_tx_reply(EXAMPLE_BLOCK)], [next_tx_reply(EXAMPLE_BLOCK)]))
            self.assertEqual((v["status"], v["detail"]["malformedScalaReplies"]), ("differs", [bad]))

    def test_a_transaction_listed_twice_is_not_matched(self):
        twice = [next_tx_reply(EXAMPLE_MEMPOOL), next_tx_reply(EXAMPLE_BLOCK)]
        v = lf.monitor_verdict(self.result(twice, [next_tx_reply(EXAMPLE_BLOCK)]))
        self.assertEqual((v["status"], v["detail"]["repeatedByScala"]), ("differs", twice))
        w = lf.monitor_verdict(self.result([next_tx_reply(EXAMPLE_BLOCK)], [next_tx_reply(EXAMPLE_BLOCK)] * 2))
        self.assertEqual(w["status"], "not compared")

    def test_what_was_recorded_before_a_later_error_is_kept(self):
        untagged = (b"\x82\x06" + cbor.enc([7, EXAMPLE_BLOCK])).hex()
        txid = self.result([], [])["txId"]
        # the reference accepted the transaction, then its walk timed out: delivered, and the follower's malformed
        # reply still fails the comparison
        late = {"txId": txid, "scala": [untagged], "referenceSubmission": "accepted", "error": "Deadline()"}
        self.assertTrue(lf.delivered(late))
        self.assertEqual(lf.monitor_verdict(late)["status"], "differs")
        # the same with a well-formed reply: not compared, the error kept
        v = lf.monitor_verdict(late | {"scala": [next_tx_reply(EXAMPLE_BLOCK)]})
        self.assertEqual((v["status"], v["detail"]["error"]), ("not compared", "Deadline()"))
        # both walks made, the release failing after them: compared
        done = self.result([next_tx_reply(EXAMPLE_BLOCK)], [next_tx_reply(EXAMPLE_BLOCK)]) | {"error": "release"}
        self.assertEqual(lf.monitor_verdict(done)["status"], "matched")


class VersionQueriesTest(unittest.TestCase):
    """`queries_verdict`, `version_query_set`, `version_queries` and the judge's use of them (#1810)."""

    def result(self, **versions):
        return {"point": POINT, "era": 7, "versions": versions}

    def test_every_query_equal_at_both_versions_at_one_point_matches(self):
        v = lf.queries_verdict(matched_queries())
        self.assertEqual(v["status"], "matched", v)
        self.assertEqual(v["detail"]["queries"]["24"], LABELS)
        self.assertEqual(len(LABELS), 9)

    def test_a_different_answer_at_one_version_differs(self):
        v = lf.queries_verdict(self.result(**{"24": full_run("81a0", "81a1"), "23": full_run()}))
        self.assertEqual(v["status"], "differs")
        self.assertEqual(sorted(v["detail"]), sorted(f"24/{k}" for k in LABELS))

    def test_a_seen_difference_wins_over_a_later_failure(self):
        seen = {"answers": {"GetLeiosCommittee": ["81a0", "81a1"]}}
        v = lf.queries_verdict(self.result(**{"24": seen}) | {"error": "Deadline()"})
        self.assertEqual((v["status"], list(v["detail"])), ("differs", ["24/GetLeiosCommittee"]))

    def test_anything_short_of_every_query_at_both_versions_is_not_compared(self):
        missing_one = full_run()
        del missing_one["answers"]["GetPoolState"]
        unpointed = {"answers": full_run()["answers"]}
        elsewhere = {"slot": 2, "hash": "cd" * 32}
        for result in (self.result(**{"23": full_run()}),
                       self.result(**{"24": full_run(), "23": missing_one}),
                       self.result(**{"24": {"answers": {}}, "23": {"answers": {}}}),
                       self.result(**{"24": full_run(), "23": full_run(point={"slot": 2})}),
                       # no point recorded, or every session at a point other than the one acquired
                       {"era": 7, "versions": {"24": unpointed, "23": unpointed}},
                       self.result(**{"24": full_run(point=elsewhere), "23": full_run(point=elsewhere)}),
                       matched_queries() | {"point": {"unparsed": "[]"}},
                       matched_queries() | {"error": "x"},
                       {"versions": {}, "error": "x"},
                       {"skipped": "no socket"},
                       None):
            self.assertEqual(lf.queries_verdict(result)["status"], "not compared", result)
        detail = lf.queries_verdict(self.result(**{"24": full_run(), "23": missing_one}))["detail"]
        self.assertEqual(detail["missing"], {"23": ["GetPoolState"]})

    def test_the_query_set_asks_the_leios_queries_and_the_genesis_in_both_forms(self):
        asked = lf.version_query_set(7, [b"\x02", b"\x01"])
        self.assertEqual(asked["GetLeiosCommittee"], [0, [0, [7, [41]]]])
        self.assertEqual(asked["GetStakePoolState"], [0, [0, [7, [40, [], False]]]])
        self.assertEqual((asked["GetPoolDistr2"], asked["GetStakeDistribution2"]),
                         ([0, [0, [7, [36, []]]]], [0, [0, [7, [37]]]]))
        self.assertEqual(asked["GetCBOR(GetGenesisConfig)"], [0, [0, [7, [9, [11]]]]])
        params = asked["GetStakePoolParams"][1][1][1]
        self.assertEqual((params[0], params[1].tag, params[1].value), (17, 258, [b"\x01", b"\x02"]))

    def test_the_sessions_share_one_point_and_completed_pairs_survive_a_failure(self):
        acquired, asked = [], []

        class Session:
            last_raw = b""

            def __init__(self, container, *_, **kw):
                self.node, self.version = ("reference" if container else "scala"), kw["version"]

            def __enter__(self):
                return self

            def __exit__(self, *_):
                return False

            def acquire(self, point=None):
                acquired.append((self.node, self.version, point))

            def query_raw(self, q):
                return [[b"\x01"]] if q != [3] else [5, b"h"]

        def ask(session, q):
            label = next(k for k, v in lf.version_query_set(7, [b"\x01"]).items() if cbor.enc(v) == cbor.enc(q))
            asked.append((session.node, session.version, label))
            if (session.version, label) == (23, "GetPoolState"):
                raise ntcquery.Deadline()
            return b"\x81"

        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d)
            sock = lf.SINGLE_FOLLOWER.directory(root, "scala-sock")
            sock.mkdir()
            (sock / "node.socket").touch()
            with patch.object(lf.ntcquery, "LocalStateQuery", Session), \
                    patch.object(lf.ntcquery, "chain_point", return_value=[5, "h"]), \
                    patch.object(lf.ntcquery, "acquired_shelley_era", return_value=7), \
                    patch.object(lf.compare, "ask_raw", ask), \
                    patch.object(lf.compare, "point_json", return_value={"slot": 5}), \
                    patch.object(lf.compare, "reference_socket", return_value="/sock"), \
                    patch.object(lf, "ref", return_value="ref"):
                result = lf.version_queries("n", root)
        # the first session takes the follower's tip; every other session acquires that point
        self.assertEqual(acquired[0], ("scala", 24, None))
        self.assertTrue(all(point == [5, "h"] for _, _, point in acquired[1:]), acquired)
        self.assertEqual({v: r["point"] for v, r in result["versions"].items()}, {"24": {"slot": 5}, "23": {"slot": 5}},
                         result)
        # the pairs completed before the failure stay, and the result is not a pass
        self.assertEqual(list(result["versions"]["24"]["answers"]), LABELS)
        self.assertEqual(list(result["versions"]["23"]["answers"]), LABELS[:LABELS.index("GetPoolState")])
        self.assertIn("Deadline", result["error"])
        self.assertEqual(lf.queries_verdict(result)["status"], "not compared")

    def test_the_judge_fails_a_difference_and_does_not_pass_an_uncompared_query(self):
        ref = reference((None, False), ("eb1", False), (None, True), (None, False))

        def judge(queries):
            return lf.judge_follower(ref, ref, {(10, "eb1"): {"body": True, "closureTxs": 12}},
                                     [extended(b) for b in ref], [], KINDS, 5, whole=matched(), exit_code=143,
                                     monitor=matched_monitor(), queries=queries)
        self.assertEqual(judge(matched_queries())["verdict"], "passed")
        differs = self.result(**{"24": full_run("81", "80"), "23": full_run()})
        self.assertEqual(judge(differs)["verdict"], "failed")
        self.assertEqual(judge({"versions": {}, "error": "x"})["verdict"], "incomplete")
        # no comparison made is no pass either (CNF-2)
        self.assertEqual(judge(None)["versionQueries"], {"status": "not compared", "detail": "not asked"})
        self.assertEqual(judge(None)["verdict"], "incomplete")


class ContainerTest(unittest.TestCase):
    """Only a container the run started is stopped or removed, whatever another one is called."""

    def run_docker(self, args):
        calls = []

        def docker(*command, **_):
            calls.append(command)
            token = command[-1].rpartition("=")[2]
            return mock.Mock(stdout=f"cid-{token}\n" if command[0] == "ps" else "")
        with mock.patch.object(lf, "docker", side_effect=docker):
            lf.remove(args)
        return calls

    def test_a_run_that_started_no_follower_touches_no_container(self):
        self.assertEqual(self.run_docker(SimpleNamespace(launches=[])), [])

    def test_the_containers_of_the_runs_launches_are_removed_by_their_ids(self):
        ended = mock.Mock(poll=lambda: 0)
        calls = self.run_docker(SimpleNamespace(launches=[("t1", ended), ("t2", ended)]))
        self.assertEqual([c[-1] for c in calls[:2]], [f"label={lf.LABEL}.launch=t{n}" for n in (1, 2)])
        self.assertEqual(calls[2:], [("rm", "-f", "cid-t1", "cid-t2")])
        ended.terminate.assert_not_called()

    def test_a_follower_still_starting_is_ended_before_its_container_is_looked_for(self):
        order = []
        starting = mock.Mock(poll=lambda: None)
        starting.terminate.side_effect = lambda: order.append("terminate")
        starting.wait.side_effect = lambda timeout=None: order.append("wait")
        with mock.patch.object(lf, "docker", side_effect=lambda *a, **k: order.append(a[0]) or mock.Mock(stdout="")):
            lf.remove(SimpleNamespace(launches=[("t1", starting)]))
        self.assertEqual(order, ["terminate", "wait", "ps"])

    def test_the_launch_token_a_start_keeps_is_the_one_follow_is_given(self):
        args = SimpleNamespace(name="n", follow_node=1, scala_cpus=2, launches=[])
        with mock.patch.object(lf.subprocess, "Popen") as popen, \
                mock.patch.object(lf, "running_reference", return_value=("image", "revision")):
            process = lf.start(args)
        self.assertEqual(args.launches, [(popen.call_args.kwargs["env"][lf.STANDALONE_TOKEN_ENV], process)])


if __name__ == "__main__":
    unittest.main()
