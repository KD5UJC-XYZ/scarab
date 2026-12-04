# SPDX-License-Identifier: Apache-2.0
"""What the publication of the devnet's Compose artifacts decides (`publish_devnet_compose`): the version's channel,
the pin, the read-back manifest, the resolved model, the release asset, when the aliases may move, and the owner's
cosign commands."""
import base64
import contextlib
import hashlib
import io
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import publish_devnet_compose as p  # noqa: E402

SCARAB = "ghcr.io/kd5ujc-xyz/scarab@sha256:" + "ab" * 32
OFFICIAL = "ghcr.io/intersectmbo/cardano-node@sha256:" + "cd" * 32


def digest(data: bytes) -> str:
    return "sha256:" + hashlib.sha256(data).hexdigest()


def manifest(layers, artifact_type=p.ARTIFACT_TYPE, inline=True) -> bytes:
    return json.dumps({
        "schemaVersion": 2, "mediaType": "application/vnd.oci.image.manifest.v1+json", "artifactType": artifact_type,
        "layers": [{"mediaType": p.LAYER_TYPE, "digest": digest(data), "size": len(data),
                    "annotations": {"com.docker.compose.file": name},
                    **({"data": base64.b64encode(data).decode()} if inline else {})} for name, data in layers]}
    ).encode()


class VersionCase(unittest.TestCase):
    def test_the_channel_of_each_kind_of_version(self):
        for version, channel in (("0.2.0-alpha.5", "alpha"), ("0.3.0-beta.1", "beta"), ("1.0.0-rc.2", "preprod"),
                                 ("1.0.0", "prod")):
            with self.subTest(version=version):
                self.assertEqual(p.channel_of(version), channel)

    def test_a_tag_or_another_string_is_not_a_version(self):
        for text in ("v0.2.0-alpha.5", "0.2.0-gamma.1", "0.2", "0.2.0-alpha", "0.2.0-alpha.5-cluster", ""):
            with self.subTest(text=text), self.assertRaises(ValueError):
                p.channel_of(text)


class ComposeVersionCase(unittest.TestCase):
    def test_versions_as_compose_prints_them(self):
        self.assertEqual(p.compose_version("2.40.0-desktop.1\n"), (2, 40, 0))
        self.assertEqual(p.compose_version("v2.40.3"), (2, 40, 3))
        self.assertEqual(p.compose_version("Docker Compose version v5.8.1\n"), (5, 8, 1))
        for text in ("x2.40.1", "2.40", "Docker Compose version", "2.40.1 and more"):
            with self.subTest(text=text), self.assertRaises(ValueError):
                p.compose_version(text)

    def test_the_gate_takes_2_40_1_and_every_later_one(self):
        for text in ("v5.8.1", "Docker Compose version v5.8.1", "5.0.1", "2.40.1", "v2.41.0"):
            with self.subTest(text=text):
                self.assertGreaterEqual(p.compose_version(text), p.PUBLISH_FIXED)
        for text in ("2.40.0-desktop.1", "v2.38.2", "2.40.0"):
            with self.subTest(text=text):
                self.assertLess(p.compose_version(text), p.PUBLISH_FIXED)

    def test_compose_2_40_1_and_5_x_publish_and_2_40_0_does_not(self):
        for compose, publishes in (("2.40.1", True), ("v5.8.1", True), ("Docker Compose version v5.8.1", True),
                                   ("2.40.0-desktop.1", False), ("v2.38.2", False)):
            registry = FakeRegistry(compose=compose)  # nothing comes back: a publication's read-back stops the run
            with self.subTest(compose=compose), tempfile.TemporaryDirectory() as d, \
                    mock.patch.object(p, "LOCKS", Path(d)):
                with self.assertRaisesRegex(p.Stop, "not in the registry after" if publishes else "older than 2.40.1"):
                    p.publish(publish_args(d), p.Docker(False, Path(d), run=registry))
                self.assertEqual(any("publish" in c for c in registry.asked), publishes)


class PinCase(unittest.TestCase):
    def test_the_pin_names_the_image_by_digest(self):
        self.assertEqual(p.pin(SCARAB), f"services:\n  scarab:\n    image: {SCARAB}\n")

    def test_an_image_by_tag_or_a_short_digest_is_refused(self):
        for image in ("ghcr.io/kd5ujc-xyz/scarab:0.2.0-alpha.5", "ghcr.io/kd5ujc-xyz/scarab@sha256:abc",
                      SCARAB + "\nextra: 1"):
            with self.subTest(image=image), self.assertRaises(ValueError):
                p.pin(image)


