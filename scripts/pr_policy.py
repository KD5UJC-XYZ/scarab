#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Validate pull-request metadata without loading pull-request code.

Besides the title and the promotion source, the body states the level of the change (CONTRIBUTING.md, "Levels"), and a
pull request of level 1 or higher carries the two sections CONTRIBUTING.md asks for ("Commits and pull requests"):
"Deviations from the reference" (`None`, or a table of behaviour, the pinned reference, what Scarab does and the
approval link) and "Gaps" (`None`, or bullets that each start with an issue link). A section that opens with
`None` may go on in prose. A pull request that is not a draft (the event's `draft` flag) also carries an
"Independent review" section that links the review of its final diff posted on it, a comment or a review of that pull
request (`https://github.com/<repository>/pull/<number>#issuecomment-<id>` or `#pullrequestreview-<id>`;
CONTRIBUTING.md, "Independent review"), or, for a pull request created before `STAMP_CUTOFF`, holds that review
written in the section (`INLINE_REVIEW_WORDS` words of visible prose or more); any other link, such as an attribution
line after the section, is not one, and a draft passes without it. The stated level has floors from the changed files (`--files-nul`, the pull request's
changed paths): a file that is not documentation makes it at least 1, and the persisted-format register at least 3, as the
levels table of CONTRIBUTING.md defines them.

A pull request created at or after `STAMP_CUTOFF` (the event's `created_at`; one without a readable time is held to it
too) links its review, and a review written in the section does not count for it; prose beside the link, such as
the dispositions, stays. Given its comments (`--comments`) and reviews (`--reviews`), one JSON object per line with
`id`, `body`, `user` (`id`, `type`) and, for a review, `state`, the section also shows who reviewed it: it links a
comment or a submitted review whose first line is the stamp of `scripts/codex_review.py`, or a submitted review by a
person other than the author (by account id). Every stamp it links names a model `codex_review.MODELS` accepts at an
effort no lower than the floor for the stated level and the changed files (CONTRIBUTING.md, "Independent review"). A
rebase past changes that touch none of the pull request's files carries the review of the earlier head over
(`check_posted_review`):
`--print-carry-ranges` prints the ranges of commits to compare, `scripts/patch_series.py` reads their patch series in
the workflow, and `--patch-series` hands them back. An older pull request keeps the rule of the paragraph above. A bot's pull request (a release
proposal, a dependency update) and a promotion of `dev` to `main` are not checked for these: each pull request of a
promotion was checked when it entered `dev`, and `promotion_evidence.py` checks the promotion. Wherever this program
leaves out a promotion of `dev`, it leaves out a pull request that brings a release branch only what `main` holds, for the
same reason (`integrated`; `release_source.py` finds it out).

A storage format change (FMT-1, docs/design-rules.md) is a pull request that changes the format manifest
`docs/data/storage-format.json` or its guard `scripts/check_storage_format.py`. It is a pull request of its own: its
title is conventional with the `storage` scope and the breaking-change marker, and its description names the
storage format (`fix(storage)!: storage format V10 drops the bootstrap sidecar fields`); it touches only the paths of
`check_storage_format.FORMAT_CHANGE_PATHS`; and its body has a "Storage format change" section with the question
as it was asked and the owner's decision in neutral words, and the UTC times they were asked and given (`Question:`,
`Asked at:`, `Decision:`, `Decided at:`). Those lines record an approval the owner gave in the chat session doing the
work; this check reads their form only. It applies to a bot's pull request too, and not to a promotion of `dev`, whose changes each passed
it as their own pull request. A storage format change is at least level 3.

The changed paths (`--files-nul`) are all of them: the workflow reads them from git at the event's own commits (the
merge base of its base and head SHAs, and the head, fetched as commits and trees only and never checked out), with
`git diff --name-only --no-renames -z`, which names both sides of a rename, and they are read here as bytes split on
NUL, so a path that holds a newline stays one path. A list shorter than the event's `changed_files` cannot be all of
them, and fails rather than pass on what it leaves out. A promotion of `dev`, which reads no path, is not checked for
this.

A pull request that changes the guard also keeps its one-off exceptions current (FMT-1): every pull request that
`ONE_OFF_PATHS` names in the guard as the pull request leaves it (`--head-guard`, read with `ast` and never run) must
not have merged (`--one-off-states`, the states the workflow reads from the API, one JSON object per line); a closed
one may be reopened, so its entry may stay. A pull request
that leaves the guard alone, and a promotion of `dev`, are not checked for this, so an entry that outlives its pull
request never blocks other work. `--print-one-off-keys` prints the numbers the workflow asks the API for.

The other checks of a pull request run its own workflows and scripts, so the policy holds the files that decide
them to a pull request of their own (`check_control`): one that changes a control file (`CONTROL_PATHS`, with every
module under `scripts/` that a control script of this checkout imports and any file Python would load in its place)
is titled with the type `ci` and touches only control files, documentation and the rest of `scripts/` and `.github/`
but what Scarab ships. No other pull request's CI then runs a control file it changed. The guard registry may gain
guards with the code they check: it is a control change only when the pull request's version (read from
`--head-tree`) leaves out or changes one of this checkout's guards. A promotion of `dev` and a storage format change are not held to this; a bot's pull request is. And the
storage format guard of this checkout judges the pull request's tree (`--head-tree`, its files written as data by
`scripts/head_tree.py`, never run), so FMT-1 does not rest on the pull request's own run of the guard; not when the
pull request changes the guard, which is then a storage format change, nor for a promotion of `dev`.

