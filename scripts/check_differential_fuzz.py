#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""The differential fuzz targets ran against the libsodium oracle, on as many cases as the run asked for, and both
sides agreed in each way often enough (#1418).

    check_differential_fuzz.py LOG [LOG ...] --cases N --seeds S

`SodiumTargets.run` (fuzz tests) prints one `differential {...}` line per target: the number of its random cases,
and the tallies of its seeds and of its random run, by kind: cases both sides accepted (`accepted`), both refused
(`refused`), and accepted cases built with a point of order 2, 4 or 8 added to the key (`key2`, `key4`, `key8`) or
to Gamma (`gamma2`, ...). FLOORS is the one place the fuzz workflows' floors are kept: for each target, the most it
may divide the run's N cases per seed by (its `share` in `SodiumTargets.all` may be lower, never higher), and the
least fraction of the cases that leaves that each tally of its random run must reach. The check requires each
target's line, at least N // share * S random cases, and each listed tally at or above its fraction of that number,
rounded down, so that a short run is held only to the fractions that make a whole case; the suite itself requires
each kind once, its seeds included.

A target that was skipped prints no line, so the check fails then too: a skipped comparison is not a pass.

Several logs are runs over disjoint seeds, the fuzz gate's shards (`fuzz N k 1` for k = 1 to 4, #1656), judged as one
run over all their seeds: each target's line of each log (its last, the run's total) is summed into one record, its
cases and the tallies of its random run, and S is the number of seeds of all the logs together. A seed's random cases
do not depend on the seeds run before it (`Runner.run` starts each from its own ScalaCheck seed), so the sums are the
tallies one run of all the seeds prints. A target that one of the logs does not report is missing from the sum.

Exit 0 when every target meets its floors, 1 with each shortfall listed. Pure standard library.
"""
from __future__ import annotations

import argparse
from dataclasses import dataclass
import json
from pathlib import Path
import re
import sys


@dataclass(frozen=True)
class Floor:
    share: int
    fractions: dict[str, float]


# The fractions are about a quarter of what the gate's seeds 1 to 4 gave (100000 cases per seed; the torsion kinds
# 0.52% to 0.69% of Ed25519's cases and 0.78% to 1.29% of the VRF's): a target whose generator stops reaching a kind
# falls below, a run of other seeds does not.
FLOORS = {
    "sodium-ed25519": Floor(2, {"accepted": 0.02, "refused": 0.5, "key2": 0.001, "key4": 0.001, "key8": 0.001}),
    "sodium-vrf-verify": Floor(8, {"accepted": 0.015, "refused": 0.5, "key2": 0.002, "key4": 0.002, "key8": 0.002,
                                   "gamma2": 0.002, "gamma4": 0.002, "gamma8": 0.002}),
    "sodium-vrf-prove": Floor(20, {"accepted": 0.99}),
}

LINE = re.compile(r"(?:^|\s)differential (\{.*\})\s*$")


def read_lines(text: str) -> dict[str, dict]:
    """The last `differential` line of each target in a log."""
    found = {}
    for line in text.splitlines():
        match = LINE.search(line)
        if match:
            record = json.loads(match.group(1))
            found[record["target"]] = record
    return found


def combine(runs: list[dict[str, dict]]) -> dict[str, dict]:
    """The records of runs over disjoint seeds as those of one run over all of them: for each target that every run
    reports, its cases and each tally of its random run summed. A target one of the runs does not report is left out,
    so `shortfalls` finds no line for it; the seeds' fixed cases (`seeds`), which every run checks, are not summed."""
    if not runs:
        return {}
    combined = {}
    for target in set.intersection(*(set(run) for run in runs)):
        records = [run[target] for run in runs]
        tallies: dict[str, int] = {}
        for record in records:
            for kind, count in record.get("run", {}).items():
                tallies[kind] = tallies.get(kind, 0) + count
        cases = sum(record["cases"] for record in records)
        combined[target] = {"target": target, "cases": cases, "run": tallies}
    return combined


def shortfalls(records: dict[str, dict], cases: int, seeds: int, floors: dict[str, Floor] = FLOORS) -> list[str]:
    """Each way the records fall short of the floors for a run of `cases` per seed and `seeds` seeds."""
    problems = []
    for target, floor in floors.items():
        record = records.get(target)
        if record is None:
            problems.append(f"{target}: no differential line, so it did not run against the libsodium oracle")
            continue
        least = cases // floor.share * seeds
        if record["cases"] < least:
            problems.append(f"{target}: {record['cases']} cases, fewer than {least} ({cases} // {floor.share} * {seeds})")
        run = record.get("run", {})
        for kind, fraction in floor.fractions.items():
            needed = int(fraction * least)
            if run.get(kind, 0) < needed:
                problems.append(f"{target}: {run.get(kind, 0)} {kind} in the random run, fewer than {needed} "
                                f"({fraction} of {least})")
    return problems


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("logs", type=Path, nargs="+", metavar="log",
                        help="the fuzz run's log, or the logs of runs over disjoint seeds")
    parser.add_argument("--cases", type=int, required=True, help="the run's cases per target and seed")
    parser.add_argument("--seeds", type=int, required=True, help="the number of seeds of all the logs together")
    args = parser.parse_args(argv)
    runs = [read_lines(log.read_text(errors="replace")) for log in args.logs]
    problems = [f"{log}: no differential line for {target}" for log, run in zip(args.logs, runs)
                for target in FLOORS if target not in run and len(runs) > 1]
    problems += shortfalls(combine(runs), args.cases, args.seeds)
    for problem in problems:
        print(f"::error::{problem}")
    if not problems:
        print(f"differential fuzz: {', '.join(FLOORS)} ran and met their floors")
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())