class ManifestCase(unittest.TestCase):
    layers = [("compose.yaml", b"name: x\n"), (p.PIN, b"services: {}\n")]

    def test_the_artifact_of_the_files(self):
        raw = manifest(self.layers)
        self.assertEqual(p.manifest_problems(raw, digest(raw), self.layers), [])
        raw = manifest(self.layers, inline=False)
        self.assertEqual(p.manifest_problems(raw, digest(raw), self.layers), [])

    def test_other_bytes_another_type_or_other_layers_are_found(self):
        raw = manifest(self.layers)
        self.assertIn("hash to", p.manifest_problems(raw, "sha256:" + "00" * 32, self.layers)[0])
        typed = manifest(self.layers, artifact_type="application/vnd.oci.image.config.v1+json")
        self.assertIn("artifact type", p.manifest_problems(typed, digest(typed), self.layers)[0])
        for layers in (self.layers[:1], [self.layers[0], (p.PIN, b"services: {other: {}}\n")],
                       list(reversed(self.layers))):
            with self.subTest(layers=[n for n, _ in layers]):
                raw = manifest(layers)
                self.assertTrue(any(s.startswith("layers") for s in p.manifest_problems(raw, digest(raw),
                                                                                         self.layers)))

    def test_inline_data_must_be_the_files_bytes(self):
        bad = json.loads(manifest(self.layers))
        bad["layers"][0]["data"] = base64.b64encode(b"other").decode()
        raw = json.dumps(bad).encode()
        self.assertTrue(any("inline" in s for s in p.manifest_problems(raw, digest(raw), self.layers)))


class ModelCase(unittest.TestCase):
    def test_the_release_pins(self):
        model = {"services": {"scarab": {"image": SCARAB}, "genesis": {"image": OFFICIAL}, "cli": {"image": OFFICIAL}}}
        self.assertEqual(p.model_problems(model, SCARAB), [])

    def test_another_scarab_or_an_official_image_by_tag_is_found(self):
        model = {"services": {"scarab": {"image": "scarab:local"},
                              "pool2": {"image": "ghcr.io/intersectmbo/cardano-node:11.1.3"}}}
        problems = p.model_problems(model, SCARAB)
        self.assertEqual(len(problems), 2)
        self.assertIn("scarab service", problems[0])
        self.assertIn("pool2 service", problems[1])


class AssetCase(unittest.TestCase):
    def test_the_checkouts_files_take_the_release_pin(self):
        for variant in p.VARIANTS:
            with self.subTest(file=variant.name):
                text = variant.file.read_text()
                rendered = p.asset(text, "0.2.0-alpha.5", SCARAB)
                self.assertIn(f"    image: {SCARAB}\n", rendered)
                self.assertIn("    # the Scarab image of release 0.2.0-alpha.5, by digest\n", rendered)
                self.assertNotIn("ghcr.io/kd5ujc-xyz/scarab@sha256:1f4bcc", rendered)
                # nothing else changes
                self.assertEqual(len(rendered.splitlines()), len(text.splitlines()))
                changed = [a for a, b in zip(text.splitlines(), rendered.splitlines()) if a != b]
                self.assertEqual(len(changed), 2)

    def test_a_file_without_exactly_one_pin_is_refused(self):
        with self.assertRaises(ValueError):
            p.asset("services: {}\n", "0.2.0-alpha.5", SCARAB)


