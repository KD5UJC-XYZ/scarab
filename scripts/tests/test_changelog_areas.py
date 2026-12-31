# SPDX-License-Identifier: Apache-2.0
import json
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import changelog_areas as areas
import release_fragments as fragments
import release_notes as notes

ROOT = Path(__file__).resolve().parents[2]


def join(texts):
    return "\n\n".join(texts) + "\n"


def register(**fields):
    return areas.Register(json.dumps({"_comment": "", "rules": [], "topics": {}, "sections": [], "legacy": [], **fields}).encode())


class RegisterTests(unittest.TestCase):
    def test_the_subject_decides_before_the_whole_topic_and_a_listed_topic_before_both(self):
        found = register(rules=[{"words": "network", "area": "network"}, {"words": "ledger", "area": "ledger"}],
                         topics={"ledger tools": "tooling"})
        for heading, area in (("### Fixed (Ledger: what the network sends, #1, #2)", "ledger"), ("### Added (x, network)", "network"),
                              ("### Added (ledger tools, issue #3)", "tooling")):
            self.assertEqual(found.place(areas.Section("changes/a.md", heading + "\n\n- x")).area, area)
        for heading, message in (("### Fixed (#1)", "say its topic"), ("### Fixed (x)", "begin its topic"), ("### Notes", "no category")):
            with self.assertRaisesRegex(areas.AreaError, message):
                found.place(areas.Section("changes/a.md", heading + "\n\n- x"))

    def test_a_register_with_an_unknown_area_or_field_is_refused(self):
        for fields in ({"topics": {"x": "nowhere"}}, {"rules": [{"words": "(", "area": "node"}]}, {"more": []},
                       {"legacy": [{"sha256": "0", "area": "node", "category": "Other"}]}):
            with self.assertRaises(areas.AreaError):
                register(**fields)

    def test_headings_in_code_begin_no_section(self):
        text = "### Fixed (a)\n\n- x\n\n```md\n### Added (b)\n```\n\n### Added (c)\n\n- y"
        self.assertEqual([row.heading for row in areas.sections("changes/a.md", text)], ["### Fixed (a)", "### Added (c)"])
        longer = "### Fixed (a)\n\n- x\n\n````md\n```md\n### Added (b)\n```\n### Added (d)\n````\n\n### Added (c)\n\n- y"
        self.assertEqual([row.heading for row in areas.sections("changes/a.md", longer)], ["### Fixed (a)", "### Added (c)"])

    def test_the_name_of_an_area_begins_a_topic_that_is_always_placed(self):
        found = areas.Register((ROOT / areas.REGISTER).read_bytes())
        for area in areas.AREAS:
            self.assertEqual(found.topic(f"{area}: something no rule knows"), area)

    def test_a_topic_listed_twice_is_refused(self):
        with self.assertRaisesRegex(areas.AreaError, "twice"):
            areas.Register(b'{"_comment": "", "rules": [], "topics": {"x": "node", "x": "ledger"}, "sections": [], "legacy": []}')


class CorpusTests(unittest.TestCase):
    """Every section of the real tree stands whole on exactly one page."""
    def test_nothing_of_the_corpus_is_lost_or_repeated(self):
        found = areas.Register((ROOT / areas.REGISTER).read_bytes())
        _, legacy, _ = fragments.split_changelog((ROOT / "CHANGELOG.md").read_bytes())
        placed = [found.place(row, True) for row in (areas.sections("CHANGELOG.md", legacy) if legacy else [])]
        for path in (ROOT / "changes").glob("*.md"):
            if fragments.eligible("changes/" + path.name):
                text = path.read_text()
                rows = areas.sections("changes/" + path.name, text)
                self.assertEqual("".join(join([row.text for row in rows]).split()), "".join(text.split()), path.name)
                placed += [found.place(row) for row in rows]
        exists = lambda target: (ROOT / target).exists()
        pages = areas.render("9.9.9", "2026-12-31", placed, exists, join)
        lines = []
        for path, page in pages.items():
            if not path.endswith("README.md"):
                lines += [line for line in page.split("\n") if line and not line.startswith(("# ", "## "))]
        base = areas.directory("9.9.9")
        expected = [line for row in placed for line in areas.rebased(row.section.text, row.section.path, base, exists).split("\n")
                    if line and not line.startswith(("# ", "## "))]
        self.assertEqual(sorted(lines), sorted(expected))


class LinkTests(unittest.TestCase):
    def test_only_relative_links_outside_code_are_rewritten(self):
        text = ("[a](docs/a.md#x) [b](https://b.example/docs) `[c](docs/c.md)` [d](#d)\n```\n[e](docs/e.md)\n```\n[f\ng](docs) "
                "![h](docs/h.png) [i](docs/i.md \"I\")\n\n[j]: docs/j.md\n[k]: <docs/k.md> 'K'")
        seen = []
        out = areas.rebased(text, "CHANGELOG.md", "docs/changelog/1.0.0", lambda target: seen.append(target) or True)
        self.assertEqual(out, text.replace("(docs/a.md#x)", "(../../a.md#x)").replace("g](docs)", "g](../..)").replace(
            "(docs/h.png)", "(../../h.png)").replace("(docs/i.md", "(../../i.md").replace(": docs/j", ": ../../j").replace("<docs", "<../.."))
        self.assertEqual(seen, ["docs/a.md", "docs", "docs/h.png", "docs/i.md", "docs/j.md", "docs/k.md"])
        self.assertEqual(areas.rebased("[a]:\n  docs/a.md", "CHANGELOG.md", "docs/changelog/1.0.0", lambda _: True), "[a]:\n  ../../a.md")
        for prose in ("\n  1. One.", "  follow the steps.", " " * 200_000):
            wrapped = f"- See\n  [the guide]:\n{prose}\n\n[the guide]: https://b.example/docs"
            self.assertEqual(areas.rebased(wrapped, "CHANGELOG.md", "docs/changelog/1.0.0", lambda _: False), wrapped)
        with self.assertRaisesRegex(areas.AreaError, "does not exist"):
            areas.rebased("[a](gone.md)", "CHANGELOG.md", "docs/changelog/1.0.0", lambda _: False)


class NotesTests(unittest.TestCase):
    def notes(self, body="Highlights.", last=None):
        return f"{body}\n\n{last or notes.closing('0.3.0')}\n".encode()

    def test_the_delivery_stands_before_the_closing_link(self):
        self.assertEqual(notes.with_delivery(self.notes(), "0.3.0", "\nImage: x\n"),
                         f"Highlights.\n\nImage: x\n\n{notes.closing('0.3.0')}\n")

    def test_what_is_refused(self):
        for data, message in ((None, "missing"), (self.notes(last=notes.closing("0.2.0")), "last line"), (self.notes(body=""), "last line"),
                              (self.notes(body="<!-- SPDX-License-Identifier: Apache-2.0 -->"), "last line"),
                              (self.notes(body="[a]: docs/a.md"), "relative"),
                              (self.notes(body="x" * notes.MAX_BYTES), "longer"), (self.notes(body="[a](docs/a.md)"), "relative"),
                              (self.notes(body="<!-- scarab-publication-v1:{} -->"), "HTML comments")):
            with self.subTest(message), self.assertRaisesRegex(notes.NotesError, message):
                notes.validate(data, "0.3.0")


if __name__ == "__main__":
    unittest.main()
