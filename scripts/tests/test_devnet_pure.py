# SPDX-License-Identifier: Apache-2.0
"""Unit tests for the pure parts of the devnet package (no Docker, stdlib unittest).

Run from the repository root:  python3 -m unittest discover -s scripts/tests -v
"""
import contextlib
import io
import json
import os
import pathlib
import shutil
import subprocess
import sys
import tempfile
import textwrap
import types
import unittest
from unittest.mock import patch
from fractions import Fraction

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

from devnet import load as load_tool  # noqa: E402
from devnet import cbor, cluster, compare, encoding, eraload, eratx, eraview, follower, govextra, govview, ntccases, ntccli, ntclocal, ntcqueries, ntcquery, refused_fixture, refusaltext, util  # noqa: E402
from devnet.scenarios import e2e as e2e_scenario  # noqa: E402
from devnet.scenarios import peercut
from devnet.scenarios import ntc  # noqa: E402
from devnet.scenarios import pool, pool_eras  # noqa: E402
from devnet.scenarios import relay as relay_scenario  # noqa: E402

RFC8032_SEED = bytes.fromhex("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60")
RFC8032_PUB = "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a"
RFC8032_SIG = ("e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33bacc61e39701cf9b46b"
               "d25bf5f0595bbe24655141438e7a100b")


