#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Whether the score node-diversity-conformance shows for Scarab still says what a run of today says.

    python3 -I -B scripts/conformance/drift.py --out DIR --inputs DIR

DIR holds the reports a run of `run.py` wrote, and `--inputs` the inputs it fetched. Three things are checked, and
each one found is a failure (exit status 1), as is a check that could not be made:

  * the pins: the corpora and the scoring at the pinned commits (`pins.json`) are those at the head of the site and
    of the CBOR dataset. The site counts every fixture a report leaves out as failed, so a corpus that grew lowers
    the score though nothing in Scarab changed;
  * the published reports (`latest/` in the reports repository) are of the pinned corpora;
  * no sample or fixture that the published report meets is missed by this run's report. The published report is the
    baseline, not the night before, so a regression stays a failure until it is fixed or published. A published
    report that leaves out what the run reports, or that cannot be compared with it, is a failure too.

A change of Amaru's fixtures that the site has not taken over is a note and no failure: the site then marks the report
outdated, and scores it by its own copy as before.

It changes nothing: moving a pin is a reviewed commit, and publishing is `publish.py`'s, on demand. GitHub is read
with `gh`.
"""
from __future__ import annotations

import argparse
import json
import subprocess
import sys
import urllib.request
from collections.abc import Callable
from pathlib import Path

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from conformance import inputs as fetching, outcomes, score  # noqa: E402
from conformance.publish import RAW  # noqa: E402
from conformance.scenarios import SCENARIOS, label  # noqa: E402
from conformance.summarize import INVALID, checked, explanation, run_items  # noqa: E402

# What of each pinned repository decides a score: a directory, and its entries that do. A page, a README or a
# preview report changes none.
WATCHED = {
    "site": {
        "scripts": ("build.py", "build_common.py"),
        "scenarios/cbor-decoding": ("build.py", "scenario.json", "schema.json"),
        "scenarios/ledger-rules": ("build.py", "scenario.json", "schema.json", "fixtures"),
        "scenarios/uplc-conformance": ("build.py", "scenario.json", "schema.json", "expectations.json"),
        "scenarios/uplc-turbo": ("build.py", "scenario.json", "schema.json"),
    },
    "cbor-dataset": {"dataset": ("conway", "dijkstra", "normalization")},
}
# The pin whose commit a report of the scenario names as its `dataset_commit`.
CORPUS = {"cbor-decoding": "cbor-dataset", "ledger-rules": "ledger-rules-documents"}
COMPARED = ("cbor-decoding", "ledger-rules", "uplc-conformance")
# Where the site asks for the newest ledger-rules corpus (03e2ce3a scenarios/ledger-rules/build.py:9-22).
AMARU_FIXTURES = "crates/amaru-ledger/tests/data/transaction/scenarios"
FAILED = (*INVALID, subprocess.CalledProcessError)


def gh(path: str) -> object:
    return json.loads(subprocess.run(["gh", "api", path], check=True, text=True, capture_output=True).stdout)


def published(name: str) -> bytes:
    with urllib.request.urlopen(f"{RAW}/latest/{name}.json.gz", timeout=60) as response:
        return response.read()


def entries(api: Callable[[str], object], repository: str, commit: str, directory: str) -> dict[str, str]:
    """The Git object of each entry of a directory at a commit."""
    listing = api(f"repos/{repository}/contents/{directory}?ref={commit}")
    if not isinstance(listing, list):
        raise ValueError(f"{repository} has no directory {directory} at {commit[:9]}")
    return {entry["name"]: entry["sha"] for entry in listing}


def stale_pins(pins: dict[str, fetching.Pin], api: Callable[[str], object] = gh) -> list[str]:
    """What changed upstream, after a pinned commit, of what decides a score."""
    problems = []
    for name, directories in WATCHED.items():
        repository, pinned = pins[name].spec["repository"], pins[name].spec["commit"]
        try:
            head = api(f"repos/{repository}/commits/HEAD")["sha"]
            if head == pinned:
                continue
            if name == "site":
                old, new = (set(entries(api, repository, commit, "scenarios")) for commit in (pinned, head))
                if old != new:
                    problems.append(f"the site's scenarios changed after {pinned[:9]}: "
                                    f"{', '.join(sorted(old ^ new))} at {head[:9]}")
            for directory, watched in directories.items():
                old, new = (entries(api, repository, commit, directory) for commit in (pinned, head))
                changed = [entry for entry in watched if old.get(entry) != new.get(entry)]
                if changed:
                    problems.append(f"the pin `{name}` ({pinned[:9]}) is behind {repository} at {head[:9]}: "
                                    f"{directory}/ changed in {', '.join(changed)}")
        except FAILED as error:
            problems.append(f"the pin `{name}` could not be compared with {repository}: {explanation(error)}")
    return problems


def notes(pins: dict[str, fetching.Pin], api: Callable[[str], object] = gh) -> list[str]:
    """Whether the site marks a report of the pinned ledger-rules corpus outdated, which changes no score."""
    spec = pins["ledger-rules-documents"].spec
    query = f"repos/{spec['repository']}/commits?path={AMARU_FIXTURES}&per_page=1"
    try:
        own, newest = (api(query + at)[0]["sha"] for at in (f"&sha={spec['commit']}", ""))
    except (*FAILED, IndexError) as error:
        return [f"whether Amaru's fixtures changed could not be read: {explanation(error)}"]
    return [] if own == newest else [f"the site marks the `ledger-rules` report outdated, though it scores it as before: "
                                     f"Amaru's fixtures changed at {newest[:9]}, after the pinned {spec['commit'][:9]}"]


def _vector(item: dict) -> str:
    return f"{item.get('id')} (Plutus {item.get('plutus_version')}, protocol {item.get('protocol_version')})"


def verdicts(scenario: str, report: dict, site: score.Site) -> dict[str, bool]:
    """Whether the report meets each fixture or vector the site expects and it reports, by name."""
    if scenario == "ledger-rules":
        reported = {str(item.get("id", ""))[:5] for item in report["scenarios"]}
        return {identifier: score.ledger(report, {identifier: expected}).met == 1
                for identifier, expected in site.ledger.items() if identifier in reported}
    reported = {_vector(item) for item in report["scenarios"]}
    return {_vector(expected): met for expected, met in zip(site.uplc, score.uplc_met(report, site.uplc), strict=True)
            if _vector(expected) in reported}


def listed(items: list[str]) -> str:
    return ", ".join(f"`{item}`" for item in items[:5]) + (", ..." if len(items) > 5 else "")


def compared(scenario: str, era: str | None, now: dict, before: dict, site: score.Site,
             pins: dict[str, fetching.Pin]) -> list[str]:
    """What is wrong with the published report `before`, given this run's report `now`."""
    name = label(scenario, era)
    if scenario in CORPUS:
        pinned = pins[CORPUS[scenario]].spec["commit"]
        if before.get("dataset_commit") != pinned:
            return [f"the published `{name}` is of the corpus {str(before.get('dataset_commit'))[:9]}, not the pinned "
                    f"{pinned[:9]}: publish a new report"]
    for report in (now, before):
        score.score_report(report, scenario, era, site)  # raises when the site could not read it as this era's
    if scenario == "cbor-decoding":
        comparison = outcomes.compare(now, before)
        if comparison["status"] != "compared":
            raise ValueError(comparison["reason"])
        lost, absent = comparison["new_mismatches"], []
    else:
        ours, theirs = verdicts(scenario, now, site), verdicts(scenario, before, site)
        lost = sorted(item for item, met in theirs.items() if met and not ours.get(item, False))
        absent = sorted(set(ours) - set(theirs))
    problems = [f"`{name}` misses {len(lost)} that the published report meets: {listed(lost)}"] if lost else []
    if absent:
        problems.append(f"the published `{name}` leaves out {len(absent)} that this run reports: {listed(absent)}: "
                        "publish a new report")
    return problems


