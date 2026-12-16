# SPDX-License-Identifier: Apache-2.0
"""Tests of `devnet.leios_traces`: rc-2026w50's Leios traces read into rc-2026w49's rendering. The rc-2026w50 lines
are as rc-2026w50 nodes logged them: the relay's from the public Leios testnet, the producers' from a devnet of
rc-2026w50 pools."""

import json
import pathlib
import sys
import unittest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

from devnet import leios_traces  # noqa: E402

RB = "2c212c87800ded613eca84439ffaf161d6c7a284442783576d9d821cd28e861f"
CERTIFIED = ('{"at":"2026-12-16T16:36:05.084178926Z","ns":"Leios.VoteState.Certified","data":{"kind":"Certified",'
             f'"rbHash":"{RB}","slot":1182962}},"sev":"Info","thread":"1042","host":"7d8fba6b1027"}}')
VOTE_ADDED = ('{"at":"2026-12-16T16:36:05.000909284Z","ns":"Leios.VoteState.VoteAdded","data":{"kind":"VoteAdded",'
              f'"rbHash":"{RB}","seat":36,"tally":5.170978650051407e-3,"weight":5.170978650051407e-3}},"sev":"Debug",'
              '"thread":"1042","host":"7d8fba6b1027"}')
BLOCK_ACQUIRED = ('{"at":"2026-12-16T16:33:49.173154925Z","ns":"LeiosFetch.Client.BlockAcquired","data":{"age":'
                  '57468.160185134,"ebHash":"d9ed84f4a0ba1efa79afbf8b69db29962ee2a280cd07b21a30ef77278bca7a41",'
                  '"kind":"BlockAcquired","slot":1125361},"sev":"Info","thread":"1004","host":"7d8fba6b1027"}')
TXS_ACQUIRED = ('{"at":"2026-12-16T16:33:49.735361652Z","ns":"LeiosFetch.Client.BlockTxsAcquired","data":{"age":null,'
                '"ebHash":"db6912e60ce68a6c3ebd8b143b250fa05843439904f16132b88af488ae0bb20b","kind":"BlockTxsAcquired",'
                '"slot":1125336},"sev":"Info","thread":"1178","host":"7d8fba6b1027"}')
W49_VOTED = json.dumps({"at": "t", "ns": "Leios.Kernel.Voted", "data": {
    "kind": "LeiosVoted", "ebSlot": 7, "ebHash": "ab", "vote": {"rbHash": RB, "voterId": 3}}})


def data_of(lines):
    return [d for _, d in leios_traces.events(lines)]


class RelayLines(unittest.TestCase):
    def test_a_certificate_is_leios_certified(self):
        self.assertEqual(data_of([CERTIFIED]), [{"kind": "LeiosCertified", "ebSlot": 1182962, "rbHash": RB}])

    def test_a_vote_added_is_a_vote_acquired_with_the_seat_as_voter(self):
        (vote,) = data_of([VOTE_ADDED])
        self.assertEqual((vote["kind"], vote["vote"]), ("LeiosVoteAcquired", {"rbHash": RB, "voterId": 36}))

    def test_an_acquired_body_keeps_its_age_and_an_unknown_age_is_left_out(self):
        body, closure = data_of([BLOCK_ACQUIRED, TXS_ACQUIRED])
        self.assertEqual(body, {"kind": "LeiosBlockAcquired", "ebSlot": 1125361,
                                "ebHash": "d9ed84f4a0ba1efa79afbf8b69db29962ee2a280cd07b21a30ef77278bca7a41",
                                "bodyAgeSeconds": 57468.160185134})
        self.assertEqual(closure, {"kind": "LeiosBlockTxsAcquired", "ebSlot": 1125336,
                                   "ebHash": "db6912e60ce68a6c3ebd8b143b250fa05843439904f16132b88af488ae0bb20b"})

    def test_an_rc_2026w49_line_passes_unchanged(self):
        self.assertEqual(data_of([W49_VOTED]), [json.loads(W49_VOTED)["data"]])

    def test_a_generic_kind_is_read_by_its_namespace_only(self):
        # a `Certified` of another component is not the vote state's
        line = json.dumps({"at": "t", "ns": "Peras.Certified", "data": {"kind": "Certified", "slot": 1}})
        self.assertEqual(data_of([line]), [{"kind": "Certified", "slot": 1}])

    def test_lines_that_are_not_traces_are_skipped(self):
        self.assertEqual(data_of(["cardano-config: x", "[1,2]", '{"data": 3}']), [])