A merge group (the merge queue's `merge_group` event) carries no pull request, so this program refuses it:
`scripts/merge_group_policy.py` checks it, by the event's form (`check_merge_group`: the repository, the target
branch, the queue's branch under `gh-readonly-queue/<target>/` and the full commits) and then by the checks above on
every pull request the group's commit holds, read anew. An event that is neither a pull request nor a merge group
fails.
"""
import argparse
import ast
from datetime import datetime, timezone
import hashlib
import html
import json
import os
from pathlib import Path
import re
import sys

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "scripts"))
from check_storage_format import (  # noqa: E402
    GUARD, FREEZE_PATHS, approval_problems, load_manifest, outside_format_change, pattern,
    problems as format_problems, touches_freeze)
import codex_review  # noqa: E402


MODES = ("transition", "dev-only-main")
COMMIT_TYPES = ("build", "chore", "ci", "docs", "feat", "fix", "perf", "refactor", "revert", "style", "test")
TITLE = re.compile(rf"(?:{'|'.join(COMMIT_TYPES)})(?:\([^\s():!]+\))?!?: \S[^\r\n]*")
COMMIT = re.compile(r"[0-9a-f]{40}")
REPOSITORY = re.compile(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")
LEVEL = re.compile(r"^\s*(?:[-*]\s+)?\**Level\**:?\**\s*([0-4])\b", re.IGNORECASE | re.MULTILINE)
UNFILLED_LEVEL = re.compile(r"0\s+docs\s*/\s*1\s+small", re.IGNORECASE)
COMMENT = re.compile(r"<!--.*?-->", re.DOTALL)
HEADING = re.compile(r"^##\s+(.+?)\s*$", re.MULTILINE)
DEVIATIONS = "deviations from the reference"
GAPS = "gaps"
REVIEW = "independent review"
LINK = re.compile(r"https?://\S+")
REFERENCE_DEFINITION = re.compile(r"^ {0,3}\[([^\]]+)\]:[ \t]*(?:\n[ \t]*)?(\S+)[^\n]*$", re.MULTILINE)
REFERENCE = re.compile(r"\[([^\]]+)\](?:\[([^\]]*)\])?(?![(:])")
# An inline link (not an image): its text, which may hold one level of brackets, and its destination, bare or in angle
# brackets, with an optional title.
INLINE_LINK = re.compile(r"(?<!!)\[(?:[^\[\]\\]|\\.|\[[^\[\]]*\])*\]\(\s*(?:<([^<>\n]*)>|([^\s()<>]*(?:\([^\s()]*\)[^\s()<>]*)*))"
                         r"(?:\s+(?:\"[^\"]*\"|'[^']*'|\([^)]*\)))?\s*\)")
# An image, whose text and source are no link of the section.
IMAGE = re.compile("!" + INLINE_LINK.pattern.removeprefix("(?<!!)"))
AUTOLINK = re.compile(r"<(https?://[^\s<>]*)>")
ISSUE_LINK = re.compile(r"(?:\[#\d+\]\([^)]*\)|#\d+\b|https://github\.com/[^/\s]+/[^/\s]+/issues/\d+)")
APPROVAL = re.compile(r"(?:https?://|#\d+|\]\()")
SECTION_LEVEL = 1
DOCUMENTATION = re.compile(r"(?:.*\.md|docs/.*|changes/.*|LICENSE|NOTICE)")
PERSISTED_FORMAT = "ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/PersistedFormat.scala"
STORAGE_SECTION = "storage format change"
STORAGE_TITLE = re.compile(r"[a-z]+\(storage\)!: (?P<description>.*)")
STORAGE_WORDS = re.compile(r"\bstorage format\b", re.IGNORECASE)
STORAGE_TITLE_FORM = ('"<type>(storage)!: <description that names the storage format change>", for example '
                      '"fix(storage)!: storage format V10 drops the bootstrap sidecar fields"')
ONE_OFF = "ONE_OFF_PATHS"
PULL_STATES = ("open", "closed")
RECORD_FIELD = re.compile(r"^\s*(?:[-*]\s+)?\**(question|asked at|decision|decided at)\**\s*:\**\s*(.*)$", re.IGNORECASE)


class PolicyError(ValueError):
    """Metadata does not satisfy the repository's reviewed promotion policy."""


def report_failure(message):
    """End a policy CLI with the reason. The validation steps opt into an Actions annotation and job summary."""
    summary = os.environ.get("GITHUB_STEP_SUMMARY") if os.environ.get("SCARAB_REPORT_POLICY_FAILURE") == "true" else None
    if summary:
        # Reasons can include paths from the PR. Keep each reason on one line and render it as literal text.
        reason = "".join(char if char.isprintable() and char != "\\" else ascii(char)[1:-1] for char in str(message))
        if len(reason) > 8000:
            reason = reason[:8000] + "…"
        print("::error title=PR policy failed::" + reason.replace("%", "%25"), file=sys.stderr)
        with Path(summary).open("a", encoding="utf-8") as output:
            print(f"## PR policy failed\n\n<pre><code>{html.escape(reason)}</code></pre>\n", file=output)
        raise SystemExit(1)
    raise SystemExit(f"PR policy failed: {message}")


def require(condition, message):
    if not condition:
        raise PolicyError(message)


def level_of(body):
    """The level the body states, or None when it states none (the template's unfilled line counts as none)."""
    for match in LEVEL.finditer(body):
        end = body.find("\n", match.start())
        line = body[match.start():end if end >= 0 else len(body)]
        if not UNFILLED_LEVEL.search(line):
            return int(match.group(1))
    return None


def sections(body):
    """The text under each level-2 heading, keyed by the heading in lower case, without HTML comments."""
    text = COMMENT.sub("", body)
    heads = list(HEADING.finditer(text))
    return {h.group(1).strip().lower(): text[h.end():(heads[i + 1].start() if i + 1 < len(heads) else len(text))].strip()
            for i, h in enumerate(heads)}


NONE = re.compile(r"none\b(?![-\w])", re.IGNORECASE)


def is_none(text):
    """The section opens with the word None; prose may follow it ("None. This removes one deviation ...")."""
    return NONE.match(text.strip()) is not None


def check_deviations(text):
    require(text is not None and text.strip(), 'a level 1 or higher pull request needs a "## Deviations from the reference" section')
    if is_none(text):
        return
    rows = [line.strip() for line in text.splitlines() if line.strip()]
    require(len(rows) >= 3 and all(r.startswith("|") for r in rows) and set(rows[1]) <= set("|-: "),
            "Deviations from the reference: None, or a table with a header, a separator and one row per deviation")
    for row in rows[2:]:
        cells = [c.strip() for c in row.strip("|").split("|")]
        require(len(cells) == 4 and all(cells), "Deviations from the reference: each row has four nonempty cells "
                "(behaviour, reference at its pin, Scarab, approval)")
        require(APPROVAL.search(cells[3]) is not None, "Deviations from the reference: each approval cell links its record")


def check_gaps(text):
    require(text is not None and text.strip(), 'a level 1 or higher pull request needs a "## Gaps" section')
    if is_none(text):
        return
    bullets = [line for line in text.splitlines() if line.strip() and not line[:1].isspace()]
    require(bool(bullets), "Gaps: None, or one bullet per gap")
    for bullet in bullets:
        item = bullet.lstrip("-* ").strip()
        require(bullet.lstrip().startswith(("-", "*")) and ISSUE_LINK.match(item) is not None,
                "Gaps: each bullet starts with the issue that tracks the gap")


def without_code_spans(text):
    """`text` without its code spans: a run of backticks that no backslash escapes opens one, and the next run of
    the same length closes it; an opening run with no closing run is plain text (CommonMark, "Code spans")."""
    out, i, n = [], 0, len(text)
    while i < n:
        if text[i] == "\\" and i + 1 < n:
            out.append(text[i:i + 2])
            i += 2
        elif text[i] == "`":
            j = i
            while j < n and text[j] == "`":
                j += 1
            run, k = j - i, j
            close = None
            while k < n:
                if text[k] == "`":
                    m = k
                    while m < n and text[m] == "`":
                        m += 1
                    if m - k == run:
                        close = m
                        break
                    k = m
                else:
                    k += 1
            if close is None:
                out.append(text[i:j])
                i = j
            else:
                out.append(" ")
                i = close
        else:
            out.append(text[i])
            i += 1
    return "".join(out)


def label_key(label):
    """A link label as CommonMark matches it: case-folded, with its runs of white space as one space."""
    return " ".join(label.split()).casefold()


def link_targets(text, body=None):
    """The destinations of the links `text` renders, never their visible text: each inline link's destination, each
    autolink, each reference link whose label a definition anywhere in `body` (by default `text`) gives a URL, the
    first definition of a label winning, and each bare URL outside them (from its scheme to the next space). A link's
    text is not a link of its own, an image is none, and a definition that no link in `text` uses is none."""
    source = text if body is None else "\n".join(rendered_lines(body))
    defined = {}
    for label, target in REFERENCE_DEFINITION.findall(source):
        defined.setdefault(label_key(label), target[1:-1] if target.startswith("<") and target.endswith(">") else target)
    targets = []
    def take(target, match):
        if target is None or not LINK.match(target):
            return match.group(0) if target is None else " "
        targets.append(target)
        return " "
    rest = IMAGE.sub(" ", REFERENCE_DEFINITION.sub("", text))
    rest = INLINE_LINK.sub(lambda m: take(m.group(1) if m.group(1) is not None else m.group(2), m), rest)
    rest = AUTOLINK.sub(lambda m: take(m.group(1), m), rest)
    rest = REFERENCE.sub(lambda m: take(defined.get(label_key(m.group(2) or m.group(1))), m), rest)
    return targets + LINK.findall(rest)


def review_link(pr):
    """The links that name a comment or a review of the pull request itself, as GitHub writes them; none when the
    pull request's number or repository is missing."""
    number, repository = pr.get("number"), ((pr.get("base") or {}).get("repo") or {}).get("full_name")
    if type(number) is not int or not isinstance(repository, str) or not REPOSITORY.fullmatch(repository):
        return None
    return re.compile(rf"https://github\.com/{re.escape(repository)}/pull/{number}"
                      rf"#(issuecomment|pullrequestreview)-(\d+)(?![\w-])", re.IGNORECASE)


ATTRIBUTION = re.compile(r"^.*Generated with \[Claude Code\]\(https://claude\.com/claude-code\).*$", re.M)
INLINE_REVIEW_WORDS = 25


HTML_CODE = re.compile(r"<(code|pre|kbd|samp)\b[^>]*>.*?</\1\s*>", re.IGNORECASE | re.DOTALL)
HTML_TAG = re.compile(r"</?[A-Za-z][^>]*>")


def visible_prose(text):
    """The words of `text` a reader sees as prose: without the attribution line, code spans, HTML code elements,
    other HTML tags, reference definitions (GitHub hides them), images, and link destinations (a link's text is
    kept, an autolink and a bare URL count for nothing)."""
    rest = REFERENCE_DEFINITION.sub(" ", HTML_CODE.sub(" ", without_code_spans(ATTRIBUTION.sub("", text))))
    rest = IMAGE.sub(" ", HTML_TAG.sub(" ", rest))
    rest = INLINE_LINK.sub(lambda m: " " + m.group(0)[1:m.group(0).index("](")] + " ", rest)
    rest = REFERENCE.sub(lambda m: " " + m.group(1) + " ", rest)
    rest = LINK.sub(" ", AUTOLINK.sub(" ", rest))
    return re.findall(r"\w+", rest)


def inline_review(text):
    """Whether the section carries the review itself, written in the body: at least `INLINE_REVIEW_WORDS` words of
    visible prose (`visible_prose`), so "Pending", a bare footer or hidden text is not a review. This form counts only
    for a pull request created before `STAMP_CUTOFF` (`check_review`)."""
    return len(visible_prose(text)) >= INLINE_REVIEW_WORDS


def check_review(pr, level=None, files=(), evidence=None, merge_base=None, series=None):
    """A pull request that is not a draft records the independent review of its final diff in its "Independent
    review" section, as `rendered_section` reads it: a link GitHub renders (`link_targets`: its destination, with
    reference definitions read from the whole body), outside code spans, to a comment or a review of that pull request
    (`review_link`), or, for a pull request created before `STAMP_CUTOFF`, the review written in the section itself
    (`inline_review`); that form ends at the cutoff. Another link, such as the attribution line a body ends with, which
    falls in its last section, is not a review. A pull request held to the stamp (`stamp_required`) must link its
    review, beside any prose, and passes `check_stamps`, given its comments and reviews (`evidence`). From
    `POSTED_CUTOFF` the review is only posted: `check_posted_review`."""
    if pr.get("draft") is True:
        return
    if posted_review_required(pr):
        check_posted_review(pr, level, files, evidence, merge_base, series)
        return
    text, link = rendered_section(pr.get("body"), REVIEW), review_link(pr)
    linked = [] if text is None or link is None else [
        found for found in (link.match(target) for target in
                            link_targets(HTML_CODE.sub(" ", without_code_spans(text)), pr.get("body"))) if found]
    if stamp_required(pr):
        require(linked,
                'a pull request that is not a draft needs an "## Independent review" section that links the review of '
                "its final diff, posted on it as a comment or a pull request review (https://github.com/<repository>/"
                "pull/<number>#issuecomment-<id> or #pullrequestreview-<id>); for a pull request created at or after "
                f"{STAMP_CUTOFF}, a review written in the section does not count: post it as a comment or a pull "
                'request review and link it there (CONTRIBUTING.md, "Independent review"); keep it a draft until then')
        check_stamps(pr, level, files, evidence, [(m.group(1).lower(), m.group(2)) for m in linked])
        return
    require(linked or (text is not None and inline_review(text)),
            'a pull request that is not a draft needs an "## Independent review" section that links the review of its '
            "final diff posted on it, a comment or a review of this pull request (https://github.com/<repository>/pull/"
            "<number>#issuecomment-<id> or #pullrequestreview-<id>), or holds that review written in the section "
            f"(at least {INLINE_REVIEW_WORDS} words besides the attribution line; CONTRIBUTING.md, \"Independent "
            'review"); keep it a draft until then')


STAMP_CUTOFF = "2026-12-04T00:00:00Z"
TIMESTAMP = re.compile(r"[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z")
SUBMITTED = ("APPROVED", "CHANGES_REQUESTED", "COMMENTED")


def stamp_required(pr):
    """Whether the pull request's review must show who reviewed it (`check_stamps`): one created at or after
    `STAMP_CUTOFF`, by the event's `created_at` as GitHub writes it (UTC, to the second), or without a readable one
    (missing, in another form, or not a date of the calendar)."""
    created = pr.get("created_at")
    if not (isinstance(created, str) and TIMESTAMP.fullmatch(created)):
        return True
    try:
        datetime.strptime(created, "%Y-%m-%dT%H:%M:%SZ")
    except ValueError:
        return True
    return created >= STAMP_CUTOFF


POSTED_CUTOFF = STAMP_CUTOFF


def posted_review_required(pr):
    """Whether the pull request's review is only posted on it and judged from there (`check_posted_review`): one held
    to the stamp (`stamp_required`) from `POSTED_CUTOFF`. On 2026-12-06 the owner set the rule: reviews are comments,
    never the description; and a review must cover the final head (#1666 passed with its last commits unreviewed)."""
    return stamp_required(pr)


FULL_SHA = re.compile(r"[0-9a-f]{40}")
SCOPES = ("full", "fixes")


def check_posted_review(pr, level, files, evidence, merge_base, series=None):
    """The independent review of a pull request held to `posted_review_required`: posted on it, as comments or pull
    request reviews (`evidence`), never in its description, and covering its final head. The description has no
    "Independent review" section. The review passes when a review submitted by a person other than the author
    (`person_review`) names the final head as its commit (`commit_id`), or when the stamps of `codex_review.py` the
    author posted (comments, and the author's submitted reviews; `posted_stamps`) form a chain: one names the pull
    request's head (`head=`), each review of the fix commits (`scope=fixes`) starts at the head another stamp names
    (`from=`), down to a review of the whole diff (`scope=full`) whose `from=` is the pull request's merge base
    (`merge_base`). Every commit is named in full; a stamp without `scope` and both commits, or below the floor
    (`codex_review.stamp_problem`), is not part of any chain, and any chain that reaches a whole-diff review passes. A
    commit after the last reviewed head leaves the head uncovered.

    A rebase carries a review over (`carried`): a commit of the chain is also covered when the commits from the merge
    base to it have the same patch series (`series`, from `scripts/patch_series.py`: what each commit changes, every
    touched path with its mode and blob before and after, in order) as the commits from the root of an earlier chain
    to its reviewed head. Each commit then turns the same files into the same files, so only a rebase past changes
    that touch none of them carries; a target that changed one of them, a changed hunk, a conflict resolved, a commit
    added, dropped or reordered, or a series that was not read (missing, incomplete, empty) carries nothing. The new side is always the
    commits from this pull request's merge base, so a review of a narrower range carries no more than it reviewed."""
    require(rendered_section(pr.get("body"), REVIEW) is None,
            'the independent review is posted on the pull request as comments or pull request reviews, never written '
            'or linked in its description: remove the "## Independent review" section (CONTRIBUTING.md, '
            '"Independent review")')
    require(evidence is not None, "the comments and reviews of the pull request were not read (--comments, --reviews), "
            "so its review cannot be checked")
    comments, reviews = evidence
    author = (pr.get("user") or {}).get("id")
    head = (pr.get("head") or {}).get("sha")
    if any(person_review(item, author) and item.get("commit_id") == head for item in reviews):
        return
    require(isinstance(merge_base, str) and FULL_SHA.fullmatch(merge_base),
            "the merge base of the pull request was not read (--merge-base), so its review cannot be checked")
    stamps, notes = posted_stamps(pr, level, files, evidence)
    nodes, roots = chain(stamps, head)
    if merge_base in roots:
        return
    for at in nodes:
        for where, fields in stamps.get(at, []):
            if fields["scope"] == "full" and fields["from"] != merge_base:
                notes.append(f"{where} reviews the whole diff from {fields['from'][:9]}, not from the merge base "
                             f"{merge_base[:9]}")
    if any(carried(stamps, merge_base, at, series or {}, notes) for at in sorted(nodes)):
        return
    reviewed = ", ".join(sorted(h[:9] for h in stamps)) or "none"
    raise PolicyError(
        f"no review covers the final head {str(head)[:9]} down to a review of the whole diff from the merge base "
        f"{merge_base[:9]}: keep the PR in draft. For a human contribution, ask another contributor to submit a GitHub "
        "review of this head. For agent work, the PR author posts the independent read-only Codex review of the "
        "head (scripts/codex_review.py; after commits since a "
        "reviewed head that is still an ancestor, with the merge base unchanged, --base that head; otherwise a "
        "review of the whole diff). A rebase past changes that touch none of the pull request's files carries the "
        "earlier head's review over; one onto a change of those files, a changed hunk, or a commit added or dropped "
        "does not "
        f"(CONTRIBUTING.md, \"Independent review\"). Reviewed heads: {reviewed}"
        + ("; " + "; ".join(notes) if notes else ""))


def posted_stamps(pr, level, files, evidence):
    """The stamps of `codex_review.py` that the pull request's author posted, in comments and in the author's
    submitted reviews, keyed by the head each names, and notes on the stamps left out: one without `scope=full` or
    `scope=fixes` and full commits in `head=` and `from=`, or below the floor (`codex_review.stamp_problem`)."""
    comments, reviews = evidence
    author = (pr.get("user") or {}).get("id")
    stamps, notes = {}, []
    for kind, group in (("comment", comments), ("review", reviews)):
        for item in group:
            if (item.get("user") or {}).get("id") != author or type(author) is not int:
                continue
            if kind == "review" and item.get("state") not in SUBMITTED:
                continue
            where = f"the {kind} {item.get('id')}"
            try:
                fields = codex_review.stamp_of(item.get("body"))
            except codex_review.ReviewError as error:
                notes.append(f"{where}: {error}")
                continue
            if fields is None:
                continue
            if fields.get("scope") not in SCOPES or not all(
                    isinstance(fields.get(k), str) and FULL_SHA.fullmatch(fields[k]) for k in ("head", "from")):
                notes.append(f"{where}: the stamp needs scope=full or scope=fixes and full commits in head= and from=")
                continue
            problem = codex_review.stamp_problem(fields, level, files)
            if problem is not None:
                notes.append(f"{where}: {problem}")
                continue
            stamps.setdefault(fields["head"], []).append((where, fields))
    return stamps, notes


def chain(stamps, head):
    """The commits the reviews of fix commits lead to from `head` (`head` among them), and the commits the reviews of
    the whole diff among them start from (their `from=`, the roots), read with a work list, never recursively."""
    nodes, roots, todo = {head}, set(), [head]
    while todo:
        for _, fields in stamps.get(todo.pop(), []):
            if fields["scope"] == "full":
                roots.add(fields["from"])
            elif fields["from"] not in nodes:
                nodes.add(fields["from"])
                todo.append(fields["from"])
    return nodes, roots


def reviewed_ranges(stamps):
    """Each reviewed head with the root of a chain under it: the ranges of commits a chain of reviews covered."""
    return {(root, at) for at in stamps for root in chain(stamps, at)[1]}


def carried(stamps, merge_base, at, series, notes):
    """Whether an earlier chain's review carries over to `at`: the commits from `merge_base` to `at` have a patch
    series (`series`, keyed by base and tip; a list, or None when it was not read) equal, element by element and in
    length, to that of the commits from a chain's root to its reviewed head. Every comparison that was made or could
    not be made goes into `notes`."""
    ranges = sorted(reviewed_ranges(stamps))
    if not ranges:
        return False
    new = series.get((merge_base, at))
    if not new:
        notes.append(f"the patch series from the merge base {merge_base[:9]} to {at[:9]} was not read, so no review "
                     "carries over to it")
        return False
    for root, reviewed in ranges:
        old = series.get((root, reviewed))
        if old and old == new:
            return True
        notes.append(f"the review of {reviewed[:9]} does not carry over to {at[:9]}: " + (
            f"the patch series from {root[:9]} to {reviewed[:9]} was not read" if not old else
            f"the commits from {root[:9]} to {reviewed[:9]} are not those from {merge_base[:9]} to {at[:9]} "
            "with only the base changed (each commit turning the same files into the same files)"))
    return False


def carry_ranges(pr, files, evidence, merge_base):
    """The ranges whose patch series `check_posted_review` compares, for the workflow to read with
    `scripts/patch_series.py`: none when the policy reads no posted review for the pull request (a bot's, a promotion
    of `dev`, a draft, or one created before `POSTED_CUTOFF`: the exemptions of `check_body` and `check_review`), or
    when the review check passes without them (a person's review of the head, or a chain down to the merge base), so
    no history is fetched then, or when what they would be read from is missing or malformed (the check itself then
    says what is wrong); otherwise each reviewed range (`reviewed_ranges`) and the commits from the merge base to each
    commit of the head's chain."""
    if ((pr.get("user") or {}).get("type") == "Bot" or integrated(pr) or pr.get("draft") is True
            or not posted_review_required(pr)):
        return []
    head = (pr.get("head") or {}).get("sha")
    level = level_of(pr.get("body") or "")
    if (evidence is None or level is None or not isinstance(head, str) or not FULL_SHA.fullmatch(head)
            or not isinstance(merge_base, str) or not FULL_SHA.fullmatch(merge_base)):
        return []
    try:
        check_posted_review(pr, level, files, evidence, merge_base, {})
        return []
    except PolicyError:
        pass
    try:
        stamps, _ = posted_stamps(pr, level, files, evidence)
    except codex_review.ReviewError:
        return []
    nodes, _ = chain(stamps, head)
    old = reviewed_ranges(stamps)
    return sorted(old | {(merge_base, at) for at in nodes}) if old else []


SERIES_ID = re.compile(r"[0-9a-f]{64}")


def patch_series(text):
    """The patch series `scripts/patch_series.py` wrote, keyed by base and tip: a list of patch ids, or None for an
    incomplete range; and a note for each line that is not a record, which then counts as not read."""
    found, notes = {}, []
    for number, line in enumerate((text or "").splitlines(), 1):
        if not line.strip():
            continue
        try:
            record = json.loads(line)
        except ValueError:
            record = None
        if not (isinstance(record, dict) and all(isinstance(record.get(k), str) and FULL_SHA.fullmatch(record[k])
                                                 for k in ("base", "tip"))):
            notes.append(f"the patch series, line {number}, is not a record")
            continue
        ids = record.get("series")
        complete = (isinstance(ids, list) and ids and "incomplete" not in record
                    and all(isinstance(i, str) and SERIES_ID.fullmatch(i) for i in ids))
        found[(record["base"], record["tip"])] = list(ids) if complete else None
    return found, notes

def person_review(review, author):
    """Whether `review` is a submitted GitHub review by a person other than the pull request's `author` (account
    ids)."""
    user = review.get("user") or {}
    return (type(user.get("id")) is int and type(author) is int and user["id"] != author
            and user.get("type") == "User" and review.get("state") in SUBMITTED)


def check_stamps(pr, level, files, evidence, linked):
    """The section shows who reviewed the pull request: among the comments and reviews it links (`linked`, pairs of
    kind and id, looked up in `evidence`), a comment or a submitted review whose first line is the stamp of
    `codex_review.py`, or a submitted review by a person other than the author (`person_review`). Every stamp linked,
    whatever the state of the review that carries it, meets `codex_review.stamp_problem` for the stated level and the
    changed files; an unstamped comment (a disposition, a reply) may be linked beside them."""
    require(evidence is not None, "the comments and reviews of the pull request were not read (--comments, --reviews), "
            "so the review the section links cannot be checked")
    comments, reviews = ({str(item.get("id")): item for item in group} for group in evidence)
    author = (pr.get("user") or {}).get("id")
    stamps, reviewers = [], []
    for kind, number in linked:
        item = (comments if kind == "issuecomment" else reviews).get(number)
        if item is None:
            continue
        where = f"the linked {'comment' if kind == 'issuecomment' else 'review'} {number}"
        submitted = kind == "issuecomment" or item.get("state") in SUBMITTED
        try:
            fields = codex_review.stamp_of(item.get("body"))
        except codex_review.ReviewError as error:
            raise PolicyError(f"{where}: {error}") from error
        if fields is not None:
            stamps.append((where, fields))
            reviewers += [where] if submitted else []
        elif kind == "pullrequestreview" and person_review(item, author):
            reviewers.append(where)
    for where, fields in stamps:
        problem = codex_review.stamp_problem(fields, level, files)
        require(problem is None, f"{where}: {problem}; run the review again with scripts/codex_review.py "
                "(CONTRIBUTING.md, \"Independent review\")")
    need = codex_review.floor(level, files)
    require(reviewers, 'the "Independent review" section shows no reviewer: link a comment or a review that '
            f"starts with the stamp of scripts/codex_review.py at effort {need} or above, or a GitHub review submitted "
            "by a person other than the author (CONTRIBUTING.md, \"Independent review\")")


def level_floor(files):
    """The lowest level the changed files allow, from the levels table of CONTRIBUTING.md."""
    if PERSISTED_FORMAT in files or touches_freeze(files):
        return 3
    return 1 if any(not DOCUMENTATION.fullmatch(f) for f in files) else 0


FENCE = re.compile(r"^ {0,3}(`{3,}|~{3,})(.*)$")
ANY_HEADING = re.compile(r"^ {0,3}(#{1,6})(?:\s+(.*?))?\s*#*\s*$")
SETEXT = re.compile(r"^ {0,3}(=+|-+)\s*$")
LIST_ITEM = re.compile(r"^ {0,3}(?:[-*+]|\d+[.)])\s")


def rendered_lines(body):
    """The lines of `body` that GitHub renders as text: without HTML comments, fenced code blocks (a fence closes
    only on a line of the same character, at least as long, and nothing else) and indented code blocks (lines
    indented four spaces or more after an empty line or a heading). A Setext underline is kept: `rendered_section`
    ends there."""
    lines, fence, code, previous = [], None, False, ""
    for line in COMMENT.sub("", body or "").splitlines():
        opened = FENCE.match(line)
        blank, indented = not line.strip(), line.startswith(("    ", "\t"))
        if fence is not None:
            if opened and opened.group(1)[0] == fence[0] and len(opened.group(1)) >= len(fence) \
                    and not opened.group(2).strip():
                fence = None
        elif opened and not (opened.group(1)[0] == "`" and "`" in opened.group(2)):
            fence = opened.group(1)
        elif indented and not blank and (code or not previous.strip() or ANY_HEADING.match(previous)
                                         or SETEXT.match(previous)):
            code = True
        elif not blank:
            code = False
            lines.append(line)
        else:
            lines.append(line)
        previous = line
    return lines


def rendered_section(body, title):
    """The text under the first level-2 heading `title` (in lower case) as GitHub renders the body
    (`rendered_lines`), up to the next heading of level 1 or 2, ATX or Setext; None when there is no such heading.
    The level-2 sections of `sections` are read as before; this reading is for the sections whose content is
    checked."""
    found, lines = None, rendered_lines(body)
    for at, line in enumerate(lines):
        heading = ANY_HEADING.match(line)
        if found is None:
            if heading and len(heading.group(1)) == 2 and (heading.group(2) or "").strip().lower() == title:
                found = []
        elif heading and len(heading.group(1)) <= 2:
            break
        elif SETEXT.match(line) and found and found[-1].strip() and not LIST_ITEM.match(found[-1]) \
                and not found[-1].startswith((" ", "\t")):
            found.pop()
            break
        else:
            found.append(line)
    return None if found is None else "\n".join(found).strip()


def approval_record(text):
    """The `Question:`, `Asked at:`, `Decision:` and `Decided at:` of a "Storage format change" section, keyed as the
    manifest keys them. A time is the rest of its line. A question or a decision goes on over the lines after it that
    are indented or quoted (`>`); any other line ends it."""
    record, current = {}, None
    for line in (text or "").splitlines():
        found = RECORD_FIELD.match(line)
        if found:
            current = found.group(1).lower().replace(" ", "_")
            record[current] = found.group(2).strip()
            current = None if current.endswith("_at") else current
        elif current is not None and line.strip() and (line[:1].isspace() or line.lstrip().startswith(">")):
            record[current] = (record[current] + "\n" + line.strip().lstrip(">").strip()).strip()
        else:
            current = None
    return {k: v.strip("`").strip() if k.endswith("_at") else v.lstrip(">").strip() for k, v in record.items()}


RELEASE_BRANCHES = ("release/alpha", "release/beta", "release/preprod", "release/prod")
ON_MAIN = "scarab: release of main"


def same_repository(pr):
    """Whether the pull request comes from a branch of the repository it targets."""
    base, head = ((pr.get(side) or {}).get("repo") or {} for side in ("base", "head"))
    return base.get("id") is not None and (head.get("id"), head.get("full_name")) == (base["id"], base.get("full_name"))


def promotion(pr):
    """A promotion of `dev` to `main` within the repository: from `promote/<commit>` at that commit, the snapshot of
    `dev` it promotes, so a branch moved after its name was given is none. `scripts/promotion_evidence.py` checks that
    the commit is on `dev` and passed the promotion's tests."""
    base, head = pr.get("base") or {}, pr.get("head") or {}
    return (isinstance(head.get("sha"), str) and COMMIT.fullmatch(head["sha"]) is not None
            and head.get("ref") == f"promote/{head['sha']}" and base.get("ref") == "main" and same_repository(pr))


def integrated(pr):
    """Whether every change of the pull request passed this policy as its own pull request before: a promotion, or one
    into a release branch that brings only what `main` holds. The second is `scripts/release_source.py`'s answer, which
    `main` below puts under `ON_MAIN`, a name GitHub's events do not have, over whatever the event says there."""
    return promotion(pr) or pr.get(ON_MAIN) is True


def check_storage_format(pr, files, now, *, queued=False):
    """Whether the pull request is a storage format change (FMT-1); one that is must be its own pull request of
    level 3 or more, with a title that says so and the record of the owner's decision. A bot's pull request is
    checked too. A promotion of `dev` from the same repository is not: its changes each passed this check as their
    own pull request."""
    if integrated(pr) or not touches_freeze(files):
        return False
    title = pr.get("title") if isinstance(pr.get("title"), str) else ""
    named = STORAGE_TITLE.fullmatch(title)
    require(TITLE.fullmatch(title) is not None and named is not None
            and STORAGE_WORDS.search(named.group("description")) is not None,
            "a storage format change (FMT-1) needs a title of the form " + STORAGE_TITLE_FORM)
    outside = outside_format_change(files, pull_request=pr) if queued else outside_format_change(files)
    require(not outside, "a storage format change must be its own pull request (FMT-1): it may touch only the paths of "
            "FORMAT_CHANGE_PATHS in scripts/check_storage_format.py, and these are outside them: " + ", ".join(outside))
    level = level_of(pr.get("body") or "")
    require(level is not None and level >= 3, f"a storage format change is level 3 or more, not {level} (FMT-1)")
    section = rendered_section(pr.get("body"), STORAGE_SECTION)
    require(bool(section), 'a storage format change needs a "## Storage format change" section with the owner\'s '
            "question and decision, in neutral words, and when each was asked and given in UTC (FMT-1)")
    problems = approval_problems(approval_record(section), now)
    require(not problems, "Storage format change: " + "; ".join(problems) +
            " (Question:, Asked at:, Decision:, Decided at:, times as 2026-11-14T09:30:00Z)")
    return True


def changed_paths(data):
    """The changed paths of the `--files-nul` list: `git diff --name-only -z` output, each path ended by NUL, so a path
    may hold a space or a newline. A path that is not UTF-8 keeps its bytes as surrogates and matches no path the
    policy names."""
    return [path.decode("utf-8", "surrogateescape") for path in (data or b"").split(b"\0") if path]


def check_file_list(pr, files):
    """The changed paths are all of them: at least the event's `changed_files` (the list read from git names both sides
    of a rename, so it may hold more, never fewer). A shorter list fails, since the path checks would decide on what it
    leaves out; a promotion of `dev` reads no path and is not checked."""
    if integrated(pr):
        return
    count = pr.get("changed_files")
    require(type(count) is int and len(files) >= count,
            f"the pull request changes {count} files, but the policy read {len(files)} changed paths, so it cannot see "
            "whether the pull request touches the persisted-format register, the storage format manifest or its guard: "
            "the paths are read from git at the event's commits (--files-nul); run the check again")


def one_off_keys(source):
    """The pull-request numbers that key `ONE_OFF_PATHS` in `source`, a version of the storage format guard, read with
    `ast` and never run. The name is bound once, at the top of the module, to a dict literal whose keys are positive
    integer literals: a second binding (an assignment, an import, a definition) or an item assigned or deleted is
    refused, never read as no entry. A method call on the map, such as `update`, is not seen."""
    try:
        tree = ast.parse(source)
    except (SyntaxError, ValueError, RecursionError, MemoryError) as e:
        raise PolicyError(f"the guard {GUARD} does not parse, so its {ONE_OFF} cannot be read: {type(e).__name__}") from e
    def named(node):
        return isinstance(node, ast.Name) and node.id == ONE_OFF
    bindings = [n for n in ast.walk(tree) if named(n) and not isinstance(n.ctx, ast.Load)
                or isinstance(n, ast.alias) and (n.asname or n.name.split(".")[0]) == ONE_OFF
                or isinstance(n, (ast.FunctionDef, ast.AsyncFunctionDef, ast.ClassDef)) and n.name == ONE_OFF]
    items = [n for n in ast.walk(tree) if isinstance(n, ast.Subscript) and named(n.value) and not isinstance(n.ctx, ast.Load)]
    top = [n.value for n in tree.body
           if isinstance(n, ast.Assign) and len(n.targets) == 1 and named(n.targets[0])
           or isinstance(n, ast.AnnAssign) and named(n.target) and n.value is not None]
    require(len(bindings) == 1 and len(top) == 1 and not items and isinstance(top[0], ast.Dict),
            f"{GUARD} binds {ONE_OFF} once, at the top of the module, to a dict literal, and assigns none of its items")
    keys = top[0].keys
    require(all(isinstance(k, ast.Constant) and type(k.value) is int and k.value > 0 for k in keys),
            f"the keys of {ONE_OFF} in {GUARD} are pull-request numbers written as integer literals")
    return sorted({k.value for k in keys})


def one_off_states(text):
    """The state of each pull request in `text`, one JSON object per line with its `number`, `state` and `merged`, as
    the workflow reads them from the API: `merged`, `closed` or `open`."""
    states = {}
    for line in (text or "").splitlines():
        if not line.strip():
            continue
        try:
            entry = json.loads(line)
        except ValueError as e:
            raise PolicyError("the one-off states are one JSON object per line") from e
        require(isinstance(entry, dict) and type(entry.get("number")) is int and entry.get("state") in PULL_STATES
                and type(entry.get("merged")) is bool, "each one-off state has an integer number, a state of open or "
                "closed and a boolean merged")
        states[entry["number"]] = "merged" if entry["merged"] else entry["state"]
    return states


def check_one_off(pr, files, head_guard, states):
    """The pull requests `ONE_OFF_PATHS` names in the guard as this pull request leaves it (`head_guard`, its text),
    none of them merged; empty when the pull request leaves the guard alone or is a promotion of `dev`. One that
    merged, or whose state is missing, fails: its entry is removed by a follow-up pull request once its pull request
    merges (FMT-1). One that closed without merging may be reopened, so its entry may stay."""
    if integrated(pr) or GUARD not in files:
        return []
    require(head_guard is not None, f"the pull request changes {GUARD}, but its version of the guard was not read")
    keys = one_off_keys(head_guard)
    missing = [k for k in keys if k not in states]
    require(not missing, f"{ONE_OFF} in {GUARD}: no state was read for " + ", ".join(f"#{k}" for k in missing))
    stale = [f"#{k}" for k in keys if states[k] == "merged"]
    require(not stale, f"{ONE_OFF} in {GUARD} still holds the one-off exception of " + ", ".join(stale) +
            ", which merged: a follow-up pull request removes an exception once its pull request merges, so remove "
            "it (FMT-1)")
    return keys


def check_head_format(pr, files, tree, now):
    """The storage format guard of the default branch (this checkout's), run over the pull request's tree: `tree`, its
    files written as data by scripts/head_tree.py and never run. So a pull request that changes the persisted-format
    surface without the manifest and its record is refused here whatever it does to its own CI (FMT-1). Whether it
    ran: not for a promotion of `dev`, and not when the pull request changes the guard, which is then a storage
    format change (`check_storage_format`) whose own guard CI runs, since this one cannot judge a surface the new
    guard defines."""
    if integrated(pr) or GUARD in files:
        return False
    require(tree is not None and tree.is_dir(), "the pull request's tree was not read, so the storage format guard "
            "of the default branch could not judge it (FMT-1): run the check again")
    try:
        found = format_problems(tree, load_manifest(tree), now)
    except (OSError, ValueError, RecursionError) as error:
        raise PolicyError(f"the storage format guard of the default branch could not read the pull request's tree: "
                          f"{type(error).__name__}: {error}") from error
    require(not found, "the storage format guard of the default branch refuses the pull request's tree:\n"
            + "\n".join(found))
    return True


# The control files: what decides which checks a pull request's CI runs and how they pass, how the pull request's
# review is judged, and what agents are told. The workflows (every one, since a job may report a required check's
# name), the guard registry and its runner, the change classifier, the test shards' planner and the scripts' test
# runner; the checks of their own required jobs and what they read (the crypto guard, the Semgrep rules, ignore
# file and pinned Semgrep, the fuzz gate's verdict and its oracle, the CDDL cross-check and its tool's image); this policy, the merge
# queue's and the promotion's, and the review script; the parameters a publication is checked against,
# which change with its workflow; and the agents' instructions. The storage format guard is not
# among them: FMT-1 holds it (`FREEZE_PATHS`). Each guard's own rules and data are not either: they change with the
# code they check. Nor are the JDK set-up and the sbt launcher: the jobs they start run the pull request's own build
# definition, and their pins change with the JDK image's and the build's (#2073).
CONTROL_PATHS = (
    ".github/workflows/**", ".github/actions/**", ".github/actionlint.yaml",
    "scripts/guards.py", "scripts/guards.json", "scripts/change_base.py",
    "scripts/ci_changes.py", "scripts/ci_test_shards.py", "scripts/script_tests.py",
    "scripts/check_crypto_guard.py", ".semgrep/**", ".semgrepignore", "**/.semgrepignore", "scripts/security/**",
    "scripts/check_differential_fuzz.py", "scripts/sodium_oracle.py", "scripts/cddl_crosscheck.py",
    "docker/cuddle.Dockerfile",
    "scripts/pr_policy.py", "scripts/head_tree.py", "scripts/check_preflight_waiver.py", "scripts/patch_series.py",
    "scripts/merge_group_policy.py", "scripts/promotion_rules.py", "scripts/release_source.py",
    "scripts/codex_review.py", "scripts/publication_common.py", "scripts/open_promotion.py",
    "release/publication-policy.json", "scripts/release_proposal.py", "scripts/check_build_identity.py",
    "scripts/request_release.py", "scripts/release-please/**", "scripts/release_proposal_fragments.py",
    "scripts/release/requirements.txt",
    "AGENTS.md", "CLAUDE.md",
)
# A path is matched whole, a line break in it included.
CONTROL = tuple(re.compile(pattern(glob).pattern, re.DOTALL) for glob in CONTROL_PATHS)
GUARDS_REGISTRY = "scripts/guards.json"
# What Python imports in place of a module, in a directory it searches first: `scripts/`, a script's own directory,
# and the checkout's top level, the working directory of `python3 -c` and `python3 -m` (`importable`), which the
# pull request's workflows run isolated (`-I`) as well. `COMPUTED` are the prefixes of the modules the standard
# library imports by a name it computes, as `sysconfig` does its build's `_sysconfigdata_*`.
IMPORTABLE = re.compile(r"__pycache__/.*|([^/.]+)(?:\.(?:py[cdw]?|(?:[^/]*\.)?so)|/.*)", re.DOTALL)
SHADOWED = frozenset(sys.stdlib_module_names) | {"sitecustomize", "usercustomize"}
COMPUTED = ("_sysconfigdata",)
# The files under `scripts/` that Scarab ships: the release image's launcher and the Nix app's program.
SHIPPED = ("scripts/scarab-jvm", "scripts/nix-network")
# What a control change may touch besides control files: documentation, and the rest of `scripts/` and `.github/`
# but what Scarab ships.
CONTROL_COMPANIONS = re.compile(r"(?:scripts|\.github)/.*", re.DOTALL)
CONTROL_TITLE = re.compile(r"ci(?:\([^\s():!]+\))?!?: \S[^\r\n]*")


def named_control(path):
    return path not in FREEZE_PATHS and any(p.fullmatch(path) for p in CONTROL)


def imports(root, path):
    """What the Python file `path` of `root` imports: (the directory it is looked for in, its dotted name's parts)
    for each module named, and whether the import is absolute. Read with `ast`, never run."""
    try:
        tree = ast.parse((root / path).read_bytes(), filename=path)
    except (OSError, SyntaxError, ValueError, RecursionError) as error:
        raise PolicyError(f"the control file {path} of the target branch cannot be read: {type(error).__name__}") \
            from error
    named = []
    for node in ast.walk(tree):
        if isinstance(node, ast.Import):
            named += [(Path("scripts"), alias.name.split("."), True) for alias in node.names]
        elif isinstance(node, ast.ImportFrom):
            parents = Path(path).parents
            if node.level > len(parents):
                continue
            within = parents[node.level - 1] if node.level else Path("scripts")
            module = node.module.split(".") if node.module else []
            named += [(within, module, not node.level)] if module else []
            named += [(within, module + [alias.name], not node.level) for alias in node.names if alias.name != "*"]
    return named


def imported_modules(root, path):
    """The modules under `scripts/` that the Python file `path` of `root` imports, as paths of `root`: a module is
    found as `scripts/<name>.py` or a package's `__init__.py`, with the `__init__.py` of each package on a dotted
    name's way, and the target of a relative import beside the file; anything else (the standard library, an
    installed package) is no path here."""
    found = set()
    for within, parts, _ in imports(root, path):
        packages = [within.joinpath(*parts[:end], "__init__.py") for end in range(1, len(parts))]
        for candidate in packages + [within.joinpath(*parts).with_suffix(".py"), within.joinpath(*parts, "__init__.py")]:
            if candidate.parts[:1] == ("scripts",) and (root / candidate).is_file():
                found.add(candidate.as_posix())
    return found


def control_closure(root=ROOT):
    """The control scripts of `root`, the target branch's checkout, and the top-level names of the modules they load.
    The scripts are the Python files `CONTROL_PATHS` names, with every module under `scripts/` they import, down the
    chain (`imported_modules`); the names are those they import absolutely, whether found or not, the named scripts'
    own, which any other script imports them by, and every module of the standard library, which imports its own."""
    queue = sorted(p.relative_to(root).as_posix() for p in (root / "scripts").rglob("*.py")
                   if named_control(p.relative_to(root).as_posix()))
    seen, names = set(), SHADOWED | {Path(path).stem for path in queue if Path(path).parent == Path("scripts")}
    while queue:
        path = queue.pop()
        if path in seen:
            continue
        seen.add(path)
        names |= {parts[0] for _, parts, absolute in imports(root, path) if absolute and parts}
        queue.extend(sorted(imported_modules(root, path) - seen))
    return frozenset(seen), frozenset(names)


def control_files(root=ROOT):
    """The control scripts of `root` (`control_closure`). A path `CONTROL_PATHS` names is a control file whether or not
    it exists."""
    return control_closure(root)[0]


def importable(path, names):
    """Whether Python, running a control script, could load `path` in place of a module named in `names`: a module
    file of one of those names (source, bytecode or an extension), a package or directory of one, or a bytecode cache,
    at the checkout's top level or in `scripts/`. A new file there changes what the target branch's script runs."""
    for within in ("", "scripts/"):
        match = IMPORTABLE.fullmatch(path[len(within):]) if path.startswith(within) else None
        if match is not None and (match.group(1) is None or match.group(1) in names
                                  or match.group(1).startswith(COMPUTED)):
            return True
    return False


def registry_entries(text):
    """The guards of a registry's text (scripts/guards.json), each as canonical JSON; None when it is not one."""
    try:
        data = json.loads(text) if text is not None else None
    except ValueError:
        return None
    if not isinstance(data, dict) or not isinstance(data.get("guards"), list):
        return None
    return {json.dumps(entry, sort_keys=True) for entry in data["guards"]}


def adds_guards_only(base_text, head_text):
    """Whether the pull request's guard registry (`head_text`) holds every guard of the target branch's
    (`base_text`) as it was: a guard added is a check more, and changes with the code it checks; a guard removed or
    changed is a control change."""
    base, head = registry_entries(base_text), registry_entries(head_text)
    return base is not None and head is not None and base <= head


def control_changes(files, head_registry, root=ROOT):
    """The control files among the changed paths `files`: a path `CONTROL_PATHS` names, a module a control script of
    the target branch imports, or a file Python would load in place of one (`control_closure`, `importable`); but the
    guard registry when the pull request only adds guards to it (`head_registry`, its version of the registry, read as
    data)."""
    scripts, names = control_closure(root)
    changed = sorted(f for f in files if f not in FREEZE_PATHS
                     and (named_control(f) or f in scripts or importable(f, names)))
    if GUARDS_REGISTRY in changed:
        base = (root / GUARDS_REGISTRY).read_text(encoding="utf-8") if (root / GUARDS_REGISTRY).is_file() else None
        if adds_guards_only(base, head_registry):
            changed.remove(GUARDS_REGISTRY)
    return changed


def check_control(pr, files, storage, head_registry, root=ROOT):
    """The control files the pull request changes (`control_changes`). A pull request that changes one is a pull
    request of its own: its title's type is `ci`, and it touches nothing but control files, documentation
    (`DOCUMENTATION`) and the rest of `scripts/` and `.github/` but what Scarab ships (`SHIPPED`). So no other pull
    request changes a control file its own CI runs. Empty for a promotion of `dev`, whose changes
    each passed this check as their own pull request, and for a storage format change (`storage`), which FMT-1
    holds to the paths the owner named. A bot's pull request is checked."""
    if integrated(pr) or storage:
        return []
    changed = control_changes(files, head_registry, root)
    if not changed:
        return []
    title = pr.get("title") if isinstance(pr.get("title"), str) else ""
    require(CONTROL_TITLE.fullmatch(title) is not None,
            "a pull request that changes a control file is titled with the type ci, for example \"ci(policy): ...\" "
            "(CONTRIBUTING.md, \"Commits and pull requests\"); it changes " + ", ".join(changed))
    outside = sorted(f for f in files if f not in changed and not DOCUMENTATION.fullmatch(f)
                     and (not CONTROL_COMPANIONS.fullmatch(f) or f in SHIPPED))
    require(not outside, "a pull request that changes a control file (" + ", ".join(changed) + ") is a pull request "
            "of its own: it touches only control files, documentation and the rest of scripts/ and .github/ but what "
            "Scarab ships, and these are outside them: " + ", ".join(outside) +
            " (CONTRIBUTING.md, \"Commits and pull requests\")")
    return changed


def check_body(pr, files=(), evidence=None, merge_base=None, series=None):
    """The level the body states; None for a bot's pull request and for a promotion of `dev`, whose changes each
    passed this check as their own pull request (`promotion`: a fork's branch named `dev` is not one). `evidence` is
    the pull request's comments and reviews, `merge_base` the merge base of its base and head, and `series` the patch
    series read for a rebase (`patch_series`), for `check_review`."""
    if (pr.get("user") or {}).get("type") == "Bot":
        return None
    if integrated(pr):
        return None
    body = pr.get("body") or ""
    level = level_of(body)
    require(level is not None, "state the level of the change in the PR description. Replace the template’s list with one line, "
            "for example 'Level: 0' for documentation only. See CONTRIBUTING.md, Levels.")
    floor = level_floor(files)
    require(level >= floor, f"level {level} is below {floor}: " + (
        "the persisted-format register, the storage format manifest or its guard changed (CONTRIBUTING.md, Levels)"
        if floor == 3
        else "a file other than documentation changed (CONTRIBUTING.md, Levels)"))
    if level >= SECTION_LEVEL:
        found = sections(body)
        check_deviations(found.get(DEVIATIONS))
        check_gaps(found.get(GAPS))
    check_review(pr, level, files, evidence, merge_base, series)
    return level


def evaluate(pr, repository, repository_id, mode):
    require(mode in MODES, "unknown promotion policy mode")
    require(REPOSITORY.fullmatch(repository), "invalid repository identity")
    require(type(repository_id) is int and repository_id > 0, "repository ID must be a positive integer")
    require(type(pr.get("number")) is int and pr["number"] > 0, "missing pull-request number")
    require(type(pr.get("title")) is str and TITLE.fullmatch(pr["title"]),
            "Edit the PR title to use a supported type, an optional scope, a colon and space, then a description. "
            f"Example: docs(readme): shorten the navigation labels. Supported types: {', '.join(COMMIT_TYPES)}.")
    base, head = pr.get("base", {}), pr.get("head", {})
    require(base.get("repo", {}).get("id") == repository_id
            and base.get("repo", {}).get("full_name") == repository,
            "pull request does not target the expected repository")
    require(type(base.get("ref")) is str and bool(base["ref"]), "missing target branch")
    require(type(head.get("ref")) is str and bool(head["ref"]), "missing source branch")
    require(type(head.get("sha")) is str and COMMIT.fullmatch(head["sha"]), "missing full source commit")
    # until then `dev` is not where reviewed work lands, and a promotion is spared the checks its parts had there
    require(mode == "dev-only-main" or not promotion(pr), "a promotion of dev is possible after the cutover only")
    if mode == "dev-only-main" and base["ref"] == "main":
        require(promotion(pr), "main accepts only a promotion of dev: a pull request of this repository from "
                "promote/<commit>, a branch at the commit of dev it names")
    return {"schemaVersion": 1, "repository": repository, "repositoryId": repository_id,
            "pullRequest": pr["number"], "mode": mode, "base": base["ref"],
            "head": head["ref"], "headSha": head["sha"],
            "titleSha256": hashlib.sha256(pr["title"].encode()).hexdigest()}


QUEUE_PREFIX = "refs/heads/gh-readonly-queue/"


def check_merge_group(event, repository, repository_id, mode):
    """The form of a merge group event (`merge_group`): the repository the runner trusts, the target branch
    (`base_ref`, `refs/heads/<branch>`), the queue's branch for it (`head_ref`, under `gh-readonly-queue/<branch>/`) and
    the full commits of both sides. `scripts/merge_group_policy.py` then checks the group's pull requests."""
    require(mode in MODES, "unknown promotion policy mode")
    require(isinstance(repository, str) and REPOSITORY.fullmatch(repository), "invalid repository identity")
    require(type(repository_id) is int and repository_id > 0, "repository ID must be a positive integer")
    require("pull_request" not in event, "an event is a pull request or a merge group, not both")
    group = event.get("merge_group")
    require(isinstance(group, dict), "the merge group event has no merge_group")
    base, head = group.get("base_ref"), group.get("head_ref")
    require(isinstance(base, str) and base.startswith("refs/heads/") and len(base) > len("refs/heads/"),
            "the merge group names no target branch (base_ref)")
    target = base.removeprefix("refs/heads/")
    require(isinstance(head, str) and head.startswith(QUEUE_PREFIX + target + "/")
            and len(head) > len(QUEUE_PREFIX + target + "/"),
            f"the merge group's branch (head_ref) is not a queue branch of {target}")
    for field in ("base_sha", "head_sha"):
        require(isinstance(group.get(field), str) and COMMIT.fullmatch(group[field]),
                f"the merge group names no full commit in {field}")
    return {"schemaVersion": 1, "repository": repository, "repositoryId": repository_id, "mode": mode,
            "mergeGroup": {"base": target, "baseSha": group["base_sha"], "head": head.removeprefix("refs/heads/"),
                           "headSha": group["head_sha"]}}


def review_evidence(path):
    """The comments or the reviews in `path`, one JSON object per line as the workflow writes them; a line that is not
    one fails."""
    try:
        return codex_review.records(path.read_text(encoding="utf-8"))
    except codex_review.ReviewError as error:
        raise PolicyError(f"the review evidence in {path.name}: {error}") from error


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--event", type=Path, default=os.environ.get("GITHUB_EVENT_PATH"))
    parser.add_argument("--repository", default=os.environ.get("GITHUB_REPOSITORY"), required=False)
    parser.add_argument("--repository-id", type=int, default=os.environ.get("GITHUB_REPOSITORY_ID"))
    parser.add_argument("--mode", default=os.environ.get("SCARAB_PROMOTION_POLICY") or "transition")
    parser.add_argument("--files-nul", type=Path, help="the pull request's changed paths, each ended by NUL")
    parser.add_argument("--head-guard", type=Path, help=f"the pull request's version of {GUARD}, read only when it changes")
    parser.add_argument("--one-off-states", type=Path, help="the states of the pull requests its ONE_OFF_PATHS names")
    parser.add_argument("--head-tree", type=Path,
                        help="the pull request's tree, its files written as data by scripts/head_tree.py")
    parser.add_argument("--on-main", type=Path, help="what scripts/release_source.py printed: the head commit of a pull "
                        "request that brings a release branch only what main holds, or nothing")
    parser.add_argument("--comments", type=Path, help="the pull request's comments, one JSON object per line")
    parser.add_argument("--reviews", type=Path, help="the pull request's reviews, one JSON object per line")
    parser.add_argument("--merge-base", type=Path, help="a file holding the merge base of the pull request's base and head")
    parser.add_argument("--patch-series", type=Path,
                        help="the patch series scripts/patch_series.py read for the ranges --print-carry-ranges named")
    parser.add_argument("--print-carry-ranges", action="store_true",
                        help="print the ranges whose patch series the review check compares, one '<base> <tip>' a "
                             "line, and stop")
    parser.add_argument("--print-one-off-keys", type=Path, metavar="GUARD",
                        help="print the pull requests ONE_OFF_PATHS names in GUARD, one per line, and stop")
    args = parser.parse_args()
    if args.print_one_off_keys is not None:
        for key in one_off_keys(args.print_one_off_keys.read_text(encoding="utf-8")):
            print(key)
        return
    require(args.event is not None and args.repository is not None, "require event and repository identity")
    event = json.loads(args.event.read_text())
    require(isinstance(event, dict) and isinstance(event.get("repository"), dict)
            and event["repository"].get("id") == args.repository_id,
            "event repository identity differs from the trusted runner")
    require("merge_group" not in event, "a merge group carries no pull request: scripts/merge_group_policy.py checks "
            "it, every pull request of the group read anew")
    pr = event.get("pull_request", {})
    if isinstance(pr, dict):
        on_main = args.on_main.read_text(encoding="utf-8").strip() if args.on_main is not None else ""
        pr = dict(pr, **{ON_MAIN: bool(on_main) and on_main == (pr.get("head") or {}).get("sha")
                         and (pr.get("base") or {}).get("ref") in RELEASE_BRANCHES and same_repository(pr)})
    if args.print_carry_ranges:
        files = changed_paths(args.files_nul.read_bytes()) if args.files_nul and args.files_nul.is_file() else []
        merge_base = (args.merge_base.read_text(encoding="utf-8").strip()
                      if args.merge_base and args.merge_base.is_file() else None)
        try:
            evidence = None if args.comments is None or args.reviews is None else (
                review_evidence(args.comments), review_evidence(args.reviews))
        except PolicyError:
            evidence = None
        for base, tip in carry_ranges(pr if isinstance(pr, dict) else {}, files, evidence, merge_base):
            print(base, tip)
        return
    result = evaluate(pr, args.repository, args.repository_id, args.mode)
    files = changed_paths(args.files_nul.read_bytes()) if args.files_nul else []
    check_file_list(pr, files)
    now = datetime.now(timezone.utc)
    storage = check_storage_format(pr, files, now)
    head_guard = (args.head_guard.read_text(encoding="utf-8")
                  if GUARD in files and args.head_guard is not None and args.head_guard.is_file() else None)
    states = one_off_states(args.one_off_states.read_text(encoding="utf-8")) if args.one_off_states else {}
    one_off = check_one_off(pr, files, head_guard, states)
    registry = args.head_tree / GUARDS_REGISTRY if args.head_tree is not None else None
    head_registry = (registry.read_text(encoding="utf-8", errors="replace")
                     if GUARDS_REGISTRY in files and registry is not None and registry.is_file() else None)
    control = check_control(pr, files, storage, head_registry)
    head_format = check_head_format(pr, files, args.head_tree, now)
    merge_base = args.merge_base.read_text(encoding="utf-8").strip() if args.merge_base else None
    evidence = None if args.comments is None or args.reviews is None else (
        review_evidence(args.comments), review_evidence(args.reviews))
    series, series_notes = (patch_series(args.patch_series.read_text(encoding="utf-8"))
                            if args.patch_series is not None and args.patch_series.is_file() else ({}, []))
    try:
        level = check_body(pr, files, evidence, merge_base, series)
    except PolicyError as error:
        raise PolicyError("; ".join([str(error)] + series_notes)) from error
    print(json.dumps(dict(result, level=level, storageFormatChange=storage, oneOffPullRequests=one_off,
                          controlFiles=control, storageGuardOfTarget=head_format,
                          releaseOfMain=pr[ON_MAIN]), sort_keys=True))


if __name__ == "__main__":
    try:
        main()
    except PolicyError as error:
        report_failure(error)
