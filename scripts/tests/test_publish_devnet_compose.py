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
        self.assertLess(p.compose_version("2.40.0"), p.PUBLISH_FIXED)
        self.assertGreaterEqual(p.compose_version("5.0.1"), p.PUBLISH_FIXED)
        with self.assertRaises(ValueError):
            p.compose_version("Docker Compose version v2.40.0")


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
                "check": {"single": {"digest": "sha256:" + "11" * 32, "passed": single},
                          "cluster": {"digest": "sha256:" + "22" * 32, "passed": cluster}}}

    def current(self):
        return {"single": "sha256:" + "11" * 32, "cluster": "sha256:" + "22" * 32}

    def test_both_passed_at_the_digests_the_tags_hold(self):
        self.assertEqual(p.alias_problems(self.record(), self.current()), [])

    def test_a_failed_or_missing_check_holds_both_aliases(self):
        self.assertEqual(len(p.alias_problems(self.record(cluster=False), self.current())), 1)
        record = self.record()
        del record["check"]
        self.assertEqual(len(p.alias_problems(record, self.current())), 2)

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
    """`docker` as the steps call it: tags to digests, manifests by digest, and the commands asked."""

    def __init__(self, tags=None, manifests=None):
        self.tags = tags or {}
        self.manifests = manifests or {}
        self.asked = []

    def __call__(self, command, **options):
        self.asked.append(command)
        if command[:4] == ["docker", "buildx", "imagetools", "inspect"]:
            ref = command[4]
            if "--raw" in command:
                return subprocess.CompletedProcess(command, 0, self.manifests[ref.split("@")[1]], b"")
            if ref in self.tags:
                return subprocess.CompletedProcess(command, 0, json.dumps({"digest": self.tags[ref]}).encode(), b"")
            return subprocess.CompletedProcess(command, 1, b"", f"ERROR: {ref}: not found".encode())
        return subprocess.CompletedProcess(command, 0, b"2.40.0\n", b"")


class StepCase(unittest.TestCase):
    def test_a_version_tag_with_other_content_stops_publication_before_anything_is_published(self):
        other = manifest([("compose.yaml", b"other\n"), (p.PIN, b"other\n")])
        registry = FakeRegistry(tags={"r:0.2.0-alpha.5": digest(other)}, manifests={digest(other): other})
        with tempfile.TemporaryDirectory() as d:
            args = p.argparse.Namespace(version="0.2.0-alpha.5", scarab_image=SCARAB, repository="r",
                                        record=Path(d), certificate_identity=None, certificate_oidc_issuer=p.ISSUER)
            with self.assertRaisesRegex(p.Stop, "exists with other content"):
                p.publish(args, p.Docker(False, Path(d), run=registry))
        self.assertFalse(any("publish" in c for c in registry.asked))

    def test_a_compose_with_the_publish_race_publishes_nothing(self):
        registry = FakeRegistry()  # no tag yet; `docker compose version --short` answers 2.40.0
        with tempfile.TemporaryDirectory() as d:
            args = p.argparse.Namespace(version="0.2.0-alpha.5", scarab_image=SCARAB, repository="r",
                                        record=Path(d), certificate_identity=None, certificate_oidc_issuer=p.ISSUER)
            with self.assertRaisesRegex(p.Stop, "older than 2.40.1"):
                p.publish(args, p.Docker(False, Path(d), run=registry))
        self.assertFalse(any("publish" in c for c in registry.asked))

    def test_a_failed_check_moves_no_alias(self):
        with tempfile.TemporaryDirectory() as d:
            record = AliasCase().record(cluster=False)
            record.update(version="0.2.0-alpha.5", repository="r")
            p.write(Path(d), record)
            registry = FakeRegistry(tags={"r:0.2.0-alpha.5": "sha256:" + "11" * 32,
                                          "r:0.2.0-alpha.5-cluster": "sha256:" + "22" * 32})
            args = p.argparse.Namespace(record=Path(d), channel="alpha")
            with self.assertRaisesRegex(p.Stop, "aliases stay where they are"):
                p.alias(args, p.Docker(False, Path(d), run=registry))
        self.assertFalse(any("create" in c for c in registry.asked))

    def test_the_channel_must_be_the_versions(self):
        with tempfile.TemporaryDirectory() as d:
            record = AliasCase().record()
            record.update(version="0.2.0-alpha.5", repository="r")
            p.write(Path(d), record)
            args = p.argparse.Namespace(record=Path(d), channel="beta")
            with self.assertRaisesRegex(p.Stop, "channel of 0.2.0-alpha.5 is alpha"):
                p.alias(args, p.Docker(False, Path(d), run=FakeRegistry()))

    def test_an_alias_that_did_not_move_is_reported_incomplete(self):
        with tempfile.TemporaryDirectory() as d:
            record = AliasCase().record()
            record.update(version="0.2.0-alpha.5", repository="r")
            p.write(Path(d), record)
            # the version tags hold the checked digests; after the copies only `alpha` holds its artifact
            registry = FakeRegistry(tags={"r:0.2.0-alpha.5": "sha256:" + "11" * 32,
                                          "r:0.2.0-alpha.5-cluster": "sha256:" + "22" * 32,
                                          "r:alpha": "sha256:" + "11" * 32, "r:alpha-cluster": "sha256:" + "99" * 32})
            args = p.argparse.Namespace(record=Path(d), channel="alpha")
            with self.assertRaisesRegex(p.Stop, "incomplete"):
                p.alias(args, p.Docker(False, Path(d), run=registry))
            self.assertEqual(p.read(Path(d))["aliases"]["cluster"]["digest"], "sha256:" + "99" * 32)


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