class ProducerLines(unittest.TestCase):
    def line(self, ns, data):
        return json.dumps({"at": "t", "ns": ns, "data": data})

    def test_a_forged_endorser_block_is_forged_and_announced(self):
        forged = self.line(leios_traces.FORGED_EB, {"kind": "TraceForgedEndorserBlock", "slot": 40, "rankingBlock": RB,
                                                    "endorserBlock": {"hash": "ee", "references": 5, "size": 300}})
        self.assertEqual(data_of([forged]), [
            {"kind": "LeiosBlockForged", "slot": 40, "hash": "ee", "numTxs": 5, "ebSize": 300},
            {"kind": "LeiosBlockAnnounced", "rbHash": RB, "ebSlot": 40, "ebHash": "ee"}])

    def test_a_certifying_forge_names_the_point_its_forger_was_certifying(self):
        certifying = self.line(leios_traces.CERTIFYING, {"kind": "TraceCertifying", "slot": 40, "endorserBlock": "ee"})
        forged = self.line(leios_traces.FORGED_BLOCK, {"kind": "TraceForgedBlock", "slot": 52, "block": "b2",
                                                       "certifiedEndorserBlock": "ee"})
        plain = self.line(leios_traces.FORGED_BLOCK, {"kind": "TraceForgedBlock", "slot": 53, "block": "b3"})
        self.assertEqual(data_of([certifying, forged, plain]), [
            {"kind": "TraceCertifying", "slot": 40, "endorserBlock": "ee"},
            {"kind": "LeiosBlockCertified", "atSlot": 52, "ebSlot": 40, "ebHash": "ee"},
            {"kind": "TraceForgedBlock", "slot": 53, "block": "b3"}])

    def test_votes_and_reasons_are_the_voters(self):
        voted = self.line(leios_traces.VOTED, {"kind": "Voted", "slot": 40, "ebHash": "ee", "rbHash": RB, "seat": 2})
        not_voted = self.line(leios_traces.NOT_VOTED, {"kind": "NotVoted", "slot": 41, "ebHash": "ff",
                                                       "reason": "VoteNotAdded AlreadyKnown"})
        validated = self.line(leios_traces.EB_VALIDATED, {"kind": "EbValidated", "slot": 40, "ebHash": "ee",
                                                          "reapplied": 1, "validated": 4, "duration": 0.1})
        self.assertEqual(data_of([voted, not_voted, validated]), [
            {"kind": "LeiosVoted", "ebSlot": 40, "ebHash": "ee", "vote": {"rbHash": RB, "voterId": 2}},
            {"kind": "LeiosNotVoted", "ebSlot": 41, "ebHash": "ff", "reason": "VoteNotAdded AlreadyKnown"},
            {"kind": "LeiosEbValidated", "ebSlot": 40, "ebHash": "ee", "reapplied": 1, "applied": 4}])

    def test_a_refused_request_is_the_exception_rc_2026w49_showed(self):
        block = self.line(leios_traces.UNKNOWN_BLOCK, {"kind": "UnknownBlock", "slot": 9, "ebHash": "ee"})
        txs = self.line(leios_traces.UNKNOWN_TXS, {"kind": "UnknownTxs", "slot": 9, "ebHash": "ee", "offsets": [1, 4]})
        self.assertEqual([d["error"] for d in data_of([block, txs])],
                         ["ExnLeiosUnknownBlockRequested (9, ee)", "ExnLeiosUnknownTxsRequested (9, ee) [1,4]"])


class CertifiableByChain(unittest.TestCase):
    def test_the_successor_at_the_gap_or_later_certifies_and_one_earlier_does_not(self):
        blocks = [{"slot": 10, "announces": "a"}, {"slot": 13, "announces": "b"}, {"slot": 15, "announces": None},
                  {"slot": 20, "announces": "c"}]
        self.assertEqual(leios_traces.certifiable_by_chain(blocks, 3), {(10, "a")})
        self.assertEqual(leios_traces.certifiable_by_chain(blocks, 2), {(10, "a"), (13, "b")})

    def test_the_tip_has_no_successor_yet(self):
        self.assertEqual(leios_traces.certifiable_by_chain([{"slot": 1, "announces": "a"}], 1), set())


if __name__ == "__main__":
    unittest.main()
