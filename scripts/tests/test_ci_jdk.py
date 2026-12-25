# SPDX-License-Identifier: Apache-2.0
import hashlib
import http.client
import io
from pathlib import Path
import re
import subprocess
import sys
import tarfile
import tempfile
import unittest
from unittest import mock
import urllib.error

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import ci_jdk
import preflight_doctor

ROOT = Path(__file__).resolve().parents[2]
BODY = b"the pinned archive"


class Response(io.BytesIO):
    def __init__(self, body, length=None):
        super().__init__(body)
        self.headers = {"Content-Length": str(len(body) if length is None else length)}


class Opener:
    """Answers each request with the next of `answers`; an exception among them is raised."""

    def __init__(self, *answers):
        self.answers, self.urls = list(answers), []

    def open(self, request, timeout):
        self.urls.append(request.full_url)
        answer = self.answers.pop(0)
        if isinstance(answer, Exception):
            raise answer
        return answer


@mock.patch.object(ci_jdk, "ARCHIVE_SIZE", len(BODY))
@mock.patch.object(ci_jdk, "ARCHIVE_SHA256", hashlib.sha256(BODY).hexdigest())
class DownloadTest(unittest.TestCase):
    def setUp(self):
        self.pauses = []
        stderr = mock.patch("sys.stderr", io.StringIO())
        stderr.start()
        self.addCleanup(stderr.stop)

    def download(self, *answers):
        opener = Opener(*answers)
        try:
            return ci_jdk.download(opener, self.pauses.append)
        finally:
            self.requests = len(opener.urls)

    def test_the_pinned_archive_is_returned(self):
        self.assertEqual(self.download(Response(BODY)), BODY)
        self.assertEqual((self.requests, self.pauses), (1, []))

    def test_another_archive_is_refused_without_a_second_try(self):
        for body in (b"x" * len(BODY), BODY + b"x", BODY[:-1], b""):
            with self.subTest(body=body), self.assertRaises(ValueError):
                self.download(Response(body), Response(BODY))
            self.assertEqual((self.requests, self.pauses), (1, []))

    def test_a_failed_or_cut_download_is_tried_again(self):
        for failure in (urllib.error.URLError("down"), TimeoutError(), http.client.IncompleteRead(b""),
                        Response(BODY[:4], len(BODY))):
            with self.subTest(failure=failure):
                self.pauses.clear()
                self.assertEqual(self.download(failure, Response(BODY)), BODY)
                self.assertEqual((self.requests, self.pauses), (2, [ci_jdk.PAUSE_SECONDS]))

    def test_the_last_failure_is_raised(self):
        with self.assertRaises(urllib.error.URLError):
            self.download(*[urllib.error.URLError("down")] * ci_jdk.ATTEMPTS)
        self.assertEqual((self.requests, len(self.pauses)), (ci_jdk.ATTEMPTS, ci_jdk.ATTEMPTS - 1))

    def test_nothing_runs_for_another_archive(self):
        run = mock.Mock()
        with self.assertRaises(ValueError):
            ci_jdk.install(b"x" * len(BODY), run)
        run.assert_not_called()


class InstallTest(unittest.TestCase):
    def test_the_checked_bytes_are_extracted_under_a_parent_secured_first(self):
        """The commands run for real in a temporary directory, without `sudo` and a change of owner."""
        packed = io.BytesIO()
        with tarfile.open(fileobj=packed, mode="w:gz") as archive:
            java = tarfile.TarInfo("jdk-1/bin/java")
            java.size, java.mode = len(BODY), 0o777
            archive.addfile(java, io.BytesIO(BODY))
        data, modes = packed.getvalue(), []
        with tempfile.TemporaryDirectory() as scratch:
            parent = Path(scratch) / "jvm"
            home = parent / "temurin"
            home.mkdir(parents=True)
            (home / "stale").touch()
            parent.chmod(0o777)

            def run(argv, **kwargs):
                self.assertEqual(argv[0], "sudo")
                self.assertTrue(kwargs["check"])
                if "rm" in argv:
                    modes.append(parent.stat().st_mode & 0o777)
                if "input" in kwargs:  # only root's tar keeps the archive's owner and modes unless told not to
                    self.assertIn(" --no-same-owner --no-same-permissions ", argv[3])
                owner = {"-o", "-g", "root"} if "install" in argv else set()
                return subprocess.run([arg for arg in argv[1:] if arg not in owner], **kwargs)

            with mock.patch.multiple(ci_jdk, HOME=str(home), ARCHIVE_SIZE=len(data),
                                     ARCHIVE_SHA256=hashlib.sha256(data).hexdigest()):
                ci_jdk.install(data, run)
            self.assertEqual(modes, [0o755], "the parent is closed to others before HOME is removed")
            self.assertEqual([p.relative_to(home).as_posix() for p in sorted(home.rglob("*"))], ["bin", "bin/java"])
            self.assertEqual((home / "bin/java").read_bytes(), BODY)
            self.assertEqual((home / "bin/java").stat().st_mode & 0o022, 0)


class PinTest(unittest.TestCase):
    def test_the_runner_has_the_jdk_images_release(self):
        pin = preflight_doctor.jdk_pin((ROOT / preflight_doctor.DOCKERFILE).read_text(encoding="utf-8"))
        self.assertEqual(pin.release, f"{ci_jdk.VERSION}+{ci_jdk.BUILD}")

    def test_each_job_that_runs_sbt_on_the_runner_installs_it(self):
        jobs = []
        for path in sorted((ROOT / ".github/workflows").glob("*.yml")):
            text = path.read_text(encoding="utf-8")
            self.assertNotIn("actions/setup-java", text, path.name)
            for name, job in re.findall(r"(?ms)^  ([\w-]+):\n(.*?)(?=^  [\w-]+:\n|\Z)", text.partition("\njobs:\n")[2]):
                if re.search(r"(?m)^        run: python3 scripts/ci_jdk\.py$", job):
                    jobs.append((path.name, name))
        self.assertEqual(jobs, [("ci.yml", "scala-build"), ("ci.yml", "scala-shards"),
                                ("cuddle-crosscheck.yml", "crosscheck"), ("fuzz-gate.yml", "seeds"), ("fuzz.yml", "fuzz")])

    def test_the_fuzz_gate_runs_when_the_jdk_changes(self):
        gate = (ROOT / ".github/workflows/fuzz-gate.yml").read_text(encoding="utf-8")
        paths = re.search(r"(?s)paths=\((.*?)\)", gate)[1].split()
        self.assertIn("scripts/ci_jdk.py", paths)

    def test_it_runs_only_under_github_actions(self):
        with mock.patch.dict("os.environ", {"GITHUB_ACTIONS": ""}), mock.patch("sys.stderr", io.StringIO()), \
                mock.patch.object(ci_jdk, "download") as download:
            self.assertEqual(ci_jdk.main(), 2)
        download.assert_not_called()


if __name__ == "__main__":
    unittest.main()
