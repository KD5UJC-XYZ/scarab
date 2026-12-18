#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Validate and verify the pinned Scalus snapshot evaluation lane (ADR 0027, amendment of 2026-12-14).

The release lane (`main` and `release/*`) pins the Maven Central release declared in `project/Dependencies.scala`.
The opt-in snapshot evaluation lane resolves the commit-pinned snapshot declared in `project/scalus-snapshot.json`
from Sonatype Central Portal Snapshots (`project/repositories.snapshots`). Because Sonatype purges older snapshots
after roughly three weeks and publishes neither `.sha256` nor `.asc` files for snapshots, this helper:

  * validates the manifest schema and digest syntax (`--check-manifest`),
  * refuses snapshot mode on release builds (`--forbid-release`, checking `--release`, `SCARAB_RELEASE_BUILD=1`,
    `GITHUB_REF` release branches/tags, and frozen `.scarab-build-identity.properties` release identities),
  * checks remote availability (`--check-remote`) by parsing `maven-metadata.xml` (requiring both unclassified
    `extension=jar` and `extension=pom` matching `timestampedVersion`) and probing both exact pinned artifact URLs
    with HTTP `HEAD`, exiting with status 3 (`INCOMPLETE`, CNF-2) on purge, 404 or any transport error,
  * verifies the SHA-256 of resolved JAR and POM files against the manifest (`--verify-files <jar> <pom>`).

