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
    baseline, not the night before, so a regression stays a failure until it is fixed or published.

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
from conformance.scenarios import label  # noqa: E402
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
            for directory, watched in directories.items():
                old, new = (entries(api, repository, commit, directory) for commit in (pinned, head))
                changed = [entry for entry in watched if old.get(entry) != new.get(entry)]
                if changed:
                    problems.append(f"the pin `{name}` ({pinned[:9]}) is behind {repository} at {head[:9]}: "
                                    f"{directory}/ changed in {', '.join(changed)}")
        except FAILED as error:
            problems.append(f"the pin `{name}` could not be compared with {repository}: {explanation(error)}")
    return problems


def missed(scenario: str, report: dict, site: score.Site) -> set[str]:
    """The samples or fixtures a report of the corpus does not meet, by name."""
    if scenario == "cbor-decoding":
        return set(outcomes.cbor(report)["mismatch_samples"])
    return {identifier for identifier, expected in site.ledger.items()
            if score.ledger(report, {identifier: expected}).met == 0}


def compared(scenario: str, era: str | None, now: dict, before: dict, site: score.Site,
             pins: dict[str, fetching.Pin]) -> list[str]:
    """What is wrong with the published report `before`, given this run's report `now`."""
    name = label(scenario, era)
    if scenario in CORPUS:
        pinned = pins[CORPUS[scenario]].spec["commit"]
        if before.get("dataset_commit") != pinned:
            return [f"the published `{name}` is of the corpus {str(before.get('dataset_commit'))[:9]}, not the pinned "
                    f"{pinned[:9]}: publish a new report"]
        lost = sorted(missed(scenario, now, site) - missed(scenario, before, site))
        shown = ", ".join(f"`{item}`" for item in lost[:5]) + (", ..." if len(lost) > 5 else "")
        return [f"`{name}` misses {len(lost)} that the published report meets: {shown}"] if lost else []
    met, was = (score.score_report(report, scenario, era, site).met for report in (now, before))
    return [f"`{name}` meets {met}, the published report {was}"] if met < was else []


def regressions(directory: Path, site: score.Site, pins: dict[str, fetching.Pin],
                latest: Callable[[str], bytes] = published) -> list[str]:
    """This run's reports against the published ones; a scenario of the run without a report is a problem too."""
    problems = []
    for item in run_items(directory)[1]:
        scenario, era = item.get("scenario"), item.get("era")
        if scenario not in COMPARED:
            continue
        name = label(scenario, era)
        try:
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
    return int(bool(problems))


if __name__ == "__main__":
    sys.exit(main())
