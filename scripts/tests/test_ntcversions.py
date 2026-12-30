# SPDX-License-Identifier: Apache-2.0
"""The version matrix of the `ntc` scenario: one close does not decide the rows after it, and a close never matches."""
import contextlib
import itertools
import pathlib
import sys
import unittest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))
from devnet import ntcquery, ntcversions  # noqa: E402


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


P0 = ("slot", "hash", 1)


def asked(open_session, queries):
    """One node's answers to the queries, all at one point."""
    with contextlib.closing(ntcversions.Side(open_session)) as side:
        return [side.ask(P0, query) for query in queries]


P1, P2 = ("p1", "h1", 5), ("p2", "h2", 12)


def both(refusals, tip, refusing=0, other_refuses=False):
    """Two nodes asked a query they refuse and one they answer. From its second acquire of a point on, the node
    `refusing` refuses it with the code `refusals` gives, and its tip is at block `tip`; the other node does so as
    well with `other_refuses`."""
    class Node(Session):
        def __init__(self, replies, log, refuses):
            super().__init__(replies, log)
            self.refuses = refuses

        def acquire(self, point=None):
            if self.refuses and point and (point[0] != "p1" or ("acquire", point) in self.log):
                if point[0] in refusals:
                    raise ntcquery.AcquireRefused(refusals[point[0]])
            super().acquire(point)

        def query_raw(self, query):
            assert query == [2]
            return [1, tip]
    points, logs = itertools.chain([P1], itertools.repeat(P2)), ([], [])
    sides = []
    for at, log in enumerate(logs):
        replies = [None, b"\x02", b"\x02"]
        sides.append(ntcversions.Side(
            lambda replies=replies, log=log, at=at: Node(replies, log, at == refusing or other_refuses)))
    answers, used = ntcversions.ask_both(*sides, lambda: next(points), 5, ["a", "b"])
    return answers, used, logs


class VersionMatrixTest(unittest.TestCase):
    def test_a_closed_session_is_opened_and_acquired_again_for_the_next_form(self):
        log, replies = [], [None, None, b"\x03"]
        answers = asked(lambda: Session(replies, log), ["a", "b", "c"])
        self.assertEqual(answers, [None, None, b"\x03"])
        self.assertEqual(log, ["open", ("acquire", P0[:2]), "close"] * 3)

    def test_a_close_after_an_answer_is_a_refusal_only_on_a_session_of_its_own(self):
        # the first close is a session that ended after its answer, taking the query into a pipe nobody reads
        for again in (None, b"\x02"):
            log, replies = [], [b"\x01", None, again]
            answers = asked(lambda: Session(replies, log), ["a", "b"])
            self.assertEqual(answers, [b"\x01", again])
            self.assertEqual((log.count("open"), replies), (2, []))

    def test_a_point_that_became_too_old_is_replaced_for_both(self):
        answers, used, logs = both(refusals={"p1": 0}, tip=11)
        self.assertEqual((answers, used), ([(None, None), (b"\x02", b"\x02")], [P1, P2]))
        for log in logs:
            self.assertEqual([e for e in log if e[0] == "acquire" and e[1]], [("acquire", P1[:2]), ("acquire", P2[:2])])

    def test_a_refusal_the_nodes_chain_does_not_explain_is_an_error(self):
        # too old with no more than the security parameter's five blocks on it; off the chain one block below the tip
        # while the other node still has it
        for code, tip in ((0, 10), (1, 6)):
            for refusing in (0, 1):
                with self.assertRaises(ntcquery.AcquireRefused):
                    both(refusals={"p1": code}, tip=tip, refusing=refusing)

    def test_a_point_the_chain_left_is_replaced(self):
        self.assertEqual(both(refusals={"p1": 1}, tip=5)[1], [P1, P2])  # not so far yet, or another block there
        self.assertEqual(both(refusals={"p1": 1}, tip=6, other_refuses=True)[1], [P1, P2])

    def test_a_point_refused_every_time_is_an_error(self):
        with self.assertRaisesRegex(RuntimeError, "no point both nodes acquire in 10 tries"):
            both(refusals={"p1": 0, "p2": 0}, tip=99)

    def test_the_boundary_of_two_versions_is_the_genesis_alone(self):
        a, b = b"\x01", b"\x02"
        self.assertTrue(all(ntcversions.boundary((a, a), (a, b), (b, b)).values()))
        self.assertFalse(any(ntcversions.boundary((a, b), (a, a), (a, b)).values()))
        self.assertFalse(any(ntcversions.boundary((None, None), (None, a), (None, None)).values()))

    def test_a_close_never_matches(self):
        self.assertFalse(ntcversions.row("q", None, None)["matched"])
        self.assertFalse(ntcversions.row("q", None, b"\x01")["matched"])
        self.assertFalse(ntcversions.row("q", b"\x01", None)["matched"])
        self.assertFalse(ntcversions.row("q", b"\x01", b"\x02")["matched"])
        self.assertTrue(ntcversions.row("q", b"\x01", b"\x01")["matched"])

    def test_a_wait_that_ran_out_is_not_a_refusal(self):
        log, replies = [], [TimeoutError("timed out"), b"\x02"]
        late, after = asked(lambda: Session(replies, log), ["a", "b"])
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
        answers = asked(lambda: Closing(replies, log), ["a", "b"])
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

    def test_each_build_is_compared_at_every_version_it_offers(self):
        for build, versions in {None: range(16, 24), "11.1": range(16, 24), "11.2": [23], "12.0": [23, 24]}.items():
            with self.subTest(build):
                self.assertEqual(list(ntcversions.versions_of(build)), list(versions))

    def test_every_form_is_a_block_query_envelope(self):
        self.assertTrue(all(q[0] == 0 and q[1][0] == 0 for _, q in ntcversions.CASES))
        self.assertEqual(len({label for label, _ in ntcversions.CASES}), len(ntcversions.CASES))


if __name__ == "__main__":
    unittest.main()
