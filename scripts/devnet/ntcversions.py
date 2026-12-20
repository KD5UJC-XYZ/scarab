# SPDX-License-Identifier: Apache-2.0
"""Negotiated-version comparisons for the `ntc` scenario (REF-04, #924).

The reference answers every block query it decodes at every negotiated version: its decoder ignores the
version (`decodeNodeToClient _ _ = decodeShelleyQuery`, Shelley/Node/Serialisation.hs:372, ouroboros-consensus
82ecba32), and the supported-version table binds its client encoder only. The version selects the encoding of
some answers. Every form below is asked of both nodes at every version the reference defines, 16 to 23 for 11.1.3
and 23 alone for the releases after it (`ntcqueries.drops_retired`), and compared byte for byte; a form either node
does not answer fails the comparison, and the rows say which side closed. The forms the later releases no longer read
are the exception: both nodes have to end the connection on them.
"""
import contextlib
import json

from . import ntcquery
from .eraview import ERA_INDEX
from .ntcqueries import Unread, Unsent, ask, hfc, inner_of, refused_at_decode, sset, tip_point
from .util import MAGIC


def in_era(era, query):
    """A block query of another era than Conway: `[0, [0, [era, query]]]`."""
    return [0, [0, [ERA_INDEX[era], query]]]


CASES = [
    ("GetCurrentPParams", hfc([3])),
    ("GetGenesisConfig", hfc([11])),
    ("GetCBOR/GetCurrentPParams", hfc([9, [3]])),
    ("GetCBOR/GetGenesisConfig", hfc([9, [11]])),
    ("GetProposedPParamsUpdates", hfc([4])),
    ("GetPoolDistr", hfc([21, []])),
    ("GetStakeDistribution", hfc([5])),
    ("GetPoolDistr2", hfc([36, []])),
    ("GetStakeDistribution2", hfc([37])),
    ("GetMaxMajorProtocolVersion", hfc([38])),
    ("GetProposals", hfc([31, sset([])])),
    ("GetRatifyState", hfc([32])),
    ("GetFuturePParams", hfc([33])),
    ("QueryStakePoolDefaultVote", hfc([35, bytes(28)])),
    ("GetDRepDelegations", hfc([39, sset([])])),
    ("GetRewardInfoPools", hfc([18])),
    ("GetNonMyopicMemberRewards", hfc([2, sset([[0, 1000000000]])])),
    ("GetLedgerPeerSnapshot/legacy", hfc([34])),
    ("GetLedgerPeerSnapshot/all", hfc([34, 0])),
    ("GetLedgerPeerSnapshot/big", hfc([34, 1])),
    ("GetCBOR/GetRewardInfoPools", hfc([9, [18]])),
    ("GetCBOR/GetNonMyopicMemberRewards", hfc([9, [2, sset([])]])),
    ("GetCBOR/GetLedgerPeerSnapshot/legacy", hfc([9, [34]])),
    ("GetCBOR/GetLedgerPeerSnapshot/all", hfc([9, [34, 0]])),
    ("GetCBOR/GetLedgerPeerSnapshot/big", hfc([9, [34, 1]])),
    ("GetCBOR/GetPoolDistr", hfc([9, [21, []]])),
    ("GetCBOR/GetPoolDistr2", hfc([9, [36, []]])),
    ("GetCBOR/GetProposedPParamsUpdates", hfc([9, [4]])),
    ("GetCBOR/GetStakeDistribution", hfc([9, [5]])),
    ("GetCBOR/GetFuturePParams", hfc([9, [33]])),
    ("GetCBOR/GetDRepDelegations", hfc([9, [39, sset([])]])),
    # a query of an era the ledger is not in has the era mismatch for an answer
    ("Babbage/GetProposedPParamsUpdates", in_era("babbage", [4])),
    ("Babbage/GetStakeDistribution2", in_era("babbage", [37])),
    ("Babbage/GetLedgerPeerSnapshot/all", in_era("babbage", [34, 0])),
]


class Side:
    """One node's answers to a list of queries. A session that the node closed, or whose answer did not come, is
    opened and acquired again for the next query, so that one close does not decide the rows after it."""

    def __init__(self, open_session):
        self.open_session, self.stack = open_session, contextlib.ExitStack()
        self.session = self.point = None

    def close(self):
        self.stack.close()
        self.session = None

    def opened(self, point):
        """Makes sure of a session acquired at `point`, and says whether it has answered before."""
        if self.session is not None and self.point == point:
            return True
        self.close()
        session = self.stack.enter_context(self.open_session())
        session.acquire(point)
        self.session, self.point = session, point
        return False

    def ask(self, point, query):
        """The raw answer, None where the node closed the connection, `Unread` where neither came. A close on a
        session that has answered before may have come before the query was read (the pipe to a relay takes a query
        its node never sees), so the query is asked once more, first on a session of its own, and that answer
        counts."""
        answered = self.opened(point)
        answer = ask(self.session, query)
        if answered and (answer is None or isinstance(answer, Unsent)):
            self.close()
            self.opened(point)
            answer = ask(self.session, query)
        if not isinstance(answer, bytes):
            self.close()
        return answer