def bech32_text(hrp, data):
    """Encode bytes as the bech32 data part with a dummy checksum (the decoder ignores the checksum)."""
    acc = int.from_bytes(data, "big")
    bits = len(data) * 8
    pad = (-bits) % 5
    acc <<= pad
    chars = [encoding.BECH32[(acc >> (5 * i)) & 31] for i in reversed(range((bits + pad) // 5))]
    return hrp + "1" + "".join(chars) + "qqqqqq"


class BurstLoadTest(unittest.TestCase):
    """`load --mode parallel`: every transaction of a burst is submitted at once, and each one's
    outcome is read back by file."""

    def test_every_file_is_submitted_concurrently_and_reported(self):
        script = load_tool.submit_all_script(["/l/a.signed", "/l/b.signed"])
        self.assertEqual(script.count("transaction submit"), 2)
        self.assertEqual(script.count(") &"), 2)
        self.assertTrue(script.endswith(" wait"))
        # five files, two at a time: three groups, each waited for before the next starts
        grouped = load_tool.submit_all_script([f"/l/{i}.signed" for i in range(5)], parallelism=2)
        self.assertEqual(grouped.count(" wait"), 3)
        self.assertEqual(grouped.count(") &"), 5)
        self.assertIn('echo "ok /l/a.signed"', script)
        self.assertIn('echo "fail /l/b.signed', script)
        # a full socket backlog is tried again; any other error ends the file's attempts
        self.assertEqual(script.count("grep -q 'resource exhausted'"), 2)
        self.assertIn("$(seq 10)", script)

    def test_results_split_accepted_and_refused(self):
        ok, failed = load_tool.submit_results(
            "ok /l/a.signed\nfail /l/b.signed Command failed: BadInputsUTxO \nnoise\n")
        self.assertEqual(ok, ["/l/a.signed"])
        self.assertEqual(failed, {"/l/b.signed": "Command failed: BadInputsUTxO"})

    def test_a_file_the_script_reports_nothing_of_is_refused(self):
        # a submission that ended before its last file (a `docker exec` that failed) counts every file
        result = types.SimpleNamespace(stdout="ok /l/a.signed\nfail /l/b.signed BadInputsUTxO\n", returncode=126,
                                       stderr="OCI runtime exec failed\n")
        ok, failed = load_tool.submission_outcomes(["/l/a.signed", "/l/b.signed", "/l/c.signed"], result)
        self.assertEqual(ok, ["/l/a.signed"])
        self.assertEqual(failed, {"/l/b.signed": "BadInputsUTxO",
                                  "/l/c.signed": "no result (exit 126): OCI runtime exec failed"})

    def test_a_script_longer_than_one_argument_runs_from_a_file(self):
        calls, uploads = [], []
        def docker(*args, **kwargs):
            calls.append(args)
            return types.SimpleNamespace(stdout="", returncode=0, stderr="")
        def upload(command, **kwargs):
            uploads.append((command, kwargs))
            return types.SimpleNamespace(stdout="", returncode=0, stderr="")
        files = [f"/work/leios-load/t{i}.tx" for i in range(335)]
        long_script = load_tool.submit_all_script(files)
        # 335 files of small load transactions: about 149 KB, over the 128 KiB `docker exec` takes in one argument
        self.assertGreater(len(long_script.encode()), 128 * 1024)
        with patch.object(util, "docker", side_effect=docker), patch.object(util.subprocess, "run", side_effect=upload):
            util.in_ref("n", "echo short")
            util.in_ref("n", long_script, timeout=120)
        self.assertEqual(calls[0], ("exec", "n-ref", "/bin/sh", "-c", "echo short"))
        (command, kwargs), = uploads
        self.assertEqual(command[:4], ["docker", "exec", "-i", "n-ref"])
        self.assertEqual((kwargs["input"], kwargs["timeout"]), (long_script, 120))
        path = command[-1].removeprefix("cat > ")
        self.assertEqual(calls[1][:4], ("exec", "n-ref", "/bin/sh", "-c"))
        self.assertIn(f"/bin/sh {path}", calls[1][4])
        self.assertIn(f"rm -f {path}", calls[1][4])
        self.assertTrue(all(len(a.encode()) <= util.SCRIPT_ARGUMENT_BYTES for c in calls for a in c))

    def test_a_failed_upload_is_the_callers_to_read_and_its_files_are_refused(self):
        calls = []
        def docker(*args, **kwargs):
            calls.append(args)
            return types.SimpleNamespace(stdout="", returncode=0, stderr="")
        failed = types.SimpleNamespace(stdout="", returncode=1, stderr="no space left on device")
        files = [f"/work/leios-load/t{i}.tx" for i in range(335)]
        script = load_tool.submit_all_script(files)
        with patch.object(util, "docker", side_effect=docker), patch.object(util.subprocess, "run", return_value=failed):
            result = util.in_ref("n", script, check=False)
            with self.assertRaises(SystemExit):
                util.in_ref("n", script)
        # the partial file is removed, and the script never runs
        self.assertTrue(all(c[:3] == ("exec", "n-ref", "rm") for c in calls))
        ok, refused = load_tool.submission_outcomes(files, result)
        self.assertEqual(ok, [])
        self.assertEqual(set(refused), set(files))
        self.assertEqual(refused[files[0]], "no result (exit 1): no space left on device")

    def test_funding_takes_the_largest_outputs_that_cover_the_burst(self):
        held = {f"t#{i}": {"value": {"lovelace": 5_000_000}} for i in range(1000)}
        held["big#0"] = {"value": {"lovelace": 400_000_000}}
        self.assertEqual(load_tool.funding_inputs(held, 300_000_000), ["big#0"])
        # many small outputs: never more than the bound, and None when they cannot cover it
        chosen = load_tool.funding_inputs({k: v for k, v in held.items() if k != "big#0"}, 150_000_000)
        self.assertEqual(len(chosen), 30)
        self.assertIsNone(load_tool.funding_inputs({k: v for k, v in held.items() if k != "big#0"}, 300_000_000))

    def test_cli_offers_the_mode_and_the_burst_options(self):
        entry = pathlib.Path(__file__).resolve().parents[1] / "devnet.py"
        out = subprocess.run([sys.executable, "-I", str(entry), "load", "--help"],
                             capture_output=True, text=True, check=True).stdout
        for option in ("--mode {sequential,parallel}", "--burst-size", "--bursts", "--burst-amount",
                       "--burst-parallelism"):
            self.assertIn(option, out)


class FollowerCommandTest(unittest.TestCase):
    def test_explicit_cpu_limit_reaches_child_cli_without_changing_oracle_option(self):
        with patch.object(follower.subprocess, "Popen") as launch:
            follower.start_follower("audit", pathlib.Path("/tmp/audit"), oracle=True, scala_cpus=4)
        self.assertEqual(launch.call_args.args[0], [
            sys.executable, str(follower.ENTRY), "--name", "audit", "follow",
            "--dump-state", "--scala-cpus", "4"])

    def test_omitted_cpu_limit_preserves_child_cli_default(self):
        with patch.object(follower.subprocess, "Popen") as launch:
            follower.start_follower("audit", pathlib.Path("/tmp/audit"))
        self.assertEqual(launch.call_args.args[0], [
            sys.executable, str(follower.ENTRY), "--name", "audit", "follow"])


class RenameFallbackTest(unittest.TestCase):
    def test_data_dir_prefers_the_variables_then_the_new_default(self):
        told = []
        self.assertEqual(util.data_dir({"SCARAB_DATA_DIR": "/a", "CSL_DATA_DIR": "/b"}, lambda p: True, told.append), pathlib.Path("/a"))
        self.assertEqual(util.data_dir({"CSL_DATA_DIR": "/b"}, lambda p: True, told.append), pathlib.Path("/b"))
        self.assertEqual(util.data_dir({}, lambda p: True, told.append), pathlib.Path("/tmp/scarab"))
        self.assertEqual(util.data_dir({}, lambda p: False, told.append), pathlib.Path("/tmp/scarab"))
        self.assertEqual(told, [])

    def test_data_dir_falls_back_to_the_old_directory_with_a_notice(self):
        told = []
        old = pathlib.Path("/tmp/cardano-scala-lab")
        self.assertEqual(util.data_dir({}, lambda p: p == old, told.append), old)
        self.assertEqual(len(told), 1)

    def test_jdk_image_falls_back_only_when_just_the_old_tag_exists(self):
        self.assertEqual(util.jdk_image(lambda tag: True), "scarab-jdk:local")
        self.assertEqual(util.jdk_image(lambda tag: False), "scarab-jdk:local")
        self.assertEqual(util.jdk_image(lambda tag: tag == "cardano-scala-jdk:local"), "cardano-scala-jdk:local")


class EraPlanTest(unittest.TestCase):
    def test_the_default_plan_walks_to_conway(self):
        args = types.SimpleNamespace(shelley_epochs=1)
        self.assertEqual(cluster.era_plan(args), cluster.ERA_PLAN)
        config = cluster.place_hard_forks({"TestConwayHardForkAtEpoch": 0}, cluster.era_plan(args), 1)
        self.assertEqual(config["TestBabbageHardForkAtEpoch"], 6)
        self.assertEqual(config["TestConwayHardForkAtEpoch"], 8)

    def test_a_final_era_ends_the_plan_and_places_no_later_hard_fork(self):
        args = types.SimpleNamespace(shelley_epochs=1, final_era="babbage")
        plan = cluster.era_plan(args)
        self.assertEqual(plan[-1], ("babbage", 8))
        self.assertEqual(plan, cluster.ERA_PLAN[:-1])
        config = cluster.place_hard_forks({"TestConwayHardForkAtEpoch": 0, "Protocol": "Cardano"}, plan, 1)
        self.assertNotIn("TestConwayHardForkAtEpoch", config)
        self.assertEqual(config["TestBabbageHardForkAtEpoch"], 6)
        self.assertEqual(config["Protocol"], "Cardano")


class EraWalkTest(unittest.TestCase):
    """The era walk follows its plan or ends with `EraWalkFailed`; it never waits for an epoch that has passed (#1113).
    The driver is built by its own constructor with the reference's commands stubbed, the tips come from a list, the
    clock is a counter advanced by the walk's own pauses, and a walk that has not ended after `LIMIT` reads fails the
    test instead of hanging it."""

    LIMIT = 1_000
    PROTOCOL = types.SimpleNamespace(stdout=json.dumps({"protocolVersion": {"major": 2}}))

    class Clock:
        def __init__(self):
            self.now = 0.0

        def __call__(self):
            return self.now

        def pause(self, seconds):
            self.now += seconds

    def driver(self, shelley_epochs=1):
        args = types.SimpleNamespace(name="n", byron_epochs=1, shelley_epochs=shelley_epochs, active_slots_coeff=0.1,
                                     stall_seconds=90)
        shelley = {"protocolParams": {"keyDeposit": 0, "poolDeposit": 0}, "epochLength": 500}
        with patch.object(cluster, "in_ref", return_value=self.PROTOCOL):
            driver = cluster.EraDriver(args, shelley)
        driver.setup_pools = lambda era: None
        driver.propose = lambda *a, **k: None
        return driver

    @staticmethod
    def tip(driver, epoch, block):
        index = epoch - driver.args.byron_epochs
        era = "byron" if index < 0 else driver.plan[min(index, len(driver.plan) - 1)][0]
        return {"era": era.capitalize(), "epoch": epoch, "slot": epoch * 500 + 10, "slotInEpoch": 10,
                "block": block, "hash": f"h{block}"}

    def run_walk(self, driver, reads, bound=10_000, grows=True):
        """Walk over `reads` (tips, or exceptions to raise); past their end the last one repeats, its block growing
        when `grows`."""
        clock, count = self.Clock(), [0]

        def read_tip():
            count[0] += 1
            if count[0] > self.LIMIT:
                raise AssertionError(f"the walk did not end after {self.LIMIT} reads, at {clock.now} s")
            item = reads[min(count[0], len(reads)) - 1]
            if isinstance(item, BaseException):
                raise item
            return dict(item, block=item["block"] + (max(0, count[0] - len(reads)) if grows else 0))
        with patch.object(cluster, "in_ref", return_value=self.PROTOCOL), contextlib.redirect_stdout(io.StringIO()):
            cluster.walk(driver.args, driver, read_tip, bound, clock=clock, pause=clock.pause)
        return clock

    def test_a_walk_that_sees_every_planned_epoch_ends_at_the_first_conway_block(self):
        driver = self.driver()
        self.run_walk(driver, [self.tip(driver, e, e) for e in range(0, 9)])
        self.assertEqual(driver.timeline[-1]["era"], "conway")
        self.assertEqual(driver.timeline[-1]["epoch"], 8)
        self.assertEqual(driver.protocol[8], 2)  # the stubbed reference's answer, recorded for the first Conway epoch

    def test_an_epoch_with_nothing_to_do_may_pass_unseen(self):
        # four Shelley epochs: the first sets up the pools, the second ends the overlay, the third does nothing and
        # the fourth proposes Allegra's version; missing the third loses nothing
        driver = self.driver(shelley_epochs=4)
        self.assertFalse(driver.acts_in(2))
        last = driver.args.byron_epochs + len(driver.plan) - 1
        self.run_walk(driver, [self.tip(driver, e, e) for e in range(0, last + 1) if e != 3])
        self.assertEqual(driver.timeline[-1], {**driver.timeline[-1], "era": "conway", "epoch": last})

    def test_a_walk_that_misses_the_first_conway_epoch_ends_with_its_reason(self):
        # the tip could not be read for all of epoch 8, the planned first Conway epoch: the next tip read is in epoch 9
        driver = self.driver()
        with self.assertRaises(cluster.EraWalkFailed) as raised:
            self.run_walk(driver, [self.tip(driver, e, e) for e in range(0, 8)] + [self.tip(driver, 9, 9)])
        self.assertIn("missed planned epoch 8", str(raised.exception))

    def test_a_walk_that_misses_an_epoch_it_must_act_in_ends_at_the_next_tip(self):
        driver = self.driver()
        self.assertTrue(driver.acts_in(2))  # epoch 3 proposes Mary's version
        with self.assertRaises(cluster.EraWalkFailed) as raised:
            self.run_walk(driver, [self.tip(driver, e, e) for e in (0, 1, 2, 4)])
        self.assertIn("missed planned epoch 3", str(raised.exception))

    def test_a_tip_that_cannot_be_read_ends_the_walk_after_the_stall_bound(self):
        driver = self.driver()
        with self.assertRaises(cluster.EraWalkFailed) as raised:
            self.run_walk(driver, [self.tip(driver, 0, 0), self.tip(driver, 1, 1),
                                   SystemExit("cardano-cli query tip failed")])
        self.assertIn("no tip could be read for 90 s", str(raised.exception))

    def test_a_chain_that_stops_growing_still_ends_the_walk(self):
        driver = self.driver()
        with self.assertRaises(cluster.EraWalkFailed) as raised:
            self.run_walk(driver, [self.tip(driver, 1, 1)], grows=False)
        self.assertIn("no new block for 90 s", str(raised.exception))

    def test_a_walk_whose_tips_never_advance_the_plan_ends_at_its_bound(self):
        # the block number keeps changing (a fork switching back and forth), so neither stall check fires
        driver = self.driver()
        reads = [self.tip(driver, 1, b % 2) for b in range(self.LIMIT)]
        with self.assertRaises(cluster.EraWalkFailed) as raised:
            self.run_walk(driver, reads, bound=120)
        self.assertIn("did not finish within 120 s", str(raised.exception))

    def test_the_bound_is_the_schedule_read_from_the_genesis_files(self):
        args = types.SimpleNamespace(byron_epochs=1, shelley_epochs=1)
        byron = {"protocolConsts": {"k": 5}, "blockVersionData": {"slotDuration": "1000"}}
        shelley = {"epochLength": 500, "slotLength": 0.1}
        # one Byron epoch of 50 one-second slots, then the eight planned epochs of 500 slots of 0.1 s
        self.assertEqual(cluster.schedule_seconds(args, byron, shelley), 50 + 8 * 50)


class EncodingTest(unittest.TestCase):
    def test_bech32_roundtrip(self):
        for data in (b"\x01\x02\x03\x04\x05", bytes(range(29)), bytes(57)):
            self.assertEqual(encoding.bech32_bytes(bech32_text("addr_test", data))[:len(data)], data)

    def test_base58(self):
        self.assertEqual(encoding.base58_bytes("JxF12TrwUP45BMd"), b"Hello World")
        self.assertEqual(encoding.base58_bytes("112"), b"\0\0\x01")

    def test_address_hex_dispatch(self):
        text = bech32_text("addr_test", bytes(range(29)))
        self.assertTrue(encoding.address_hex(text).startswith(bytes(range(29)).hex()))
        self.assertEqual(encoding.address_hex("JxF12TrwUP45BMd"), b"Hello World".hex())


class CborTest(unittest.TestCase):
    def test_scalars(self):
        self.assertEqual(cbor.enc(0).hex(), "00")
        self.assertEqual(cbor.enc(23).hex(), "17")
        self.assertEqual(cbor.enc(24).hex(), "1818")
        self.assertEqual(cbor.enc(256).hex(), "190100")
        self.assertEqual(cbor.enc(1 << 32).hex(), "1b0000000100000000")
        self.assertEqual(cbor.enc(-1).hex(), "20")
        self.assertEqual(cbor.enc(b"ab").hex(), "426162")
        self.assertEqual(cbor.enc("a").hex(), "6161")
        self.assertEqual(cbor.enc(None).hex(), "f6")
        self.assertEqual(cbor.enc([True, False]).hex(), "82f5f4")

    def test_containers_and_tags(self):
        self.assertEqual(cbor.enc([1, 2]).hex(), "820102")
        self.assertEqual(cbor.enc({1: 2}).hex(), "a10102")
        self.assertEqual(cbor.enc(cbor.Tag(24, b"")).hex(), "d81840")
        self.assertEqual(cbor.enc(cbor.Raw(b"\x01")).hex(), "01")

    def test_map_keys_are_canonically_ordered(self):
        self.assertEqual(cbor.enc({"bb": 1, 10: 2, 1: 3}), cbor.enc({1: 3, 10: 2, "bb": 1}))

    def test_decode_roundtrip(self):
        value = [0, {32784: [1, False]}, b"\x00\xff", -5, 70000, [None]]
        decoded, pos = ntcquery.decode(ntcquery_bytes(value))
        self.assertEqual(decoded, value)
        self.assertEqual(pos, len(ntcquery_bytes(value)))

    def test_decode_incomplete(self):
        with self.assertRaises(ntcquery.Incomplete):
            ntcquery.decode(cbor.enc([1, 2, 3])[:-1])

    def test_decode_tag(self):
        tagged, _ = ntcquery.decode(cbor.enc(cbor.Tag(24, [1, 3])))
        self.assertIsInstance(tagged, ntcquery.Tagged)
        self.assertEqual((tagged.tag, tagged.value), (24, [1, 3]))
        ratio, _ = ntcquery.decode(cbor.enc(cbor.Tag(30, [1, 3])))
        self.assertEqual(ratio, Fraction(1, 3))


def ntcquery_bytes(x):
    return cbor.enc(x)


class Ed25519Test(unittest.TestCase):
    def test_rfc8032_vector_1(self):
        self.assertEqual(eratx.public_key(RFC8032_SEED).hex(), RFC8032_PUB)
        self.assertEqual(eratx.sign(RFC8032_SEED, b"").hex(), RFC8032_SIG)


class TxBuilderTest(unittest.TestCase):
    def key(self):
        return eratx.Key(json.dumps({"cborHex": "5820" + RFC8032_SEED.hex()}))

    def test_key_hash_is_blake2b_224_of_vkey(self):
        key = self.key()
        self.assertEqual(key.vkey.hex(), RFC8032_PUB)
        self.assertEqual(key.hash, eratx.blake2b(key.vkey, 28))
        self.assertEqual(len(key.hash), 28)

    def test_addresses(self):
        h = bytes(28)
        self.assertEqual(eratx.enterprise_address(h)[0], 0x60)
        self.assertEqual(eratx.enterprise_address(h, script=True)[0], 0x70)
        self.assertEqual(eratx.reward_address(h)[0], 0xe0)
        self.assertEqual(eratx.base_address(h, h, 1)[0], 1)
        self.assertEqual(len(eratx.base_address(h, h)), 57)
        # header types: 0 key/key, 1 script/key, 2 key/script, 3 script/script
        self.assertEqual([eratx.base_address(h, h, 0, p, s)[0] >> 4 for p in (False, True) for s in (False, True)],
                         [0, 2, 1, 3])

    def test_script_credentials_in_certificates(self):
        h = bytes(range(28))
        self.assertEqual(eratx.vote_deleg_cert(h, eratx.drep_ref("abstain")), [9, [0, h], [2]])
        self.assertEqual(eratx.vote_deleg_cert(h, eratx.drep_ref("key", h, script=True), script=True),
                         [9, [1, h], [1, h]])
        self.assertEqual(eratx.drep_reg_cert(h, 5, None, script=True), [16, [1, h], 5, None])

    def test_bech32_checksum_matches_bip173(self):
        self.assertEqual(govextra.bech32_from_values("abcdef", range(32)),
                         "abcdef1qpzry9x8gf2tvdw0s3jn54khce6mua7lmqqqxw")
        self.assertEqual(govextra.bech32_from_values("a", []), "a12uel5l")

    def test_stake_address_bech32_roundtrips_through_the_decoder(self):
        h = bytes(range(28))
        for script, header in ((False, 0xe0), (True, 0xf0)):
            raw = encoding.bech32_bytes(govextra.bech32_stake_address(h, script=script))
            self.assertEqual(raw[0], header)
            self.assertEqual(raw[1:29], h)

    def test_native_script_hash_has_tag_prefix(self):
        script = eratx.all_script(eratx.sig_script(bytes(28)), eratx.after_script(10))
        self.assertEqual(eratx.script_hash(script), eratx.blake2b(b"\x00" + cbor.enc(script), 28))

    def test_build_tx_conway_structure(self):
        key = self.key()
        address = eratx.enterprise_address(key.hash)
        out = eratx.tx_out("conway", address, 5_000_000)
        tx, txid = eratx.build_tx("conway", [("11" * 32, 0)], [out], 200_000, [key], ttl=1000)
        decoded, end = ntcquery.decode(tx)
        self.assertEqual(end, len(tx))
        body, witnesses, valid, aux = decoded
        self.assertEqual(body[2], 200_000)
        self.assertEqual(body[3], 1000)
        self.assertEqual(body[0], [[bytes.fromhex("11" * 32), 0]])
        self.assertEqual(valid, True)
        self.assertIsNone(aux)
        vkey, signature = witnesses[0][0]
        self.assertEqual(vkey, key.vkey)
        self.assertEqual(len(signature), 64)
        self.assertEqual(txid, eratx.blake2b(cbor.enc(body)).hex())

    def test_build_tx_is_deterministic_and_pre_alonzo_has_three_elements(self):
        key = self.key()
        out = eratx.tx_out("shelley", eratx.enterprise_address(key.hash), 1_000_000)
        first = eratx.build_tx("shelley", [("22" * 32, 1)], [out], 170_000, [key], ttl=5)
        self.assertEqual(first, eratx.build_tx("shelley", [("22" * 32, 1)], [out], 170_000, [key], ttl=5))
        decoded, _ = ntcquery.decode(first[0])
        self.assertEqual(len(decoded), 3)

    def test_envelope(self):
        env = json.loads(eratx.envelope("conway", b"\x01"))
        self.assertEqual(env["cborHex"], "01")
        self.assertEqual(env["type"], eratx.ERA_TYPE["conway"])


class ProjectionTest(unittest.TestCase):
    def test_diff_reports_only_differences(self):
        self.assertEqual(compare.diff({"a": 1, "b": {"c": [1, 2]}}, {"a": 1, "b": {"c": [1, 2]}}), [])
        self.assertEqual(compare.diff({"a": 1, "b": {"c": 2}, "x": 1}, {"a": 1, "b": {"c": 3}, "y": 1}),
                         [("/b/c", 2, 3), ("/x", 1, "<absent>"), ("/y", "<absent>", 1)])

    def test_cli_gate_requires_all_observed_comparisons_and_nonempty_coverage(self):
        rows = {"tip": {"total": 2, "matched": 2},
                "ledger-state": {"total": 2, "matched": 1},
                "protocol-state": {"total": 0, "matched": 0}}
        self.assertEqual(ntc.incomplete_cli_comparisons(rows), ["ledger-state", "protocol-state"])

    def test_two_failed_cli_commands_compare_nothing(self):
        def compared(h, s):
            with patch.object(ntc, "point_of", return_value=(1, "aa")), \
                    patch.object(ntc, "cli", side_effect=lambda args, which, text: h if which == "h" else s), \
                    contextlib.redirect_stdout(io.StringIO()):
                return ntc.cli_comparison(None, None, [("tip", "query tip")], patience=0)["tip"]
        self.assertEqual(compared((0, "x"), (0, "x"))["matched"], 1)
        self.assertEqual(compared((0, "x"), (0, "y"))["matched"], 0)
        failed = compared((1, "x"), (1, "x"))
        self.assertEqual((failed["matched"], failed["exitCodes"]), (0, {"reference": 1, "scala": 1}))
        self.assertEqual(ntc.incomplete_cli_comparisons({"tip": failed}), ["tip"])

    def test_the_rule_of_a_missing_withdrawal_account_follows_the_build(self):
        certs, ledger = "WithdrawalsNotInRewardsCERTS", "ConwayWithdrawalsMissingAccounts"
        for build, rules in ((None, [certs, ledger]), ("11.1", [certs, ledger]), ("11.2", [ledger, ledger])):
            self.assertEqual([ntccases.missing_withdrawal_rule(major, build) for major in (10, 11)], rules)

    def test_a_command_both_nodes_refuse_for_now_is_run_again(self):
        def compared(*pairs):
            outputs = iter([output for pair in pairs for output in pair])
            with patch.object(ntc, "point_of", return_value=(1, "aa")), \
                    patch.object(ntc, "cli", side_effect=lambda *_: next(outputs)), \
                    contextlib.redirect_stdout(io.StringIO()):
                return ntc.cli_comparison(None, None, [("next", "leadership-schedule --next")])["next"]
        early, late = (1, "PastHorizon"), (0, "[]")
        row = compared((early, early), (early, early), (late, late))
        self.assertEqual((row["matched"], row["failedAlike"]), (1, 2))
        for last in ((late, early), (early, (1, "other")), (late, (0, "[1]"))):
            self.assertEqual(compared((early, early), last)["matched"], 0)

    def test_a_minute_into_the_chain_is_a_whole_second(self):
        for start in ("2026-12-20T18:08:46.791997159Z", "2026-12-20T18:08:46Z"):
            self.assertEqual(ntc.minute_in(start), "2026-12-20T18:09:46Z")

    def test_failed_mempool_info_is_no_sample(self):
        text = '{\n    "numberOfTxs": 4\n}\n@@@1@@@\n' * 5
        with patch.object(ntc, "cli_script", side_effect=lambda *_: ntc.cli_answers(text)):
            sample = ntc.cli_mempool(None, "ab")
        self.assertEqual((sample["bracketed"], sample["nonEmpty"]), (False, False))

    def test_two_failed_mempool_commands_compare_nothing(self):
        info = '{\n    "numberOfTxs": 4\n}'

        def compared(failed):
            outputs = [info, "{}", "Invalid option", "{}", info]
            text = "".join(f"{o}\n@@@{int(failed and o == 'Invalid option')}@@@\n" for o in outputs)
            with patch.object(ntc, "cli_script", side_effect=lambda *_: ntc.cli_answers(text)):
                return ntc.cli_mempool(None, "ab")
        self.assertTrue(all(compared(False)["equal"].values()))
        failed = compared(True)
        self.assertTrue(failed["bracketed"] and failed["nonEmpty"])
        self.assertEqual([k for k, equal in failed["equal"].items() if not equal], ["tx-exists held"])

    def test_reward_update_absence_is_not_a_computed_update(self):
        computed = {"rs": {"stake": 5}}
        self.assertEqual(compare.diff({"rewardUpdate": None}, {"rewardUpdate": computed}),
                         [("/rewardUpdate", None, computed)])

    def test_conway_output(self):
        text = bech32_text("addr_test", bytes(range(29)))
        view = compare.conway_output({"address": text, "value": {"lovelace": 7, "ab": {"cd": 3}}})
        self.assertEqual(view["lovelace"], 7)
        self.assertEqual(view["assets"], {"ab": {"cd": 3}})
        self.assertNotIn("assets", compare.conway_output({"address": text, "value": {"lovelace": 7}}))

    def test_the_cli_and_local_state_query_utxo_must_hold_the_same_outputs(self):
        text = bech32_text("addr_test", bytes(range(29)))
        address = bytes(range(29)).hex()
        cli = {"aa#0": {"address": text, "value": {"lovelace": 7, "ab": {"cd": 3}}}}
        full = {"aa#0": {"address": address, "lovelace": 7, "assets": {"ab": {"cd": 3}}, "inlineDatum": "01",
                         "scriptRef": "ff"}}
        self.assertTrue(compare.utxo_sources_agree(cli, full))
        # negative controls: a missing output or another amount is a disagreement
        self.assertFalse(compare.utxo_sources_agree(cli, {}))
        self.assertFalse(compare.utxo_sources_agree(cli, {"aa#0": {**full["aa#0"], "lovelace": 8}}))

    def test_the_projection_declares_its_scope_and_the_scala_fields_it_leaves_out(self):
        self.assertEqual(compare.PROJECTION_SCOPE["kind"], "projection")
        self.assertEqual(compare.PROJECTION_SCOPE["issue"], 433)
        self.assertIn("costModels", compare.PROJECTION_SCOPE["notCompared"])
        self.assertEqual(compare.scala_only({"utxo": 1, "nonMyopic": 2, "avvm": 3}, {"utxo": 1}),
                         ["avvm", "nonMyopic"])
        comparisons = compare.Comparisons(pathlib.Path("unused"))  # the tally writes only on record
        self.assertIn("projected ledger comparisons", compare.comparison_table(comparisons).splitlines()[0])

    def test_era_view_helpers(self):
        self.assertEqual(eraview.ratio(0.25), "1/4")
        self.assertEqual(eraview.cred([0, b"\x01"]), "keyHash-01")
        self.assertEqual(eraview.cred([1, b"\x02"]), "scriptHash-02")
        self.assertEqual(eraview.nonce([1, b"\xab"]), "ab")
        self.assertIsNone(eraview.nonce([0]))
        self.assertEqual(eraview.params_view({"a": 0.1 + 0.2}, eraview.ERA_INDEX["conway"]),
                         {"a": 0.1 + 0.2})

    def test_gov_view_helpers(self):
        self.assertEqual(govview.ratio(0.5), "1/2")
        self.assertEqual(govview.ratio({"numerator": 2, "denominator": 6}), "1/3")
        self.assertEqual(govview.cred({"keyHash": "ab"}), "keyHash-ab")
        self.assertEqual(govview.cred("scriptHash-cd"), "scriptHash-cd")
        self.assertEqual(govview.action_id({"txId": "aa", "govActionIx": 2}), "aa#2")
        self.assertIsNone(govview.opt_id(None))
        self.assertEqual(Fraction("0.5"), Fraction(1, 2))


class ProjectionOmissionTest(unittest.TestCase):
    """Each nested omission of the ledger projection is declared in PROJECTION_SCOPE["notCompared"], and two
    states that differ only there project identically (the control: once a field is compared, its test fails
    and the declaration is removed under #433)."""

    def declared(self, name):
        self.assertIn(name, compare.PROJECTION_SCOPE["notCompared"])

    def test_parameter_change_values(self):
        self.declared("parameterChangeValues")
        low = {"tag": "ParameterChange", "contents": [None, {"txFeeFixed": 10}, None]}
        high = {"tag": "ParameterChange", "contents": [None, {"txFeeFixed": 999999}, None]}
        self.assertEqual(govview.action(low), govview.action(high))

    def test_reward_account_network(self):
        self.declared("rewardAccountNetwork")
        # future pool parameters carry a whole reward account: header e0 (testnet key hash) against e1 (mainnet)
        def future(header):
            return [b"\x05" * 28, b"\x01" * 32, 0, 340, Fraction(1, 10), bytes([header]) + b"\x02" * 28,
                    [b"\x03" * 28], [], None]
        self.assertEqual(eraview.pool_params(future(0xe0)), eraview.pool_params(future(0xe1)))

        def withdrawal(network):
            return {"tag": "TreasuryWithdrawals",
                    "contents": [[[{"network": network, "credential": {"keyHash": "ab"}}, 5]], None]}
        self.assertEqual(govview.action(withdrawal("Testnet")), govview.action(withdrawal("Mainnet")))

    def test_pool_reward_credential_kind(self):
        self.declared("poolRewardCredentialKind")
        # a registered pool state's reward account is a credential [0 key | 1 script, hash] (StakePoolState
        # spsAccountId, cardano-ledger f649f975 libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs:147)
        pool = [b"\x01" * 32, 0, 340, Fraction(1, 10), [0, b"\x02" * 28], [b"\x03" * 28], [], None, 500, []]
        script = list(pool)
        script[4] = [1, b"\x02" * 28]
        self.assertEqual(eraview.pool_params(pool), eraview.pool_params(script))
        # the same for future parameters: header e0 (key hash) against f0 (script hash)
        future = [b"\x05" * 28, b"\x01" * 32, 0, 340, Fraction(1, 10), b"\xe0" + b"\x02" * 28, [], [], None]
        scripted = future[:5] + [b"\xf0" + b"\x02" * 28] + future[6:]
        self.assertEqual(eraview.pool_params(future), eraview.pool_params(scripted))

    def test_proposal_roots_are_compared(self):
        self.assertNotIn("proposalRoots", compare.PROJECTION_SCOPE["notCompared"])
        roots = [[[b"\xaa" * 32, 0]], [], [], [[b"\xbb" * 32, 2]]]
        self.assertEqual(govview.proposal_roots(roots),
                         {"ParamUpdate": "aa" * 32 + "#0", "HardFork": None, "Committee": None,
                          "Constitution": "bb" * 32 + "#2"})
        # a mutation of the roots changes the projection, on the reference side and on the Scala side
        self.assertNotEqual(govview.proposal_roots(roots), govview.proposal_roots([[], [], [], [[b"\xbb" * 32, 2]]]))
        scala = {"proposals": [], "committee": None, "constitution": None, "committeeState": {}, "drepDistr": {},
                 "prevGovActionIds": {"ParamUpdate": None}, "donation": 0,
                 "ratify": {k: None for k in ("enacted", "expired", "delayed", "committee", "constitution",
                                               "prevGovActionIds", "protocolVersion", "withdrawals")}}
        self.assertEqual(govview.scala_gov(scala)["prevGovActionIds"], {"ParamUpdate": None})

    def test_pool_delegators(self):
        self.declared("poolDelegators")
        pool = [b"\x01" * 32, 0, 340, Fraction(1, 10), [0, b"\x02" * 28], [], [], None, 500, []]
        delegated = pool[:9] + [[[0, b"\x04" * 28]]]
        self.assertEqual(eraview.pool_params(pool), eraview.pool_params(delegated))

    def test_a_pool_state_with_a_voting_key_reads_as_one_without(self):
        pool = [b"\x01" * 32, 0, 340, Fraction(1, 10), [0, b"\x02" * 28], [b"\x03" * 28], [], None, 500, []]
        keyed = pool[:1] + [[]] + pool[1:]
        self.assertEqual(eraview.pool_params(keyed), eraview.pool_params(pool))
        self.assertEqual(eraview.pool_state(keyed)[8], 500)

    def test_committee_member_status(self):
        self.declared("committeeMemberStatus")
        member = {"hotCredsAuthStatus": {"tag": "MemberAuthorized", "contents": {"keyHash": "cd"}},
                  "expiration": 10, "status": "Active"}
        later = {**member, "expiration": 99, "status": "Expired"}
        unauthorised = {"hotCredsAuthStatus": {"tag": "MemberNotAuthorized"}}
        self.assertEqual(govview.committee_state({"committee": {"keyHash-ab": member}}),
                         govview.committee_state({"committee": {"keyHash-ab": later, "keyHash-ef": unauthorised}}))

    def conway_ledger(self, drep_anchor, pool_fraction):
        empty = {"activeStake": {}, "stakePoolsSnapShot": {}}
        return {"lastEpoch": 1, "blocksCurrent": {}, "blocksBefore": {}, "possibleRewardUpdate": None,
                "stakeDistrib": {"pdTotalActiveStake": 10,
                                 "unPoolDistr": {"aa": {"individualTotalPoolStake": 10,
                                                        "individualPoolStake": pool_fraction,
                                                        "individualPoolStakeVrf": "bb" if pool_fraction else "cc"}}},
                "stateBefore": {
                    "esChainAccountState": {"treasury": 1, "reserves": 2},
                    "esSnapshots": {"pstakeMark": empty, "pstakeSet": empty, "pstakeGo": empty, "feeSS": 0},
                    "esLState": {"utxoState": {"fees": 0, "deposited": 0, "donation": 1 if drep_anchor else 7},
                                 "delegationState": {
                                     "dstate": {"accounts": {}},
                                     "pstate": {"stakePools": {}, "retiring": {}},
                                     "vstate": {"numDormantEpochs": 0, "dreps": {"keyHash-d": {
                                         "deposit": 5, "expiry": 9, "anchor": drep_anchor,
                                         "delegators": ["keyHash-x"] if drep_anchor else []}}}}}}}

    def test_drep_stake_distribution_and_donation_details(self):
        for name in ("drepAnchorsAndDelegators", "stakeDistributionDetail", "treasuryDonation"):
            self.declared(name)
        self.assertEqual(compare.reference_view(self.conway_ledger({"url": "u"}, 1), {}),
                         compare.reference_view(self.conway_ledger(None, 0), {}))

    def test_the_snapshots_of_11_2_4_are_read_inside_their_records(self):
        stake = {"keyHash-x": {"swdStake": 7, "swdDelegation": "aa"}}
        held = {"activeStake": stake, "stakePoolsSnapShot": {"aa": {}}}
        older, newer = self.conway_ledger(None, 0), self.conway_ledger(None, 0)
        older["stateBefore"]["esSnapshots"] = {"pstakeMark": held, "pstakeSet": held, "pstakeGo": held, "feeSS": 0}
        newer["stateBefore"]["esSnapshots"] = {
            "pstakeMark": {"snapShot": held, "epochNo": 2, "leiosCommitteeSize": 0},
            "pstakeSet": {"snapShot": held, "leiosCommittee": None}, "pstakeGo": {"snapShot": held}, "feeSS": 0}
        view = compare.reference_view(newer, {})
        self.assertEqual(view, compare.reference_view(older, {}))
        self.assertEqual(view["snapshots"]["go"], {"stake": {"keyHash-x": 7}, "delegations": {"keyHash-x": "aa"},
                                                   "pools": ["aa"]})

    def test_a_snapshot_without_its_stake_is_no_empty_snapshot(self):
        ledger = self.conway_ledger(None, 0)
        ledger["stateBefore"]["esSnapshots"]["pstakeGo"] = {"another": {}}
        with self.assertRaises(KeyError):
            compare.reference_view(ledger, {})

    def test_cost_models(self):
        self.declared("costModels")
        self.assertEqual(eraview.params_view({"a": 1, "costModels": {"PlutusV1": [1]}}, 4),
                         eraview.params_view({"a": 1, "costModels": {"PlutusV1": [2]}}, 4))


class ReferenceScriptHashTest(unittest.TestCase):
    def test_a_native_reference_script_is_hashed_over_its_original_bytes(self):
        # `all []` as a definite and as an indefinite list: the same script value, different original bytes
        definite, indefinite = bytes.fromhex("820180"), bytes.fromhex("82019fff")
        h1 = eraview.script_ref_hash(b"\x82\x00" + definite)
        h2 = eraview.script_ref_hash(b"\x82\x00" + indefinite)
        self.assertEqual(h1, eratx.blake2b(b"\x00" + definite, 28).hex())
        self.assertEqual(h2, eratx.blake2b(b"\x00" + indefinite, 28).hex())
        self.assertNotEqual(h1, h2)

    def test_a_plutus_reference_script_is_hashed_over_its_byte_string_content(self):
        flat = bytes.fromhex("0101002601")
        raw = cbor.enc([3, flat])
        self.assertEqual(eraview.script_ref_hash(raw), eratx.blake2b(b"\x03" + flat, 28).hex())

    def test_the_utxo_projection_uses_the_original_bytes_hash(self):
        out = eraview.tx_out({0: b"\x60" + bytes(28), 1: 5, 3: ntcquery.Tagged(24, b"\x82\x00\x82\x01\x9f\xff")})
        self.assertEqual(out["scriptRef"], eratx.blake2b(b"\x00\x82\x01\x9f\xff", 28).hex())


class SessionDeadlineTest(unittest.TestCase):
    def test_a_node_that_never_answers_ends_the_session_at_its_deadline(self):
        started, popen = [], subprocess.Popen

        def silent(*args, **kwargs):
            # holds the connection open and never writes: the reference that stopped replying
            proc = popen([sys.executable, "-c", "import time; time.sleep(60)"], **kwargs)
            started.append(proc)
            return proc
        import time as clock
        begin = clock.monotonic()
        with patch.object(ntcquery.subprocess, "Popen", side_effect=silent):
            with self.assertRaises(ntcquery.Deadline):
                with ntcquery.LocalStateQuery("c", "/s", 1, deadline=0.5):
                    self.fail("the handshake cannot complete")
        self.assertLess(clock.monotonic() - begin, 10)
        self.assertIsNotNone(started[0].returncode)  # terminated and reaped

    def test_a_deadline_during_a_query_is_a_failed_attempt_not_a_comparison(self):
        bundle = {"tip": {"slot": 5, "hash": "00" * 32, "block": 1, "epoch": 0}, "utxo": {}}
        with patch.object(compare, "query_bundle", return_value=(bundle, None)), \
                patch.object(compare, "reference_utxo", side_effect=ntcquery.Deadline("no answer")):
            result, failures = compare.compare_once_detailed("n", attempts=2, scala_wait=1)
        self.assertIsNone(result)
        self.assertEqual([f["query"] for f in failures], ["GetUTxOWhole/GetGovState"] * 2)


class PoolStateTest(unittest.TestCase):
    """The load re-registers a running pool from its ledger state, which 11.1.3 and 11.2.4 lay out differently."""
    NODE_11_1 = ["vrf", 5, 340, "margin", [0, "reward"], ["owner"], [], None, 500, []]

    def test_both_layouts_give_the_same_fields(self):
        with_bls = [*self.NODE_11_1[:1], [], *self.NODE_11_1[1:]]
        for fields in (self.NODE_11_1, with_bls):
            with self.subTest(len(fields)):
                pool = eraload.pool_state(fields)
                self.assertEqual([pool[k] for k in ("vrf", "pledge", "account", "owners")],
                                 ["vrf", 5, [0, "reward"], ["owner"]])
        self.assertRaises(ValueError, eraload.pool_state, self.NODE_11_1[:-1])


class LoadThreadEndingTest(unittest.TestCase):
    """A load thread that ends before the run asks it to stop is recorded and reported, never silent (#591)."""
    CONWAY = {"era": "Conway", "epoch": 10, "slot": 4928, "slotInEpoch": 428}

    def loader(self):
        logs = []
        loader = eraload.EraLoad("n", lambda: None, log=logs.append)
        loader.ready.set()
        return loader, logs

    def run_worker(self, loader, compare):
        import threading
        with patch.object(loader, "epoch_info", return_value=dict(self.CONWAY)), \
                patch.object(loader, "epoch_batch"), patch.object(eraload.time, "sleep"):
            worker = threading.Thread(target=loader.run, args=(compare, None), daemon=True)
            worker.start()
            worker.join(10)
        self.assertFalse(worker.is_alive())

    def test_a_system_exit_in_the_worker_is_recorded_not_silent(self):
        # threading ignores SystemExit: unguarded, the worker ended with no trace and compared no more
        loader, logs = self.loader()

        def compare(era, label):
            raise SystemExit("docker exec scarab-ref /bin/sh failed: socket gone")
        self.run_worker(loader, compare)
        self.assertIn("SystemExit", loader.ended["worker"]["error"])
        self.assertEqual(loader.ended["worker"]["tip"]["slot"], 4928)
        self.assertEqual([m["loadThreadEnded"] for m in logs if "loadThreadEnded" in m], ["worker"])

    def test_a_batch_an_error_cut_short_is_kept_for_the_verdict(self):
        loader, _ = self.loader()

        def compare(era, label):
            if label == "after-batch":
                loader.stop.set()
        with patch.object(loader, "epoch_info", return_value=dict(self.CONWAY)), \
                patch.object(loader, "epoch_batch", side_effect=TypeError("not subscriptable")):
            loader.run(compare)
        self.assertEqual(loader.abandoned, ["the batch of conway, epoch 10: TypeError('not subscriptable')"])

    def test_a_worker_asked_to_stop_is_not_an_ending(self):
        loader, _ = self.loader()

        def compare(era, label):
            loader.stop.set()
        self.run_worker(loader, compare)
        self.assertEqual(loader.ended, {})

    def test_a_body_that_returns_before_stop_is_an_ending(self):
        loader, _ = self.loader()
        loader.guarded("governance", lambda: None)
        self.assertEqual(loader.ended["governance"]["error"], "returned before the run asked it to stop")

    def test_a_timed_action_waits_out_a_failed_reading_inside_its_window(self):
        # a reading that fails once must not mark the action done: it runs on the next pass, still in its window
        loader, logs = self.loader()
        allegra = {"era": "Allegra", "epoch": 3, "slot": 1650, "slotInEpoch": 150}
        calls = []

        def epoch_info():
            calls.append(len(calls))
            if len(calls) == 2:  # the timed action's reading in the first pass
                raise subprocess.TimeoutExpired("docker", 60)
            if len(calls) > 50:  # bounds the run when the action was dropped
                loader.stop.set()
            return dict(allegra)
        ran = []

        def dereg_after_start(era):
            ran.append(era)
            loader.stop.set()
        with patch.object(loader, "epoch_info", side_effect=epoch_info), \
                patch.object(loader, "epoch_batch"), patch.object(loader, "dereg_after_start", side_effect=dereg_after_start), \
                patch.object(eraload.time, "sleep"):
            loader.run(lambda era, label: None, None)
        self.assertEqual(ran, ["allegra"])
        self.assertEqual([m for m in logs if "skipped" in m], [])
        self.assertEqual(loader.ended, {})

    def test_a_failed_tip_reading_within_an_epoch_does_not_end_the_worker(self):
        loader, _ = self.loader()
        with patch.object(loader, "epoch_info", side_effect=subprocess.TimeoutExpired("docker", 60)):
            self.assertEqual(loader.reading(), {})
        with patch.object(loader, "epoch_info", side_effect=json.JSONDecodeError("empty", "", 0)):
            self.assertEqual(loader.reading(), {})

    def test_a_system_exit_in_a_comparison_is_recorded_as_its_error(self):
        recorded, whole = [], []
        comparisons = types.SimpleNamespace(record=lambda era, label, result: recorded.append((era, label, result)),
                                            record_whole=lambda era, label, result: whole.append((era, label, result)),
                                            site=util.SINGLE_FOLLOWER)
        with patch.object(compare, "compare_followers_detailed", side_effect=SystemExit("docker exec failed")), \
                patch.object(compare, "whole_state", side_effect=SystemExit("docker exec failed")):
            compare.compare_era("n", "conway", "mid", [comparisons])
        self.assertEqual([(e, lbl) for e, lbl, _ in recorded], [("conway", "mid")])
        self.assertIn("SystemExit", recorded[0][2]["error"])
        self.assertEqual([(e, lbl) for e, lbl, _ in whole], [("conway", "mid")])
        self.assertIn("SystemExit", whole[0][2]["error"])

    def test_the_run_names_the_ended_thread_first(self):
        from devnet.scenarios import e2e
        why = {"error": "SystemExit('docker exec failed')", "tip": dict(self.CONWAY)}
        self.assertEqual(e2e.ended_failure("worker", why),
                         "the worker load thread ended in Conway epoch 10 at slot 4928 before the run asked it to "
                         "stop: SystemExit('docker exec failed')")


class ReferenceLogsTest(unittest.TestCase):
    def test_a_failed_pool_run_keeps_the_end_of_each_haskell_pools_log(self):
        # the reference container goes with the run; without these, the pools' view of a failure is lost (#609)
        calls = []

        def run(command, stdout, **kwargs):
            calls.append(command)
            stdout.write(f"log of {command[-1]}\n")
            return subprocess.CompletedProcess(command, 0)
        with tempfile.TemporaryDirectory() as d, patch.object(pool.subprocess, "run", side_effect=run):
            root = pathlib.Path(d)
            pool.keep_reference_logs("n", root, [2, 3])
            kept = {f.name: f.read_text() for f in root.iterdir()}
        self.assertEqual(kept, {"reference-node2.log": "log of /work/node2.log\n",
                                "reference-node3.log": "log of /work/node3.log\n"})
        self.assertEqual(calls[0], ["docker", "exec", util.ref("n"), "tail", "-c", str(pool.REFERENCE_LOG_BYTES),
                                    "/work/node2.log"])


class PoolReferenceLogsOnExceptionTest(unittest.TestCase):
    def test_an_exception_before_any_failure_keeps_the_logs_before_the_container_goes(self):
        # a reference query timing out raises TimeoutExpired, which pool() does not catch: with no failure
        # recorded, the logs must still be kept, before the reference container is removed (#609)
        events = []

        def docker(*command, **kwargs):
            events.append(("docker", command[:3]))
            return subprocess.CompletedProcess(command, 0, "", "")
        args = types.SimpleNamespace(name="n", pool=1, keep=False)
        with tempfile.TemporaryDirectory() as d, \
                patch.object(pool, "data_root", return_value=pathlib.Path(d) / "run"), \
                patch.object(pool, "start_reference",
                             return_value=subprocess.CompletedProcess(("run",), 0, "cid-n-ref\n", "")), \
                patch.object(pool, "host_load", return_value={}), \
                patch.object(pool, "pool_environment", side_effect=subprocess.TimeoutExpired("docker", 30)), \
                patch.object(pool, "docker", side_effect=docker), \
                patch.object(pool, "keep_reference_logs",
                             side_effect=lambda name, root, nodes: events.append(("logs", tuple(nodes)))), \
                patch.object(util, "SOCKET", util.SOCKET):
            with self.assertRaises(subprocess.TimeoutExpired), contextlib.redirect_stdout(io.StringIO()):
                pool.pool(args)
            summary = json.loads((pathlib.Path(d) / "run" / "pool-summary.json").read_text())
        self.assertIn(("logs", (2, 3)), events)
        self.assertLess(events.index(("logs", (2, 3))), events.index(("docker", ("rm", "-f", "cid-n-ref"))))
        self.assertEqual(summary["failures"], [])


class NativeEvidenceTest(unittest.TestCase):
    """A failed run keeps what only the reference container still holds (#293)."""

    @staticmethod
    def run_writing_logs(calls, failed=()):
        def run(command, stdout=None, **kwargs):
            calls.append(command)
            if stdout is not None:
                if any(name in command[-1] for name in failed):
                    return subprocess.CompletedProcess(command, 1, "", "cat: cannot open: no such file")
                stdout.write("native log\n")
                return subprocess.CompletedProcess(command, 0)
            if command[:2] == ["docker", "inspect"]:
                return subprocess.CompletedProcess(command, 0, "running 2026-11-04T09:00:00Z\n", "")
            if "query" in command:
                out = json.dumps({"block": 0, "slot": 0, "era": "Byron", "epoch": 0})
            elif command[-1].endswith("shelley-genesis.json"):
                out = json.dumps({"systemStart": "2026-11-04T09:00:10Z", "slotLength": 0.2, "epochLength": 500,
                                  "activeSlotsCoeff": 0.2, "securityParam": 5,
                                  "protocolParams": {"protocolVersion": {"major": 2, "minor": 0}}})
            elif command[-1].endswith("byron-genesis.json"):
                out = json.dumps({"startTime": 1762246810, "blockVersionData": {"slotDuration": "1000"}})
            else:
                out = json.dumps({"TestShelleyHardForkAtEpoch": 1, "TestAllegraHardForkAtEpoch": 2})
            return subprocess.CompletedProcess(command, 0, out, "")
        return run

    def test_a_failed_run_keeps_the_native_logs_and_the_startup_and_tip_observations(self):
        calls = []
        with tempfile.TemporaryDirectory() as d, \
                patch.object(cluster.subprocess, "run", side_effect=self.run_writing_logs(calls)):
            root = pathlib.Path(d) / "run"
            report = cluster.keep_native_evidence("n", root)
            kept = sorted(f.name for f in root.iterdir())
            observations = json.loads((root / "reference-observations.json").read_text())
        self.assertEqual(kept, ["reference-create-env.log", "reference-node1.log", "reference-node2.log",
                                "reference-node3.log", "reference-observations.json"])
        self.assertEqual(sorted(report["kept"]), kept)
        self.assertEqual(report["notKept"], {})
        self.assertEqual(observations["container"], "running 2026-11-04T09:00:00Z")
        self.assertEqual(observations["nodes"]["node2"], {"block": 0, "slot": 0, "era": "Byron", "epoch": 0})
        self.assertEqual(observations["startup"]["byronStartTime"], 1762246810)
        self.assertEqual(observations["startup"]["shelleySystemStart"], "2026-11-04T09:00:10Z")
        self.assertEqual(observations["startup"]["hardForkAtEpoch"],
                         {"TestShelleyHardForkAtEpoch": 1, "TestAllegraHardForkAtEpoch": 2})
        # the start of the log is kept, not only its end: a bootstrap stall is diagnosed there
        copy = next(command for command in calls if "/work/node1.log" in command[-1])
        self.assertIn("head -c", copy[-1])
        self.assertIn("/work/node1.log", copy[-1])

    def test_a_long_log_keeps_its_head_and_its_tail_with_the_bytes_it_omitted(self):
        with tempfile.TemporaryDirectory() as d, patch.object(cluster, "EVIDENCE_BYTES", 4):
            long = pathlib.Path(d) / "node1.log"
            long.write_text("0123456789abcdefghij")  # 20 bytes: over twice the 4-byte end
            short = pathlib.Path(d) / "short.log"
            short.write_text("012345")  # 6 bytes: kept whole
            whole = subprocess.run(["/bin/sh", "-c", cluster.log_copy_script(str(long))], capture_output=True, text=True)
            brief = subprocess.run(["/bin/sh", "-c", cluster.log_copy_script(str(short))], capture_output=True, text=True)
        self.assertEqual(whole.returncode, 0)
        self.assertEqual(whole.stdout, "0123\n[12 of 20 bytes omitted]\nghij")
        self.assertEqual(brief.stdout, "012345")

    def test_a_log_that_cannot_be_read_is_reported_and_leaves_no_empty_file(self):
        calls = []
        with tempfile.TemporaryDirectory() as d, \
                patch.object(cluster.subprocess, "run",
                             side_effect=self.run_writing_logs(calls, failed=("/work/node2.log",))):
            root = pathlib.Path(d) / "run"
            report = cluster.keep_native_evidence("n", root)
            kept = sorted(f.name for f in root.iterdir())
        self.assertEqual(report["notKept"], {"reference-node2.log": "exit 1: cat: cannot open: no such file"})
        self.assertNotIn("reference-node2.log", kept)  # a short copy must not read like the whole log
        self.assertIn("reference-node1.log", kept)

    def test_an_unreadable_cluster_still_keeps_the_observations_with_their_errors(self):
        def run(command, stdout=None, **kwargs):
            if stdout is not None:
                stdout.write("native log\n")
                return subprocess.CompletedProcess(command, 0)
            raise subprocess.TimeoutExpired(command, 60)
        with tempfile.TemporaryDirectory() as d, patch.object(cluster.subprocess, "run", side_effect=run):
            root = pathlib.Path(d) / "run"
            report = cluster.keep_native_evidence("n", root)
            observations = json.loads((root / "reference-observations.json").read_text())
        self.assertIn("reference-observations.json", report["kept"])
        self.assertIn("TimeoutExpired", observations["container"]["error"])
        self.assertEqual(sorted(k for k in observations["startup"] if k.endswith("Error")),
                         ["byronError", "configError", "shelleyError"])
        self.assertIn("TimeoutExpired", observations["startup"]["shelleyError"])
        self.assertEqual(observations["nodes"]["node1"]["error"].count("TimeoutExpired"), 1)


    def test_a_genesis_left_half_written_is_an_error_for_its_part_and_not_the_capture(self):
        # a bootstrap stall can leave a genesis that parses to null; that is the shape the capture must survive
        def run(command, stdout=None, **kwargs):
            if stdout is not None:
                stdout.write("native log\n")
                return subprocess.CompletedProcess(command, 0)
            if command[-1].endswith("shelley-genesis.json"):
                return subprocess.CompletedProcess(command, 0, "null", "")
            return subprocess.CompletedProcess(command, 0, "{}", "")
        with tempfile.TemporaryDirectory() as d, patch.object(cluster.subprocess, "run", side_effect=run):
            root = pathlib.Path(d) / "run"
            report = cluster.keep_native_evidence("n", root)
            observations = json.loads((root / "reference-observations.json").read_text())
        self.assertIn("reference-observations.json", report["kept"])
        self.assertIn("ValueError", observations["startup"]["shelleyError"])  # its own part, not the capture
        self.assertIn("byronStartTime", observations["startup"])  # the other parts survive its failure

    def test_a_configuration_the_cluster_has_not_rewritten_yet_costs_only_its_own_part(self):
        # `create-env` writes `configuration.yaml` as YAML before it rewrites it: a stall in that window must not
        # throw away the start times the chain is measured against
        def run(command, stdout=None, **kwargs):
            if stdout is not None:
                stdout.write("native log\n")
                return subprocess.CompletedProcess(command, 0)
            if command[-1].endswith("configuration.yaml"):
                return subprocess.CompletedProcess(command, 0, "Protocol: Cardano\n", "")
            if command[-1].endswith("shelley-genesis.json"):
                return subprocess.CompletedProcess(command, 0, json.dumps({"systemStart": "09:00:10", "slotLength": 0.2}), "")
            return subprocess.CompletedProcess(command, 0, json.dumps({"startTime": 1762246810}), "")
        with tempfile.TemporaryDirectory() as d, patch.object(cluster.subprocess, "run", side_effect=run):
            root = pathlib.Path(d) / "run"
            report = cluster.keep_native_evidence("n", root)
            observations = json.loads((root / "reference-observations.json").read_text())
        self.assertIn("reference-observations.json", report["kept"])
        self.assertIn("configError", observations["startup"])
        self.assertEqual(observations["startup"]["shelleySystemStart"], "09:00:10")
        self.assertEqual(observations["startup"]["byronStartTime"], 1762246810)

    def test_the_observations_are_taken_before_the_logs_so_a_wedged_copy_cannot_spend_their_budget(self):
        calls = []
        with tempfile.TemporaryDirectory() as d, \
                patch.object(cluster.subprocess, "run", side_effect=self.run_writing_logs(calls)):
            report = cluster.keep_native_evidence("n", pathlib.Path(d) / "run")
        self.assertEqual(calls[0][:3], ["docker", "inspect", "--format"])  # the observations start the capture
        copies = [i for i, command in enumerate(calls) if "node1.log" in command[-1]]
        self.assertEqual(len(copies), 1)
        self.assertGreater(copies[0], max(i for i, command in enumerate(calls) if "shelley-genesis.json" in command[-1]))
        self.assertEqual(report["notKept"], {})

    def test_a_spent_budget_records_every_part_as_not_kept_without_reading_the_cluster(self):
        with tempfile.TemporaryDirectory() as d, patch.object(cluster, "EVIDENCE_SECONDS", 0), \
                patch.object(cluster.subprocess, "run", side_effect=AssertionError("nothing may be read")):
            report = cluster.keep_native_evidence("n", pathlib.Path(d) / "run")
        self.assertEqual(report["kept"], [])
        self.assertEqual(set(report["notKept"].values()), {"capture time budget spent"})
        self.assertEqual(sorted(report["notKept"]),
                         ["reference-create-env.log", "reference-node1.log", "reference-node2.log",
                          "reference-node3.log", "reference-observations.json"])


class E2EReferenceEvidenceTest(unittest.TestCase):
    """The e2e keeps that evidence before the containers go, and never at the cost of its own verdict (#293)."""

    REF_CID = "a" * 64

    def failed_run(self, evidence, error=None):
        """`(summary, events, raised)`: an e2e run whose reference cluster ends with `error` (a stall by default)."""
        events = []

        def docker(*command, **kwargs):
            events.append(("docker", command))
            if command[:1] == ("create",):
                return subprocess.CompletedProcess(command, 0, self.REF_CID + "\n", "")
            return subprocess.CompletedProcess(command, 0, "", "")

        def keep(name, root, container=None):
            events.append(("evidence", root.name))
            return evidence(name, root)

        args = types.SimpleNamespace(name="n", keep=False, no_compare=True, oracle=False, timeout=60)
        stop = error or SystemExit("no new block for 90 s at {'block': 0, 'slot': 0}")
        raised = None

        def fake_up_eras(a, on_nodes_up=None, on_pools_ready=None, on_tick=None, acquire=None):
            if acquire is not None:
                acquire(a.name, pathlib.Path(d) / "run")
            raise stop

        with tempfile.TemporaryDirectory() as d, \
                patch.object(e2e_scenario, "data_root", return_value=pathlib.Path(d) / "run"), \
                patch.object(e2e_scenario, "Comparisons",
                             return_value=types.SimpleNamespace(per_era={}, mismatches=[], whole={})), \
                patch.object(e2e_scenario, "up_eras", side_effect=fake_up_eras), \
                patch.object(e2e_scenario, "stall_evidence", return_value=None), \
                patch.object(e2e_scenario, "keep_native_evidence", side_effect=keep), \
                patch.object(e2e_scenario, "comparison_table", return_value=""), \
                patch.object(e2e_scenario, "docker", side_effect=docker), \
                contextlib.redirect_stdout(io.StringIO()):
            try:
                e2e_scenario.e2e(args)
            except BaseException as stop:
                raised = stop
            summary = json.loads((pathlib.Path(d) / "run" / "e2e-summary.json").read_text())
        return summary, events, raised

    @staticmethod
    def removal_of(events, container):
        """Where the run removed `container`. The ordering control names the container on purpose: a bare
        `("rm", "-f")` would also match the Scala container's removal, so it could pass with the capture after
        the reference container was already gone."""
        for position, (kind, command) in enumerate(events):
            if kind == "docker" and command[:3] == ("rm", "-f", container):
                return position
        raise AssertionError(f"the run never removed {container}: {events}")

    def test_a_stalled_reference_cluster_keeps_its_evidence_before_the_containers_are_removed(self):
        summary, events, raised = self.failed_run(lambda name, root: {"kept": ["reference-node1.log"], "notKept": {}})
        self.assertLess(events.index(("evidence", "run")), self.removal_of(events, self.REF_CID))
        self.assertEqual(summary["referenceEvidence"], {"kept": ["reference-node1.log"], "notKept": {}})
        self.assertEqual(summary["failures"], ["no new block for 90 s at {'block': 0, 'slot': 0}"])
        self.assertEqual(raised.code, 1)  # still a failed run, not a traceback

    def test_an_exception_no_failure_records_still_keeps_the_evidence_and_the_summary(self):
        # a reference query timing out raises out of e2e() with `failures` still empty: the evidence is kept and
        # the summary written before the exception goes on (#293)
        summary, events, raised = self.failed_run(lambda name, root: {"kept": ["reference-node2.log"], "notKept": {}},
                                                 error=subprocess.TimeoutExpired("docker", 30))
        self.assertIsInstance(raised, subprocess.TimeoutExpired)
        self.assertEqual(summary["referenceEvidence"]["kept"], ["reference-node2.log"])
        self.assertEqual(summary["failures"], [])
        self.assertFalse(summary["passed"])  # it left by traceback: the summary must not call that a pass
        self.assertLess(events.index(("evidence", "run")), self.removal_of(events, self.REF_CID))

    def test_an_era_walk_that_missed_its_epoch_fails_the_run(self):
        missed = cluster.EraWalkFailed("the era walk missed planned epoch 8: the first tip seen after it is {}")
        summary, _, raised = self.failed_run(lambda name, root: {"kept": [], "notKept": {}}, error=missed)
        self.assertEqual(summary["failures"], [str(missed)])
        self.assertEqual(summary["verdict"], "failed")
        self.assertEqual(raised.code, 1)

    def test_a_capture_that_fails_keeps_the_runs_own_failure_and_cause(self):
        def gone(name, root):
            raise OSError("the reference container is gone")
        summary, events, raised = self.failed_run(gone)
        self.assertEqual(summary["failures"], ["no new block for 90 s at {'block': 0, 'slot': 0}"])
        self.assertEqual(summary["referenceEvidence"]["kept"], [])
        self.assertEqual(summary["referenceEvidence"]["notKept"],
                         {"all": "OSError('the reference container is gone')"})
        self.assertEqual(raised.code, 1)

    def test_a_capture_that_raises_an_unexpected_type_cannot_replace_the_run_failure(self):
        def bad_shape(name, root):
            raise AttributeError("'NoneType' object has no attribute 'get'")
        summary, events, raised = self.failed_run(bad_shape)
        self.assertEqual(summary["failures"], ["no new block for 90 s at {'block': 0, 'slot': 0}"])
        self.assertEqual(summary["referenceEvidence"]["notKept"],
                         {"all": "AttributeError(\"'NoneType' object has no attribute 'get'\")"})
        self.assertEqual(raised.code, 1)


class ReferenceImageTest(unittest.TestCase):
    def test_pinned_constants_and_rejection(self):
        import tempfile
        import prepare_reference_image as pri
        self.assertEqual(len(pri.ARCHIVE_SHA256), 64)
        self.assertTrue(pri.ARCHIVE_URL.startswith("https://github.com/IntersectMBO/cardano-node/releases/download/11.1.3/"))
        self.assertIn("@sha256:", pri.BASE)
        with tempfile.TemporaryDirectory() as d:
            bad = pathlib.Path(d) / "x.tar.gz"
            bad.write_bytes(b"not the archive")
            for release in pri.RELEASES.values():
                with self.assertRaises(ValueError, msg=release.version):
                    pri.verify_archive(bad, release)

    def test_the_default_release_is_the_top_level_pins_and_every_release_is_complete(self):
        import prepare_reference_image as pri
        default = pri.RELEASES[pri.DEFAULT_RELEASE]
        self.assertEqual(pri.DEFAULT_RELEASE, "11.1.3", "the nightly builds the default release")
        self.assertEqual((default.archive_name, default.archive_url, default.archive_sha256, default.archive_size,
                          default.binary_hashes),
                         (pri.ARCHIVE_NAME, pri.ARCHIVE_URL, pri.ARCHIVE_SHA256, pri.ARCHIVE_SIZE, pri.BINARY_HASHES))
        self.assertEqual(sorted(pri.RELEASES), ["11.1.3", "11.2.1", "11.2.4", "12.0.0", "12.0.1"])
        for version, release in pri.RELEASES.items():
            self.assertEqual(release.version, version)
            self.assertEqual(release.tag, f"cardano-reference-{version}:local")
            self.assertTrue(release.archive_url.endswith(f"/releases/download/{version}/{release.archive_name}"),
                            release.archive_url)
            self.assertRegex(release.archive_sha256, r"^[0-9a-f]{64}$", version)
            self.assertGreater(release.archive_size, 0, version)
            self.assertEqual(sorted(release.binary_hashes), ["cardano-cli", "cardano-node", "cardano-testnet"], version)
            for name, digest in release.binary_hashes.items():
                self.assertRegex(digest, r"^[0-9a-f]{64}$", f"{version} {name}")


class ReleaseVerificationTest(unittest.TestCase):
    """verify_archive and extract_binaries against synthetic releases, so that each check is the one that decides."""

    @staticmethod
    def release(version, archive, binaries):
        import hashlib
        import prepare_reference_image as pri
        return pri.Release(version, hashlib.sha256(archive).hexdigest(), len(archive),
                           {n: hashlib.sha256(b).hexdigest() for n, b in binaries.items()})

    @staticmethod
    def tarball(path, binaries):
        import io as stdio
        import tarfile
        with tarfile.open(path, "w:gz") as archive:
            for name, data in binaries.items():
                info = tarfile.TarInfo("./bin/" + name)
                info.size = len(data)
                archive.addfile(info, stdio.BytesIO(data))
        return path.read_bytes()

    def test_an_archive_verifies_against_its_own_release_only(self):
        import prepare_reference_image as pri
        with tempfile.TemporaryDirectory() as d:
            path = pathlib.Path(d) / "a.tar.gz"
            path.write_bytes(b"the archive of release A")
            a = self.release("1.0.0", path.read_bytes(), {})
            b = self.release("2.0.0", b"the archive of the second release", {})
            pri.verify_archive(path, a)
            with self.assertRaisesRegex(ValueError, "size mismatch"):
                pri.verify_archive(path, b)
            same_size = self.release("3.0.0", b"the archive of release C", {})
            self.assertEqual(same_size.archive_size, a.archive_size)
            with self.assertRaisesRegex(ValueError, "checksum mismatch"):
                pri.verify_archive(path, same_size)

    def test_a_corrupted_archive_of_the_pinned_size_fails_the_checksum(self):
        import prepare_reference_image as pri
        with tempfile.TemporaryDirectory() as d:
            path = pathlib.Path(d) / "a.tar.gz"
            path.write_bytes(b"the archive of release A")
            pinned = self.release("1.0.0", path.read_bytes(), {})
            path.write_bytes(b"the archive of release X")
            self.assertEqual(path.stat().st_size, pinned.archive_size)
            with self.assertRaisesRegex(ValueError, "checksum mismatch"):
                pri.verify_archive(path, pinned)

    def test_the_executables_are_written_when_each_matches_the_selected_release(self):
        import prepare_reference_image as pri
        binaries = {"cardano-node": b"node A", "cardano-cli": b"cli A", "cardano-testnet": b"testnet A"}
        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d)
            archive = root / "a.tar.gz"
            self.tarball(archive, binaries)
            out = root / "bin"
            out.mkdir()
            pri.extract_binaries(archive, self.release("1.0.0", b"", binaries).binary_hashes, out)
            for name, data in binaries.items():
                self.assertEqual((out / name).read_bytes(), data, name)
                self.assertEqual((out / name).stat().st_mode & 0o777, 0o755, name)
            other = dict(binaries, **{"cardano-cli": b"cli B"})
            with self.assertRaisesRegex(ValueError, "unexpected official binary: cardano-cli"):
                pri.extract_binaries(archive, self.release("2.0.0", b"", other).binary_hashes, root)

    def test_a_link_at_the_target_is_replaced_and_a_failed_write_leaves_the_old_file(self):
        import prepare_reference_image as pri
        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d)
            out, other, archive = root / "bin", root / "other", root / "a.tar.gz"
            out.mkdir()
            other.write_bytes(b"someone's file")
            (out / "db-analyser").symlink_to(other)
            self.tarball(archive, {"db-analyser": b"analyser"})
            hashes = self.release("1.0.0", b"", {"db-analyser": b"analyser"}).binary_hashes
            with patch.object(pathlib.Path, "replace", side_effect=OSError("full")), self.assertRaises(OSError):
                pri.extract_binaries(archive, hashes, out)
            self.assertEqual([p.name for p in out.iterdir()], ["db-analyser"])
            pri.extract_binaries(archive, hashes, out)
            self.assertEqual((other.read_bytes(), (out / "db-analyser").read_bytes()), (b"someone's file", b"analyser"))
            self.assertFalse((out / "db-analyser").is_symlink())

    def test_an_archive_supplies_only_an_analyser_no_image_has(self):
        import prepare_reference_image as pri
        from oracle.analyse import ANALYSERS
        pinned = {a.version: a.sha256 for a in ANALYSERS.values()}
        supplied = {"11.2.4", "12.0.1"}
        for version in sorted(supplied):
            self.assertEqual(pri.analyser_hashes(pri.RELEASES[version]), {"db-analyser": pinned[version]})
        for version in sorted(set(pri.RELEASES) - supplied):
            with self.subTest(version), self.assertRaisesRegex(ValueError, f"for the archive of {version}"):
                pri.analyser_hashes(pri.RELEASES[version])

    def test_a_missing_executable_is_refused(self):
        import prepare_reference_image as pri
        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d)
            archive = root / "a.tar.gz"
            self.tarball(archive, {"cardano-node": b"node A"})
            wanted = self.release("1.0.0", b"", {"cardano-node": b"node A", "cardano-cli": b"cli A"})
            with self.assertRaisesRegex(ValueError, "missing/duplicate binary: cardano-cli"):
                pri.extract_binaries(archive, wanted.binary_hashes, root)