class AliasCase(unittest.TestCase):
    def record(self, single=True, cluster=True):
        return {"artifacts": {"single": {"tag": "0.2.0-alpha.5", "digest": "sha256:" + "11" * 32},
                              "cluster": {"tag": "0.2.0-alpha.5-cluster", "digest": "sha256:" + "22" * 32}},
                "check": {"passed": True, "single": {"digest": "sha256:" + "11" * 32, "passed": single},
                          "cluster": {"digest": "sha256:" + "22" * 32, "passed": cluster}}}

    def current(self):
        return {"single": "sha256:" + "11" * 32, "cluster": "sha256:" + "22" * 32}

    def test_both_passed_at_the_digests_the_tags_hold(self):
        self.assertEqual(p.alias_problems(self.record(), self.current()), [])

    def test_a_failed_or_missing_check_holds_both_aliases(self):
        self.assertEqual(len(p.alias_problems(self.record(cluster=False), self.current())), 1)
        record = self.record()
        del record["check"]
        self.assertEqual(len(p.alias_problems(record, self.current())), 3)
        record["check"] = {"passed": False, "pending": True}
        self.assertIn("no passed retrieval check", p.alias_problems(record, self.current())[0])

    def test_a_check_of_another_digest_or_a_moved_tag_holds_them(self):
        record = self.record()
        record["check"]["single"]["digest"] = "sha256:" + "33" * 32
        self.assertEqual(len(p.alias_problems(record, self.current())), 1)
        self.assertEqual(len(p.alias_problems(self.record(), {**self.current(), "cluster": None})), 1)


class CosignCase(unittest.TestCase):
    def test_keyless_signing_and_verification_by_digest(self):
        digests = {"single": "sha256:" + "11" * 32, "cluster": "sha256:" + "22" * 32}
        lines = p.cosign_commands("ghcr.io/kd5ujc-xyz/scarab-devnet", digests, None, p.ISSUER)
        self.assertEqual(lines[0], f"cosign sign ghcr.io/kd5ujc-xyz/scarab-devnet@{digests['single']}")
        self.assertEqual(lines[1], f"cosign sign ghcr.io/kd5ujc-xyz/scarab-devnet@{digests['cluster']}")
        self.assertIn("--certificate-identity <the signer's identity>", lines[2])
        self.assertTrue(all("tlog" not in line and "--key" not in line for line in lines))
        named = p.cosign_commands("r", digests, "someone@example.org", "https://issuer.example")
        self.assertIn("--certificate-identity someone@example.org --certificate-oidc-issuer https://issuer.example",
                      named[2])


class FakeRegistry:
    """`docker` as the steps call it, after their `env` prefix: tags to manifest bytes (a tag's digest is their
    SHA-256), and the commands asked."""

    def __init__(self, tags=None, compose="2.40.0"):
        self.tags = tags or {}
        self.compose = compose
        self.asked = []

    def __call__(self, command, **options):
        command = command[command.index("docker"):]
        self.asked.append(command)
        if command[:4] == ["docker", "buildx", "imagetools", "inspect"]:
            ref = command[4]
            raw = self.tags.get(ref) or next((m for m in self.tags.values() if ref.endswith("@" + digest(m))), None)
            if raw is None:
                return subprocess.CompletedProcess(command, 1, b"", f"ERROR: {ref}: not found\n".encode())
            return subprocess.CompletedProcess(command, 0, raw, b"")
        return subprocess.CompletedProcess(command, 0, f"{self.compose}\n".encode(), b"")


def publish_args(d):
    return p.argparse.Namespace(version="0.2.0-alpha.5", scarab_image=SCARAB, repository="r", record=Path(d),
                                certificate_identity=None, certificate_oidc_issuer=p.ISSUER)


M1, M2, M9 = (manifest([(n, n.encode())]) for n in ("one", "two", "nine"))


def a_record(single=True, cluster=True, overall=True):
    """A record of artifacts at M1's and M2's digests, checked as given."""
    record = AliasCase().record(single, cluster)
    record["check"]["passed"] = overall
    record.update(version="0.2.0-alpha.5", repository="r")
    for name, m in (("single", M1), ("cluster", M2)):
        record["artifacts"][name]["digest"] = record["check"][name]["digest"] = digest(m)
    return record


