# SPDX-License-Identifier: Apache-2.0
"""The version matrix of the `ntc` scenario: one close does not decide the rows after it, and a close never matches."""
import pathlib
import sys
import unittest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))
from devnet import ntcversions  # noqa: E402


class Session:
    """A session that answers the scripted replies in order, None meaning the node closes the connection."""

    def __init__(self, replies, log):
        self.replies, self.log = replies, log
        self.closed = False

    def __enter__(self):
        self.log.append("open")
        return self

    def __exit__(self, *exc):
        self.log.append("close")

    def acquire(self, point):
        self.log.append(("acquire", point))

    def _send(self, protocol, payload):
        if self.closed:
            raise BrokenPipeError("closed")

    def _recv(self, protocol):
        reply = self.replies.pop(0)
        if isinstance(reply, Exception):
            raise reply
        if reply is None:
            self.closed = True
            raise EOFError("node closed the connection")
        self.last_raw = reply
        return reply


class VersionMatrixTest(unittest.TestCase):
    def test_a_closed_session_is_opened_and_acquired_again_for_the_next_form(self):
        log, replies = [], [None, None, b"\x03"]
        answers = ntcversions.ask_each(lambda: Session(replies, log), "point", ["a", "b", "c"])
        self.assertEqual(answers, [None, None, b"\x03"])
        self.assertEqual(log, ["open", ("acquire", "point"), "close"] * 3)

    def test_a_close_after_an_answer_is_a_refusal_only_on_a_session_of_its_own(self):
        # the first close is a session that ended after its answer, taking the query into a pipe nobody reads
        for again in (None, b"\x02"):
            log, replies = [], [b"\x01", None, again]
            answers = ntcversions.ask_each(lambda: Session(replies, log), "point", ["a", "b"])
            self.assertEqual(answers, [b"\x01", again])
            self.assertEqual((log.count("open"), replies), (2, []))

    def test_a_close_never_matches(self):
        self.assertFalse(ntcversions.row("q", None, None)["matched"])
        self.assertFalse(ntcversions.row("q", None, b"\x01")["matched"])
        self.assertFalse(ntcversions.row("q", b"\x01", None)["matched"])
        self.assertFalse(ntcversions.row("q", b"\x01", b"\x02")["matched"])
        self.assertTrue(ntcversions.row("q", b"\x01", b"\x01")["matched"])

    def test_a_wait_that_ran_out_is_not_a_refusal(self):
        log, replies = [], [TimeoutError("timed out"), b"\x02"]
        late, after = ntcversions.ask_each(lambda: Session(replies, log), "point", ["a", "b"])
        self.assertIsInstance(late, ntcversions.Unread)
        self.assertEqual(after, b"\x02")
        self.assertEqual(log.count("open"), 2)
        for expected, got in ((late, late), (None, late), (late, None)):
            row = ntcversions.row("q", expected, got, refused=True)
            self.assertFalse(row["matched"])
            self.assertIn("unread", row)
        self.assertFalse(ntcversions.row("q", late, late)["matched"])

    def test_a_close_before_the_query_went_out_is_not_its_refusal(self):
        class Closing(Session):
            """Answers once, then is gone without having read another query."""
            def _recv(self, protocol):
                reply = super()._recv(protocol)
                self.closed = True
                return reply
        log, replies = [], [b"\x01", None]
        answers = ntcversions.ask_each(lambda: Closing(replies, log), "point", ["a", "b"])
        self.assertEqual(answers, [b"\x01", None])
        self.assertEqual((log.count("open"), replies), (2, []))
        gone = Session([], [])
        gone.closed = True
        unsent = ntcversions.ask(gone, [0])
        self.assertIsInstance(unsent, ntcversions.Unsent)
        self.assertFalse(ntcversions.row("q", None, unsent, refused=True)["matched"])

    def test_a_form_both_refuse_matches_only_when_both_closed(self):
        self.assertTrue(ntcversions.row("q", None, None, refused=True)["matched"])
        self.assertFalse(ntcversions.row("q", b"\x01", b"\x01", refused=True)["matched"])
        self.assertFalse(ntcversions.row("q", None, b"\x01", refused=True)["matched"])

    def test_a_release_that_dropped_the_retired_queries_defines_version_23_alone(self):
        self.assertEqual(list(ntcversions.versions_of(False)), list(range(16, 24)))
        self.assertEqual(list(ntcversions.versions_of(True)), [23])

    def test_every_form_is_a_block_query_envelope(self):
        self.assertTrue(all(q[0] == 0 and q[1][0] == 0 for _, q in ntcversions.CASES))
        self.assertEqual(len({label for label, _ in ntcversions.CASES}), len(ntcversions.CASES))


if __name__ == "__main__":
    unittest.main()