class ExtractionContainerTest(unittest.TestCase):
    """`up --node-image` copies a binary out of a created container: named and labelled as the devnet's, and removed
    however the block ends."""

    def fake(self, create=None, cp=None, rm=None):
        calls = []

        def docker(*args, check=True, **_):
            calls.append(args)
            hook = {"create": create, "cp": cp, "rm": rm}.get(args[0])
            outcome = hook(args) if hook is not None else None
            return outcome if outcome is not None else subprocess.CompletedProcess(args, 0, "c0ffee\n", "")
        return calls, docker

    def test_the_container_has_the_known_name_and_the_devnets_labels_and_is_removed(self):
        from cleanup import container_labels
        calls, docker = self.fake()
        with patch.object(cluster, "docker", docker):
            with cluster.created_container("repin0", "ref:11", 2) as created:
                self.assertEqual(created, "repin0-extract-2")
        labels = container_labels("devnet", "repin0")
        own = calls[0][4 + len(labels):6 + len(labels)]
        self.assertEqual(calls[0], ("create", "--pull=never", "--name", "repin0-extract-2", *labels, *own, "ref:11",
                                    "/bin/true"))
        self.assertEqual(own[0], "--label")
        self.assertRegex(own[1], r"^xyz\.kd5ujc\.scarab\.invocation=[0-9a-f]{32}$")
        self.assertEqual(calls[-2], ("ps", "-aq", "--no-trunc", "--filter", f"label={own[1]}"), "the call's own containers, by its id")
        self.assertEqual(calls[-1], ("rm", "-f", "c0ffee"))

    def test_an_interruption_before_create_returns_still_removes_the_named_container(self):
        def interrupted(_):
            raise KeyboardInterrupt
        calls, docker = self.fake(create=interrupted)
        with patch.object(cluster, "docker", docker):
            with self.assertRaises(KeyboardInterrupt):
                with cluster.created_container("repin0", "ref:11", 2):
                    self.fail("the block must not run when the creation was interrupted")
        self.assertEqual(calls[-1], ("rm", "-f", "c0ffee"))

    def test_an_interruption_during_the_copy_removes_the_container_and_propagates(self):
        def interrupted(_):
            raise KeyboardInterrupt
        calls, docker = self.fake(cp=interrupted)
        with tempfile.TemporaryDirectory() as d, patch.object(cluster, "docker", docker):
            with self.assertRaises(KeyboardInterrupt):
                cluster.install_node_images("repin0", pathlib.Path(d), {2: "ref:11"})
        self.assertEqual([c[0] for c in calls], ["create", "cp", "ps", "rm"])
        self.assertEqual(calls[-1], ("rm", "-f", "c0ffee"))

    def test_sigterm_inside_the_block_removes_the_container_and_exits_143(self):
        program = textwrap.dedent("""
            import json, os, signal, subprocess, sys
            sys.path.insert(0, sys.argv[1])
            from devnet import cluster
            log = open(sys.argv[2], "w")
            def docker(*args, check=True, **_):
                log.write(json.dumps(args) + "\\n"); log.flush()
                return subprocess.CompletedProcess(args, 0, "c0ffee\\n" if args[0] == "ps" else "", "")
            cluster.docker = docker
            with cluster.created_container("repin0", "ref:11", 2):
                os.kill(os.getpid(), signal.SIGTERM)
                log.write(json.dumps(["after the signal"]) + "\\n")
        """)
        with tempfile.TemporaryDirectory() as d:
            calls = pathlib.Path(d) / "calls.jsonl"
            done = subprocess.run([sys.executable, "-c", program, str(pathlib.Path(__file__).resolve().parents[1]),
                                   str(calls)], capture_output=True, text=True, timeout=60)
            recorded = [json.loads(line) for line in calls.read_text().splitlines()]
        self.assertEqual(done.returncode, 143, done.stderr)
        self.assertEqual([c[0] for c in recorded], ["create", "ps", "rm"],
                         "the block stops at the signal, then the removal")
        self.assertEqual(recorded[-1], ["rm", "-f", "c0ffee"])

    def test_a_removal_that_raises_reports_itself_and_keeps_the_blocks_own_error(self):
        def raises(_):
            raise OSError("docker went away")
        calls, docker = self.fake(rm=raises)
        out = io.StringIO()
        with patch.object(cluster, "docker", docker):
            with self.assertRaisesRegex(SystemExit, "the copy failed"):
                with cluster.created_container("repin0", "ref:11", 2, out=out):
                    raise SystemExit("the copy failed")
        self.assertIn("c0ffee", out.getvalue())
        self.assertIn("docker went away", out.getvalue())
        self.assertIn("cleanup.py --owner repin0 --apply", out.getvalue())

    def test_a_create_refused_for_a_name_another_run_holds_removes_nothing_of_that_run(self):
        # the same devnet name under another data directory: the name is taken, and no container carries this call's id
        def taken(args):
            raise subprocess.CalledProcessError(125, args, "", "Conflict. The container name is already in use")

        def none_of_ours(args):
            return subprocess.CompletedProcess(args, 0, "", "")
        calls, docker = self.fake(create=taken)
        listing = docker

        def docker_with_empty_listing(*args, **kw):
            return none_of_ours(args) if args[0] == "ps" else listing(*args, **kw)
        with patch.object(cluster, "docker", docker_with_empty_listing):
            with self.assertRaises(subprocess.CalledProcessError):
                with cluster.created_container("repin0", "ref:11", 2):
                    self.fail("the block must not run when the creation failed")
        self.assertFalse([c for c in calls if c[0] == "rm"], "nothing is removed by the name another run holds")

    def test_a_listing_that_fails_removes_nothing_and_says_so(self):
        out = io.StringIO()
        calls, docker = self.fake()

        def refused_listing(*args, **kw):
            return subprocess.CompletedProcess(args, 1, "", "daemon unavailable") if args[0] == "ps" else docker(*args, **kw)
        with patch.object(cluster, "docker", refused_listing):
            with cluster.created_container("repin0", "ref:11", 2, out=out):
                pass
        self.assertFalse([c for c in calls if c[0] == "rm"])
        self.assertIn("daemon unavailable", out.getvalue())
        self.assertIn("cleanup.py --owner repin0 --apply", out.getvalue())

    def test_a_failed_removal_is_reported_and_a_missing_container_is_not(self):
        def refused(args):
            return subprocess.CompletedProcess(args, 1, "", "permission denied")
        out = io.StringIO()
        with patch.object(cluster, "docker", self.fake(rm=refused)[1]):
            with cluster.created_container("repin0", "ref:11", 2, out=out):
                pass
        self.assertIn("permission denied", out.getvalue())
        self.assertIn("cleanup.py --owner repin0 --apply", out.getvalue())

        def missing(args):
            return subprocess.CompletedProcess(args, 1, "", "Error response from daemon: No such container: x")
        quiet = io.StringIO()
        with patch.object(cluster, "docker", self.fake(rm=missing)[1]):
            with cluster.created_container("repin0", "ref:11", 2, out=quiet):
                pass
        self.assertEqual(quiet.getvalue(), "", "a container that is already gone is not a failure")

    def test_each_image_is_copied_beside_the_dispatcher(self):
        def copy(args):
            pathlib.Path(args[2]).write_bytes(b"node")
        calls, docker = self.fake(cp=copy)
        with tempfile.TemporaryDirectory() as d, patch.object(cluster, "docker", docker):
            target = cluster.install_node_images("repin0", pathlib.Path(d), {1: "ref:a", 3: "ref:b"})
            self.assertEqual((target / "1" / "cardano-node").read_bytes(), b"node")
            self.assertEqual((target / "3" / "cardano-node").read_bytes(), b"node")
            self.assertEqual((target / "cardano-node").read_text(), cluster.node_dispatcher({1: "ref:a", 3: "ref:b"}))
            self.assertEqual((target / "cardano-node").stat().st_mode & 0o777, 0o755)
            self.assertEqual((target / "3" / "cardano-cli").read_bytes(), b"node")
            self.assertEqual((target / "cardano-cli").read_text(), cluster.cli_dispatcher({1: "ref:a", 3: "ref:b"}))
            self.assertEqual((target / "cardano-cli").stat().st_mode & 0o777, 0o755)
        self.assertEqual(sorted(c[1].rpartition(":")[2] for c in calls if c[0] == "cp"),
                         ["/opt/reference/bin/cardano-cli"] * 2 + ["/opt/reference/bin/cardano-node"] * 2)
        self.assertEqual([(c[0], c[-1]) for c in calls if c[0] == "rm"],
                         [("rm", "c0ffee"), ("rm", "c0ffee")])

    def test_down_removes_a_leftover_extraction_container(self):
        from cleanup import LABEL
        removed = []

        def fake_docker(*args, check=True, **_):
            if args[:1] == ("inspect",):
                target = args[-1]
                for pool in (1, 2, 3):
                    if target == f"repin0-extract-{pool}":
                        payload = json.dumps({
                            "Id": f"cid-extract-{pool}",
                            "Config": {"Labels": {
                                f"{LABEL}.kind": "devnet",
                                f"{LABEL}.owner": "repin0",
                                f"{LABEL}.invocation": f"inv-{pool}",
                            }},
                            "Mounts": [],
                        })
                        return subprocess.CompletedProcess(args, 0, payload + "\n", "")
                return subprocess.CompletedProcess(args, 1, "", f"Error: No such object: {target}")
            if args[:2] == ("rm", "-f"):
                removed.append(args[2])
            return subprocess.CompletedProcess(args, 0, "", "")

        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d) / "repin0"
            root.mkdir()
            for pool in (1, 2, 3):
                (root / f"extract-{pool}.invocation").write_text(f"inv-{pool}\n")
            with patch.object(cluster, "docker", fake_docker), \
                    patch.object(cluster, "data_root", lambda name: pathlib.Path(d) / name):
                cluster.down(types.SimpleNamespace(name="repin0"), quiet=True)
        for pool in (1, 2, 3):
            self.assertIn(f"cid-extract-{pool}", removed)


