# SPDX-License-Identifier: Apache-2.0
"""check_differential_fuzz: each differential target must have run, on at least the cases its floor share leaves,
with each tally of its random run at or above its fraction of them."""
import contextlib
import io
import json
from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import check_differential_fuzz as check

FLOORS = {
    "t-verify": check.Floor(2, {"accepted": 0.1, "refused": 0.5, "key2": 0.01}),
    "t-prove": check.Floor(4, {"accepted": 0.9}),
}


def line(target, cases, run, seeds=None):
    record = {"target": target, "cases": cases, "seeds": seeds or {}, "run": run}
    return f"  differential {json.dumps(record, separators=(',', ':'))}"


GOOD = "\n".join([
    "[info] compiling",
    "  t-verify: 1000 cases, 200 accepted and 800 refused by both",
    line("t-verify", 1000, {"accepted": 200, "refused": 800, "key2": 20}),
    line("t-prove", 500, {"accepted": 500}),
])


class FloorsTest(unittest.TestCase):
    def test_a_complete_run_meets_its_floors(self):
        self.assertEqual(check.shortfalls(check.read_lines(GOOD), 1000, 2, FLOORS), [])

    def test_a_target_without_its_line_fails(self):
        text = GOOD.replace(line("t-prove", 500, {"accepted": 500}), "  t-prove: skipped: not set")
        self.assertEqual(check.shortfalls(check.read_lines(text), 1000, 2, FLOORS),
                         ["t-prove: no differential line, so it did not run against the libsodium oracle"])

    def test_a_share_raised_past_the_floor_fails_on_its_case_count(self):
        text = GOOD.replace(line("t-prove", 500, {"accepted": 500}), line("t-prove", 100, {"accepted": 100}))
        problems = check.shortfalls(check.read_lines(text), 1000, 2, FLOORS)
        self.assertEqual(problems[0], "t-prove: 100 cases, fewer than 500 (1000 // 4 * 2)")

    def test_a_tally_under_its_fraction_fails_and_a_missing_one_counts_as_zero(self):
        text = GOOD.replace(line("t-verify", 1000, {"accepted": 200, "refused": 800, "key2": 20}),
                            line("t-verify", 1000, {"accepted": 99, "refused": 901}))
        self.assertEqual(check.shortfalls(check.read_lines(text), 1000, 2, FLOORS), [
            "t-verify: 99 accepted in the random run, fewer than 100 (0.1 of 1000)",
            "t-verify: 0 key2 in the random run, fewer than 10 (0.01 of 1000)",
        ])

    def test_a_short_run_needs_only_the_fractions_that_round_to_a_case(self):
        text = "\n".join([line("t-verify", 2, {"refused": 1}), line("t-prove", 1, {})])
        self.assertEqual(check.shortfalls(check.read_lines(text), 4, 1, FLOORS), [])

    def test_the_last_line_of_a_target_counts(self):
        text = GOOD + "\n" + line("t-prove", 1, {"accepted": 1})
        self.assertEqual(check.read_lines(text)["t-prove"]["cases"], 1)

    def test_main_reads_the_log_and_exits_one_on_a_shortfall(self):
        with tempfile.TemporaryDirectory() as scratch:
            log = Path(scratch) / "fuzz.log"
            log.write_text("nothing ran\n")
            with contextlib.redirect_stdout(io.StringIO()) as out:
                self.assertEqual(check.main([str(log), "--cases", "10", "--seeds", "1"]), 1)
            self.assertIn("::error::sodium-ed25519: no differential line", out.getvalue())

    def test_one_log_is_judged_as_before(self):
        records = check.read_lines(GOOD)
        self.assertEqual({t: (r["cases"], r["run"]) for t, r in check.combine([records]).items()},
                         {t: (r["cases"], r["run"]) for t, r in records.items()})