class StepCase(unittest.TestCase):
    def setUp(self):
        # the publication locks of the tests in a directory of their own, not in /tmp
        locks = tempfile.TemporaryDirectory()
        self.addCleanup(locks.cleanup)
        patch = mock.patch.object(p, "LOCKS", Path(locks.name))
        patch.start()
        self.addCleanup(patch.stop)

    def test_a_version_tag_with_other_content_stops_publication_before_anything_is_published(self):
        other = manifest([("compose.yaml", b"other\n"), (p.PIN, b"other\n")])
        registry = FakeRegistry(tags={"r:0.2.0-alpha.5": other})
        with tempfile.TemporaryDirectory() as d:
            with self.assertRaisesRegex(p.Stop, "exists with other content"):
                p.publish(publish_args(d), p.Docker(False, Path(d), run=registry))
        self.assertFalse(any("publish" in c for c in registry.asked))

    def test_a_compose_with_the_publish_race_publishes_nothing(self):
        registry = FakeRegistry()  # no tag yet; `docker compose version --short` answers 2.40.0
        with tempfile.TemporaryDirectory() as d:
            with self.assertRaisesRegex(p.Stop, "older than 2.40.1"):
                p.publish(publish_args(d), p.Docker(False, Path(d), run=registry))
        self.assertFalse(any("publish" in c for c in registry.asked))

    def test_a_publication_asks_for_oci_1_1_only(self):
        registry = FakeRegistry(compose="2.40.3")  # nothing comes back: the read-back stops the run
        with tempfile.TemporaryDirectory() as d:
            with self.assertRaisesRegex(p.Stop, "not in the registry after docker compose publish"):
                p.publish(publish_args(d), p.Docker(False, Path(d), run=registry))
        published = [c for c in registry.asked if "publish" in c]
        self.assertEqual(len(published), 1)
        self.assertIn("--oci-version", published[0])
        self.assertEqual(published[0][published[0].index("--oci-version") + 1], "1.1")

    def test_a_second_publication_of_the_version_on_this_machine_stops(self):
        with tempfile.TemporaryDirectory() as d:
            name = p.hashlib.sha256(b"r:0.2.0-alpha.5").hexdigest()[:16]
            lock = p.LOCKS / f"publish-devnet-compose-{name}.lock"
            with lock.open("w") as held:
                p.fcntl.flock(held, p.fcntl.LOCK_EX | p.fcntl.LOCK_NB)
                with self.assertRaisesRegex(p.Stop, "another run publishes"):
                    p.publish(publish_args(d), p.Docker(False, Path(d), run=FakeRegistry()))

    def test_an_absence_is_only_the_references_own_not_found(self):
        def answering(text):
            return lambda command, **o: subprocess.CompletedProcess(command, 1, b"", text.encode())
        with tempfile.TemporaryDirectory() as d:
            self.assertIsNone(p.Docker(False, Path(d), run=answering("ERROR: r:t: not found\n")).digest("r:t"))
            for said in ("ERROR: r@sha256:00: not found", "ERROR: unauthorized", "ERROR: r:t: not found: blob"):
                with self.subTest(said=said), self.assertRaises(p.Stop):
                    p.Docker(False, Path(d), run=answering(said)).digest("r:t")

    def test_a_failed_check_moves_no_alias(self):
        for record in (a_record(cluster=False), a_record(overall=False)):
            with tempfile.TemporaryDirectory() as d:
                p.write(Path(d), record)
                registry = FakeRegistry(tags={"r:0.2.0-alpha.5": M1, "r:0.2.0-alpha.5-cluster": M2})
                with self.subTest(check=record["check"]):
                    with self.assertRaisesRegex(p.Stop, "aliases stay where they are"):
                        p.alias(alias_args(d), p.Docker(False, Path(d), run=registry))
                    self.assertFalse(any("create" in c for c in registry.asked))

    def test_the_channel_must_be_the_versions(self):
        with tempfile.TemporaryDirectory() as d:
            p.write(Path(d), a_record())
            with self.assertRaisesRegex(p.Stop, "channel of 0.2.0-alpha.5 is alpha"):
                p.alias(alias_args(d, channel="beta"), p.Docker(False, Path(d), run=FakeRegistry()))

    def test_an_alias_that_did_not_move_is_reported_incomplete(self):
        with tempfile.TemporaryDirectory() as d:
            p.write(Path(d), a_record())
            # the fake's copies change nothing: `alpha` already holds its artifact, `alpha-cluster` another one
            registry = FakeRegistry(tags={"r:0.2.0-alpha.5": M1, "r:0.2.0-alpha.5-cluster": M2, "r:alpha": M1,
                                          "r:alpha-cluster": M9})
            with self.assertRaisesRegex(p.Stop, "incomplete"):
                p.alias(alias_args(d, expect=[f"cluster={digest(M9)}"]), p.Docker(False, Path(d), run=registry))
            aliases = p.read(Path(d))["aliases"]
            self.assertEqual(aliases["single"]["state"], "moved")
            self.assertEqual(aliases["cluster"]["state"], "holds another artifact")

    def test_an_alias_of_another_release_moves_only_when_named(self):
        with tempfile.TemporaryDirectory() as d:
            p.write(Path(d), a_record())
            registry = FakeRegistry(tags={"r:0.2.0-alpha.5": M1, "r:0.2.0-alpha.5-cluster": M2, "r:alpha": M9})
            with self.assertRaisesRegex(p.Stop, f"--expect single={digest(M9)}"):
                p.alias(alias_args(d), p.Docker(False, Path(d), run=registry))
            self.assertFalse(any("create" in c for c in registry.asked))

    def test_a_copy_that_fails_is_recorded(self):
        with tempfile.TemporaryDirectory() as d:
            p.write(Path(d), a_record())
            registry = FakeRegistry(tags={"r:0.2.0-alpha.5": M1, "r:0.2.0-alpha.5-cluster": M2})

            def failing(command, **options):
                if "create" in command and "r:alpha-cluster" in command:
                    return subprocess.CompletedProcess(command, 1, b"", b"denied")
                if "create" in command:
                    registry.tags["r:alpha"] = M1
                return registry(command, **options)
            with self.assertRaisesRegex(p.Stop, "incomplete"):
                p.alias(alias_args(d), p.Docker(False, Path(d), run=failing))
            aliases = p.read(Path(d))["aliases"]
            self.assertEqual(aliases["single"]["state"], "moved")
            self.assertEqual(aliases["cluster"]["state"], "unknown")
            self.assertIn("denied", aliases["cluster"]["error"])

    def test_a_copy_that_raises_still_leaves_the_record_of_the_one_before(self):
        with tempfile.TemporaryDirectory() as d:
            p.write(Path(d), a_record())
            registry = FakeRegistry(tags={"r:0.2.0-alpha.5": M1, "r:0.2.0-alpha.5-cluster": M2})

            def timing_out(command, **options):
                if "create" in command and "r:alpha-cluster" in command:
                    raise subprocess.TimeoutExpired(command, 600)
                if "create" in command:
                    registry.tags["r:alpha"] = M1
                return registry(command, **options)
            with self.assertRaisesRegex(p.Stop, "incomplete"):
                p.alias(alias_args(d), p.Docker(False, Path(d), run=timing_out))
            aliases = p.read(Path(d))["aliases"]
            self.assertEqual(aliases["single"]["state"], "moved")
            self.assertEqual(aliases["cluster"]["state"], "unknown")