def ask_both(reference, scala, fresh_point, queries, attempts=10):
    """Both nodes' answers to each query, the two at one point, and the points asked at. The chain goes on while the
    queries are asked, and a point older than the security parameter's blocks can no longer be acquired: then both
    are asked the query again at a new point. The last refusal is raised after `attempts` points for one query."""
    answers, points = [], [fresh_point()]
    with contextlib.closing(reference), contextlib.closing(scala):
        for query in queries:
            for left in reversed(range(attempts)):
                try:
                    answers.append((reference.ask(points[-1], query), scala.ask(points[-1], query)))
                    break
                except ntcquery.AcquireRefused:
                    if not left:
                        raise
                    points.append(fresh_point())
    return answers, points


def versions_of(retired):
    """The node-to-client versions the reference defines: 16 to 23, or, for a release that dropped the retired
    queries (`retired`), 23 alone."""
    return range(23, 24) if retired else range(16, 24)


def row(label, expected, got, refused=False):
    """The comparison of one form at one version: equal only when the reference answered and the Scala node's
    answer is the same bytes, so that two closes never count as a match, but for a form both have to refuse
    (`refused`), which matches only when both closed. An answer that could not be read (`Unread`) never matches."""
    def answered(answer):
        return isinstance(answer, bytes)
    matched = expected is None and got is None if refused else answered(expected) and got == expected
    unread = {side: answer.reason for side, answer in (("reference", expected), ("scala", got))
              if isinstance(answer, Unread)}
    return {"query": label, "matched": matched,
            "referenceAnswered": answered(expected), "scalaAnswered": answered(got),
            "referenceBytes": len(expected) if answered(expected) else 0,
            "scalaBytes": len(got) if answered(got) else 0, **({"unread": unread} if unread else {})}


def compare_versions(name, ref_socket, scala_socket, dump_dir, retired=False):
    def reference(version):
        return lambda: ntcquery.LocalStateQuery(f"{name}-ref", ref_socket, MAGIC, version=version)

    def scala(version):
        return lambda: ntcquery.LocalStateQuery(None, scala_socket, MAGIC, host=True, version=version)

    def fresh_point():
        with ntcquery.LocalStateQuery(None, scala_socket, MAGIC, host=True) as probe:
            probe.acquire()
            return tip_point(probe)

    queries = [query for _, query in CASES]
    results = {"points": {}, "compared": 0, "matched": 0,
               "referenceUnanswered": 0, "scalaUnanswered": 0, "perVersion": {}}
    answers = {}
    for version in versions_of(retired):
        asked, points = ask_both(Side(reference(version)), Side(scala(version)), fresh_point, queries)
        results["points"][str(version)] = [[slot, block.hex()] for slot, block in points]
        rows = []
        for (label, query), (expected, got) in zip(CASES, asked):
            answers[(version, label)] = expected
            rows.append(row(label, expected, got, refused_at_decode(inner_of(query), query[1][1][0], retired)))
            matched = rows[-1]["matched"]
            results["compared"] += 1
            results["matched"] += int(matched)
            results["referenceUnanswered"] += int(not rows[-1]["referenceAnswered"])
            results["scalaUnanswered"] += int(not rows[-1]["scalaAnswered"])
            if not matched and rows[-1]["referenceAnswered"] and rows[-1]["scalaAnswered"]:
                stem = f"diff-v{version}-{label.replace('/', '_')}"
                (dump_dir / f"{stem}.reference").write_bytes(expected)
                (dump_dir / f"{stem}.scala").write_bytes(got)
        results["perVersion"][str(version)] = rows

    def same(a, b, label):
        return isinstance(answers[(a, label)], bytes) and answers[(a, label)] == answers[(b, label)]

    # what changes at 21, for a reference that defines 20 and 21
    results["boundary"] = {} if retired else {
        "ConwayPParamsEqual": same(20, 21, "GetCurrentPParams"),
        "genesisDiffers": all(isinstance(answers[(v, "GetGenesisConfig")], bytes) for v in (20, 21))
        and answers[(20, "GetGenesisConfig")] != answers[(21, "GetGenesisConfig")],
        "wrappedGenesisEqual": same(20, 21, "GetCBOR/GetGenesisConfig"),
    }
    (dump_dir / "ntc-versions.json").write_text(json.dumps(results, indent=2))
    return results
