#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""The PR policy of a merge group: each pull request the group's commit holds passes the policy again, as it stands.

The merge queue admits a pull request once its checks passed, but evidence can go after that without any event that
runs the policy again: a deleted review comment runs nothing. So the check the queue requires on a group's commit
(`merge_group`) re-runs the pull-request policy on every pull request the commit holds, and the group fails if one
no longer passes. Every read fails closed: an answer of the API or a commit that cannot be read fails the group.

1. The event's form (`pr_policy.check_merge_group`).
2. The queue's entries for the target branch, every page (GraphQL `mergeQueue`: position, head commit, pull
   request). The group is the entries in order of position up to the one whose head commit is the group's commit,
   and that order must be the chain of commits from the group's commit down its parents, one each, to a commit of the
   target branch: the pull requests whose changes the commit holds. A commit with more than one parent, an entry
   ahead without a commit, a position or commit named twice, an order the chain does not follow, or a chain that
   ends off the target branch fails.
3. Each entry's commit holds its pull request's head as it stands, squashed onto the commit before it: the tree
   `git merge-tree` writes for the head merged onto the entry's parent is the entry's tree. This binds the content,
   not the head's name: a head reworded with the same content passes, a head whose content changed after queuing
   fails. So the queue's squash merge method is required.
4. Each pull request passes the policy of its own event, read anew: `pr_policy.evaluate`, the changed paths
   (`check_file_list`), the storage format change, the one-off exceptions, the control files (`check_control`, with
   the pull request's guard registry read from git), the body with the posted review
   (`check_body`, with the patch series of a rebase, `scripts/patch_series.py`) and the preflight waiver in GitHub's
   rendering of the body (`check_preflight_waiver.validate`).

After the cutover (mode `dev-only-main`), a group of `main` is instead one promotion: a merge commit of `main` and the
snapshot of `dev` it promotes, with the snapshot's content (`promotion_entry`). A commit's green check is not its pull
request's, so the entry's own pull request must be the promotion, and its evidence is read anew
(`scripts/promotion_evidence.py`): the commit is on `dev` and the promotion's tests passed on it.

Git reads a bare repository (`--git-dir`, created when missing) with the whole history of commits and trees, never
shallow, and blobs on demand from its promisor remote (`--remote`, by default the repository on GitHub, with the token
of `GH_TOKEN`). The API is read with `gh api`. Nothing of a pull request is checked out or run.
"""
import argparse
import base64
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import subprocess
import sys

sys.path.insert(0, str(Path(__file__).resolve().parent))
import check_preflight_waiver  # noqa: E402
import codex_review  # noqa: E402
import patch_series  # noqa: E402
import pr_policy as policy  # noqa: E402
import promotion_evidence  # noqa: E402
from pr_policy import PolicyError, require  # noqa: E402

PAGE = 100
QUEUE = """query($owner: String!, $name: String!, $branch: String!, $first: Int!, $after: String) {
  repository(owner: $owner, name: $name) {
    mergeQueue(branch: $branch) {
      entries(first: $first, after: $after) {
        totalCount
        pageInfo { hasNextPage endCursor }
        nodes { position headCommit { oid } pullRequest { number } }
      }
    }
  }
}"""


def gh(*args):
    """The output of `gh api` with `args`; a failure fails the group."""
    try:
        run = subprocess.run(["gh", "api", *args], capture_output=True, text=True)
    except OSError as error:
        raise PolicyError(f"gh api could not be started: {error}") from error
    require(run.returncode == 0, f"the API did not answer gh api {' '.join(args[:2])}: {run.stderr.strip()[:300]}")
    return run.stdout


def json_of(text, what):
    try:
        return json.loads(text)
    except ValueError as error:
        raise PolicyError(f"the API's answer for {what} is not JSON") from error


def queue_entries(api, repository, target):
    """The queue's entries for `target`, every page of them: each a dict of `position`, `head` (a full commit or None)
    and `number`. A page without its count, its cursor or its entries, a count that changes between pages, or a total
    that the pages do not add up to fails."""
    owner, name = repository.split("/", 1)
    out, after, total = [], None, None
    while True:
        args = ["graphql", "-f", f"query={QUEUE}", "-f", f"owner={owner}", "-f", f"name={name}",
                "-f", f"branch={target}", "-F", f"first={PAGE}"] + ([] if after is None else ["-f", f"after={after}"])
        answer = json_of(api(*args), "the merge queue")
        queue = ((((answer or {}).get("data") or {}).get("repository") or {}).get("mergeQueue")
                 if isinstance(answer, dict) else None)
        require(isinstance(queue, dict), f"the API names no merge queue for {target}")
        entries = queue.get("entries") if isinstance(queue.get("entries"), dict) else {}
        nodes, info = entries.get("nodes"), entries.get("pageInfo") if isinstance(entries.get("pageInfo"), dict) else {}
        require(isinstance(nodes, list) and type(entries.get("totalCount")) is int
                and isinstance(info.get("hasNextPage"), bool)
                and (not info["hasNextPage"] or isinstance(info.get("endCursor"), str) and info["endCursor"]),
                "a page of the merge queue's entries was not read whole")
        require(total is None or entries["totalCount"] == total, "the merge queue changed while it was read")
        total = entries["totalCount"]
        for node in nodes:
            number = ((node or {}).get("pullRequest") or {}).get("number")
            head = ((node or {}).get("headCommit") or {}).get("oid")
            require(type(number) is int and type(node.get("position")) is int
                    and (head is None or isinstance(head, str) and policy.COMMIT.fullmatch(head)),
                    "an entry of the merge queue has no pull request, position or full head commit")
            out.append({"position": node["position"], "head": head, "number": number})
        if not info["hasNextPage"]:
            break
        require(nodes, "a page of the merge queue's entries was empty before the last")
        after = info["endCursor"]
    require(len(out) == total, "the merge queue's entries were not all read")
    return out


class Git:
    """A bare repository with a promisor remote: commits and trees fetched by name, blobs on demand."""

    def __init__(self, git_dir, remote, env):
        self.dir, self.env = Path(git_dir), env
        if not (self.dir / "HEAD").exists():
            self.run("init", "-q", "--bare", str(self.dir), bare=False)
            for key, value in (("remote.origin.url", remote), ("remote.origin.promisor", "true"),
                               ("remote.origin.partialclonefilter", "blob:none")):
                self.run("config", key, value)

    def run(self, *args, bare=True, check=True, text=True):
        command = ["git", "--git-dir", str(self.dir), *args] if bare else ["git", *args]
        result = subprocess.run(command, capture_output=True, text=text, env=self.env)
        stderr = result.stderr if text else result.stderr.decode("utf-8", "replace")
        require(not check or result.returncode == 0, f"git {args[0]} failed: {stderr.strip()[:300]}")
        return result

    def fetch(self, *names):
        for name in names:
            self.run("fetch", "-q", "--no-tags", "--filter=blob:none", "origin", name)

    def fetch_some(self, names):
        """Fetch each commit it can; one that cannot be read leaves its range incomplete, never passes."""
        for name in names:
            self.run("fetch", "-q", "--no-tags", "--filter=blob:none", "origin", name, check=False)

    def parents(self, commit):
        return self.run("rev-list", "--parents", "-n", "1", commit).stdout.split()[1:]

    def tree(self, commit):
        return self.run("rev-parse", commit + "^{tree}").stdout.strip()


def group_entries(git, entries, head, target_tip):
    """The entries whose changes the group's commit `head` holds: the queue's entries in order of `position` up to the
    one whose commit is `head`, which must be the commits from `head` down its parents, one each, the first entry's
    parent a commit of the target branch (`target_tip` its tip). Positions or commits named twice, an entry ahead
    without a commit, or any disagreement between that order and the chain fails."""
    positions = [entry["position"] for entry in entries]
    require(len(set(positions)) == len(positions), "the merge queue names a position twice")
    heads = [entry["head"] for entry in entries if entry["head"] is not None]
    require(len(set(heads)) == len(heads), "the merge queue names a commit for two entries")
    ordered = sorted(entries, key=lambda entry: entry["position"])
    matched = [i for i, entry in enumerate(ordered) if entry["head"] == head]
    require(matched, f"no entry of the merge queue has the group's commit {head[:9]}")
    prefix = ordered[:matched[0] + 1]
    ahead = [f"#{entry['number']}" for entry in prefix if entry["head"] is None]
    require(not ahead, "entries ahead of the group have no commit: " + ", ".join(ahead))
    group, at = [], head
    for entry in reversed(prefix):
        require(at == entry["head"], f"the queue's order puts #{entry['number']} ({entry['head'][:9]}) where the "
                f"group's commit chain has {at[:9]}")
        parents = git.parents(at)
        require(len(parents) == 1, f"the queue's commit {at[:9]} has {len(parents)} parents: the queue must squash")
        group.append(dict(entry, parent=parents[0]))
        at = parents[0]
    require(at not in heads, f"below the first entry, {at[:9]} is the commit of another entry")
    require(git.run("merge-base", "--is-ancestor", at, target_tip, check=False).returncode == 0,
            f"below the queue's commits, {at[:9]} is not a commit of the target branch")
    return group


def promotion_entry(git, entries, head, target_tip):
    """The one entry of a promotion's group: the queue's commit `head` merges the snapshot of `dev` into a commit of
    `main`, first parent `main`, second the snapshot, and its content is the snapshot's: `main` holds nothing that
    `dev` lacks. The queue of `main` takes one pull request at a time."""
    matched = [entry for entry in entries if entry["head"] == head]
    require(len(matched) == 1, f"{len(matched)} entries of the merge queue have the group's commit {head[:9]}")
    parents = git.parents(head)
    require(len(parents) == 2, f"the queue's commit {head[:9]} has {len(parents)} parents: the queue of main must merge")
    require(git.run("merge-base", "--is-ancestor", parents[0], target_tip, check=False).returncode == 0,
            f"the first parent {parents[0][:9]} of the queue's commit is not a commit of main: another entry is ahead")
    require(git.tree(head) == git.tree(parents[1]),
            f"the queue's commit {head[:9]} does not hold exactly the snapshot {parents[1][:9]}: main has a change that "
            "dev lacks")
    return [dict(matched[0], parent=parents[0], snapshot=parents[1])]


def check_entry_holds_head(git, entry, pr):
    """The entry's commit holds what the pull request's head as it stands merges to onto the entry's parent (`git
    merge-tree`, which finds the merge bases itself): the tree is bound, not the head's name, so a head reworded or
    rebuilt with the same content passes, and one whose content differs from what was queued fails."""
    head = (pr.get("head") or {}).get("sha")
    require(isinstance(head, str) and policy.COMMIT.fullmatch(head), f"#{entry['number']} names no full head commit")
    git.fetch(head)
    merged = git.run("merge-tree", "--write-tree", entry["parent"], head, check=False)
    tree = merged.stdout.split("\n", 1)[0].strip()
    require(merged.returncode == 0 and tree == git.tree(entry["head"]),
            f"#{entry['number']}: the queue's commit {entry['head'][:9]} does not hold its head {head[:9]} squashed "
            f"onto {entry['parent'][:9]}: its content changed after it was queued, or the queue does not squash")


def pull_request_evidence(api, repository, number):
    comments = [{"id": c.get("id"), "body": c.get("body"),
                 "user": {"id": (c.get("user") or {}).get("id"), "type": (c.get("user") or {}).get("type")}}
                for c in codex_review.records(api("--paginate", f"repos/{repository}/issues/{number}/comments",
                                                  "--jq", ".[]"))]
    reviews = [{"id": r.get("id"), "state": r.get("state"), "body": r.get("body"), "commit_id": r.get("commit_id"),
                "user": {"id": (r.get("user") or {}).get("id"), "type": (r.get("user") or {}).get("type")}}
               for r in codex_review.records(api("--paginate", f"repos/{repository}/pulls/{number}/reviews",
                                                 "--jq", ".[]"))]
    return comments, reviews


def check_pull_request(api, git, repository, repository_id, mode, target, target_tip, entry, now):
    """The policy of the entry's pull request, read anew (the module's step 4); its level."""
    number = entry["number"]
    pr = json_of(api("-H", "Accept: application/vnd.github.full+json", f"repos/{repository}/pulls/{number}"),
                 f"#{number}")
    require(isinstance(pr, dict) and pr.get("number") == number and pr.get("state") == "open",
            f"#{number} is not an open pull request")
    require((pr.get("base") or {}).get("ref") == target, f"#{number} does not target {target}")
    if "snapshot" in entry:
        require((pr.get("head") or {}).get("sha") == entry["snapshot"] and policy.promotion(pr),
                f"#{number}: the queue's commit {entry['head'][:9]} does not merge its promote/<commit> branch")
        promotion_evidence.check_commit(api, repository, entry["snapshot"])
    else:
        # its tests are read only for a merged entry, and `pr_policy` leaves a promotion's body and files unchecked
        require(not policy.promotion(pr),
                f"#{number}: a promotion is merged by the queue of main, after the cutover only")
        check_entry_holds_head(git, entry, pr)
    policy.evaluate(pr, repository, repository_id, mode)
    head = pr["head"]["sha"]
    merge_base = git.run("merge-base", target_tip, head).stdout.strip()
    files = policy.changed_paths(git.run("diff", "--name-only", "--no-renames", "-z", merge_base, head,
                                         text=False).stdout)
    policy.check_file_list(pr, files)
    storage = policy.check_storage_format(pr, files, now, queued=True)
    # The head's guard registry, None when the pull request removes it; a registry there that cannot be read fails.
    registry = (git.run("show", f"{head}:{policy.GUARDS_REGISTRY}").stdout
                if policy.GUARDS_REGISTRY in files and git.run("ls-tree", "--name-only", head, "--",
                                                               policy.GUARDS_REGISTRY).stdout.strip()
                else None)
    policy.check_control(pr, files, storage, registry)
    if policy.GUARD in files and not policy.promotion(pr):
        guard = git.run("show", f"{head}:{policy.GUARD}").stdout
        states = {}
        for key in policy.one_off_keys(guard):
            states.update(policy.one_off_states(json.dumps(json_of(
                api(f"repos/{repository}/pulls/{key}", "--jq", "{number, state, merged}"), f"#{key}"))))
        policy.check_one_off(pr, files, guard, states)
    evidence = pull_request_evidence(api, repository, number)
    ranges = policy.carry_ranges(pr, files, evidence, merge_base)
    series = {}
    if ranges:
        git.fetch_some(sorted({commit for pair in ranges for commit in pair}))
        series, _ = policy.patch_series("\n".join(json.dumps(record) for record in
                                                  patch_series.read(git.dir, [f"{b} {t}" for b, t in ranges])))
    level = policy.check_body(pr, files, evidence, merge_base, series)
    check_preflight_waiver.validate(pr, pr)
    return level


def check(event, repository, repository_id, mode, api, git, now):
    """The verdict on the merge group `event`: the event's form, the group's entries, and each pull request."""
    result = policy.check_merge_group(event, repository, repository_id, mode)
    group_event = result["mergeGroup"]
    target, head = group_event["base"], group_event["headSha"]
    git.fetch(head, f"+refs/heads/{target}:refs/remotes/origin/{target}")
    target_tip = git.run("rev-parse", f"refs/remotes/origin/{target}^{{commit}}").stdout.strip()
    promoted = target == "main" and mode == "dev-only-main"
    entries = (promotion_entry if promoted else group_entries)(git, queue_entries(api, repository, target), head,
                                                               target_tip)
    failures, levels = [], {}
    for entry in entries:
        try:
            levels[entry["number"]] = check_pull_request(api, git, repository, repository_id, mode, target,
                                                         target_tip, entry, now)
        except (PolicyError, codex_review.ReviewError) as error:
            failures.append(f"#{entry['number']}: {error}")
    require(not failures, "a pull request of the merge group no longer passes the policy: " + " | ".join(failures))
    return dict(result, pullRequests=[{"number": e["number"], "queueCommit": e["head"], "level": levels[e["number"]]}
                                      for e in entries])


def git_env(remote, token):
    env = dict(os.environ, GIT_TERMINAL_PROMPT="0")
    if token and remote.startswith("https://github.com/"):
        auth = base64.b64encode(f"x-access-token:{token}".encode()).decode()
        env.update(GIT_CONFIG_COUNT="1", GIT_CONFIG_KEY_0="http.https://github.com/.extraheader",
                   GIT_CONFIG_VALUE_0=f"AUTHORIZATION: basic {auth}")
    return env


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--event", type=Path, default=os.environ.get("GITHUB_EVENT_PATH"))
    parser.add_argument("--repository", default=os.environ.get("GITHUB_REPOSITORY"))
    parser.add_argument("--repository-id", type=int, default=os.environ.get("GITHUB_REPOSITORY_ID"))
    parser.add_argument("--mode", default=os.environ.get("SCARAB_PROMOTION_POLICY") or "transition")
    parser.add_argument("--git-dir", type=Path, required=True)
    parser.add_argument("--remote")
    args = parser.parse_args()
    require(args.event is not None and args.repository is not None, "require event and repository identity")
    event = json.loads(args.event.read_text(encoding="utf-8"))
    require(isinstance(event, dict) and isinstance(event.get("repository"), dict)
            and event["repository"].get("id") == args.repository_id,
            "event repository identity differs from the trusted runner")
    remote = args.remote or f"https://github.com/{args.repository}.git"
    git = Git(args.git_dir, remote, git_env(remote, os.environ.get("GH_TOKEN")))
    print(json.dumps(check(event, args.repository, args.repository_id, args.mode, gh, git,
                           datetime.now(timezone.utc)), sort_keys=True))


if __name__ == "__main__":
    try:
        main()
    except PolicyError as error:
        policy.report_failure(error)
