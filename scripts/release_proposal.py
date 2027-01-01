#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Read a reviewed proposal from one exact Git cut; this does not authorize publication."""
import argparse
import json
from pathlib import Path
import re
import subprocess

import release_fragments as fragments
import release_notes
from publication_common import require
from release_identity import VERSION, channel_for_version


PROPOSAL = ".release/proposal.json"
MANIFEST = ".release-please-manifest.json"
AUTHORITY = "release-please-authority.json"
PROPOSAL_BRANCH_PREFIX = "release-please--branches--"
PROPOSAL_PATHS = (PROPOSAL, ".release/proposals/")
RECEIPT_NAME = re.compile(r"[0-9A-Za-z.+-]+\.json")
RECEIPT_KEYS = {"schemaVersion", "state", "tool", "target", "repository", "source", "authority", "version", "channel",
                "date", "maintenance", "nextVersion", "overrideReason", "configSha256", "commits", "fragmentPlan",
                "fragmentPlanSha256", "notesPath", "notesSha256", "generatedFiles", "pullRequestTitle",
                "pullRequestBodySha256"}
SHA256 = re.compile(r"[0-9a-f]{64}")


def require_authority(repo, source, receipt):
    """The receipt's baseline authority must be the reviewed authority file at its own source commit."""
    require(isinstance(receipt.get("authority"), dict), "proposal receipt has no baseline authority")
    try:
        reviewed = json.loads(fragments.blob(repo, source, AUTHORITY), object_pairs_hook=fragments.unique_object)
    except fragments.ReleaseError:
        raise fragments.ReleaseError("reviewed authority file is missing at the proposal source")
    require(receipt["authority"] == reviewed, "proposal receipt authority differs from the reviewed authority file")


def touched_receipts(repo, base, cut):
    """Return the merge base and the proposal receipt paths that the cut changes relative to it."""
    origin = fragments.git(repo, "merge-base", base, cut).decode().strip()
    changed = fragments.git(repo, "diff", "--name-only", "--no-renames", origin, cut).decode().splitlines()
    return origin, [path for path in changed if path == PROPOSAL or path.startswith(PROPOSAL_PATHS[1])]


def is_ancestor(repo, older, newer):
    done = subprocess.run(["git", "-C", str(repo), "merge-base", "--is-ancestor", older, newer], capture_output=True)
    require(done.returncode in (0, 1), f"cannot compare {older} with {newer}: {done.stderr.decode().strip()}")
    return done.returncode == 0


def require_follows(repo, commit, receipt):
    require(fragments.git(repo, "show", "-s", "--format=%P", commit).decode().split() == [receipt["source"]],
            f"the proposal {commit} does not follow its source {receipt['source']} directly")


def proposal_commits(repo, commits, version, data):
    """`(commit, proposal)` of each non-merge commit in `commits` that added this receipt and is that very proposal, made
    right after its source, so that no commit between the two is missing from its version and notes; one at least. There can be two: the commit of a proposal's branch, and the squashed one that landed."""
    path = f".release/proposals/{version}.json"
    adders = fragments.git(repo, "log", "--full-history", "--no-merges", "--no-renames", "--diff-filter=A", "--format=%H",
                           commits, "--", path).decode().split()
    found, failures = [], []
    for adder in adders:
        if fragments.blob(repo, adder, path) != data:
            continue
        try:
            loaded = load_proposal(repo, adder)
            require(loaded["receipt"]["version"] == version, "added file is not that proposal's receipt")
            require_follows(repo, adder, loaded["receipt"])
            found.append((adder, loaded))
        except ValueError as error:
            failures.append(str(error))
    require(found, "carried receipt matches no verified merged proposal: " + path + "".join("; " + failure for failure in failures))
    return found


def proposal_at(repo, commit):
    """The bytes and the value of the newest proposal that `commit` holds."""
    require(exists(repo, commit, PROPOSAL), f"{commit} has no proposal")
    data = fragments.blob(repo, commit, PROPOSAL)
    receipt = json.loads(data, object_pairs_hook=fragments.unique_object)
    require(isinstance(receipt, dict) and VERSION.fullmatch(str(receipt.get("version"))), "unrecognized proposal")
    return data, receipt


