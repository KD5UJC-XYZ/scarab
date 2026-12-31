#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Ask for the release of what was just merged into a `release/*` branch.

    python3 scripts/request_release.py --branch release/alpha --cut SHA [--dry-run]

`.github/workflows/release-request.yml` runs this on every push to such a branch. It reads the version from the cut's
reviewed proposal (`release_proposal.py`), and starts `release-publication.yml` on `main` with `operation=reserve`, which
waits for the owner. It grants nothing: the publication checks the cut, the tag and the approval itself, and only its
App can create the tag. It asks for nothing, and says why, when publication is not switched on by the reviewed policy,
when the branch has moved on, or when this very cut is released already.

A cut without a valid proposal of its own is an error, as the branch exists to release what is merged into it: a merge
that brings a fix and no new proposal, a proposal with anything beside it, or one for another channel
(docs/release-publication.md#what-to-merge-into-a-release-branch).
"""
from __future__ import annotations

import argparse
import os
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parent))
from publication_common import GitHub, PublicationError, commit, load_json, require  # noqa: E402

WORKFLOW = "release-publication.yml"
POLICY = "release/publication-policy.json"
PREFIX = "release/"


def request(github, policy: dict, proposal, branch: str, cut: str, dry_run: bool = False) -> str:
    """What was done, in words. `proposal(cut)` gives the reviewed proposal's receipt."""
    commit(cut)
    require(branch.startswith(PREFIX), "releases start from a release/* branch")
    if policy.get("enabled") is not True:
        return f"no release asked for: publication is not switched on ({POLICY})"
    tip = github.get("/git/ref/heads/" + branch)["object"]["sha"]
    if tip != cut:
        return f"no release asked for: {branch} moved on to {tip}, whose own push asks"
    try:
        receipt = proposal(cut)
    except ValueError as error:
        raise PublicationError(f"nothing is released from {cut}: {error}. What a release branch takes: "
                               "docs/release-publication.md#what-to-merge-into-a-release-branch") from error
    channel, tag = receipt["channel"], "v" + receipt["version"]
    require(branch == PREFIX + channel, f"the proposal of {tag} is for {PREFIX}{channel}, not {branch}")
    existing = github.optional("/git/ref/tags/" + tag)
    if existing:
        at = existing["object"]["sha"]
        require(at == cut, f"{tag} is released already, from {at}: a new release needs a proposal of a new version")
        return f"no release asked for: {tag} is released already, from this cut"
    trusted = github.get("/git/ref/heads/main")["object"]["sha"]
    if not dry_run:
        github.request("POST", github.repo_path(f"/actions/workflows/{WORKFLOW}/dispatches"), payload={
            "ref": "main", "inputs": {"operation": "reserve", "source": cut, "tag": tag, "channel": channel,
                                      "trusted-source": trusted}})
    return (f"{'would ask' if dry_run else 'asked'} for the release {tag}: source {cut}, channel {channel}, "
            f"control plane {trusted}; it waits for the owner's approval")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--branch", required=True)
    parser.add_argument("--cut", required=True)
    parser.add_argument("--repository", default=os.environ.get("GITHUB_REPOSITORY", "KD5UJC-XYZ/scarab"))
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()
    root = Path(__file__).resolve().parents[1]

    def proposal(cut):
        from release_proposal import load_proposal
        return load_proposal(root, cut)["receipt"]
    said = request(GitHub(args.repository, os.environ.get("GH_TOKEN")), load_json(root / POLICY), proposal, args.branch,
                   args.cut, args.dry_run)
    print(said)
    if os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as summary:
            summary.write(said + "\n")


if __name__ == "__main__":
    try:
        main()
    except (PublicationError, ValueError) as error:
        sys.exit(f"request_release: {error}")