class NodeImageTest(unittest.TestCase):
    def test_an_image_alone_names_every_pool_and_n_equals_one_pool(self):
        self.assertEqual(cluster.node_images(None), {})
        self.assertEqual(cluster.node_images(["ref:11"]), {1: "ref:11", 2: "ref:11", 3: "ref:11"})
        self.assertEqual(cluster.node_images(["2=ref:11"]), {2: "ref:11"})
        self.assertEqual(cluster.node_images(["ref:a", "3=ref:b"]), {1: "ref:a", 2: "ref:a", 3: "ref:b"},
                         "a later value for a pool replaces an earlier one")

    def test_the_reference_containers_own_image_named_is_its_own_node(self):
        own = cluster.REFERENCE_IMAGE
        self.assertEqual(cluster.node_images([own]), {})
        self.assertEqual(cluster.node_images(["ref:a", f"1={own}"]), {2: "ref:a", 3: "ref:a"})
        self.assertEqual(cluster.node_images([own, "2=ref:a"]), {2: "ref:a"})

    def test_a_pool_outside_the_cluster_or_an_empty_image_is_refused(self):
        for value in ("4=ref:11", "0=ref:11", "x=ref:11", "=ref:11", "2=", ""):
            with self.assertRaises(ValueError, msg=value):
                cluster.node_images([value])

    def test_the_dispatcher_runs_each_named_pool_on_its_copy_and_anything_else_on_the_image_node(self):
        script = cluster.node_dispatcher({2: "ref:11"})
        lines = script.splitlines()
        self.assertEqual(lines[0], "#!/bin/sh")
        self.assertIn('  *node-data/node2/*) exec /opt/node-bin/2/cardano-node "$@" ;;', lines)
        self.assertFalse(any("node-data/node1/" in line or "node-data/node3/" in line for line in lines),
                         "pools without an image need no arm")
        self.assertEqual(lines[-1], 'exec /opt/reference/bin/cardano-node "$@"',
                         "--version and the pools without an image run the image's own node")
        self.assertEqual(cluster.node_path(2, {2: "ref:11"}), "/opt/node-bin/2/cardano-node")
        self.assertEqual(cluster.node_path(1, {2: "ref:11"}), "/opt/reference/bin/cardano-node")

    def test_the_dijkstra_genesis_is_asked_of_releases_from_12_only(self):
        with tempfile.TemporaryDirectory() as d:
            node, testnet = pathlib.Path(d) / "node", pathlib.Path(d) / "testnet"
            env = pathlib.Path(d) / "env"
            testnet.write_text(f"#!/bin/sh\nmkdir -p {env}\necho '{{}}' > {env}/dijkstra-genesis.json\necho made\n")
            testnet.chmod(0o755)
            script = (cluster.DIJKSTRA_GENESIS_SCRIPT.replace(cluster.OWN_NODE, str(node))
                      .replace("/opt/reference/bin/cardano-testnet", str(testnet)).replace("/tmp/env", str(env)))
            for version, written in (("11.1.3", ""), ("11.2.4", ""), ("12.0.0", "{}\n"), ("12.0.1", "{}\n"), ("12.1.0", "{}\n")):
                node.write_text(f"#!/bin/sh\necho 'cardano-node {version} - linux-x86_64 - ghc-9.6'\necho 'git rev 0'\n")
                node.chmod(0o755)
                ran = subprocess.run(["/bin/sh", "-c", script], capture_output=True, text=True, check=True)
                self.assertEqual(ran.stdout, written, version)

    def test_the_environment_is_fitted_only_where_an_image_wrote_a_dijkstra_genesis(self):
        config = {"ExperimentalProtocolsEnabled": True, "Protocol": "Cardano"}
        for code, names, put_paths in ((1, (), []), (0, ("dijkstra-genesis.json",),
                                                      ["/work/env/dijkstra-genesis.json", "/work/env/configuration.yaml"])):
            put = {}
            with (patch.object(cluster, "in_ref", lambda *_, **__: subprocess.CompletedProcess([], code, "{}", "")),
                  patch.object(cluster, "read_json", lambda *_, **__: dict(config)),
                  patch.object(cluster, "put_file", lambda _, path, text, **__: put.__setitem__(path, text))):
                self.assertEqual(cluster.for_node_images("own"), names)
            self.assertEqual(list(put), put_paths)
            if put:
                self.assertEqual(json.loads(put["/work/env/configuration.yaml"]), {"Protocol": "Cardano"})


    def test_a_cli_command_naming_a_pools_socket_runs_that_pools_release(self):
        script = cluster.cli_dispatcher({2: "ref:11"})
        with tempfile.TemporaryDirectory() as d:
            path = pathlib.Path(d) / "cardano-cli"
            path.write_text(script.replace("exec /opt/node-bin/2/cardano-cli", "echo theirs")
                            .replace("exec /opt/reference/bin/cardano-cli", "echo own"))

            def ran(*args, socket=None, queried=None, cwd=None, cdpath=None):
                env = {"PATH": "/usr/bin:/bin", **({"CARDANO_NODE_SOCKET_PATH": socket} if socket else {}),
                       **({"DEVNET_QUERIED_SOCKET": queried} if queried else {}),
                       **({"CDPATH": cdpath} if cdpath else {})}
                return subprocess.run(["/bin/sh", str(path), *args], capture_output=True, text=True,
                                      env=env, cwd=cwd, check=True).stdout.split()[0]
            self.assertEqual(ran("query", "tip", "--socket-path", "/work/env/socket/node2/sock"), "theirs")
            self.assertEqual(ran("query", "tip", socket="/work/env/socket/node2/sock"), "theirs")
            self.assertEqual(ran("query", "tip", "--socket-path", "/work/env/socket/node1/sock"), "own")
            self.assertEqual(ran("query", "tip", "--socket-path", "/data/sockets/node.socket"), "own",
                             "the Scala node's socket is no pool's")
            self.assertEqual(ran("address", "build"), "own")
            proxied = ("query", "ledger-state", "--socket-path", "/work/pin/ls.sock")
            self.assertEqual(ran(*proxied), "own")
            self.assertEqual(ran(*proxied, queried="/work/env/socket/node2/sock"), "theirs",
                             "a proxy's query goes to the release of the node the proxy fronts")
            self.assertEqual(ran("query", "tip", "--socket-path", "/work/env/socket/node1/sock",
                                 socket="/work/env/socket/node2/sock"), "own",
                             "the explicit socket, which cardano-cli prefers, decides over the environment")
            self.assertEqual(ran("query", "tip", "--socket-path", "/work/env/socket/node2/sock",
                                 socket="/work/env/socket/node1/sock"), "theirs")
            self.assertEqual(ran("query", "tip", "--socket-path", "/work/env/socket/node2/sock",
                                 queried="/work/env/socket/node1/sock"), "own",
                             "a proxy's hint names the node behind it, whatever socket the command is given")
            self.assertEqual(ran("query", "tip", "--socket-path=/work/env/socket/node2/sock"), "theirs")
            pool2 = pathlib.Path(d) / "env" / "socket" / "node2"
            pool2.mkdir(parents=True)
            for spelling in ("node2/sock", "./node2/sock", "node2/../node2/sock", f"{pool2}/./sock"):
                self.assertEqual(ran("query", "tip", "--socket-path", spelling, cwd=pool2.parent), "theirs",
                                 f"{spelling} names pool 2's socket from {pool2.parent}")
            elsewhere = pathlib.Path(d) / "elsewhere"
            (elsewhere / "node2").mkdir(parents=True)
            self.assertEqual(ran("query", "tip", "--socket-path", "node2/sock", cwd=pool2.parent,
                                 cdpath=str(elsewhere)), "theirs", "an exported CDPATH does not move the socket")
            self.assertEqual(ran("query", "tip", "--socket-path", "/sock", cwd=pool2), "own",
                             "a socket at the root is not one in the working directory")
            self.assertEqual(ran("query", "tip", "--socket-path", "/work/env/socket/node2/sock.bak"), "own")
            self.assertEqual(ran("query", "tip", "--socket-path", "a b/socket/node2/sock"), "theirs",
                             "a path with a space is one argument")
        self.assertEqual(cluster.cli_path(2, {2: "ref:11"}), "/opt/node-bin/2/cardano-cli")
        self.assertEqual(cluster.cli_path(1, {2: "ref:11"}), "/opt/reference/bin/cardano-cli")

    def test_the_reference_container_puts_the_dispatchers_first_only_with_node_images(self):
        def env(args):
            return dict(args[i + 1].split("=", 1) for i, a in enumerate(args) if a == "-e")
        plain, other = env(cluster.reference_args("repin0")), env(cluster.reference_args("repin0", "/tmp/x"))
        self.assertTrue(plain["PATH"].startswith("/opt/reference/bin:"))
        self.assertTrue(other["PATH"].startswith("/opt/node-bin:/opt/reference/bin:"))
        self.assertEqual(plain["CARDANO_CLI"], other["CARDANO_CLI"], "cardano-testnet keeps the image's cli")

    def test_pool_names_only_its_haskell_pools(self):
        # `pool --node-image`: the Scala node holds one pool's keys, and only the other two run a Haskell node
        self.assertEqual(cluster.node_images(["ref:11"], pools=(2, 3)), {2: "ref:11", 3: "ref:11"})
        with self.assertRaises(ValueError):
            cluster.node_images(["1=ref:11"], pools=(2, 3))

    def test_a_started_pool_runs_the_dispatcher_with_its_directory_among_the_arguments(self):
        commands = []
        with patch.object(cluster, "in_ref", return_value=unittest.mock.Mock(stdout="3002")), \
                patch.object(cluster, "docker", side_effect=lambda *a, **k: commands.append(a[-1])):
            cluster.start_nodes("repin0", (2,))
        self.assertEqual(len(commands), 1)
        self.assertIn('exec "$CARDANO_NODE" run ', commands[0])
        self.assertIn("/node-data/node2/", commands[0], "the dispatcher picks a pool's node by its directory")


