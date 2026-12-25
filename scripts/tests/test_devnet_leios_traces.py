# SPDX-License-Identifier: Apache-2.0
"""Tests of `devnet.leios_traces`: rc-2026w50's Leios traces read into rc-2026w49's rendering. The rc-2026w50 lines
are as rc-2026w50 nodes logged them: the relay's from the public Leios testnet, the producers' from a devnet of
rc-2026w50 pools; the cases neither showed are constructed."""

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


def data_of(lines, translating=True):
    return [d for _, d in leios_traces.events(lines, translating)]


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


EB = "9ae1e3d5df0354b990cb16b2b4539d9685d6bc5bcabc8fb42f7d4962391a797f"
ANNOUNCING = "43e9376aeed1a827933df6c0c6cbdb44c2bd764875e5a5a2c2a5abfaa1c9779c"
DEVNET_FORGED_EB = (
    '{"at":"2026-12-16T18:58:52.502732011Z","ns":"Forge.Loop.ForgedEndorserBlock","data":{"endorserBlock":{"hash":'
    f'"{EB}","references":4,"size":149}},"kind":"TraceForgedEndorserBlock","measure":{{"exUnitsMemory":0,'
    f'"exUnitsSteps":0,"refScriptsSizeBytes":0,"txSizeBytes":55384}},"rankingBlock":"{ANNOUNCING}","slot":3275,'
    '"txReferencesSize":148},"sev":"Info","thread":"78","host":"de250f4a9817"}')
DEVNET_CERTIFYING = (
    '{"at":"2026-12-16T18:58:56.504224653Z","ns":"Forge.Loop.Certifying","data":{"endorserBlock":'
    f'"{EB}","kind":"TraceCertifying","slot":3275}},"sev":"Info","thread":"78","host":"de250f4a9817"}}')
DEVNET_CERTIFYING_BLOCK = (
    '{"at":"2026-12-16T18:58:56.602385752Z","ns":"Forge.Loop.ForgedBlock","data":{"block":'
    '"5c00666ab664e810ed2250da97a546b2833b15ce1209ea199c815611051d8033","blockNo":153,'
    f'"blockPrev":"{ANNOUNCING}","certifiedEndorserBlock":"{EB}","kind":"TraceForgedBlock","measure":'
    '{"exUnitsMemory":0,"exUnitsSteps":0,"refScriptsSizeBytes":0,"txSizeBytes":0},"slot":3316},"sev":"Info",'
    '"thread":"78","host":"de250f4a9817"}')
DEVNET_VOTED = (
    f'{{"at":"2026-12-16T18:58:52.800472328Z","ns":"Leios.Voting.Voted","data":{{"ebHash":"{EB}","kind":"Voted",'
    f'"rbHash":"{ANNOUNCING}","seat":2,"slot":3275}},"sev":"Info","thread":"81","host":"de250f4a9817"}}')
DEVNET_EB_VALIDATED = (
    '{"at":"2026-12-16T18:58:52.533163912Z","ns":"Leios.Voting.EbValidated","data":{"duration":1.182522e-3,'
    f'"ebHash":"{EB}","kind":"EbValidated","reapplied":4,"slot":3275,"validated":0}},"sev":"Info","thread":"81",'
    '"host":"de250f4a9817"}')


class DevnetProducerLines(unittest.TestCase):
    """Lines of the pools of an rc-2026w50 devnet (`leios-traffic`): one endorser block forged, voted for, validated,
    and certified by the next block its forger made."""

    def test_the_forge_the_vote_and_the_certificate_of_one_endorser_block(self):
        self.assertEqual(data_of([DEVNET_FORGED_EB, DEVNET_EB_VALIDATED, DEVNET_VOTED, DEVNET_CERTIFYING,
                                  DEVNET_CERTIFYING_BLOCK]), [
            {"kind": "LeiosBlockForged", "slot": 3275, "hash": EB, "numTxs": 4, "ebSize": 149},
            {"kind": "LeiosBlockAnnounced", "rbHash": ANNOUNCING, "ebSlot": 3275, "ebHash": EB},
            {"kind": "LeiosEbValidated", "ebSlot": 3275, "ebHash": EB, "reapplied": 4, "applied": 0},
            {"kind": "LeiosVoted", "ebSlot": 3275, "ebHash": EB, "vote": {"rbHash": ANNOUNCING, "voterId": 2}},
            {"kind": "TraceCertifying", "endorserBlock": EB, "slot": 3275},
            json.loads(DEVNET_CERTIFYING_BLOCK)["data"],
            {"kind": "LeiosBlockCertified", "atSlot": 3316, "ebSlot": 3275, "ebHash": EB}])