Pure standard library.
"""
from __future__ import annotations

import argparse
import hashlib
import http.client
import json
import os
from pathlib import Path
import re
import sys
from urllib.error import HTTPError, URLError
from urllib.parse import quote
from urllib.request import Request, urlopen
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
MANIFEST = "project/scalus-snapshot.json"
REPOSITORIES = "project/repositories.snapshots"
BUILD_IDENTITY = ".scarab-build-identity.properties"
SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
COMMIT_RE = re.compile(r"^[0-9a-f]{40}$")
SNAPSHOT_VERSION_RE = re.compile(r"^\d+\.\d+\.\d+\+\d+-[0-9a-f]{8}-SNAPSHOT$")
INCOMPLETE = 3


class SnapshotError(Exception):
    """Manifest, digest or policy violation."""


class SnapshotExpired(Exception):
    """Pinned snapshot is no longer served by the remote repository (INCOMPLETE)."""


def load_manifest(path: Path = ROOT / MANIFEST) -> dict:
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as error:
        raise SnapshotError(f"cannot read snapshot manifest {path}: {error}") from error
    validate_manifest(data)
    return data


def validate_manifest(data: object) -> None:
    if not isinstance(data, dict):
        raise SnapshotError("snapshot manifest must be a JSON object")
    if data.get("schemaVersion") != 1:
        raise SnapshotError(f"unsupported schemaVersion: {data.get('schemaVersion')!r}")
    repo = data.get("repository", "")
    if not isinstance(repo, str) or not repo.startswith("https://"):
        raise SnapshotError(f"repository must be an https URL: {repo!r}")
    if data.get("organization") != "org.scalus" or data.get("artifact") != "scalus_3":
        raise SnapshotError("manifest must target org.scalus:scalus_3")
    version = data.get("version", "")
    if not isinstance(version, str) or not SNAPSHOT_VERSION_RE.match(version):
        raise SnapshotError(f"version must be a commit-pinned dynver SNAPSHOT: {version!r}")
    commit = data.get("commit", "")
    if not isinstance(commit, str) or not COMMIT_RE.match(commit):
        raise SnapshotError(f"commit must be a 40-hex SHA: {commit!r}")
    if not version.endswith(f"-{commit[:8]}-SNAPSHOT"):
        raise SnapshotError(f"version {version!r} does not match commit prefix {commit[:8]!r}")
    ts = data.get("timestampedVersion", "")
    if not isinstance(ts, str) or not ts:
        raise SnapshotError("missing timestampedVersion in manifest")
    for key in ("jar", "pom"):
        entry = data.get(key)
        if not isinstance(entry, dict):
            raise SnapshotError(f"missing {key} object in manifest")
        url = entry.get("url", "")
        sha = entry.get("sha256", "")
        if not isinstance(url, str) or not url.startswith(repo):
            raise SnapshotError(f"{key}.url must sit under {repo!r}: {url!r}")
        if not isinstance(sha, str) or not SHA256_RE.match(sha):
            raise SnapshotError(f"{key}.sha256 must be 64 lowercase hex digits: {sha!r}")
    native = data.get("nativeCrypto")
    if not isinstance(native, dict) or not SHA256_RE.match(str(native.get("jarSha256", ""))):
        raise SnapshotError("nativeCrypto.jarSha256 must be 64 lowercase hex digits")
    ledger = data.get("ledger")
    if not isinstance(ledger, dict):
        raise SnapshotError("missing ledger object in manifest")
    if ledger.get("artifact") != "scalus-cardano-ledger_3":
        raise SnapshotError("ledger.artifact must be scalus-cardano-ledger_3")
    if not isinstance(ledger.get("timestampedVersion"), str) or not ledger.get("timestampedVersion"):
        raise SnapshotError("missing ledger.timestampedVersion in manifest")
    for url_key, sha_key in (("jarUrl", "jarSha256"), ("pomUrl", "pomSha256")):
        u = ledger.get(url_key, "")
        s = ledger.get(sha_key, "")
        if not isinstance(u, str) or not u.startswith(repo):
            raise SnapshotError(f"ledger.{url_key} must sit under {repo!r}: {u!r}")
        if not isinstance(s, str) or not SHA256_RE.match(s):
            raise SnapshotError(f"ledger.{sha_key} must be 64 lowercase hex digits: {s!r}")


def _frozen_identity_mode(root: Path) -> str | None:
    path = root / BUILD_IDENTITY
    if not path.is_file():
        return None
    for raw in path.read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        if key.strip() == "mode":
            return value.strip()
    return "unknown"


def is_release_context(env: dict[str, str], explicit_release: bool = False, root: Path = ROOT) -> str | None:
    """Return a reason string when the caller is in a release build that forbids snapshot overrides."""
    if explicit_release:
        return "--release was set"
    if env.get("SCARAB_RELEASE_BUILD") == "1":
        return "SCARAB_RELEASE_BUILD=1"
    ref = env.get("GITHUB_REF", "")
    if ref.startswith("refs/heads/release/"):
        return f"release branch {ref}"
    if ref.startswith("refs/tags/v"):
        return f"release tag {ref}"
    mode = _frozen_identity_mode(root)
    if mode is not None and mode != "development":
        return f"frozen build identity mode={mode} ({BUILD_IDENTITY})"
    return None


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def verify_files(manifest: dict, jar_path: Path, pom_path: Path) -> list[str]:
    problems = []
    for key, path in (("jar", jar_path), ("pom", pom_path)):
        if not path.is_file():
            problems.append(f"{key} file not found: {path}")
            continue
        actual = sha256_file(path)
        expected = manifest[key]["sha256"]
        if actual != expected:
            problems.append(f"{key} SHA-256 mismatch for {path}: got {actual}, expected {expected}")
    return problems


def metadata_url(manifest: dict, artifact: str | None = None) -> str:
    repo = manifest["repository"].rstrip("/")
    org_path = manifest["organization"].replace(".", "/")
    art = artifact or manifest["artifact"]
    ver = quote(manifest["version"], safe="")
    return f"{repo}/{org_path}/{art}/{ver}/maven-metadata.xml"


def _present_unclassified_extensions(xml_body: str, expected_value: str) -> set[str]:
    try:
        tree = ET.fromstring(xml_body)
    except ET.ParseError as error:
        raise SnapshotExpired(f"malformed maven-metadata.xml: {error}") from error
    extensions: set[str] = set()
    for node in tree.findall(".//snapshotVersions/snapshotVersion"):
        classifier = (node.findtext("classifier") or "").strip()
        extension = (node.findtext("extension") or "").strip()
        value = (node.findtext("value") or "").strip()
        if not classifier and value == expected_value and extension:
            extensions.add(extension)
    return extensions


def _http_request(target: str, method: str = "GET") -> tuple[int, str]:
    try:
        req = Request(target, method=method, headers={"User-Agent": "scarab-scalus-snapshot-check"})
        with urlopen(req, timeout=30) as response:
            body = "" if method == "HEAD" else response.read().decode("utf-8", errors="replace")
            return response.status, body
    except HTTPError as error:
        return error.code, ""
    except (URLError, TimeoutError, http.client.HTTPException, OSError) as error:
        reason = getattr(error, "reason", error)
        raise SnapshotExpired(f"cannot reach snapshot repository {target}: {reason}") from error


def check_remote(manifest: dict, fetcher=None) -> str:
    """Confirm the pinned timestamped binary JAR and POM are advertised in maven-metadata.xml and reachable via HEAD."""
    url = metadata_url(manifest)
    expected = manifest["timestampedVersion"]
    if fetcher is None:
        fetcher = _http_request
    status, body = fetcher(url, "GET")
    if status == 404:
        raise SnapshotExpired(f"pinned snapshot {manifest['version']} returned HTTP 404 at {url}")
    if status != 200:
        raise SnapshotExpired(f"snapshot metadata check returned HTTP {status} at {url}")
    present = _present_unclassified_extensions(body, expected)
    missing = sorted({"jar", "pom"} - present)
    if missing:
        raise SnapshotExpired(
            f"pinned snapshot {manifest['version']} ({expected}) is missing required {', '.join(missing)} "
            f"artifact(s) in {url} (purged or incomplete on Sonatype snapshot storage)"
        )
    for key in ("jar", "pom"):
        artifact_url = manifest[key]["url"]
        head_status, _ = fetcher(artifact_url, "HEAD")
        if head_status != 200:
            raise SnapshotExpired(
                f"pinned snapshot {key} returned HTTP {head_status} at {artifact_url} "
                "(artifact no longer served by Sonatype snapshot storage)"
            )
    ledger = manifest["ledger"]
    l_url = metadata_url(manifest, ledger["artifact"])
    l_expected = ledger["timestampedVersion"]
    l_status, l_body = fetcher(l_url, "GET")
    if l_status != 200:
        raise SnapshotExpired(f"ledger snapshot metadata check returned HTTP {l_status} at {l_url}")
    l_present = _present_unclassified_extensions(l_body, l_expected)
    l_missing = sorted({"jar", "pom"} - l_present)
    if l_missing:
        raise SnapshotExpired(
            f"pinned ledger snapshot {manifest['version']} ({l_expected}) is missing {', '.join(l_missing)} in {l_url}"
        )
    for url_key in ("jarUrl", "pomUrl"):
        head_status, _ = fetcher(ledger[url_key], "HEAD")
        if head_status != 200:
            raise SnapshotExpired(
                f"pinned ledger snapshot {url_key} returned HTTP {head_status} at {ledger[url_key]}"
            )
    return expected


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--manifest", type=Path, default=ROOT / MANIFEST)
    parser.add_argument("--root", type=Path, default=ROOT)
    parser.add_argument("--check-manifest", action="store_true")
    parser.add_argument("--forbid-release", action="store_true")
    parser.add_argument("--release", action="store_true")
    parser.add_argument("--check-remote", action="store_true")
    parser.add_argument("--print-version", action="store_true")
    parser.add_argument("--verify-files", nargs=2, metavar=("JAR", "POM"), type=Path)
    args = parser.parse_args(argv)

    try:
        if args.forbid_release:
            reason = is_release_context(dict(os.environ), explicit_release=args.release, root=args.root)
            if reason is not None:
                print(f"snapshot override refused in release build ({reason})", file=sys.stderr)
                return 1
        manifest = load_manifest(args.manifest)
        if args.check_remote:
            ts = check_remote(manifest)
            print(
                f"snapshot available: {manifest['organization']}:{manifest['artifact']}:"
                f"{manifest['version']} ({ts})"
            )
        if args.verify_files:
            problems = verify_files(manifest, args.verify_files[0], args.verify_files[1])
            if problems:
                for problem in problems:
                    print(problem, file=sys.stderr)
                return 1
            print(f"snapshot JAR and POM SHA-256 verified for {manifest['version']}")
        if args.print_version:
            print(manifest["version"])
        elif args.check_manifest and not (args.check_remote or args.verify_files):
            print(f"snapshot manifest ok: {manifest['organization']}:{manifest['artifact']}:{manifest['version']}")
    except SnapshotExpired as error:
        print(f"INCOMPLETE: {error}", file=sys.stderr)
        return INCOMPLETE
    except SnapshotError as error:
        print(f"scalus_snapshot: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