class RestartScenarioTest(unittest.TestCase):
    def test_a_stop_that_reached_the_limit_is_a_hang(self):
        from devnet.scenarios.restart import stop_problem
        self.assertIsNone(stop_problem(3.2, True))
        self.assertIn("did not exit", stop_problem(30.0, True))
        self.assertIn("without a shutdown snapshot", stop_problem(3.0, False))

    def test_the_restart_must_restore(self):
        from devnet.scenarios.restart import restore_problem
        self.assertIsNone(restore_problem([{"event": "snapshotRestored"}]))
        self.assertIn("did not restore", restore_problem([{"event": "extended"}]))

    def test_the_snapshots_must_be_of_the_current_format(self):
        from devnet.scenarios.restart import format_problem
        self.assertIsNone(format_problem([b"SCRBSNPA", b"SCRBSNPA"]))
        self.assertIn("SCRBSNP5", format_problem([b"SCRBSNPA", b"SCRBSNP5"]))
        self.assertIn("SCRBSNP7", format_problem([b"SCRBSNPA", b"SCRBSNP7"]))
        self.assertIn("SCRBSNP8", format_problem([b"SCRBSNPA", b"SCRBSNP8"]))
        self.assertIn("SCRBSNP9", format_problem([b"SCRBSNPA", b"SCRBSNP9"]))
        self.assertIn("no snapshot", format_problem([]))

    def test_restart_identity_is_current(self):
        from devnet.scenarios.restart import identity_problem
        self.assertIsNone(identity_problem("scarab network identity v9\nmagic 42\n"))
        self.assertIn("v6", identity_problem("scarab network identity v6\nmagic 42\n"))
        self.assertIn("no network identity", identity_problem(None))

    def test_retired_migration_flag_is_refused_before_starting_a_cluster(self):
        import io
        from unittest.mock import patch
        from devnet import cli
        with patch("sys.argv", ["devnet.py", "restart", "--migrate-from", "/unused"]), \
                patch("sys.stderr", io.StringIO()), patch("devnet.cli.restart") as run:
            with self.assertRaises(SystemExit) as refusal:
                cli.main()
            self.assertEqual(refusal.exception.code, 2)
            run.assert_not_called()
        with patch("sys.argv", ["devnet.py", "restart"]), patch("devnet.cli.restart") as run:
            cli.main()
            run.assert_called_once()
            self.assertEqual(run.call_args.args[0].command, "restart")


class PoolErasOwnershipTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = pathlib.Path(tmp.name) / "same-name"
        self.args = types.SimpleNamespace(name="same-name", byron_epochs=0, check_era=None, max_starvation_warnings=None)
        patched = patch.object(pool_eras, "data_root", return_value=self.root)
        patched.start()
        self.addCleanup(patched.stop)

    def test_directory_created_after_precheck_survives(self):
        def competing_run(args, *, acquire, **callbacks):
            self.root.mkdir()
            (self.root / "owner").write_text("another run")
            acquire(args.name, self.root)

        with patch.object(pool_eras, "up_eras", side_effect=competing_run), \
                patch.object(pool_eras, "docker") as start, self.assertRaises(FileExistsError):
            pool_eras.pool_eras(self.args)
        start.assert_not_called()
        self.assertEqual((self.root / "owner").read_text(), "another run")

    def test_reference_name_collision_acquires_no_container(self):
        def up(args, *, acquire, **callbacks):
            acquire(args.name, self.root)

        calls = []

        def fake_docker(command, *args, **kwargs):
            calls.append(command)
            if command == "create":
                raise SystemExit("name in use")
            if command == "ps":
                return types.SimpleNamespace(returncode=0, stdout="", stderr="")
            raise AssertionError(f"unexpected docker call: {command} {args}")

        with patch.object(pool_eras, "up_eras", side_effect=up), \
                patch.object(pool_eras, "docker", side_effect=fake_docker), self.assertRaisesRegex(SystemExit, "name in use"):
            pool_eras.pool_eras(self.args)
        self.assertEqual(calls[0], "create")
        self.assertNotIn("rm", calls)
        self.assertFalse(self.root.exists())

    def test_reference_start_failure_releases_created_container(self):
        def up(args, *, acquire, **callbacks):
            acquire(args.name, self.root)

        calls = []

        def fake_docker(command, *args, **kwargs):
            calls.append((command, *args))
            if command == "create":
                return types.SimpleNamespace(stdout="created-id")
            if command == "start":
                raise SystemExit("cannot start")
            if command == "ps":
                return types.SimpleNamespace(returncode=0, stdout="", stderr="")
            return types.SimpleNamespace(returncode=0, stdout="", stderr="")

        with patch.object(pool_eras, "up_eras", side_effect=up), patch.object(pool_eras, "docker", side_effect=fake_docker):
            with self.assertRaisesRegex(SystemExit, "cannot start"):
                pool_eras.pool_eras(self.args)
        self.assertEqual([c for c in calls[1:] if c[0] != "ps"], [("start", "created-id"), ("rm", "-f", "created-id")])
        self.assertFalse(self.root.exists())

    def test_explicit_starvation_limit_uses_producer_log(self):
        chain = [(tag, bytes([tag]), cbor.enc(cbor.Tag(24, cbor.enc([tag, []])))) for tag in range(2, 7)]

        def up(args, *, acquire, **callbacks):
            acquire(args.name, self.root)
            events = [{"event": "forged", "hash": ident.hex()} for _, ident, _ in chain]
            events.append({"event": "cpuStarvation"})
            pool_eras.SINGLE_FOLLOWER.log(self.root).write_text("".join(json.dumps(e) + "\n" for e in events))

        def fake_docker(command, *args, **kwargs):
            if command == "ps":
                return types.SimpleNamespace(returncode=0, stdout="", stderr="")
            return types.SimpleNamespace(returncode=0, stdout="test-ref", stderr="")

        with patch.object(pool_eras, "up_eras", side_effect=up), patch.object(pool_eras.ntclocal, "Session"), \
                patch.object(pool_eras, "docker", side_effect=fake_docker), \
                patch.object(pool_eras.ntclocal, "chain_from_origin", return_value=chain):
            self.args.max_starvation_warnings = 1
            pool_eras.pool_eras(self.args)
            self.args.max_starvation_warnings = 0
            with self.assertRaisesRegex(SystemExit, "1 cats-effect CPU-starvation warnings"):
                pool_eras.pool_eras(self.args)

    def test_producer_name_collision_releases_only_acquired_reference_id(self):
        def up(args, *, acquire, on_nodes_up, **callbacks):
            acquire(args.name, self.root)
            (self.root / "ports.json").write_text("{}")
            on_nodes_up(self.root)

        removed = []
        def docker(command, *args, **kwargs):
            if command == "create" and "--entrypoint" in args:
                return types.SimpleNamespace(stdout="new-ref-id")
            if command == "start":
                self.assertEqual(args, ("new-ref-id",))
                return
            if command == "create":
                expected_labels = pool_eras.container_labels("devnet", self.args.name)
                self.assertEqual(list(args[:len(expected_labels)]), expected_labels)
                self.assertTrue(any(a.startswith("xyz.kd5ujc.scarab.launch=") for a in args))
                raise SystemExit("producer name in use")
            if command == "ps":
                return types.SimpleNamespace(returncode=0, stdout="", stderr="")
            self.assertEqual(command, "rm")
            removed.append(args)

        with patch.object(pool_eras, "up_eras", side_effect=up), \
                patch.object(pool_eras, "freeze_classes"), patch.object(pool_eras, "scala_container", return_value=["run"]), \
                patch.object(pool_eras.subprocess, "run", return_value=types.SimpleNamespace(returncode=0, stdout=b"k", stderr=b"")), \
                patch.object(pool_eras, "docker", side_effect=docker), \
                self.assertRaisesRegex(SystemExit, "producer name in use"):
            pool_eras.pool_eras(self.args)
        self.assertEqual(removed, [("-f", "new-ref-id")])
        self.assertFalse(self.root.exists())


class PoolOracleTest(unittest.TestCase):
    """missed_leader_slots: every scheduled slot in the forger's window is forged or taken by another block."""
    SHELLEY = {"systemStart": "2026-01-01T00:00:00Z", "slotLength": 1, "epochLength": 100}

    @staticmethod
    def at(slot):
        return f"2026-01-01T00:{slot // 60:02d}:{slot % 60:02d}Z"

    def events(self, forged, other, end=90):
        ev = [{"event": "extended", "at": self.at(5), "block": {"slot": 5, "hash": "a"}}]
        ev += [{"event": "forged", "at": self.at(s), "slot": s, "hash": f"f{s}"} for s in forged]
        ev += [{"event": "extended", "at": self.at(s), "block": {"slot": s, "hash": f"o{s}"}} for s in other]
        # every slot of the window is handled but 30, which the forger passed over: each logs
        # `startLeadershipCheck`, and one not led then the line that ends it (#1742)
        ev += [{"event": e, "at": self.at(s), "slot": s} for s in range(6, end) if s not in (30, 50)
               for e in (("startLeadershipCheck",) if s % 2 else ("startLeadershipCheck", "nodeNotLeader"))]
        ev += [{"event": "startLeadershipCheck", "at": self.at(50), "slot": 50}]
        ev += [{"event": "extended", "at": self.at(end), "block": {"slot": end, "hash": "z"}}]
        return ev

    def test_all_accounted_for(self):
        r = pool.missed_leader_slots(self.events([10, 20], [40]), {0: [2, 10, 20, 40, 89, 95]}, self.SHELLEY)
        self.assertEqual(r["missed"], [])
        self.assertEqual(r["occupied"], [40])
        self.assertEqual(r["scheduled"], 3)  # 2 is before the window, 89 and 95 after its end
        self.assertEqual(r["absentEpochs"], [])

    def test_missed_slot_with_reason(self):
        r = pool.missed_leader_slots(self.events([10], []), {0: [10, 30, 50]}, self.SHELLEY)
        self.assertEqual(r["missed"], [30, 50])
        self.assertEqual(r["missedReasons"], {30: pool.NOT_STARTED, 50: "not reported"})

    def test_missed_slot_with_a_reference_skip_event(self):
        ev = self.events([10], [])
        # before the last line, which ends the window
        ev[-1:-1] = [{"event": "blockFromFuture", "at": self.at(50), "current slot": 50, "tip": 51},
                     {"event": "slotIsImmutable", "at": self.at(60), "slot": 60, "tip": "ab@60", "tipBlockNo": 3},
                     {"event": "noLedgerView", "at": self.at(70), "slot": 70},
                     {"event": "forgeFailed", "at": self.at(80), "slot": 80, "kind": "Assembly", "message": "x"}]
        r = pool.missed_leader_slots(ev, {0: [10, 50, 60, 70, 80]}, self.SHELLEY)
        self.assertEqual(r["missedReasons"], {50: "blockFromFuture", 60: "slotIsImmutable", 70: "noLedgerView",
                                              80: "forgeFailed: Assembly"})

    def test_epoch_without_schedule(self):
        r = pool.missed_leader_slots(self.events([10], [], end=250), {0: [10], 2: [210]}, self.SHELLEY)
        self.assertEqual(r["absentEpochs"], [1])

    def test_last_epoch_without_schedule_is_left_out_of_the_window(self):
        # the run ended a few seconds into epoch 1, before its schedule was read: the tail does not count
        r = pool.missed_leader_slots(self.events([10], [], end=150), {0: [10]}, self.SHELLEY)
        self.assertEqual(r["absentEpochs"], [])
        self.assertEqual(r["window"][1], 99)