def require_successor(repo, receipt, held):
    """A proposal that takes the place of `held` on a branch loses nothing of it: it was made from a later source, or, off
    that line, it has every changelog fragment that `held` had, unchanged, and that no stable release before its own start published.
    So a proposal from before an urgent fix cannot be released after it. Nor is its version, suffix aside, below that of
    `held`, unless the preparation of that one was given up; the coordinator holds a proposal to the same of its source."""
    prepared = f".release/changelog/{held['version']}.json"
    given_up = (exists(repo, receipt["source"], prepared)
                and json.loads(fragments.blob(repo, receipt["source"], prepared)).get("state") != "pending-publication")
    numbers = [[int(number) for number in each["version"].split("-")[0].split(".")] for each in (receipt, held)]
    require(given_up or numbers[0] >= numbers[1],
            f"the proposal of {receipt['version']} is below the {held['version']} that the branch holds: select the next version")
    if is_ancestor(repo, held["source"], receipt["source"]):
        return
    baseline = receipt["authority"]["source"]
    has = {(item["path"], item["sha256"]) for item in receipt["fragmentPlan"]["inputs"]}
    for path in fragments.tree(repo, baseline, ".release/changelog"):
        if path.endswith(".json"):
            published = json.loads(fragments.blob(repo, baseline, path))
            if published["state"] == "pending-publication":
                has.update((item["path"], item["sha256"]) for item in published["inputs"])
    lost = sorted(item["path"] for item in held["fragmentPlan"]["inputs"] if (item["path"], item["sha256"]) not in has)
    require(not lost and not is_ancestor(repo, receipt["source"], held["source"]),
            f"the proposal of {receipt['version']} was made without what the branch's {held['version']} holds: "
            + (", ".join(lost) or "its source is older"))


def fetch_branches(repo):
    """Bring this clone's copies of GitHub's branches up to date: `released` judges by what `dev` and `main` hold now."""
    fragments.git(repo, "fetch", "--quiet", "origin")


def released(repo, tip, main, dev):
    """What the head of a release branch releases: `(commit, receipt, new)`, `new` being whether its last merge brought it.

    It is the commit of the proposal itself, not the merge that brought it. So the release is on the line of `dev` that the
    next stable release starts from, and whatever else the release branch holds is no part of it. That commit is either
    a promotion to `main` as it is, so that the promotion's tests ran on it, or, on the urgent route, the reviewed head of
    a pull request whose merge left exactly its files. That route is for a proposal made on top of the release branch, from
    a source that neither `main` nor `dev` holds; any other one goes through a promotion. The publication runs the full
    check of the commit in either case.
    """
    fragments.commit(repo, tip)
    data, receipt = proposal_at(repo, tip)
    version = receipt["version"]
    stable = f".release/changelog/{version}.json"
    for at in (tip, main, dev):  # a restoration lands on dev, and may not have been promoted yet
        require(not exists(repo, at, stable) or json.loads(fragments.blob(repo, at, stable)).get("state") == "pending-publication",
                f"the preparation of {version} was given up")
    promoted = {parent for line in fragments.git(repo, "log", "--first-parent", "--merges", "--format=%P", main).decode().splitlines()
                for parent in line.split()[1:]}
    line = fragments.git(repo, "rev-list", "--first-parent", "--parents", tip).decode().splitlines()
    for commit, loaded in proposal_commits(repo, tip, version, data):
        # the merge that brought it: the first state of the branch that holds it
        merge, *parents = next(row for row in map(str.split, line) if len(row) == 1 or not is_ancestor(repo, commit, row[1]))
        source = loaded["receipt"]["source"]
        urgent = (commit in parents[1:] and is_ancestor(repo, parents[0], source)
                  and not is_ancestor(repo, source, main) and not is_ancestor(repo, source, dev)
                  and not fragments.git(repo, "diff", "--name-only", commit, merge))
        if commit not in promoted and not urgent:
            continue
        if parents and exists(repo, parents[0], PROPOSAL):
            require_successor(repo, loaded["receipt"], proposal_at(repo, parents[0])[1])
        return commit, loaded["receipt"], merge == tip
    raise fragments.ReleaseError(f"the commit of the proposal of {version} was not promoted to main itself, nor is it the head "
                                 "of an urgent pull request, made on top of the release branch, whose merge left exactly its files")


def exists(repo, commit, path):
    return bool(fragments.git(repo, "ls-tree", commit, "--", path))


