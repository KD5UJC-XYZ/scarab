#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""The areas of the changelog pages, and which one each section of a changelog entry goes to.

A section is one `### Added|Changed|Fixed|Removed (<topic>)` heading with its whole body. `release/changelog-areas.json`,
the register, places it (docs/design/releases.md#full-changelog-pages-and-release-notes):

- `rules`: in order, a pattern of words and its area. They are tried on the topic's subject, which is what stands before
  its first `:`, `,` or `;`, and then on the whole topic; the first that matches decides. Issue numbers are not part of a
  topic, and case does not count.
- `topics`: the area of a topic, as a whole, that the rules would place wrongly or not at all.
- `sections`: the area of a fragment's section that has no topic, by file and heading.
- `legacy`: the area of each section that `CHANGELOG.md` had under Unreleased before there were fragments, by its hash,
  and its category where its heading names none.

    python3 scripts/changelog_areas.py              # the guard: every section of the tree has an area
    python3 scripts/changelog_areas.py --list AREA  # what goes there

A new fragment never needs an entry: a topic that begins with the name of its area, as `ledger: ...`, is always placed.
"""
from __future__ import annotations

import argparse
from dataclasses import dataclass
import hashlib
import json
from pathlib import Path
import posixpath
import re
import sys

ROOT = Path(__file__).resolve().parents[1]
REGISTER = "release/changelog-areas.json"
CATEGORIES = ("Added", "Changed", "Fixed", "Removed")
AREAS = {"ledger": "Ledger", "plutus": "Plutus", "consensus": "Consensus", "network": "Network", "storage": "Storage",
         "node": "Node", "forging": "Forging", "leios": "Leios", "tooling": "Tooling"}
HEADING = re.compile(rf"### ({'|'.join(CATEGORIES)})(?: \((.*)\))?")
ISSUES = re.compile(r"(?:^|[,;]|\band\b)?\s*(?:\bissues? )?#\d+")
# Code, or what stands before a link's target (inline, with or without a title, or the definition of a reference) and it.
DEFINITION = r"""^ {0,3}\[(?!\^)[^\]\n]+\]:[ \t]*(?:\n[ \t]*)?<?(?=[^\s>]+>?[ \t]*(?:$|["'(]))"""
LINK = re.compile(rf"(`+)(?:.+?)\1|(\]\(\s*<?|{DEFINITION})([^)\s>]+)", re.DOTALL | re.MULTILINE)
FENCE = re.compile(r"\s*(`{3,}|~{3,})(.*)")
ELSEWHERE = re.compile(r"[a-zA-Z][a-zA-Z0-9+.-]*:|#|/")


class AreaError(ValueError):
    """A section without an area, or a register that cannot be used."""


def digest(value: str) -> str:
    return hashlib.sha256(value.encode()).hexdigest()


@dataclass(frozen=True)
class Section:
    path: str
    text: str  # from its heading to its last line, without newlines around it

    @property
    def heading(self) -> str:
        return self.text.split("\n", 1)[0]

    @property
    def topic(self) -> str:
        """What the heading says of its subject, without issue numbers, in lower case; empty for none."""
        match = HEADING.fullmatch(self.heading)
        return ISSUES.sub("", match[2] or "").strip(" ,;:").lower() if match else ""


@dataclass(frozen=True)
class Placed:
    section: Section
    area: str
    category: str


def fence_after(fence: str | None, line: str) -> str | None:
    """The code block's opening mark that is open after `line`, `fence` being the one before it. A block ends at a line of
    the same mark, as long or longer, with nothing after it."""
    match = FENCE.match(line)
    if match is None:
        return fence
    mark, rest = match.groups()
    if fence is None:
        return None if mark[0] == "`" and "`" in rest else mark
    return None if mark[0] == fence[0] and len(mark) >= len(fence) and not rest.strip() else fence


def fenced(lines: list[str]):
    """Each line, and whether it stands in a code block or delimits one."""
    fence = None
    for line in lines:
        before, fence = fence, fence_after(fence, line)
        yield line, before is not None or fence is not None


def unique(pairs):
    if len(dict(pairs)) != len(pairs):
        raise AreaError(f"{REGISTER}: the same key twice")
    return dict(pairs)


def sections(path: str, text: str) -> list[Section]:
    """The sections of a fragment or of the legacy text, which begins with a heading. Nothing is left out."""
    parts: list[list[str]] = []
    for line, code in fenced(text.strip("\n").split("\n")):
        if line.startswith("### ") and not code:
            parts.append([])
        if not parts:
            raise AreaError(f"{path}: text before its first heading")
        parts[-1].append(line)
    return [Section(path, "\n".join(part).strip("\n")) for part in parts]


class Register:
    def __init__(self, data: bytes):
        try:
            value = json.loads(data, object_pairs_hook=unique)
            if set(value) != {"_comment", "rules", "topics", "sections", "legacy"}:
                raise AreaError(f"{REGISTER}: unexpected fields")
            self.rules = [(re.compile(rule["words"]), rule["area"]) for rule in value["rules"]]
            self.topics = dict(value["topics"])
            self.sections = {(row["path"], row["heading"]): row["area"] for row in value["sections"]}
            self.legacy = {row["sha256"]: row for row in value["legacy"]}
        except (KeyError, TypeError, json.JSONDecodeError, re.error) as error:
            raise AreaError(f"{REGISTER}: {error}") from error
        named = [area for _, area in self.rules] + list(self.topics.values()) + list(self.sections.values())
        unknown = {*named, *(row["area"] for row in self.legacy.values())} - AREAS.keys()
        if unknown or any(row.get("category", "Added") not in CATEGORIES for row in self.legacy.values()):
            raise AreaError(f"{REGISTER}: unknown area or category {sorted(unknown)}")

    def topic(self, topic: str) -> str | None:
        if topic in self.topics:
            return self.topics[topic]
        for part in filter(None, (re.split(r"[:,;]", topic)[0].strip(), topic)):
            for words, area in self.rules:
                if words.search(part):
                    return area
        return None

    def place(self, section: Section, legacy: bool = False) -> Placed:
        named = HEADING.fullmatch(section.heading)
        category = named and named[1]
        if legacy:
            row = self.legacy.get(digest(section.text))
            if row is None or (category or row.get("category")) is None:
                raise AreaError(f"{section.path}: `{section.heading}` is not among the `legacy` sections of {REGISTER}")
            return Placed(section, row["area"], category or row["category"])
        if category is None:
            raise AreaError(f"{section.path}: `{section.heading}` names no category")
        area = self.topic(section.topic) if section.topic else self.sections.get((section.path, section.heading))
        if area is None:
            raise AreaError(f"{section.path}: no area for `{section.heading}`: " + (
                f"begin its topic with the area, as `ledger: ...` (the areas: {', '.join(AREAS)}), or add the topic to "
                if section.topic else "say its topic, as `### Fixed (mempool, #12)`; an older one is listed in ") + REGISTER)
        return Placed(section, area, category)


def rebased(text: str, path: str, directory: str, exists) -> str:
    """The text of `path` with its relative links written from `directory`; code is left alone."""
    def link(match: re.Match) -> str:
        if match[1] or ELSEWHERE.match(match[3]):
            return match[0]
        target, mark, anchor = match[3].partition("#")
        target = posixpath.normpath(posixpath.join(posixpath.dirname(path), target))
        if not exists(target):
            raise AreaError(f"{path}: a link to {target}, which does not exist")
        return match[2] + posixpath.relpath(target, directory) + mark + anchor
    out, prose = [], []
    for line, code in [*fenced(text.split("\n")), ("", True)]:
        if code:
            if prose:
                out.extend(LINK.sub(link, "\n".join(prose)).split("\n"))
                prose = []
            out.append(line)
        else:
            prose.append(line)
    return "\n".join(out[:-1])


def counts(placed: list[Placed]) -> str:
    number = {category: sum(row.category == category for row in placed) for category in CATEGORIES}
    return ", ".join(f"{count} {category.lower()}" for category, count in number.items() if count)


def directory(version: str) -> str:
    return f"docs/changelog/{version}"


def render(version: str, release_date: str, placed: list[Placed], exists, join) -> dict[str, str]:
    """The pages of a release by path, `join` making one text of several sections. Each section is on exactly one."""
    base = directory(version)
    pages, rows = {}, []
    for area, title in AREAS.items():
        here = [row for row in placed if row.area == area]
        if not here:
            continue
        parts = [f"# {title}: changes in {version}\n"]
        for category in CATEGORIES:
            texts = [rebased(row.section.text, row.section.path, base, exists) for row in here if row.category == category]
            if texts:
                parts.append(f"## {category}\n\n{join(texts)}")
        pages[f"{base}/{area}.md"] = "\n".join(parts)
        rows.append(f"| [{title}]({area}.md) | " + " | ".join(
            str(sum(row.category == category for row in here)) for category in CATEGORIES) + " |\n")
    if sum(page.count("\n### ") for page in pages.values()) < len(placed):
        raise AreaError("a section was lost while the pages were rendered")
    pages[f"{base}/README.md"] = (f"# Changelog of {version}\n\n{release_date}. The number of entries by area:\n\n"
                                  f"| Area | {' | '.join(CATEGORIES)} |\n|---|{'---|' * len(CATEGORIES)}\n" + "".join(rows))
    return pages


def index(version: str, release_date: str, placed: list[Placed]) -> str:
    """The section of a stable release in CHANGELOG.md."""
    lines = [f"- [{title}]({directory(version)}/{area}.md): {counts(here)}\n" for area, title in AREAS.items()
             if (here := [row for row in placed if row.area == area])]
    return f"## [{version}] - {release_date}\n\n[All changes by area]({directory(version)}/README.md):\n\n" + "".join(lines)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--root", type=Path, default=ROOT)
    parser.add_argument("--list", choices=AREAS)
    args = parser.parse_args()
    from release_fragments import eligible, split_changelog
    try:
        register = Register((args.root / REGISTER).read_bytes())
        _, legacy, _ = split_changelog((args.root / "CHANGELOG.md").read_bytes())
        rows = [(section, True) for section in (sections("CHANGELOG.md", legacy) if legacy else [])]
        for path in sorted((args.root / "changes").glob("*.md")):
            if eligible(f"changes/{path.name}"):
                rows += [(section, False) for section in sections(f"changes/{path.name}", path.read_text(encoding="utf-8"))]
    except ValueError as error:
        print(f"changelog areas: {error}", file=sys.stderr)
        return 1
    placed, problems = [], []
    for section, old in rows:
        try:
            placed.append(register.place(section, old))
        except AreaError as error:
            problems.append(str(error))
    for problem in problems:
        print(f"changelog areas: {problem}", file=sys.stderr)
    if args.list:
        for row in placed:
            if row.area == args.list:
                print(f"{row.section.path}: {row.section.heading}")
    else:
        print(f"changelog areas: {len(placed)} sections placed, {len(problems)} not; "
              + ", ".join(f"{area} {sum(row.area == area for row in placed)}" for area in AREAS))
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())