class BoundaryHelperTests(unittest.TestCase):
    """The era-load helpers that state ledger boundaries (cardano-ledger Mary.TxOut / Mary.Value / Rewards)."""

    POLICY = b"\x11" * 28

    def test_mary_scaled_min_deposit(self):
        # ada only: the parameter; one 4-byte name: 6 + ceil((12 + 4 + 28) / 8) = 12 words, 1000000 // 27 per word
        self.assertEqual(eraload.mary_min_utxo(1_000_000, {}), 1_000_000)
        self.assertEqual(eraload.mary_min_utxo(1_000_000, {self.POLICY: {b"minb": 1}}), 37037 * (27 + 12))
        # the same name under two policies counts once: 24 + 5 + 56 bytes -> 11 words + 6
        two = {self.POLICY: {b"abcde": 1}, b"\x22" * 28: {b"abcde": 1}}
        self.assertEqual(eraload.mary_min_utxo(1_000_000, two), 37037 * (27 + 17))
        # never below the parameter
        self.assertEqual(eraload.mary_min_utxo(40, {self.POLICY: {b"minb": 1}}), 40)

    def test_value_size_search_hits_the_target(self):
        loader = eraload.EraLoad.__new__(eraload.EraLoad)
        for target, coin in [(4000, 30_000_000), (4001, 30_000_000), (5000, 40_000_000), (5001, 40_000_000)]:
            assets = loader.sized_assets(self.POLICY, target, coin)
            self.assertEqual(eraload.value_bytes(coin, assets), target)
            # and the same bytes as the CBOR encoder produces
            value = [coin, {self.POLICY: dict(assets[self.POLICY])}]
            self.assertEqual(len(cbor.enc(value)), target)

    def test_pre_allegra_reward_choice(self):
        # entries are [type, pool, amount]; the leader reward (type 1) is the minimum, then the lower pool
        self.assertEqual(eraview.aggregated_pre_allegra([[0, b"\x01", 5], [1, b"\x09", 7]]), 7)
        self.assertEqual(eraview.aggregated_pre_allegra([[1, b"\x09", 7], [1, b"\x02", 3]]), 3)
        self.assertEqual(eraview.aggregated_pre_allegra([[0, b"\x09", 7], [0, b"\x02", 3]]), 3)

    def test_previous_protocol_major(self):
        pp = [0] * 14 + [[2, 0]] + [0] * 3
        self.assertEqual(eraview.previous_major([None, None, None, pp], 1), 2)
        self.assertIsNone(eraview.previous_major([], 1))

    def test_shelley_epochs_extend_the_plan(self):
        class A:
            shelley_epochs = 3
        plan = cluster.era_plan(A)
        self.assertEqual(plan[:4], [("shelley", 2)] * 3 + [("allegra", 3)])
        self.assertEqual(cluster.era_plan(object()), cluster.ERA_PLAN)


class RelayHandshakeTest(unittest.TestCase):
    def line(self, ns, msg):
        return json.dumps({"ns": ns, "data": {"event": {"kind": "Send", "msg": {"msg": msg}}}}, separators=(",", ":"))

    def test_proposals_and_acceptances_are_read_from_the_handshake_trace(self):
        log = "\n".join([
            "not json",
            self.line("Net.PeerSelection.Churn", "MsgAcceptVersion NodeToNodeV_9 []"),
            self.line("Net.Handshake.Remote.Send.ProposeVersions", "MsgProposeVersions (fromList [(NodeToNodeV_14,TList [])])"),
            self.line("Net.Handshake.Remote.Receive.AcceptVersion", "MsgAcceptVersion NodeToNodeV_15 (TList [])"),
            '{"ns":"Net.Handshake.Remote.Receive.AcceptVersion","data":{}}',
        ])
        got = relay_scenario.relay_handshakes(log)
        self.assertEqual(got["proposed"], ["MsgProposeVersions (fromList [(NodeToNodeV_14,TList [])])"])
        self.assertEqual(got["accepted"], ["MsgAcceptVersion NodeToNodeV_15 (TList [])"])


class StallEvidenceTest(unittest.TestCase):
    def test_stall_evidence_collects_events_and_dumps(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            self.assertIsNone(util.stall_evidence(root))
            flags, volume = util.stall_dump_arguments(root)
            self.assertEqual(flags, ["--stall-dump", "/stall"])
            self.assertEqual(volume, f"{root / 'stall'}:/stall")
            (root / "follower.jsonl").write_text(
                json.dumps({"event": "extended"}) + "\n" + json.dumps({"event": "stalled", "peerBlock": 9}) + "\n"
                + json.dumps({"event": "stallState", "sessions": []}) + "\n")
            (root / "stall" / "fiber-dump-1.txt").write_text("fibers")
            evidence = util.stall_evidence(root)
            self.assertEqual([e["event"] for e in evidence["events"]], ["stalled", "stallState"])
            self.assertEqual(evidence["fiberDumps"], [{"file": "stall/fiber-dump-1.txt", "bytes": 6}])


if __name__ == "__main__":
    unittest.main()


class RefusedFixtureTest(unittest.TestCase):
    def test_build_keeps_the_vrf_sequence_and_the_refusals_that_replay(self):
        with tempfile.TemporaryDirectory() as d:
            run = pathlib.Path(d)
            (run / "vrf-txs.jsonl").write_text(
                json.dumps({"context": "genesis pools", "protocolMajor": 11, "pools": {}}) + "\n"
                + json.dumps({"label": "xvrf-new-1", "outcome": "accepted", "tx": "00"}) + "\n")
            (run / "negative-txs.jsonl").write_text("".join(json.dumps(e) + "\n" for e in (
                {"label": "xunelected-hot0-ab", "expected": ["UnelectedCommitteeVoters"], "tx": "01"},
                {"label": "xrefoverlap-pv10-cd", "expected": ["BabbageNonDisjointRefInputs"], "tx": "02"},
                {"label": "xrefoverlap-v3-ef", "expected": ["ReferenceInputsNotDisjointFromInputs"], "tx": "03"})))
            lines = refused_fixture.build(run)
        self.assertEqual([l["scenario"] for l in lines], ["vrf", "vrf", "unelected", "refoverlap"])


class RedeemerIndexTest(unittest.TestCase):
    """`erarefusal.redeemer_index` against a fake load whose reference refuses every other submission."""

    class Session:
        def __init__(self, load):
            self.load = load

        def __enter__(self):
            return self

        def __exit__(self, *exc):
            return False

        def submit(self, tx, era_index):
            self.load.submitted.append(tx)
            return b"\x81" if len(self.load.submitted) % 2 else None

    class Load:
        ERA_INDEX = {"alonzo": 4, "babbage": 5, "conway": 6}
        act = eraload.EraLoad.act

        def __init__(self, utxo):
            self.stop, self.tip, self.name = types.SimpleNamespace(is_set=lambda: False), {"slot": 1}, "t"
            self.utxo, self.submitted, self.kept, self.logs, self.confirmed = utxo, [], [], [], []
            self.refusal_evidence = []
            self.cases = eraload.Cases()

        def snapshot(self):
            by = {}
            for txin, (address, coin, assets) in self.utxo.items():
                by.setdefault(address, []).append((txin, coin, assets))
            return 0, 5, by

        def funds(self, address):
            return sorted(self.snapshot()[2].get(address, []), key=lambda u: -u[1])

        def lsq_factory(self):
            return RedeemerIndexTest.Session(self)

        def keep_tx(self, file, entry):
            self.kept.append((file, entry))

        def confirm(self, txid):
            self.confirmed.append(txid)
            return True

        def log(self, entry):
            self.logs.append(entry)

    def run_era(self, era):
        from devnet import erarefusal
        from devnet.eraplutus import DATUM, FUND, OK
        wallet = eraload.Wallet(__import__("random").Random(1))
        h = eratx.plutus_script_hash(OK, 1)
        locked = eratx.enterprise_address(h, script=True)
        setup = "cd" * 32
        load = self.Load({(setup, 1): (wallet.address, 3_000_000, {}), (setup, 3): (wallet.address, 60_000_000, {}),
                          (setup, 6): (locked, FUND, {}), (setup, 7): (wallet.address, 60_000_000, {})})
        context = {"node": "n", "protocol": {}, "command": "c", "commit": "x", "dirty": False, "image": "i"}
        with patch.object(erarefusal, "run_context", lambda *_: context), \
                patch.object(erarefusal, "rendering", lambda *_: "refused"):
            erarefusal.redeemer_index(load, era, wallet, [1, h], h, [b"\x11" * 28, b"\x22" * 28], locked,
                                      eratx.blake2b(eratx.enc(DATUM)), ((setup, 6), FUND, {}), [(setup, 1)],
                                      [(setup, ix) for ix in range(1, 7)], {1: [0] * 166})
        return setup, load

    def test_every_verdict_is_kept_with_the_outputs_spent(self):
        setup, load = self.run_era("babbage")
        files = {f for f, _ in load.kept}
        self.assertEqual(files, {"redeemer-index.jsonl"})
        entries = [e for _, e in load.kept]
        self.assertEqual([e["label"] for e in entries], [
            "babbage-missing-redeemers-every-purpose", "babbage-repeated-certificate-redeemers-0-1",
            "babbage-repeated-certificate-no-redeemer", "babbage-distinct-certificates-redeemer-0",
            "babbage-repeated-certificate-redeemer-0"])
        self.assertEqual([e["verdict"] for e in entries], ["refused", "accepted"] * 2 + ["refused"])
        self.assertTrue(all(("reason" in e) == (e["verdict"] == "refused") for e in entries))
        self.assertEqual(len(load.confirmed), 2, "each accepted transaction is waited for")
        every = entries[0]["spent"]
        self.assertEqual(set(every), {f"{setup}#7", f"{setup}#6", f"{setup}#1"},
                         "the funding input, the script-locked one and the collateral")
        self.assertEqual(len(cbor_items(bytes.fromhex(every[f"{setup}#6"]))), 3, "the locked output keeps its datum")
        self.assertEqual(entries[0]["costModelPlutusV1"], [0] * 166)

    def test_conway_delegates_to_two_pools(self):
        _, load = self.run_era("conway")
        self.assertEqual([e["label"] for _, e in load.kept], [
            "conway-missing-redeemers-every-purpose", "conway-distinct-certificates-redeemer-0",
            "conway-distinct-certificates-redeemers-0-1"])

    def test_each_era_sends_its_declared_cases_and_misses_none(self):
        from devnet import erarefusal
        for era in erarefusal.REDEEMER_INDEX_ERAS:
            with self.subTest(era=era):
                _, load = self.run_era(era)
                self.assertEqual([e["label"] for _, e in load.kept], erarefusal.redeemer_index_cases(era))
                self.assertFalse([l for l in load.logs if "redeemerIndexIncomplete" in l])

    def test_a_case_whose_submission_fails_is_reported_missing(self):
        from devnet import erarefusal

        def fail(session, tx, era_index):
            raise ConnectionError("closed")
        with patch.object(self.Session, "submit", fail):
            _, load = self.run_era("alonzo")
        self.assertEqual(load.kept, [])
        self.assertIn({"redeemerIndexIncomplete": "alonzo", "missing": erarefusal.redeemer_index_cases("alonzo")},
                      load.logs)

    def assemble(self, rows, existing=None):
        """`refused-fixture --redeemer-index` over a run directory holding `rows`, into a destination that holds
        `existing` (or does not exist): the exit it raised, if any, and the destination's contents after it."""
        with tempfile.TemporaryDirectory() as d:
            run, out = pathlib.Path(d) / "run", pathlib.Path(d) / "out.jsonl"
            run.mkdir()
            (run / "redeemer-index.jsonl").write_text("".join(json.dumps(r) + "\n" for r in rows))
            if existing is not None:
                out.write_text(existing)
            exited = None
            with patch.object(refused_fixture, "data_root", lambda name: run), \
                    contextlib.redirect_stdout(io.StringIO()):
                try:
                    refused_fixture.refused_fixture(types.SimpleNamespace(
                        name="t", out=str(out), raw_plutus=False, redeemer_index=True))
                except SystemExit as e:
                    exited = e
            return exited, (out.read_text() if out.exists() else None)

    def complete(self):
        from devnet import erarefusal
        return [{"label": label, "verdict": "refused", "tx": "00"} for label in erarefusal.redeemer_index_labels()]

    def test_the_fixture_is_the_run_directory_line_for_line(self):
        rows = self.complete()
        self.assertEqual(len(rows), 13)
        exited, written = self.assemble(rows)
        self.assertIsNone(exited)
        self.assertEqual([json.loads(l) for l in written.splitlines()], rows)

    def test_an_incomplete_recording_writes_no_fixture(self):
        rows = self.complete()
        cases = {
            "no Alonzo case": [r for r in rows if not r["label"].startswith("alonzo-")],
            "one case missing": [r for r in rows if r["label"] != "babbage-repeated-certificate-no-redeemer"],
            "a case recorded twice": rows + [rows[4]],
            "an unexpected case": rows + [{"label": "conway-repeated-certificate-redeemer-0", "verdict": "refused"}],
        }
        for name, recorded in cases.items():
            for existing in (None, "the fixture as it was\n"):
                with self.subTest(name, destination="new" if existing is None else "existing"):
                    exited, after = self.assemble(recorded, existing)
                    self.assertIsNotNone(exited, "an incomplete recording must refuse")
                    self.assertIn("incomplete", str(exited.code))
                    self.assertEqual(after, existing, "nothing is written, and an existing fixture is left as it was")


def cbor_items(raw):
    """The items of a CBOR array, decoded."""
    return ntcquery.decode_all(raw)


class SubmissionVerdictTest(unittest.TestCase):
    """What `expect_rejected` makes of the CLI's answer (the xvrf-dup-active observation: error "", not refused)."""
    EXPECTED = ["VRFKeyHashAlreadyRegistered"]
    LEDGER = ("Command failed: transaction submit\nError: Error while submitting tx: ShelleyTxValidationError "
              "ShelleyBasedEraConway (ConwayApplyTxError (ConwayCertsFailure (CertFailure (PoolFailure "
              "(VRFKeyHashAlreadyRegistered x y)))))\nCallStack (from HasCallStack):")

    def kind(self, code, out="", err=""):
        return eraload.submission_verdict(code, out, err, self.EXPECTED).kind

    def test_a_ledger_refusal_naming_the_predicate_is_refused(self):
        self.assertEqual(self.kind(1, err=self.LEDGER), "refused")

    def test_a_refusal_says_whether_the_failure_list_is_exactly_the_expected_one(self):
        single = self.LEDGER.replace("(VRFKeyHashAlreadyRegistered x y)))))",
                                     "(VRFKeyHashAlreadyRegistered x y))) :| []))")
        v = eraload.submission_verdict(1, "", single, self.EXPECTED)
        self.assertEqual((v.kind, v.match, v.failures), ("refused", eraload.ListMatch.EXACT, 1))
        # negative control: an extra failure still names the predicate, but the match is labelled CONTAINS
        extra = single.replace(":| []", ':| [ConwayUtxowFailure (UtxoFailure (FeeTooSmallUTxO "a, b"))]')
        v = eraload.submission_verdict(1, "", extra, self.EXPECTED)
        self.assertEqual((v.kind, v.match, v.failures), ("refused", eraload.ListMatch.CONTAINS, 2))
        # the text without its list (the old fixture form) cannot be classified
        self.assertEqual(eraload.submission_verdict(1, "", self.LEDGER, self.EXPECTED).match,
                         eraload.ListMatch.UNPARSED)
        self.assertEqual(eraload.match_counts([eraload.ListMatch.EXACT, eraload.ListMatch.CONTAINS, None]),
                         {"exact": 1, "contains": 1, "unparsed": 0})

    def test_a_predicate_is_named_as_a_whole_constructor(self):
        prefix = self.LEDGER.replace("VRFKeyHashAlreadyRegistered", "VRFKeyHashAlreadyRegisteredPOOL")
        self.assertEqual(self.kind(1, err=prefix), "wrongReason")

    def test_the_failure_list_ignores_separators_in_strings_and_brackets(self):
        text = 'Error: (ConwayApplyTxError (A "a)\\" :| [" (b c) :| [B [1,2], C {x = 1, y = 2}]))'
        self.assertEqual(refusaltext.failure_list(text), ['A "a)\\" :| [" (b c)', "B [1,2]", "C {x = 1, y = 2}"])
        self.assertIsNone(refusaltext.failure_list("Error: (ConwayApplyTxError (A :| [B]"))
        self.assertIsNone(refusaltext.failure_list("Network.Socket.connect: does not exist"))

    def test_a_ledger_refusal_for_another_reason_is_wrong_reason(self):
        other = self.LEDGER.replace("VRFKeyHashAlreadyRegistered", "StakePoolCostTooLow")
        self.assertEqual(self.kind(1, err=other), "wrongReason")

    def test_a_zero_exit_is_an_acceptance_even_without_output(self):
        v = eraload.submission_verdict(0, "", "", self.EXPECTED)
        self.assertEqual(v.kind, "accepted")
        self.assertNotEqual(v.text, "")
        self.assertEqual(self.kind(0, out="Transaction successfully submitted."), "accepted")

    def test_a_failure_without_a_ledger_text_is_no_verdict(self):
        self.assertEqual(self.kind(1), "noVerdict")
        self.assertEqual(self.kind(137), "noVerdict")
        self.assertEqual(self.kind(126, err="OCI runtime exec failed: exec failed"), "noVerdict")
        self.assertEqual(self.kind(1, err="Network.Socket.connect: does not exist (No such file or directory)"),
                         "noVerdict")

    def load(self, answers):
        load = eraload.EraLoad("t", lambda: None, log=lambda m: None)
        calls = []

        def sh(script, stdin=None, timeout=60):
            calls.append(script)
            code, out, err = answers[min(len(calls), len(answers)) - 1]
            return subprocess.CompletedProcess([], code, out, err)
        load.sh = sh
        return load, calls

    def expect(self, load):
        with patch.object(eraload.eratx, "envelope", return_value="{}"), patch.object(eraload.time, "sleep"), \
                patch.object(load, "keep_tx"):
            return load.expect_rejected("conway", b"\x00", "lbl", self.EXPECTED)

    def test_no_verdict_is_submitted_again_and_the_last_verdict_counts(self):
        load, calls = self.load([(1, "", ""), (1, "", ""), (1, "", self.LEDGER)])
        self.assertTrue(self.expect(load))
        self.assertEqual(len(calls), 3)
        self.assertEqual(load.stats, {"negativeOk": 1})

    def test_an_acceptance_is_final_and_kept_for_the_scenario(self):
        load, calls = self.load([(0, "", "")])
        self.assertFalse(self.expect(load))
        self.assertEqual(len(calls), 1)
        self.assertEqual(load.last_verdict.kind, "accepted")
        self.assertEqual(load.stats, {"negativeUnexpected": 1})

    def test_persistent_silence_is_reported_as_unexpected_after_the_attempts(self):
        load, calls = self.load([(1, "", "")])
        self.assertFalse(self.expect(load))
        self.assertEqual(len(calls), eraload.NO_VERDICT_ATTEMPTS)
        self.assertEqual(load.last_verdict.kind, "noVerdict")


class ExtendedOutcomeTest(unittest.TestCase):
    def outcome(self, results, done, protocol, unexpected=0):
        return govextra.extended_outcome(results, set(done), protocol, unexpected)

    OK = {"ok": True, "tries": 1}
    GENERIC = ("xfund", "xrewards", "xscriptreg")
    BEFORE_11 = GENERIC + ("xrefoverlap-pre11",)
    ALL = BEFORE_11 + ("xrefoverlap-11", "xvrf")

    def test_all_stages_done_passes(self):
        results = {k: self.OK for k in self.ALL}
        self.assertEqual(self.outcome(results, results, 11), ([], {}))

    def test_a_stage_that_reported_ok_false_fails_the_run(self):
        results = {k: self.OK for k in self.ALL[:-1]}
        results["xvrf"] = {"ok": False, "tries": 1, "error": ""}
        failures, na = self.outcome(results, self.ALL[:-1], 11)
        self.assertEqual(na, {})
        self.assertEqual(len(failures), 1)
        self.assertIn("xvrf reported ok:false", failures[0])

    def test_a_stage_that_failed_then_succeeded_passes(self):
        results = {k: self.OK for k in self.ALL}
        self.assertEqual(self.outcome({**results, "xscriptreg": {"ok": True, "tries": 2}}, results, 11), ([], {}))

    def test_the_stages_of_protocol_11_before_it_are_not_applicable_with_their_reason(self):
        results = {k: self.OK for k in self.BEFORE_11}
        failures, na = self.outcome(results, results, 10)
        self.assertEqual(failures, [])
        self.assertEqual(sorted(na), ["xrefoverlap-11", "xvrf"])
        self.assertIn("protocol version 11", na["xvrf"])

    def test_the_stage_before_11_applies_from_the_first_conway_version(self):
        results = {k: self.OK for k in self.GENERIC}
        failures, na = self.outcome(results, results, 9)
        self.assertEqual(failures, ["extended stage xrefoverlap-pre11 did not complete (protocol version 9 reached)"])
        self.assertEqual(sorted(na), ["xrefoverlap-11", "xvrf"])

    def test_an_applicable_stage_that_never_ran_fails(self):
        results = {k: self.OK for k in self.ALL[:-1]}
        failures, na = self.outcome(results, results, 11)
        self.assertEqual(na, {})
        self.assertIn("xvrf did not complete", failures[0])

    def test_no_protocol_seen_makes_every_stage_not_applicable_never_a_pass_by_silence_of_applicable_ones(self):
        failures, na = self.outcome({}, [], None)
        self.assertEqual(failures, [])
        self.assertEqual(set(na), set(govextra.LIGHT_STAGES))

    def test_unexpected_negative_cases_fail(self):
        results = {k: self.OK for k in self.ALL}
        failures, _ = self.outcome(results, results, 11, unexpected=1)
        self.assertEqual(len(failures), 1)

    def test_pending_stages_are_those_applicable_not_done_and_not_given_up(self):
        ext = govextra.Extended(types.SimpleNamespace(), full=False)
        self.assertEqual(govextra.extended_pending(ext), [])
        ext.max_protocol = ext.pv = 11
        self.assertEqual(sorted(govextra.extended_pending(ext)), sorted(self.ALL[:3] + self.ALL[4:]))
        ext.done.update(self.GENERIC + ("xrefoverlap-11",))
        ext.failed["xvrf"] = "diverged"
        self.assertEqual(govextra.extended_pending(ext), [])

    def test_a_stage_of_a_version_window_the_chain_left_is_no_longer_waited_for(self):
        ext = govextra.Extended(types.SimpleNamespace(), full=False)
        ext.done.update(self.GENERIC)
        ext.max_protocol = ext.pv = 10
        self.assertEqual(govextra.extended_pending(ext), ["xrefoverlap-pre11"])
        ext.max_protocol = ext.pv = 11
        self.assertEqual(sorted(govextra.extended_pending(ext)), ["xrefoverlap-11", "xvrf"])

    def test_the_light_set_owns_the_hard_forks_only_in_the_e2e(self):
        self.assertIsNone(govextra.Extended(types.SimpleNamespace(), full=False).walk)
        self.assertIsNone(govextra.Extended(types.SimpleNamespace(dynamic_forks=True), full=True).walk)
        self.assertIsNotNone(govextra.Extended(types.SimpleNamespace(dynamic_forks=True), full=False).walk)


class ExtendedStageTest(unittest.TestCase):
    def ext(self):
        logs = []
        load = types.SimpleNamespace(log=logs.append, stats={})
        return govextra.Extended(load, full=False), logs

    def test_a_divergence_ends_the_stage_failed_for_good_and_is_recorded(self):
        ext, logs = self.ext()

        def run():
            raise govextra.ReferenceDiverged("xvrf-dup-active: accepted")
        ext.stage("xvrf", run)
        self.assertEqual(ext.results["xvrf"], {"ok": False, "tries": 1, "error": "xvrf-dup-active: accepted", "protocol": None})
        calls = []
        ext.stage("xvrf", lambda: calls.append(1))
        self.assertEqual(calls, [])  # never retried
        self.assertIn({"extended": True, "stage": "xvrf", "ok": False, "tries": 1,
                       "error": "xvrf-dup-active: accepted"}, logs)

    def test_a_stage_records_the_protocol_version_it_ran_at(self):
        ext, _ = self.ext()
        ext.pv = 11
        ext.stage("xvrf", lambda: True)
        self.assertEqual(ext.results["xvrf"]["protocol"], 11)
        ext.pv = 12
        ext.stage("xother", lambda: None, tries=2)
        self.assertEqual(ext.results["xother"]["protocol"], 12)
        self.assertEqual(ext.limits["xother"], 2)

    def test_a_falsy_result_is_retried_up_to_the_tries(self):
        ext, _ = self.ext()
        calls = []
        for _ in range(8):
            ext.stage("xvrf", lambda: calls.append(1) and None)
        self.assertEqual(len(calls), govextra.Extended.TRIES)
        self.assertFalse(ext.results["xvrf"]["ok"])

    def test_vrf_cases_stop_on_an_accepted_duplicate(self):
        ext, _ = self.ext()
        accepted = eraload.Verdict("accepted", "")

        def sh(script):
            return types.SimpleNamespace(stdout="aa" * 28)

        def act(*a, **kw):
            ext.l.last_verdict = accepted
            return False
        ext.l.sh, ext.l.act, ext.l.keep_tx = sh, act, lambda *a: None
        ext.l.pool_cold = [types.SimpleNamespace(hash=bytes(28))] * 3
        with self.assertRaises(govextra.ReferenceDiverged):
            ext.vrf_cases({"stakePoolDeposit": 500_000_000, "protocolVersion": {"major": 11}})
        self.assertEqual(ext.done, {"xvrf-context"})


class FreezeClassesTest(unittest.TestCase):
    def setUp(self):
        self.tmp = pathlib.Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.tmp, ignore_errors=True)
        self.repo = self.tmp / "checkout"
        self.run = self.tmp / "run"
        self.cp = self.repo / "node/target/runtime-classpath.txt"
        self.cp.parent.mkdir(parents=True)
        self.patch = patch.object(cluster, "REPO", self.repo)
        self.patch.start()
        self.addCleanup(self.patch.stop)

    def compiled(self, path, content=b"compiled"):
        path.mkdir(parents=True)
        (path / "Main.class").write_bytes(content)
        return path

    def test_freezes_worktree_classes_and_keeps_dependency_paths(self):
        classes = self.compiled(self.repo / "node/target/scala-3.3.8/classes")
        jar = "/work/.cache/scarab/dependency.jar"
        self.cp.write_text(f"/work/node/target/scala-3.3.8/classes:{jar}")
        self.assertEqual(cluster.freeze_classes(self.run), f"/run/classes/node:{jar}")
        (classes / "Main.class").write_bytes(b"rebuilt")
        self.assertEqual((self.run / "classes/node/Main.class").read_bytes(), b"compiled")

    def test_missing_module_fails_before_replacing_a_previous_freeze(self):
        self.compiled(self.repo / "node/target/scala-3.3.8/classes")
        old = self.compiled(self.run / "classes/node", b"previous")
        self.cp.write_text("/work/node/target/scala-3.3.8/classes:/work/ledger/target/scala-3.3.8/classes")
        with self.assertRaisesRegex(SystemExit, "missing compiled classes.*ledger"):
            cluster.freeze_classes(self.run)
        self.assertEqual((old / "Main.class").read_bytes(), b"previous")

    def test_a_checkout_without_its_classpath_is_refused_with_the_command_that_writes_it(self):
        with self.assertRaisesRegex(SystemExit, "runtime-classpath.txt; run node/runtimeClasspathFile"):
            cluster.class_sources()

    def test_empty_classes_and_wrong_checkout_paths_are_refused(self):
        (self.repo / "node/target/classes").mkdir()
        for entry in ("/work/node/target/classes", "/other/checkout/node/target/classes", ""):
            self.cp.write_text(entry)
            with self.subTest(entry=entry), self.assertRaises(SystemExit):
                cluster.freeze_classes(self.run)
        self.assertFalse((self.run / "classes").exists())

    def test_explicit_previous_build_must_have_every_module(self):
        self.cp.write_text("/work/node/target/classes:/work/ledger/target/classes")
        previous = self.tmp / "previous"
        self.compiled(previous / "node")
        with self.assertRaisesRegex(SystemExit, "missing compiled classes.*ledger"):
            cluster.freeze_classes(self.run, previous)
        self.compiled(previous / "ledger", b"old-ledger")
        self.assertEqual(cluster.freeze_classes(self.run, previous), "/run/classes/node:/run/classes/ledger")
        self.assertEqual((self.run / "classes/ledger/Main.class").read_bytes(), b"old-ledger")