def alias_args(d, channel="alpha", expect=None):
    return p.argparse.Namespace(record=Path(d), channel=channel, expect=expect)


class CheckRecordCase(unittest.TestCase):
    def test_verdicts_per_artifact_and_overall(self):
        record = a_record()
        done = {"renew": {}}
        got = p.verdicts(record, 1, {"single": done, "cluster": {}, "failures": ["cluster: Failed: x"]})
        self.assertFalse(got["passed"])
        self.assertTrue(got["single"]["passed"])  # the artifact that went through every phase
        self.assertFalse(got["cluster"]["passed"])
        # an artifact the run never reached, or never finished, has not passed, failure or none
        got = p.verdicts(record, 1, {"failures": ["the image: Failed: x"]})
        self.assertFalse(got["single"]["passed"] or got["cluster"]["passed"])
        got = p.verdicts(record, 0, {"single": done, "cluster": done, "failures": []})
        self.assertTrue(got["passed"] and got["single"]["passed"] and got["cluster"]["passed"])

    def test_an_expectation_parses(self):
        self.assertEqual(p.expected(["single=none", "cluster=sha256:" + "aa" * 32]),
                         {"single": "none", "cluster": "sha256:" + "aa" * 32})
        for values in (["single=sha256:aa"], ["other=none"], ["single=none", "single=none"]):
            with self.subTest(values=values), self.assertRaises(ValueError):
                p.expected(values)


class UsageCase(unittest.TestCase):
    def test_usage_errors_exit_2(self):
        for argv in (["publish", "--version", "v0.2.0-alpha.5", "--scarab-image", SCARAB, "--record", "x"],
                     ["publish", "--version", "0.2.0-alpha.5", "--scarab-image", "scarab:local", "--record", "x"],
                     ["alias", "--record", "x"]):
            with self.subTest(argv=argv), contextlib.redirect_stderr(io.StringIO()):
                with self.assertRaises(SystemExit) as raised:
                    p.main(argv)
                self.assertEqual(raised.exception.code, 2)


if __name__ == "__main__":
    unittest.main()
