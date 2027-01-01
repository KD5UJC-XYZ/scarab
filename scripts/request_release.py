#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Ask for the release that a merge into a `release/*` branch brought.

    python3 scripts/request_release.py --branch release/alpha --cut SHA [--dry-run]

`.github/workflows/release-request.yml` runs this from `main` on every push to such a branch, whose files it only reads.
What is released is the commit of the newest reviewed proposal in the branch (`release_proposal.released`), and the version
is that proposal's. It starts `release-publication.yml` on `main` with `operation=reserve`, which waits for the owner. It
grants nothing: the publication checks the commit, the tag and the approval itself, and only its App can create the tag.
It asks for nothing, and says why, when publication is not switched on by the reviewed policy, when a later merge brought another proposal,
or when the tag of this proposal exists.

A merge that brings no new proposal is an error, as the branch exists to release what is merged into it; so is a proposal
for another channel (docs/release-publication.md#what-to-merge-into-a-release-branch).
"""
from __future__ import annotations

import argparse
import os
from pathlib import Path
import subprocess
import sys

sys.path.insert(0, str(Path(__file__).resolve().parent))
from publication_common import GitHub, PublicationError, commit, load_json, require  # noqa: E402

WORKFLOW = "release-publication.yml"
POLICY = "release/publication-policy.json"
PREFIX = "release/"


def request(github, policy: dict, released, branch: str, cut: str, dry_run: bool = False) -> str:
    """What was done, in words. `released(cut)` gives the commit to release, its receipt, and whether this push brought it."""
    commit(cut)
    require(branch.startswith(PREFIX), "releases start from a release/* branch")
    if policy.get("enabled") is not True:
        return f"no release asked for: publication is not switched on ({POLICY})"
    tip = github.get("/git/ref/heads/" + branch)["object"]["sha"]
    what = "What a release branch takes: docs/release-publication.md#what-to-merge-into-a-release-branch"
    try:
        source, receipt, new = released(cut)
        if tip != cut:
            # a later merge that brought no proposal leaves this one the branch's, and does not ask for it
            latest, _, brought = released(tip)
            if brought or latest != source:
                return f"no release asked for: {branch} moved on to {tip}, which has a proposal of its own"
    except ValueError as error:
        raise PublicationError(f"nothing is released from {cut}: {error}. {what}") from error
    channel, tag = receipt["channel"], "v" + receipt["version"]
    require(new, f"this merge brought no new proposal, the branch's is still that of {tag}. {what}")
    require(branch == PREFIX + channel, f"the proposal of {tag} is for {PREFIX}{channel}, not {branch}")
    existing = github.optional("/git/ref/tags/" + tag)
    if existing:
        at = existing["object"]["sha"]
        require(at == source, f"{tag} exists, at {at}: propose a version that is not taken")
        return (f"no release asked for: {tag} is reserved for this proposal already. If it was not published, "
                "docs/release-publication.md says how to go on")
    trusted = github.get("/git/ref/heads/main")["object"]["sha"]
    if not dry_run:
        github.request("POST", github.repo_path(f"/actions/workflows/{WORKFLOW}/dispatches"), payload={
            "ref": "main", "inputs": {"operation": "reserve", "source": source, "tag": tag, "channel": channel,
                                      "trusted-source": trusted}})
    return (f"{'would ask' if dry_run else 'asked'} for the release {tag}: source {source}, channel {channel}, "
            f"control plane {trusted}; it waits for the owner's approval")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--branch", required=True)
    parser.add_argument("--cut", required=True)
    parser.add_argument("--repository", default=os.environ.get("GITHUB_REPOSITORY", "KD5UJC-XYZ/scarab"))
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()
    root = Path(__file__).resolve().parents[1]

    github = GitHub(args.repository, os.environ.get("GH_TOKEN"))

    def released(cut):
        import release_proposal
        if subprocess.run(["git", "-C", str(root), "cat-file", "-e", cut + "^{commit}"], capture_output=True).returncode != 0:
            # merged after this run's checkout
            subprocess.run(["git", "-C", str(root), "fetch", "--quiet", "origin", cut], check=True)
        return release_proposal.released(root, cut, "HEAD", "refs/remotes/origin/dev")
    said = request(github, load_json(root / POLICY), released, args.branch, args.cut, args.dry_run)
    print(said)
    if os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as summary:
            summary.write(said + "\n")


if __name__ == "__main__":
    try:
        main()
    except (PublicationError, ValueError, subprocess.CalledProcessError) as error:
        sys.exit(f"request_release: {error}")
