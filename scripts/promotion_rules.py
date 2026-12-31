#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Render reviewed cutover rulesets; this command never installs repository settings."""
import argparse
import json
import re
from pathlib import Path

from pr_policy import require


RELEASE_BRANCHES = ["release/alpha", "release/beta", "release/preprod", "release/prod"]
BRANCHES = ["main", "dev", *RELEASE_BRANCHES]
# Every name is a job that always reports on a pull request and on a merge group
# (scripts/tests/test_required_checks.py): a required name that no job reports leaves the merge pending for ever.
CHECKS = ["PR title and promotion source", "scalafmt, compile and test",
          "scripts (compile, unit tests, help)", "workflow lint", "secret scan (gitleaks, full history)",
          "dependency review", "crypto guard (variable-time math stays in the vrf package)",
          "semgrep (crypto rules, WARNING-gated)", "decoder fuzz gate", "CDDL comparison gate",
          "release proposal controls"]
ACTIONS_APP_ID = 15368
QUEUE_TIMEOUT_MINUTES = 120


def rulesets(release_app_id, sync_app_id):
    """`dev` takes squashed pull requests through a queue. `main` takes merged promotions through one, a single entry at
    a time, so its group is one merge commit (`merge_group_policy.promotion_entry`). A queue tests each entry on the
    branch as it will be, so neither asks for an up-to-date head. Nor do the release branches, which have no queue: each
    keeps its merge commits, which `main` never gets, so a head from `main` would be out of date for ever. What they
    release is not their merge but the proposal's own commit, which was promoted to `main` or is an urgent pull request's
    head, and which the publication checks whole at that commit (`release_proposal.released`). A promotion's snapshot never moves. Two Apps have one exception each: the release App alone creates a release's tag, and the sync
    App merges the nightly refresh of the roadmap into `dev`, unreviewed, by pull request (`scripts/roadmap_sync.py`
    checks that it holds generated files only). Nobody bypasses anything of `main`."""
    for name, app in (("release", release_app_id), ("sync", sync_app_id)):
        require(type(app) is int and app > 0, f"require {name} App ID")
    require(len({release_app_id, sync_app_id, ACTIONS_APP_ID}) == 3,
            "the release, sync and GitHub Actions identities must differ")

    def policy(name, target, refs, rules, bypass=()):
        return {"name": name, "target": target, "enforcement": "active", "bypass_actors": list(bypass),
                "conditions": {"ref_name": {"include": refs, "exclude": []}}, "rules": rules}

    def reviewed(name, branches, method, *, queue=None, bypass=()):
        rules = [
            {"type": "deletion"}, {"type": "non_fast_forward"},
            {"type": "pull_request", "parameters": {
                "allowed_merge_methods": [method],
                "required_approving_review_count": 1, "dismiss_stale_reviews_on_push": True,
                "require_code_owner_review": False, "require_last_push_approval": True,
                "required_review_thread_resolution": True}},
            {"type": "required_status_checks", "parameters": {
                "strict_required_status_checks_policy": False,
                "do_not_enforce_on_create": False,
                "required_status_checks": [{"context": check, "integration_id": ACTIONS_APP_ID}
                                           for check in CHECKS]}}]
        if queue is not None:
            rules.append({"type": "merge_queue", "parameters": {
                "merge_method": method.upper(), "grouping_strategy": "ALLGREEN",
                "max_entries_to_build": queue, "max_entries_to_merge": queue, "min_entries_to_merge": 1,
                "min_entries_to_merge_wait_minutes": 0, "check_response_timeout_minutes": QUEUE_TIMEOUT_MINUTES}})
        return policy(name, "branch", ["refs/heads/" + branch for branch in branches], rules, bypass)

    return [
        reviewed("Scarab main", ["main"], "merge", queue=1),
        reviewed("Scarab dev", ["dev"], "squash", queue=5, bypass=[
            {"actor_id": sync_app_id, "actor_type": "Integration", "bypass_mode": "pull_request"}]),
        reviewed("Scarab release branches", RELEASE_BRANCHES, "merge"),
        policy("Scarab promotion snapshots", "branch", ["refs/heads/promote/*"],
               [{"type": "update"}, {"type": "non_fast_forward"}]),
        policy("Scarab authorized release tags", "tag", ["refs/tags/v*"], [{"type": "creation"}], [
            {"actor_id": release_app_id, "actor_type": "Integration", "bypass_mode": "always"}]),
        policy("Scarab immutable release tags", "tag", ["refs/tags/v*"],
               [{"type": "update"}, {"type": "deletion"}]),
    ]