class CacheDirTest(unittest.TestCase):
    """Where the dependency cache is, from a main checkout or a linked worktree."""

    def setUp(self):
        self.tmp = pathlib.Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.tmp, ignore_errors=True)
        self.main = self.tmp / "main"
        self.tree = self.main / ".claude" / "worktrees" / "w1"
        (self.main / ".cache" / "tools").mkdir(parents=True)
        (self.main / ".cache" / "tools" / "sbt-launch.jar").write_bytes(b"jar")
        (self.tree / ".cache").mkdir(parents=True)  # the empty mount point of a worktree
        self.common = str(self.main / ".git")

    def test_environment_variable_wins(self):
        other = self.tmp / "elsewhere"
        other.mkdir()
        self.assertEqual(util.cache_dir(self.tree, {"SCARAB_CACHE_DIR": str(other)}, self.common), other.resolve())

    def test_populated_own_cache_is_used(self):
        self.assertEqual(util.cache_dir(self.main, {}, ".git"), self.main / ".cache")

    def test_worktree_with_empty_cache_uses_the_main_checkout(self):
        self.assertEqual(util.cache_dir(self.tree, {}, self.common), self.main / ".cache")

    def test_worktree_with_an_empty_mount_point_tree_uses_the_main_checkout(self):
        # a build container leaves `.cache/scarab` behind as an empty (often root-owned) mount point
        (self.tree / ".cache" / "scarab").mkdir()
        self.assertEqual(util.cache_dir(self.tree, {}, self.common), self.main / ".cache")

    def refusal(self, repo, common, **options):
        with self.assertRaises(SystemExit) as refused:
            util.cache_dir(repo, {}, common, **options)
        return str(refused.exception)

    def test_a_worktree_with_no_populated_cache_is_refused(self):
        shutil.rmtree(self.main / ".cache" / "tools")
        message = self.refusal(self.tree, self.common)
        for part in ("SCARAB_CACHE_DIR", str(self.tree / ".cache"), str(self.main / ".cache")):
            self.assertIn(part, message)
        # the main checkout's cache absent, as before its first build, is the same case
        (self.main / ".cache").rmdir()
        self.assertIn("SCARAB_CACHE_DIR", self.refusal(self.tree, self.common))
        self.assertEqual(util.cache_dir(self.tree, {"SCARAB_CACHE_DIR": str(self.tmp / "new")}, self.common),
                         (self.tmp / "new").resolve())

    def test_a_main_checkout_before_its_first_build_uses_its_own_cache_and_says_so(self):
        shutil.rmtree(self.main / ".cache" / "tools")
        for present in (True, False):  # a CI runner's `mkdir -p .cache`, then a fresh clone
            with self.subTest(present=present):
                if not present:
                    (self.main / ".cache").rmdir()
                said = []
                self.assertEqual(util.cache_dir(self.main, {}, ".git", notice=said.append), self.main / ".cache")
                self.assertEqual(len(said), 1)
                self.assertIn(str(self.main / ".cache"), said[0])
                self.assertIn("SCARAB_CACHE_DIR", said[0])

    def test_a_populated_writable_cache_is_used_silently(self):
        said = []
        util.cache_dir(self.main, {}, ".git", notice=said.append)
        util.cache_dir(self.tree, {}, self.common, notice=said.append)
        self.assertEqual(said, [])

    def test_a_cache_this_user_cannot_write_is_refused(self):
        proper = self.main / ".cache" / "scarab"
        written = [proper / name for name in ("boot", "coursier", "ivy")]
        for directory in written:
            directory.mkdir(parents=True)
        for blocked in (self.main / ".cache", proper, *written):
            def access(path, mode, blocked=blocked):
                return path.resolve() != blocked.resolve()

            for repo, common in ((self.main, ".git"), (self.tree, self.common)):
                with self.subTest(blocked=blocked, repo=repo):
                    message = self.refusal(repo, common, access=access)
                    self.assertIn("SCARAB_CACHE_DIR", message)
                    self.assertIn(f"cannot write {blocked}", message)
            with self.subTest(blocked=blocked, given=True), self.assertRaises(util.CacheRefused) as refused:
                util.cache_dir(self.tree, {"SCARAB_CACHE_DIR": str(self.main / ".cache")}, self.common, access=access)
            self.assertIn(f"cannot write {blocked}", str(refused.exception))

    @unittest.skipIf(os.geteuid() == 0, "root may write any directory")
    def test_a_read_only_directory_is_refused_by_the_real_check(self):
        cache = self.main / ".cache"
        cache.chmod(0o555)
        self.addCleanup(cache.chmod, 0o755)
        self.assertIn("SCARAB_CACHE_DIR", self.refusal(self.main, ".git"))

    def test_a_run_needs_a_populated_cache_and_not_a_writable_one(self):
        cache = self.main / ".cache"
        cache.chmod(0o555)
        self.addCleanup(cache.chmod, 0o755)
        for repo, common in ((self.main, ".git"), (self.tree, self.common)):
            self.assertEqual(util.runtime_cache(repo, {}, common), cache)
        cache.chmod(0o755)
        shutil.rmtree(cache / "tools")
        for repo, common in ((self.main, ".git"), (self.tree, self.common)):
            with self.subTest(repo=repo), self.assertRaises(util.CacheRefused) as refused:
                util.runtime_cache(repo, {}, common)
            self.assertIn("SCARAB_CACHE_DIR", str(refused.exception))

    def test_a_run_refuses_an_empty_cache_that_is_given_too(self):
        given = self.tmp / "given"
        env = {"SCARAB_CACHE_DIR": str(given)}
        for present in (False, True):
            if present:
                given.mkdir()
            with self.subTest(present=present), self.assertRaises(util.CacheRefused):
                util.runtime_cache(self.main, env, ".git")
        (given / "jar").write_text("")
        given.chmod(0o555)
        self.addCleanup(given.chmod, 0o755)
        self.assertEqual(util.runtime_cache(self.main, env, ".git"), given.resolve())

    def test_the_devnet_mounts_the_cache_it_runs_from(self):
        import argparse
        with patch.object(cluster, "runtime_cache", return_value=pathlib.Path("/c")), \
                patch.object(cluster, "jdk_image", return_value="scarab-jdk:test"):
            command = cluster.scala_container(argparse.Namespace(name="n"), pathlib.Path("/r"), "cp", "M", [])
        self.assertIn("/c:/work/.cache:ro", command)

    def test_the_place_of_the_cache_is_never_refused(self):
        shutil.rmtree(self.main / ".cache" / "tools")
        self.assertEqual(util.dependency_cache(self.tree, {}, self.common),
                         util.DependencyCache(self.tree / ".cache", False, False, self.main / ".cache"))

    def test_an_unwritable_mount_point_of_a_worktree_does_not_matter_when_the_main_cache_is_used(self):
        def access(path, mode):
            return self.tree not in path.parents

        self.assertEqual(util.cache_dir(self.tree, {}, self.common, access=access), self.main / ".cache")

    def test_both_cache_layouts_resolve_to_the_parent(self):
        # `.cache/scarab` (new), or `.cache/cardano-scala-lab` (old, or the symlink to the new): either way
        # the directory mounted at /work/.cache is `.cache` itself
        shutil.rmtree(self.main / ".cache" / "tools")
        for name in ("cardano-scala-lab", "scarab"):
            (self.main / ".cache" / name).mkdir()
            self.assertEqual(util.cache_dir(self.main, {}, ".git", notice=lambda text: None), self.main / ".cache")
            (self.main / ".cache" / name).rmdir()

    def test_main_checkout_from_relative_absolute_and_absent_common_dir(self):
        self.assertEqual(util.main_checkout(self.main, ".git"), self.main)
        self.assertEqual(util.main_checkout(self.tree, self.common), self.main)
        self.assertEqual(util.main_checkout(self.tree, ""), self.tree)


class StarvationWarningTest(unittest.TestCase):
    def test_starvation_warning_is_not_unparsed_output(self):
        import tempfile
        from devnet import util
        with tempfile.TemporaryDirectory() as d:
            p = pathlib.Path(d) / "follower.jsonl"
            p.write_text('{"event": "extended"}\n'
                         "[WARNING] Your app's responsiveness to a new asynchronous event (such as a new "
                         "connection, an upstream response, or a timer) was in excess of 100 milliseconds. "
                         "See https://typelevel.org/cats-effect/docs/core/starvation-and-tuning\n"
                         "cpu starvation: clock drift 200 milliseconds\n"
                         "something else\n")
            events, other = util.read_log(p)
            self.assertEqual(len(events), 1)
            self.assertEqual(other, ["something else"])
            self.assertEqual(util.starvation_warnings(p), 2)


class NtcQueriesTest(unittest.TestCase):
    def universe(self):
        cred = [0, b"\xab" * 28]
        return ntcqueries.Universe(pools=[b"\x01" * 28, b"\x02" * 28], creds=[tuple(cred)], dreps=[cred],
                                   drep_keys=[cred], addresses=[b"\x61" + b"\x00" * 28],
                                   txins=[[b"\x11" * 32, 0]], actions=[[b"\x22" * 32, 0]], committee=[cred])

    def test_battery_labels_are_unique_and_every_query_encodes(self):
        queries = ntcqueries.battery(self.universe())
        labels = [label for label, _, _ in queries]
        self.assertEqual(len(labels), len(set(labels)))
        for label, query, _ in queries:
            self.assertTrue(cbor.enc(query), label)

    def test_ledger_queries_are_wrapped_for_conway(self):
        by_label = {label: query for label, query, _ in ntcqueries.battery(self.universe())}
        self.assertEqual(by_label["GetCurrentPParams"], [0, [0, [6, [3]]]])
        self.assertEqual(by_label["top:GetChainPoint"], [3])
        self.assertEqual(by_label["hfc:GetInterpreter"], [0, [2, [0]]])

    def test_sets_are_tagged_and_sorted(self):
        # a credential set in the reference's `Ord`: a script (kind 1) before a key (kind 0), then
        # the hash, as a set read with cardano-binary's `fromCBOR` requires (#709)
        encoded = cbor.enc(ntcqueries.sset([[0, b"a"], [1, b"b"], [1, b"a"]]))
        self.assertEqual(encoded[:3], bytes.fromhex("d90102"))
        self.assertEqual(encoded[3:], cbor.enc([[1, b"a"], [1, b"b"], [0, b"a"]]))

    def test_every_battery_query_is_required(self):
        marked = {label for label, _, implemented in ntcqueries.battery(self.universe()) if not implemented}
        self.assertEqual(marked, set())

    def test_the_cli_queries_name_their_arguments(self):
        for label, text in ntc.CLI_QUERIES:
            self.assertFalse(text.startswith("query "), label)
        self.assertEqual(ntc.rendered("x\nError: boom\nCallStack"), "Error: boom")

    def test_the_current_slot_of_a_validity_refusal_is_not_masked(self):
        text = "Error: (OutsideValidityIntervalUTxO (ValidityInterval {invalidHereafter = SJust (SlotNo 1)}) (SlotNo 18204))) :| []"
        case = ntccases.Case("expired", b"", "OutsideValidityIntervalUTxO")
        raw = cbor.enc([[6, [[0, 18204]]]])
        outcome, row = ntc.judge_refusal(case, {"h": raw, "s": raw}, {"h": text, "s": text})
        self.assertIs(outcome, ntc.Refusal.EXACT)
        # negative control: the same refusal judged one slot later is a difference, in bytes and in text
        later = cbor.enc([[6, [[0, 18205]]]])
        outcome, row = ntc.judge_refusal(case, {"h": raw, "s": later},
                                         {"h": text, "s": text.replace("18204", "18205")})
        self.assertIs(outcome, ntc.Refusal.DIFFERS)
        self.assertFalse(row["rawEqual"] or row["textEqual"])
        self.assertFalse(outcome.passes)

    def test_monitor_extra_bursts_continue_chains_until_sampled(self):
        class FakeBuilder:
            def wallet(self, number):
                return {"txin": f"{'0' * 63}{number}#0", "lovelace": 10_000_000}

            def tx(self, w, fee):
                body = cbor.enc({0: w["txin"], 1: w["lovelace"] - fee})
                return b"\x84" + body + cbor.enc({}) + cbor.enc(True) + cbor.enc(None)

        b = FakeBuilder()
        chains = {n: ntc.chain_from(b, n, 2) for n in (1, 2, 3)}
        first_end = chains[1][1]
        self.assertEqual(first_end[1], 10_000_000 - 2 * 200000)
        self.assertEqual(first_end[0], f"{ntclocal.raw_tx_id(chains[1][0][-1]).hex()}#0")
        seen = []
        for txs in ntc.extra_bursts(b, chains, 2, lambda: len(seen) >= 4):
            seen.append(txs)
        self.assertEqual(len(seen), 4)
        # the fourth extra burst continues wallet 1's chain from the end of its second
        self.assertEqual(chains[1][1][1], 10_000_000 - 6 * 200000)
        unbounded = list(ntc.extra_bursts(b, chains, 1, lambda: False))
        self.assertEqual(len(unbounded), ntc.MONITOR_EXTRA_BURSTS)
        self.assertEqual(list(ntc.extra_bursts(b, chains, 1, lambda: True)), [])

    def test_a_submission_counts_only_when_one_tip_brackets_it(self):
        tip, other = (10, "aa"), (11, "bb")
        self.assertTrue(ntc.bracketed((tip, tip), (tip, tip)))
        self.assertFalse(ntc.bracketed((tip, other), (tip, tip)))
        self.assertFalse(ntc.bracketed((tip, tip), (other, other)))
        self.assertFalse(ntc.bracketed((None, None), (None, None)))
        self.assertFalse(ntc.Refusal.UNBRACKETED.passes)

    def test_a_tracked_divergence_holds_exactly_as_declared(self):
        case = ntccases.Case("withdrawal-network-flag-true", b"", "ConwayWithdrawalsMissingAccounts",
                             ntccases.Divergence(issue=412, reference_failures=2, scala_failures=1))
        self.assertEqual(case.divergence.issue, 412)
        both = cbor.enc([[6, [[8, 1], [1, 2]]]])
        first = cbor.enc([[6, [[8, 1]]]])
        text = {"h": "Error: (ConwayWithdrawalsMissingAccounts x :| [ConwayUtxowFailure y])",
                "s": "Error: (ConwayWithdrawalsMissingAccounts x :| [])"}
        outcome, row = ntc.judge_refusal(case, {"h": both, "s": first}, text)
        self.assertIs(outcome, ntc.Refusal.TRACKED_DIVERGENCE)
        self.assertEqual((row["referenceFailures"], row["scalaFailures"], row["issue"]), (2, 1, 412))
        self.assertFalse(row["rawEqual"])
        # a different first failure, or another count, is a difference
        other = cbor.enc([[6, [[9, 1]]]])
        self.assertIs(ntc.judge_refusal(case, {"h": both, "s": other}, text)[0], ntc.Refusal.DIFFERS)
        three = cbor.enc([[6, [[8, 1], [1, 2], [1, 3]]]])
        self.assertIs(ntc.judge_refusal(case, {"h": three, "s": first}, text)[0], ntc.Refusal.DIFFERS)
        # once the Scala refusal is the whole list, the exemption fails so that it is removed
        resolved = ntc.judge_refusal(case, {"h": both, "s": both}, {"h": text["h"], "s": text["h"]})[0]
        self.assertIs(resolved, ntc.Refusal.DIVERGENCE_RESOLVED)
        self.assertFalse(resolved.passes)

    def test_the_summary_counts_exact_cases_and_lists_tracked_divergences(self):
        rows = [(ntc.Refusal.EXACT, {"case": "a", "rawEqual": True, "textEqual": True, "referenceNamesRule": True}),
                (ntc.Refusal.TRACKED_DIVERGENCE,
                 {"case": "b", "rawEqual": False, "textEqual": False, "referenceNamesRule": True, "issue": 412,
                  "referenceFailures": 2, "scalaFailures": 1})]
        summary = ntc.submission_summary(rows)
        self.assertEqual((summary["cases"], summary["exact"], summary["rawEqual"]), (2, 1, 1))
        self.assertEqual(summary["trackedDivergences"], [{"case": "b", "issue": 412, "referenceFailures": 2,
                                                          "scalaFailures": 1}])
        self.assertEqual(summary["differences"], [])
        failed = ntc.submission_summary([(ntc.Refusal.DIVERGENCE_RESOLVED, {"case": "c", "rawEqual": True,
                                                                           "textEqual": True,
                                                                           "referenceNamesRule": True})])
        self.assertEqual([r["case"] for r in failed["differences"]], ["c"])

    def test_a_rule_is_named_as_a_whole_constructor(self):
        text = "(ConwayWithdrawalsMissingAccounts (Withdrawals {unWithdrawals = ...}))"
        self.assertTrue(ntc.names_constructor(text, "ConwayWithdrawalsMissingAccounts"))
        self.assertTrue(ntc.names_constructor(text, "Withdrawals"))
        self.assertFalse(ntc.names_constructor(text, "WithdrawalsMissing"))
        self.assertFalse(ntc.names_constructor("BabbageOutputTooSmallUTxO", "OutputTooSmallUTxO"))
        # 11.2.4's name of the same failure, as a whole identifier too
        self.assertTrue(ntc.names_constructor("(DelegAccountAlreadyRegistered (KeyHashObj", "StakeKeyRegisteredDELEG"))
        self.assertTrue(ntc.names_constructor("(StakeKeyRegisteredDELEG (KeyHashObj", "StakeKeyRegisteredDELEG"))
        self.assertFalse(ntc.names_constructor("XDelegAccountAlreadyRegistered", "StakeKeyRegisteredDELEG"))


