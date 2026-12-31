# SPDX-License-Identifier: Apache-2.0
import fcntl
import importlib.util
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
SPEC = importlib.util.spec_from_file_location("release_fragments", Path(__file__).resolve().parents[1] / "release_fragments.py")
r = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(r)

LEGACY = "### Added (legacy)\n\n- Original legacy text.\n"
HISTORY = "## [0.1.0] - 2026-10-11\n\n### Added\n\n- Earlier history.\n"
REGISTER = json.dumps({"_comment": "", "rules": [{"words": "^ledger|issue", "area": "ledger"}, {"words": "topic|last", "area": "node"}],
                       "topics": {}, "sections": [], "legacy": [
                           {"sha256": r.areas.digest(LEGACY.strip()), "heading": "### Added (legacy)", "area": "tooling"}]})
CHANGELOG = "# Changelog\n\n## [Unreleased]\n\nFragments supply new entries.\n\n" + LEGACY + "\n" + HISTORY


class ReleaseFragmentsTests(unittest.TestCase):
    def setUp(self):
        self.scratch = tempfile.TemporaryDirectory()
        self.addCleanup(self.scratch.cleanup)
        self.repo = Path(self.scratch.name) / "repo"
        self.repo.mkdir()
        self.git("init", "-q")
        self.git("config", "user.name", "Fixture")
        self.git("config", "user.email", "fixture@example.invalid")
        (self.repo / "changes").mkdir()
        (self.repo / "changes/README.md").write_text("Retain the README.\n")
        (self.repo / "CHANGELOG.md").write_text(CHANGELOG)
        (self.repo / "release").mkdir()
        (self.repo / "release/changelog-areas.json").write_text(REGISTER)
        self.base = self.save()
        self.write("10-two.md", "### Fixed (same issue, #10)\n\n- Second heading.\n\n### Changed (topic)\n\n- More.\n")
        self.write("2-one.md", "### Added (ledger, #2)\n\n- First.\n")
        self.write("10-one.md", "### Fixed (same issue, #10)\n\n- Distinct entry.\n")
        self.write("z-last.md", "### Removed (last)\n\n- Last.\n")
        self.source = self.save()

    def git(self, *args):
        return subprocess.check_output(["git", "-C", str(self.repo), *args], stderr=subprocess.DEVNULL).decode().strip()

    def save(self):
        self.git("add", ".")
        self.git("commit", "-qm", "fixture")
        return self.git("rev-parse", "HEAD")

    def write(self, name, body):
        (self.repo / "changes" / name).write_text(body)

    def build(self, **kw):
        return r.build(self.repo, self.source, self.base, kw.pop("release_version", "0.2.0"), "2026-10-21", **kw)

    def prepare(self, version="0.2.0", selected=None):
        out = Path(self.scratch.name) / (version + "-preview")
        r.prepare(self.repo, out, source=self.source, baseline=self.base, release_version=version,
                  release_date="2026-10-21", selected=selected)
        return out / "plan.json"

    def receipt(self, version="0.2.0"):
        return f".release/changelog/{version}.json"

    @staticmethod
    def page(pages, area, version="0.2.0"):
        return pages[f"docs/changelog/{version}/{area}.md"].decode()

    def test_deterministic_numeric_issue_path_order_and_duplicate_topics(self):
        plan, pages, changelog = self.build()
        self.assertEqual(plan["selected"], ["changes/2-one.md", "changes/10-one.md", "changes/10-two.md", "changes/z-last.md"])
        self.assertEqual(self.build(), (plan, pages, changelog))
        self.assertEqual(self.page(pages, "ledger"),
                         "# Ledger: changes in 0.2.0\n\n## Added\n\n### Added (ledger, #2)\n\n- First.\n\n## Fixed\n\n"
                         "### Fixed (same issue, #10)\n\n- Distinct entry.\n\n### Fixed (same issue, #10)\n\n- Second heading.\n")
        self.assertEqual(self.page(pages, "node"),
                         "# Node: changes in 0.2.0\n\n## Changed\n\n### Changed (topic)\n\n- More.\n\n## Removed\n\n"
                         "### Removed (last)\n\n- Last.\n")
        self.assertIn(LEGACY.strip(), self.page(pages, "tooling"))
        self.assertIn("| [Ledger](ledger.md) | 1 | 0 | 2 | 0 |\n", self.page(pages, "README"))
        self.assertEqual(set(pages), {f"docs/changelog/0.2.0/{name}.md" for name in ("README", "ledger", "node", "tooling")})
        self.assertIn(b"## [0.2.0] - 2026-10-21\n\n[All changes by area](docs/changelog/0.2.0/README.md):\n\n"
                      b"- [Ledger](docs/changelog/0.2.0/ledger.md): 1 added, 2 fixed\n", changelog)
        self.assertNotIn(b"legacy", changelog)
        self.assertEqual([row["area"] for row in plan["sections"]], ["tooling", "ledger", "ledger", "ledger", "node", "node"])
        self.assertTrue(changelog.endswith(HISTORY.encode()))

    def test_public_scriv_adapter_preserves_actual_corpus_bytes_and_order(self):
        project = Path(__file__).resolve().parents[2]
        paths = sorted((p for p in (project / "changes").glob("*.md") if p.name != "README.md"), key=lambda p: r.order("changes/" + p.name))
        blocks = [p.read_text().strip("\n") for p in paths]
        if blocks:  # a stable release's proposal has consumed them
            self.assertEqual(r.collect(blocks), "\n\n".join(blocks) + "\n")
        self.assertEqual(r.collect(["### Fixed\n\n<!-- retain -->\n\n- x  \n\n```md\n### code heading\n```"]),
                         "### Fixed\n\n<!-- retain -->\n\n- x  \n\n```md\n### code heading\n```\n")

    def test_all_committed_working_corpus_fragments_obey_structure(self):
        project = Path(__file__).resolve().parents[2]
        for path in (project / "changes").glob("*.md"):
            if path.name != "README.md":
                r.validate_fragment(path.read_bytes(), str(path))

    def test_template_exclusion_is_explicit_not_a_substring_that_loses_real_entries(self):
        self.write("161-template-support.md", "### Added (ledger)\n\n- A real feature.\n")
        self.write("TEMPLATE.md", "Placeholder, not news.\n")
        self.write("news.template.md", "Placeholder, not news.\n")
        (self.repo / "changes/templates").mkdir()
        (self.repo / "changes/templates/example.md").write_text("Placeholder.\n")
        self.source = self.save()
        plan, _, _ = self.build()
        self.assertIn("changes/161-template-support.md", plan["selected"])
        self.assertFalse(any(path.endswith("TEMPLATE.md") or path.endswith(".template.md") or
                             "/templates/" in path for path in plan["selected"]))

    def test_preview_reads_immutable_git_not_dirty_or_untracked_files(self):
        before = self.build()
        self.write("2-one.md", "malformed working copy\n")
        self.write("new.md", "not selected\n")
        self.assertEqual(self.build(), before)

    def test_canonical_beta_zero_is_a_valid_proposal_but_leading_zero_is_refused(self):
        plan, pages, _ = self.build(release_version="0.2.0-beta.0")
        self.assertEqual(plan["channel"], "beta")
        self.assertIn("docs/changelog/0.2.0-beta.0/ledger.md", pages)
        with self.assertRaises(r.ReleaseError):
            self.build(release_version="0.2.0-beta.01")

    def test_every_prerelease_preview_retains_every_input_and_cannot_apply(self):
        originals = {p: p.read_bytes() for p in self.repo.rglob("*.md")}
        for suffix in ("alpha", "beta", "rc"):
            with self.subTest(suffix=suffix):
                plan = self.prepare(f"0.2.0-{suffix}.1")
                with self.assertRaisesRegex(r.ReleaseError, "prerelease"):
                    r.apply(self.repo, plan)
                self.assertEqual(originals, {p: p.read_bytes() for p in originals})
                self.assertFalse((self.repo / ".release").exists())

    def test_shared_version_contract_selects_all_four_channels(self):
        for suffix, channel in (("-alpha.0", "alpha"), ("-beta.0", "beta"),
                                ("-rc.0", "preprod"), ("", "prod")):
            with self.subTest(channel=channel):
                version = "0.2.0" + suffix
                plan, pages, _ = self.build(release_version=version)
                self.assertEqual(plan["channel"], channel)
                self.assertTrue(self.page(pages, "README", version).startswith(f"# Changelog of {version}\n"))

    def test_unknown_channel_suffixes_and_noncanonical_ordinals_are_refused(self):
        for suffix in ("-preprod.1", "-prod.1", "-Alpha.1", "-rc", "-alpha.01",
                       "-beta.01", "-rc.01", "-alpha.-1", "-rc.1+build"):
            with self.subTest(suffix=suffix):
                with self.assertRaises(r.ReleaseError):
                    self.build(release_version="0.2.0" + suffix)

    def test_existing_stable_and_beta_plan_hashes_remain_compatible(self):
        expected = {"0.2.0": "43cded94acd1f7dbca37551973e52ed92d458836c2f92ea240426121fbf5cc10",
                    "0.2.0-beta.1": "02ac4d7e99b74fab780470cd650926147054b687deae340738daa394b42fdc26"}
        for version, frozen_hash in expected.items():
            with self.subTest(version=version):
                plan, _, _ = self.build(release_version=version)
                receipt = dict(plan, state="pending-publication", planSha256=r.digest(r.json_bytes(plan)))
                r.validate_receipt(self.repo, receipt)
                # Commit timestamps vary across fixture runs; only those identities are normalized.
                plan.update(source="1" * 40, baseline="2" * 40, legacySource="1" * 40)
                for item in plan["inputs"]:
                    item["source"] = "1" * 40
                self.assertEqual(r.digest(r.json_bytes(plan)), frozen_hash)

    def test_explicit_selection_retains_deferred_and_newly_arrived_inputs(self):
        plan = self.prepare(selected=["changes/2-one.md"])
        self.write("3-new.md", "### Added\n\n- Concurrent arrival.\n")
        self.save()
        r.apply(self.repo, plan)
        self.assertFalse((self.repo / "changes/2-one.md").exists())
        for p in ("10-one.md", "10-two.md", "z-last.md", "3-new.md", "README.md"):
            self.assertTrue((self.repo / "changes" / p).exists())

    def test_apply_is_idempotent_and_receipt_is_only_pending(self):
        plan = self.prepare()
        r.apply(self.repo, plan)
        before = (self.repo / "CHANGELOG.md").read_bytes()
        self.assertIn("already prepared", r.apply(self.repo, plan))
        self.assertEqual(before, (self.repo / "CHANGELOG.md").read_bytes())
        receipt = r.load_json(self.repo / self.receipt())
        self.assertEqual(receipt["state"], "pending-publication")
        r.verify_applied(self.repo, receipt)

    def test_changed_missing_selected_and_changed_reviewed_output_fail_before_mutation(self):
        for change in ("modify", "delete", "page", "candidate"):
            with self.subTest(change=change):
                plan = self.prepare("0.2.1" if change == "modify" else "0.2.2" if change == "delete" else "0.2.3" if change == "page" else "0.2.4")
                selected = self.repo / "changes/2-one.md"
                original = selected.read_bytes()
                if change == "modify":
                    selected.write_text("changed")
                elif change == "delete":
                    selected.unlink()
                else:
                    (plan.parent / ("pages/ledger.md" if change == "page" else "CHANGELOG.md")).write_text("changed")
                with self.assertRaises(r.ReleaseError):
                    r.apply(self.repo, plan)
                self.assertEqual((self.repo / "CHANGELOG.md").read_text(), CHANGELOG)
                selected.write_bytes(original)

    def test_malformed_fragments_report_file_and_line(self):
        cases = ["plain paragraph", "### Unknown\n- text", "### Fixed\nno bullet", "### Fixed\n- x\n### Added", "### Fixed\n- x\n```", "### Fixed\r\n- x\r\n"]
        for body in cases:
            with self.subTest(body=body):
                with self.assertRaisesRegex(r.ReleaseError, "changes/bad.md:"):
                    r.validate_fragment(body.encode(), "changes/bad.md")

    def test_pending_stable_blocks_second_preparation_but_prereleases_recover_old_and_new(self):
        first = self.prepare()
        r.apply(self.repo, first)
        self.write("11-later.md", "### Fixed (ledger)\n\n- Later.\n")
        self.source = self.save()
        with self.assertRaisesRegex(r.ReleaseError, "pending"):
            self.build(release_version="0.2.1")
        for suffix in ("alpha", "beta", "rc"):
            with self.subTest(suffix=suffix):
                plan, pages, _ = self.build(release_version=f"0.2.1-{suffix}.1")
                self.assertEqual(len(plan["inputs"]), 5)
                text = b"".join(pages.values())
                self.assertEqual(text.count(b"Original legacy text"), 1)
                self.assertIn(b"Distinct entry", text)
                self.assertIn(b"Later.", text)

    def test_a_pending_release_keeps_its_areas_when_the_register_changes(self):
        r.apply(self.repo, self.prepare())
        register = json.loads((self.repo / r.areas.REGISTER).read_text())
        (self.repo / r.areas.REGISTER).write_text(json.dumps(dict(register, rules=[], topics={"new": "leios"}, sections=[], legacy=[])))
        self.write("11-later.md", "### Fixed (new)\n\n- Later.\n")
        self.source = self.save()
        _, pages, _ = self.build(release_version="0.2.1-rc.1")
        self.assertIn("Later.", pages["docs/changelog/0.2.1-rc.1/leios.md"].decode())
        self.assertIn("Distinct entry", pages["docs/changelog/0.2.1-rc.1/ledger.md"].decode())

    def test_a_page_made_after_the_preview_is_not_replaced(self):
        plan = self.prepare()
        draft = self.repo / "docs/changelog/0.2.0/ledger.md"
        draft.parent.mkdir(parents=True)
        draft.write_text("A draft.\n")
        with self.assertRaisesRegex(r.ReleaseError, "made since the selection"):
            r.apply(self.repo, plan)
        self.assertEqual(draft.read_text(), "A draft.\n")

    def test_stale_frozen_plan_cannot_bypass_another_pending_preparation(self):
        first, other = self.prepare(), self.prepare("0.2.1")
        r.apply(self.repo, first)
        with self.assertRaisesRegex(r.ReleaseError, "pending"):
            r.apply(self.repo, other)

    def test_restore_abandoned_preparation_retains_version_reservation(self):
        plan = self.prepare()
        r.apply(self.repo, plan)
        r.restore(self.repo, self.receipt(), self.base)
        self.assertEqual((self.repo / "CHANGELOG.md").read_text(), CHANGELOG)
        self.assertTrue((self.repo / "changes/2-one.md").is_file())
        self.source = self.save()
        with self.assertRaisesRegex(r.ReleaseError, "reserved"):
            self.build()
        self.build(release_version="0.2.1")

    def test_declared_published_baseline_preparation_cannot_be_abandoned(self):
        plan = self.prepare()
        r.apply(self.repo, plan)
        self.base = self.save()
        with self.assertRaisesRegex(r.ReleaseError, "published baseline"):
            r.restore(self.repo, self.receipt(), self.base)

    def test_restore_refuses_new_output_changes_or_reappeared_inputs(self):
        plan = self.prepare()
        r.apply(self.repo, plan)
        self.write("2-one.md", "new content")
        with self.assertRaisesRegex(r.ReleaseError, "reappeared"):
            r.restore(self.repo, self.receipt(), self.base)

    def test_receipt_metadata_tampering_is_not_a_publication_receipt(self):
        plan = self.prepare()
        r.apply(self.repo, plan)
        receipt = r.load_json(self.repo / self.receipt())
        receipt["inputs"] = []
        with self.assertRaisesRegex(r.ReleaseError, "frozen selection"):
            r.verify_applied(self.repo, receipt)

    def test_interrupted_multifile_transaction_rolls_forward_exactly(self):
        plan = self.prepare()
        real_atomic = r.atomic
        def interrupted(path, payload):
            if path.name == "ledger.md":
                raise OSError("simulated interruption")
            return real_atomic(path, payload)
        with patch.object(r, "atomic", side_effect=interrupted), self.assertRaises(OSError):
            r.apply(self.repo, plan)
        self.assertTrue(r.git_path(self.repo, "scarab-changelog-transaction.json").exists())
        r.recover(self.repo)
        self.assertIn("already prepared", r.apply(self.repo, plan))

    def test_recovery_refuses_unknown_changes_before_any_additional_write(self):
        operations = [r.operation(self.repo, "CHANGELOG.md", b"new"), r.operation(self.repo, "changes/2-one.md", None),
                      r.operation(self.repo, self.receipt(), b"receipt")]
        journal = {"schemaVersion": 1, "sourceHead": self.git("rev-parse", "HEAD"), "operations": operations}
        path = r.git_path(self.repo, "scarab-changelog-transaction.json")
        r.atomic(path, r.json_bytes(journal))
        self.write("2-one.md", "concurrent edit")
        with self.assertRaisesRegex(r.ReleaseError, "changed"):
            r.recover(self.repo)
        self.assertEqual((self.repo / "CHANGELOG.md").read_text(), CHANGELOG)

    def test_concurrent_preparation_lock_is_exclusive(self):
        with r.git_path(self.repo, "scarab-changelog.lock").open("a") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            with self.assertRaisesRegex(r.ReleaseError, "another"):
                r.apply(self.repo, self.prepare())

    def test_symlink_fragment_and_output_refused(self):
        target = self.repo / "changes/2-one.md"
        target.unlink()
        target.symlink_to(self.repo / "CHANGELOG.md")
        self.source = self.save()
        with self.assertRaisesRegex(r.ReleaseError, "regular tracked"):
            self.build()

    def test_verified_baseline_advance_allows_next_release_and_excludes_consumed_identity(self):
        plan = self.prepare()
        r.apply(self.repo, plan)
        published = self.save()
        old_input = r.blob(self.repo, self.source, "changes/2-one.md")
        self.write("2-one.md", old_input.decode())
        self.write("20-next.md", "### Added (ledger)\n\n- Next release.\n")
        self.source = self.save()
        self.base = published
        next_plan, pages, changelog = self.build(release_version="0.2.1")
        text = b"".join(pages.values())
        self.assertEqual(next_plan["selected"], ["changes/20-next.md"])
        self.assertNotIn(b"Distinct entry", text)
        self.assertNotIn(b"Original legacy text", text)
        self.assertEqual(changelog.count(b"## [0.2.0]"), 1)
        second = self.prepare("0.2.1")
        r.apply(self.repo, second)
        self.assertTrue((self.repo / "changes/2-one.md").exists())
        self.assertEqual((self.repo / "docs/changelog/0.2.0/tooling.md").read_bytes().count(b"Original legacy text"), 1)

    def test_baseline_membership_requires_identical_receipt_bytes(self):
        plan = self.prepare()
        r.apply(self.repo, plan)
        self.base = self.save()
        receipt_path = self.repo / self.receipt()
        data = r.load_json(receipt_path)
        data["changelogSha256"] = "f" * 64
        receipt_path.write_bytes(r.json_bytes(data))
        self.source = self.save()
        with self.assertRaisesRegex(r.ReleaseError, "frozen selection|receipt changed"):
            self.build(release_version="0.2.1")

    def test_new_pending_attempt_after_published_baseline_still_blocks(self):
        first = self.prepare()
        r.apply(self.repo, first)
        self.base = self.save()
        self.write("20-next.md", "### Fixed (ledger)\n\n- Next release.\n")
        self.source = self.save()
        second = self.prepare("0.2.1")
        r.apply(self.repo, second)
        self.source = self.save()
        with self.assertRaisesRegex(r.ReleaseError, "pending"):
            self.build(release_version="0.2.2")

    def test_recovery_rejects_other_paths_duplicate_paths_schema_and_moved_head(self):
        original = r.operation(self.repo, "CHANGELOG.md", b"changed")
        receipt = r.operation(self.repo, ".release/changelog/0.2.0.json", b"receipt")
        for operations, message in (([original, original], "duplicate"), ([dict(original, path="build.sbt")], "output path"),
                                    ([dict(original, path=".git/config")], "output path"), ([dict(original, extra=True)], "operation"),
                                    ([dict(original, path="docs/changelog/0.1.0/node.md")], "output path"),
                                    ([dict(receipt, path=".release/changelog/0.1.0.json")], "one release")):
            journal = {"schemaVersion": 1, "sourceHead": self.source, "operations": [*operations, receipt]}
            with self.subTest(message), self.assertRaisesRegex(r.ReleaseError, message):
                r.finish(self.repo, journal)
            self.assertEqual((self.repo / "CHANGELOG.md").read_text(), CHANGELOG)
        self.write("99.md", "### Fixed\n\n- Head moves.\n")
        self.save()
        with self.assertRaisesRegex(r.ReleaseError, "HEAD changed"):
            r.finish(self.repo, {"schemaVersion": 1, "sourceHead": self.source, "operations": [original]})

    def test_multiple_releases_validate_each_immutable_receipt_once_without_recursive_replay(self):
        count = 6
        for number in range(count):
            version = f"0.2.{number}"
            if number:
                self.write(f"50-release-{number}.md", f"### Fixed (ledger)\n\n- Release {number}.\n")
                self.source = self.save()
            plan = self.prepare(version)
            r.apply(self.repo, plan)
            self.base = self.save()
        context = r.History(self.repo)
        context.prime(self.base, self.base)
        self.assertEqual(context.validations, count)
        for _, receipt in context.records(self.base):
            r.validate_receipt(self.repo, receipt, context)
        self.assertEqual(context.validations, count, "memoized immutable receipts must not replay history")
        self.assertTrue(all(source in context.done for source in context.nodes))

    def test_a_published_page_may_not_change(self):
        r.apply(self.repo, self.prepare())
        self.base = self.save()
        (self.repo / "docs/changelog/0.2.0/node.md").write_text("changed")
        self.write("20-next.md", "### Fixed (ledger)\n\n- Next release.\n")
        self.source = self.save()
        with self.assertRaisesRegex(r.ReleaseError, "page changed"):
            self.build(release_version="0.2.1")

    def test_a_topic_without_an_area_and_a_version_with_pages_are_refused(self):
        self.write("30-new.md", "### Fixed (nowhere, #30)\n\n- x\n")
        self.source = self.save()
        with self.assertRaisesRegex(ValueError, "no area for `### Fixed .nowhere, #30.`.*changelog-areas"):
            self.build()
        self.build(selected=["changes/2-one.md"])
        (self.repo / "docs/changelog/0.2.0").mkdir(parents=True)
        (self.repo / "docs/changelog/0.2.0/README.md").write_text("x")
        self.source = self.save()
        with self.assertRaisesRegex(r.ReleaseError, "reserved"):
            self.build(selected=["changes/2-one.md"])

    def test_nested_body_headings_and_fenced_headings_are_preserved(self):
        body = b"### Fixed\n\n- Detail.\n\n#### Known gaps\n\n- Still open.\n\n```md\n# example\n```\n"
        r.validate_fragment(body, "changes/nested.md")
        self.assertEqual(r.collect([body.decode()]), body.decode())

    def test_invalid_versions_dates_sources_and_duplicate_selection(self):
        for version in ("v0.2.0", "0.02.0", "0.2.0-beta.01", "0.2.0+build", "../escape"):
            with self.assertRaises(r.ReleaseError):
                self.build(release_version=version)
        with self.assertRaises(r.ReleaseError):
            r.build(self.repo, "HEAD", self.base, "0.2.0", "2026-10-21")
        with self.assertRaises(ValueError):
            r.build(self.repo, self.source, self.base, "0.2.0", "2026-02-30")
        with self.assertRaisesRegex(r.ReleaseError, "duplicate"):
            self.build(selected=["changes/2-one.md"] * 2)


if __name__ == "__main__":
    unittest.main()
