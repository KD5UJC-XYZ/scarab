# SPDX-License-Identifier: Apache-2.0
"""Tests for `scripts/scalus_snapshot.py` and `project/scalus-snapshot.json`."""
import contextlib
import hashlib
import http.client
import io
from pathlib import Path
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import scalus_snapshot


class ScalusSnapshotTests(unittest.TestCase):
    def _valid_metadata_xml(self, ts: str) -> str:
        return (
            "<metadata><versioning><snapshotVersions>"
            f"<snapshotVersion><classifier>sources</classifier><extension>jar</extension><value>{ts}</value></snapshotVersion>"
            f"<snapshotVersion><extension>jar</extension><value>{ts}</value></snapshotVersion>"
            f"<snapshotVersion><extension>pom</extension><value>{ts}</value></snapshotVersion>"
            "</snapshotVersions></versioning></metadata>"
        )

    def test_checked_in_manifest_is_valid(self):
        manifest = scalus_snapshot.load_manifest()
        self.assertEqual(manifest["organization"], "org.scalus")
        self.assertEqual(manifest["artifact"], "scalus_3")
        self.assertTrue(manifest["version"].endswith("-SNAPSHOT"))
        self.assertTrue((scalus_snapshot.ROOT / scalus_snapshot.REPOSITORIES).is_file())

    def test_commit_prefix_mismatch_is_rejected(self):
        manifest = scalus_snapshot.load_manifest()
        bad = dict(manifest, commit="0" * 40)
        with self.assertRaises(scalus_snapshot.SnapshotError):
            scalus_snapshot.validate_manifest(bad)

    def test_release_contexts_are_refused(self):
        self.assertIsNone(scalus_snapshot.is_release_context({"GITHUB_REF": "refs/heads/main"}))
        self.assertIsNotNone(scalus_snapshot.is_release_context({"SCARAB_RELEASE_BUILD": "1"}))
        self.assertIsNotNone(scalus_snapshot.is_release_context({"GITHUB_REF": "refs/heads/release/alpha"}))
        self.assertIsNotNone(scalus_snapshot.is_release_context({"GITHUB_REF": "refs/tags/v0.2.0"}))
        self.assertIsNotNone(scalus_snapshot.is_release_context({}, explicit_release=True))

    def test_frozen_release_identity_is_refused_without_env_vars(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / ".scarab-build-identity.properties").write_text("schemaVersion=1\nmode=release\n", encoding="utf-8")
            reason = scalus_snapshot.is_release_context({}, root=root)
            self.assertIsNotNone(reason)
            self.assertIn("mode=release", reason)

            (root / ".scarab-build-identity.properties").write_text("schemaVersion=1\nmode=development\n", encoding="utf-8")
            self.assertIsNone(scalus_snapshot.is_release_context({}, root=root))

    def test_expired_or_partial_snapshot_metadata_reports_incomplete(self):
        manifest = scalus_snapshot.load_manifest()
        ts = manifest["timestampedVersion"]
        purged_xml = "<metadata><versioning><snapshot><buildNumber>1</buildNumber></snapshot></versioning></metadata>"
        sources_only_xml = (
            "<metadata><versioning><snapshotVersions>"
            f"<snapshotVersion><classifier>sources</classifier><extension>jar</extension><value>{ts}</value></snapshotVersion>"
            "</snapshotVersions></versioning></metadata>"
        )
        jar_only_xml = (
            "<metadata><versioning><snapshotVersions>"
            f"<snapshotVersion><extension>jar</extension><value>{ts}</value></snapshotVersion>"
            "</snapshotVersions></versioning></metadata>"
        )
        pom_only_xml = (
            "<metadata><versioning><snapshotVersions>"
            f"<snapshotVersion><extension>pom</extension><value>{ts}</value></snapshotVersion>"
            "</snapshotVersions></versioning></metadata>"
        )
        for label, xml_body in (
            ("purged", purged_xml),
            ("sources-only", sources_only_xml),
            ("jar-only", jar_only_xml),
            ("pom-only", pom_only_xml),
            ("malformed", "<metadata><broken"),
        ):
            with self.subTest(case=label):
                with self.assertRaises(scalus_snapshot.SnapshotExpired):
                    scalus_snapshot.check_remote(manifest, fetcher=lambda _u, _m="GET", body=xml_body: (200, body))
        with self.assertRaises(scalus_snapshot.SnapshotExpired):
            scalus_snapshot.check_remote(manifest, fetcher=lambda _u, _m="GET": (404, ""))

    def test_available_snapshot_probes_both_artifact_urls_with_head(self):
        manifest = scalus_snapshot.load_manifest()
        ts = manifest["timestampedVersion"]
        ledger = manifest["ledger"]
        lts = ledger["timestampedVersion"]
        ok_xml = self._valid_metadata_xml(ts)
        ok_ledger_xml = self._valid_metadata_xml(lts)
        seen: list[tuple[str, str]] = []

        def ok_fetcher(url: str, method: str = "GET") -> tuple[int, str]:
            seen.append((method, url))
            if method == "GET":
                return (200, ok_ledger_xml if ledger["artifact"] in url else ok_xml)
            return (200, "")

        self.assertEqual(scalus_snapshot.check_remote(manifest, fetcher=ok_fetcher), ts)
        self.assertEqual(
            seen,
            [
                ("GET", scalus_snapshot.metadata_url(manifest)),
                ("HEAD", manifest["jar"]["url"]),
                ("HEAD", manifest["pom"]["url"]),
                ("GET", scalus_snapshot.metadata_url(manifest, ledger["artifact"])),
                ("HEAD", ledger["jarUrl"]),
                ("HEAD", ledger["pomUrl"]),
            ],
        )

        # Metadata advertises both, but JAR URL returns 404 -> INCOMPLETE.
        def missing_jar(url: str, method: str = "GET") -> tuple[int, str]:
            if method == "GET":
                return (200, ok_ledger_xml if ledger["artifact"] in url else ok_xml)
            return (404, "") if url == manifest["jar"]["url"] else (200, "")

        with self.assertRaises(scalus_snapshot.SnapshotExpired):
            scalus_snapshot.check_remote(manifest, fetcher=missing_jar)

        # Metadata advertises both, JAR returns 200, but POM URL returns 404 -> INCOMPLETE.
        def missing_pom(url: str, method: str = "GET") -> tuple[int, str]:
            if method == "GET":
                return (200, ok_ledger_xml if ledger["artifact"] in url else ok_xml)
            return (404, "") if url == manifest["pom"]["url"] else (200, "")

        with self.assertRaises(scalus_snapshot.SnapshotExpired):
            scalus_snapshot.check_remote(manifest, fetcher=missing_pom)

        # Ledger JAR URL returns 404 -> INCOMPLETE.
        def missing_ledger_jar(url: str, method: str = "GET") -> tuple[int, str]:
            if method == "GET":
                return (200, ok_ledger_xml if ledger["artifact"] in url else ok_xml)
            return (404, "") if url == ledger["jarUrl"] else (200, "")

        with self.assertRaises(scalus_snapshot.SnapshotExpired):
            scalus_snapshot.check_remote(manifest, fetcher=missing_ledger_jar)

    def test_cli_translates_read_timeout_and_incomplete_read_to_exit_3(self):
        class FailingResponse:
            status = 200

            def __init__(self, exc):
                self._exc = exc

            def read(self):
                raise self._exc

            def __enter__(self):
                return self

            def __exit__(self, *_args):
                return False

        for label, exc in (
            ("timeout", TimeoutError("timed out")),
            ("incomplete-read", http.client.IncompleteRead(b"<metadata>", 42)),
        ):
            with self.subTest(case=label):
                stderr = io.StringIO()
                with mock.patch.object(scalus_snapshot, "urlopen", return_value=FailingResponse(exc)):
                    with contextlib.redirect_stderr(stderr):
                        rc = scalus_snapshot.main(["--check-manifest", "--check-remote"])
                self.assertEqual(rc, scalus_snapshot.INCOMPLETE)
                self.assertIn("INCOMPLETE:", stderr.getvalue())

    def test_verify_files_checks_both_jar_and_pom_independently(self):
        manifest = scalus_snapshot.load_manifest()
        with tempfile.TemporaryDirectory() as tmp:
            jar = Path(tmp) / "scalus.jar"
            pom = Path(tmp) / "scalus.pom"
            jar.write_bytes(b"jar-bytes")
            pom.write_bytes(b"pom-bytes")
            custom = dict(
                manifest,
                jar=dict(manifest["jar"], sha256=hashlib.sha256(b"jar-bytes").hexdigest()),
                pom=dict(manifest["pom"], sha256=hashlib.sha256(b"pom-bytes").hexdigest()),
            )
            self.assertEqual(scalus_snapshot.verify_files(custom, jar, pom), [])

            # JAR-only tamper
            jar.write_bytes(b"tampered-jar")
            problems = scalus_snapshot.verify_files(custom, jar, pom)
            self.assertEqual(len(problems), 1)
            self.assertIn("jar SHA-256 mismatch", problems[0])
            jar.write_bytes(b"jar-bytes")

            # POM-only tamper (both JAR bytes remain valid)
            pom.write_bytes(b"tampered-pom")
            problems = scalus_snapshot.verify_files(custom, jar, pom)
            self.assertEqual(len(problems), 1)
            self.assertIn("pom SHA-256 mismatch", problems[0])


if __name__ == "__main__":
    unittest.main()
