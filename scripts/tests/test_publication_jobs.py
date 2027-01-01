# SPDX-License-Identifier: Apache-2.0
"""Which jobs of release-publication.yml run: a fresh publication, one that takes up a retained candidate, and one of a
release that is out already. GitHub skips a job without a status function in its condition when any job before it, however
far back, was skipped or failed, so a run could end green with nothing published."""
import hashlib
import io
import os
from pathlib import Path
import re
import sys
import tarfile
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from check_ci_parity import read_yaml
import install_publication_tools
import publication_job

TEXT = (Path(__file__).resolve().parents[2] / ".github/workflows/release-publication.yml").read_text(encoding="utf-8")
JOBS = read_yaml(TEXT)["jobs"]
AFTER = ["stage", "verify-staged", "publish", "verify-public", "finalize"]


def needs(name):
    found = JOBS[name].get("needs", [])
    return [found] if isinstance(found, str) else found


def before(name):
    return {name} | {job for need in needs(name) for job in before(need)}


def run(inputs, status, failed=()):
    """The result of each job, by GitHub's rules, when the jobs of `failed` fail and `stage` reports `status`."""
    results = {}

    def value(match):
        kind, job, rest = match.group("kind", "job", "rest")
        if kind == "inputs":
            return repr(inputs.get(job, ""))
        return repr(results[job] if rest == ".result" else status if results[job] == "success" else "")
    for name, job in JOBS.items():
        assert all(need in results for need in needs(name)), "the file lists a job after those it needs"
        text = re.sub(r"^\$\{\{(.*)\}\}$", r"\1", str(job.get("if", "success()")).strip()).strip()
        alone = "always()" in text or "cancelled()" in text
        text = re.sub(r"(?P<kind>needs|inputs)\.(?P<job>[a-z-]+)(?P<rest>\.result|\.outputs\.status)?", value, text)
        for old, new in (("always()", "True"), ("!cancelled()", "True"), ("success()", "True"), ("&&", " and "),
                         ("||", " or ")):
            text = text.replace(old, new)
        goes = eval(text, {"__builtins__": {}}) and (
            alone or all(results[earlier] == "success" for earlier in before(name) - {name}))
        results[name] = "skipped" if not goes else "failure" if name in failed else "success"
    return results


class PublicationJobsTest(unittest.TestCase):
    FRESH = {"operation": "publish"}
    RETAINED = {"operation": "publish", "candidate-run-id": "7"}

    def ran(self, *args, **kwargs):
        results = run(*args, **kwargs)
        return [name for name in AFTER if results[name] == "success"]

    def test_a_publication_runs_to_its_end_with_a_new_and_with_a_retained_candidate(self):
        for inputs in (self.FRESH, self.RETAINED):
            with self.subTest(inputs):
                self.assertEqual(self.ran(inputs, "draft-staged"), AFTER)
                self.assertEqual(self.ran(inputs, "verified"), AFTER)

    def test_one_that_is_out_already_is_finished(self):
        for inputs in (self.FRESH, self.RETAINED):
            with self.subTest(inputs):
                self.assertEqual(self.ran(inputs, "published"), ["stage", "verify-public", "finalize"])
                self.assertEqual(self.ran(inputs, "aliased"), ["stage"])

    def test_a_reservation_publishes_nothing(self):
        self.assertEqual(self.ran({"operation": "reserve"}, "draft-staged"), [])

    def test_nothing_goes_on_after_a_failure(self):
        for name, ran in (("preflight", []), ("exact-cut-controls", []), ("candidate", []), ("select-candidate", []),
                          ("stage", []), ("verify-staged", ["stage"]), ("publish", ["stage", "verify-staged"]),
                          ("verify-public", ["stage", "verify-staged", "publish"])):
            with self.subTest(name):
                self.assertEqual(self.ran(self.FRESH, "draft-staged", failed={name}), ran)


class ToolsTest(unittest.TestCase):
    def test_the_installed_tools_are_used_where_they_are_installed(self):
        content = b"#!/bin/sh\n"
        archive = io.BytesIO()
        with tarfile.open(fileobj=archive, mode="w:gz") as bundle:
            member = tarfile.TarInfo("tool")
            member.size = len(content)
            bundle.addfile(member, io.BytesIO(content))
        data = archive.getvalue()
        pins = {"schemaVersion": 1, "platform": "linux/amd64", "tools": {name: {
            "version": "1.0.0", "sha256": hashlib.sha256(data).hexdigest(), "member": "tool",
            "url": f"https://github.com/{repository}/releases/download/v1.0.0/{name}_1.0.0_linux_amd64.tar.gz"}
            for name, repository in (("gh", "cli/cli"), ("oras", "oras-project/oras"))}}
        with tempfile.TemporaryDirectory() as scratch:
            directory = Path(scratch) / "publication-tools"
            with mock.patch.object(install_publication_tools.urllib.request, "urlopen", lambda *_, **__: io.BytesIO(data)):
                install_publication_tools.install(directory, pins)
            used = re.findall(r'"\$RUNNER_TEMP/(publication-tools/[^"]+)"', TEXT)
            self.assertTrue(used)
            for path in used:
                self.assertTrue((Path(scratch) / path).is_file(), path)
            environment = {**dict.fromkeys(("RELEASE_CHANNEL", "RELEASE_SOURCE", "RELEASE_TAG", "GITHUB_REPOSITORY",
                                            "TRUSTED_SOURCE", "IMAGE_REPOSITORY"), "x"), "RUNNER_TEMP": scratch}
            with mock.patch.dict(os.environ, environment), mock.patch.object(sys, "argv", ["publication_job.py", "reserve"]), \
                    mock.patch.object(publication_job.subprocess, "run") as started:
                publication_job.main()
            command = started.call_args.args[0]
            self.assertEqual(command[0], sys.executable, "the interpreter that has the notes collector")
            self.assertTrue((Path(command[command.index("--tools") + 1]) / "oras").is_file())


class VerifierImageTest(unittest.TestCase):
    OLD, NEW = ("FROM eclipse-temurin@sha256:" + digit * 64 for digit in "12")

    def test_the_release_gives_its_jdk_and_nothing_else(self):
        made = publication_job.verifier_dockerfile(f"# main\n{self.NEW}\nRUN trusted\n", f"{self.OLD}\nRUN other\n")
        self.assertEqual(made, f"# main\n{self.OLD}\nRUN trusted\n")

    def test_another_base_is_refused(self):
        for released in ("FROM elsewhere/eclipse-temurin@sha256:" + "1" * 64, "FROM eclipse-temurin:25", self.OLD + " AS x", "",
                         f"{self.OLD}\nFROM scratch\n", f"{self.OLD}\n from scratch\n", f"{self.OLD}\n{self.NEW}\n"):
            with self.subTest(released), self.assertRaisesRegex(ValueError, "another base"):
                publication_job.verifier_dockerfile(self.NEW, released)

    def test_this_repository_s_recipe_is_one(self):
        recipe = (Path(__file__).resolve().parents[2] / "docker/jdk.Dockerfile").read_text(encoding="utf-8")
        self.assertEqual(publication_job.verifier_dockerfile(recipe, recipe), recipe)


if __name__ == "__main__":
    unittest.main()