class ProducerLines(unittest.TestCase):
    """Constructed lines: the cases a devnet did not show (a vote declined, a refused request), and the edges."""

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
            json.loads(forged)["data"],
            {"kind": "LeiosBlockCertified", "atSlot": 52, "ebSlot": 40, "ebHash": "ee"},
            {"kind": "TraceForgedBlock", "slot": 53, "block": "b3"}])

    def test_an_endorser_block_cut_short_is_certified_all_the_same(self):
        # the slot's beginning cut the closure's application short: the block certifies it with no transactions
        # (ouroboros-consensus e77b540d `NodeKernel/Forge.hs:659-668`), with no `Certifying` before it
        cut = self.line(leios_traces.CUT_SHORT, {"kind": "TraceEndorserBlockCutShort", "slot": 40,
                                                 "endorserBlock": "ee"})
        forged = self.line(leios_traces.FORGED_BLOCK, {"kind": "TraceForgedBlock", "slot": 52, "block": "b2",
                                                       "certifiedEndorserBlock": "ee"})
        self.assertEqual(data_of([cut, forged])[-1], {"kind": "LeiosBlockCertified", "atSlot": 52, "ebSlot": 40,
                                                     "ebHash": "ee"})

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

    def test_a_sample_of_the_adaptive_endorsements_says_whether_a_quorum_was_missed(self):
        def sample(certifiable, reached):
            return self.line(leios_traces.ADAPTIVE_SAMPLE, {"kind": "Sample", "slot": 40, "ebHash": "ee", "certifiable":
                                                            certifiable, "quorumReached": reached, "capacityScale": 0.8})
        self.assertEqual(data_of([sample(True, False), sample(True, True), sample(False, False)]), [
            {"kind": "LeiosAdaptiveEb", "ebSlot": 40, "ebHash": "ee", "certifiable": certifiable,
             "missedQuorum": missed, "ebCapacityScale": 0.8}
            for certifiable, missed in ((True, True), (True, False), (False, False))])

    def test_a_refused_request_is_the_exception_rc_2026w49_showed(self):
        block = self.line(leios_traces.UNKNOWN_BLOCK, {"kind": "UnknownBlock", "slot": 9, "ebHash": "ee"})
        txs = self.line(leios_traces.UNKNOWN_TXS, {"kind": "UnknownTxs", "slot": 9, "ebHash": "ee", "offsets": [1, 4]})
        self.assertEqual([d["error"] for d in data_of([block, txs])],
                         ["ExnLeiosUnknownBlockRequested (9, ee)", "ExnLeiosUnknownTxsRequested (9, ee) [1,4]"])