def regressions(directory: Path, site: score.Site, pins: dict[str, fetching.Pin],
                latest: Callable[[str], bytes] = published) -> list[str]:
    """This run's reports against the published ones, of every scenario and era compared; one the run has no report
    of is a problem too."""
    problems = []
    items = {(item.get("scenario"), item.get("era")): item for item in run_items(directory)[1]}
    for scenario, era in ((scenario, era) for scenario in COMPARED for era in SCENARIOS[scenario].eras):
        name = label(scenario, era)
        try:
            item = items.get((scenario, era), {"detail": "the run has no outcome of it"})
            if item.get("status") != "report":
                raise ValueError(str(item.get("detail") or "the run gave no report"))
            now, _ = checked(directory, item, name)
            problems += compared(scenario, era, now, score.parse(latest(name)), site, pins)
        except FAILED as error:
            problems.append(f"`{name}` could not be compared with the published report: {explanation(error)}")
    return problems


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--out", type=Path, required=True, help="the run's reports and summary.json")
    parser.add_argument("--inputs", type=Path, required=True, help="the inputs the run fetched")
    args = parser.parse_args(argv)
    pins = fetching.load_pins()
    problems = stale_pins(pins)
    try:
        site = fetching.verified(pins["site"], args.inputs)
        if site is None:
            raise ValueError("the pinned site under --inputs is missing or not the one its receipt verified")
        problems += regressions(args.out, score.Site.read(site), pins)
    except FAILED as error:
        problems.append(f"the run's reports could not be read: {explanation(error)}")
    print("# Drift from the published score\n")
    print("\n".join(f"- {problem}" for problem in problems) if problems
          else "None: the pins are current, and the published reports are of them and met by this run.")
    print("".join(f"\nNote: {note}.\n" for note in notes(pins)), end="")
    return int(bool(problems))


if __name__ == "__main__":
    sys.exit(main())