def verify_carried_receipts(repo, base, origin, cut, touched):
    """Content-validate receipts that a same-repository head carries from earlier, merged proposals.

    Each new versioned receipt must be byte-identical to the file at a non-merge commit that added it and whose
    own cut passes the full proposal verification. Those commits are found by the file's addition rather than by
    first-parent history, so merge commits and several proposals in one range work. A versioned receipt that the
    merge base already has may not change, and `.release/proposal.json` must be the newest of those that the head brings:
    the one whose source has the sources of the others. Versions do not tell: a release candidate may follow a stable
    version that is prepared and not published. It must also succeed the base's own (`require_successor`). Returns the commits of the proposals.
    """
    require(exists(repo, cut, PROPOSAL), "carried receipts have no " + PROPOSAL)
    current = fragments.blob(repo, cut, PROPOSAL)
    latest = json.loads(current, object_pairs_hook=fragments.unique_object)
    require(isinstance(latest, dict) and isinstance(latest.get("version"), str), "unrecognized carried receipt")
    channel_for_version(latest["version"])
    latest_path = f".release/proposals/{latest['version']}.json"
    require(exists(repo, cut, latest_path) and fragments.blob(repo, cut, latest_path) == current,
            "proposal.json differs from its versioned receipt")
    brought = {}
    for path in touched:
        if path == PROPOSAL:
            continue
        name = path[len(PROPOSAL_PATHS[1]):]
        require(RECEIPT_NAME.fullmatch(name), "unexpected receipt path: " + path)
        channel_for_version(name[:-len(".json")])
        require(exists(repo, cut, path), "carried receipt was deleted: " + path)
        require(not exists(repo, origin, path), "an already-merged versioned receipt may not change: " + path)
        data = fragments.blob(repo, cut, path)
        adder, loaded = proposal_commits(repo, f"{origin}..{cut}", name[:-len(".json")], data)[0]
        brought[loaded["receipt"]["version"]] = adder, loaded["receipt"]["source"]
    require(latest["version"] in brought and all(is_ancestor(repo, source, brought[latest["version"]][1])
                                                 for _, source in brought.values()),
            "proposal.json is not the newest receipt that this head brings")
    if exists(repo, base, PROPOSAL):
        require_successor(repo, latest, proposal_at(repo, base)[1])
    return [adder for adder, _ in brought.values()]


def check_branch(repo, branch, base, cut, same_repo):
    """Refuse proposal state except on a verified proposal branch or when carried receipts verify by content.

    A proposal branch gets the full verification. Any other same-repository head (a `dev` to `main` promotion or
    a `main` to release branch propagation among them) may carry receipts only when each new versioned receipt is
    byte-identical to one added by a commit whose cut passes the full verification; the branch name decides
    nothing. The verifier cannot show that such a commit was reviewed and merged through a pull request: that
    needs branch protection (#161), and a same-repository writer can still commit a self-consistent proposal.
    Returns the commits of the proposals that were verified, whether on a proposal branch or carried by another head.
    """
    fragments.commit(repo, base)
    fragments.commit(repo, cut)
    if branch.startswith(PROPOSAL_BRANCH_PREFIX):
        require(same_repo, "proposal branch must be in this repository")
        require_follows(repo, cut, load_proposal(repo, cut)["receipt"])
        return [cut]
    origin, touched = touched_receipts(repo, base, cut)
    if not touched:
        return []
    require(same_repo, "proposal receipts changed on a fork branch: " + ", ".join(touched))
    return verify_carried_receipts(repo, base, origin, cut, touched)


def require_receipt_fields(repo, receipt):
    """Check every receipt field that is not already compared with recomputed bytes.

    The commit list is recomputed from Git. The coordinator's inputs (maintenance, version override) are checked
    for shape and consistency. Not recomputable from the tree: `target` (the coordinator derives `main` or `dev`
    from the promotion policy variable at generation time) and the release-please pull-request title and body hash.
    They name no file content and no input of the generated bytes, so a shape check is the most that can be asserted.
    """
    require(set(receipt) == RECEIPT_KEYS, "proposal receipt fields differ from the coordinator's receipt")
    require(receipt["target"] in ("main", "dev"), "proposal receipt target is not a proposal integration branch")
    require(type(receipt["maintenance"]) is bool, "proposal receipt maintenance flag is not a boolean")
    override, reason = receipt["nextVersion"], receipt["overrideReason"]
    require((override is None and reason is None) or (override == receipt["version"] and isinstance(reason, str) and reason.strip()),
            "proposal receipt version override is inconsistent")
    require(isinstance(receipt["pullRequestTitle"], str) and isinstance(receipt["pullRequestBodySha256"], str)
            and SHA256.fullmatch(receipt["pullRequestBodySha256"]), "proposal receipt pull-request identity malformed")
    history = fragments.git(repo, "rev-list", "--first-parent", f"{receipt['authority']['source']}..{receipt['source']}")
    expected = [{"sha": sha, "messageSha256": fragments.digest(
        fragments.git(repo, "show", "-s", "--format=%B", sha).decode().rstrip().encode())} for sha in history.decode().split()]
    require(receipt["commits"] == expected, "proposal receipt commit list differs from the source history")