def shard(seed_cases, verify_run, prove_run):
    """The log of one seed's shard of a run, `fuzz N k 1`: each target's line for that seed alone."""
    return "\n".join([line("t-verify", seed_cases // 2, verify_run), line("t-prove", seed_cases // 4, prove_run)])


class ShardsTest(unittest.TestCase):
    """The fuzz gate's four shards, one seed each, judged as one run of the four seeds (#1656)."""

    SHARDS = [shard(1000, {"accepted": 60, "refused": 440, "key2": 5}, {"accepted": 250}) for _ in range(4)]

    def runs(self, texts):
        return [check.read_lines(text) for text in texts]

    def test_the_shards_summed_meet_the_floors_of_the_whole_run(self):
        combined = check.combine(self.runs(self.SHARDS))
        self.assertEqual(combined["t-verify"]["cases"], 2000)
        self.assertEqual(combined["t-verify"]["run"], {"accepted": 240, "refused": 1760, "key2": 20})
        self.assertEqual(check.shortfalls(combined, 1000, 4, FLOORS), [])

    def test_one_shard_alone_falls_short_of_the_whole_run(self):
        problems = check.shortfalls(check.combine(self.runs(self.SHARDS[:1])), 1000, 4, FLOORS)
        self.assertIn("t-verify: 500 cases, fewer than 2000 (1000 // 2 * 4)", problems)

    def test_a_kind_rare_in_each_shard_is_counted_over_all_of_them(self):
        # 5 key2 per shard is under the 0.01 of 2000 that the whole run needs (20); the four shards make 20
        self.assertEqual(check.shortfalls(check.combine(self.runs(self.SHARDS)), 1000, 4, FLOORS), [])
        short = self.SHARDS[:3] + [shard(1000, {"accepted": 60, "refused": 440, "key2": 4}, {"accepted": 250})]
        self.assertEqual(check.shortfalls(check.combine(self.runs(short)), 1000, 4, FLOORS),
                         ["t-verify: 19 key2 in the random run, fewer than 20 (0.01 of 2000)"])

    def test_a_target_missing_from_one_shard_is_missing(self):
        texts = self.SHARDS[:3] + [line("t-verify", 500, {"accepted": 60, "refused": 440, "key2": 5})]
        self.assertEqual(check.shortfalls(check.combine(self.runs(texts)), 1000, 4, FLOORS),
                         ["t-prove: no differential line, so it did not run against the libsodium oracle"])

    def test_main_reads_every_log_and_names_only_the_one_without_a_target(self):
        # one seed's lines of the three production targets, for `--cases 10 --seeds 4`: summed over four logs they meet
        # the floors (Ed25519 20 cases, 12 refused; VRF verify 4 cases, 4 refused; VRF prove any)
        lines = {
            "sodium-ed25519": line("sodium-ed25519", 5, {"accepted": 1, "refused": 3, "key2": 1, "key4": 1, "key8": 1}),
            "sodium-vrf-verify": line("sodium-vrf-verify", 1, {"refused": 1}),
            "sodium-vrf-prove": line("sodium-vrf-prove", 1, {"accepted": 1}),
        }
        with tempfile.TemporaryDirectory() as scratch:
            logs = [Path(scratch) / f"fuzz-seed-{seed}.log" for seed in range(1, 5)]
            for log in logs:
                log.write_text("\n".join(lines.values()) + "\n")
            logs[3].write_text("\n".join(v for k, v in lines.items() if k != "sodium-vrf-prove") + "\n")
            arguments = [*map(str, logs), "--cases", "10", "--seeds", "4"]
            with contextlib.redirect_stdout(io.StringIO()) as out:
                self.assertEqual(check.main(arguments), 1)
            errors = [row for row in out.getvalue().splitlines() if row.startswith("::error::")]
            self.assertEqual(errors, [
                f"::error::{logs[3]}: no differential line for sodium-vrf-prove",
                "::error::sodium-vrf-prove: no differential line, so it did not run against the libsodium oracle",
            ])
            logs[3].write_text("\n".join(lines.values()) + "\n")
            with contextlib.redirect_stdout(io.StringIO()) as out:
                self.assertEqual(check.main(arguments), 0)
            self.assertIn("met their floors", out.getvalue())


class FloorNamesTest(unittest.TestCase):
    def test_the_floors_name_the_three_targets(self):
        self.assertEqual(sorted(check.FLOORS), ["sodium-ed25519", "sodium-vrf-prove", "sodium-vrf-verify"])


if __name__ == "__main__":
    unittest.main()