class Rc2026w49Logs(unittest.TestCase):
    """An rc-2026w49 node traces some events under rc-2026w50's namespaces too, beside its own rendering of them
    (its forger's `Forge.Loop.ForgedEndorserBlock` beside `LeiosBlockForged`, cardano-node 2d43d1c5
    `Tracers.hs:435-441`): constructed pairs of such records, each of one event."""

    W49_FORGED = json.dumps({"at": "t", "ns": "Consensus.LeiosKernel.BlockForged", "data": {
        "kind": "LeiosBlockForged", "slot": 40, "hash": "ee", "numTxs": 5, "ebSize": 300}})
    W49_FORGED_EB = json.dumps({"at": "t", "ns": leios_traces.FORGED_EB, "data": {
        "kind": "TraceForgedEndorserBlock", "slot": 40, "rankingBlock": RB,
        "endorserBlock": {"hash": "ee", "references": 5, "size": 300}}})
    W49_VOTED_TOO = json.dumps({"at": "t", "ns": leios_traces.VOTED, "data": {
        "kind": "Voted", "slot": 7, "ebHash": "ab", "rbHash": RB, "seat": 3}})

    def kinds(self, translating):
        return [d["kind"] for d in data_of([self.W49_FORGED, self.W49_FORGED_EB, W49_VOTED, self.W49_VOTED_TOO],
                                           translating)]

    def test_each_event_of_an_rc_2026w49_log_counts_once(self):
        self.assertEqual(self.kinds(False), ["LeiosBlockForged", "TraceForgedEndorserBlock", "LeiosVoted", "Voted"])

    def test_translated_the_same_log_would_count_them_twice(self):
        # why the node's revision chooses, never the log
        self.assertEqual(self.kinds(True).count("LeiosBlockForged"), 2)
        self.assertEqual(self.kinds(True).count("LeiosVoted"), 2)

    def test_the_revision_chooses_and_an_unknown_one_is_no_verdict(self):
        self.assertFalse(leios_traces.translates("2d43d1c55d653dcdea665f638d24bc5a5349391a"))
        self.assertTrue(leios_traces.translates("abef1282d116c90edf22b16b859412eb19dc345d"))
        for revision in ("0000000000000000000000000000000000000000", None):
            with self.assertRaises(SystemExit) as stopped:
                leios_traces.translates(revision)
            self.assertTrue(str(stopped.exception.code).startswith("INCOMPLETE"))


class SummaryRevision(unittest.TestCase):
    W49 = "ghcr.io/input-output-hk/ouroboros-leios/cardano-node-testnet@sha256:" \
          "eb2296ddbfad5a59ab7dff9c288bfc88ef2c6021b93e119dba181ee0eb32ff3f"

    def test_a_recorded_revision_comes_first(self):
        self.assertEqual(leios_traces.summary_revision({"nodeRevision": "abc", "image": self.W49}), "abc")

    def test_without_one_the_images_digest_names_it(self):
        self.assertEqual(leios_traces.summary_revision({"image": self.W49}),
                         "78843ec2cf0b43fd323387224c60df66acc636c5")
        self.assertFalse(leios_traces.translates(leios_traces.summary_revision({"image": self.W49})))

    def test_an_image_of_no_known_digest_or_none_names_no_revision(self):
        for summary in ({"image": "x@sha256:" + "0" * 64}, {"image": "x:rc-2026w49"}, {}, None, []):
            self.assertIsNone(leios_traces.summary_revision(summary))

    def test_every_known_image_is_of_a_known_rendering(self):
        for revision in leios_traces.IMAGE_REVISIONS.values():
            self.assertIn(revision, leios_traces.TRANSLATED)


class CertifiableByChain(unittest.TestCase):
    def test_the_successor_at_the_gap_or_later_certifies_and_one_earlier_does_not(self):
        blocks = [{"slot": 10, "announces": "a"}, {"slot": 13, "announces": "b"}, {"slot": 15, "announces": None},
                  {"slot": 20, "announces": "c"}]
        self.assertEqual(leios_traces.certifiable_by_chain(blocks, 3, 800), {(10, "a")})
        self.assertEqual(leios_traces.certifiable_by_chain(blocks, 2, 800), {(10, "a"), (13, "b")})

    def test_an_announcement_of_the_epoch_before_its_successor_is_not_certifiable(self):
        # a tick into the next epoch marks it `AnnouncedInPreviousEpoch` (e77b540d `Protocol/PolyPraos.hs:614-634`)
        blocks = [{"slot": 3980, "announces": "a"}, {"slot": 4000, "announces": "b"}, {"slot": 4020, "announces": None}]
        self.assertEqual(leios_traces.certifiable_by_chain(blocks, 14, 800), {(4000, "b")})

    def test_the_tip_has_no_successor_yet(self):
        self.assertEqual(leios_traces.certifiable_by_chain([{"slot": 1, "announces": "a"}], 1, 800), set())


if __name__ == "__main__":
    unittest.main()
