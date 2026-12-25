# SPDX-License-Identifier: Apache-2.0
import hashlib
import http.client
import io
from pathlib import Path
import sys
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

    def test_the_checked_bytes_are_the_extracted_bytes(self):
        run = mock.Mock()
        ci_jdk.install(BODY, run)
        self.assertEqual([call.kwargs.get("input") for call in run.call_args_list], [None, None, BODY])
        self.assertTrue(all(call.kwargs["check"] for call in run.call_args_list))


class PinTest(unittest.TestCase):
    def test_the_runner_has_the_jdk_images_release(self):
        pin = preflight_doctor.jdk_pin((ROOT / preflight_doctor.DOCKERFILE).read_text(encoding="utf-8"))
        self.assertEqual(pin.release, f"{ci_jdk.VERSION}+{ci_jdk.BUILD}")

    def test_no_workflow_gets_its_jdk_elsewhere(self):
        texts = {path.name: path.read_text(encoding="utf-8") for path in (ROOT / ".github/workflows").glob("*.yml")}
        self.assertEqual([name for name, text in texts.items() if "actions/setup-java" in text], [])
        self.assertTrue(any("scripts/ci_jdk.py" in text for text in texts.values()))

    def test_it_runs_only_under_github_actions(self):
        with mock.patch.dict("os.environ", {"GITHUB_ACTIONS": ""}), mock.patch("sys.stderr", io.StringIO()), \
                mock.patch.object(ci_jdk, "download") as download:
            self.assertEqual(ci_jdk.main(), 2)
        download.assert_not_called()


if __name__ == "__main__":
    unittest.main()