def contains(actual, expected):
    if isinstance(expected, dict):
        return isinstance(actual, dict) and all(key in actual and contains(actual[key], value)
                                                for key, value in expected.items())
    if isinstance(expected, list):
        return (isinstance(actual, list) and len(actual) == len(expected)
                and all(any(contains(item, value) for item in actual) for value in expected))
    return type(actual) is type(expected) and actual == expected


def owner_audit(actual, release_app_id, sync_app_id, repository):
    """Capture visible owner-reviewed settings, without granting runtime Apps administration."""
    verify_rulesets(actual, release_app_id, sync_app_id)
    snapshots = []
    for expected in rulesets(release_app_id, sync_app_id):
        item = next(item for item in actual if item.get("name") == expected["name"])
        require(type(item.get("id")) is int and item["id"] > 0,
                "owner audit requires server ruleset IDs")
        require(isinstance(item.get("updated_at"), str) and
                re.fullmatch(r"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?Z", item["updated_at"]),
                "owner audit requires server ruleset update timestamps")
        require(item.get("source_type") == "Repository" and item.get("source") == repository,
                "owner audit requires this repository's rulesets")
        snapshots.append(dict(expected, id=item["id"], updated_at=item["updated_at"],
                              source_type="Repository", source=repository))
    return dict(schemaVersion=1, repository=repository, rulesets=snapshots)


def verify_rulesets(actual, release_app_id, sync_app_id, *, audit=None, actor_role=None,
                    repository=None):
    expected_rules = rulesets(release_app_id, sync_app_id)
    if audit is not None:
        require(isinstance(audit, dict) and audit.get("schemaVersion") == 1 and
                audit.get("repository") == repository and isinstance(repository, str),
                "ruleset audit must belong to the approved repository")
        require(owner_audit(audit.get("rulesets", []), release_app_id, sync_app_id, repository) == audit,
                "ruleset audit differs from reviewed policy")
    # what the App that asks may bypass, ruleset by ruleset
    actor_modes = {"release": ["always" if any(actor["actor_id"] == release_app_id for actor in rule["bypass_actors"])
                               else "never" for rule in expected_rules]}
    require(actor_role is None or actor_role in actor_modes, "unknown ruleset actor role")
    for index, expected in enumerate(expected_rules):
        matches = [item for item in actual if item.get("name") == expected["name"]]
        require(len(matches) == 1, "missing or duplicated active ruleset: " + expected["name"])
        observed = matches[0]
        visible_expected = dict(expected)
        if "bypass_actors" not in observed:
            require(audit is not None and actor_role is not None,
                    "redacted ruleset bypass actors require an owner-reviewed audit and App role")
            del visible_expected["bypass_actors"]
        require(contains(observed, visible_expected),
                "missing or changed active ruleset: " + expected["name"])
        if audit is not None:
            reviewed = audit["rulesets"][index]
            require(all(observed.get(key) == reviewed[key] for key in
                        ["id", "updated_at", "source_type", "source"]),
                    "ruleset changed since owner audit: " + expected["name"])
        if actor_role is not None:
            require(observed.get("current_user_can_bypass") == actor_modes[actor_role][index],
                    "unexpected live App bypass authority: " + expected["name"])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--release-app-id", type=int, required=True)
    parser.add_argument("--sync-app-id", type=int, required=True)
    parser.add_argument("--snapshot", type=Path, help="saved owner GET responses; render reviewed audit only")
    parser.add_argument("--repository", help="repository identity required with --snapshot")
    args = parser.parse_args()
    result = (owner_audit(json.loads(args.snapshot.read_text()), args.release_app_id, args.sync_app_id, args.repository)
              if args.snapshot else rulesets(args.release_app_id, args.sync_app_id))
    print(json.dumps(result, indent=2, sort_keys=True))


if __name__ == "__main__":
    main()