def load_proposal(repo, cut):
    fragments.commit(repo, cut)
    data = fragments.blob(repo, cut, PROPOSAL)
    require(len(data) <= 32 * 1024 * 1024, "oversized proposal receipt")
    receipt = json.loads(data, object_pairs_hook=fragments.unique_object)
    require(receipt.get("schemaVersion") == 1 and receipt.get("state") == "proposed"
            and receipt.get("repository") == "KD5UJC-XYZ/scarab" and receipt.get("tool") == "release-please-17.11.2",
            "unrecognized proposal receipt")
    fragments.tree(repo, cut, ".release")
    source = fragments.commit(repo, receipt["source"])
    fragments.ancestor(repo, source, cut)
    require_authority(repo, source, receipt)
    require(fragments.blob(repo, cut, AUTHORITY) == fragments.blob(repo, source, AUTHORITY),
            "authority file changed between the proposal source and the cut")
    require_receipt_fields(repo, receipt)
    version = receipt["version"]
    channel = channel_for_version(version)
    require(channel == receipt["channel"], "proposal version/channel mismatch")
    require(fragments.blob(repo, cut, f".release/proposals/{version}.json") == data, "versioned proposal receipt differs")
    require(json.loads(fragments.blob(repo, cut, MANIFEST)) == {".": version}, "proposal planning manifest differs")
    plan, pages, changelog = fragments.build(repo, source, receipt["authority"]["source"], version,
                                             receipt["date"])  # every fragment there is, whatever the receipt selects
    require(plan == receipt["fragmentPlan"] and fragments.digest(fragments.json_bytes(plan)) == receipt["fragmentPlanSha256"],
            "proposal fragment plan differs from frozen original inputs")
    notes_path = release_notes.path(version)
    require(receipt["notesPath"] == notes_path and exists(repo, cut, notes_path), "the proposal names no notes of its version")
    notes = fragments.blob(repo, cut, notes_path)
    release_notes.validate(notes, version)
    require(fragments.digest(notes) == receipt["notesSha256"], "proposal notes hash differs")
    require(fragments.digest(fragments.blob(repo, cut, "release-please-config.json")) == receipt["configSha256"],
            "proposal control-plane config differs at the selected cut")
    expected = {**pages, MANIFEST: fragments.json_bytes({".": version})}
    if channel == "prod":
        expected["CHANGELOG.md"] = changelog
        expected.update((item["path"], None) for item in plan["inputs"])
        expected[f".release/changelog/{version}.json"] = fragments.json_bytes(dict(
            plan, state="pending-publication", planSha256=fragments.digest(fragments.json_bytes(plan))))
    hashes = {path: fragments.identity(content) for path, content in expected.items()}
    require(receipt["generatedFiles"] == hashes, "generated-file selection differs")
    for path, content in expected.items():
        actual = fragments.blob(repo, cut, path) if exists(repo, cut, path) else None
        require(actual == content, "same-cut generated bytes differ: " + path)
    changed = set(fragments.git(repo, "diff", "--name-only", "--no-renames", source, cut).decode().splitlines())
    require(changed == set(expected) | {PROPOSAL, f".release/proposals/{version}.json"},
            "selected cut contains changes outside the reviewed proposal; regenerate final coverage")
    return {"receipt": receipt, "notes": notes, "fragmentPlan": plan}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", type=Path, required=True)
    parser.add_argument("--cut", required=True)
    parser.add_argument("--branch", help="pull request head branch; with --base, applies the branch rule")
    parser.add_argument("--base", help="pull request base commit")
    parser.add_argument("--same-repo", action="store_true", help="the pull request head is in this repository")
    args = parser.parse_args()
    if args.branch is not None or args.base is not None:
        require(args.branch is not None and args.base is not None, "--branch and --base go together")
        verified = check_branch(args.repo, args.branch, args.base, args.cut, args.same_repo)
        print(json.dumps({"branch": args.branch, "proposalsVerified": verified}))
        return
    result = load_proposal(args.repo, args.cut)
    print(json.dumps({"version": result["receipt"]["version"], "channel": result["receipt"]["channel"],
                      "source": result["receipt"]["source"], "notesSha256": result["receipt"]["notesSha256"]}))


if __name__ == "__main__":
    main()