class NtcQuerySessionTest(unittest.TestCase):
    def test_a_rejection_reason_is_what_follows_the_message_tag(self):
        raw = bytes.fromhex("82028182068182018200830518c401")
        self.assertEqual(ntcquery.LocalStateQuery._reason(raw), bytes.fromhex("8182068182018200830518c401"))

    def test_transactions_travel_as_cbor_in_cbor(self):
        self.assertEqual(cbor.enc([0, [6, cbor.Tag(24, b"\x01\x02")]]), bytes.fromhex("82008206d818420102"))


class SchedulingSummaryTest(unittest.TestCase):
    def test_summary_takes_the_worst_epoch_window_and_counts_warnings(self):
        import argparse
        from devnet import util
        events = [{"event": "extended"},
                  {"event": "ledgerEpoch", "scheduling": {"maxTimerLatenessMs": 12, "timersLateOver100Ms": 0,
                                                          "longestStepMs": 40, "longestStep": "block"}},
                  {"event": "ledgerEpoch", "scheduling": {"maxTimerLatenessMs": 35, "timersLateOver100Ms": 1,
                                                          "longestStepMs": 310, "longestStep": "epochBoundary"}}]
        with tempfile.TemporaryDirectory() as d:
            log = pathlib.Path(d) / "follower.jsonl"
            log.write_text("starvation-and-tuning\n")
            s = util.scheduling_summary(events, log, argparse.Namespace(scala_cpus=1.0))
        self.assertEqual(s["scalaCpus"], 1.0)
        self.assertEqual(s["cpuStarvationWarnings"], 1)
        self.assertEqual(s["epochWindows"], 2)
        self.assertEqual(s["maxTimerLatenessMs"], 35)
        self.assertEqual(s["timersLateOver100Ms"], 1)
        self.assertEqual((s["longestStepMs"], s["longestStep"]), (310, "epochBoundary"))

    def test_database_mounts_reuse_the_host_sibling_lease_inode(self):
        with tempfile.TemporaryDirectory() as d:
            db = pathlib.Path(d) / "db"
            db.mkdir()
            lock = db.parent / ".db.scarab-lock"
            mounts = cluster.database_mounts(db)
            inode = lock.stat().st_ino
            self.assertEqual(mounts, [f"{db}:/db", f"{lock}:/.db.scarab-lock"])
            self.assertEqual(cluster.database_mounts(db), mounts)
            self.assertEqual(lock.stat().st_ino, inode)
            self.assertEqual(list(db.iterdir()), [])
            alias = db.parent / "alias"
            alias.symlink_to(db, target_is_directory=True)
            self.assertEqual(cluster.database_mounts(alias)[1], mounts[1])


    def test_scala_container_uses_the_scenario_cpus(self):
        import argparse
        args = argparse.Namespace(name="n", scala_cpus=1.0)
        root = pathlib.Path("/r")
        for name, value in (("runtime_cache", pathlib.Path("/c")), ("jdk_image", "scarab-jdk:test")):
            stub = patch.object(cluster, name, return_value=value)  # a fresh checkout has no cache, nor CI's job Docker
            stub.start()
            self.addCleanup(stub.stop)
        self.assertIn("--cpus=1.0", cluster.scala_container(args, root, "cp", "M", []))
        self.assertIn("--cpus=2", cluster.scala_container(argparse.Namespace(name="n"), root, "cp", "M", []))
        self.assertIn("--cpus=3", cluster.scala_container(args, root, "cp", "M", [], cpus=3))


class AdoptionLatencyTest(unittest.TestCase):
    def adopted(self, slot, latency):
        return {"event": "adopted", "latencyMs": latency, "block": {"slot": slot, "hash": f"h{slot}"}}

    def test_the_first_block_by_slot_is_set_apart_whatever_the_log_order(self):
        events = [self.adopted(30, 12), {"event": "forged", "slot": 9, "hash": "h9"}, self.adopted(9, 1517),
                  self.adopted(20, 72)]
        self.assertEqual(pool.adoption_latency(events), {"first": 1517, "later": [72, 12]})
        self.assertEqual(pool.adoption_latency([]), {"first": None, "later": []})

    def test_a_cold_first_block_passes_and_the_same_latency_later_fails(self):
        self.assertEqual(pool.adoption_failures({"first": 1589, "later": [72, 11]}, 1000), [])
        self.assertEqual(pool.adoption_failures({"first": None, "later": []}, 1000), [])
        late = pool.adoption_failures({"first": 50, "later": [11, 1589]}, 1000)
        self.assertEqual(late, ["a block took 1589 ms from its slot's start to adoption (budget 1000 ms)"])

    def test_the_first_block_has_a_bound_of_its_own(self):
        over = pool.adoption_failures({"first": pool.COLD_FIRST_BLOCK_MS + 1, "later": [1001]}, 1000)
        self.assertEqual(len(over), 2)
        self.assertIn("first block", over[0])
        self.assertEqual(pool.adoption_failures({"first": pool.COLD_FIRST_BLOCK_MS, "later": [1000]}, 1000), [])

    def test_the_forgers_maximum_fails_only_for_a_block_the_log_does_not_hold(self):
        cold = {"first": 1589, "later": [72]}
        self.assertEqual(pool.adoption_failures(cold, 1000, counted=1589), [])
        self.assertEqual(pool.adoption_failures(cold, 1000, counted=None), [])
        unlogged = pool.adoption_failures(cold, 1000, counted=2400)
        self.assertEqual(len(unlogged), 1)
        self.assertIn("the log does not hold", unlogged[0])


class SlotClockTest(unittest.TestCase):
    SHELLEY = {"systemStart": "2026-10-11T12:00:00Z", "slotLength": 0.1}
    START = 1791720000  # 2026-10-11T12:00:00Z

    def event(self, kind, at_slot, millis, **extra):
        import datetime
        total = self.START + (at_slot * 100 + millis) / 1000
        stamp = datetime.datetime.fromtimestamp(total, datetime.timezone.utc).isoformat()
        return {"event": kind, "at": stamp, **extra}

    def test_a_clock_in_step_and_a_clock_a_second_behind(self):
        # a block forged 50 ms ahead of its slot and handed over (adopted) at its onset (#1101)
        in_step = [self.event("forged", 10, -50, hash="a", slot=10),
                   self.event("adopted", 10, 12, block={"slot": 10, "hash": "a"}),
                   self.event("extended", 20, 8, block={"slot": 20, "hash": "b"})]
        self.assertEqual(pool.slot_clock(in_step, self.SHELLEY), {"forgeLatencyMs": 12, "arrivalMs": 8})
        behind = [self.event("forged", 10, 960, hash="a", slot=10),
                  self.event("adopted", 10, 1010, block={"slot": 10, "hash": "a"}),
                  self.event("extended", 20, 9, block={"slot": 20, "hash": "b"}),
                  self.event("extended", 10, 12, block={"slot": 10, "hash": "a"})]
        clock = pool.slot_clock(behind, self.SHELLEY)
        self.assertEqual((clock["forgeLatencyMs"], clock["arrivalMs"]), (1010, 9))
        # a clock a second ahead hands its blocks over a second early
        ahead = [self.event("adopted", 10, -990, block={"slot": 10, "hash": "a"}),
                 self.event("extended", 20, 9, block={"slot": 20, "hash": "b"})]
        self.assertEqual(pool.slot_clock(ahead, self.SHELLEY)["forgeLatencyMs"], -990)
        self.assertEqual(pool.slot_clock([], self.SHELLEY), {"forgeLatencyMs": None, "arrivalMs": None})

    def test_the_host_is_overloaded_when_its_load_exceeds_its_cpus(self):
        calm = {"load1": 3.0, "load5": 4.0, "cpus": 24}
        busy = {"load1": 30.0, "load5": 20.0, "cpus": 24}
        self.assertFalse(pool.overloaded(calm, calm))
        self.assertTrue(pool.overloaded(calm, busy))
        self.assertEqual(set(pool.host_load()), {"load1", "load5", "cpus"})

class NtcLocalTest(unittest.TestCase):
    """The pure parts of the LocalTxMonitor and local ChainSync comparisons."""

    BODY = cbor.enc({0: [[bytes(32), 0]], 1: [], 2: 170000})
    TX = bytes([0x84]) + BODY + cbor.enc({}) + b"\xf5\xf6"

    def test_transaction_id_is_the_hash_of_the_original_body_bytes(self):
        self.assertEqual(ntclocal.raw_tx_id(self.TX), ntclocal.blake(self.BODY))
        item = cbor.enc([6, cbor.Tag(24, self.TX)])
        self.assertEqual(ntclocal.tx_id(item), ntclocal.blake(self.BODY))

    def test_block_point_is_the_slot_and_the_hash_of_the_header(self):
        header = [[7, 4242, bytes(32), bytes(32)], b"signature"]
        block = bytes([0x82, 0x06, 0x85]) + cbor.enc(header) + cbor.enc([]) * 4
        item = cbor.enc(cbor.Tag(24, block))
        self.assertEqual(ntclocal.block_point(item), (4242, ntclocal.blake(cbor.enc(header))))

    def test_block_item_is_the_second_element_of_a_roll_forward(self):
        item = cbor.enc(cbor.Tag(24, b"abc"))
        raw = cbor.enc([2, cbor.Raw(item), [[1, bytes(32)], 1]])
        self.assertEqual(ntclocal.block_item(raw), item)

    @staticmethod
    def followed(reference, scala):
        return {"reference": {"intersect": reference}, "scala": {"intersect": scala}}

    def test_live_follow_takes_a_fresh_tip_while_either_node_lacks_the_tip(self):
        # the Scala node trails the reference: the reference can have dropped the tip (6) while the
        # Scala node still serves it (5), which compares nothing
        for first in ((6, 6), (6, 5), (5, 6)):
            answers = iter([first, (5, 5)])
            tips = iter([(1, "aa"), (2, "bb")])
            seen = []
            result = ntclocal.live_follow(lambda: next(tips), lambda tip: seen.append(tip) or self.followed(*next(answers)))
            self.assertEqual(seen, [(1, "aa"), (2, "bb")])
            self.assertEqual(result["attempts"], 2)
            self.assertEqual(result["reference"]["intersect"], 5)

    def test_live_follow_stops_after_its_attempts_and_without_a_tip(self):
        result = ntclocal.live_follow(lambda: (1, "aa"), lambda tip: self.followed(6, 5), attempts=3)
        self.assertEqual((result["attempts"], result["reference"]["intersect"]), (3, 6))
        self.assertIsNone(ntclocal.live_follow(lambda: None, lambda tip: self.followed(5, 5)))

    def snapshot(self, slot, txs, replies=(("sizes", b"a"),)):
        return {"slot": slot, "txs": list(txs), "steps": list(replies)}

    def test_snapshots_compare_only_with_the_same_slot_and_transactions(self):
        a = self.snapshot(5, [b"t1"])
        self.assertEqual(ntclocal.compare_snapshots(a, self.snapshot(5, [b"t1"])), (True, []))
        self.assertEqual(ntclocal.compare_snapshots(a, self.snapshot(6, [b"t1"])), (False, []))
        self.assertEqual(ntclocal.compare_snapshots(a, self.snapshot(5, [b"t1", b"t2"])), (False, []))

    def test_a_differing_answer_of_comparable_snapshots_is_reported_by_step(self):
        a = self.snapshot(5, [], [("sizes", b"1"), ("measures", b"2")])
        b = self.snapshot(5, [], [("sizes", b"1"), ("measures", b"3")])
        self.assertEqual(ntclocal.compare_snapshots(a, b), (True, [("measures", b"2", b"3")]))


class FlaggedSubmissionTest(unittest.TestCase):
    def test_both_ledgers_must_show_this_transactions_collateral_return(self):
        applied = {"spend", "return"}
        for other in ({"spend", "collateral"}, {"spend"}, {"spend", "collateral", "return"}):
            for h, s in ((applied, other), (other, applied)):
                self.assertEqual(ntc.collateral_effects({"h": h, "s": s}, "spend", "collateral", "return"),
                                 {"collateralTaken": False, "spendKept": True})
        self.assertEqual(ntc.collateral_effects({"h": applied, "s": applied}, "spend", "collateral", "return"),
                         {"collateralTaken": True, "spendKept": True})
        self.assertEqual(ntc.collateral_effects({"h": applied, "s": {"return"}}, "spend", "collateral", "return"),
                         {"collateralTaken": True, "spendKept": False})

    def test_query_failure_keeps_the_verdict_and_attempts_both_diagnostics(self):
        args = types.SimpleNamespace(name="test")
        for query_reply in [(1, "socket closed"), (0, "{"), (0, "[]"), subprocess.TimeoutExpired("query", 1)]:
            with self.subTest(reply=query_reply):
                calls = []

                def submit(args, node, tx):
                    calls.append(node)
                    if node == "h":
                        raise OSError("reference unavailable")
                    return 0, "accepted"

                def read_log(*args, **kwargs):
                    calls.append("producer log")
                    raise OSError("log unavailable")

                with (patch.object(ntccases, "script_tx", return_value=(bytes.fromhex("84a0a0f4f6"), "collateral")),
                      patch.object(ntc, "submit_cli", side_effect=submit),
                      patch.object(ntc, "cli", side_effect=[(0, "{}"), query_reply]),
                      patch.object(ntc, "in_ref", side_effect=read_log)):
                    result = ntc.flagged_submission(args, {"txin": "spend"}, {})
                self.assertTrue(result["acceptedByScala"])
                self.assertFalse(result["collateralTaken"])
                self.assertEqual(result["queryError"]["node"], "s")
                self.assertEqual(result["referenceLogError"], "log unavailable")
                self.assertEqual(result["referenceAfterFailure"], {"error": "reference unavailable"})
                self.assertEqual(calls, ["s", "producer log", "h"])


class UserCliVerdictTest(unittest.TestCase):
    """What `ntccli` makes of the results of `cardano-cli latest` against the Scala node."""

    ok_tip = {"exit": 0, "output": "", "era": "Conway", "syncProgress": "100.00"}
    ok_build = {"buildExit": {"reference": 0, "scala": 0}, "buildOutput": {}, "bodiesEqual": True,
                "submitExit": 0, "reachedABlock": True}

    def test_all_passing_is_no_failure(self):
        self.assertEqual(ntccli.failures({"tip": self.ok_tip}, self.ok_build, []), [])

    def test_a_query_that_exits_non_zero_fails(self):
        failed = {"exit": 1, "output": "cardano-cli: bearer closed"}
        self.assertEqual(len(ntccli.failures({"tip": failed}, self.ok_build, [])), 1)

    def test_a_tip_that_is_not_conway_at_full_sync_fails(self):
        behind = {**self.ok_tip, "syncProgress": "99.00"}
        self.assertEqual(len(ntccli.failures({"tip": behind}, self.ok_build, [])), 1)

    def test_a_build_that_differs_or_a_submit_that_does_not_reach_a_block_fails(self):
        self.assertEqual(len(ntccli.failures({}, {**self.ok_build, "bodiesEqual": False}, [])), 1)
        self.assertEqual(len(ntccli.failures({}, {**self.ok_build, "reachedABlock": False}, [])), 1)

    def test_only_a_client_finishing_is_an_expected_close(self):
        bad = ["connection closed: read: broken pipe", "failed: IllegalArgumentException: boom",
               "network defect: boom", "service unavailable: script evaluation"]
        events = [{"event": "inbound", "state": "closed", "reason": r}
                  for r in ["closed by peer", "connection closed: closed by peer", "client finished"] + bad]
        events.append({"event": "inbound", "state": "accepted", "reason": None})
        self.assertEqual([e["reason"] for e in ntccli.unexpected_closes(events)], bad)
        self.assertEqual(len(ntccli.failures({}, self.ok_build, ntccli.unexpected_closes(events))), 1)


class PeercutPolicyTest(unittest.TestCase):
    def test_loss_requires_the_closed_policy_and_proxy_identity(self):
        event = {"event": "peerSelectionDemote", "action": "asynchronous",
                 "peer": "127.0.0.1:3400", "failure": "Transient"}
        self.assertTrue(peercut.transient_proxy_loss([event]))
        for field, bad in [("failure", "Misbehaved"), ("action", "done"),
                           ("peer", "127.0.0.1:3001"), ("event", "reconnecting")]:
            self.assertFalse(peercut.transient_proxy_loss([dict(event, **{field: bad})]))


class WaitListeningTest(unittest.TestCase):
    """Issue 609: the pool scenario starts the Scala node only once the Haskell pools listen."""

    TABLE = ("  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode\n"
             "   0: 0100007F:9C4B 00000000:0000 0A 00000000:00000000 00:00000000 00000000  1000        0 1 1\n"
             "   1: 0100007F:0D16 0100007F:9C4B 01 00000000:00000000 00:00000000 00000000  1000        0 2 1\n")

    def test_only_listening_sockets_count(self):
        self.assertEqual(cluster.listening_ports(self.TABLE), {0x9C4B})

    def test_returns_once_every_port_listens(self):
        tables = iter(["  sl  local_address\n", self.TABLE])
        with patch.object(cluster, "in_ref", side_effect=lambda *_: types.SimpleNamespace(stdout=next(tables))), \
                patch.object(cluster.time, "sleep"):
            cluster.wait_listening("n", [0x9C4B])

    def test_a_port_that_never_listens_fails(self):
        clock = iter(range(0, 1000, 50))
        with patch.object(cluster, "in_ref", return_value=types.SimpleNamespace(stdout=self.TABLE)), \
                patch.object(cluster.time, "monotonic", side_effect=lambda: next(clock)), \
                patch.object(cluster.time, "sleep"):
            with self.assertRaises(SystemExit):
                cluster.wait_listening("n", [0x9C4B, 3001], seconds=120)
