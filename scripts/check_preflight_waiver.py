# SPDX-License-Identifier: Apache-2.0
"""Validate a PR's local gate waiver in GitHub's rendering of the event body (#1575).

The trusted metadata workflow reads the full PR representation from the GitHub API. Match the
number and raw body to the triggering event before using its HTML. The record describes the
owner's decision in chat; a metadata check cannot establish that the owner made it.
"""
import argparse
from datetime import datetime, timezone
from html.parser import HTMLParser
import json
from pathlib import Path
import re

from check_storage_format import CLOCK_SKEW, parse_utc
from pr_policy import approval_record, report_failure, require


WAIVER_CLAIM = re.compile(
    r"\b(?:one[- ]time\s+)?exception\s+for\s+this\s+session\b"
    r"|\b(?:under|by|per)\s+(?:(?:this|the|owner['’]s)\s+)*session(?:['’]s)?\s+exception\b"
    r"|\bsession\s+exception\s*:"
    r"|\b(?:uses?|used|under|per)\s+(?:the\s+)?rebase[- ]validation\s+exception\b"
    r"|\b(?:preflight|gates?)\s+(?:exception|waiver)\s*:(?!\s*(?:none\b|n/a\b))"
    r"|\b(?:standing|blanket|session(?:[- ]wide)?|one[- ]time)\s+(?:gate|preflight)\s+(?:exception|waiver)\b"
    r"|\b(?:preflight|gates?)\b[^.!?]{0,90}\b(?:under|per|using)\b[^.!?]{0,60}\b(?:exception|waiver)\b"
    r"|\bwaiv(?:e|ed|ing)\s+(?:the\s+)?(?:local\s+)?(?:scripts/)?(?:preflight|gate)\b"
    r"|\bpreflight(?:\s+--check)?\s+(?:(?:was|is)\s+)?waived\b"
    r"|\b(?:skipped|omitted)\s+(?:the\s+)?(?:local\s+)?(?:scripts/)?preflight(?:\s+--check)?"
    r"\s+(?:per|under|by)\s+(?:agreement|(?:the\s+)?owner['’]s\s+(?:explicit\s+)?(?:request|instruction|approval))\b"
    r"|\bpreflight(?:\s+--check)?\s+(?:(?:was|is)\s+)?(?:skipped|omitted)\s+for\s+this\s+session\b"
    r"|\bleft\s+to\s+CI[, ]+\s*by\s+the\s+owner.s\s+instruction\b",
    re.IGNORECASE,
)


# A negation immediately governing the matched phrase is not a claim of a waiver.
NEGATED_WAIVER = re.compile(
    r"\b(?:no|not|never|without|\w+n['’]t)(?:\s+(?:a|an|the|any|local|actually|explicitly|ever))*\s*$",
    re.IGNORECASE,
)


class RenderedBody(HTMLParser):
    """Visible text by HTML block, retaining headings, inline code and line breaks. Skip code examples."""

    boundaries = frozenset(
        "address article aside blockquote dd details div dl dt figcaption h1 h2 h3 h4 h5 h6 hr li ol p "
        "pre section summary table tbody td th thead tr ul".split()
    )

    def __init__(self):
        super().__init__()
        self.blocks = []
        self.parts = []
        self.tag = ""
        self.pre_depth = 0

    def flush(self):
        text = "".join(self.parts).strip()
        if text or self.tag in ("h1", "h2"):
            self.blocks.append((self.tag, text))
        self.parts.clear()
        self.tag = ""

    def handle_starttag(self, tag, attrs):
        if tag == "pre":
            self.flush()
            self.pre_depth += 1
        elif not self.pre_depth:
            if tag == "br":
                self.parts.append("\n")
            elif tag in self.boundaries:
                self.flush()
                self.tag = tag

    def handle_endtag(self, tag):
        if tag == "pre" and self.pre_depth:
            self.pre_depth -= 1
        elif not self.pre_depth and tag in self.boundaries:
            self.flush()

    def handle_data(self, data):
        if not self.pre_depth:
            self.parts.append(data)


def check_waiver(number, html):
    document = RenderedBody()
    document.feed(html)
    document.close()
    document.flush()
    blocks = document.blocks
    headings = [i for i, (tag, text) in enumerate(blocks)
                if tag == "h2" and text.lower().split() == ["preflight", "waiver"]]
    require(len(headings) <= 1, "Preflight waiver: use a single record for this PR")
    if not headings:
        for _, text in blocks:
            prose = " ".join(text.split())
            for match in WAIVER_CLAIM.finditer(prose):
                require(NEGATED_WAIVER.search(prose[max(0, match.start() - 80):match.start()]),
                        'a gate exception needs the PR-specific owner record under "## Preflight waiver"')
        return
    lines = []
    for tag, text in blocks[headings[0] + 1:]:
        if tag in ("h1", "h2"):
            break
        lines.append(text)
    record = "\n".join(lines)
    scopes = re.findall(r"(?im)^[ \t]*Scope:[ \t]*([^\n]*)$", record)
    require(scopes == [f"PR #{number}"], "Preflight waiver: Scope must name this PR only")
    fields = approval_record(record)
    require(fields.get("question") and fields.get("decision"),
            "Preflight waiver: record the requested gate and the owner's decision")
    asked, decided = parse_utc(fields.get("asked_at")), parse_utc(fields.get("decided_at"))
    require(asked and decided and asked < decided <= datetime.now(timezone.utc) + CLOCK_SKEW,
            "Preflight waiver: record Asked at and Decided at in UTC, in order")


def validate(pr, snapshot):
    require(isinstance(snapshot, dict) and type(pr.get("number")) is int
            and pr["number"] == snapshot.get("number") and "body" in pr and "body" in snapshot
            and (pr["body"] or "") == (snapshot["body"] or ""),
            "rendered PR body differs from the triggering event; use the check for the current edit")
    html = snapshot.get("body_html")
    require("body_html" in snapshot and (isinstance(html, str) or (html is None and not pr["body"])),
            "GitHub did not supply the rendered PR body")
    check_waiver(pr["number"], html or "")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("event", type=Path)
    parser.add_argument("snapshot", type=Path)
    args = parser.parse_args()
    try:
        validate(json.loads(args.event.read_text())["pull_request"], json.loads(args.snapshot.read_text()))
    except (OSError, KeyError, ValueError) as error:
        report_failure(f"preflight waiver: {error}")
